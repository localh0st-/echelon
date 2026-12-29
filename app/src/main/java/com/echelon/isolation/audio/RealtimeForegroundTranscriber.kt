package com.echelon.isolation.audio

import com.echelon.isolation.ai.GeminiNanoSpeechEngine
import com.echelon.isolation.model.DecodedSpan
import kotlinx.coroutines.CoroutineScope

class RealtimeForegroundTranscriber(
    private val nanoSpeechEngine: GeminiNanoSpeechEngine,
    private val platformPcmTranscriber: PlatformPcmSpeechTranscriber
) {
    @Volatile
    private var isRunning = false

    @Volatile
    private var usingNanoPipe = false

    val activeEngineLabel: String
        get() = when {
            !isRunning -> "Standby"
            isSimulating -> "Simulated Foreground ASR"
            usingNanoPipe -> if (nanoSpeechEngine.isAdvancedNanoMode.value) {
                "Gemini Nano v4 (Isolated Pipe)"
            } else {
                "AICore On-Device (Pipe)"
            }
            else -> platformPcmTranscriber.activeLabel
        }

    @Volatile
    private var isSimulating = false

    @Volatile
    private var nanoTurnActive = false

    fun start(
        scope: CoroutineScope,
        useGeminiNano: Boolean,
        isSimulationMode: Boolean,
        onPartialText: (text: String, asrConfidence: Float?) -> Unit,
        onFinalText: (text: String, spans: List<DecodedSpan>, asrConfidence: Float?) -> Unit,
        onSpeechTurnStarted: () -> Unit = {}
    ) {
        stop()
        isRunning = true
        isSimulating = isSimulationMode
        nanoTurnActive = false

        if (isSimulationMode) {
            usingNanoPipe = false
            return
        }

        if (useGeminiNano && nanoSpeechEngine.isAvailable.value) {
            val started = nanoSpeechEngine.startForegroundPcmStream(
                scope = scope,
                onPartial = { text ->
                    if (!nanoTurnActive) {
                        nanoTurnActive = true
                        onSpeechTurnStarted()
                    }
                    onPartialText(text, null)
                },
                onFinal = { text, conf ->
                    nanoTurnActive = false
                    onFinalText(
                        text,
                        listOf(DecodedSpan(text, conf, isAiDecoded = false)),
                        conf
                    )
                },
                onFallbackRequired = {
                    if (isRunning) {
                        nanoTurnActive = false
                        usingNanoPipe = false
                        startPlatformPipeFallback(scope, onPartialText, onFinalText, onSpeechTurnStarted)
                    }
                }
            )
            if (started) {
                usingNanoPipe = true
                return
            }
        }

        usingNanoPipe = false
        startPlatformPipeFallback(scope, onPartialText, onFinalText, onSpeechTurnStarted)
    }

    private fun startPlatformPipeFallback(
        scope: CoroutineScope,
        onPartialText: (text: String, asrConfidence: Float?) -> Unit,
        onFinalText: (text: String, spans: List<DecodedSpan>, asrConfidence: Float?) -> Unit,
        onSpeechTurnStarted: () -> Unit
    ) {
        platformPcmTranscriber.startForegroundPcmPipeStream(
            scope = scope,
            onPartial = { text -> onPartialText(text, null) },
            onFinal = { text, spans, conf -> onFinalText(text, spans, conf) },
            onSpeechTurnStarted = onSpeechTurnStarted
        )
    }

    fun feedIsolatedForegroundPcm(pcmHop: ShortArray) {
        if (!isRunning || isSimulating) return
        if (usingNanoPipe) {
            nanoSpeechEngine.offerIsolatedForegroundPcm(pcmHop)
        } else {
            platformPcmTranscriber.offerForegroundPcm(pcmHop)
        }
    }

    fun stop() {
        isRunning = false
        isSimulating = false
        usingNanoPipe = false
        nanoSpeechEngine.stopForegroundPcmStream()
        platformPcmTranscriber.stopForegroundStream()
    }
}
