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
        var totalWeight: Float = 0f,
        var weightedPitchSum: Float = 0f,
        var pitchWeight: Float = 0f,
        var count: Int = 0,
        var lastFrameIdx: Int = -100,
        val frameIndices: MutableList<Int> = mutableListOf(),
        var overlapFrames: Int = 0
    ) {
        fun addFrame(
            frameIdx: Int,
            voiceprint: FloatArray,
            pitchHz: Float,
            qualityWeight: Float,
            isOverlap: Boolean
        ) {
            val w = qualityWeight.coerceAtLeast(0.05f)
            val nextTotal = totalWeight + w
            val alpha = w / nextTotal
            for (i in centroid.indices) {
                centroid[i] = centroid[i] * (1f - alpha) + voiceprint[i] * alpha
            }
            totalWeight = nextTotal
            val normalized = PitchAndVoiceprintExtractor.l2Normalize(centroid)
            System.arraycopy(normalized, 0, centroid, 0, centroid.size)
            if (pitchHz > 0f) {
                weightedPitchSum += pitchHz * w
                pitchWeight += w
            }
            count++
            if (frameIdx > lastFrameIdx) {
                lastFrameIdx = frameIdx
            }
            frameIndices.add(frameIdx)
            if (isOverlap) overlapFrames++
        }

        fun meanPitch(): Float = if (pitchWeight <= 1e-6f) 0f else weightedPitchSum / pitchWeight

        fun mergeFrom(other: MutableCluster) {
            val wSelf = totalWeight.coerceAtLeast(0.05f)
            val wOther = other.totalWeight.coerceAtLeast(0.05f)
            val combinedTotal = wSelf + wOther
            for (i in centroid.indices) {
                centroid[i] = (centroid[i] * wSelf + other.centroid[i] * wOther) / combinedTotal
            }
            val normalized = PitchAndVoiceprintExtractor.l2Normalize(centroid)
            System.arraycopy(normalized, 0, centroid, 0, centroid.size)
            totalWeight = combinedTotal
            weightedPitchSum += other.weightedPitchSum
            pitchWeight += other.pitchWeight
            val mergedIndices = (frameIndices + other.frameIndices).distinct().sorted()
            frameIndices.clear()
            frameIndices.addAll(mergedIndices)
            count = frameIndices.size
            lastFrameIdx = maxOf(lastFrameIdx, other.lastFrameIdx)
            overlapFrames += other.overlapFrames
        }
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

        // 3-frame median-like pitch glitch smoother
        for (t in 1 until numFrames - 1) {
            val fPrev = frames[t - 1]
            val fCur = frames[t]
            val fNext = frames[t + 1]
            val pPrev = fPrev.features.primaryPitchHz
            val pCur = fCur.features.primaryPitchHz
            val pNext = fNext.features.primaryPitchHz
            if (pPrev > 0f && pCur > 0f && pNext > 0f) {
                val prevNextDist = PitchAndVoiceprintExtractor.semitoneDistance(pPrev, pNext)
                val smoothedPitch = 0.5f * (pPrev + pNext)
                val curDist = PitchAndVoiceprintExtractor.semitoneDistance(pCur, smoothedPitch)
                if (prevNextDist <= 3.5f && curDist > 6.0f) {
                    val vpCopy = fCur.features.voiceprint.copyOf()
                    vpCopy[12] = 0.5f * (fPrev.features.voiceprint[12] + fNext.features.voiceprint[12])
                    val normalizedVp = PitchAndVoiceprintExtractor.l2Normalize(vpCopy)
                    frames[t] = fCur.copy(
                        features = fCur.features.copy(
                            primaryPitchHz = smoothedPitch,
                            voiceprint = normalizedVp
                        )
                    )
                }
            }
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

        // Stage A: Cluster voiced anchor frames by 16-D voiceprint similarity + smooth semitone compatibility
        val clusters = mutableListOf<MutableCluster>()
        val voicedAnchors = speechFrames.filter {
            it.features.primaryPitchHz > 0f && it.features.voicedScore >= 0.26f && it.features.primarySalience >= 0.12f
        }
        val unvoicedOrWeak = speechFrames.filterNot {
            it.features.primaryPitchHz > 0f && it.features.voicedScore >= 0.26f && it.features.primarySalience >= 0.12f
        }

        if (voicedAnchors.isNotEmpty()) {
            for (sf in voicedAnchors) {
                val vp = sf.features.voiceprint
                val pitch = sf.features.primaryPitchHz
                val snrWeight = ((sf.features.rmsDb - noiseFloorDb) / 18f).coerceIn(0.25f, 1.0f)
                val qualityWeight = sf.features.voicedScore * snrWeight * (if (sf.isOverlap) 0.45f else 1.0f)

                var bestIdx = -1
                var bestScore = Float.NEGATIVE_INFINITY

                for (cIdx in clusters.indices) {
                    val cluster = clusters[cIdx]
                    val sim = PitchAndVoiceprintExtractor.cosineSimilarity(vp, cluster.centroid)
                    val meanP = cluster.meanPitch()
                    val pitchCompat = PitchAndVoiceprintExtractor.semitonePitchCompatibility(pitch, meanP)
                    val continuityBonus = if (
                        sf.index - cluster.lastFrameIdx <= 14 &&
                        meanP > 0f &&
                        PitchAndVoiceprintExtractor.semitoneDistance(pitch, meanP) <= 5.0f
                    ) {
                        0.08f
                    } else {
                        0f
                    }
                    val combined = sim + pitchCompat + continuityBonus
                    if (combined > bestScore) {
                        bestScore = combined
                        bestIdx = cIdx
                    }
                }

                if (bestIdx >= 0 && bestScore >= 0.66f) {
                    clusters[bestIdx].addFrame(sf.index, vp, pitch, qualityWeight, sf.isOverlap)
                } else if (clusters.size < 6) {
                    val mc = MutableCluster(centroid = FloatArray(vp.size))
                    mc.addFrame(sf.index, vp, pitch, qualityWeight, sf.isOverlap)
                    clusters.add(mc)
                } else if (bestIdx >= 0) {
                    clusters[bestIdx].addFrame(sf.index, vp, pitch, qualityWeight, sf.isOverlap)
                }
            }

            // Stage B: Attach weak/unvoiced speech frames without shifting cluster pitch or centroid
            if (clusters.isNotEmpty()) {
                for (sf in unvoicedOrWeak) {
                    var bestIdx = 0
                    var bestScore = Float.NEGATIVE_INFINITY
                    for (cIdx in clusters.indices) {
                        val cluster = clusters[cIdx]
                        val sim = PitchAndVoiceprintExtractor.cosineSimilarity(sf.features.voiceprint, cluster.centroid)
                        var minDist = 999
                        for (idx in cluster.frameIndices) {
                            val d = abs(idx - sf.index)
                            if (d < minDist) minDist = d
                        }
                        val temporalBonus = if (minDist <= 16) 0.18f * (1f - minDist / 16f) else 0f
                        val score = sim + temporalBonus
                        if (score > bestScore) {
                            bestScore = score
                            bestIdx = cIdx
                        }
                    }
                    clusters[bestIdx].addFrame(
                        frameIdx = sf.index,
                        voiceprint = sf.features.voiceprint,
                        pitchHz = 0f,
                        qualityWeight = 0.12f,
                        isOverlap = sf.isOverlap
                    )
                }
            }
        } else {
            val fallbackCluster = MutableCluster(centroid = FloatArray(16))
            for (sf in speechFrames) {
                fallbackCluster.addFrame(
                    frameIdx = sf.index,
                    voiceprint = sf.features.voiceprint,
                    pitchHz = sf.features.primaryPitchHz,
                    qualityWeight = 0.25f,
                    isOverlap = sf.isOverlap
                )
            }
            clusters.add(fallbackCluster)
        }

        // Stage C: Recover simultaneous secondary speakers hidden beneath a louder primary speaker
        val secondaryCandidates = speechFrames.filter { sf ->
            sf.isOverlap &&
                sf.features.secondaryPitchHz > 0f &&
                sf.features.secondarySalience >= 0.16f &&
                clusters.none { c ->
                    c.meanPitch() > 0f &&
                        PitchAndVoiceprintExtractor.semitoneDistance(sf.features.secondaryPitchHz, c.meanPitch()) <= 5.0f
                }
        }
        val secBuckets = mutableListOf<MutableList<AnalyzedFrame>>()
        for (sf in secondaryCandidates) {
            val match = secBuckets.firstOrNull { bucket ->
                val avgP = bucket.map { it.features.secondaryPitchHz }.average().toFloat()
                PitchAndVoiceprintExtractor.semitoneDistance(sf.features.secondaryPitchHz, avgP) <= 4.0f
            }
            if (match != null) {
                match.add(sf)
            } else if (secBuckets.size < 4) {
                secBuckets.add(mutableListOf(sf))
            }
        }
        val secondaryClusters = HashSet<MutableCluster>()
        for (bucket in secBuckets) {
            if (bucket.size >= 6 && clusters.size < 6) {
                val avgSecPitch = bucket.map { it.features.secondaryPitchHz }.average().toFloat()
                val secComb = PitchAndVoiceprintExtractor.buildHarmonicCombMask(
                    pitchHz = avgSecPitch,
                    numBins = stft.numBins,
                    sampleRate = sampleRate,
                    frameSize = frameSize,
                    bandwidthHz = 28f
                )
                val secCluster = MutableCluster(centroid = FloatArray(16))
                val workMag = FloatArray(stft.numBins)
                val zeroFrame = FloatArray(frameSize)
                for (sf in bucket) {
                    for (k in 0 until stft.numBins) {
                        workMag[k] = sf.mag[k] * secComb[k]
                    }
                    val secFeat = extractor.extractFrameFeatures(zeroFrame, workMag)
                    secCluster.addFrame(
                        frameIdx = sf.index,
                        voiceprint = secFeat.voiceprint,
                        pitchHz = sf.features.secondaryPitchHz,
                        qualityWeight = (sf.features.secondarySalience * 1.4f).coerceIn(0.25f, 0.85f),
                        isOverlap = true
                    )
                }
                clusters.add(secCluster)
                secondaryClusters.add(secCluster)
            }
        }

        // Stage D: Iterative post-cluster merge to eliminate phoneme/intonation clone splitting
        var mergedAny = true
        while (mergedAny && clusters.size > 1) {
            mergedAny = false
            var bestI = -1
            var bestJ = -1
            var bestPairScore = Float.NEGATIVE_INFINITY
            for (i in 0 until clusters.size) {
                for (j in i + 1 until clusters.size) {
                    val ci = clusters[i]
                    val cj = clusters[j]
                    val pitchDist = PitchAndVoiceprintExtractor.semitoneDistance(ci.meanPitch(), cj.meanPitch())
                    val canMergePitch = ci.meanPitch() <= 0f || cj.meanPitch() <= 0f || pitchDist <= 4.5f
                    if (!canMergePitch) continue
                    val mergeScore = PitchAndVoiceprintExtractor.cosineSimilarity(ci.centroid, cj.centroid) +
                        PitchAndVoiceprintExtractor.semitonePitchCompatibility(ci.meanPitch(), cj.meanPitch())
                    if ((mergeScore >= 0.68f || pitchDist <= 2.8f) && mergeScore > bestPairScore) {
                        bestPairScore = mergeScore
                        bestI = i
                        bestJ = j
                    }
                }
            }
            if (bestI >= 0 && bestJ > bestI) {
                val survivor = clusters[bestI]
                val absorbed = clusters.removeAt(bestJ)
                survivor.mergeFrom(absorbed)
                secondaryClusters.remove(absorbed)
                mergedAny = true
            }
        }

        // Keep meaningful clusters (>= 6 frames ~96ms), capped to top 3 distinct speakers
        val validClusters = clusters
            .filter { it.count >= 6 }
            .sortedByDescending { it.count }
            .take(3)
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

        // Assign primary clusters first so primary ownership is preserved on simultaneous overlaps
        for (cIdx in validClusters.indices) {
            if (!secondaryClusters.contains(validClusters[cIdx])) {
                for (fIdx in validClusters[cIdx].frameIndices) {
                    frameOwnership[fIdx] = cIdx
                }
            }
        }
        for (cIdx in validClusters.indices) {
            if (secondaryClusters.contains(validClusters[cIdx])) {
                for (fIdx in validClusters[cIdx].frameIndices) {
                    if (frameOwnership[fIdx] == -1) {
                        frameOwnership[fIdx] = cIdx
                    }
                }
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
