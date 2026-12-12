package com.echelon.isolation.device

import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.MicrophoneDirection
import android.os.Build
import android.os.PowerManager
import com.echelon.isolation.model.MicDirectionPreset
import com.echelon.isolation.model.PixelHardwareProfile

data class OutputAudioRoute(
    val isConnected: Boolean,
    val isLeAudio: Boolean,
    val label: String?
)

class Pixel11ProOptimizer(private val context: Context) {

    private val audioManager: AudioManager? =
        context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val powerManager: PowerManager? =
        context.getSystemService(Context.POWER_SERVICE) as? PowerManager

    fun inspectHardwareProfile(
        baseBatchIntervalSec: Int,
        geminiNanoStatusLabel: String,
        isGeminiNanoAvailable: Boolean
    ): PixelHardwareProfile {
        val manufacturer = Build.MANUFACTURER.orEmpty()
        val model = Build.MODEL.orEmpty()
        val socModel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Build.SOC_MODEL.orEmpty()
        } else {
            ""
        }

        val isPixel = isPixelDevice(manufacturer, model)
        val isPixel11Pro = isPixel11ProOrTensorG6(manufacturer, model, socModel)
        val supportsUnprocessed = supportsUnprocessedSource()
        val hasStrongBox = hasStrongBoxFeature()
        val outputRoute = detectConnectedOutputRoute()
        val thermalStatus = readThermalStatus()
        val headroom = readThermalHeadroom()

        return PixelHardwareProfile(
            manufacturer = manufacturer.ifBlank { "Android" },
            model = model.ifBlank { "Device" },
            socModel = socModel,
            isPixelDevice = isPixel,
            isPixel11ProOrTensorG6 = isPixel11Pro,
            supportsUnprocessedAudio = supportsUnprocessed,
            hasStrongBoxTitanM = hasStrongBox,
            geminiNanoStatusLabel = geminiNanoStatusLabel,
            isGeminiNanoAvailable = isGeminiNanoAvailable,
            connectedOutputLabel = outputRoute.label,
            isHeadphoneConnected = outputRoute.isConnected,
            isLeAudioConnected = outputRoute.isLeAudio,
            thermalStatusLabel = thermalStatusLabel(thermalStatus),
            thermalHeadroom = headroom,
            effectiveBatchIntervalSec = computeEffectiveBatchIntervalSec(
                baseIntervalSec = baseBatchIntervalSec,
                thermalStatus = thermalStatus,
                thermalHeadroom = headroom
            )
        )
    }

    fun selectPreferredAudioSources(preferUnprocessed: Boolean): List<Int> {
        val sources = mutableListOf<Int>()
        if (preferUnprocessed && supportsUnprocessedSource() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            sources.add(MediaRecorder.AudioSource.UNPROCESSED)
        }
        sources.add(MediaRecorder.AudioSource.VOICE_RECOGNITION)
        sources.add(MediaRecorder.AudioSource.MIC)
        return sources.distinct()
    }

    fun applyMicrophoneDirection(
        audioRecord: AudioRecord,
        preset: MicDirectionPreset,
        isForegroundLocked: Boolean
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val direction = when (preset) {
            MicDirectionPreset.AWAY_FACING_CROWD -> MicrophoneDirection.MIC_DIRECTION_AWAY_FROM_USER
            MicDirectionPreset.TOWARDS_USER -> MicrophoneDirection.MIC_DIRECTION_TOWARDS_USER
            MicDirectionPreset.OMNI -> MicrophoneDirection.MIC_DIRECTION_UNSPECIFIED
        }
        val fieldDimension = computePreferredFieldDimension(
            isForegroundLocked = isForegroundLocked,
            preset = preset
        )
        runCatching {
            audioRecord.setPreferredMicrophoneDirection(direction)
            audioRecord.setPreferredMicrophoneFieldDimension(fieldDimension)
        }
    }

    fun supportsUnprocessedSource(): Boolean {
        val prop = runCatching {
            audioManager?.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED)
        }.getOrNull()
        return prop.equals("true", ignoreCase = true)
    }

    fun hasStrongBoxFeature(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching {
                context.packageManager.hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE)
            }.getOrDefault(false)
        } else {
            false
        }
    }

    fun detectConnectedOutputRoute(): OutputAudioRoute {
        val devices = runCatching {
            audioManager?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        }.getOrNull() ?: return OutputAudioRoute(false, false, null)

        var leAudioLabel: String? = null
        var btLabel: String? = null
        var usbOrWiredLabel: String? = null

        for (device in devices) {
            val type = device.type
            val productName = device.productName?.toString()?.takeIf { it.isNotBlank() }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                (type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                    type == AudioDeviceInfo.TYPE_BLE_SPEAKER ||
                    type == AudioDeviceInfo.TYPE_BLE_BROADCAST)
            ) {
                leAudioLabel = productName ?: "LE Audio Earbuds"
            } else if (type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
            ) {
                btLabel = productName ?: "Bluetooth Audio"
            } else if (type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                type == AudioDeviceInfo.TYPE_USB_DEVICE ||
                type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES
            ) {
                usbOrWiredLabel = productName ?: "Wired / USB-C Audio"
            }
        }

        return when {
            leAudioLabel != null -> OutputAudioRoute(true, true, leAudioLabel)
            usbOrWiredLabel != null -> OutputAudioRoute(true, false, usbOrWiredLabel)
            btLabel != null -> OutputAudioRoute(true, false, btLabel)
            else -> OutputAudioRoute(false, false, null)
        }
    }

    fun readThermalStatus(): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return 0
        return runCatching { powerManager?.currentThermalStatus ?: 0 }.getOrDefault(0)
    }

    fun readThermalHeadroom(): Float {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return 0.5f
        val value = runCatching { powerManager?.getThermalHeadroom(5) ?: Float.NaN }.getOrDefault(Float.NaN)
        return if (value.isNaN() || value < 0f) 0.5f else value
    }

    companion object {
        fun isPixelDevice(manufacturer: String, model: String): Boolean {
            return manufacturer.contains("google", ignoreCase = true) ||
                model.contains("pixel", ignoreCase = true)
        }

        fun isPixel11ProOrTensorG6(
            manufacturer: String,
            model: String,
            socModel: String
        ): Boolean {
            val isGoogle = manufacturer.contains("google", ignoreCase = true)
            val isPixel11 = model.contains("pixel 11", ignoreCase = true)
            val isTensorG6 = socModel.contains("tensor g6", ignoreCase = true) ||
                socModel.contains("gs601", ignoreCase = true) ||
                socModel.contains("laguna", ignoreCase = true)
            return (isGoogle && isPixel11) || isTensorG6
        }

        fun computePreferredFieldDimension(
            isForegroundLocked: Boolean,
            preset: MicDirectionPreset
        ): Float {
            return when {
                preset == MicDirectionPreset.OMNI -> 0.0f
                isForegroundLocked -> 0.65f
                else -> 0.25f
            }
        }

        fun computeEffectiveBatchIntervalSec(
            baseIntervalSec: Int,
            thermalStatus: Int,
            thermalHeadroom: Float
        ): Int {
            val clampedBase = baseIntervalSec.coerceIn(4, 10)
            return when {
                thermalStatus >= 3 || thermalHeadroom >= 0.95f -> (clampedBase + 4).coerceAtMost(12)
                thermalStatus >= 2 || thermalHeadroom >= 0.85f -> (clampedBase + 2).coerceAtMost(10)
                else -> clampedBase
            }
        }

        fun thermalStatusLabel(status: Int): String = when (status) {
            0 -> "Cool"
            1 -> "Warm"
            2 -> "Moderate"
            3 -> "Elevated"
            else -> "Throttled"
        }
    }
}
