package com.echelon.isolation.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import com.echelon.isolation.R
import com.echelon.isolation.dsp.WavEncoder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class ExternalSpeakerState(
    val isPlaying: Boolean = false,
    val targetDeviceLabel: String = "External Bluetooth / Media Speaker",
    val isExternalSpeakerDetected: Boolean = false
)

/**
 * Streams the bundled realistic spoken multi-conversation + café music WAV test fixture
 * out to a connected external Bluetooth/USB speaker (or loudspeaker fallback) so Echelon's
 * real microphone pipeline can be tested acoustically in a room.
 */
class ExternalSpeakerTestPlayer(
    private val context: Context,
    private val sampleRate: Int = 16000
) {
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    private val _state = MutableStateFlow(computeDeviceState(isPlaying = false))
    val state: StateFlow<ExternalSpeakerState> = _state.asStateFlow()

    private var playJob: Job? = null

    private fun computeDeviceState(isPlaying: Boolean): ExternalSpeakerState {
        val device = findPreferredExternalSpeaker()
        return if (device != null) {
            ExternalSpeakerState(
                isPlaying = isPlaying,
                targetDeviceLabel = device.productName?.toString()?.takeIf { it.isNotBlank() }
                    ?: "External Bluetooth/USB Speaker",
                isExternalSpeakerDetected = true
            )
        } else {
            ExternalSpeakerState(
                isPlaying = isPlaying,
                targetDeviceLabel = "Device Media Output (pair BT speaker recommended)",
                isExternalSpeakerDetected = false
            )
        }
    }

    fun refreshDeviceState(isPlaying: Boolean = _state.value.isPlaying): ExternalSpeakerState {
        val updated = computeDeviceState(isPlaying)
        _state.value = updated
        return updated
    }

    fun togglePlay(scope: CoroutineScope) {
        if (_state.value.isPlaying) {
            stop()
            return
        }
        val preferred = findPreferredExternalSpeaker()
        refreshDeviceState(isPlaying = true)

        playJob = scope.launch(Dispatchers.IO) {
            var track: AudioTrack? = null
            try {
                val wavBytes = context.resources.openRawResource(R.raw.echelon_external_speaker_test)
                    .use { it.readBytes() }
                val pcm = WavEncoder.decodeFromBytes(wavBytes)
                if (pcm.isEmpty()) return@launch

                val minBuf = AudioTrack.getMinBufferSize(
                    sampleRate,
                    AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(2048)

                track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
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

                if (preferred != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    runCatching { track.preferredDevice = preferred }
                }

                track.play()
                var offset = 0
                val chunk = 1024
                while (isActive && offset < pcm.size) {
                    val count = minOf(chunk, pcm.size - offset)
                    val written = track.write(pcm, offset, count)
                    if (written <= 0) break
                    offset += written
                }
            } catch (_: Throwable) {
                // Stop cleanly
            } finally {
                runCatching { track?.stop() }
                runCatching { track?.release() }
                refreshDeviceState(isPlaying = false)
            }
        }
    }

    fun stop() {
        playJob?.cancel()
        playJob = null
        refreshDeviceState(isPlaying = false)
    }

    private fun findPreferredExternalSpeaker(): AudioDeviceInfo? {
        val devices = runCatching {
            audioManager?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        }.getOrNull() ?: return null

        // Prioritize Bluetooth A2DP / BLE external speakers, then USB/HDMI external audio
        val externalTypes = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(AudioDeviceInfo.TYPE_BLE_SPEAKER)
                add(AudioDeviceInfo.TYPE_BLE_HEADSET)
            }
            add(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)
            add(AudioDeviceInfo.TYPE_USB_DEVICE)
            add(AudioDeviceInfo.TYPE_USB_HEADSET)
            add(AudioDeviceInfo.TYPE_AUX_LINE)
            add(AudioDeviceInfo.TYPE_HDMI)
        }

        for (type in externalTypes) {
            val match = devices.firstOrNull { it.type == type }
            if (match != null) return match
        }
        return null
    }
}
