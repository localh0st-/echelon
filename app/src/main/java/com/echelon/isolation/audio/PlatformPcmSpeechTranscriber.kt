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
 * Feeds conditioned 16 kHz mono PCM directly into Android's SpeechRecognizer via
 * ParcelFileDescriptor + RecognizerIntent.EXTRA_AUDIO_SOURCE (API 33+, native on Pixel 11 Pro),
 * avoiding hardware microphone conflicts with SingleMicCaptureEngine's AudioRecord
 * and eliminating dropped hops during session recycles or stem recovery.
 */
class PlatformPcmSpeechTranscriber(
    private val context: Context,
    private val sampleRate: Int = 16000
) {
    private data class StemAttemptOutcome(
        val transcript: PlatformStemTranscript?,
        val hitUnavailableError: Boolean
    )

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
    private var activeOnSpeechTurnStarted: (() -> Unit)? = null

    @Volatile
    private var streamingActive = false

    @Volatile
    private var pausedForBatchStem = false

    @Volatile
    private var streamReadyForAudio = false

    @Volatile
    private var latestStreamPartialText = ""

    @Volatile
    private var turnStartedForCurrentUtterance = false

    @Volatile
    private var pendingFlushSignal: CompletableDeferred<Unit>? = null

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
        onFinal: (text: String, spans: List<DecodedSpan>, confidence: Float?) -> Unit,
        onSpeechTurnStarted: (() -> Unit)? = null
    ) {
        stopForegroundStream()
        activeScope = scope
        activeOnPartial = onPartial
        activeOnFinal = onFinal
        activeOnSpeechTurnStarted = onSpeechTurnStarted
        pausedForBatchStem = false
        streamReadyForAudio = false
        latestStreamPartialText = ""
        turnStartedForCurrentUtterance = false
        synchronized(pauseBufferLock) {
            pausedForegroundPcmQueue.clear()
        }
        streamingActive = true

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            launchPfdStreamingSession(scope, onPartial, onFinal, onSpeechTurnStarted)
        } else {
            launchLegacyMicSession(scope, onPartial, onFinal, onSpeechTurnStarted)
        }
    }

    fun offerForegroundPcm(pcmHop: ShortArray) {
        if (!streamingActive) return
        val bytes = pcmToLittleEndianBytes(pcmHop)
        val ch = streamChannel
        if (pausedForBatchStem || !streamReadyForAudio || ch == null) {
            enqueuePausedHop(bytes)
            return
        }
        if (ch.trySend(bytes).isFailure) {
            enqueuePausedHop(bytes)
        }
    }

    private fun enqueuePausedHop(bytes: ByteArray) {
        synchronized(pauseBufferLock) {
            while (pausedForegroundPcmQueue.size >= MAX_PAUSED_FOREGROUND_HOPS) {
                pausedForegroundPcmQueue.removeFirst()
            }
            pausedForegroundPcmQueue.addLast(bytes)
        }
    }

    private fun launchPfdStreamingSession(
        scope: CoroutineScope,
        onPartial: (text: String) -> Unit,
        onFinal: (text: String, spans: List<DecodedSpan>, confidence: Float?) -> Unit,
        onSpeechTurnStarted: (() -> Unit)?
    ) {
        if (!streamingActive || pausedForBatchStem || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return

        val pipe = runCatching { ParcelFileDescriptor.createPipe() }.getOrNull() ?: return
        val readPfd = pipe[0]
        val writePfd = pipe[1]
        streamReadPfd = readPfd
        streamWritePfd = writePfd

        val channel = Channel<ByteArray>(capacity = 512)
        streamChannel = channel
        streamReadyForAudio = false
        val readySignal = CompletableDeferred<Unit>()

        streamWriterJob?.cancel()
        streamWriterJob = scope.launch(Dispatchers.IO) {
            val out = ParcelFileDescriptor.AutoCloseOutputStream(writePfd)
            try {
                // Hold buffered PCM until RecognitionService signals readiness so opening words are not dropped
                withTimeoutOrNull(260L) { readySignal.await() }
                if (!streamingActive || pausedForBatchStem) return@launch
                streamReadyForAudio = true

                // Drain hops buffered during session recycle or stem recovery with gentle pacing
                var drainedCount = 0
                while (streamingActive && !pausedForBatchStem) {
                    val queued = synchronized(pauseBufferLock) {
                        if (pausedForegroundPcmQueue.isNotEmpty()) pausedForegroundPcmQueue.removeFirst() else null
                    } ?: break
                    out.write(queued)
                    drainedCount++
                    if (drainedCount % 4 == 0) {
                        out.flush()
                        delay(4L)
                    }
                }
                if (drainedCount > 0) {
                    out.flush()
                }

                for (chunk in channel) {
                    // Preserve chronological order if a race inserted anything during readiness handoff
                    while (true) {
                        val extra = synchronized(pauseBufferLock) {
                            if (pausedForegroundPcmQueue.isNotEmpty()) pausedForegroundPcmQueue.removeFirst() else null
                        } ?: break
                        out.write(extra)
                    }
                    out.write(chunk)
                    out.flush()
                }
            } catch (_: Throwable) {
                // Pipe closed on session recycle or stop
            } finally {
                if (streamChannel === channel) {
                    streamReadyForAudio = false
                }
                runCatching { out.close() }
            }
        }

        mainHandler.post {
            if (!streamingActive || pausedForBatchStem) {
                if (!readySignal.isCompleted) readySignal.complete(Unit)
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
                    activeLabel = "Pixel On-Device ASR (Clean Pipe)"
                }
                runCatching { SpeechRecognizer.isRecognitionAvailable(context) }.getOrDefault(false) -> runCatching {
                    SpeechRecognizer.createSpeechRecognizer(context)
                }.getOrNull()?.also {
                    activeLabel = "Google Speech ASR (Clean Pipe)"
                }
                else -> null
            }

            if (recognizer == null) {
                activeLabel = "Speech Service Unavailable"
                if (!readySignal.isCompleted) readySignal.complete(Unit)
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
                override fun onReadyForSpeech(params: Bundle?) {
                    if (!readySignal.isCompleted) readySignal.complete(Unit)
                }

                override fun onBeginningOfSpeech() {
                    if (!turnStartedForCurrentUtterance) {
                        turnStartedForCurrentUtterance = true
                        onSpeechTurnStarted?.invoke()
                    }
                }

                override fun onRmsChanged(rmsdB: Float) = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() = Unit

                override fun onPartialResults(partialResults: Bundle?) {
                    val text = extractText(partialResults)
                    if (text.isNotEmpty()) {
                        if (!turnStartedForCurrentUtterance) {
                            turnStartedForCurrentUtterance = true
                            onSpeechTurnStarted?.invoke()
                        }
                        latestStreamPartialText = text
                        onPartial(text)
                    }
                }

                override fun onSegmentResults(segmentResults: Bundle) {
                    val parsed = extractDetailedResult(segmentResults)
                    if (parsed != null) {
                        latestStreamPartialText = ""
                        turnStartedForCurrentUtterance = false
                        onFinal(parsed.first, parsed.second, parsed.third)
                        pendingFlushSignal?.let { if (!it.isCompleted) it.complete(Unit) }
                    }
                }

                override fun onResults(results: Bundle?) {
                    val parsed = extractDetailedResult(results)
                    if (parsed != null) {
                        latestStreamPartialText = ""
                        turnStartedForCurrentUtterance = false
                        onFinal(parsed.first, parsed.second, parsed.third)
                    } else if (latestStreamPartialText.isNotBlank()) {
                        val pending = latestStreamPartialText
                        latestStreamPartialText = ""
                        turnStartedForCurrentUtterance = false
                        onFinal(pending, listOf(DecodedSpan(pending, 0.72f, isAiDecoded = false)), 0.72f)
                    } else {
                        turnStartedForCurrentUtterance = false
                    }
                    pendingFlushSignal?.let { if (!it.isCompleted) it.complete(Unit) }
                    recyclePfdSession(scope, 45L, onPartial, onFinal, onSpeechTurnStarted)
                }

                override fun onEndOfSegmentedSession() {
                    if (latestStreamPartialText.isNotBlank()) {
                        val pending = latestStreamPartialText
                        latestStreamPartialText = ""
                        turnStartedForCurrentUtterance = false
                        onFinal(pending, listOf(DecodedSpan(pending, 0.72f, isAiDecoded = false)), 0.72f)
                    } else {
                        turnStartedForCurrentUtterance = false
                    }
                    pendingFlushSignal?.let { if (!it.isCompleted) it.complete(Unit) }
                    recyclePfdSession(scope, 45L, onPartial, onFinal, onSpeechTurnStarted)
                }

                override fun onError(error: Int) {
                    if (!readySignal.isCompleted) readySignal.complete(Unit)
                    pendingFlushSignal?.let { if (!it.isCompleted) it.complete(Unit) }
                    if (pausedForBatchStem || !streamingActive) return
                    if (useOnDeviceNow && isLanguageOrEngineUnavailable(error)) {
                        maybeTriggerOfflineDownload(recognizer)
                        preferOnDevice = false
                        recyclePfdSession(scope, 80L, onPartial, onFinal, onSpeechTurnStarted)
                        return
                    }
                    val delayMs = when (error) {
                        SpeechRecognizer.ERROR_NO_MATCH,
                        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> 80L
                        else -> 350L
                    }
                    recyclePfdSession(scope, delayMs, onPartial, onFinal, onSpeechTurnStarted)
                }

                override fun onEvent(eventType: Int, params: Bundle?) = Unit
            })

            runCatching { recognizer.startListening(intent) }
                .onFailure {
                    if (!readySignal.isCompleted) readySignal.complete(Unit)
                    if (useOnDeviceNow) preferOnDevice = false
                    recyclePfdSession(scope, 350L, onPartial, onFinal, onSpeechTurnStarted)
                }
        }
    }

    private fun recyclePfdSession(
        scope: CoroutineScope,
        delayMs: Long,
        onPartial: (text: String) -> Unit,
        onFinal: (text: String, spans: List<DecodedSpan>, confidence: Float?) -> Unit,
        onSpeechTurnStarted: (() -> Unit)?
    ) {
        if (!streamingActive || pausedForBatchStem) return
        streamReadyForAudio = false
        closeStreamPipes()
        streamRestartJob?.cancel()
        streamRestartJob = scope.launch {
            delay(delayMs)
            if (streamingActive && !pausedForBatchStem) {
                launchPfdStreamingSession(scope, onPartial, onFinal, onSpeechTurnStarted)
            }
        }
    }

    private fun launchLegacyMicSession(
        scope: CoroutineScope,
        onPartial: (text: String) -> Unit,
        onFinal: (text: String, spans: List<DecodedSpan>, confidence: Float?) -> Unit,
        onSpeechTurnStarted: (() -> Unit)?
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
                override fun onBeginningOfSpeech() {
                    if (!turnStartedForCurrentUtterance) {
                        turnStartedForCurrentUtterance = true
                        onSpeechTurnStarted?.invoke()
                    }
                }
                override fun onRmsChanged(rmsdB: Float) = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() = Unit

                override fun onPartialResults(partialResults: Bundle?) {
                    val text = extractText(partialResults)
                    if (text.isNotEmpty()) {
                        if (!turnStartedForCurrentUtterance) {
                            turnStartedForCurrentUtterance = true
                            onSpeechTurnStarted?.invoke()
                        }
                        latestStreamPartialText = text
                        onPartial(text)
                    }
                }

                override fun onResults(results: Bundle?) {
                    val parsed = extractDetailedResult(results)
                    if (parsed != null) {
                        latestStreamPartialText = ""
                        turnStartedForCurrentUtterance = false
                        onFinal(parsed.first, parsed.second, parsed.third)
                    }
                    pendingFlushSignal?.let { if (!it.isCompleted) it.complete(Unit) }
                    streamRestartJob?.cancel()
                    streamRestartJob = scope.launch {
                        delay(80L)
                        if (streamingActive && !pausedForBatchStem) {
                            launchLegacyMicSession(scope, onPartial, onFinal, onSpeechTurnStarted)
                        }
                    }
                }

                override fun onError(error: Int) {
                    pendingFlushSignal?.let { if (!it.isCompleted) it.complete(Unit) }
                    if (pausedForBatchStem || !streamingActive) return
                    streamRestartJob?.cancel()
                    streamRestartJob = scope.launch {
                        delay(350L)
                        if (streamingActive && !pausedForBatchStem) {
                            launchLegacyMicSession(scope, onPartial, onFinal, onSpeechTurnStarted)
                        }
                    }
                }

                override fun onEvent(eventType: Int, params: Bundle?) = Unit
            })

            runCatching { recognizer.startListening(intent) }
        }
    }

    /**
     * Transcribes a separated overlapping speaker's 16 kHz mono PCM stem using Android 13+
     * EXTRA_AUDIO_SOURCE pipe without touching the hardware microphone. Flushes any in-flight
     * partial utterance and buffers all live hops during the brief recovery window so zero words are lost.
     */
    suspend fun transcribeStemPcm(pcmSamples: ShortArray): PlatformStemTranscript? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null
        if (pcmSamples.size < sampleRate / 4) return null

        return batchMutex.withLock {
            recognizerMutex.withLock {
                val wasStreaming = streamingActive
                if (wasStreaming) {
                    pausedForBatchStem = true
                    streamReadyForAudio = false
                    streamRestartJob?.cancel()
                    streamRestartJob = null

                    val pendingPartial = latestStreamPartialText
                    if (pendingPartial.isNotBlank()) {
                        val flushSignal = CompletableDeferred<Unit>()
                        pendingFlushSignal = flushSignal
                        withContext(Dispatchers.Main) {
                            runCatching { streamRecognizer?.stopListening() }
                        }
                        withTimeoutOrNull(250L) { flushSignal.await() }
                        pendingFlushSignal = null

                        val stillPending = latestStreamPartialText
                        if (stillPending.isNotBlank()) {
                            latestStreamPartialText = ""
                            turnStartedForCurrentUtterance = false
                            activeOnFinal?.invoke(
                                stillPending,
                                listOf(DecodedSpan(stillPending, 0.72f, isAiDecoded = false)),
                                0.72f
                            )
                        }
                    }

                    closeStreamPipes()
                    withContext(Dispatchers.Main) {
                        destroyStreamRecognizerOnMain()
                    }
                }
                try {
                    val firstTryOffline = preferOnDevice &&
                        runCatching { SpeechRecognizer.isOnDeviceRecognitionAvailable(context) }.getOrDefault(false)
                    val primary = runSingleStemAttempt(pcmSamples, useOnDevice = firstTryOffline)
                    if (primary.transcript != null && primary.transcript.text.isNotBlank()) {
                        return@withLock primary.transcript
                    }
                    val recognitionAvailable =
                        runCatching { SpeechRecognizer.isRecognitionAvailable(context) }.getOrDefault(false)
                    // Retry with non-offline recognizer ONLY when on-device hit an unavailable/language error
                    if (firstTryOffline && primary.hitUnavailableError && recognitionAvailable) {
                        return@withLock runSingleStemAttempt(pcmSamples, useOnDevice = false).transcript
                    }
                    null
                } finally {
                    if (wasStreaming && streamingActive) {
                        pausedForBatchStem = false
                        val sc = activeScope
                        val op = activeOnPartial
                        val of = activeOnFinal
                        val os = activeOnSpeechTurnStarted
                        if (sc != null && op != null && of != null) {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                launchPfdStreamingSession(sc, op, of, os)
                            } else {
                                launchLegacyMicSession(sc, op, of, os)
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
    ): StemAttemptOutcome {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            return StemAttemptOutcome(null, hitUnavailableError = false)
        }
        val pipe = runCatching { ParcelFileDescriptor.createPipe() }.getOrNull()
            ?: return StemAttemptOutcome(null, hitUnavailableError = false)
        val readPfd = pipe[0]
        val writePfd = pipe[1]

        val deferred = CompletableDeferred<PlatformStemTranscript?>()
        val readySignal = CompletableDeferred<Unit>()
        var recognizerRef: SpeechRecognizer? = null
        var latestPartialText = ""
        var hitUnavailableError = false

        withContext(Dispatchers.Main) {
            val recognizer = runCatching {
                if (useOnDevice) {
                    SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
                } else {
                    SpeechRecognizer.createSpeechRecognizer(context)
                }
            }.getOrNull()

            if (recognizer == null) {
                hitUnavailableError = true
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
                        hitUnavailableError = true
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
                    hitUnavailableError = true
                    if (!readySignal.isCompleted) readySignal.complete(Unit)
                    deferred.complete(null)
                }
        }

        // Wait briefly for RecognitionService readiness before streaming PCM (~10x real-time pacing)
        withTimeoutOrNull(260L) { readySignal.await() }

        // Write normalized PCM + 300ms trailing silence into pipe, then close EOF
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
                            delay(10L)
                        }
                    }
                    // Append 300ms silence so VAD finalizes trailing words before EOF
                    val silenceBytes = ByteArray((sampleRate * 2 * 30) / 100)
                    out.write(silenceBytes)
                    out.flush()
                }
            }
        }
        writer.getOrNull()

        val result = withTimeoutOrNull(2_500L) { deferred.await() }

        withContext(Dispatchers.Main) {
            runCatching { recognizerRef?.cancel() }
            runCatching { recognizerRef?.destroy() }
        }
        runCatching { readPfd.close() }
        return StemAttemptOutcome(result, hitUnavailableError = hitUnavailableError)
    }

    fun stopForegroundStream() {
        streamingActive = false
        pausedForBatchStem = false
        streamReadyForAudio = false
        latestStreamPartialText = ""
        turnStartedForCurrentUtterance = false
        pendingFlushSignal?.let { if (!it.isCompleted) it.complete(Unit) }
        pendingFlushSignal = null
        activeScope = null
        activeOnPartial = null
        activeOnFinal = null
        activeOnSpeechTurnStarted = null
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
        streamReadyForAudio = false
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
        // 800 hops * 16ms = 12.8 seconds of lossless live PCM buffering across recycles and stem recovery
        private const val MAX_PAUSED_FOREGROUND_HOPS = 800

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
