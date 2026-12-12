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

    fun start(
        scope: CoroutineScope,
        useGeminiNano: Boolean,
        isSimulationMode: Boolean,
        onPartialText: (text: String, asrConfidence: Float?) -> Unit,
        onFinalText: (text: String, spans: List<DecodedSpan>, asrConfidence: Float?) -> Unit
    ) {
        stop()
        isRunning = true
        isSimulating = isSimulationMode

        if (isSimulationMode) {
            usingNanoPipe = false
            return
        }

        if (useGeminiNano && nanoSpeechEngine.isAvailable.value) {
            val started = nanoSpeechEngine.startForegroundPcmStream(
                scope = scope,
                onPartial = { text -> onPartialText(text, null) },
                onFinal = { text, conf ->
                    onFinalText(
                        text,
                        listOf(DecodedSpan(text, conf, isAiDecoded = false)),
                        conf
                    )
                },
                onFallbackRequired = {
                    if (isRunning) {
                        usingNanoPipe = false
                        startPlatformPipeFallback(scope, onPartialText, onFinalText)
                    }
                }
            )
            if (started) {
                usingNanoPipe = true
                return
            }
        }

        usingNanoPipe = false
        startPlatformPipeFallback(scope, onPartialText, onFinalText)
    }

    private fun startPlatformPipeFallback(
        scope: CoroutineScope,
        onPartialText: (text: String, asrConfidence: Float?) -> Unit,
        onFinalText: (text: String, spans: List<DecodedSpan>, asrConfidence: Float?) -> Unit
    ) {
        platformPcmTranscriber.startForegroundPcmPipeStream(
            scope = scope,
            onPartial = { text -> onPartialText(text, null) },
            onFinal = { text, spans, conf -> onFinalText(text, spans, conf) }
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
