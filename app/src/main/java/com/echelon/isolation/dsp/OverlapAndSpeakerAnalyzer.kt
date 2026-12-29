package com.echelon.isolation.dsp

import com.echelon.isolation.model.OverlapSeverity
import kotlin.math.abs
import kotlin.math.log10

data class RealtimeOverlapTelemetry(
    val rmsDb: Float,
    val estimatedSnrDb: Float,
    val isSpeechActive: Boolean,
    val primaryPitchHz: Float,
    val secondaryPitchHz: Float,
    val overlapDetected: Boolean,
    val simultaneousVoiceCount: Int,
    val activePitchesHz: List<Float>,
    val instantConfidence: Float
)

data class UtteranceWindowAnalysis(
    val dominantVoiceprint: FloatArray,
    val dominantPitchHz: Float,
    val secondaryPitchHz: Float,
    val overlapRatio: Float,
    val overlapSeverity: OverlapSeverity,
    val peakSimultaneousVoices: Int,
    val distinctVoiceCountInWindow: Int,
    val snrDb: Float,
    val acousticClarity: Float,
    val conversationConfidence: Float,
    val speechFrameCount: Int
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is UtteranceWindowAnalysis) return false
        return dominantVoiceprint.contentEquals(other.dominantVoiceprint) &&
            dominantPitchHz == other.dominantPitchHz &&
            secondaryPitchHz == other.secondaryPitchHz &&
            overlapRatio == other.overlapRatio &&
            overlapSeverity == other.overlapSeverity &&
            peakSimultaneousVoices == other.peakSimultaneousVoices &&
            distinctVoiceCountInWindow == other.distinctVoiceCountInWindow &&
            snrDb == other.snrDb &&
            acousticClarity == other.acousticClarity &&
            conversationConfidence == other.conversationConfidence &&
            speechFrameCount == other.speechFrameCount
    }

    override fun hashCode(): Int {
        var result = dominantVoiceprint.contentHashCode()
        result = 31 * result + dominantPitchHz.hashCode()
        result = 31 * result + secondaryPitchHz.hashCode()
        result = 31 * result + overlapRatio.hashCode()
        result = 31 * result + overlapSeverity.hashCode()
        result = 31 * result + peakSimultaneousVoices
        result = 31 * result + distinctVoiceCountInWindow
        result = 31 * result + snrDb.hashCode()
        result = 31 * result + acousticClarity.hashCode()
        result = 31 * result + conversationConfidence.hashCode()
        result = 31 * result + speechFrameCount
        return result
    }
}

/**
 * Purely non-destructive STFT acoustic overlap & multi-voice analyzer.
 * Never modifies PCM fed to speech recognition; maintains a ~32.7s ring buffer
 * of timestamped frame features so finalized live utterances receive accurate
 * overlap metadata, voice counts, and speaker voiceprints.
 */
class OverlapAndSpeakerAnalyzer(
    private val sampleRate: Int = 16000,
    private val stft: StftProcessor = StftProcessor(frameSize = 512, hopSize = 256),
    private val extractor: PitchAndVoiceprintExtractor = PitchAndVoiceprintExtractor(sampleRate, 512)
) {
    val hopSize: Int = stft.hopSize
    private val frameSize: Int = stft.frameSize
    private val numBins: Int = stft.numBins

    private val inputRing = FloatArray(frameSize)
    private val workFrame = FloatArray(frameSize)
    private val real = FloatArray(frameSize)
    private val imag = FloatArray(frameSize)
    private val mag = FloatArray(numBins)

    private data class HopRecord(
        val timestampMs: Long,
        val rmsDb: Float,
        val snrDb: Float,
        val voicedScore: Float,
        val primaryPitchHz: Float,
        val primarySalience: Float,
        val secondaryPitchHz: Float,
        val secondarySalience: Float,
        val isSpeech: Boolean,
        val isDualPitch: Boolean,
        val overlapDetected: Boolean,
        val simultaneousVoices: Int,
        val voiceprint: FloatArray
    )

    private class ShortTermTrack(
        var weightedPitchSum: Float = 0f,
        var weightSum: Float = 0f,
        val centroid: FloatArray = FloatArray(16),
        var count: Int = 0
    ) {
        fun add(pitchHz: Float, voiceprint: FloatArray, weight: Float = 1f) {
            val w = weight.coerceAtLeast(0.05f)
            val next = weightSum + w
            val alpha = w / next
            if (voiceprint.size == centroid.size) {
                for (i in centroid.indices) {
                    centroid[i] = centroid[i] * (1f - alpha) + voiceprint[i] * alpha
                }
            }
            if (pitchHz > 0f) {
                weightedPitchSum += pitchHz * w
            }
            weightSum = next
            count++
        }

        fun meanPitch(): Float = if (weightSum <= 1e-6f) 0f else weightedPitchSum / weightSum
    }

    private val history = arrayOfNulls<HopRecord>(HISTORY_CAPACITY)
    private var historyWritePos = 0
    private var historyCount = 0
    private val historyLock = Any()

    private var noiseFloorDb = -52f
    private var noiseInitialized = false
    private var overlapHoldRemaining = 0

    fun reset() {
        synchronized(historyLock) {
            inputRing.fill(0f)
            history.fill(null)
            historyWritePos = 0
            historyCount = 0
            noiseFloorDb = -52f
            noiseInitialized = false
            overlapHoldRemaining = 0
        }
    }

    fun processHop(
        hopPcm: ShortArray,
        timestampMs: Long = System.currentTimeMillis()
    ): RealtimeOverlapTelemetry {
        require(hopPcm.size == hopSize) {
            "Expected hop size $hopSize, got ${hopPcm.size}"
        }

        synchronized(historyLock) {
            System.arraycopy(inputRing, hopSize, inputRing, 0, hopSize)
            for (i in 0 until hopSize) {
                inputRing[hopSize + i] = hopPcm[i] / 32768f
            }
            System.arraycopy(inputRing, 0, workFrame, 0, frameSize)

            stft.forward(workFrame, real, imag)
            stft.computeMagnitude(real, imag, mag)

            val features = extractor.extractFrameFeatures(workFrame, mag)
            updateNoiseFloorDb(features.rmsDb, features.voicedScore, features.primarySalience)

            val speechGateDb = (noiseFloorDb + 4.0f).coerceIn(-56f, -24f)
            val isSpeech = features.rmsDb > speechGateDb &&
                (features.voicedScore >= 0.22f || features.primaryPitchHz > 0f)
            val snrDb = (features.rmsDb - noiseFloorDb).coerceIn(-8f, 35f)

            // Cue 1: Simultaneous dual harmonic combs (with explicit harmonic-ratio exclusion)
            val isDualPitch = isSpeech && isDistinctSecondaryPitch(
                primaryHz = features.primaryPitchHz,
                primarySalience = features.primarySalience,
                secondaryHz = features.secondaryPitchHz,
                secondarySalience = features.secondarySalience
            )

            // Push preliminary record so rolling window analysis includes current hop
            val prelimRecord = HopRecord(
                timestampMs = timestampMs,
                rmsDb = features.rmsDb,
                snrDb = snrDb,
                voicedScore = features.voicedScore,
                primaryPitchHz = features.primaryPitchHz,
                primarySalience = features.primarySalience,
                secondaryPitchHz = if (isDualPitch) features.secondaryPitchHz else 0f,
                secondarySalience = if (isDualPitch) features.secondarySalience else 0f,
                isSpeech = isSpeech,
                isDualPitch = isDualPitch,
                overlapDetected = false,
                simultaneousVoices = if (isSpeech) 1 else 0,
                voiceprint = features.voiceprint
            )

            // Analyze last 40 hops (640 ms) for rolling cross-talk tracks and dual-pitch persistence
            val tracks = mutableListOf<ShortTermTrack>()
            val secondaryPitchesRecent = mutableListOf<Float>()
            var dualPitchInLast8Voiced = 0
            var dualPitchInLast10Voiced = 0
            var voicedSeen = 0

            val windowCount = minOf(ROLLING_TRACK_HOPS - 1, historyCount)
            fun inspectHop(rec: HopRecord) {
                if (rec.isSpeech && rec.primaryPitchHz > 0f && rec.voicedScore >= 0.28f && rec.primarySalience >= 0.12f) {
                    voicedSeen++
                    if (rec.isDualPitch) {
                        if (voicedSeen <= 8) dualPitchInLast8Voiced++
                        if (voicedSeen <= 10) {
                            dualPitchInLast10Voiced++
                            secondaryPitchesRecent.add(rec.secondaryPitchHz)
                        }
                    }
                    assignToShortTermTrack(tracks, rec.primaryPitchHz, rec.voiceprint)
                }
            }

            // Inspect current hop first (most recent) then walk backwards for voiced recency counts
            inspectHop(prelimRecord)
            for (back in 1..windowCount) {
                val idx = (historyWritePos - back + HISTORY_CAPACITY) % HISTORY_CAPACITY
                val rec = history[idx] ?: continue
                inspectHop(rec)
            }

            val activeTracks = tracks.filter { it.count >= MIN_TRACK_HOPS }
            val activePitches = activeTracks
                .sortedByDescending { it.count }
                .map { it.meanPitch() }
                .toMutableList()

            // Merge confirmed secondary pitches (>= 3 dual-pitch hops in last 10 voiced hops) into active list
            var confirmedSecondaryPitch = 0f
            if (dualPitchInLast10Voiced >= 3 && secondaryPitchesRecent.isNotEmpty()) {
                val secClusters = mutableListOf<MutableList<Float>>()
                for (sp in secondaryPitchesRecent) {
                    val existing = secClusters.firstOrNull { cluster ->
                        PitchAndVoiceprintExtractor.semitoneDistance(sp, cluster.average().toFloat()) <= 4.0f
                    }
                    if (existing != null) {
                        existing.add(sp)
                    } else {
                        secClusters.add(mutableListOf(sp))
                    }
                }
                val bestSec = secClusters.maxByOrNull { it.size }
                if (bestSec != null && bestSec.size >= 2) {
                    val secMean = bestSec.average().toFloat()
                    confirmedSecondaryPitch = secMean
                    val alreadyTracked = activePitches.any { existingP ->
                        PitchAndVoiceprintExtractor.semitoneDistance(existingP, secMean) <= 3.5f ||
                            isHarmonicAlias(existingP, secMean)
                    }
                    if (!alreadyTracked) {
                        activePitches.add(secMean)
                    }
                }
            }

            val rawOverlap = (dualPitchInLast8Voiced >= 3) || (activeTracks.size >= 2)
            if (rawOverlap) {
                overlapHoldRemaining = OVERLAP_HOLD_HOPS
            } else if (overlapHoldRemaining > 0) {
                overlapHoldRemaining--
            }

            val overlapDetected = rawOverlap || (overlapHoldRemaining > 0 && isSpeech)
            val simultaneousCount = when {
                !isSpeech && overlapHoldRemaining == 0 -> 0
                else -> maxOf(if (overlapDetected) 2 else 1, activePitches.size).coerceAtMost(3)
            }

            val finalRecord = prelimRecord.copy(
                overlapDetected = overlapDetected,
                simultaneousVoices = simultaneousCount
            )
            history[historyWritePos] = finalRecord
            historyWritePos = (historyWritePos + 1) % HISTORY_CAPACITY
            if (historyCount < HISTORY_CAPACITY) historyCount++

            val instantConfidence = computeInstantConfidence(snrDb, features.voicedScore, overlapDetected, isSpeech)

            val reportedPrimary = when {
                activePitches.isNotEmpty() -> activePitches.first()
                features.primaryPitchHz > 0f && isSpeech -> features.primaryPitchHz
                else -> 0f
            }
            val reportedSecondary = when {
                activePitches.size >= 2 -> activePitches[1]
                confirmedSecondaryPitch > 0f -> confirmedSecondaryPitch
                isDualPitch -> features.secondaryPitchHz
                else -> 0f
            }

            return RealtimeOverlapTelemetry(
                rmsDb = features.rmsDb,
                estimatedSnrDb = snrDb,
                isSpeechActive = isSpeech,
                primaryPitchHz = reportedPrimary,
                secondaryPitchHz = reportedSecondary,
                overlapDetected = overlapDetected,
                simultaneousVoiceCount = simultaneousCount,
                activePitchesHz = activePitches.take(3),
                instantConfidence = instantConfidence
            )
        }
    }

    fun summarizeWindow(startMs: Long, endMs: Long): UtteranceWindowAnalysis {
        synchronized(historyLock) {
            val safeEnd = maxOf(startMs, endMs)
            val speechRecords = collectSpeechRecords(startMs, safeEnd).let { initial ->
                if (initial.size >= 4) {
                    initial
                } else {
                    collectSpeechRecords(safeEnd - 2200L, safeEnd)
                }
            }

            if (speechRecords.isEmpty()) {
                return UtteranceWindowAnalysis(
                    dominantVoiceprint = FloatArray(16),
                    dominantPitchHz = 0f,
                    secondaryPitchHz = 0f,
                    overlapRatio = 0f,
                    overlapSeverity = OverlapSeverity.NONE,
                    peakSimultaneousVoices = 1,
                    distinctVoiceCountInWindow = 1,
                    snrDb = 0f,
                    acousticClarity = 0.45f,
                    conversationConfidence = 0.50f,
                    speechFrameCount = 0
                )
            }

            val tracks = mutableListOf<ShortTermTrack>()
            val secondaryPitches = mutableListOf<Float>()
            var overlapFrames = 0
            var peakVoices = 1
            var snrSum = 0f

            for (rec in speechRecords) {
                if (rec.overlapDetected || rec.isDualPitch) overlapFrames++
                if (rec.simultaneousVoices > peakVoices) peakVoices = rec.simultaneousVoices
                snrSum += rec.snrDb
                if (rec.isDualPitch && rec.secondaryPitchHz > 0f) {
                    secondaryPitches.add(rec.secondaryPitchHz)
                }
                if (rec.primaryPitchHz > 0f && rec.voicedScore >= 0.24f && rec.primarySalience >= 0.10f) {
                    val weight = rec.voicedScore * (if (rec.isDualPitch) 0.45f else 1.0f)
                    assignToShortTermTrack(tracks, rec.primaryPitchHz, rec.voiceprint, weight = weight)
                }
            }

            // If no pitched voiced anchors crossed threshold, aggregate all speech voiceprints
            val validTracks = tracks.filter { it.count >= MIN_TRACK_HOPS }.sortedByDescending { it.weightSum }
            val dominantVp: FloatArray
            val dominantPitch: Float
            if (validTracks.isNotEmpty()) {
                dominantVp = PitchAndVoiceprintExtractor.l2Normalize(validTracks.first().centroid)
                dominantPitch = validTracks.first().meanPitch()
            } else {
                val fallbackCentroid = FloatArray(16)
                var wSum = 0f
                var pSum = 0f
                var pW = 0f
                for (rec in speechRecords) {
                    val w = rec.voicedScore.coerceAtLeast(0.15f)
                    if (rec.voiceprint.size == 16) {
                        for (i in 0 until 16) fallbackCentroid[i] += rec.voiceprint[i] * w
                    }
                    wSum += w
                    if (rec.primaryPitchHz > 0f) {
                        pSum += rec.primaryPitchHz * w
                        pW += w
                    }
                }
                dominantVp = PitchAndVoiceprintExtractor.l2Normalize(fallbackCentroid)
                dominantPitch = if (pW > 1e-6f) pSum / pW else 0f
            }

            val secondaryPitch = when {
                validTracks.size >= 2 -> validTracks[1].meanPitch()
                secondaryPitches.size >= 2 -> secondaryPitches.average().toFloat()
                else -> 0f
            }

            val overlapRatio = (overlapFrames.toFloat() / speechRecords.size.toFloat()).coerceIn(0f, 1f)
            val severity = when {
                overlapRatio < 0.12f && peakVoices <= 1 -> OverlapSeverity.NONE
                overlapRatio < 0.30f -> OverlapSeverity.LOW
                overlapRatio < 0.55f -> OverlapSeverity.MODERATE
                else -> OverlapSeverity.SEVERE
            }

            val avgSnrDb = (snrSum / speechRecords.size.toFloat()).coerceIn(-8f, 35f)
            val clarity = (0.38f + 0.42f * ((avgSnrDb + 2f) / 22f).coerceIn(0f, 1f) +
                0.20f * (1f - overlapRatio)).coerceIn(0.18f, 0.98f)
            val convConf = (0.48f + 0.28f * ((avgSnrDb + 2f) / 20f).coerceIn(0f, 1f) +
                0.16f * (1f - overlapRatio) +
                0.08f * (speechRecords.size / 35f).coerceIn(0.2f, 1.0f)).coerceIn(0.25f, 0.98f)

            val distinctCount = maxOf(
                1,
                validTracks.size,
                if (secondaryPitches.size >= 3) 2 else 1
            ).coerceAtMost(3)

            return UtteranceWindowAnalysis(
                dominantVoiceprint = dominantVp,
                dominantPitchHz = dominantPitch,
                secondaryPitchHz = secondaryPitch,
                overlapRatio = overlapRatio,
                overlapSeverity = severity,
                peakSimultaneousVoices = maxOf(peakVoices, if (severity != OverlapSeverity.NONE) 2 else 1).coerceAtMost(3),
                distinctVoiceCountInWindow = distinctCount,
                snrDb = avgSnrDb,
                acousticClarity = clarity,
                conversationConfidence = convConf,
                speechFrameCount = speechRecords.size
            )
        }
    }

    private fun collectSpeechRecords(startMs: Long, endMs: Long): List<HopRecord> {
        val result = ArrayList<HopRecord>()
        val oldestOffset = historyCount
        for (back in oldestOffset downTo 1) {
            val idx = (historyWritePos - back + HISTORY_CAPACITY) % HISTORY_CAPACITY
            val rec = history[idx] ?: continue
            if (rec.timestampMs in startMs..endMs && rec.isSpeech) {
                result.add(rec)
            }
        }
        return result
    }

    private fun assignToShortTermTrack(
        tracks: MutableList<ShortTermTrack>,
        pitchHz: Float,
        voiceprint: FloatArray,
        weight: Float = 1f
    ) {
        var bestTrack: ShortTermTrack? = null
        var bestDist = Float.MAX_VALUE
        for (track in tracks) {
            val meanP = track.meanPitch()
            val semi = PitchAndVoiceprintExtractor.semitoneDistance(pitchHz, meanP)
            val normVp = PitchAndVoiceprintExtractor.l2Normalize(track.centroid)
            val timbreSim = PitchAndVoiceprintExtractor.cepstralTimbreSimilarity(voiceprint, normVp)
            val matches = semi <= 4.5f || (semi <= 7.5f && timbreSim >= 0.72f)
            if (matches && semi < bestDist) {
                bestDist = semi
                bestTrack = track
            }
        }
        if (bestTrack != null) {
            bestTrack.add(pitchHz, voiceprint, weight)
        } else if (tracks.size < 4) {
            val created = ShortTermTrack()
            created.add(pitchHz, voiceprint, weight)
            tracks.add(created)
        }
    }

    private fun isDistinctSecondaryPitch(
        primaryHz: Float,
        primarySalience: Float,
        secondaryHz: Float,
        secondarySalience: Float
    ): Boolean {
        if (primaryHz <= 0f || secondaryHz <= 0f) return false
        if (primarySalience < 0.13f || secondarySalience < 0.15f) return false
        if (PitchAndVoiceprintExtractor.semitoneDistance(primaryHz, secondaryHz) < 3.2f) return false
        return !isHarmonicAlias(primaryHz, secondaryHz)
    }

    private fun isHarmonicAlias(primaryHz: Float, secondaryHz: Float): Boolean {
        if (primaryHz <= 0f || secondaryHz <= 0f) return false
        val ratio = secondaryHz / primaryHz
        val nearDouble = abs(ratio - 2.0f) < 0.13f
        val nearTriple = abs(ratio - 3.0f) < 0.13f
        val nearHalf = abs(ratio - 0.5f) < 0.08f
        val nearThird = abs(ratio - (1f / 3f)) < 0.08f
        return nearDouble || nearTriple || nearHalf || nearThird
    }

    private fun updateNoiseFloorDb(rmsDb: Float, voicedScore: Float, primarySalience: Float) {
        if (!noiseInitialized) {
            noiseFloorDb = rmsDb.coerceIn(-75f, -35f)
            noiseInitialized = true
            return
        }
        val isLikelyNoise = voicedScore < 0.28f && primarySalience < 0.13f
        val alpha = when {
            rmsDb < noiseFloorDb -> 0.14f
            isLikelyNoise -> 0.025f
            else -> 0.002f
        }
        noiseFloorDb = ((1f - alpha) * noiseFloorDb + alpha * rmsDb).coerceIn(-78f, -26f)
    }

    private fun computeInstantConfidence(
        snrDb: Float,
        voicedScore: Float,
        overlapDetected: Boolean,
        isSpeech: Boolean
    ): Float {
        if (!isSpeech) return 0.35f
        val snrNorm = ((snrDb + 2f) / 22f).coerceIn(0f, 1f)
        val base = 0.28f + 0.52f * snrNorm + 0.20f * voicedScore
        val penalty = if (overlapDetected) 0.14f else 0f
        return (base - penalty).coerceIn(0.12f, 0.98f)
    }

    companion object {
        private const val HISTORY_CAPACITY = 2048 // ~32.7 seconds at 16 ms/hop
        private const val ROLLING_TRACK_HOPS = 40 // 640 ms rolling cross-talk tracker
        private const val MIN_TRACK_HOPS = 3
        private const val OVERLAP_HOLD_HOPS = 18 // 288 ms hold prevents flicker between syllables
    }
}
