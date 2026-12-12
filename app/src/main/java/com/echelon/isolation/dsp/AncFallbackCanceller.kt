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
    private val delaySamples: Int = 48,
    private val numTaps: Int = 64,
    private val stepSize: Float = 0.25f,
    private val regularization: Float = 2e-5f,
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

            // Track transient/syllabic burst ratio (rapid onset speech vs steady periodic music/hum)
            val x2 = x * x
            fastEnergy = 0.92f * fastEnergy + 0.08f * x2
            slowEnergy = 0.996f * slowEnergy + 0.004f * x2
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

            // Anti-phase subtraction scaled gently during sharp speech transient bursts
            val speechProtect = if (transientRatio > 2.4f) 0.72f else 1.0f
            val anti = -predicted * depth * speechProtect
            val cleaned = x + anti
            antiPhase[n] = anti

            // Update ALE predictor weights using unscaled prediction error e_pred = x - predicted
            val predErr = x - predicted
            val adaptiveMu = if (transientRatio > 2.4f) stepSize * 0.35f else stepSize
            val normStep = (adaptiveMu * predErr) / tapPower

            for (k in 0 until numTaps) {
                val idx = ((historyWritePos - delaySamples - k) % historySize + historySize) % historySize
                weights[k] = (weights[k] * leakage + normStep * historyRing[idx]).coerceIn(-1.5f, 1.5f)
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
}
