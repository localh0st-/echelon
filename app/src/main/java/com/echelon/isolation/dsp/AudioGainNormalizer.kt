package com.echelon.isolation.dsp

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.sqrt

object AudioGainNormalizer {

    /**
     * Normalizes separated speech stems so mid-field and far-field isolated voices
     * sit at an optimal level (~ -3.5 dBFS peak) for on-device ASR VAD and ear playback,
     * without amplifying pure silence into loud hiss.
     */
    fun normalizeSpeechStem(
        pcm: ShortArray,
        targetPeak: Float = 21800f,
        maxGain: Float = 10.0f,
        silenceFloorDb: Float = -54f
    ): ShortArray {
        if (pcm.isEmpty()) return pcm

        var peak = 0
        var sumSq = 0.0
        for (s in pcm) {
            val a = abs(s.toInt())
            if (a > peak) peak = a
            val norm = s / 32768.0
            sumSq += norm * norm
        }

        val rms = sqrt(sumSq / pcm.size).toFloat()
        val rmsDb = 20f * log10(rms + 1e-6f)
        if (rmsDb < silenceFloorDb || peak < 80) {
            return pcm.copyOf()
        }

        val rawGain = targetPeak / peak.toFloat()
        val gain = rawGain.coerceIn(1.0f, maxGain)
        if (gain <= 1.05f) {
            return pcm.copyOf()
        }

        return ShortArray(pcm.size) { i ->
            val amplified = pcm[i] * gain
            softLimit(amplified).roundToInt().coerceIn(-32768, 32767).toShort()
        }
    }

    private fun softLimit(sample: Float): Float {
        val threshold = 26000f
        val absVal = abs(sample)
        if (absVal <= threshold) return sample
        val sign = if (sample >= 0f) 1f else -1f
        val excess = (absVal - threshold) / (32767f - threshold)
        val compressed = threshold + (32767f - threshold) * (excess / (1f + excess))
        return sign * compressed
    }
}
