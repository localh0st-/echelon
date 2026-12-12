package com.echelon.isolation.dsp

import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

class RealtimeForegroundIsolatorTest {

    @Test
    fun `foreground isolator boosts target 140Hz SIR and attenuates foreground in residual`() {
        val sampleRate = 16000
        val isolator = RealtimeForegroundIsolator(sampleRate = sampleRate)
        val hopSize = isolator.hopSize
        val totalSamples = sampleRate * 2 // 2 seconds
        val rng = Random(123)

        val rawMix = ShortArray(totalSamples)
        val fgOutAll = ShortArray(totalSamples)
        val bgResAll = ShortArray(totalSamples)

        for (i in 0 until totalSamples) {
            val t = i.toDouble() / sampleRate
            // Strong foreground 140 Hz harmonic series
            var fg = 0.0
            for (h in 1..5) {
                fg += (0.35 / h) * sin(2.0 * PI * 140.0 * h * t)
            }
            // Competing background 235 Hz harmonic series
            var bg = 0.0
            for (h in 1..4) {
                bg += (0.20 / h) * sin(2.0 * PI * 235.0 * h * t)
            }
            val noise = (rng.nextDouble() * 2.0 - 1.0) * 0.015
            rawMix[i] = ((fg + bg + noise).coerceIn(-0.98, 0.98) * 32767.0).roundToInt().toShort()
        }

        var lastHop: IsolatedRealtimeHop? = null
        var offset = 0
        while (offset + hopSize <= totalSamples) {
            val hop = rawMix.copyOfRange(offset, offset + hopSize)
            val result = isolator.processHop(hop)
            System.arraycopy(result.foregroundPcm, 0, fgOutAll, offset, hopSize)
            System.arraycopy(result.backgroundResidualPcm, 0, bgResAll, offset, hopSize)
            lastHop = result
            offset += hopSize
        }

        // Analyze steady-state second half (1.0s .. 1.9s)
        val start = sampleRate
        val end = totalSamples - 1600

        val raw140 = bandTonePower(rawMix, start, end, 140.0, sampleRate) +
            bandTonePower(rawMix, start, end, 280.0, sampleRate)
        val raw235 = bandTonePower(rawMix, start, end, 235.0, sampleRate) +
            bandTonePower(rawMix, start, end, 470.0, sampleRate)

        val fg140 = bandTonePower(fgOutAll, start, end, 140.0, sampleRate) +
            bandTonePower(fgOutAll, start, end, 280.0, sampleRate)
        val fg235 = bandTonePower(fgOutAll, start, end, 235.0, sampleRate) +
            bandTonePower(fgOutAll, start, end, 470.0, sampleRate)

        val res140 = bandTonePower(bgResAll, start, end, 140.0, sampleRate) +
            bandTonePower(bgResAll, start, end, 280.0, sampleRate)

        val inputSirDb = 10.0 * kotlin.math.log10(raw140 / raw235)
        val outputSirDb = 10.0 * kotlin.math.log10(fg140 / fg235)
        val sirGainDb = outputSirDb - inputSirDb

        assertTrue(
            "Expected SIR improvement >= 5.0 dB, got $sirGainDb dB (in=$inputSirDb, out=$outputSirDb)",
            sirGainDb >= 5.0
        )
        assertTrue(
            "Expected residual background stream to attenuate 140 Hz foreground (res=$res140 vs raw=$raw140)",
            res140 < raw140 * 0.45
        )
        val finalPitch = lastHop?.dominantPitchHz ?: 0f
        assertTrue(
            "Expected locked pitch near 140 Hz, got $finalPitch",
            finalPitch in 125f..155f
        )
    }

    private fun bandTonePower(
        pcm: ShortArray,
        start: Int,
        end: Int,
        freqHz: Double,
        sampleRate: Int
    ): Double {
        var cosSum = 0.0
        var sinSum = 0.0
        val n = end - start
        for (i in start until end) {
            val s = pcm[i] / 32768.0
            val phase = 2.0 * PI * freqHz * i / sampleRate
            cosSum += s * cos(phase)
            sinSum += s * sin(phase)
        }
        return (cosSum * cosSum + sinSum * sinSum) / (n * n)
    }
}
