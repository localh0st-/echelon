package com.echelon.isolation.dsp

import com.echelon.isolation.pipeline.SpeakerRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

class MonoMultiSpeakerSeparatorTest {

    @Test
    fun `separator isolates two distinct speakers and registry matches IDs across batches`() {
        val sampleRate = 16000
        val separator = MonoMultiSpeakerSeparator(sampleRate = sampleRate)
        val batch1 = synthesizeTwoSpeakerBatch(sampleRate, seed = 7)
        val batch2 = synthesizeTwoSpeakerBatch(sampleRate, seed = 11)

        val res1 = separator.separateBatch(batch1, batch1)
        assertTrue(
            "Expected >= 2 separated speaker clusters, got ${res1.clusters.size}",
            res1.clusters.size >= 2
        )

        val pitches1 = res1.clusters.map { it.meanPitchHz }
        assertTrue(
            "Expected one cluster near 132 Hz and one near 224 Hz, got $pitches1",
            pitches1.any { abs(it - 132f) < 25f } && pitches1.any { abs(it - 224f) < 28f }
        )
        assertTrue(
            "Expected non-zero audio energy in all stems",
            res1.clusters.all { c -> c.stemPcm.any { abs(it.toInt()) > 50 } }
        )

        val registry = SpeakerRegistry()
        val idsBatch1 = res1.clusters.map { cluster ->
            registry.matchOrCreateByVoiceprint(cluster.voiceprint, cluster.meanPitchHz)
        }

        val res2 = separator.separateBatch(batch2, batch2)
        val idsBatch2 = res2.clusters.map { cluster ->
            registry.matchOrCreateByVoiceprint(cluster.voiceprint, cluster.meanPitchHz)
        }

        assertTrue(
            "Expected SpeakerRegistry to recognize recurring speakers across consecutive batches",
            idsBatch2.any { it in idsBatch1 }
        )
        assertEquals(idsBatch1.toSet().size, idsBatch1.size)
    }

    private fun synthesizeTwoSpeakerBatch(sampleRate: Int, seed: Int): ShortArray {
        val total = (sampleRate * 2.4).toInt()
        val out = ShortArray(total)
        val rng = Random(seed)

        for (i in 0 until total) {
            val t = i.toDouble() / sampleRate
            // Speaker A: ~132 Hz active 0.0..1.35s (warmer lower formant emphasis)
            val envA = if (t < 1.35) 1.0 else 0.0
            var sigA = 0.0
            for (h in 1..4) {
                sigA += (0.34 / h) * sin(2.0 * PI * 132.0 * h * t)
            }

            // Speaker B: ~224 Hz active 0.95..2.4s (overlapping 0.95..1.35s, brighter upper harmonics)
            val envB = if (t > 0.95) 1.0 else 0.0
            var sigB = 0.0
            for (h in 1..6) {
                val boost = if (h >= 3) 1.3 else 0.85
                sigB += (0.28 * boost / h) * sin(2.0 * PI * 224.0 * h * t)
            }

            val noise = (rng.nextDouble() * 2.0 - 1.0) * 0.01
            val mixed = (sigA * envA + sigB * envB + noise).coerceIn(-0.98, 0.98)
            out[i] = (mixed * 32767.0).roundToInt().toShort()
        }
        return out
    }
}
