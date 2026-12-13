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

    @Test
    fun `expressive single speaker with pitch intonation and shifting formants tracks as one lane without clone splitting`() {
        val sampleRate = 16000
        val separator = MonoMultiSpeakerSeparator(sampleRate = sampleRate)
        val registry = SpeakerRegistry()

        for (batchIdx in 0 until 3) {
            val total = (sampleRate * 2.5).toInt()
            var phase = 0.0
            val pcm = ShortArray(total) { n ->
                val t = n.toDouble() / sampleRate
                // Smooth instantaneous phase integration with 20ms syllable onset/offset ramps (~130..172 Hz intonation)
                val f0 = 151.0 + 21.0 * sin(2.0 * PI * (0.45 + batchIdx * 0.08) * t)
                phase += 2.0 * PI * f0 / sampleRate
                val wordCycle = n % 9600 // 450ms spoken, 150ms pause
                val env = when {
                    wordCycle < 320 -> 0.5 - 0.5 * kotlin.math.cos(PI * wordCycle / 320.0)
                    wordCycle < 6880 -> 1.0
                    wordCycle < 7200 -> 0.5 + 0.5 * kotlin.math.cos(PI * (wordCycle - 6880) / 320.0)
                    else -> 0.0
                }
                val formantShift = if (batchIdx % 2 == 0) 1.0 else 0.72
                var sig = 0.0
                for (h in 1..6) {
                    val amp = (0.30 / h) * (if (h >= 3) formantShift else (1.3 - 0.15 * formantShift))
                    sig += amp * sin(phase * h)
                }
                ((sig * env).coerceIn(-0.95, 0.95) * 32767.0).roundToInt().toShort()
            }

            val res = separator.separateBatch(pcm, pcm)
            assertEquals(
                "Batch $batchIdx of single expressive speaker split into ${res.clusters.size} clone clusters",
                1,
                res.clusters.size
            )
            val ids = registry.assignBatchSpeakers(
                res.clusters.map { c ->
                    com.echelon.isolation.pipeline.BatchSpeakerCandidate(
                        voiceprint = c.voiceprint,
                        pitchHz = c.meanPitchHz,
                        qualityWeight = c.acousticClarity
                    )
                }
            )
            assertEquals("SPK_1", ids.single())
            val cluster = res.clusters.single()
            registry.recordUtterance(
                speakerId = ids.single(),
                displayLabel = "Tenor Voice",
                topicHint = "On-Device ASR Stem",
                signalLevelLabel = "Dominant",
                pitchHz = cluster.meanPitchHz,
                voiceprint = cluster.voiceprint,
                utterance = com.echelon.isolation.model.DecodedUtterance(
                    id = "u_$batchIdx",
                    speakerId = ids.single(),
                    role = com.echelon.isolation.model.StreamRole.BACKGROUND,
                    timestampMs = 1000L + batchIdx * 1000L,
                    durationMs = 1800L,
                    text = "Turn number $batchIdx with clear speech",
                    spans = emptyList(),
                    overallConfidence = 0.85f,
                    conversationConfidence = cluster.conversationIsolationConfidence,
                    acousticClarity = cluster.acousticClarity,
                    overlapSeverity = cluster.overlapSeverity,
                    snrDb = cluster.snrDb,
                    isolatedWavPath = null,
                    decoderSource = com.echelon.isolation.model.DecoderSource.OFFLINE_DSP
                )
            )
        }

        val threads = registry.getThreads()
        assertEquals(1, threads.size)
        assertEquals("Lane 1 • Tenor Voice", threads.single().displayLabel)
        assertEquals(3, threads.single().utterances.size)
    }

    @Test
    fun `bipartite assignment prevents same-batch speaker collision, suppresses sub-harmonic ghosts, and preserves stable lane order`() {
        val sampleRate = 16000
        val separator = MonoMultiSpeakerSeparator(sampleRate = sampleRate)

        // Pure 248 Hz Alto speech must NOT spawn f/2 (~124 Hz) or f/3 (~83 Hz) Baritone ghosts
        val altoOnly = ShortArray((sampleRate * 2.0).toInt()) { n ->
            val t = n.toDouble() / sampleRate
            val env = if ((n % 8000) < 6400) 1.0 else 0.0
            var sig = 0.0
            for (h in 1..5) {
                sig += (0.28 / h) * sin(2.0 * PI * 248.0 * h * t)
            }
            (sig * env).coerceIn(-0.95, 0.95).let { (it * 32767.0).roundToInt().toShort() }
        }
        val altoRes = separator.separateBatch(altoOnly, altoOnly)
        assertTrue("Expected >= 1 Alto cluster", altoRes.clusters.isNotEmpty())
        assertTrue(
            "Found sub-harmonic ghost cluster in Alto-only audio: ${altoRes.clusters.map { it.meanPitchHz }}",
            altoRes.clusters.all { it.meanPitchHz > 180f }
        )

        // Two simultaneous speakers with close descriptors still receive distinct IDs in assignBatchSpeakers
        val registry = SpeakerRegistry()
        val vp1 = FloatArray(16) { i -> if (i == 0) 0.8f else if (i == 12) 0.55f else 0.1f }
        val vp2 = FloatArray(16) { i -> if (i == 1) 0.8f else if (i == 12) 0.85f else 0.1f }
        val firstIds = registry.assignBatchSpeakers(
            listOf(
                com.echelon.isolation.pipeline.BatchSpeakerCandidate(vp1, 132f),
                com.echelon.isolation.pipeline.BatchSpeakerCandidate(vp2, 224f)
            )
        )
        assertEquals(2, firstIds.distinct().size)

        // Even if identical voiceprint is submitted twice in the SAME batch, bipartite matching prevents collision
        val collisionRegistry = SpeakerRegistry()
        collisionRegistry.assignBatchSpeakers(listOf(com.echelon.isolation.pipeline.BatchSpeakerCandidate(vp1, 132f)))
        val collidedIds = collisionRegistry.assignBatchSpeakers(
            listOf(
                com.echelon.isolation.pipeline.BatchSpeakerCandidate(vp1, 132f),
                com.echelon.isolation.pipeline.BatchSpeakerCandidate(vp1, 134f)
            )
        )
        assertEquals(2, collidedIds.distinct().size)

        // Stable lane order: Lane 1 stays above Lane 2 even if Lane 2 has higher conversationConfidence
        fun makeUtterance(id: String, spk: String, conf: Float, ts: Long) = com.echelon.isolation.model.DecodedUtterance(
            id = id,
            speakerId = spk,
            role = com.echelon.isolation.model.StreamRole.BACKGROUND,
            timestampMs = ts,
            durationMs = 1000L,
            text = "Utterance $id",
            spans = emptyList(),
            overallConfidence = conf,
            conversationConfidence = conf,
            acousticClarity = 0.8f,
            overlapSeverity = com.echelon.isolation.model.OverlapSeverity.NONE,
            snrDb = 8f,
            isolatedWavPath = null,
            decoderSource = com.echelon.isolation.model.DecoderSource.OFFLINE_DSP
        )
        registry.recordUtterance(firstIds[0], "Baritone Voice", "Topic 1", "Mid", 132f, vp1, makeUtterance("u1", firstIds[0], 0.55f, 1000L))
        registry.recordUtterance(firstIds[1], "Alto Voice", "Topic 2", "Dominant", 224f, vp2, makeUtterance("u2", firstIds[1], 0.94f, 2000L))

        val orderedIds = registry.getThreads().map { it.speakerId }
        assertEquals(listOf(firstIds[0], firstIds[1]), orderedIds)

        // Pinning Lane 2 promotes it to top
        registry.setPinnedSpeaker(firstIds[1])
        assertEquals(firstIds[1], registry.getThreads().first().speakerId)
    }

    @Test
    fun `spoken crowd test wav tracks distinct speaker lanes without same-speaker clone cancellation`() {
        val sampleRate = 16000
        val wavFile = listOf(
            java.io.File("../test-audio/echelon_test_crowded_cafe_no_music.wav"),
            java.io.File("test-audio/echelon_test_crowded_cafe_no_music.wav"),
            java.io.File("src/main/res/raw/echelon_external_speaker_test.wav"),
            java.io.File("app/src/main/res/raw/echelon_external_speaker_test.wav")
        ).first { it.exists() }

        val fullPcm = WavEncoder.readFromFile(wavFile)
        val separator = MonoMultiSpeakerSeparator(sampleRate = sampleRate)
        val registry = SpeakerRegistry()
        val windowSamples = sampleRate * 6
        val stepSamples = sampleRate * 5
        val snrValues = mutableListOf<Float>()
        var totalAssignedTurns = 0

        var offset = 0
        var batchIdx = 0
        while (offset + sampleRate / 2 < fullPcm.size) {
            batchIdx++
            val end = minOf(fullPcm.size, offset + windowSamples)
            val slice = fullPcm.copyOfRange(offset, end)
            val res = separator.separateBatch(slice, slice)

            // Verify no two clusters inside the same batch are clone-splits (< 3.0 semitones apart)
            for (i in res.clusters.indices) {
                snrValues.add(res.clusters[i].snrDb)
                for (j in i + 1 until res.clusters.size) {
                    val pi = res.clusters[i].meanPitchHz
                    val pj = res.clusters[j].meanPitchHz
                    if (pi > 0f && pj > 0f) {
                        val semi = PitchAndVoiceprintExtractor.semitoneDistance(pi, pj)
                        assertTrue(
                            "Batch $batchIdx has clone-split clusters at ${pi}Hz and ${pj}Hz ($semi semitones)",
                            semi >= 3.0f
                        )
                    }
                }
            }

            val ids = registry.assignBatchSpeakers(
                res.clusters.map { c ->
                    com.echelon.isolation.pipeline.BatchSpeakerCandidate(
                        voiceprint = c.voiceprint,
                        pitchHz = c.meanPitchHz,
                        qualityWeight = c.acousticClarity
                    )
                }
            )
            assertEquals("Batch $batchIdx had colliding speaker IDs", ids.toSet().size, ids.size)

            res.clusters.forEachIndexed { idx, c ->
                totalAssignedTurns++
                val regLabel = when {
                    c.meanPitchHz >= 210f -> "Alto Voice"
                    c.meanPitchHz >= 155f -> "Tenor Voice"
                    c.meanPitchHz >= 80f -> "Baritone Voice"
                    else -> "Voice"
                }
                registry.recordUtterance(
                    speakerId = ids[idx],
                    displayLabel = regLabel,
                    topicHint = "Isolated Crowd Stem",
                    signalLevelLabel = "Mid",
                    pitchHz = c.meanPitchHz,
                    voiceprint = c.voiceprint,
                    utterance = com.echelon.isolation.model.DecodedUtterance(
                        id = "b${batchIdx}_$idx",
                        speakerId = ids[idx],
                        role = com.echelon.isolation.model.StreamRole.BACKGROUND,
                        timestampMs = batchIdx * 5000L + idx,
                        durationMs = 1500L,
                        text = "Segment $batchIdx cluster $idx",
                        spans = emptyList(),
                        overallConfidence = 0.78f,
                        conversationConfidence = c.conversationIsolationConfidence,
                        acousticClarity = c.acousticClarity,
                        overlapSeverity = c.overlapSeverity,
                        snrDb = c.snrDb,
                        isolatedWavPath = null,
                        decoderSource = com.echelon.isolation.model.DecoderSource.OFFLINE_DSP
                    )
                )
            }
            if (end >= fullPcm.size) break
            offset += stepSamples
        }

        val meanSnrDb = snrValues.average().toFloat()
        val threads = registry.getThreads()
        assertTrue("Expected positive mean separated SNR > 2.0 dB, got $meanSnrDb dB", meanSnrDb > 2.0f)
        assertTrue(
            "Expected 2..4 tracked speaker lanes in 22s crowd WAV, got ${threads.size}: ${threads.map { "${it.displayLabel}(${it.meanPitchHz.toInt()}Hz,${it.utterances.size}t)" }}",
            threads.size in 2..4
        )
        assertTrue(
            "Expected recurring speaker reuse across batches (turns=$totalAssignedTurns, lanes=${threads.size})",
            totalAssignedTurns > threads.size
        )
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
