package com.echelon.isolation.dsp

import kotlin.math.log10
import kotlin.math.roundToInt

data class VoicePeelResult(
    val peeledBackgroundPcm: ShortArray,
    val peelAttenuationDb: Float
)

/**
 * Time-Domain Inverse-Wave Voice Peeler.
 *
 * Uses a fast short-tap NLMS filter to phase- and gain-align the isolated foreground voice
 * estimate inside the raw microphone mixture, synthesizing its exact anti-phase wave and
 * subtracting it out so quieter background conversations stand out cleanly for batch decoding.
 */
class VoicePeelCanceller(
    private val numTaps: Int = 32,
    private val stepSize: Float = 0.24f,
    private val regularization: Float = 1e-4f,
    private val leakage: Float = 0.9995f
) {
    private val weights = FloatArray(numTaps)
    private val fgDelayLine = FloatArray(numTaps)
    private var smoothedPeelDb = 0f

    fun reset() {
        weights.fill(0f)
        fgDelayLine.fill(0f)
        smoothedPeelDb = 0f
    }

    fun peelForegroundFromMix(
        mixHop: ShortArray,
        foregroundEstimateHop: ShortArray,
        adaptWeights: Boolean = true
    ): VoicePeelResult {
        val len = minOf(mixHop.size, foregroundEstimateHop.size)
        val out = ShortArray(len)

        var mixEnergy = 1e-8f
        var peeledEnergy = 1e-8f

        for (n in 0 until len) {
            val m = mixHop[n] / 32768f
            val f = foregroundEstimateHop[n] / 32768f

            for (k in (numTaps - 1) downTo 1) {
                fgDelayLine[k] = fgDelayLine[k - 1]
            }
            fgDelayLine[0] = f

            var fgMatched = 0f
            var tapPower = regularization
            for (k in 0 until numTaps) {
                val fk = fgDelayLine[k]
                fgMatched += weights[k] * fk
                tapPower += fk * fk
            }

            // Subtract phase-matched foreground waveform; gate subtraction & weight updates during pauses
            val peeled = if (adaptWeights) {
                m - fgMatched
            } else {
                m - 0.35f * fgMatched
            }
            if (adaptWeights) {
                val normStep = (stepSize * peeled) / tapPower
                for (k in 0 until numTaps) {
                    weights[k] = (weights[k] * leakage + normStep * fgDelayLine[k]).coerceIn(-2.0f, 2.0f)
                }
            } else {
                for (k in 0 until numTaps) {
                    weights[k] *= 0.999f
                }
            }

            mixEnergy += m * m
            peeledEnergy += peeled * peeled
            out[n] = (peeled * 32768f).roundToInt().coerceIn(-32768, 32767).toShort()
        }

        val instantDb = if (peeledEnergy < mixEnergy) {
            (10f * log10(mixEnergy / peeledEnergy)).coerceIn(0f, 24f)
        } else {
            0f
        }
        smoothedPeelDb = 0.82f * smoothedPeelDb + 0.18f * instantDb

        return VoicePeelResult(
            peeledBackgroundPcm = out,
            peelAttenuationDb = smoothedPeelDb
        )
    }
}
