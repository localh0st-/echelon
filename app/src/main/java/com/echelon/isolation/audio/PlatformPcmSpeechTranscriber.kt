package com.echelon.isolation.audio

import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognitionPart
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import com.echelon.isolation.model.DecodedSpan
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

data class PlatformStemTranscript(
    val text: String,
    val spans: List<DecodedSpan>,
    val confidence: Float,
    val usedOfflineEngine: Boolean
)

/**
 * Feeds DSP-isolated 16 kHz mono PCM directly into Android's SpeechRecognizer via
 * ParcelFileDescriptor + RecognizerIntent.EXTRA_AUDIO_SOURCE (API 33+, native on Pixel 11 Pro),
 * avoiding hardware microphone conflicts with SingleMicCaptureEngine's AudioRecord
 * and enabling offline/system speech-to-text on separated background speaker stems.
 */
class PlatformPcmSpeechTranscriber(
    private val context: Context,
    private val sampleRate: Int = 16000
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val batchMutex = Mutex()
    private val recognizerMutex = Mutex()
    private val pauseBufferLock = Any()
    private val pausedForegroundPcmQueue = ArrayDeque<ByteArray>()

    private var streamRecognizer: SpeechRecognizer? = null
    private var streamReadPfd: ParcelFileDescriptor? = null
    private var streamWritePfd: ParcelFileDescriptor? = null
    private var streamChannel: Channel<ByteArray>? = null
    private var streamWriterJob: Job? = null
    private var streamRestartJob: Job? = null

    private var activeScope: CoroutineScope? = null
    private var activeOnPartial: ((String) -> Unit)? = null
    private var activeOnFinal: ((String, List<DecodedSpan>, Float?) -> Unit)? = null

    @Volatile
    private var streamingActive = false

    @Volatile
    private var pausedForBatchStem = false

    @Volatile
    private var preferOnDevice = true

    @Volatile
    private var modelDownloadRequested = false

    @Volatile
    var activeLabel: String = "Standby"
        private set

    fun startForegroundPcmPipeStream(
        scope: CoroutineScope,
        onPartial: (text: String) -> Unit,
        onFinal: (text: String, spans: List<DecodedSpan>, confidence: Float?) -> Unit
    ) {
        stopForegroundStream()
        activeScope = scope
        activeOnPartial = onPartial
        activeOnFinal = onFinal
        pausedForBatchStem = false
        synchronized(pauseBufferLock) {
            pausedForegroundPcmQueue.clear()
        }
        streamingActive = true

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            launchPfdStreamingSession(scope, onPartial, onFinal)
        } else {
            launchLegacyMicSession(scope, onPartial, onFinal)
        }
    }

    fun offerForegroundPcm(pcmHop: ShortArray) {
        if (!streamingActive) return
        val bytes = pcmToLittleEndianBytes(pcmHop)
        if (pausedForBatchStem) {
            synchronized(pauseBufferLock) {
                while (pausedForegroundPcmQueue.size >= MAX_PAUSED_FOREGROUND_HOPS) {
                    pausedForegroundPcmQueue.removeFirst()
                }
                pausedForegroundPcmQueue.addLast(bytes)
            }
            return
        }
        val ch = streamChannel ?: return
        ch.trySend(bytes)
    }

    private fun launchPfdStreamingSession(
        scope: CoroutineScope,
        onPartial: (text: String) -> Unit,
        onFinal: (text: String, spans: List<DecodedSpan>, confidence: Float?) -> Unit
    ) {
        if (!streamingActive || pausedForBatchStem || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return

        val pipe = runCatching { ParcelFileDescriptor.createPipe() }.getOrNull() ?: return
        val readPfd = pipe[0]
        val writePfd = pipe[1]
        streamReadPfd = readPfd
        streamWritePfd = writePfd

        val channel = Channel<ByteArray>(capacity = 280)
        synchronized(pauseBufferLock) {
            while (pausedForegroundPcmQueue.isNotEmpty()) {
                channel.trySend(pausedForegroundPcmQueue.removeFirst())
            }
        }
        streamChannel = channel

        streamWriterJob?.cancel()
        streamWriterJob = scope.launch(Dispatchers.IO) {
            val out = ParcelFileDescriptor.AutoCloseOutputStream(writePfd)
            try {
                for (chunk in channel) {
                    out.write(chunk)
                    out.flush()
                }
            } catch (_: Throwable) {
                // Pipe closed on session recycle or stop
            } finally {
                runCatching { out.close() }
            }
        }

        mainHandler.post {
            if (!streamingActive || pausedForBatchStem) {
                runCatching { readPfd.close() }
                return@post
            }

            destroyStreamRecognizerOnMain()

            val useOnDeviceNow = preferOnDevice &&
                runCatching { SpeechRecognizer.isOnDeviceRecognitionAvailable(context) }.getOrDefault(false)

            val recognizer = when {
                useOnDeviceNow -> runCatching {
                    SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
                }.getOrNull()?.also {
                    activeLabel = "Pixel On-Device ASR (Isolated Pipe)"
                }
                runCatching { SpeechRecognizer.isRecognitionAvailable(context) }.getOrDefault(false) -> runCatching {
                    SpeechRecognizer.createSpeechRecognizer(context)
                }.getOrNull()?.also {
                    activeLabel = "Google Speech ASR (Isolated Pipe)"
                }
                else -> null
            }

            if (recognizer == null) {
                activeLabel = "Speech Service Unavailable"
                runCatching { readPfd.close() }
                return@post
            }

            streamRecognizer = recognizer
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, useOnDeviceNow)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, readPfd)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, sampleRate)
                putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE)
                putExtra(RecognizerIntent.EXTRA_REQUEST_WORD_CONFIDENCE, true)
            }

            recognizer.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) = Unit
                override fun onBeginningOfSpeech() = Unit
                override fun onRmsChanged(rmsdB: Float) = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() = Unit

                override fun onPartialResults(partialResults: Bundle?) {
                    val text = extractText(partialResults)
                    if (text.isNotEmpty()) {
                        onPartial(text)
                    }
                }

                override fun onSegmentResults(segmentResults: Bundle) {
                    val parsed = extractDetailedResult(segmentResults)
                    if (parsed != null) {
                        onFinal(parsed.first, parsed.second, parsed.third)
                    }
                }

                override fun onResults(results: Bundle?) {
                    val parsed = extractDetailedResult(results)
                    if (parsed != null) {
                        onFinal(parsed.first, parsed.second, parsed.third)
                    }
                    recyclePfdSession(scope, 150L, onPartial, onFinal)
                }

                override fun onEndOfSegmentedSession() {
                    recyclePfdSession(scope, 150L, onPartial, onFinal)
                }

                override fun onError(error: Int) {
                    if (pausedForBatchStem || !streamingActive) return
                    if (useOnDeviceNow && isLanguageOrEngineUnavailable(error)) {
                        maybeTriggerOfflineDownload(recognizer)
                        preferOnDevice = false
                        recyclePfdSession(scope, 200L, onPartial, onFinal)
                        return
                    }
                    val delayMs = when (error) {
                        SpeechRecognizer.ERROR_NO_MATCH,
                        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> 220L
                        else -> 650L
                    }
                    recyclePfdSession(scope, delayMs, onPartial, onFinal)
                }

                override fun onEvent(eventType: Int, params: Bundle?) = Unit
            })

            runCatching { recognizer.startListening(intent) }
                .onFailure {
                    if (useOnDeviceNow) preferOnDevice = false
                    recyclePfdSession(scope, 500L, onPartial, onFinal)
                }
        }
    }

    private fun recyclePfdSession(
        scope: CoroutineScope,
        delayMs: Long,
        onPartial: (text: String) -> Unit,
        onFinal: (text: String, spans: List<DecodedSpan>, confidence: Float?) -> Unit
    ) {
        if (!streamingActive || pausedForBatchStem) return
        closeStreamPipes()
        streamRestartJob?.cancel()
        streamRestartJob = scope.launch {
            delay(delayMs)
            if (streamingActive && !pausedForBatchStem) {
                launchPfdStreamingSession(scope, onPartial, onFinal)
            }
        }
    }

    private fun launchLegacyMicSession(
        scope: CoroutineScope,
        onPartial: (text: String) -> Unit,
        onFinal: (text: String, spans: List<DecodedSpan>, confidence: Float?) -> Unit
    ) {
        mainHandler.post {
            val available = runCatching { SpeechRecognizer.isRecognitionAvailable(context) }.getOrDefault(false)
            if (!streamingActive || pausedForBatchStem || !available) return@post
            destroyStreamRecognizerOnMain()
            val recognizer = runCatching { SpeechRecognizer.createSpeechRecognizer(context) }.getOrNull() ?: return@post
            activeLabel = "System Speech ASR"
            streamRecognizer = recognizer

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            }

            recognizer.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) = Unit
                override fun onBeginningOfSpeech() = Unit
                override fun onRmsChanged(rmsdB: Float) = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() = Unit

                override fun onPartialResults(partialResults: Bundle?) {
                    val text = extractText(partialResults)
                    if (text.isNotEmpty()) onPartial(text)
                }

                override fun onResults(results: Bundle?) {
                    val parsed = extractDetailedResult(results)
                    if (parsed != null) {
                        onFinal(parsed.first, parsed.second, parsed.third)
                    }
                    streamRestartJob?.cancel()
                    streamRestartJob = scope.launch {
                        delay(200L)
                        if (streamingActive && !pausedForBatchStem) launchLegacyMicSession(scope, onPartial, onFinal)
                    }
                }

                override fun onError(error: Int) {
                    if (pausedForBatchStem || !streamingActive) return
                    streamRestartJob?.cancel()
                    streamRestartJob = scope.launch {
                        delay(600L)
                        if (streamingActive && !pausedForBatchStem) launchLegacyMicSession(scope, onPartial, onFinal)
                    }
                }

                override fun onEvent(eventType: Int, params: Bundle?) = Unit
            })

            runCatching { recognizer.startListening(intent) }
        }
    }

    /**
     * Transcribes an isolated background speaker's 16 kHz mono PCM stem using Android 13+
     * EXTRA_AUDIO_SOURCE pipe without touching the hardware microphone, cleanly pausing
     * any active foreground SpeechRecognizer session to prevent ERROR_RECOGNIZER_BUSY.
     */
    suspend fun transcribeStemPcm(pcmSamples: ShortArray): PlatformStemTranscript? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null
        if (pcmSamples.size < sampleRate / 4) return null

        return batchMutex.withLock {
            recognizerMutex.withLock {
                val wasStreaming = streamingActive
                if (wasStreaming) {
                    pausedForBatchStem = true
                    streamRestartJob?.cancel()
                    streamRestartJob = null
                    closeStreamPipes()
                    withContext(Dispatchers.Main) {
                        destroyStreamRecognizerOnMain()
                    }
                }
                try {
                    val firstTryOffline = preferOnDevice &&
                        runCatching { SpeechRecognizer.isOnDeviceRecognitionAvailable(context) }.getOrDefault(false)
                    val primary = runSingleStemAttempt(pcmSamples, useOnDevice = firstTryOffline)
                    if (primary != null && primary.text.isNotBlank()) {
                        return@withLock primary
                    }
                    val recognitionAvailable =
                        runCatching { SpeechRecognizer.isRecognitionAvailable(context) }.getOrDefault(false)
                    if (firstTryOffline && recognitionAvailable) {
                        return@withLock runSingleStemAttempt(pcmSamples, useOnDevice = false)
                    }
                    null
                } finally {
                    if (wasStreaming && streamingActive) {
                        pausedForBatchStem = false
                        val sc = activeScope
                        val op = activeOnPartial
                        val of = activeOnFinal
                        if (sc != null && op != null && of != null) {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                launchPfdStreamingSession(sc, op, of)
                            } else {
                                launchLegacyMicSession(sc, op, of)
                            }
                        }
                    } else {
                        pausedForBatchStem = false
                    }
                }
            }
        }
    }

    private suspend fun runSingleStemAttempt(
        pcmSamples: ShortArray,
        useOnDevice: Boolean
    ): PlatformStemTranscript? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null
        val pipe = runCatching { ParcelFileDescriptor.createPipe() }.getOrNull() ?: return null
        val readPfd = pipe[0]
        val writePfd = pipe[1]

        val deferred = CompletableDeferred<PlatformStemTranscript?>()
        val readySignal = CompletableDeferred<Unit>()
        var recognizerRef: SpeechRecognizer? = null
        var latestPartialText = ""

        withContext(Dispatchers.Main) {
            val recognizer = runCatching {
                if (useOnDevice) {
                    SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
                } else {
                    SpeechRecognizer.createSpeechRecognizer(context)
                }
            }.getOrNull()

            if (recognizer == null) {
                runCatching { readPfd.close() }
                runCatching { writePfd.close() }
                if (!readySignal.isCompleted) readySignal.complete(Unit)
                deferred.complete(null)
                return@withContext
            }
            recognizerRef = recognizer

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, useOnDevice)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, readPfd)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, sampleRate)
                putExtra(RecognizerIntent.EXTRA_REQUEST_WORD_CONFIDENCE, true)
            }

            val segments = mutableListOf<String>()
            val segmentSpans = mutableListOf<DecodedSpan>()
            val confScores = mutableListOf<Float>()

            recognizer.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    if (!readySignal.isCompleted) readySignal.complete(Unit)
                }
                override fun onBeginningOfSpeech() = Unit
                override fun onRmsChanged(rmsdB: Float) = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() = Unit

                override fun onPartialResults(partialResults: Bundle?) {
                    val p = extractText(partialResults)
                    if (p.isNotEmpty()) latestPartialText = p
                }

                override fun onSegmentResults(segmentResults: Bundle) {
                    val parsed = extractDetailedResult(segmentResults) ?: return
                    segments.add(parsed.first)
                    segmentSpans.addAll(parsed.second)
                    parsed.third?.let { confScores.add(it) }
                }

                override fun onResults(results: Bundle?) {
                    if (!readySignal.isCompleted) readySignal.complete(Unit)
                    val parsed = extractDetailedResult(results)
                    if (parsed != null) {
                        segments.add(parsed.first)
                        segmentSpans.addAll(parsed.second)
                        parsed.third?.let { confScores.add(it) }
                    }
                    val fullText = segments.joinToString(" ").trim().ifBlank { latestPartialText.trim() }
                    if (fullText.isBlank()) {
                        deferred.complete(null)
                    } else {
                        val conf = if (confScores.isNotEmpty()) {
                            confScores.average().toFloat()
                        } else {
                            0.78f
                        }
                        val finalSpans = if (segmentSpans.isNotEmpty()) {
                            segmentSpans
                        } else {
                            listOf(DecodedSpan(fullText, conf, isAiDecoded = false))
                        }
                        deferred.complete(
                            PlatformStemTranscript(
                                text = fullText,
                                spans = finalSpans,
                                confidence = conf,
                                usedOfflineEngine = useOnDevice
                            )
                        )
                    }
                }

                override fun onEndOfSegmentedSession() {
                    if (!readySignal.isCompleted) readySignal.complete(Unit)
                    if (!deferred.isCompleted) {
                        val fullText = segments.joinToString(" ").trim().ifBlank { latestPartialText.trim() }
                        if (fullText.isBlank()) {
                            deferred.complete(null)
                        } else {
                            val conf = if (confScores.isNotEmpty()) confScores.average().toFloat() else 0.76f
                            deferred.complete(
                                PlatformStemTranscript(
                                    text = fullText,
                                    spans = segmentSpans.ifEmpty { listOf(DecodedSpan(fullText, conf, false)) },
                                    confidence = conf,
                                    usedOfflineEngine = useOnDevice
                                )
                            )
                        }
                    }
                }

                override fun onError(error: Int) {
                    if (!readySignal.isCompleted) readySignal.complete(Unit)
                    if (useOnDevice && isLanguageOrEngineUnavailable(error)) {
                        maybeTriggerOfflineDownload(recognizer)
                        preferOnDevice = false
                    }
                    if (!deferred.isCompleted) {
                        if (latestPartialText.isNotBlank()) {
                            deferred.complete(
                                PlatformStemTranscript(
                                    text = latestPartialText,
                                    spans = listOf(DecodedSpan(latestPartialText, 0.68f, false)),
                                    confidence = 0.68f,
                                    usedOfflineEngine = useOnDevice
                                )
                            )
                        } else {
                            deferred.complete(null)
                        }
                    }
                }

                override fun onEvent(eventType: Int, params: Bundle?) = Unit
            })

            runCatching { recognizer.startListening(intent) }
                .onFailure {
                    if (!readySignal.isCompleted) readySignal.complete(Unit)
                    deferred.complete(null)
                }
        }

        // Wait briefly for RecognitionService readiness before streaming PCM (~6x real-time pacing)
        withTimeoutOrNull(300L) { readySignal.await() }

        // Write normalized PCM + 400ms trailing silence into pipe, then close EOF
        val writer = withContext(Dispatchers.IO) {
            runCatching {
                ParcelFileDescriptor.AutoCloseOutputStream(writePfd).use { out ->
                    val audioBytes = pcmToLittleEndianBytes(pcmSamples)
                    var offset = 0
                    val chunkBytes = 3200 // 100ms at 16kHz 16-bit mono
                    while (offset < audioBytes.size && !deferred.isCompleted) {
                        val len = minOf(chunkBytes, audioBytes.size - offset)
                        out.write(audioBytes, offset, len)
                        out.flush()
                        offset += len
                        if (offset < audioBytes.size && !deferred.isCompleted) {
                            delay(16L)
                        }
                    }
                    // Append 400ms silence so VAD finalizes trailing words before EOF
                    val silenceBytes = ByteArray((sampleRate * 2 * 40) / 100)
                    out.write(silenceBytes)
                    out.flush()
                }
            }
        }
        writer.getOrNull()

        val result = withTimeoutOrNull(4_000L) { deferred.await() }

        withContext(Dispatchers.Main) {
            runCatching { recognizerRef?.cancel() }
            runCatching { recognizerRef?.destroy() }
        }
        runCatching { readPfd.close() }
        return result
    }

    fun stopForegroundStream() {
        streamingActive = false
        pausedForBatchStem = false
        activeScope = null
        activeOnPartial = null
        activeOnFinal = null
        synchronized(pauseBufferLock) {
            pausedForegroundPcmQueue.clear()
        }
        activeLabel = "Standby"
        streamRestartJob?.cancel()
        streamRestartJob = null
        closeStreamPipes()
        mainHandler.post {
            destroyStreamRecognizerOnMain()
        }
    }

    private fun closeStreamPipes() {
        streamChannel?.close()
        streamChannel = null
        streamWriterJob?.cancel()
        streamWriterJob = null
        runCatching { streamWritePfd?.close() }
        runCatching { streamReadPfd?.close() }
        streamWritePfd = null
        streamReadPfd = null
    }

    private fun destroyStreamRecognizerOnMain() {
        streamRecognizer?.let { rec ->
            runCatching { rec.cancel() }
            runCatching { rec.destroy() }
        }
        streamRecognizer = null
    }

    private fun maybeTriggerOfflineDownload(recognizer: SpeechRecognizer) {
        if (modelDownloadRequested || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        modelDownloadRequested = true
        val dlIntent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
        }
        runCatching { recognizer.triggerModelDownload(dlIntent) }
    }

    private fun isLanguageOrEngineUnavailable(error: Int): Boolean {
        return error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ||
            error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED ||
            error == SpeechRecognizer.ERROR_CANNOT_CHECK_SUPPORT ||
            error == SpeechRecognizer.ERROR_CLIENT
    }

    private fun extractText(bundle: Bundle?): String {
        return bundle
            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            ?.firstOrNull()
            ?.trim()
            .orEmpty()
    }

    private fun extractDetailedResult(bundle: Bundle?): Triple<String, List<DecodedSpan>, Float?>? {
        if (bundle == null) return null
        val text = extractText(bundle)
        if (text.isEmpty()) return null

        val rawScore = bundle.getFloatArray(SpeechRecognizer.CONFIDENCE_SCORES)
            ?.firstOrNull()
            ?.takeIf { it in 0.01f..1.0f }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val parts = bundle.getParcelableArrayList(
                SpeechRecognizer.RECOGNITION_PARTS,
                RecognitionPart::class.java
            )
            if (!parts.isNullOrEmpty()) {
                val spans = parts.mapNotNull { part ->
                    val word = part.formattedText?.takeIf { it.isNotBlank() }?.trim()
                        ?: part.rawText.trim()
                    if (word.isEmpty()) return@mapNotNull null
                    val conf = mapConfidenceLevel(part.confidenceLevel, rawScore ?: 0.84f)
                    DecodedSpan(word, conf, isAiDecoded = false)
                }
                if (spans.isNotEmpty()) {
                    val avg = spans.map { it.confidence }.average().toFloat()
                    return Triple(text, spans, rawScore ?: avg)
                }
            }
        }

        val fallbackConf = rawScore ?: 0.84f
        return Triple(text, listOf(DecodedSpan(text, fallbackConf, isAiDecoded = false)), rawScore)
    }

    private fun mapConfidenceLevel(level: Int, defaultConf: Float): Float {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return defaultConf
        return when (level) {
            RecognitionPart.CONFIDENCE_LEVEL_HIGH -> 0.94f
            RecognitionPart.CONFIDENCE_LEVEL_MEDIUM_HIGH -> 0.85f
            RecognitionPart.CONFIDENCE_LEVEL_MEDIUM -> 0.74f
            RecognitionPart.CONFIDENCE_LEVEL_MEDIUM_LOW -> 0.58f
            RecognitionPart.CONFIDENCE_LEVEL_LOW -> 0.42f
            else -> defaultConf
        }
    }

    companion object {
        private const val MAX_PAUSED_FOREGROUND_HOPS = 220

        fun pcmToLittleEndianBytes(pcm: ShortArray): ByteArray {
            val bytes = ByteArray(pcm.size * 2)
            val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            for (sample in pcm) {
                bb.putShort(sample)
            }
            return bytes
        }
    }
}
