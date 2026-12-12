package com.echelon.isolation.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import com.echelon.isolation.device.Pixel11ProOptimizer
import com.echelon.isolation.dsp.WavEncoder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File

class IsolatedAudioPlayer(
    private val pixelOptimizer: Pixel11ProOptimizer,
    private val sampleRate: Int = 16000
) {
    private val _playingUtteranceId = MutableStateFlow<String?>(null)
    val playingUtteranceId: StateFlow<String?> = _playingUtteranceId.asStateFlow()

    private var stemJob: Job? = null
    private var liveTrack: AudioTrack? = null

    fun playStem(
        scope: CoroutineScope,
        utteranceId: String,
        wavPath: String
    ) {
        if (_playingUtteranceId.value == utteranceId) {
            stopStemPlayback()
            return
        }
        stopStemPlayback()

        val file = File(wavPath)
        if (!file.exists()) return

        _playingUtteranceId.value = utteranceId
        stemJob = scope.launch(Dispatchers.IO) {
            var track: AudioTrack? = null
            try {
                val pcm = WavEncoder.readFromFile(file)
                if (pcm.isEmpty()) return@launch

                val minBuf = AudioTrack.getMinBufferSize(
                    sampleRate,
                    AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(1024)

                track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(sampleRate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .build()
                    )
                    .setBufferSizeInBytes(minBuf * 2)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()

                track.play()
                var offset = 0
                val chunk = 512
                while (isActive && offset < pcm.size) {
                    val count = minOf(chunk, pcm.size - offset)
                    val written = track.write(pcm, offset, count)
                    if (written <= 0) break
                    offset += written
                }
                if (isActive) {
                    val tailMs = (minBuf * 1000L) / (sampleRate * 2L)
                    kotlinx.coroutines.delay(tailMs.coerceIn(60L, 240L))
                }
            } catch (_: Throwable) {
                // Ignore playback interruption
            } finally {
                runCatching { track?.stop() }
                runCatching { track?.release() }
                if (_playingUtteranceId.value == utteranceId) {
                    _playingUtteranceId.value = null
                }
            }
        }
    }

    fun stopStemPlayback() {
        stemJob?.cancel()
        stemJob = null
        _playingUtteranceId.value = null
    }

    fun writeLiveForegroundIfHeadphonesConnected(pcmHop: ShortArray): Boolean {
        val route = pixelOptimizer.detectConnectedOutputRoute()
        if (!route.isConnected) {
            stopLiveMonitoring()
            return false
        }

        val track = ensureLiveTrack() ?: return false
        runCatching {
            track.write(pcmHop, 0, pcmHop.size, AudioTrack.WRITE_NON_BLOCKING)
        }
        return true
    }

    private fun ensureLiveTrack(): AudioTrack? {
        liveTrack?.let { return it }
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(512)

        val builder = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build()
            )
            .setBufferSizeInBytes(minBuf)
            .setTransferMode(AudioTrack.MODE_STREAM)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
        }

        return runCatching {
            builder.build().also {
                it.play()
                liveTrack = it
            }
        }.getOrNull()
    }

    fun stopLiveMonitoring() {
        liveTrack?.let { track ->
            runCatching { track.stop() }
            runCatching { track.release() }
        }
        liveTrack = null
    }

    fun release() {
        stopStemPlayback()
        stopLiveMonitoring()
    }
}
