package com.echelon.isolation.dsp

import com.echelon.isolation.model.AppSettings
import com.echelon.isolation.model.OverlapSeverity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

class OverlapAndSpeakerAnalyzerTest {

    @Test
    fun `expressive solo speaker with wide prosody and shifting vowels triggers zero false overlaps`() {
        val sampleRate = 16000
        val analyzer = OverlapAndSpeakerAnalyzer(sampleRate = sampleRate)
        val hopSize = analyzer.hopSize
        val totalSamples = sampleRate * 3 // 3 seconds
        val rng = Random(42)

        // Formant centers cycling through /a/, /i/, /u/
        val formants = listOf(
            listOf(720.0, 1240.0, 2400.0),
            listOf(280.0, 2250.0, 2900.0),
            listOf(320.0, 870.0, 2250.0)
        )

        var phase = 0.0
        val pcm = ShortArray(totalSamples) { n ->
            val t = n.toDouble() / sampleRate
            // Expressive prosody spanning ~112..178 Hz (~8 semitones)
            val f0 = 145.0 + 33.0 * sin(2.0 * PI * 0.42 * t)
            phase += 2.0 * PI * f0 / sampleRate
            val vowelIdx = ((t / 0.5).toInt()) % formants.size
            val fCenters = formants[vowelIdx]
            val envCycle = n % 8000 // 420ms spoken, 80ms short pause
            val env = when {
                envCycle < 320 -> 0.5 - 0.5 * cos(PI * envCycle / 320.0)
                envCycle < 6400 -> 1.0
                envCycle < 6720 -> 0.5 + 0.5 * cos(PI * (envCycle - 6400) / 320.0)
                else -> 0.0
            }
            var sig = 0.0
            val maxH = (3500.0 / f0).toInt().coerceAtMost(18)
            for (h in 1..maxH) {
                val freq = f0 * h
                var formantGain = 0.15
                for (fc in fCenters) {
                    val d = (freq - fc) / 220.0
                    formantGain += 0.9 * exp(-0.5 * d * d)
                }
                sig += (formantGain / (h * 0.8 + 0.2)) * sin(phase * h)
            }
            val noise = (rng.nextDouble() * 2.0 - 1.0) * 0.004
            ((sig * 0.22 * env + noise).coerceIn(-0.95, 0.95) * 32767.0).roundToInt().toShort()
        }

        var falseOverlapHops = 0
        var offset = 0
        var ts = 1000L
        while (offset + hopSize <= totalSamples) {
            val hop = pcm.copyOfRange(offset, offset + hopSize)
            val telemetry = analyzer.processHop(hop, timestampMs = ts)
            if (offset >= sampleRate / 4 && telemetry.overlapDetected) {
                falseOverlapHops++
            }
            offset += hopSize
            ts += 16L
        }

        val summary = analyzer.summarizeWindow(1000L, ts)
        assertEquals(
            "Expressive solo speaker falsely triggered overlap on $falseOverlapHops hops",
            0,
            falseOverlapHops
        )
        assertEquals(1, summary.peakSimultaneousVoices)
        assertEquals(OverlapSeverity.NONE, summary.overlapSeverity)
    }

    @Test
    fun `two simultaneous overlapping voices are detected with accurate voice count and pitch pair`() {
        val sampleRate = 16000
        val analyzer = OverlapAndSpeakerAnalyzer(sampleRate = sampleRate)
        val hopSize = analyzer.hopSize
        val totalSamples = sampleRate * 2
        val rng = Random(9)

        val pcm = ShortArray(totalSamples) { n ->
            val t = n.toDouble() / sampleRate
            // Voice 1: 128 Hz Baritone active throughout
            var v1 = 0.0
            for (h in 1..6) {
                v1 += (0.30 / h) * sin(2.0 * PI * 128.0 * h * t)
            }
            // Voice 2: 226 Hz Alto overlapping continuously from 0.2s .. 1.9s
            val v2Env = if (t in 0.2..1.9) 1.0 else 0.0
            var v2 = 0.0
            for (h in 1..6) {
                v2 += (0.28 / h) * sin(2.0 * PI * 226.0 * h * t)
            }
            val noise = (rng.nextDouble() * 2.0 - 1.0) * 0.008
            ((v1 + v2 * v2Env + noise).coerceIn(-0.95, 0.95) * 32767.0).roundToInt().toShort()
        }

        var detectedOverlap = false
        var maxVoices = 0
        var saw128 = false
        var saw226 = false

        var offset = 0
        var ts = 2000L
        while (offset + hopSize <= totalSamples) {
            val hop = pcm.copyOfRange(offset, offset + hopSize)
            val telemetry = analyzer.processHop(hop, timestampMs = ts)
            if (telemetry.overlapDetected) detectedOverlap = true
            if (telemetry.simultaneousVoiceCount > maxVoices) maxVoices = telemetry.simultaneousVoiceCount
            if (telemetry.activePitchesHz.any { abs(it - 128f) < 22f }) saw128 = true
            if (telemetry.activePitchesHz.any { abs(it - 226f) < 25f }) saw226 = true
            offset += hopSize
            ts += 16L
        }

        val summary = analyzer.summarizeWindow(2000L, ts)
        assertTrue("Expected overlapDetected == true for simultaneous 128Hz + 226Hz voices", detectedOverlap)
        assertTrue("Expected simultaneousVoiceCount >= 2, got $maxVoices", maxVoices >= 2)
        assertTrue("Expected activePitchesHz to include ~128Hz and ~226Hz (saw128=$saw128, saw226=$saw226)", saw128 && saw226)
        assertTrue("Expected summary peakSimultaneousVoices >= 2, got ${summary.peakSimultaneousVoices}", summary.peakSimultaneousVoices >= 2)
        assertTrue("Expected non-NONE overlapSeverity in summary, got ${summary.overlapSeverity}", summary.overlapSeverity != OverlapSeverity.NONE)
    }

    @Test
    fun `rapid interleaved cross-talk between two distinct speakers detects multiple voices`() {
        val sampleRate = 16000
        val analyzer = OverlapAndSpeakerAnalyzer(sampleRate = sampleRate)
        val hopSize = analyzer.hopSize
        val totalSamples = (sampleRate * 2.0).toInt()
        val switchSamples = (sampleRate * 0.16).toInt() // 160 ms alternating syllables

        val pcm = ShortArray(totalSamples) { n ->
            val t = n.toDouble() / sampleRate
            val turn = (n / switchSamples) % 2
            val local = n % switchSamples
            val ramp = when {
                local < 160 -> 0.5 - 0.5 * cos(PI * local / 160.0)
                local > switchSamples - 160 -> 0.5 + 0.5 * cos(PI * (local - (switchSamples - 160)) / 160.0)
                else -> 1.0
            }
            val f0 = if (turn == 0) 126.0 else 228.0
            var sig = 0.0
            for (h in 1..6) {
                val brightness = if (turn == 0) 1.0 else if (h >= 3) 1.35 else 0.9
                sig += (0.30 * brightness / h) * sin(2.0 * PI * f0 * h * t)
            }
            ((sig * ramp).coerceIn(-0.95, 0.95) * 32767.0).roundToInt().toShort()
        }

        var offset = 0
        var ts = 5000L
        var overlapFrames = 0
        while (offset + hopSize <= totalSamples) {
            val hop = pcm.copyOfRange(offset, offset + hopSize)
            val telemetry = analyzer.processHop(hop, timestampMs = ts)
            if (telemetry.overlapDetected && telemetry.simultaneousVoiceCount >= 2) {
                overlapFrames++
            }
            offset += hopSize
            ts += 16L
        }

        val summary = analyzer.summarizeWindow(5000L, ts)
        assertTrue("Expected cross-talk overlap frames > 0, got $overlapFrames", overlapFrames > 0)
        assertTrue(
            "Expected distinctVoiceCountInWindow >= 2, got ${summary.distinctVoiceCountInWindow}",
            summary.distinctVoiceCountInWindow >= 2
        )
    }

    @Test
    fun `default AppSettings starts in pure overlap mode with all enhancements disabled`() {
        val defaults = AppSettings()
        assertFalse(defaults.cloudAiEnabled)
        assertFalse(defaults.enableSongLookupAndCancel)
        assertFalse(defaults.enableAncFallback)
        assertFalse(defaults.enableVoicePeel)
        assertFalse(defaults.enableTranslation)
        assertFalse(defaults.simulateVenueMusic)
    }
}
