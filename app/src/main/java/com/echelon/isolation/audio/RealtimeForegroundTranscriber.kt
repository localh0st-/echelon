package com.echelon.isolation.audio

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import com.echelon.isolation.ai.GeminiNanoSpeechEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale

class RealtimeForegroundTranscriber(
    private val context: Context,
    private val nanoSpeechEngine: GeminiNanoSpeechEngine
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var platformRecognizer: SpeechRecognizer? = null
    private var restartJob: Job? = null

    @Volatile
    private var isRunning = false

    @Volatile
    private var usingNanoPipe = false

    @Volatile
    var activeEngineLabel: String = "Standby"
        private set

    fun start(
        scope: CoroutineScope,
        useGeminiNano: Boolean,
        isSimulationMode: Boolean,
        onPartialText: (text: String, asrConfidence: Float?) -> Unit,
        onFinalText: (text: String, asrConfidence: Float?) -> Unit
    ) {
        stop()
        isRunning = true

        if (isSimulationMode) {
            usingNanoPipe = false
            activeEngineLabel = "Simulated Foreground ASR"
            return
        }

        if (useGeminiNano && nanoSpeechEngine.isAvailable.value) {
            val started = nanoSpeechEngine.startForegroundPcmStream(
                scope = scope,
                onPartial = { text -> onPartialText(text, null) },
                onFinal = { text, conf -> onFinalText(text, conf) },
                onFallbackRequired = {
                    if (isRunning) {
                        usingNanoPipe = false
                        startPlatformSpeechRecognizer(scope, onPartialText, onFinalText)
                    }
                }
            )
            if (started) {
                usingNanoPipe = true
                activeEngineLabel = if (nanoSpeechEngine.isAdvancedNanoMode.value) {
                    "Gemini Nano v4 (Isolated Pipe)"
                } else {
                    "AICore On-Device (Pipe)"
                }
                return
            }
        }

        usingNanoPipe = false
        startPlatformSpeechRecognizer(scope, onPartialText, onFinalText)
    }

    fun feedIsolatedForegroundPcm(pcmHop: ShortArray) {
        if (isRunning && usingNanoPipe) {
            nanoSpeechEngine.offerIsolatedForegroundPcm(pcmHop)
        }
    }

    private fun startPlatformSpeechRecognizer(
        scope: CoroutineScope,
        onPartialText: (text: String, asrConfidence: Float?) -> Unit,
        onFinalText: (text: String, asrConfidence: Float?) -> Unit
    ) {
        mainHandler.post {
            if (!isRunning) return@post
            val useOnDevice = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                SpeechRecognizer.isOnDeviceRecognitionAvailable(context)

            val recognizer = if (useOnDevice && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                activeEngineLabel = "Android On-Device ASR"
                SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
            } else if (SpeechRecognizer.isRecognitionAvailable(context)) {
                activeEngineLabel = "System Speech ASR"
                SpeechRecognizer.createSpeechRecognizer(context)
            } else {
                activeEngineLabel = "Acoustic Telemetry Only"
                null
            } ?: return@post

            platformRecognizer = recognizer
            recognizer.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) = Unit
                override fun onBeginningOfSpeech() = Unit
                override fun onRmsChanged(rmsdB: Float) = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() = Unit

                override fun onPartialResults(partialResults: Bundle?) {
                    val text = partialResults
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        ?.trim()
                        .orEmpty()
                    if (text.isNotEmpty()) {
                        onPartialText(text, null)
                    }
                }

                override fun onResults(results: Bundle?) {
                    val text = results
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        ?.trim()
                        .orEmpty()
                    val scores = results?.getFloatArray(SpeechRecognizer.CONFIDENCE_SCORES)
                    val conf = scores?.firstOrNull()?.takeIf { it in 0f..1f }
                    if (text.isNotEmpty()) {
                        onFinalText(text, conf)
                    }
                    scheduleRestart(scope, 180L, onPartialText, onFinalText)
                }

                override fun onError(error: Int) {
                    val delayMs = when (error) {
                        SpeechRecognizer.ERROR_NO_MATCH,
                        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> 250L
                        SpeechRecognizer.ERROR_RECOGNIZER_BUSY,
                        SpeechRecognizer.ERROR_AUDIO -> 900L
                        else -> 700L
                    }
                    scheduleRestart(scope, delayMs, onPartialText, onFinalText)
                }

                override fun onEvent(eventType: Int, params: Bundle?) = Unit
            })

            startListeningIntent(recognizer)
        }
    }

    private fun startListeningIntent(recognizer: SpeechRecognizer) {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault())
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        }
        runCatching { recognizer.startListening(intent) }
    }

    private fun scheduleRestart(
        scope: CoroutineScope,
        delayMs: Long,
        onPartialText: (text: String, asrConfidence: Float?) -> Unit,
        onFinalText: (text: String, asrConfidence: Float?) -> Unit
    ) {
        if (!isRunning) return
        restartJob?.cancel()
        restartJob = scope.launch(Dispatchers.Main) {
            delay(delayMs)
            if (!isRunning) return@launch
            val rec = platformRecognizer
            if (rec != null) {
                startListeningIntent(rec)
            } else {
                startPlatformSpeechRecognizer(scope, onPartialText, onFinalText)
            }
        }
    }

    fun stop() {
        isRunning = false
        usingNanoPipe = false
        activeEngineLabel = "Standby"
        restartJob?.cancel()
        restartJob = null
        nanoSpeechEngine.stopForegroundPcmStream()
        mainHandler.post {
            platformRecognizer?.let { rec ->
                runCatching { rec.cancel() }
                runCatching { rec.destroy() }
            }
            platformRecognizer = null
        }
    }
}
