package com.echelon.isolation.pipeline

import android.content.Context
import com.echelon.isolation.ai.GeminiDecodeResult
import com.echelon.isolation.ai.GeminiNanoSpeechEngine
import com.echelon.isolation.ai.GeminiOverlapDecoder
import com.echelon.isolation.ai.OfflineBatchDecoder
import com.echelon.isolation.ai.PixelTranslationEngine
import com.echelon.isolation.ai.SongLookupAndReferenceEngine
import com.echelon.isolation.audio.CrowdedRoomSimulator
import com.echelon.isolation.device.Pixel11ProOptimizer
import com.echelon.isolation.dsp.AudioGainNormalizer
import com.echelon.isolation.dsp.MonoMultiSpeakerSeparator
import com.echelon.isolation.dsp.SeparatedSpeakerCluster
import com.echelon.isolation.dsp.WavEncoder
import com.echelon.isolation.model.AppSettings
import com.echelon.isolation.model.ConversationThread
import com.echelon.isolation.model.DecodedSpan
import com.echelon.isolation.model.DecodedUtterance
import com.echelon.isolation.model.DecoderSource
import com.echelon.isolation.model.InverseCancellationState
import com.echelon.isolation.model.InverseWaveMode
import com.echelon.isolation.model.OverlapSeverity
import com.echelon.isolation.model.StreamRole
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.util.UUID
import kotlin.math.abs

class BackgroundBatchProcessor(
    private val context: Context,
    private val speakerRegistry: SpeakerRegistry,
    private val separator: MonoMultiSpeakerSeparator,
    private val geminiDecoder: GeminiOverlapDecoder,
    private val offlineDecoder: OfflineBatchDecoder,
    private val nanoSpeechEngine: GeminiNanoSpeechEngine,
    private val songEngine: SongLookupAndReferenceEngine,
    private val translationEngine: PixelTranslationEngine,
    private val simulator: CrowdedRoomSimulator,
    private val pixelOptimizer: Pixel11ProOptimizer,
    private val apiUsageTracker: com.echelon.isolation.ai.ApiUsageTracker,
    private val onQuotaAlert: (String) -> Unit = {},
    private val sampleRate: Int = 16000
) {
    // 24-second circular buffer enabling after-the-fact (post-hoc) song alignment & inverse-wave re-cleaning
    private val ringCapacity = sampleRate * 24
    private val rawRing = ShortArray(ringCapacity)
    private val bgRing = ShortArray(ringCapacity)
    private var writePos = 0
    private var totalWritten = 0L
    private val ringLock = Any()

    @Volatile
    private var lastRawBatchSnapshot: ShortArray? = null

    @Volatile
    private var lastBgBatchSnapshot: ShortArray? = null

    private val stemsDir = File(context.cacheDir, "stems").apply { mkdirs() }

    private val _threads = MutableStateFlow<List<ConversationThread>>(emptyList())
    val threads: StateFlow<List<ConversationThread>> = _threads.asStateFlow()

    private val _batchProgress = MutableStateFlow(0f)
    val batchProgress: StateFlow<Float> = _batchProgress.asStateFlow()

    private val _secondsUntilNextBatch = MutableStateFlow(6.0f)
    val secondsUntilNextBatch: StateFlow<Float> = _secondsUntilNextBatch.asStateFlow()

    private val _effectiveIntervalSec = MutableStateFlow(6)
    val effectiveIntervalSec: StateFlow<Int> = _effectiveIntervalSec.asStateFlow()

    private val _ambientSummary = MutableStateFlow("Ready to isolate, cancel music & transcribe")
    val ambientSummary: StateFlow<String> = _ambientSummary.asStateFlow()

    private val _activeBatchEngineLabel = MutableStateFlow("Standby")
    val activeBatchEngineLabel: StateFlow<String> = _activeBatchEngineLabel.asStateFlow()

    private val _inverseState = MutableStateFlow(InverseCancellationState())
    val inverseState: StateFlow<InverseCancellationState> = _inverseState.asStateFlow()

    private var batchJob: Job? = null
    private var lastSongLookupMs: Long = 0L

    fun appendAudioHop(rawMixHop: ShortArray, bgResidualHop: ShortArray) {
        synchronized(ringLock) {
            for (i in rawMixHop.indices) {
                rawRing[writePos] = rawMixHop[i]
                bgRing[writePos] = bgResidualHop[i]
                writePos = (writePos + 1) % ringCapacity
                totalWritten++
            }
        }
    }

    fun updateVoicePeelTelemetry(peelDb: Float) {
        _inverseState.update { state ->
            val mode = if (state.activeMode == InverseWaveMode.OFF && peelDb > 0.5f) {
                InverseWaveMode.VOICE_PEEL_ONLY
            } else {
                state.activeMode
            }
            state.copy(activeMode = mode, voicePeelDb = peelDb)
        }
    }

    fun start(
        scope: CoroutineScope,
        settingsProvider: () -> AppSettings,
        isSimulationProvider: () -> Boolean,
        recentForegroundProvider: () -> String,
        onBackgroundUtteranceAdded: (threadLabel: String, topicHint: String, colorIndex: Int, utterance: DecodedUtterance) -> Unit,
        onCloudForegroundDecoded: (DecodedUtterance) -> Unit
    ) {
        stop()
        synchronized(ringLock) {
            writePos = 0
            totalWritten = 0L
        }
        lastRawBatchSnapshot = null
        lastBgBatchSnapshot = null

        batchJob = scope.launch(Dispatchers.Default) {
            var elapsedMs = 0L
            val tickMs = 100L
            while (isActive) {
                val settings = settingsProvider()
                val thermalStatus = pixelOptimizer.readThermalStatus()
                val thermalHeadroom = pixelOptimizer.readThermalHeadroom()
                val intervalSec = Pixel11ProOptimizer.computeEffectiveBatchIntervalSec(
                    baseIntervalSec = settings.batchIntervalSec,
                    thermalStatus = thermalStatus,
                    thermalHeadroom = thermalHeadroom
                )
                _effectiveIntervalSec.value = intervalSec

                val intervalMs = intervalSec * 1000L
                val progress = (elapsedMs.toFloat() / intervalMs.toFloat()).coerceIn(0f, 1f)
                _batchProgress.value = progress
                _secondsUntilNextBatch.value = ((intervalMs - elapsedMs).coerceAtLeast(0L) / 1000f)

                delay(tickMs)
                elapsedMs += tickMs

                if (elapsedMs >= intervalMs) {
                    elapsedMs = 0L
                    _batchProgress.value = 1f
                    _secondsUntilNextBatch.value = 0f

                    val windowSec = intervalSec + 1.2f
                    val (rawSnap, bgSnap) = snapshotWindow((windowSec * sampleRate).toInt())
                    if (rawSnap.size >= sampleRate) {
                        lastRawBatchSnapshot = rawSnap
                        lastBgBatchSnapshot = bgSnap
                        processSnapshot(
                            scope = scope,
                            rawPcm = rawSnap,
                            bgPcm = bgSnap,
                            settings = settings,
                            isSimulation = isSimulationProvider(),
                            recentForeground = recentForegroundProvider(),
                            isPostHocReClean = false,
                            onBackgroundUtteranceAdded = onBackgroundUtteranceAdded,
                            onCloudForegroundDecoded = onCloudForegroundDecoded
                        )
                    }
                }
            }
        }
    }

    /**
     * Triggers an immediate on-demand song lookup on the buffered audio and retroactively
     * applies post-hoc inverse-wave cancellation (or ANC fallback on failed match) to the
     * buffered batch so speech underneath music is re-cleaned and re-transcribed.
     */
    suspend fun triggerPostHocSongLookupAndReClean(
        scope: CoroutineScope,
        settings: AppSettings,
        isSimulation: Boolean,
        recentForeground: String,
        onBackgroundUtteranceAdded: (threadLabel: String, topicHint: String, colorIndex: Int, utterance: DecodedUtterance) -> Unit,
        onCloudForegroundDecoded: (DecodedUtterance) -> Unit
    ): String {
        val (snapRaw, snapBg) = snapshotWindow(sampleRate * 8).let { (r, b) ->
            if (r.size >= sampleRate) r to b
            else (lastRawBatchSnapshot ?: ShortArray(0)) to (lastBgBatchSnapshot ?: ShortArray(0))
        }
        if (snapRaw.size < sampleRate) {
            return "Capture at least 1 second of audio first."
        }

        _inverseState.update {
            it.copy(
                isLookingUpSong = true,
                statusDetail = "Identifying venue song for post-hoc inverse wave…"
            )
        }

        if (isSimulation) {
            if (settings.simulateVenueMusic && !settings.simulateUnmatchedSong) {
                val simInfo = simulator.getSimulatedSongMatchInfo()
                songEngine.registerReferencePcm(simInfo, simulator.getSimulatedVenueReferenceTrack())
            } else {
                songEngine.clearActiveSong()
            }
        } else {
            val gate = apiUsageTracker.checkQuotaGate(settings)
            if (gate.allowed) {
                val probe = snapRaw.takeLast(minOf(snapRaw.size, sampleRate * 5)).toShortArray()
                val found = songEngine.identifyAndFetchReference(
                    samplePcm = probe,
                    apiKey = settings.geminiApiKey,
                    preferredModel = settings.geminiModel,
                    sampleRate = sampleRate
                )
                if (found == null) {
                    songEngine.clearActiveSong()
                }
            } else {
                songEngine.clearActiveSong()
            }
        }

        lastSongLookupMs = System.currentTimeMillis()
        processSnapshot(
            scope = scope,
            rawPcm = snapRaw,
            bgPcm = if (snapBg.isNotEmpty()) snapBg else snapRaw,
            settings = settings,
            isSimulation = isSimulation,
            recentForeground = recentForeground,
            isPostHocReClean = true,
            onBackgroundUtteranceAdded = onBackgroundUtteranceAdded,
            onCloudForegroundDecoded = onCloudForegroundDecoded
        )

        val state = _inverseState.value
        return when (state.activeMode) {
            InverseWaveMode.MATCHED_SONG_REFERENCE ->
                "Matched \"${state.songMatch?.title}\" • Post-hoc inverse wave cancelled -${
                    String.format("%.1f", state.musicCancellationDb)
                } dB"
            InverseWaveMode.ANC_BLIND_FALLBACK ->
                "No song match — ANC anti-phase fallback active (-${
                    String.format("%.1f", state.ancSuppressionDb)
                } dB)"
            else -> state.statusDetail
        }
    }

    suspend fun processImportedAudioPcm(
        scope: CoroutineScope,
        fullPcm: ShortArray,
        settings: AppSettings,
        onBackgroundUtteranceAdded: (threadLabel: String, topicHint: String, colorIndex: Int, utterance: DecodedUtterance) -> Unit,
        onCloudForegroundDecoded: (DecodedUtterance) -> Unit
    ) {
        // Optional post-hoc song lookup on first 6s of imported recording before chunking
        val importGate = apiUsageTracker.checkQuotaGate(settings)
        if (settings.enableSongLookupAndCancel && importGate.allowed && fullPcm.size >= sampleRate * 2) {
            _inverseState.update { it.copy(isLookingUpSong = true, statusDetail = "Scanning imported audio for background music…") }
            val probe = fullPcm.copyOfRange(0, minOf(fullPcm.size, sampleRate * 6))
            songEngine.identifyAndFetchReference(probe, settings.geminiApiKey, settings.geminiModel, sampleRate)
            _inverseState.update { it.copy(isLookingUpSong = false) }
        }

        val windowSamples = sampleRate * 6
        val overlapSamples = (sampleRate * 1.0f).toInt()
        val step = (windowSamples - overlapSamples).coerceAtLeast(sampleRate * 2)
        var offset = 0
        var chunkIdx = 0

        while (offset < fullPcm.size) {
            val end = minOf(fullPcm.size, offset + windowSamples)
            val slice = fullPcm.copyOfRange(offset, end)
            if (slice.size >= sampleRate / 2) {
                chunkIdx++
                _ambientSummary.value = "Post-hoc cleaning & transcribing chunk $chunkIdx…"
                processSnapshot(
                    scope = scope,
                    rawPcm = slice,
                    bgPcm = slice,
                    settings = settings,
                    isSimulation = false,
                    recentForeground = "",
                    isPostHocReClean = false,
                    onBackgroundUtteranceAdded = onBackgroundUtteranceAdded,
                    onCloudForegroundDecoded = onCloudForegroundDecoded
                )
            }
            if (end >= fullPcm.size) break
            offset += step
        }
        _ambientSummary.value = "Finished transcribing imported audio (${_threads.value.size} speaker lane(s))"
    }

    fun snapshotWindow(requestedSamples: Int): Pair<ShortArray, ShortArray> {
        synchronized(ringLock) {
            val available = minOf(totalWritten.toInt(), ringCapacity)
            val count = minOf(requestedSamples, available)
            if (count <= 0) return ShortArray(0) to ShortArray(0)

            val rawOut = ShortArray(count)
            val bgOut = ShortArray(count)
            var readIdx = (writePos - count + ringCapacity) % ringCapacity
            for (i in 0 until count) {
                rawOut[i] = rawRing[readIdx]
                bgOut[i] = bgRing[readIdx]
                readIdx = (readIdx + 1) % ringCapacity
            }
            return rawOut to bgOut
        }
    }

    private suspend fun processSnapshot(
        scope: CoroutineScope,
        rawPcm: ShortArray,
        bgPcm: ShortArray,
        settings: AppSettings,
        isSimulation: Boolean,
        recentForeground: String,
        isPostHocReClean: Boolean,
        onBackgroundUtteranceAdded: (threadLabel: String, topicHint: String, colorIndex: Int, utterance: DecodedUtterance) -> Unit,
        onCloudForegroundDecoded: (DecodedUtterance) -> Unit
    ) {
        // Auto-register simulated venue song reference (or clear it to test ANC fallback)
        if (isSimulation && settings.enableSongLookupAndCancel) {
            if (settings.simulateVenueMusic && !settings.simulateUnmatchedSong) {
                if (songEngine.getActiveReferencePcm() == null) {
                    songEngine.registerReferencePcm(
                        simulator.getSimulatedSongMatchInfo(),
                        simulator.getSimulatedVenueReferenceTrack()
                    )
                }
            } else {
                songEngine.clearActiveSong()
            }
        }

        // Step 1: After-the-fact (Post-Hoc) Inverse-Wave Song Subtraction OR ANC-Style Blind Fallback
        val cancellationOutcome = if (settings.enableSongLookupAndCancel || settings.enableAncFallback) {
            songEngine.applyPostHocCancellation(
                rawBatchPcm = rawPcm,
                sampleRate = sampleRate,
                enableSongReference = settings.enableSongLookupAndCancel,
                enableAncFallback = settings.enableAncFallback
            )
        } else {
            null
        }

        val cleanedRawPcm = cancellationOutcome?.cleanedPcm ?: rawPcm
        val cleanedBgPcm = if (cancellationOutcome != null &&
            cancellationOutcome.modeUsed != InverseWaveMode.OFF &&
            !bgPcm.contentEquals(rawPcm)
        ) {
            songEngine.applyPostHocCancellation(
                rawBatchPcm = bgPcm,
                sampleRate = sampleRate,
                enableSongReference = settings.enableSongLookupAndCancel,
                enableAncFallback = settings.enableAncFallback
            ).cleanedPcm
        } else if (bgPcm.isNotEmpty()) {
            bgPcm
        } else {
            cleanedRawPcm
        }

        val cleanedDb = cancellationOutcome?.cancellationDb ?: 0f
        if (cancellationOutcome != null) {
            _inverseState.update { prev ->
                prev.copy(
                    activeMode = cancellationOutcome.modeUsed,
                    songMatch = songEngine.getActiveSongInfo(),
                    musicCancellationDb = if (cancellationOutcome.modeUsed == InverseWaveMode.MATCHED_SONG_REFERENCE) {
                        cancellationOutcome.cancellationDb
                    } else {
                        0f
                    },
                    ancSuppressionDb = if (cancellationOutcome.modeUsed == InverseWaveMode.ANC_BLIND_FALLBACK) {
                        cancellationOutcome.cancellationDb
                    } else {
                        0f
                    },
                    postHocReCleanCount = if (isPostHocReClean || cancellationOutcome.modeUsed == InverseWaveMode.MATCHED_SONG_REFERENCE) {
                        prev.postHocReCleanCount + 1
                    } else {
                        prev.postHocReCleanCount
                    },
                    isLookingUpSong = false,
                    statusDetail = cancellationOutcome.statusDetail
                )
            }
        }

        // Step 2: Single-Channel Multi-Speaker Separation on the music-cancelled audio
        val separation = separator.separateBatch(cleanedRawPcm, cleanedBgPcm)
        val batchTimestamp = System.currentTimeMillis()
        val stemFiles = mutableMapOf<String, File>()
        val normalizedStems = mutableMapOf<String, ShortArray>()

        for (cluster in separation.clusters) {
            val normalized = AudioGainNormalizer.normalizeSpeechStem(cluster.stemPcm)
            normalizedStems[cluster.localClusterId] = normalized
            val file = File(stemsDir, "stem_${batchTimestamp}_${cluster.localClusterId}.wav")
            WavEncoder.writeToFile(file, normalized, sampleRate = sampleRate, channels = 1)
            stemFiles[cluster.localClusterId] = file
        }
        pruneOldStems()

        val quotaDecision = if (!isSimulation) apiUsageTracker.checkQuotaGate(settings) else null
        val shouldCallCloudGemini = !isSimulation && (quotaDecision?.allowed == true)
        if (shouldCallCloudGemini) {
            val nanoDrafts = mutableMapOf<String, String>()
            if (settings.useGeminiNanoOnDevice && nanoSpeechEngine.isAvailable.value) {
                for (cluster in separation.clusters.take(2)) {
                    val normPcm = normalizedStems[cluster.localClusterId] ?: continue
                    val file = stemFiles[cluster.localClusterId]
                    val draft = nanoSpeechEngine.transcribeStemPcm(normPcm, file)
                    if (!draft.isNullOrBlank()) {
                        nanoDrafts[cluster.localClusterId] = draft
                    }
                }
            }

            val normalizedMix = AudioGainNormalizer.normalizeSpeechStem(cleanedRawPcm, targetPeak = 24000f, maxGain = 6.0f)
            val batchWavBytes = WavEncoder.encodeToBytes(normalizedMix, sampleRate = sampleRate, channels = 1)
            val snapshots = speakerRegistry.getSnapshots()
            when (
                val result = geminiDecoder.decodeBatch(
                    apiKey = settings.geminiApiKey,
                    preferredModel = settings.geminiModel,
                    batchWavBytes = batchWavBytes,
                    activeSpeakers = snapshots,
                    clusters = separation.clusters,
                    nanoDraftHints = nanoDrafts,
                    recentForegroundText = recentForeground,
                    enableTranslation = settings.enableTranslation,
                    targetLanguageCode = settings.targetLanguageCode,
                    enableSongLookup = settings.enableSongLookupAndCancel
                )
            ) {
                is GeminiDecodeResult.Success -> {
                    _activeBatchEngineLabel.value = "Gemini Cloud (${result.modelUsed})"
                    if (result.response.ambientSummary.isNotBlank()) {
                        _ambientSummary.value = result.response.ambientSummary
                    }

                    // If Gemini identified a new background song, fetch its catalog preview & retroactively re-clean!
                    val bgSong = result.response.backgroundSong
                    if (settings.enableSongLookupAndCancel &&
                        bgSong != null &&
                        bgSong.songDetected &&
                        bgSong.title.isNotBlank() &&
                        bgSong.confidence >= 0.45f
                    ) {
                        val currentTitle = songEngine.getActiveSongInfo()?.title
                        val now = System.currentTimeMillis()
                        if (!bgSong.title.equals(currentTitle, ignoreCase = true) && now - lastSongLookupMs > 12_000L) {
                            lastSongLookupMs = now
                            scope.launch(Dispatchers.IO) {
                                _inverseState.update {
                                    it.copy(
                                        isLookingUpSong = true,
                                        statusDetail = "Matched \"${bgSong.title}\" — fetching reference for post-hoc inverse wave…"
                                    )
                                }
                                val loaded = songEngine.resolveCatalogPreviewAndLoad(
                                    title = bgSong.title,
                                    artist = bgSong.artist,
                                    matchConfidence = bgSong.confidence,
                                    estimatedOffsetSec = bgSong.estimatedPositionSec,
                                    matchSource = "Gemini + iTunes Catalog"
                                )
                                _inverseState.update {
                                    it.copy(
                                        songMatch = loaded,
                                        isLookingUpSong = false,
                                        statusDetail = if (loaded?.isReferenceLoaded == true) {
                                            "Reference loaded for \"${loaded.title}\" — ready for post-hoc inverse wave"
                                        } else {
                                            "Identified \"${bgSong.title}\" (no catalog preview) — using ANC fallback"
                                        }
                                    )
                                }
                            }
                        }
                    }

                    ingestGeminiUtterances(
                        utterances = result.response.utterances,
                        clusters = separation.clusters,
                        stemFiles = stemFiles,
                        batchTimestamp = batchTimestamp,
                        rawBatchPcm = normalizedMix,
                        cleanedDb = cleanedDb,
                        settings = settings,
                        onBackgroundUtteranceAdded = onBackgroundUtteranceAdded,
                        onCloudForegroundDecoded = onCloudForegroundDecoded
                    )
                    _threads.value = speakerRegistry.getThreads()
                    return
                }
                is GeminiDecodeResult.Failure -> {
                    _activeBatchEngineLabel.value = "On-Device Fallback (${result.reason})"
                    if (result.isBillingOrQuotaExhausted) {
                        onQuotaAlert("Gemini billing/quota limit reached — switched to On-Device mode.")
                    }
                }
            }
        }

        // On-device ASR (Tensor G6 Gemini Nano v4 -> Android SpeechRecognizer EXTRA_AUDIO_SOURCE Pipe)
        val offlineApiKey = if (!isSimulation && apiUsageTracker.checkQuotaGate(settings).allowed) {
            settings.geminiApiKey
        } else {
            ""
        }
        val offlineDecoded = offlineDecoder.decodeOfflineBatch(
            separation = separation,
            normalizedStemsByCluster = normalizedStems,
            stemFilesByCluster = stemFiles,
            isSimulationMode = isSimulation,
            useGeminiNano = settings.useGeminiNanoOnDevice,
            enableTranslation = settings.enableTranslation,
            targetLanguageCode = settings.targetLanguageCode,
            apiKey = offlineApiKey,
            preferredModel = settings.geminiModel
        )

        _activeBatchEngineLabel.value = when {
            isSimulation -> "Venue Simulator + Inverse Wave"
            quotaDecision != null && !quotaDecision.allowed && settings.isCloudApiActive ->
                "On-Device (${quotaDecision.state.label})"
            settings.useGeminiNanoOnDevice && nanoSpeechEngine.isAvailable.value -> "Gemini Nano v4 Stem ASR"
            else -> "Pixel Pipe Stem ASR"
        }

        if (isSimulation) {
            val musicNote = when (cancellationOutcome?.modeUsed) {
                InverseWaveMode.MATCHED_SONG_REFERENCE -> "Music -${String.format("%.1f", cleanedDb)} dB"
                InverseWaveMode.ANC_BLIND_FALLBACK -> "ANC -${String.format("%.1f", cleanedDb)} dB"
                else -> "Overlap ${(separation.overallOverlapRatio * 100).toInt()}%"
            }
            _ambientSummary.value = "Simulated café: ${offlineDecoded.size} lanes • $musicNote"
        } else if (offlineDecoded.isNotEmpty()) {
            _ambientSummary.value = "${offlineDecoded.size} background voice(s) transcribed • Noise floor ${
                separation.ambientNoiseFloorDb.toInt()
            } dBFS"
        } else if (separation.clusters.isNotEmpty()) {
            _ambientSummary.value = "Waiting for clear background speech (${separation.clusters.size} low-SNR sound cluster)"
        }

        val filteredOffline = offlineDecoded.filter { item ->
            isSimulation || !isDuplicateOfRecentForeground(item.transcript, recentForeground)
        }
        val assignedSpeakerIds = speakerRegistry.assignBatchSpeakers(
            filteredOffline.map { item ->
                BatchSpeakerCandidate(
                    voiceprint = item.voiceprint,
                    pitchHz = item.meanPitchHz,
                    preferredId = if (isSimulation) item.speakerKey else null,
                    qualityWeight = item.acousticClarity
                )
            }
        )

        for ((idx, item) in filteredOffline.withIndex()) {
            val matchedSpeakerId = assignedSpeakerIds[idx]

            val tail = speakerRegistry.getTailTranscript(matchedSpeakerId)
            val dedupText = GeminiOverlapDecoder.deduplicateOverlapPrefix(tail, item.transcript)
            if (dedupText.isBlank()) continue

            val finalSpans = if (dedupText == item.transcript) {
                item.spans
            } else {
                listOf(
                    DecodedSpan(
                        text = dedupText,
                        confidence = item.overallConfidence,
                        isAiDecoded = item.spans.any { it.isAiDecoded }
                    )
                )
            }

            val utterance = DecodedUtterance(
                id = UUID.randomUUID().toString(),
                speakerId = matchedSpeakerId,
                role = item.role,
                timestampMs = batchTimestamp,
                durationMs = (item.endOffsetMs - item.startOffsetMs).coerceAtLeast(450L),
                text = dedupText,
                spans = finalSpans,
                overallConfidence = item.overallConfidence,
                conversationConfidence = item.conversationConfidence,
                acousticClarity = item.acousticClarity,
                overlapSeverity = item.overlapSeverity,
                snrDb = item.snrDb,
                isolatedWavPath = item.isolatedWavPath,
                decoderSource = item.decoderSource,
                detectedLanguage = item.detectedLanguage,
                translatedText = item.translatedText,
                inverseWaveCleanedDb = cleanedDb
            )

            speakerRegistry.recordUtterance(
                speakerId = matchedSpeakerId,
                displayLabel = item.displayLabel,
                topicHint = item.topicHint,
                signalLevelLabel = item.signalLevelLabel,
                pitchHz = item.meanPitchHz,
                voiceprint = item.voiceprint,
                utterance = utterance
            )

            val updatedThread = speakerRegistry.getThreads().firstOrNull { it.speakerId == matchedSpeakerId }
            onBackgroundUtteranceAdded(
                updatedThread?.displayLabel ?: item.displayLabel,
                updatedThread?.topicHint ?: item.topicHint,
                updatedThread?.colorIndex ?: 0,
                utterance
            )
        }

        _threads.value = speakerRegistry.getThreads()
    }

    private suspend fun ingestGeminiUtterances(
        utterances: List<com.echelon.isolation.ai.GeminiUtteranceDto>,
        clusters: List<SeparatedSpeakerCluster>,
        stemFiles: Map<String, File>,
        batchTimestamp: Long,
        rawBatchPcm: ShortArray,
        cleanedDb: Float,
        settings: AppSettings,
        onBackgroundUtteranceAdded: (threadLabel: String, topicHint: String, colorIndex: Int, utterance: DecodedUtterance) -> Unit,
        onCloudForegroundDecoded: (DecodedUtterance) -> Unit
    ) {
        var savedMixFile: File? = null
        val bgDtos = mutableListOf<com.echelon.isolation.ai.GeminiUtteranceDto>()

        suspend fun ensureMixWavPath(): String? {
            if (savedMixFile == null) {
                savedMixFile = WavEncoder.writeToFile(
                    File(stemsDir, "stem_${batchTimestamp}_MIX.wav"),
                    rawBatchPcm,
                    sampleRate = sampleRate,
                    channels = 1
                )
            }
            return savedMixFile?.absolutePath
        }

        suspend fun resolveTranslation(
            cleanTranscript: String,
            dto: com.echelon.isolation.ai.GeminiUtteranceDto,
            detectedLang: String
        ): String? {
            return when {
                !settings.enableTranslation -> null
                detectedLang.equals(settings.targetLanguageCode, ignoreCase = true) -> null
                dto.translatedText.isNotBlank() -> dto.translatedText.trim()
                else -> {
                    val trApiKey = if (apiUsageTracker.checkQuotaGate(settings).allowed) settings.geminiApiKey else ""
                    translationEngine.translateIfNeeded(
                        text = cleanTranscript,
                        detectedLanguageHint = detectedLang,
                        targetLanguageCode = settings.targetLanguageCode,
                        apiKey = trApiKey,
                        preferredModel = settings.geminiModel
                    ).translatedText
                }
            }
        }

        for (dto in utterances) {
            val cleanTranscript = dto.transcript.trim()
            if (cleanTranscript.isEmpty()) continue

            val isForeground = dto.role.equals("FOREGROUND", ignoreCase = true)
            if (isForeground) {
                val detectedLang = dto.detectedLanguage.trim().lowercase().takeIf { it.isNotBlank() }
                    ?: PixelTranslationEngine.detectLanguageHeuristic(cleanTranscript)
                val translated = resolveTranslation(cleanTranscript, dto, detectedLang)
                val clarity = dto.acousticClarity.coerceIn(0.1f, 0.99f)
                val calibratedWordConf = GeminiOverlapDecoder.calibrateConfidence(dto.overallConfidence, clarity)
                val calibratedConvConf = GeminiOverlapDecoder.calibrateConfidence(
                    dto.conversationConfidence.coerceIn(0.1f, 0.99f),
                    clarity
                )
                val severity = GeminiOverlapDecoder.parseOverlapSeverity(dto.overlapSeverity, OverlapSeverity.LOW)
                val fgSpans = if (dto.spans.isNotEmpty()) {
                    dto.spans.map { it.copy(confidence = it.confidence.coerceIn(0.05f, 0.99f)) }
                } else {
                    listOf(DecodedSpan(cleanTranscript, calibratedWordConf, isAiDecoded = false))
                }
                val fgUtterance = DecodedUtterance(
                    id = UUID.randomUUID().toString(),
                    speakerId = "SPK_FG",
                    role = StreamRole.FOREGROUND,
                    timestampMs = batchTimestamp,
                    durationMs = (dto.endOffsetMs - dto.startOffsetMs).coerceAtLeast(600L),
                    text = cleanTranscript,
                    spans = fgSpans,
                    overallConfidence = calibratedWordConf,
                    conversationConfidence = calibratedConvConf,
                    acousticClarity = clarity,
                    overlapSeverity = severity,
                    snrDb = 8.5f,
                    isolatedWavPath = ensureMixWavPath(),
                    decoderSource = DecoderSource.GEMINI_CLOUD_AI,
                    detectedLanguage = detectedLang,
                    translatedText = translated,
                    inverseWaveCleanedDb = cleanedDb
                )
                onCloudForegroundDecoded(fgUtterance)
            } else {
                bgDtos.add(dto)
            }
        }

        if (bgDtos.isEmpty()) return

        val snapshots = speakerRegistry.getSnapshots()
        val clusterByRawSpeakerId = matchClustersToGeminiUtterances(bgDtos, clusters, snapshots)
        val distinctSpeakerKeys = bgDtos.map { it.speakerId }.distinct()
        val batchCandidates = distinctSpeakerKeys.map { rawId ->
            val firstDto = bgDtos.first { it.speakerId == rawId }
            val matched = clusterByRawSpeakerId[rawId]
            val estimatedPitch = matched?.meanPitchHz?.takeIf { it > 0f }
                ?: snapshots.firstOrNull { it.speakerId == rawId }?.meanPitchHz?.takeIf { it > 0f }
                ?: estimateDescriptorPitchHz(firstDto.speakerDescriptor)
            BatchSpeakerCandidate(
                voiceprint = matched?.voiceprint ?: FloatArray(0),
                pitchHz = estimatedPitch,
                preferredId = rawId,
                qualityWeight = matched?.acousticClarity ?: 0.7f
            )
        }
        val mappedSpeakerIds = speakerRegistry.assignBatchSpeakers(batchCandidates)
        val rawToRegistryId = distinctSpeakerKeys.zip(mappedSpeakerIds).toMap()

        for (dto in bgDtos) {
            val cleanTranscript = dto.transcript.trim()
            if (cleanTranscript.isEmpty()) continue

            val speakerId = rawToRegistryId[dto.speakerId] ?: continue
            val tail = speakerRegistry.getTailTranscript(speakerId)
            val dedupText = GeminiOverlapDecoder.deduplicateOverlapPrefix(tail, cleanTranscript)
            if (dedupText.isBlank()) continue

            val detectedLang = dto.detectedLanguage.trim().lowercase().takeIf { it.isNotBlank() }
                ?: PixelTranslationEngine.detectLanguageHeuristic(dedupText)
            val translated = resolveTranslation(dedupText, dto, detectedLang)

            val matchedCluster = clusterByRawSpeakerId[dto.speakerId]
            val clarity = matchedCluster?.acousticClarity ?: dto.acousticClarity.coerceIn(0.1f, 0.99f)
            val calibratedWordConf = GeminiOverlapDecoder.calibrateConfidence(dto.overallConfidence, clarity)
            val clusterIsoConf = matchedCluster?.conversationIsolationConfidence ?: clarity
            val calibratedConvConf = GeminiOverlapDecoder.calibrateConfidence(
                dto.conversationConfidence.coerceIn(0.1f, 0.99f),
                clusterIsoConf
            )
            val severity = GeminiOverlapDecoder.parseOverlapSeverity(
                dto.overlapSeverity,
                matchedCluster?.overlapSeverity ?: OverlapSeverity.LOW
            )
            val wavPath = matchedCluster?.let { stemFiles[it.localClusterId]?.absolutePath }
                ?: ensureMixWavPath()
            val snrDb = matchedCluster?.snrDb ?: 8.5f

            val spans = if (dto.spans.isNotEmpty() && dedupText == cleanTranscript) {
                dto.spans.map {
                    it.copy(confidence = it.confidence.coerceIn(0.05f, 0.99f))
                }
            } else {
                listOf(
                    DecodedSpan(
                        text = dedupText,
                        confidence = calibratedWordConf,
                        isAiDecoded = dto.spans.any { it.isAiDecoded }
                    )
                )
            }

            val utterance = DecodedUtterance(
                id = UUID.randomUUID().toString(),
                speakerId = speakerId,
                role = StreamRole.BACKGROUND,
                timestampMs = batchTimestamp,
                durationMs = (dto.endOffsetMs - dto.startOffsetMs).coerceAtLeast(500L),
                text = dedupText,
                spans = spans,
                overallConfidence = calibratedWordConf,
                conversationConfidence = calibratedConvConf,
                acousticClarity = clarity,
                overlapSeverity = severity,
                snrDb = snrDb,
                isolatedWavPath = wavPath,
                decoderSource = DecoderSource.GEMINI_CLOUD_AI,
                detectedLanguage = detectedLang,
                translatedText = translated,
                inverseWaveCleanedDb = cleanedDb
            )

            val signalLevel = when {
                snrDb >= 9f -> "Dominant (+${snrDb.toInt()} dB)"
                snrDb >= 3f -> "Mid-level (+${snrDb.toInt()} dB)"
                else -> "Faint (${snrDb.toInt()} dB)"
            }

            speakerRegistry.recordUtterance(
                speakerId = speakerId,
                displayLabel = dto.speakerDescriptor.takeIf { it.isNotBlank() },
                topicHint = dto.speakerDescriptor.takeIf { it.isNotBlank() },
                signalLevelLabel = signalLevel,
                pitchHz = matchedCluster?.meanPitchHz ?: estimateDescriptorPitchHz(dto.speakerDescriptor),
                voiceprint = matchedCluster?.voiceprint,
                utterance = utterance
            )

            val updatedThread = speakerRegistry.getThreads().firstOrNull { it.speakerId == speakerId }
            onBackgroundUtteranceAdded(
                updatedThread?.displayLabel ?: dto.speakerDescriptor.ifBlank { speakerId },
                updatedThread?.topicHint ?: "Gemini Cloud Isolated",
                updatedThread?.colorIndex ?: 0,
                utterance
            )
        }
    }

    private fun matchClustersToGeminiUtterances(
        bgDtos: List<com.echelon.isolation.ai.GeminiUtteranceDto>,
        clusters: List<SeparatedSpeakerCluster>,
        snapshots: List<SpeakerProfileSnapshot>
    ): Map<String, SeparatedSpeakerCluster> {
        if (bgDtos.isEmpty() || clusters.isEmpty()) return emptyMap()
        val groupedBySpeaker = bgDtos.groupBy { it.speakerId }
        val result = mutableMapOf<String, SeparatedSpeakerCluster>()
        val claimedClusterIds = mutableSetOf<String>()
        val remainingSpeakerIds = groupedBySpeaker.keys.toMutableList()

        while (remainingSpeakerIds.isNotEmpty() && claimedClusterIds.size < clusters.size) {
            var bestSpeakerId: String? = null
            var bestCluster: SeparatedSpeakerCluster? = null
            var bestScore = Float.NEGATIVE_INFINITY

            for (rawSpeakerId in remainingSpeakerIds) {
                val turns = groupedBySpeaker[rawSpeakerId].orEmpty()
                val snapPitch = snapshots.firstOrNull { it.speakerId == rawSpeakerId }?.meanPitchHz ?: 0f
                val descPitch = turns.firstOrNull()?.let { estimateDescriptorPitchHz(it.speakerDescriptor) } ?: 0f
                val expectedPitch = if (snapPitch > 0f) snapPitch else descPitch

                for (cluster in clusters) {
                    if (cluster.localClusterId in claimedClusterIds) continue

                    var bestTurnTimeScore = 0f
                    for (dto in turns) {
                        val hasSpan = dto.endOffsetMs > dto.startOffsetMs
                        val timeScore = if (hasSpan && cluster.endOffsetMs > cluster.startOffsetMs) {
                            val overlap = (minOf(dto.endOffsetMs, cluster.endOffsetMs) - maxOf(dto.startOffsetMs, cluster.startOffsetMs))
                                .coerceAtLeast(0L)
                            val union = (maxOf(dto.endOffsetMs, cluster.endOffsetMs) - minOf(dto.startOffsetMs, cluster.startOffsetMs))
                                .coerceAtLeast(1L)
                            val iou = overlap.toFloat() / union.toFloat()
                            val midDiffSec = abs(((dto.startOffsetMs + dto.endOffsetMs) - (cluster.startOffsetMs + cluster.endOffsetMs)) / 2L) / 1000f
                            iou + 0.35f / (1f + midDiffSec)
                        } else {
                            0.3f
                        }
                        if (timeScore > bestTurnTimeScore) bestTurnTimeScore = timeScore
                    }

                    val pitchAffinity = if (expectedPitch > 0f && cluster.meanPitchHz > 0f) {
                        com.echelon.isolation.dsp.PitchAndVoiceprintExtractor.semitonePitchCompatibility(
                            expectedPitch,
                            cluster.meanPitchHz
                        ) * 1.6f
                    } else {
                        0f
                    }

                    val score = bestTurnTimeScore + pitchAffinity + 0.1f * (cluster.activeFrameCount / 100f).coerceAtMost(1f)
                    if (score > bestScore) {
                        bestScore = score
                        bestSpeakerId = rawSpeakerId
                        bestCluster = cluster
                    }
                }
            }

            if (bestSpeakerId != null && bestCluster != null) {
                result[bestSpeakerId] = bestCluster
                claimedClusterIds.add(bestCluster.localClusterId)
                remainingSpeakerIds.remove(bestSpeakerId)
            } else {
                break
            }
        }
        return result
    }

    private fun estimateDescriptorPitchHz(descriptor: String): Float {
        val lower = descriptor.lowercase(java.util.Locale.US)
        return when {
            lower.contains("alto") || lower.contains("soprano") || lower.contains("female") -> 230f
            lower.contains("tenor") -> 172f
            lower.contains("baritone") || lower.contains("bass") || lower.contains("deep") || lower.contains("male") -> 122f
            else -> 0f
        }
    }

    private fun isDuplicateOfRecentForeground(bgText: String, recentFg: String): Boolean {
        if (bgText.isBlank() || recentFg.isBlank()) return false
        val normalizeRegex = Regex("[^a-z0-9\\s]")
        val bgNorm = bgText.lowercase(java.util.Locale.US)
            .replace(normalizeRegex, " ")
            .trim()
            .replace(Regex("\\s+"), " ")
        val fgNorm = recentFg.lowercase(java.util.Locale.US)
            .replace(normalizeRegex, " ")
            .trim()
            .replace(Regex("\\s+"), " ")
        if (bgNorm.isEmpty() || fgNorm.isEmpty()) return false
        val bgTokens = bgNorm.split(' ').filter { it.isNotBlank() }
        val fgTokens = fgNorm.split(' ').filter { it.isNotBlank() }.toSet()
        if (bgTokens.size >= 3 && fgNorm.contains(bgNorm)) return true
        if (bgTokens.size < 2 || fgTokens.size < 2) return false
        val overlapCount = bgTokens.count { it in fgTokens }
        return (overlapCount.toFloat() / bgTokens.size.toFloat()) >= 0.65f
    }

    fun getPinnedSpeakerId(): String? = speakerRegistry.getPinnedSpeakerId()

    fun mirrorForegroundUtteranceToPinnedLane(speakerId: String, fgUtterance: DecodedUtterance) {
        val tail = speakerRegistry.getTailTranscript(speakerId)
        val dedup = GeminiOverlapDecoder.deduplicateOverlapPrefix(tail, fgUtterance.text)
        if (dedup.isBlank()) return
        val mirrored = fgUtterance.copy(
            id = UUID.randomUUID().toString(),
            speakerId = speakerId,
            role = StreamRole.BACKGROUND,
            text = dedup,
            spans = if (dedup == fgUtterance.text) {
                fgUtterance.spans
            } else {
                listOf(
                    DecodedSpan(
                        text = dedup,
                        confidence = fgUtterance.overallConfidence,
                        isAiDecoded = fgUtterance.spans.any { it.isAiDecoded }
                    )
                )
            }
        )
        speakerRegistry.recordUtterance(
            speakerId = speakerId,
            displayLabel = null,
            topicHint = null,
            signalLevelLabel = null,
            pitchHz = 0f,
            voiceprint = null,
            utterance = mirrored
        )
        _threads.value = speakerRegistry.getThreads()
    }

    fun toggleMute(speakerId: String) {
        speakerRegistry.toggleMute(speakerId)
        _threads.value = speakerRegistry.getThreads()
    }

    fun setPinnedSpeaker(speakerId: String?): ConversationThread? {
        val pinned = speakerRegistry.setPinnedSpeaker(speakerId)
        _threads.value = speakerRegistry.getThreads()
        return pinned
    }

    fun clearAll() {
        speakerRegistry.clear()
        songEngine.clearActiveSong()
        _threads.value = emptyList()
        _inverseState.value = InverseCancellationState()
        _ambientSummary.value = "Cleared conversation transcriptions"
    }

    fun stop() {
        batchJob?.cancel()
        batchJob = null
        _batchProgress.value = 0f
    }

    private fun pruneOldStems() {
        val files = stemsDir.listFiles()?.sortedByDescending { it.lastModified() } ?: return
        if (files.size > 40) {
            files.drop(40).forEach { it.delete() }
        }
    }
}
