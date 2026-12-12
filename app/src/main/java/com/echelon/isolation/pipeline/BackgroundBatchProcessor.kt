package com.echelon.isolation.pipeline

import android.content.Context
import com.echelon.isolation.ai.GeminiDecodeResult
import com.echelon.isolation.ai.GeminiNanoSpeechEngine
import com.echelon.isolation.ai.GeminiOverlapDecoder
import com.echelon.isolation.ai.OfflineBatchDecoder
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
import com.echelon.isolation.model.OverlapSeverity
import com.echelon.isolation.model.StreamRole
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
    private val pixelOptimizer: Pixel11ProOptimizer,
    private val sampleRate: Int = 16000
) {
    private val ringCapacity = sampleRate * 16 // 16-second ring buffer
    private val rawRing = ShortArray(ringCapacity)
    private val bgRing = ShortArray(ringCapacity)
    private var writePos = 0
    private var totalWritten = 0L
    private val ringLock = Any()

    private val stemsDir = File(context.cacheDir, "stems").apply { mkdirs() }

    private val _threads = MutableStateFlow<List<ConversationThread>>(emptyList())
    val threads: StateFlow<List<ConversationThread>> = _threads.asStateFlow()

    private val _batchProgress = MutableStateFlow(0f)
    val batchProgress: StateFlow<Float> = _batchProgress.asStateFlow()

    private val _secondsUntilNextBatch = MutableStateFlow(6.0f)
    val secondsUntilNextBatch: StateFlow<Float> = _secondsUntilNextBatch.asStateFlow()

    private val _effectiveIntervalSec = MutableStateFlow(6)
    val effectiveIntervalSec: StateFlow<Int> = _effectiveIntervalSec.asStateFlow()

    private val _ambientSummary = MutableStateFlow("Ready to isolate & transcribe conversations")
    val ambientSummary: StateFlow<String> = _ambientSummary.asStateFlow()

    private val _activeBatchEngineLabel = MutableStateFlow("Standby")
    val activeBatchEngineLabel: StateFlow<String> = _activeBatchEngineLabel.asStateFlow()

    private var batchJob: Job? = null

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
                        processSnapshot(
                            rawPcm = rawSnap,
                            bgPcm = bgSnap,
                            settings = settings,
                            isSimulation = isSimulationProvider(),
                            recentForeground = recentForegroundProvider(),
                            onBackgroundUtteranceAdded = onBackgroundUtteranceAdded,
                            onCloudForegroundDecoded = onCloudForegroundDecoded
                        )
                    }
                }
            }
        }
    }

    suspend fun processImportedAudioPcm(
        fullPcm: ShortArray,
        settings: AppSettings,
        onBackgroundUtteranceAdded: (threadLabel: String, topicHint: String, colorIndex: Int, utterance: DecodedUtterance) -> Unit,
        onCloudForegroundDecoded: (DecodedUtterance) -> Unit
    ) {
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
                _ambientSummary.value = "Transcribing imported audio chunk $chunkIdx…"
                processSnapshot(
                    rawPcm = slice,
                    bgPcm = slice,
                    settings = settings,
                    isSimulation = false,
                    recentForeground = "",
                    onBackgroundUtteranceAdded = onBackgroundUtteranceAdded,
                    onCloudForegroundDecoded = onCloudForegroundDecoded
                )
            }
            if (end >= fullPcm.size) break
            offset += step
        }
        _ambientSummary.value = "Finished transcribing imported audio (${_threads.value.size} speaker lane(s))"
    }

    private fun snapshotWindow(requestedSamples: Int): Pair<ShortArray, ShortArray> {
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
        rawPcm: ShortArray,
        bgPcm: ShortArray,
        settings: AppSettings,
        isSimulation: Boolean,
        recentForeground: String,
        onBackgroundUtteranceAdded: (threadLabel: String, topicHint: String, colorIndex: Int, utterance: DecodedUtterance) -> Unit,
        onCloudForegroundDecoded: (DecodedUtterance) -> Unit
    ) {
        val separation = separator.separateBatch(rawPcm, bgPcm)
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

        val shouldCallCloudGemini = !isSimulation && settings.geminiApiKey.isNotBlank()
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

            val normalizedMix = AudioGainNormalizer.normalizeSpeechStem(rawPcm, targetPeak = 24000f, maxGain = 6.0f)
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
                    recentForegroundText = recentForeground
                )
            ) {
                is GeminiDecodeResult.Success -> {
                    _activeBatchEngineLabel.value = "Gemini Cloud (${result.modelUsed})"
                    if (result.response.ambientSummary.isNotBlank()) {
                        _ambientSummary.value = result.response.ambientSummary
                    }
                    ingestGeminiUtterances(
                        utterances = result.response.utterances,
                        clusters = separation.clusters,
                        stemFiles = stemFiles,
                        batchTimestamp = batchTimestamp,
                        rawBatchPcm = normalizedMix,
                        onBackgroundUtteranceAdded = onBackgroundUtteranceAdded,
                        onCloudForegroundDecoded = onCloudForegroundDecoded
                    )
                    _threads.value = speakerRegistry.getThreads()
                    return
                }
                is GeminiDecodeResult.Failure -> {
                    _activeBatchEngineLabel.value = "On-Device Fallback (${result.reason})"
                }
            }
        }

        // On-device ASR (Tensor G6 Gemini Nano v4 -> Android SpeechRecognizer EXTRA_AUDIO_SOURCE Pipe)
        val offlineDecoded = offlineDecoder.decodeOfflineBatch(
            separation = separation,
            normalizedStemsByCluster = normalizedStems,
            stemFilesByCluster = stemFiles,
            isSimulationMode = isSimulation,
            useGeminiNano = settings.useGeminiNanoOnDevice
        )

        _activeBatchEngineLabel.value = when {
            isSimulation -> "Crowd Simulator + DSP"
            settings.useGeminiNanoOnDevice && nanoSpeechEngine.isAvailable.value -> "Gemini Nano v4 Stem ASR"
            else -> "Pixel Pipe Stem ASR"
        }

        if (isSimulation) {
            _ambientSummary.value = "Simulated café: ${offlineDecoded.size} transcribed lanes • Overlap ${
                (separation.overallOverlapRatio * 100).toInt()
            }%"
        } else if (offlineDecoded.isNotEmpty()) {
            _ambientSummary.value = "${offlineDecoded.size} background voice(s) transcribed • Noise floor ${
                separation.ambientNoiseFloorDb.toInt()
            } dBFS"
        } else if (separation.clusters.isNotEmpty()) {
            _ambientSummary.value = "Waiting for clear background speech (${separation.clusters.size} low-SNR sound cluster)"
        }

        for (item in offlineDecoded) {
            val matchedSpeakerId = if (isSimulation) {
                speakerRegistry.matchOrCreateByVoiceprint(
                    voiceprint = item.voiceprint,
                    pitchHz = item.meanPitchHz,
                    preferredId = item.speakerKey
                )
            } else {
                speakerRegistry.matchOrCreateByVoiceprint(
                    voiceprint = item.voiceprint,
                    pitchHz = item.meanPitchHz
                )
            }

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
                acousticClarity = item.acousticClarity,
                overlapSeverity = item.overlapSeverity,
                snrDb = item.snrDb,
                isolatedWavPath = item.isolatedWavPath,
                decoderSource = item.decoderSource
            )

            speakerRegistry.recordUtterance(
                speakerId = matchedSpeakerId,
                displayLabel = item.displayLabel,
                topicHint = item.topicHint,
                proximityLabel = item.proximityLabel,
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

    private fun ingestGeminiUtterances(
        utterances: List<com.echelon.isolation.ai.GeminiUtteranceDto>,
        clusters: List<SeparatedSpeakerCluster>,
        stemFiles: Map<String, File>,
        batchTimestamp: Long,
        rawBatchPcm: ShortArray,
        onBackgroundUtteranceAdded: (threadLabel: String, topicHint: String, colorIndex: Int, utterance: DecodedUtterance) -> Unit,
        onCloudForegroundDecoded: (DecodedUtterance) -> Unit
    ) {
        var savedMixFile: File? = null

        for (dto in utterances) {
            val cleanTranscript = dto.transcript.trim()
            if (cleanTranscript.isEmpty()) continue

            val role = if (dto.role.equals("FOREGROUND", ignoreCase = true)) {
                StreamRole.FOREGROUND
            } else {
                StreamRole.BACKGROUND
            }

            val matchedCluster = findClosestClusterForUtterance(dto, clusters)
            val clarity = matchedCluster?.acousticClarity ?: dto.acousticClarity.coerceIn(0.1f, 0.99f)
            val calibratedConf = GeminiOverlapDecoder.calibrateConfidence(dto.overallConfidence, clarity)
            val severity = GeminiOverlapDecoder.parseOverlapSeverity(
                dto.overlapSeverity,
                matchedCluster?.overlapSeverity ?: OverlapSeverity.LOW
            )
            val wavPath = matchedCluster?.let { stemFiles[it.localClusterId]?.absolutePath }
                ?: run {
                    if (savedMixFile == null) {
                        savedMixFile = WavEncoder.writeToFile(
                            File(stemsDir, "stem_${batchTimestamp}_MIX.wav"),
                            rawBatchPcm,
                            sampleRate = sampleRate,
                            channels = 1
                        )
                    }
                    savedMixFile?.absolutePath
                }
            val snrDb = matchedCluster?.snrDb ?: 8.5f

            if (role == StreamRole.FOREGROUND) {
                val fgSpans = if (dto.spans.isNotEmpty()) {
                    dto.spans.map { it.copy(confidence = it.confidence.coerceIn(0.05f, 0.99f)) }
                } else {
                    listOf(DecodedSpan(cleanTranscript, calibratedConf, isAiDecoded = false))
                }
                val fgUtterance = DecodedUtterance(
                    id = UUID.randomUUID().toString(),
                    speakerId = "SPK_FG",
                    role = StreamRole.FOREGROUND,
                    timestampMs = batchTimestamp,
                    durationMs = (dto.endOffsetMs - dto.startOffsetMs).coerceAtLeast(600L),
                    text = cleanTranscript,
                    spans = fgSpans,
                    overallConfidence = calibratedConf,
                    acousticClarity = clarity,
                    overlapSeverity = severity,
                    snrDb = snrDb,
                    isolatedWavPath = wavPath,
                    decoderSource = DecoderSource.GEMINI_CLOUD_AI
                )
                onCloudForegroundDecoded(fgUtterance)
                continue
            }

            val speakerId = speakerRegistry.matchOrCreateByVoiceprint(
                voiceprint = matchedCluster?.voiceprint ?: FloatArray(16) { 0.25f },
                pitchHz = matchedCluster?.meanPitchHz ?: 0f,
                preferredId = dto.speakerId
            )

            val tail = speakerRegistry.getTailTranscript(speakerId)
            val dedupText = GeminiOverlapDecoder.deduplicateOverlapPrefix(tail, cleanTranscript)
            if (dedupText.isBlank()) continue

            val spans = if (dto.spans.isNotEmpty() && dedupText == cleanTranscript) {
                dto.spans.map {
                    it.copy(confidence = it.confidence.coerceIn(0.05f, 0.99f))
                }
            } else {
                listOf(
                    DecodedSpan(
                        text = dedupText,
                        confidence = calibratedConf,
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
                overallConfidence = calibratedConf,
                acousticClarity = clarity,
                overlapSeverity = severity,
                snrDb = snrDb,
                isolatedWavPath = wavPath,
                decoderSource = DecoderSource.GEMINI_CLOUD_AI
            )

            speakerRegistry.recordUtterance(
                speakerId = speakerId,
                displayLabel = dto.speakerDescriptor.takeIf { it.isNotBlank() },
                topicHint = dto.speakerDescriptor.takeIf { it.isNotBlank() },
                proximityLabel = if (snrDb >= 9f) "Near-field" else if (snrDb >= 3f) "Mid-field" else "Far-field",
                pitchHz = matchedCluster?.meanPitchHz ?: 0f,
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

    private fun findClosestClusterForUtterance(
        dto: com.echelon.isolation.ai.GeminiUtteranceDto,
        clusters: List<SeparatedSpeakerCluster>
    ): SeparatedSpeakerCluster? {
        if (clusters.isEmpty()) return null
        val midDto = (dto.startOffsetMs + dto.endOffsetMs) / 2L
        return clusters.minByOrNull { c ->
            val midC = (c.startOffsetMs + c.endOffsetMs) / 2L
            abs(midDto - midC)
        }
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
        _threads.value = emptyList()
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
