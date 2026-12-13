package com.echelon.isolation.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import com.echelon.isolation.device.Pixel11ProOptimizer
import com.echelon.isolation.model.MicDirectionPreset
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class SingleMicCaptureEngine(
    private val pixelOptimizer: Pixel11ProOptimizer,
    private val sampleRate: Int = 16000,
    private val hopSize: Int = 256
) {
    @Volatile
    private var activeRecord: AudioRecord? = null
    private var captureJob: Job? = null

    @Volatile
    var activeAudioSourceName: String = "Standby"
        private set

    @Volatile
    var isUsingUnprocessedSource: Boolean = false
        private set

    @SuppressLint("MissingPermission")
    fun start(
        scope: CoroutineScope,
        preferUnprocessed: Boolean,
        micDirectionPreset: MicDirectionPreset,
        isForegroundLocked: Boolean,
        onHopCaptured: (ShortArray) -> Unit,
        onError: (String) -> Unit
    ): Boolean {
        stop()

        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(hopSize * 8)

        val candidates = pixelOptimizer.selectPreferredAudioSources(preferUnprocessed)
        var createdRecord: AudioRecord? = null
        var chosenSource = MediaRecorder.AudioSource.MIC

        for (source in candidates) {
            val attempt = runCatching {
                AudioRecord(
                    source,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf * 2
                )
            }.getOrNull()

            if (attempt != null && attempt.state == AudioRecord.STATE_INITIALIZED) {
                createdRecord = attempt
                chosenSource = source
                break
            } else {
                runCatching { attempt?.release() }
            }
        }

        if (createdRecord == null) {
            isUsingUnprocessedSource = false
            onError("Unable to initialize single-microphone AudioRecord on this device.")
            return false
        }

        isUsingUnprocessedSource = chosenSource == MediaRecorder.AudioSource.UNPROCESSED
        activeAudioSourceName = when (chosenSource) {
            MediaRecorder.AudioSource.UNPROCESSED -> "Pixel Unprocessed Mic"
            MediaRecorder.AudioSource.VOICE_RECOGNITION -> "Voice Recognition Mic"
            else -> "Standard Mic"
        }

        if (chosenSource == MediaRecorder.AudioSource.UNPROCESSED) {
            // Ensure stock HAL AGC/NS do not suppress distant conversations prior to separation
            runCatching {
                if (NoiseSuppressor.isAvailable()) {
                    NoiseSuppressor.create(createdRecord.audioSessionId)?.apply {
                        enabled = false
                        release()
                    }
                }
                if (AutomaticGainControl.isAvailable()) {
                    AutomaticGainControl.create(createdRecord.audioSessionId)?.apply {
                        enabled = false
                        release()
                    }
                }
            }
        }

        pixelOptimizer.applyMicrophoneDirection(
            audioRecord = createdRecord,
            preset = micDirectionPreset,
            isForegroundLocked = isForegroundLocked
        )

        activeRecord = createdRecord
        captureJob = scope.launch(Dispatchers.Default) {
            val hopBuffer = ShortArray(hopSize)
            try {
                createdRecord.startRecording()
                while (isActive) {
                    var offset = 0
                    while (offset < hopSize && isActive) {
                        val read = createdRecord.read(
                            hopBuffer,
                            offset,
                            hopSize - offset,
                            AudioRecord.READ_BLOCKING
                        )
                        if (read > 0) {
                            offset += read
                        } else if (read < 0) {
                            break
                        }
                    }
                    if (offset == hopSize) {
                        onHopCaptured(hopBuffer.copyOf())
                    }
                }
            } catch (t: Throwable) {
                if (isActive) {
                    onError("Microphone capture interrupted: ${t.message ?: "unknown error"}")
                }
            } finally {
                runCatching { createdRecord.stop() }
                runCatching { createdRecord.release() }
                if (activeRecord === createdRecord) {
                    activeRecord = null
                }
                isUsingUnprocessedSource = false
                activeAudioSourceName = "Standby"
            }
        }
        return true
    }

    fun updateMicDirection(preset: MicDirectionPreset, isForegroundLocked: Boolean) {
        val record = activeRecord ?: return
        pixelOptimizer.applyMicrophoneDirection(record, preset, isForegroundLocked)
    }

    fun stop() {
        captureJob?.cancel()
        captureJob = null
        activeRecord?.let { rec ->
            runCatching { rec.stop() }
            runCatching { rec.release() }
        }
        activeRecord = null
        isUsingUnprocessedSource = false
        activeAudioSourceName = "Standby"
    }
}
