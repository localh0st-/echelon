package com.echelon.isolation.dsp

import com.echelon.isolation.audio.CrowdedRoomSimulator
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

class InverseWaveAndAncTest {

    @Test
    fun `post-hoc track alignment and two-pass NLMS inverse wave cancels room-echoed venue music`() {
        val sampleRate = 16000
        val reference = CrowdedRoomSimulator.synthesizeVenueMusicTrack(durationSec = 8, sampleRate = sampleRate)

        // Simulate 3s mic recording starting at true lag = 24000 samples (1.5s into the track)
        // with room impulse response (direct + 2 room reflections) + low-level speech
        val trueLag = 24000
        val clipLen = sampleRate * 3
        val micClip = ShortArray(clipLen) { n ->
            val r0 = reference[trueLag + n] / 32768.0
            val r1 = reference[trueLag + n - 9] / 32768.0
            val r2 = reference[trueLag + n - 21] / 32768.0
            val roomMusic = 0.45 * r0 + 0.16 * r1 - 0.08 * r2
            // Small speech-like burst that should survive
            val t = n.toDouble() / sampleRate
            val speech = 0.05 * sin(2.0 * PI * 310.0 * t) * sin(2.0 * PI * 4.0 * t)
            ((roomMusic + speech).coerceIn(-0.98, 0.98) * 32767.0).roundToInt().toShort()
        }

        val canceller = InverseWaveCanceller(numTaps = 64, stepSize = 0.30f)
        canceller.loadReferenceTrack(reference)

        val alignment = canceller.alignToMicBuffer(micClip, minLockCorrelation = 0.18f)
        assertTrue(
            "Expected phase alignment lock, corr=${alignment.normalizedCorrelation}, lag=${alignment.bestLagSamples}",
            alignment.isLocked && abs(alignment.bestLagSamples - trueLag) <= 96
        )

        // Two-pass post-hoc NLMS subtraction
        canceller.setPhaseLockedCursor(alignment.bestLagSamples)
        canceller.processHop(micClip)
        canceller.setPhaseLockedCursor(alignment.bestLagSamples)
        val cleaned = canceller.processHop(micClip)

        val inPower = rmsPower(micClip, 1600, clipLen)
        val outPower = rmsPower(cleaned.cleanedPcm, 1600, clipLen)
        val reductionDb = 10.0 * log10(inPower / (outPower + 1e-12))

        assertTrue(
            "Expected >= 8.0 dB music cancellation after post-hoc inverse wave, got $reductionDb dB",
            reductionDb >= 8.0
        )
    }

    @Test
    fun `anc blind fallback suppresses unmatched periodic music bed in anti-phase`() {
        val sampleRate = 16000
        val len = sampleRate * 2
        val rng = Random(99)

        val unmatchedMusic = ShortArray(len) { n ->
            val t = n.toDouble() / sampleRate
            // Unmatched steady club bass + synth pad
            val bed = 0.32 * sin(2.0 * PI * 110.0 * t) +
                0.24 * sin(2.0 * PI * 220.0 * t) +
                0.18 * sin(2.0 * PI * 330.0 * t)
            val noise = (rng.nextDouble() * 2.0 - 1.0) * 0.015
            ((bed + noise).coerceIn(-0.98, 0.98) * 32767.0).roundToInt().toShort()
        }

        val anc = AncFallbackCanceller()
        anc.processHop(unmatchedMusic, aggressiveness = 0.92f)
        val secondPass = anc.processHop(unmatchedMusic, aggressiveness = 0.96f)

        val inPower = rmsPower(unmatchedMusic, 4000, len)
        val outPower = rmsPower(secondPass.cleanedPcm, 4000, len)
        val suppressionDb = 10.0 * log10(inPower / (outPower + 1e-12))

        assertTrue(
            "Expected >= 5.0 dB blind ANC anti-phase suppression on unmatched music bed, got $suppressionDb dB",
            suppressionDb >= 5.0
        )
    }

    @Test
    fun `voice peel canceller subtracts phase-delayed foreground voice from background mix`() {
        val sampleRate = 16000
        val len = sampleRate * 2
        val fgRef = ShortArray(len)
        val mix = ShortArray(len)

        for (n in 0 until len) {
            val t = n.toDouble() / sampleRate
            val fg = 0.42 * sin(2.0 * PI * 145.0 * t) + 0.20 * sin(2.0 * PI * 290.0 * t)
            fgRef[n] = (fg * 32767.0).roundToInt().toShort()

            // Foreground appears in mix with 3-sample delay & 0.85 gain, plus quieter background voice
            val fgDelayed = if (n >= 3) fgRef[n - 3] / 32768.0 * 0.85 else 0.0
            val bg = 0.08 * sin(2.0 * PI * 230.0 * t)
            mix[n] = ((fgDelayed + bg).coerceIn(-0.98, 0.98) * 32767.0).roundToInt().toShort()
        }

        val peeler = VoicePeelCanceller(numTaps = 16, stepSize = 0.26f)
        val peeled = peeler.peelForegroundFromMix(mix, fgRef)

        val inPower = rmsPower(mix, 8000, len)
        val outPower = rmsPower(peeled.peeledBackgroundPcm, 8000, len)
        val peelDb = 10.0 * log10(inPower / (outPower + 1e-12))

        assertTrue(
            "Expected >= 6.0 dB foreground voice peel attenuation, got $peelDb dB",
            peelDb >= 6.0
        )
    }

    @Test
    fun `anc blind fallback preserves syllabic speech bursts and skips rooms without continuous music bed`() {
        val sampleRate = 16000
        val totalSamples = sampleRate * 2 // 2 seconds

        // Continuous multi-harmonic background bed (~ -22 dBFS)
        val continuousBed = ShortArray(totalSamples) { n ->
            val t = n.toDouble() / sampleRate
            (1800.0 * kotlin.math.sin(2.0 * kotlin.math.PI * 110.0 * t) +
                1500.0 * kotlin.math.sin(2.0 * kotlin.math.PI * 220.0 * t) +
                1100.0 * kotlin.math.sin(2.0 * kotlin.math.PI * 330.0 * t)).toInt().toShort()
        }
        org.junit.Assert.assertTrue(
            "Expected continuous bed detector to trigger on continuous music bed",
            AncFallbackCanceller.hasContinuousBackgroundBed(continuousBed, sampleRate)
        )

        // Intermittent syllabic speech bursts (~140ms syllables separated by ~220ms silence pauses)
        val syllabicSpeech = ShortArray(totalSamples) { n ->
            val cycleIdx = n % 5760 // 360ms period (2240 samples speech + 3520 samples pause)
            if (cycleIdx < 2240) {
                val u = cycleIdx.toDouble() / 2240.0
                val env = kotlin.math.sin(kotlin.math.PI * u)
                val f0 = 135.0 + 70.0 * u
                val phase1 = 2.0 * kotlin.math.PI * f0 * (cycleIdx.toDouble() / sampleRate)
                val phase2 = 2.0 * phase1
                val s = env * (4500.0 * kotlin.math.sin(phase1) + 2600.0 * kotlin.math.sin(phase2))
                s.toInt().toShort()
            } else {
                0
            }
        }
        org.junit.Assert.assertFalse(
            "Expected continuous bed detector to return false for intermittent syllabic speech room",
            AncFallbackCanceller.hasContinuousBackgroundBed(syllabicSpeech, sampleRate)
        )

        val anc = AncFallbackCanceller()
        val out = ShortArray(totalSamples)
        val hopSize = 256
        var offset = 0
        while (offset + hopSize <= totalSamples) {
            val hop = syllabicSpeech.copyOfRange(offset, offset + hopSize)
            val cleaned = anc.processHop(hop, aggressiveness = 0.92f)
            cleaned.cleanedPcm.copyInto(out, destinationOffset = offset)
            offset += hopSize
        }

        val inPower = rmsPower(syllabicSpeech, 0, totalSamples - hopSize)
        val outPower = rmsPower(out, 0, totalSamples - hopSize)
        val lossDb = 10.0 * kotlin.math.log10((inPower + 1e-12) / (outPower + 1e-12))
        org.junit.Assert.assertTrue(
            "Expected syllabic speech energy retention within 2.5 dB, lost $lossDb dB",
            kotlin.math.abs(lossDb) <= 2.5
        )
    }

    private fun rmsPower(pcm: ShortArray, start: Int, end: Int): Double {
        var sum = 0.0
        val count = (end - start).coerceAtLeast(1)
        for (i in start until end) {
            val s = pcm[i] / 32768.0
            sum += s * s
        }
        return sum / count
    }
}
