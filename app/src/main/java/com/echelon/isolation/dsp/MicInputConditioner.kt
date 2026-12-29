package com.echelon.isolation.dsp

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * DC-blocking high-pass filter and wide-dynamic-range makeup gain conditioner
 * for single-microphone input hops (especially Pixel AudioSource.UNPROCESSED where
 * 94 dB SPL calibration leaves conversational speech around -50 to -60 dBFS).
 */
class MicInputConditioner(
    private val targetSpeechDb: Float = -17.0f,
    private val noiseGateFloorDb: Float = -68.0f
) {
    private var prevInput = 0f
    private var prevHighPass = 0f
    private var smoothedGain = 1.0f

    @Volatile
    var currentGainDb: Float = 0f
        private set

    fun reset() {
        prevInput = 0f
        prevHighPass = 0f
        smoothedGain = 1.0f
        currentGainDb = 0f
    }

    fun processHop(
        rawHop: ShortArray,
        isUnprocessedSource: Boolean
    ): ShortArray {
        if (rawHop.isEmpty()) return rawHop

        val hp = FloatArray(rawHop.size)
        var sumSq = 0.0
        var peak = 0f

        for (i in rawHop.indices) {
            val x = rawHop[i] / 32768f
            // 1st-order ~55 Hz @ 16 kHz high-pass / DC blocker
            val y = x - prevInput + 0.978f * prevHighPass
            prevInput = x
            prevHighPass = y
            hp[i] = y
            sumSq += y * y
            val ay = abs(y)
            if (ay > peak) peak = ay
        }

        val rms = sqrt(sumSq / rawHop.size).toFloat()
        val rmsDb = 20f * log10(rms + 1e-6f)
        val maxGain = if (isUnprocessedSource) 22.0f else 6.0f

        if (rmsDb > noiseGateFloorDb && peak > 1e-5f) {
            val desiredDb = targetSpeechDb - rmsDb
            var desiredGain = 10f.pow(desiredDb / 20f).coerceIn(1.0f, maxGain)
            val safePeakGain = (0.85f / peak).coerceAtLeast(1.0f)
            if (desiredGain > safePeakGain) {
                desiredGain = safePeakGain
            }
            // Fast release prevents clipping on loud speech; brisk onset attack catches opening syllables (~50ms)
            smoothedGain = if (desiredGain < smoothedGain) {
                0.65f * smoothedGain + 0.35f * desiredGain
            } else {
                0.78f * smoothedGain + 0.22f * desiredGain
            }
        } else {
            // Gently decay toward unity in deep silence so thermal floor isn't boosted into hiss
            smoothedGain = (0.97f * smoothedGain + 0.03f * 1.0f).coerceAtLeast(1.0f)
        }

        currentGainDb = (20f * log10(smoothedGain)).coerceIn(0f, 30f)

        return ShortArray(rawHop.size) { i ->
            val scaledPcm = hp[i] * 32768f * smoothedGain
            softLimit(scaledPcm).roundToInt().coerceIn(-32768, 32767).toShort()
        }
    }

    private fun softLimit(sample: Float): Float {
        val threshold = 26500f
        val absVal = abs(sample)
        if (absVal <= threshold) return sample
        val sign = if (sample >= 0f) 1f else -1f
        val excess = (absVal - threshold) / (32767f - threshold)
        val compressed = threshold + (32767f - threshold) * (excess / (1f + excess))
        return sign * compressed
    }
}
