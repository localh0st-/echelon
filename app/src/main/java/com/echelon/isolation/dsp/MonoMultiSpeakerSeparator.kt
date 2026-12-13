package com.echelon.isolation.dsp

import com.echelon.isolation.model.OverlapSeverity
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.sqrt

data class SeparatedSpeakerCluster(
    val localClusterId: String,
    val stemPcm: ShortArray,
    val voiceprint: FloatArray,
    val meanPitchHz: Float,
    val snrDb: Float,
    val overlapRatio: Float,
    val overlapSeverity: OverlapSeverity,
    val acousticClarity: Float,
    val conversationIsolationConfidence: Float,
    val activeFrameCount: Int,
    val startOffsetMs: Long,
    val endOffsetMs: Long
)

data class BatchSeparationResult(
    val clusters: List<SeparatedSpeakerCluster>,
    val overallOverlapRatio: Float,
    val ambientNoiseFloorDb: Float
)

class MonoMultiSpeakerSeparator(
    private val sampleRate: Int = 16000,
    private val stft: StftProcessor = StftProcessor(frameSize = 512, hopSize = 256),
    private val extractor: PitchAndVoiceprintExtractor = PitchAndVoiceprintExtractor(sampleRate, 512)
) {
    private data class AnalyzedFrame(
        val index: Int,
        val real: FloatArray,
        val imag: FloatArray,
        val mag: FloatArray,
        val features: FrameAcousticFeatures,
        val isSpeech: Boolean,
        val isOverlap: Boolean
    )

    private class MutableCluster(
        val centroid: FloatArray,
        var pitchSum: Float,
        var count: Int,
        val frameIndices: MutableList<Int> = mutableListOf(),
        val framePitches: MutableList<Float> = mutableListOf(),
        var overlapFrames: Int = 0
    ) {
        fun addFrame(frameIdx: Int, voiceprint: FloatArray, pitchHz: Float, isOverlap: Boolean) {
            val weight = 1f / (count + 1)
            for (i in centroid.indices) {
                centroid[i] = centroid[i] * (1f - weight) + voiceprint[i] * weight
            }
            val normalized = PitchAndVoiceprintExtractor.l2Normalize(centroid)
            System.arraycopy(normalized, 0, centroid, 0, centroid.size)
            if (pitchHz > 0f) {
                pitchSum += pitchHz
                framePitches.add(pitchHz)
            }
            count++
            frameIndices.add(frameIdx)
            if (isOverlap) overlapFrames++
        }

        fun meanPitch(): Float = if (framePitches.isEmpty()) 0f else pitchSum / framePitches.size
    }

    fun separateBatch(
        rawMixPcm: ShortArray,
        backgroundResidualPcm: ShortArray = rawMixPcm
    ): BatchSeparationResult {
        val analysisPcm = if (backgroundResidualPcm.size >= stft.frameSize) backgroundResidualPcm else rawMixPcm
        if (analysisPcm.size < stft.frameSize) {
            return BatchSeparationResult(emptyList(), 0f, -60f)
        }

        val residualFloat = FloatArray(analysisPcm.size) { i ->
            analysisPcm[i] / 32768f
        }

        val frameSize = stft.frameSize
        val hopSize = stft.hopSize
        val numFrames = ((residualFloat.size - frameSize) / hopSize) + 1
        if (numFrames <= 0) {
            return BatchSeparationResult(emptyList(), 0f, -60f)
        }

        val frames = ArrayList<AnalyzedFrame>(numFrames)
        val frameBuf = FloatArray(frameSize)
        val rmsList = FloatArray(numFrames)

        for (t in 0 until numFrames) {
            val start = t * hopSize
            System.arraycopy(residualFloat, start, frameBuf, 0, frameSize)

            val resReal = FloatArray(frameSize)
            val resImag = FloatArray(frameSize)
            val resMag = FloatArray(stft.numBins)
            stft.forward(frameBuf, resReal, resImag)
            stft.computeMagnitude(resReal, resImag, resMag)

            val features = extractor.extractFrameFeatures(frameBuf, resMag)
            rmsList[t] = features.rmsDb

            val isOverlap = features.secondaryPitchHz > 0f &&
                features.secondarySalience >= 0.14f &&
                features.primaryPitchHz > 0f &&
                abs(features.secondaryPitchHz - features.primaryPitchHz) > features.primaryPitchHz * 0.15f

            frames.add(
                AnalyzedFrame(
                    index = t,
                    real = resReal,
                    imag = resImag,
                    mag = resMag,
                    features = features,
                    isSpeech = false,
                    isOverlap = isOverlap
                )
            )
        }

        val sortedRms = rmsList.sortedArray()
        val unvoicedRms = frames
            .filter { it.features.primarySalience < 0.14f && it.features.voicedScore < 0.30f }
            .map { it.features.rmsDb }
            .sorted()
        val noiseFloorDb = if (unvoicedRms.isNotEmpty()) {
            unvoicedRms[(unvoicedRms.size * 0.25f).toInt().coerceIn(0, unvoicedRms.lastIndex)]
        } else {
            minOf(
                sortedRms[(sortedRms.size * 0.15f).toInt().coerceIn(0, sortedRms.lastIndex)],
                -32f
            )
        }
        val speechThresholdDb = (noiseFloorDb + 3.8f).coerceIn(-58f, -24f)

        val speechFrames = ArrayList<AnalyzedFrame>()
        var overlapCount = 0
        for (i in frames.indices) {
            val f = frames[i]
            val active = f.features.rmsDb > speechThresholdDb &&
                (f.features.voicedScore >= 0.22f || f.features.primaryPitchHz > 0f)
            if (active) {
                val updated = f.copy(isSpeech = true)
                frames[i] = updated
                speechFrames.add(updated)
                if (updated.isOverlap) overlapCount++
            }
        }

        if (speechFrames.size < 4) {
            return BatchSeparationResult(
                clusters = emptyList(),
                overallOverlapRatio = 0f,
                ambientNoiseFloorDb = noiseFloorDb
            )
        }

        // Cluster active frames by 16-D voiceprint similarity + pitch separation
        val clusters = mutableListOf<MutableCluster>()
        for (sf in speechFrames) {
            val vp = sf.features.voiceprint
            val pitch = sf.features.primaryPitchHz
            var bestIdx = -1
            var bestScore = Float.NEGATIVE_INFINITY

            for (cIdx in clusters.indices) {
                val cluster = clusters[cIdx]
                val sim = PitchAndVoiceprintExtractor.cosineSimilarity(vp, cluster.centroid)
                val meanP = cluster.meanPitch()
                val pitchCompat = if (pitch > 0f && meanP > 0f) {
                    val relDiff = abs(pitch - meanP) / maxOf(pitch, meanP)
                    if (relDiff > 0.26f) -0.45f else 0.10f * (1f - relDiff)
                } else {
                    0f
                }
                val combined = sim + pitchCompat
                if (combined > bestScore) {
                    bestScore = combined
                    bestIdx = cIdx
                }
            }

            if (bestIdx >= 0 && bestScore >= 0.74f) {
                clusters[bestIdx].addFrame(sf.index, vp, pitch, sf.isOverlap)
            } else if (clusters.size < 4) {
                val mc = MutableCluster(
                    centroid = vp.copyOf(),
                    pitchSum = 0f,
                    count = 0
                )
                mc.addFrame(sf.index, vp, pitch, sf.isOverlap)
                clusters.add(mc)
            } else if (bestIdx >= 0) {
                clusters[bestIdx].addFrame(sf.index, vp, pitch, sf.isOverlap)
            }
        }

        // Keep meaningful clusters (>= 5 frames ~80ms)
        val validClusters = clusters.filter { it.count >= 5 }.sortedByDescending { it.count }
        if (validClusters.isEmpty()) {
            return BatchSeparationResult(
                clusters = emptyList(),
                overallOverlapRatio = overlapCount.toFloat() / speechFrames.size,
                ambientNoiseFloorDb = noiseFloorDb
            )
        }

        val frameOwnership = IntArray(numFrames) { -1 }
        val clusterHarmonicCombs = Array(validClusters.size) { cIdx ->
            val pitch = validClusters[cIdx].meanPitch()
            PitchAndVoiceprintExtractor.buildHarmonicCombMask(
                pitchHz = pitch,
                numBins = stft.numBins,
                sampleRate = sampleRate,
                frameSize = frameSize,
                bandwidthHz = 26f
            )
        }

        for (cIdx in validClusters.indices) {
            for (fIdx in validClusters[cIdx].frameIndices) {
                frameOwnership[fIdx] = cIdx
            }
        }

        // Consonant temporal hangover (±3 frames = ±48 ms) preserves unvoiced onset/coda plosives & fricatives
        val baseOwnership = frameOwnership.copyOf()
        for (t in 0 until numFrames) {
            if (baseOwnership[t] == -1 && frames[t].features.rmsDb > noiseFloorDb + 2.0f) {
                var nearestCluster = -1
                var bestDist = 4
                for (delta in -3..3) {
                    val idx = t + delta
                    if (idx in 0 until numFrames && baseOwnership[idx] >= 0) {
                        val d = abs(delta)
                        if (d < bestDist) {
                            bestDist = d
                            nearestCluster = baseOwnership[idx]
                        }
                    }
                }
                if (nearestCluster >= 0) {
                    frameOwnership[t] = nearestCluster
                }
            }
        }

        val hopDurationMs = (hopSize * 1000L) / sampleRate
        val resultClusters = ArrayList<SeparatedSpeakerCluster>(validClusters.size)

        for (cIdx in validClusters.indices) {
            val cluster = validClusters[cIdx]
            val outFloat = FloatArray(residualFloat.size)
            val realBuf = FloatArray(frameSize)
            val imagBuf = FloatArray(frameSize)
            val timeOut = FloatArray(frameSize)
            val workImag = FloatArray(frameSize)
            val mask = FloatArray(stft.numBins)
            val prevMask = FloatArray(stft.numBins) { 0.5f }
            val comb = clusterHarmonicCombs[cIdx]

            var clusterSignalEnergy = 1e-6f
            var clusterResidualEnergy = 1e-6f

            for (t in 0 until numFrames) {
                val owner = frameOwnership[t]
                val f = frames[t]
                val isOwner = owner == cIdx
                val hasSecondaryMatch = validClusters.size > 1 &&
                    f.isOverlap &&
                    cluster.meanPitch() > 0f &&
                    f.features.secondaryPitchHz > 0f &&
                    abs(f.features.secondaryPitchHz - cluster.meanPitch()) < cluster.meanPitch() * 0.22f

                val temporalGain = when {
                    isOwner -> 1.0f
                    hasSecondaryMatch -> 0.85f
                    owner >= 0 -> 0.16f
                    else -> 0.12f
                }

                if (validClusters.size == 1) {
                    val soloGain = if (isOwner) 0.95f else 0.25f
                    for (k in 0 until stft.numBins) {
                        val smoothed = 0.28f * prevMask[k] + 0.72f * soloGain
                        mask[k] = smoothed
                        prevMask[k] = smoothed

                        val binPower = f.mag[k] * f.mag[k]
                        if (isOwner) {
                            clusterSignalEnergy += binPower * smoothed
                            clusterResidualEnergy += binPower * (1f - smoothed) * 0.5f
                        }
                    }
                } else {
                    for (k in 0 until stft.numBins) {
                        var sumOtherCombs = 0.08f
                        for (otherIdx in validClusters.indices) {
                            if (otherIdx != cIdx) {
                                sumOtherCombs += clusterHarmonicCombs[otherIdx][k] * 0.7f
                            }
                        }
                        val effectiveComb = f.features.voicedScore * comb[k] + (1f - f.features.voicedScore) * 0.75f
                        val targetSpectral = effectiveComb * temporalGain
                        val irm = (targetSpectral / (targetSpectral + sumOtherCombs + 0.05f))
                            .coerceIn(0.03f, 1.0f)
                        val smoothed = 0.28f * prevMask[k] + 0.72f * irm
                        mask[k] = smoothed
                        prevMask[k] = smoothed

                        val binPower = f.mag[k] * f.mag[k]
                        if (isOwner || hasSecondaryMatch) {
                            clusterSignalEnergy += binPower * smoothed
                            clusterResidualEnergy += binPower * (1f - smoothed) * 0.5f
                        }
                    }
                }

                System.arraycopy(f.real, 0, realBuf, 0, frameSize)
                System.arraycopy(f.imag, 0, imagBuf, 0, frameSize)
                stft.applyMaskSymmetric(realBuf, imagBuf, mask)
                stft.inverse(realBuf, imagBuf, timeOut, workImag)

                val pos = t * hopSize
                for (i in 0 until frameSize) {
                    if (pos + i < outFloat.size) {
                        outFloat[pos + i] += timeOut[i]
                    }
                }
            }

            val firstFrame = cluster.frameIndices.minOrNull() ?: 0
            val lastFrame = cluster.frameIndices.maxOrNull() ?: 0

            val trimStartSample = (firstFrame - 8).coerceAtLeast(0) * hopSize
            val trimEndSample = minOf(outFloat.size, (lastFrame + 12) * hopSize)
            val trimmedLen = trimEndSample - trimStartSample
            val minTrimLen = minOf(outFloat.size, sampleRate)
            val activeFloat = if (trimmedLen >= minTrimLen) {
                outFloat.copyOfRange(trimStartSample, trimEndSample)
            } else {
                outFloat
            }

            val stemPcm = ShortArray(activeFloat.size) { i ->
                (activeFloat[i] * 32768f).roundToInt().coerceIn(-32768, 32767).toShort()
            }

            val snrDb = (10f * log10(clusterSignalEnergy / (clusterResidualEnergy + 1e-6f)))
                .coerceIn(-8f, 30f)
            val clusterOverlapRatio = (cluster.overlapFrames.toFloat() / cluster.count.coerceAtLeast(1))
                .coerceIn(0f, 1f)
            val severity = when {
                clusterOverlapRatio < 0.12f -> OverlapSeverity.NONE
                clusterOverlapRatio < 0.30f -> OverlapSeverity.LOW
                clusterOverlapRatio < 0.55f -> OverlapSeverity.MODERATE
                else -> OverlapSeverity.SEVERE
            }
            val clarity = (0.35f + 0.45f * ((snrDb + 4f) / 24f).coerceIn(0f, 1f) +
                0.20f * (1f - clusterOverlapRatio)).coerceIn(0.15f, 0.98f)

            var simSum = 0f
            for (fIdx in cluster.frameIndices) {
                simSum += PitchAndVoiceprintExtractor.cosineSimilarity(
                    frames[fIdx].features.voiceprint,
                    cluster.centroid
                )
            }
            val cohesion = (simSum / cluster.frameIndices.size.coerceAtLeast(1)).coerceIn(0f, 1f)
            val durationStability = (cluster.count / 30f).coerceIn(0.25f, 1.0f)
            val snrFactor = ((snrDb + 3f) / 18f).coerceIn(0f, 1f)
            val convIsolationConf = (
                0.42f * cohesion +
                    0.26f * snrFactor +
                    0.18f * (1f - clusterOverlapRatio) +
                    0.14f * durationStability
                ).coerceIn(0.18f, 0.98f)

            resultClusters.add(
                SeparatedSpeakerCluster(
                    localClusterId = "CLU_${cIdx + 1}",
                    stemPcm = stemPcm,
                    voiceprint = cluster.centroid.copyOf(),
                    meanPitchHz = cluster.meanPitch(),
                    snrDb = snrDb,
                    overlapRatio = clusterOverlapRatio,
                    overlapSeverity = severity,
                    acousticClarity = clarity,
                    conversationIsolationConfidence = convIsolationConf,
                    activeFrameCount = cluster.count,
                    startOffsetMs = firstFrame * hopDurationMs,
                    endOffsetMs = (lastFrame + 1) * hopDurationMs
                )
            )
        }

        return BatchSeparationResult(
            clusters = resultClusters,
            overallOverlapRatio = (overlapCount.toFloat() / speechFrames.size.coerceAtLeast(1)).coerceIn(0f, 1f),
            ambientNoiseFloorDb = noiseFloorDb
        )
    }
}
