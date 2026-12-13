package com.echelon.isolation.pipeline

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import com.echelon.isolation.ai.ApiUsageTracker
import com.echelon.isolation.ai.GeminiNanoSpeechEngine
import com.echelon.isolation.ai.GeminiOverlapDecoder
import com.echelon.isolation.ai.KeyVerificationResult
import com.echelon.isolation.ai.OfflineBatchDecoder
import com.echelon.isolation.ai.PixelTranslationEngine
import com.echelon.isolation.ai.SongLookupAndReferenceEngine
import com.echelon.isolation.audio.CrowdedRoomSimulator
import com.echelon.isolation.audio.ExternalSpeakerState
import com.echelon.isolation.audio.ExternalSpeakerTestPlayer
import com.echelon.isolation.audio.IsolatedAudioPlayer
import com.echelon.isolation.audio.PlatformPcmSpeechTranscriber
import com.echelon.isolation.audio.RealtimeForegroundTranscriber
import com.echelon.isolation.audio.SingleMicCaptureEngine
import com.echelon.isolation.device.Pixel11ProOptimizer
import com.echelon.isolation.dsp.AncFallbackCanceller
import com.echelon.isolation.dsp.MicInputConditioner
import com.echelon.isolation.dsp.MonoMultiSpeakerSeparator
import com.echelon.isolation.dsp.RealtimeForegroundIsolator
import com.echelon.isolation.dsp.VoicePeelCanceller
import com.echelon.isolation.dsp.WavEncoder
import com.echelon.isolation.model.ApiUsageSnapshot
import com.echelon.isolation.model.AppSettings
import com.echelon.isolation.model.ConversationThread
import com.echelon.isolation.model.DecodedSpan
import com.echelon.isolation.model.DecodedUtterance
import com.echelon.isolation.model.DecoderSource
import com.echelon.isolation.model.ForegroundLiveState
import com.echelon.isolation.model.InverseCancellationState
import com.echelon.isolation.model.MicDirectionPreset
import com.echelon.isolation.model.OverlapSeverity
import com.echelon.isolation.model.PixelHardwareProfile
import com.echelon.isolation.model.StreamRole
import com.echelon.isolation.model.TranscriptLogEntry
import com.echelon.isolation.security.SecurePreferences
import com.echelon.isolation.service.AudioIsolationService
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.UUID

enum class CaptureMode {
    STOPPED,
    LIVE_MICROPHONE,
    CROWD_SIMULATOR,
    IMPORTING_FILE
}

class IsolationCoordinator(private val context: Context) {

    private val coroutineExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        Log.e("Echelon", "Background coroutine error", throwable)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + coroutineExceptionHandler)

    private val securePrefs = SecurePreferences(context)
    val apiUsageTracker = ApiUsageTracker(context)
    val pixelOptimizer = Pixel11ProOptimizer(context)
    val nanoSpeechEngine = GeminiNanoSpeechEngine(context)
    private val platformPcmTranscriber = PlatformPcmSpeechTranscriber(context)
    private val geminiDecoder = GeminiOverlapDecoder(apiUsageTracker = apiUsageTracker)
    private val songEngine = SongLookupAndReferenceEngine(context, apiUsageTracker = apiUsageTracker)
    private val translationEngine = PixelTranslationEngine(context, apiUsageTracker = apiUsageTracker)
    private val simulator = CrowdedRoomSimulator()
    private val offlineDecoder = OfflineBatchDecoder(
        nanoSpeechEngine = nanoSpeechEngine,
        platformPcmTranscriber = platformPcmTranscriber,
        translationEngine = translationEngine,
        simulator = simulator
    )

    private val foregroundIsolator = RealtimeForegroundIsolator()
    private val micConditioner = MicInputConditioner()
    private val liveAncCanceller = AncFallbackCanceller()
    private val voicePeelCanceller = VoicePeelCanceller()
    private val multiSpeakerSeparator = MonoMultiSpeakerSeparator()
    private val speakerRegistry = SpeakerRegistry()

    private val singleMicEngine = SingleMicCaptureEngine(pixelOptimizer)
    private val audioPlayer = IsolatedAudioPlayer(pixelOptimizer)
    private val externalSpeakerPlayer = ExternalSpeakerTestPlayer(context)
    private val foregroundTranscriber = RealtimeForegroundTranscriber(
        nanoSpeechEngine = nanoSpeechEngine,
        platformPcmTranscriber = platformPcmTranscriber
    )

    private val _statusBannerMessage = MutableStateFlow<String?>(null)
    val statusBannerMessage: StateFlow<String?> = _statusBannerMessage.asStateFlow()

    private val batchProcessor = BackgroundBatchProcessor(
        context = context,
        speakerRegistry = speakerRegistry,
        separator = multiSpeakerSeparator,
        geminiDecoder = geminiDecoder,
        offlineDecoder = offlineDecoder,
        nanoSpeechEngine = nanoSpeechEngine,
        songEngine = songEngine,
        translationEngine = translationEngine,
        simulator = simulator,
        pixelOptimizer = pixelOptimizer,
        apiUsageTracker = apiUsageTracker,
        onQuotaAlert = { alert -> _statusBannerMessage.value = alert }
    )

    private val _settings = MutableStateFlow(securePrefs.loadSettings())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    private val _captureMode = MutableStateFlow(CaptureMode.STOPPED)
    val captureMode: StateFlow<CaptureMode> = _captureMode.asStateFlow()

    private val _foregroundState = MutableStateFlow(ForegroundLiveState())
    val foregroundState: StateFlow<ForegroundLiveState> = _foregroundState.asStateFlow()

    private val _transcriptHistory = MutableStateFlow<List<TranscriptLogEntry>>(emptyList())
    val transcriptHistory: StateFlow<List<TranscriptLogEntry>> = _transcriptHistory.asStateFlow()

    private val _hardwareProfile = MutableStateFlow(refreshHardwareProfileSnapshot())
    val hardwareProfile: StateFlow<PixelHardwareProfile> = _hardwareProfile.asStateFlow()

    val backgroundThreads: StateFlow<List<ConversationThread>> = batchProcessor.threads
    val batchProgress: StateFlow<Float> = batchProcessor.batchProgress
    val secondsUntilNextBatch: StateFlow<Float> = batchProcessor.secondsUntilNextBatch
    val effectiveIntervalSec: StateFlow<Int> = batchProcessor.effectiveIntervalSec
    val ambientSummary: StateFlow<String> = batchProcessor.ambientSummary
    val activeBatchEngineLabel: StateFlow<String> = batchProcessor.activeBatchEngineLabel
    val inverseCancellationState: StateFlow<InverseCancellationState> = batchProcessor.inverseState
    val playingUtteranceId: StateFlow<String?> = audioPlayer.playingUtteranceId
    val externalSpeakerState: StateFlow<ExternalSpeakerState> = externalSpeakerPlayer.state
    val apiUsage: StateFlow<ApiUsageSnapshot> = apiUsageTracker.usage

    @Volatile
    private var latestSnrDb: Float = 0f

    @Volatile
    private var latestLevelDb: Float = -60f

    @Volatile
    private var latestPitchHz: Float = 0f

    @Volatile
    private var latestOverlap: Boolean = false

    @Volatile
    private var latestInstantConfidence: Float = 0.5f

    @Volatile
    private var latestVoicePeelDb: Float = 0f

    @Volatile
    private var lastTelemetryEmitMs: Long = 0L

    @Volatile
    private var isForegroundServiceActive: Boolean = false

    @Volatile
    private var previousConditionedHop: ShortArray? = null

    init {
        scope.launch {
            runCatching { nanoSpeechEngine.initializeAndWarmup() }
                .onFailure { Log.w("Echelon", "Gemini Nano warmup skipped", it) }
            _hardwareProfile.value = refreshHardwareProfileSnapshot()
        }
        scope.launch {
            while (isActive) {
                delay(4_000L)
                _hardwareProfile.value = refreshHardwareProfileSnapshot()
            }
        }
        scope.launch {
            while (isActive) {
                delay(1_000L)
                apiUsageTracker.refreshRollingWindow()
            }
        }
    }

    private fun refreshHardwareProfileSnapshot(): PixelHardwareProfile {
        return pixelOptimizer.inspectHardwareProfile(
            baseBatchIntervalSec = _settings.value.batchIntervalSec,
            geminiNanoStatusLabel = nanoSpeechEngine.statusLabel.value,
            isGeminiNanoAvailable = nanoSpeechEngine.isAvailable.value
        )
    }

    fun startLiveMicrophone() {
        stopCapture()
        val hasMicPerm = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasMicPerm) {
            _statusBannerMessage.value = "Microphone permission is required to capture live audio."
            return
        }

        foregroundIsolator.reset()
        micConditioner.reset()
        previousConditionedHop = null
        liveAncCanceller.reset()
        voicePeelCanceller.reset()
        _captureMode.value = CaptureMode.LIVE_MICROPHONE
        _statusBannerMessage.value = null

        val currentSettings = _settings.value
        val micStarted = singleMicEngine.start(
            scope = scope,
            preferUnprocessed = currentSettings.preferUnprocessedAudio,
            micDirectionPreset = currentSettings.micDirectionPreset,
            isForegroundLocked = _foregroundState.value.isVoiceLocked,
            onHopCaptured = { hop -> onIncomingAudioHop(hop) },
            onError = { err ->
                _statusBannerMessage.value = err
                stopCapture()
            }
        )
        if (!micStarted) {
            _captureMode.value = CaptureMode.STOPPED
            return
        }

        startForegroundServiceSafe()

        foregroundTranscriber.start(
            scope = scope,
            useGeminiNano = currentSettings.useGeminiNanoOnDevice,
            isSimulationMode = false,
            onPartialText = { text, asrConf ->
                updateForegroundLiveText(text, asrConf)
            },
            onFinalText = { text, spans, asrConf ->
                appendFinalizedForegroundLine(text, spans, asrConf)
            }
        )

        batchProcessor.start(
            scope = scope,
            settingsProvider = { _settings.value },
            isSimulationProvider = { false },
            recentForegroundProvider = {
                val live = _foregroundState.value
                (live.finalizedLines.takeLast(4).map { it.text } + live.liveText).joinToString(" ")
            },
            onBackgroundUtteranceAdded = { label, topic, colorIdx, utterance ->
                appendTranscriptHistoryEntry(
                    TranscriptLogEntry(
                        utterance = utterance,
                        speakerLabel = label,
                        topicHint = topic,
                        colorIndex = colorIdx,
                        isForeground = false
                    )
                )
            },
            onCloudForegroundDecoded = { cloudFgUtterance ->
                ingestCloudForegroundUtterance(cloudFgUtterance)
            }
        )
    }

    fun startCrowdSimulator() {
        stopCapture()
        foregroundIsolator.reset()
        micConditioner.reset()
        previousConditionedHop = null
        liveAncCanceller.reset()
        voicePeelCanceller.reset()
        _captureMode.value = CaptureMode.CROWD_SIMULATOR
        _statusBannerMessage.value = null

        foregroundTranscriber.start(
            scope = scope,
            useGeminiNano = false,
            isSimulationMode = true,
            onPartialText = { _, _ -> },
            onFinalText = { _, _, _ -> }
        )

        simulator.start(
            scope = scope,
            includeVenueMusicProvider = { _settings.value.simulateVenueMusic },
            onHopGenerated = { hop -> onIncomingAudioHop(hop) },
            onSimulatedForegroundPhrase = { phrase, isFinal ->
                if (isFinal) {
                    appendFinalizedForegroundLine(
                        text = phrase,
                        spans = listOf(DecodedSpan(phrase, 0.92f, isAiDecoded = false)),
                        asrConfidence = 0.92f
                    )
                } else {
                    updateForegroundLiveText(phrase, asrConfidence = 0.87f)
                }
            }
        )

        batchProcessor.start(
            scope = scope,
            settingsProvider = { _settings.value },
            isSimulationProvider = { true },
            recentForegroundProvider = {
                val live = _foregroundState.value
                (live.finalizedLines.takeLast(4).map { it.text } + live.liveText).joinToString(" ")
            },
            onBackgroundUtteranceAdded = { label, topic, colorIdx, utterance ->
                appendTranscriptHistoryEntry(
                    TranscriptLogEntry(
                        utterance = utterance,
                        speakerLabel = label,
                        topicHint = topic,
                        colorIndex = colorIdx,
                        isForeground = false
                    )
                )
            },
            onCloudForegroundDecoded = { cloudFgUtterance ->
                ingestCloudForegroundUtterance(cloudFgUtterance)
            }
        )
    }

    fun triggerPostHocSongLookupAndReClean() {
        scope.launch {
            val isSim = _captureMode.value == CaptureMode.CROWD_SIMULATOR
            val curSettings = _settings.value
            val msg = batchProcessor.triggerPostHocSongLookupAndReClean(
                scope = scope,
                settings = curSettings,
                isSimulation = isSim,
                recentForeground = _foregroundState.value.liveText,
                onBackgroundUtteranceAdded = { label, topic, colorIdx, utterance ->
                    appendTranscriptHistoryEntry(
                        TranscriptLogEntry(
                            utterance = utterance,
                            speakerLabel = label,
                            topicHint = topic,
                            colorIndex = colorIdx,
                            isForeground = false
                        )
                    )
                },
                onCloudForegroundDecoded = { cloudFgUtterance ->
                    ingestCloudForegroundUtterance(cloudFgUtterance)
                }
            )
            _statusBannerMessage.value = if (!curSettings.isCloudApiActive && !isSim) {
                "$msg • Enable Cloud API switch to ID songs by title"
            } else {
                msg
            }
        }
    }

    fun importAndTranscribeWavUri(uri: Uri) {
        stopCapture()
        _captureMode.value = CaptureMode.IMPORTING_FILE
        scope.launch(Dispatchers.IO) {
            try {
                val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                if (bytes == null || bytes.size < 48) {
                    _statusBannerMessage.value = "Could not read selected audio file."
                    _captureMode.value = CaptureMode.STOPPED
                    return@launch
                }
                val pcm = runCatching { WavEncoder.decodeFromBytes(bytes) }.getOrNull()
                if (pcm == null || pcm.isEmpty()) {
                    _statusBannerMessage.value = "Please select a 16-bit PCM .wav audio file."
                    _captureMode.value = CaptureMode.STOPPED
                    return@launch
                }

                batchProcessor.processImportedAudioPcm(
                    scope = scope,
                    fullPcm = pcm,
                    settings = _settings.value,
                    onBackgroundUtteranceAdded = { label, topic, colorIdx, utterance ->
                        appendTranscriptHistoryEntry(
                            TranscriptLogEntry(
                                utterance = utterance,
                                speakerLabel = label,
                                topicHint = topic,
                                colorIndex = colorIdx,
                                isForeground = false
                            )
                        )
                    },
                    onCloudForegroundDecoded = { cloudFgUtterance ->
                        ingestCloudForegroundUtterance(cloudFgUtterance)
                    }
                )
                _statusBannerMessage.value = "Audio file cleaned, separated & transcribed."
            } catch (t: Throwable) {
                _statusBannerMessage.value = "Audio import failed: ${t.message ?: "invalid format"}"
            } finally {
                if (_captureMode.value == CaptureMode.IMPORTING_FILE) {
                    _captureMode.value = CaptureMode.STOPPED
                }
            }
        }
    }

    private fun onIncomingAudioHop(rawHop: ShortArray) {
        val currentSettings = _settings.value
        val hop = if (_captureMode.value == CaptureMode.LIVE_MICROPHONE) {
            micConditioner.processHop(rawHop, singleMicEngine.isUsingUnprocessedSource)
        } else {
            rawHop
        }

        val isolated = foregroundIsolator.processHop(hop)
        latestSnrDb = isolated.estimatedSnrDb
        latestLevelDb = isolated.foregroundRmsDb
        latestPitchHz = isolated.dominantPitchHz
        latestOverlap = isolated.overlapDetected
        latestInstantConfidence = isolated.instantAcousticConfidence

        foregroundTranscriber.feedIsolatedForegroundPcm(isolated.foregroundPcm)

        // Delay the conditioned mix hop by 1 hop (256 samples = 16 ms) to align with the STFT output latency
        val alignedMixHop = previousConditionedHop
        previousConditionedHop = hop.copyOf()
        if (alignedMixHop != null && alignedMixHop.size == isolated.foregroundPcm.size) {
            val fgDominant = isolated.estimatedSnrDb >= 3.5f && isolated.foregroundRmsDb > -38f
            val bgForBatch = if (currentSettings.enableVoicePeel) {
                val peel = voicePeelCanceller.peelForegroundFromMix(
                    mixHop = alignedMixHop,
                    foregroundEstimateHop = isolated.foregroundPcm,
                    adaptWeights = fgDominant
                )
                latestVoicePeelDb = peel.peelAttenuationDb
                peel.peeledBackgroundPcm
            } else {
                latestVoicePeelDb = 0f
                isolated.backgroundResidualPcm
            }

            // Store aligned conditioned mix hop + voice-peeled hop
            batchProcessor.appendAudioHop(
                rawMixHop = alignedMixHop,
                bgResidualHop = bgForBatch
            )
        }

        if (currentSettings.liveHeadphoneSolo) {
            val played = audioPlayer.writeLiveForegroundIfHeadphonesConnected(isolated.foregroundPcm)
            if (!played) {
                updateSettings(currentSettings.copy(liveHeadphoneSolo = false))
                _statusBannerMessage.value = "Connect Bluetooth LE Audio or USB-C earbuds to solo live foreground audio."
            }
        }

        val now = System.currentTimeMillis()
        if (now - lastTelemetryEmitMs >= 100L) {
            lastTelemetryEmitMs = now
            batchProcessor.updateVoicePeelTelemetry(latestVoicePeelDb)
            _foregroundState.update { state ->
                state.copy(
                    acousticSnrDb = isolated.estimatedSnrDb,
                    levelDb = isolated.foregroundRmsDb,
                    dominantPitchHz = isolated.dominantPitchHz,
                    overlapDetected = isolated.overlapDetected,
                    liveConfidence = if (state.liveText.isBlank()) {
                        isolated.instantAcousticConfidence
                    } else {
                        state.liveConfidence
                    },
                    activeDecoderLabel = foregroundTranscriber.activeEngineLabel
                )
            }
        }
    }

    private fun updateForegroundLiveText(text: String, asrConfidence: Float?) {
        val blendedConf = if (asrConfidence != null) {
            (0.65f * asrConfidence + 0.35f * latestInstantConfidence).coerceIn(0.15f, 0.99f)
        } else {
            latestInstantConfidence
        }
        _foregroundState.update { state ->
            state.copy(
                liveText = text,
                liveConfidence = blendedConf,
                activeDecoderLabel = foregroundTranscriber.activeEngineLabel
            )
        }
    }

    private fun appendFinalizedForegroundLine(
        text: String,
        spans: List<DecodedSpan>,
        asrConfidence: Float?
    ) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        val conf = if (asrConfidence != null) {
            (0.65f * asrConfidence + 0.35f * latestInstantConfidence).coerceIn(0.20f, 0.99f)
        } else {
            latestInstantConfidence
        }
        val source = when {
            _captureMode.value == CaptureMode.CROWD_SIMULATOR -> DecoderSource.ON_DEVICE_LIVE
            nanoSpeechEngine.isAvailable.value && _settings.value.useGeminiNanoOnDevice -> DecoderSource.GEMINI_NANO_TENSOR
            else -> DecoderSource.ON_DEVICE_LIVE
        }
        val finalSpans = if (spans.isNotEmpty()) spans else listOf(DecodedSpan(clean, conf, isAiDecoded = false))
        val detectedLang = PixelTranslationEngine.detectLanguageHeuristic(clean)
        val utteranceId = UUID.randomUUID().toString()

        val utterance = DecodedUtterance(
            id = utteranceId,
            speakerId = "SPK_FG",
            role = StreamRole.FOREGROUND,
            timestampMs = System.currentTimeMillis(),
            durationMs = 2200L,
            text = clean,
            spans = finalSpans,
            overallConfidence = conf,
            acousticClarity = latestInstantConfidence,
            overlapSeverity = if (latestOverlap) OverlapSeverity.LOW else OverlapSeverity.NONE,
            snrDb = latestSnrDb,
            isolatedWavPath = null,
            decoderSource = source,
            detectedLanguage = detectedLang
        )
        _foregroundState.update { state ->
            state.copy(
                liveText = "",
                liveConfidence = conf,
                finalizedLines = (state.finalizedLines + utterance).takeLast(16),
                activeDecoderLabel = foregroundTranscriber.activeEngineLabel
            )
        }
        val label = _foregroundState.value.lockedSpeakerLabel?.let { "Foreground ($it)" } ?: "Foreground Speaker"
        appendTranscriptHistoryEntry(
            TranscriptLogEntry(
                utterance = utterance,
                speakerLabel = label,
                topicHint = "Real-time primary stream",
                colorIndex = 0,
                isForeground = true
            )
        )
        batchProcessor.getPinnedSpeakerId()?.let { pinnedId ->
            batchProcessor.mirrorForegroundUtteranceToPinnedLane(pinnedId, utterance)
        }

        // Translate foreground utterance asynchronously if spoken language != target language
        val curSettings = _settings.value
        if (curSettings.enableTranslation &&
            !detectedLang.equals(curSettings.targetLanguageCode, ignoreCase = true)
        ) {
            scope.launch {
                val fgApiKey = if (apiUsageTracker.checkQuotaGate(curSettings).allowed) {
                    curSettings.geminiApiKey
                } else {
                    ""
                }
                val tr = translationEngine.translateIfNeeded(
                    text = clean,
                    detectedLanguageHint = detectedLang,
                    targetLanguageCode = curSettings.targetLanguageCode,
                    apiKey = fgApiKey,
                    preferredModel = curSettings.geminiModel
                )
                val translated = tr.translatedText ?: return@launch
                _foregroundState.update { state ->
                    state.copy(
                        finalizedLines = state.finalizedLines.map { line ->
                            if (line.id == utteranceId) {
                                line.copy(detectedLanguage = tr.detectedLanguage, translatedText = translated)
                            } else line
                        }
                    )
                }
                _transcriptHistory.update { list ->
                    list.map { item ->
                        if (item.utterance.id == utteranceId) {
                            item.copy(
                                utterance = item.utterance.copy(
                                    detectedLanguage = tr.detectedLanguage,
                                    translatedText = translated
                                )
                            )
                        } else item
                    }
                }
            }
        }
    }

    private fun ingestCloudForegroundUtterance(cloudUtterance: DecodedUtterance) {
        val recentFg = _foregroundState.value.finalizedLines.lastOrNull()?.text.orEmpty()
        val deduped = GeminiOverlapDecoder.deduplicateOverlapPrefix(recentFg, cloudUtterance.text)
        if (deduped.isBlank()) return
        if (recentFg.contains(deduped, ignoreCase = true)) return

        val adjusted = if (deduped == cloudUtterance.text) {
            cloudUtterance
        } else {
            cloudUtterance.copy(
                text = deduped,
                spans = listOf(
                    DecodedSpan(
                        text = deduped,
                        confidence = cloudUtterance.overallConfidence,
                        isAiDecoded = cloudUtterance.spans.any { it.isAiDecoded }
                    )
                )
            )
        }

        _foregroundState.update { state ->
            state.copy(
                finalizedLines = (state.finalizedLines + adjusted).takeLast(16)
            )
        }
        appendTranscriptHistoryEntry(
            TranscriptLogEntry(
                utterance = adjusted,
                speakerLabel = "Foreground (Gemini AI)",
                topicHint = "Cloud multimodal decode",
                colorIndex = 0,
                isForeground = true
            )
        )
        batchProcessor.getPinnedSpeakerId()?.let { pinnedId ->
            batchProcessor.mirrorForegroundUtteranceToPinnedLane(pinnedId, adjusted)
        }
    }

    private fun appendTranscriptHistoryEntry(entry: TranscriptLogEntry) {
        _transcriptHistory.update { current ->
            (current + entry).takeLast(200)
        }
    }

    fun buildPlainTextTranscriptExport(): String {
        val entries = _transcriptHistory.value
        if (entries.isEmpty()) return ""
        val fmt = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault())
        return buildString {
            appendLine("Echelon — Multi-Conversation Audio Transcriptions")
            appendLine("=================================================")
            for (item in entries) {
                val time = fmt.format(java.util.Date(item.utterance.timestampMs))
                val conf = (item.utterance.overallConfidence * 100).toInt()
                val langTag = item.utterance.detectedLanguage?.uppercase()?.let { " [$it]" }.orEmpty()
                appendLine("[$time] ${item.speakerLabel}$langTag ($conf% conf): ${item.utterance.text}")
                if (!item.utterance.translatedText.isNullOrBlank()) {
                    appendLine("   ↳ Translation (${_settings.value.targetLanguageCode.uppercase()}): ${item.utterance.translatedText}")
                }
            }
        }
    }

    fun toggleVoiceLock() {
        val currentlyLocked = _foregroundState.value.isVoiceLocked
        if (currentlyLocked) {
            foregroundIsolator.setPinnedTarget(null, 0f, locked = false)
            batchProcessor.setPinnedSpeaker(null)
            _foregroundState.update { it.copy(isVoiceLocked = false, lockedSpeakerLabel = null) }
            singleMicEngine.updateMicDirection(_settings.value.micDirectionPreset, isForegroundLocked = false)
        } else {
            val (vp, trackedPitch) = foregroundIsolator.getTrackedForegroundProfile()
            val pitch = trackedPitch.takeIf { it > 0f } ?: latestPitchHz.takeIf { it > 0f } ?: 140f
            foregroundIsolator.setPinnedTarget(vp, pitch, locked = true)
            _foregroundState.update {
                it.copy(
                    isVoiceLocked = true,
                    lockedSpeakerLabel = "Primary (~${pitch.toInt()} Hz)"
                )
            }
            singleMicEngine.updateMicDirection(_settings.value.micDirectionPreset, isForegroundLocked = true)
        }
    }

    fun promoteThreadToForeground(speakerId: String) {
        val currentPinned = backgroundThreads.value.firstOrNull { it.isPinnedToForeground }
        if (currentPinned?.speakerId == speakerId) {
            foregroundIsolator.setPinnedTarget(null, 0f, locked = false)
            batchProcessor.setPinnedSpeaker(null)
            _foregroundState.update { it.copy(isVoiceLocked = false, lockedSpeakerLabel = null) }
            singleMicEngine.updateMicDirection(_settings.value.micDirectionPreset, isForegroundLocked = false)
        } else {
            val thread = batchProcessor.setPinnedSpeaker(speakerId) ?: return
            foregroundIsolator.setPinnedTarget(thread.voiceprint, thread.meanPitchHz, locked = true)
            _foregroundState.update {
                it.copy(
                    isVoiceLocked = true,
                    lockedSpeakerLabel = thread.displayLabel
                )
            }
            singleMicEngine.updateMicDirection(_settings.value.micDirectionPreset, isForegroundLocked = true)
        }
    }

    fun toggleThreadMute(speakerId: String) {
        batchProcessor.toggleMute(speakerId)
    }

    fun toggleLiveHeadphoneSolo(): Boolean {
        val current = _settings.value
        if (!current.liveHeadphoneSolo) {
            val route = pixelOptimizer.detectConnectedOutputRoute()
            if (!route.isConnected) {
                _statusBannerMessage.value = "Connect Bluetooth LE Audio, Bluetooth, or USB-C earbuds to solo isolated audio."
                return false
            }
            updateSettings(current.copy(liveHeadphoneSolo = true))
            return true
        } else {
            audioPlayer.stopLiveMonitoring()
            updateSettings(current.copy(liveHeadphoneSolo = false))
            return true
        }
    }

    fun cycleMicDirectionPreset() {
        val presets = MicDirectionPreset.entries
        val nextIdx = (presets.indexOf(_settings.value.micDirectionPreset) + 1) % presets.size
        val nextPreset = presets[nextIdx]
        updateSettings(_settings.value.copy(micDirectionPreset = nextPreset))
        singleMicEngine.updateMicDirection(nextPreset, _foregroundState.value.isVoiceLocked)
    }

    fun playStem(utterance: DecodedUtterance) {
        val path = utterance.isolatedWavPath ?: return
        audioPlayer.playStem(scope, utterance.id, path)
    }

    fun stopStemPlayback() {
        audioPlayer.stopStemPlayback()
    }

    fun clearConversations() {
        batchProcessor.clearAll()
        _foregroundState.update { it.copy(liveText = "", finalizedLines = emptyList()) }
        _transcriptHistory.value = emptyList()
    }

    fun clearStatusBanner() {
        _statusBannerMessage.value = null
    }

    fun updateSettings(updated: AppSettings) {
        val prev = _settings.value
        _settings.value = updated
        securePrefs.saveSettings(updated)
        if (prev.geminiApiKey != updated.geminiApiKey || prev.geminiModel != updated.geminiModel) {
            apiUsageTracker.clearQuotaLocks()
        }
        if (!updated.liveHeadphoneSolo) {
            audioPlayer.stopLiveMonitoring()
        }
        singleMicEngine.updateMicDirection(updated.micDirectionPreset, _foregroundState.value.isVoiceLocked)
        _hardwareProfile.value = refreshHardwareProfileSnapshot()
    }

    /**
     * Toggles Cloud Gemini API calls on/off without clearing the encrypted key.
     * Returns false if trying to enable when no API key is configured (caller can open Settings).
     */
    fun toggleCloudAiEnabled(enable: Boolean): Boolean {
        val cur = _settings.value
        if (enable && cur.geminiApiKey.isBlank()) {
            _statusBannerMessage.value = "Add a Gemini API key in Settings to enable Cloud AI."
            return false
        }
        if (enable) {
            apiUsageTracker.clearQuotaLocks()
        }
        updateSettings(cur.copy(cloudAiEnabled = enable))
        _statusBannerMessage.value = if (enable) {
            "Cloud Gemini API enabled (${if (cur.geminiModel == "auto") "Auto" else cur.geminiModel})"
        } else {
            "Cloud Gemini API disabled — running 100% on-device"
        }
        return true
    }

    fun clearApiQuotaLocks() {
        apiUsageTracker.clearQuotaLocks()
        _statusBannerMessage.value = "API quota/billing lock cleared"
    }

    fun resetApiUsageCounters() {
        apiUsageTracker.resetCounters()
        _statusBannerMessage.value = "API usage counters reset"
    }

    suspend fun verifyGeminiKey(apiKey: String): KeyVerificationResult {
        val result = geminiDecoder.verifyKeyAndDiscoverModels(apiKey)
        if (result.isValid) {
            apiUsageTracker.clearQuotaLocks()
        }
        return result
    }

    fun stopCapture() {
        stopCaptureInternal(stopService = true)
    }

    fun stopCaptureFromService() {
        isForegroundServiceActive = false
        stopCaptureInternal(stopService = false)
    }

    private fun stopCaptureInternal(stopService: Boolean) {
        singleMicEngine.stop()
        simulator.stop()
        foregroundTranscriber.stop()
        batchProcessor.stop()
        audioPlayer.stopLiveMonitoring()
        micConditioner.reset()
        previousConditionedHop = null
        _captureMode.value = CaptureMode.STOPPED
        _foregroundState.update {
            it.copy(
                liveText = "",
                levelDb = -60f,
                activeDecoderLabel = "Standby"
            )
        }
        if (stopService) {
            stopForegroundServiceSafe()
        }
    }

    private fun startForegroundServiceSafe() {
        val intent = Intent(context, AudioIsolationService::class.java).apply {
            action = AudioIsolationService.ACTION_START
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
            isForegroundServiceActive = true
        }.onFailure {
            isForegroundServiceActive = false
            Log.w("Echelon", "Foreground service launch failed", it)
        }
    }

    private fun stopForegroundServiceSafe() {
        if (!isForegroundServiceActive) return
        isForegroundServiceActive = false
        val intent = Intent(context, AudioIsolationService::class.java)
        runCatching { context.stopService(intent) }
    }

    fun toggleExternalSpeakerTest() {
        externalSpeakerPlayer.togglePlay(scope)
        val st = externalSpeakerPlayer.state.value
        if (st.isPlaying) {
            _statusBannerMessage.value = "Streaming spoken crowd test WAV → ${st.targetDeviceLabel}"
        }
    }

    fun release() {
        stopCapture()
        externalSpeakerPlayer.stop()
        audioPlayer.release()
        nanoSpeechEngine.release()
    }
}
