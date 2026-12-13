package com.echelon.isolation.dsp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin

class AudioGainNormalizerTest {

    @Test
    fun `quiet speech stem is amplified cleanly toward target peak without clipping`() {
        val quietSpeech = ShortArray(3200) { n ->
            (2800.0 * sin(2.0 * PI * 180.0 * n / 16000.0)).roundToInt().toShort()
        }
        val normalized = AudioGainNormalizer.normalizeSpeechStem(
            pcm = quietSpeech,
            targetPeak = 21800f,
            maxGain = 10.0f
        )
        val newPeak = normalized.maxOf { abs(it.toInt()) }
        assertTrue("Expected boosted peak >= 20000, got $newPeak", newPeak in 20000..26500)
    }

    @Test
    fun `near-silent background floor is not amplified into hiss`() {
        val nearSilence = ShortArray(3200) { n -> ((n % 5) - 2).toShort() }
        val normalized = AudioGainNormalizer.normalizeSpeechStem(nearSilence)
        assertEquals(nearSilence.maxOf { abs(it.toInt()) }, normalized.maxOf { abs(it.toInt()) })
    }

    @Test
    fun `mic input conditioner boosts unprocessed quiet speech without clipping loud speech or amplifying silence`() {
        val quietConditioner = com.echelon.isolation.dsp.MicInputConditioner()
        val sampleRate = 16000
        val hopSize = 256
        // -52 dBFS speech tone (~116 peak, ~82 RMS)
        var quietInPower = 0.0
        var quietOutPower = 0.0
        for (h in 0 until 24) {
            val hop = ShortArray(hopSize) { i ->
                val n = h * hopSize + i
                (116.0 * kotlin.math.sin(2.0 * kotlin.math.PI * 220.0 * n / sampleRate)).toInt().toShort()
            }
            val out = quietConditioner.processHop(hop, isUnprocessedSource = true)
            if (h >= 18) {
                for (s in hop) quietInPower += s.toDouble() * s.toDouble()
                for (s in out) quietOutPower += s.toDouble() * s.toDouble()
            }
        }
        val quietBoostDb = 10.0 * kotlin.math.log10((quietOutPower + 1e-12) / (quietInPower + 1e-12))
        org.junit.Assert.assertTrue("Expected >= 18 dB boost on -52 dBFS UNPROCESSED speech, got $quietBoostDb dB", quietBoostDb >= 18.0)

        val loudConditioner = com.echelon.isolation.dsp.MicInputConditioner()
        // -6 dBFS loud speech (~23225 peak, ~16423 RMS)
        var loudMaxAbs = 0
        var loudOutPower = 0.0
        var loudInPower = 0.0
        for (h in 0 until 24) {
            val hop = ShortArray(hopSize) { i ->
                val n = h * hopSize + i
                (23225.0 * kotlin.math.sin(2.0 * kotlin.math.PI * 240.0 * n / sampleRate)).toInt().toShort()
            }
            val out = loudConditioner.processHop(hop, isUnprocessedSource = true)
            if (h >= 18) {
                for (s in hop) loudInPower += s.toDouble() * s.toDouble()
                for (s in out) {
                    val a = abs(s.toInt())
                    if (a > loudMaxAbs) loudMaxAbs = a
                    loudOutPower += s.toDouble() * s.toDouble()
                }
            }
        }
        val loudDiffDb = 10.0 * kotlin.math.log10((loudOutPower + 1e-12) / (loudInPower + 1e-12))
        org.junit.Assert.assertTrue("Expected loud speech to stay unclipped (< 32767 peak), got $loudMaxAbs", loudMaxAbs < 32767)
        org.junit.Assert.assertTrue("Expected loud speech gain change within 4 dB, got $loudDiffDb dB", abs(loudDiffDb) <= 4.0)

        val silenceConditioner = com.echelon.isolation.dsp.MicInputConditioner()
        // -80 dBFS floor (~4.6 peak)
        var silenceInPower = 0.0
        var silenceOutPower = 0.0
        for (h in 0 until 24) {
            val hop = ShortArray(hopSize) { i ->
                val n = h * hopSize + i
                (4.6 * kotlin.math.sin(2.0 * kotlin.math.PI * 190.0 * n / sampleRate)).toInt().toShort()
            }
            val out = silenceConditioner.processHop(hop, isUnprocessedSource = true)
            if (h >= 18) {
                for (s in hop) silenceInPower += s.toDouble() * s.toDouble()
                for (s in out) silenceOutPower += s.toDouble() * s.toDouble()
            }
        }
        val silenceBoostDb = 10.0 * kotlin.math.log10((silenceOutPower + 1e-12) / (silenceInPower + 1e-12))
        org.junit.Assert.assertTrue("Expected < 2 dB boost on -80 dBFS silence, got $silenceBoostDb dB", silenceBoostDb < 2.0)
    }
}
