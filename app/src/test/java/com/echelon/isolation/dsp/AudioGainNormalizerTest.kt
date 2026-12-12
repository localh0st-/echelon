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
}
