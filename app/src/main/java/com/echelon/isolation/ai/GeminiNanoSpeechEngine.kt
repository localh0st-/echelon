package com.echelon.isolation.ai

import android.content.Context
import android.media.AudioFormat
import android.os.ParcelFileDescriptor
import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.common.audio.AudioSource
import com.google.mlkit.genai.speechrecognition.SpeechRecognition
import com.google.mlkit.genai.speechrecognition.SpeechRecognizer
import com.google.mlkit.genai.speechrecognition.SpeechRecognizerOptions
import com.google.mlkit.genai.speechrecognition.SpeechRecognizerResponse
import com.google.mlkit.genai.speechrecognition.speechRecognizerOptions
import com.google.mlkit.genai.speechrecognition.speechRecognizerRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

class GeminiNanoSpeechEngine(private val context: Context) {

    private val _statusLabel = MutableStateFlow("Checking AICore...")
    val statusLabel: StateFlow<String> = _statusLabel.asStateFlow()

    private val _isAvailable = MutableStateFlow(false)
    val isAvailable: StateFlow<Boolean> = _isAvailable.asStateFlow()

    private val _isAdvancedNanoMode = MutableStateFlow(false)
    val isAdvancedNanoMode: StateFlow<Boolean> = _isAdvancedNanoMode.asStateFlow()

    private var activeRecognizer: SpeechRecognizer? = null
    private var streamingJob: Job? = null
    private var writerJob: Job? = null
    private var pcmChannel: Channel<ByteArray>? = null
    private var activeReadPfd: ParcelFileDescriptor? = null
    private var activeWritePfd: ParcelFileDescriptor? = null
    private val oneShotMutex = Mutex()

    suspend fun initializeAndWarmup(): Boolean = withContext(Dispatchers.IO) {
        val advancedClient = createClient(SpeechRecognizerOptions.Mode.MODE_ADVANCED)
        if (advancedClient != null) {
            val status = runCatching { advancedClient.checkStatus() }.getOrDefault(FeatureStatus.UNAVAILABLE)
            when (status) {
                FeatureStatus.AVAILABLE -> {
                    runCatching { advancedClient.warmup() }
                    activeRecognizer = advancedClient
                    _isAdvancedNanoMode.value = true
                    _isAvailable.value = true
                    _statusLabel.value = "Gemini Nano v4 Ready"
                    return@withContext true
                }
                FeatureStatus.DOWNLOADABLE, FeatureStatus.DOWNLOADING -> {
                    _isAdvancedNanoMode.value = true
                    _statusLabel.value = "Nano Downloading..."
                    val downloaded = attemptDownload(advancedClient)
                    if (downloaded) {
                        runCatching { advancedClient.warmup() }
                        activeRecognizer = advancedClient
                        _isAvailable.value = true
                        _statusLabel.value = "Gemini Nano v4 Ready"
                        return@withContext true
                    }
                    runCatching { advancedClient.close() }
                }
                else -> runCatching { advancedClient.close() }
            }
        }

        val basicClient = createClient(SpeechRecognizerOptions.Mode.MODE_BASIC)
        if (basicClient != null) {
            val status = runCatching { basicClient.checkStatus() }.getOrDefault(FeatureStatus.UNAVAILABLE)
            if (status == FeatureStatus.AVAILABLE) {
                runCatching { basicClient.warmup() }
                activeRecognizer = basicClient
                _isAdvancedNanoMode.value = false
                _isAvailable.value = true
                _statusLabel.value = "AICore On-Device ASR"
                return@withContext true
            }
            if (status == FeatureStatus.DOWNLOADABLE || status == FeatureStatus.DOWNLOADING) {
                _statusLabel.value = "AICore Downloading..."
                if (attemptDownload(basicClient)) {
                    runCatching { basicClient.warmup() }
                    activeRecognizer = basicClient
                    _isAdvancedNanoMode.value = false
                    _isAvailable.value = true
                    _statusLabel.value = "AICore On-Device ASR"
                    return@withContext true
                }
            }
            runCatching { basicClient.close() }
        }

        _isAdvancedNanoMode.value = false
        _isAvailable.value = false
        _statusLabel.value = "Platform On-Device ASR"
        false
    }

    private fun createClient(mode: Int): SpeechRecognizer? {
        return runCatching {
            val options = speechRecognizerOptions {
                locale = Locale.getDefault()
                preferredMode = mode
            }
            SpeechRecognition.getClient(options)
        }.getOrNull()
    }

    private suspend fun attemptDownload(recognizer: SpeechRecognizer): Boolean {
        return withTimeoutOrNull(18_000L) {
            var completed = false
            runCatching {
                recognizer.download().collect { status ->
                    when (status) {
                        is DownloadStatus.DownloadCompleted -> completed = true
                        is DownloadStatus.DownloadFailed -> completed = false
                        is DownloadStatus.DownloadProgress -> {
                            _statusLabel.value = "Nano Model (${status.totalBytesDownloaded / (1024 * 1024)} MB)"
                        }
                        else -> Unit
                    }
                }
            }
            completed
        } ?: false
    }

    fun startForegroundPcmStream(
        scope: CoroutineScope,
        onPartial: (String) -> Unit,
        onFinal: (text: String, confidenceHint: Float) -> Unit,
        onFallbackRequired: (String) -> Unit
    ): Boolean {
        val recognizer = activeRecognizer ?: return false
        stopForegroundPcmStream()

        val pipe = runCatching { ParcelFileDescriptor.createPipe() }.getOrNull() ?: return false
        val readPfd = pipe[0]
        val writePfd = pipe[1]
        activeReadPfd = readPfd
        activeWritePfd = writePfd

        val channel = Channel<ByteArray>(capacity = 64)
        pcmChannel = channel

        val audioFormat = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(16000)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()

        writerJob = scope.launch(Dispatchers.IO) {
            val stream = ParcelFileDescriptor.AutoCloseOutputStream(writePfd)
            try {
                for (chunk in channel) {
                    stream.write(chunk)
                    stream.flush()
                }
            } catch (_: Throwable) {
                // Pipe closed on stop
            } finally {
                runCatching { stream.close() }
            }
        }

        streamingJob = scope.launch(Dispatchers.IO) {
            try {
                val request = speechRecognizerRequest {
                    audioSource = AudioSource.fromPfd(
                        readPfd,
                        AudioSource.Mode.STREAMING,
                        audioFormat
                    )
                    recognitionOptions {
                        enableWordTiming = true
                    }
                }

                recognizer.startRecognition(request).collect { response ->
                    when (response) {
                        is SpeechRecognizerResponse.PartialTextResponse -> {
                            val text = response.text.trim()
                            if (text.isNotEmpty()) {
                                onPartial(text)
                            }
                        }
                        is SpeechRecognizerResponse.FinalTextResponse -> {
                            val text = response.text.trim()
                            if (text.isNotEmpty()) {
                                val conf = if (response.wordTimings.isNotEmpty()) 0.90f else 0.84f
                                onFinal(text, conf)
                            }
                        }
                        is SpeechRecognizerResponse.ErrorResponse -> {
                            onFallbackRequired(response.e.message ?: "AICore stream error")
                        }
                        is SpeechRecognizerResponse.AudioLevelResponse -> Unit
                        is SpeechRecognizerResponse.CompletedResponse -> Unit
                    }
                }
            } catch (t: Throwable) {
                if (isActive) {
                    onFallbackRequired(t.message ?: "AICore recognition interrupted")
                }
            } finally {
                runCatching { readPfd.close() }
            }
        }

        return true
    }

    fun offerIsolatedForegroundPcm(pcmHop: ShortArray) {
        val ch = pcmChannel ?: return
        val bytes = ByteArray(pcmHop.size * 2)
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        for (sample in pcmHop) {
            bb.putShort(sample)
        }
        ch.trySend(bytes)
    }

    fun stopForegroundPcmStream() {
        pcmChannel?.close()
        pcmChannel = null
        writerJob?.cancel()
        writerJob = null
        streamingJob?.cancel()
        streamingJob = null
        runCatching { activeRecognizer }
        runCatching { activeWritePfd?.close() }
        runCatching { activeReadPfd?.close() }
        activeWritePfd = null
        activeReadPfd = null
    }

    suspend fun transcribeStemFile(wavFile: File): String? = withContext(Dispatchers.IO) {
        val recognizer = activeRecognizer ?: return@withContext null
        if (!wavFile.exists() || wavFile.length() < 128L) return@withContext null

        oneShotMutex.withLock {
            withTimeoutOrNull(4_500L) {
                var bestText: String? = null
                runCatching {
                    val request = speechRecognizerRequest {
                        audioSource = AudioSource.fromFile(wavFile)
                        recognitionOptions {
                            enableWordTiming = true
                        }
                    }
                    recognizer.startRecognition(request).collect { response ->
                        when (response) {
                            is SpeechRecognizerResponse.PartialTextResponse -> {
                                if (response.text.isNotBlank()) bestText = response.text.trim()
                            }
                            is SpeechRecognizerResponse.FinalTextResponse -> {
                                if (response.text.isNotBlank()) bestText = response.text.trim()
                            }
                            else -> Unit
                        }
                    }
                }
                bestText
            }
        }
    }

    fun release() {
        stopForegroundPcmStream()
        runCatching { activeRecognizer?.close() }
        activeRecognizer = null
    }
}
