package com.echelon.isolation.dsp

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.roundToInt

data class AncHopResult(
    val cleanedPcm: ShortArray,
    val antiPhaseWave: FloatArray,
    val suppressionDb: Float
)

/**
 * ANC-Style Blind Adaptive Anti-Phase Canceller for Failed Song Matches.
 *
 * When a background venue song cannot be identified or no reference preview exists,
 * this module engages a feedforward-inspired Delayed-Reference NLMS Adaptive Line Enhancer
 * (ALE) that predicts coherent periodic music beds, basslines, chords, and stationary room
 * drones using a decorrelation delay (4 ms at 16 kHz) and subtracts the predicted waveform
 * in anti-phase while preserving rapid non-stationary speech transients.
 */
class AncFallbackCanceller(
    private val delaySamples: Int = 640,
    private val numTaps: Int = 64,
    private val stepSize: Float = 0.14f,
    private val regularization: Float = 5e-5f,
    private val leakage: Float = 0.9999f
) {
    private val historySize = delaySamples + numTaps + 4
    private val historyRing = FloatArray(historySize)
    private var historyWritePos = 0

    private val weights = FloatArray(numTaps)
    private var smoothedSuppressionDb = 0f
    private var prevSample = 0f
    private var fastEnergy = 1e-5f
    private var slowEnergy = 1e-5f

    fun reset() {
        historyRing.fill(0f)
        historyWritePos = 0
        weights.fill(0f)
        smoothedSuppressionDb = 0f
        prevSample = 0f
        fastEnergy = 1e-5f
        slowEnergy = 1e-5f
    }

    fun processHop(
        micHop: ShortArray,
        aggressiveness: Float = 0.92f
    ): AncHopResult {
        val outPcm = ShortArray(micHop.size)
        val antiPhase = FloatArray(micHop.size)
        val depth = aggressiveness.coerceIn(0.35f, 1.0f)

        var inputEnergy = 1e-8f
        var outputEnergy = 1e-8f

        for (n in micHop.indices) {
            val x = micHop[n] / 32768f

            // Track envelope-scale syllabic bursts (~10ms fast vs ~104ms slow) without riding individual 110Hz wave peaks
            val x2 = x * x
            fastEnergy = 0.994f * fastEnergy + 0.006f * x2
            slowEnergy = 0.9994f * slowEnergy + 0.0006f * x2
            val transientRatio = (fastEnergy / (slowEnergy + 1e-6f)).coerceIn(0.2f, 6.0f)

            // Predict periodic / tonal component from delayed samples x[n - delay - k]
            var predicted = 0f
            var tapPower = regularization
            for (k in 0 until numTaps) {
                val idx = ((historyWritePos - delaySamples - k) % historySize + historySize) % historySize
                val dSample = historyRing[idx]
                predicted += weights[k] * dSample
                tapPower += dSample * dSample
            }

            // Tiered double-talk guard: freeze ALE weights & scale down subtraction during speech bursts
            val speechProtect = when {
                transientRatio > 1.45f -> 0.28f
                transientRatio > 1.18f -> 0.65f
                else -> 1.0f
            }
            val anti = -predicted * depth * speechProtect
            val cleaned = x + anti
            antiPhase[n] = anti

            // Update ALE predictor weights only during stationary / music-dominant intervals
            val predErr = x - predicted
            val adaptiveMu = when {
                transientRatio > 1.45f -> 0f
                transientRatio > 1.18f -> stepSize * 0.25f
                else -> stepSize
            }
            if (adaptiveMu > 0f) {
                val normStep = (adaptiveMu * predErr) / tapPower
                for (k in 0 until numTaps) {
                    val idx = ((historyWritePos - delaySamples - k) % historySize + historySize) % historySize
                    weights[k] = (weights[k] * leakage + normStep * historyRing[idx]).coerceIn(-1.5f, 1.5f)
                }
            } else {
                for (k in 0 until numTaps) {
                    weights[k] *= leakage
                }
            }

            // Push current input into ring buffer
            historyRing[historyWritePos] = x
            historyWritePos = (historyWritePos + 1) % historySize
            prevSample = x

            inputEnergy += x2
            outputEnergy += cleaned * cleaned
            outPcm[n] = (cleaned * 32768f).roundToInt().coerceIn(-32768, 32767).toShort()
        }

        val instantDb = if (outputEnergy < inputEnergy) {
            (10f * log10(inputEnergy / outputEnergy)).coerceIn(0f, 28f)
        } else {
            0f
        }
        smoothedSuppressionDb = 0.85f * smoothedSuppressionDb + 0.15f * instantDb

        return AncHopResult(
            cleanedPcm = outPcm,
            antiPhaseWave = antiPhase,
            suppressionDb = smoothedSuppressionDb
        )
    }

    fun getCurrentSuppressionDb(): Float = smoothedSuppressionDb

    companion object {
        /**
         * Returns true only when a continuous periodic/music bed or loud venue hum persists
         * across speech pauses (25th-percentile 512-sample frame RMS > -40 dBFS).
         */
        fun hasContinuousBackgroundBed(
            pcm: ShortArray,
            @Suppress("UNUSED_PARAMETER") sampleRate: Int = 16000
        ): Boolean {
            val frameLen = 512
            if (pcm.size < frameLen * 4) return false
            val frameCount = pcm.size / frameLen
            val frameRmsDb = FloatArray(frameCount)
            for (f in 0 until frameCount) {
                var sumSq = 0.0
                val base = f * frameLen
                for (i in 0 until frameLen) {
                    val s = pcm[base + i] / 32768.0
                    sumSq += s * s
                }
                val rms = kotlin.math.sqrt(sumSq / frameLen).toFloat()
                frameRmsDb[f] = 20f * log10(rms + 1e-6f)
            }
            frameRmsDb.sort()
            val p25Idx = (frameCount * 0.25f).toInt().coerceIn(0, frameCount - 1)
            return frameRmsDb[p25Idx] > -40.0f
        }
    }
}
