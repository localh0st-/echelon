package com.echelon.isolation.dsp

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class IsolatedRealtimeHop(
    val foregroundPcm: ShortArray,
    val backgroundResidualPcm: ShortArray,
    val foregroundRmsDb: Float,
    val backgroundRmsDb: Float,
    val estimatedSnrDb: Float,
    val dominantPitchHz: Float,
    val overlapDetected: Boolean,
    val instantAcousticConfidence: Float
)

class RealtimeForegroundIsolator(
    private val sampleRate: Int = 16000,
    private val stft: StftProcessor = StftProcessor(frameSize = 512, hopSize = 256),
    private val extractor: PitchAndVoiceprintExtractor = PitchAndVoiceprintExtractor(sampleRate, 512)
) {
    val hopSize: Int = stft.hopSize
    private val frameSize: Int = stft.frameSize
    private val numBins: Int = stft.numBins

    private val inputRing = FloatArray(frameSize)
    private val fgOlaBuffer = FloatArray(frameSize)
    private val bgOlaBuffer = FloatArray(frameSize)

    private val workFrame = FloatArray(frameSize)
    private val real = FloatArray(frameSize)
    private val imag = FloatArray(frameSize)
    private val mag = FloatArray(numBins)

    private val fgReal = FloatArray(frameSize)
    private val fgImag = FloatArray(frameSize)
    private val bgReal = FloatArray(frameSize)
    private val bgImag = FloatArray(frameSize)
    private val outTime = FloatArray(frameSize)
    private val workImag = FloatArray(frameSize)

    private val fgMask = FloatArray(numBins) { 1.0f }
    private val bgMask = FloatArray(numBins) { 0.5f }
    private val noisePsd = FloatArray(numBins) { 1e-4f }
    private var noiseInitialized = false

    private var lockedPitchHz: Float = 0f
    private var trackedForegroundVoiceprint: FloatArray? = null
    @Volatile
    private var pinnedVoiceprint: FloatArray? = null
    @Volatile
    private var pinnedExpectedPitchHz: Float = 0f
    @Volatile
    private var isTargetLocked: Boolean = false
    private var hopsSinceTargetActive: Int = 0
    private var challengerStreakHops: Int = 0

    fun setPinnedTarget(
        voiceprint: FloatArray?,
        expectedPitchHz: Float = 0f,
        locked: Boolean = (voiceprint != null || expectedPitchHz > 0f)
    ) {
        val validVp = voiceprint?.takeIf { vp -> vp.any { abs(it) > 1e-5f } }?.copyOf()
        pinnedVoiceprint = validVp
        pinnedExpectedPitchHz = expectedPitchHz
        isTargetLocked = locked
        hopsSinceTargetActive = 0
        challengerStreakHops = 0
        if (validVp != null) {
            trackedForegroundVoiceprint = validVp.copyOf()
        }
        if (expectedPitchHz > 0f) {
            lockedPitchHz = expectedPitchHz
        }
    }

    fun getTrackedForegroundProfile(): Pair<FloatArray?, Float> {
        return trackedForegroundVoiceprint?.copyOf() to lockedPitchHz
    }

    fun reset() {
        inputRing.fill(0f)
        fgOlaBuffer.fill(0f)
        bgOlaBuffer.fill(0f)
        noisePsd.fill(1e-4f)
        noiseInitialized = false
        lockedPitchHz = 0f
        trackedForegroundVoiceprint = null
        pinnedVoiceprint = null
        pinnedExpectedPitchHz = 0f
        isTargetLocked = false
        hopsSinceTargetActive = 0
        challengerStreakHops = 0
    }

    fun processHop(hopPcm: ShortArray): IsolatedRealtimeHop {
        require(hopPcm.size == hopSize) {
            "Expected hop size $hopSize, got ${hopPcm.size}"
        }

        // Shift 50% overlap input window
        System.arraycopy(inputRing, hopSize, inputRing, 0, hopSize)
        for (i in 0 until hopSize) {
            inputRing[hopSize + i] = hopPcm[i] / 32768f
        }
        System.arraycopy(inputRing, 0, workFrame, 0, frameSize)

        stft.forward(workFrame, real, imag)
        stft.computeMagnitude(real, imag, mag)

        val features = extractor.extractFrameFeatures(workFrame, mag)
        updateNoiseFloor(mag, features.voicedScore)

        // Choose target foreground pitch (either locked target or dominant foreground with hysteresis)
        val pinned = pinnedVoiceprint
        val targetPitch = if (isTargetLocked) {
            val refPitch = if (pinnedExpectedPitchHz > 0f) pinnedExpectedPitchHz else lockedPitchHz
            val simToPinned = if (pinned != null) {
                PitchAndVoiceprintExtractor.cosineSimilarity(features.voiceprint, pinned)
            } else {
                0f
            }
            val matchesPinnedPitch = features.primaryPitchHz > 0f && refPitch > 0f &&
                PitchAndVoiceprintExtractor.semitoneDistance(features.primaryPitchHz, refPitch) <= 4.5f
            when {
                features.primaryPitchHz > 0f && (simToPinned >= 0.64f || matchesPinnedPitch) -> {
                    lockedPitchHz = if (lockedPitchHz <= 0f) {
                        features.primaryPitchHz
                    } else {
                        0.78f * lockedPitchHz + 0.22f * features.primaryPitchHz
                    }
                    lockedPitchHz
                }
                features.secondaryPitchHz > 0f &&
                    refPitch > 0f &&
                    PitchAndVoiceprintExtractor.semitoneDistance(features.secondaryPitchHz, refPitch) <= 4.0f -> {
                    lockedPitchHz = 0.78f * refPitch + 0.22f * features.secondaryPitchHz
                    lockedPitchHz
                }
                pinnedExpectedPitchHz > 0f -> pinnedExpectedPitchHz
                else -> lockedPitchHz
            }
        } else {
            if (features.primaryPitchHz > 0f && features.voicedScore > 0.30f) {
                val currentVp = trackedForegroundVoiceprint
                val vpMatch = currentVp != null &&
                    PitchAndVoiceprintExtractor.cosineSimilarity(features.voiceprint, currentVp) >= 0.64f
                val pitchMatch = lockedPitchHz > 0f &&
                    PitchAndVoiceprintExtractor.semitoneDistance(features.primaryPitchHz, lockedPitchHz) <= 5.0f

                if (lockedPitchHz <= 0f) {
                    lockedPitchHz = features.primaryPitchHz
                    trackedForegroundVoiceprint = features.voiceprint.copyOf()
                    hopsSinceTargetActive = 0
                    challengerStreakHops = 0
                } else if (pitchMatch || vpMatch) {
                    lockedPitchHz = 0.72f * lockedPitchHz + 0.28f * features.primaryPitchHz
                    val prevVp = trackedForegroundVoiceprint
                    if (prevVp == null || prevVp.size != features.voiceprint.size) {
                        trackedForegroundVoiceprint = features.voiceprint.copyOf()
                    } else {
                        val nextVp = FloatArray(prevVp.size) { idx ->
                            prevVp[idx] * 0.82f + features.voiceprint[idx] * 0.18f
                        }
                        trackedForegroundVoiceprint = PitchAndVoiceprintExtractor.l2Normalize(nextVp)
                    }
                    hopsSinceTargetActive = 0
                    challengerStreakHops = 0
                } else {
                    challengerStreakHops++
                    hopsSinceTargetActive++
                    if (hopsSinceTargetActive >= 48 || challengerStreakHops >= 18) {
                        lockedPitchHz = features.primaryPitchHz
                        trackedForegroundVoiceprint = features.voiceprint.copyOf()
                        hopsSinceTargetActive = 0
                        challengerStreakHops = 0
                    }
                }
            } else {
                hopsSinceTargetActive++
                challengerStreakHops = (challengerStreakHops - 1).coerceAtLeast(0)
            }
            lockedPitchHz
        }

        val overlapDetected = features.secondaryPitchHz > 0f &&
            features.secondarySalience >= 0.14f &&
            targetPitch > 0f &&
            abs(features.secondaryPitchHz - targetPitch) > targetPitch * 0.15f

        val targetComb = if (targetPitch > 0f) {
            PitchAndVoiceprintExtractor.buildHarmonicCombMask(
                pitchHz = targetPitch,
                numBins = numBins,
                sampleRate = sampleRate,
                frameSize = frameSize,
                bandwidthHz = 28f
            )
        } else {
            FloatArray(numBins) { 1.0f }
        }

        val interfererComb = if (overlapDetected) {
            PitchAndVoiceprintExtractor.buildHarmonicCombMask(
                pitchHz = features.secondaryPitchHz,
                numBins = numBins,
                sampleRate = sampleRate,
                frameSize = frameSize,
                bandwidthHz = 24f
            )
        } else {
            null
        }

        var fgEnergy = 1e-7f
        var bgEnergy = 1e-7f
        var noiseEnergy = 1e-7f

        val useAggressiveComb = overlapDetected || isTargetLocked || pinned != null
        val wienerBias = if (useAggressiveComb) 1.15f else 0.85f
        val wienerFloor = if (useAggressiveComb) 0.08f else 0.16f
        val voicedWeight = (features.voicedScore * 1.2f).coerceIn(0.15f, 0.88f)

        for (k in 0 until numBins) {
            val power = mag[k] * mag[k]
            val nPsd = noisePsd[k].coerceAtLeast(1e-7f)
            val postSnr = (power / nPsd).coerceAtLeast(0f)
            val wiener = (postSnr / (postSnr + wienerBias)).coerceIn(wienerFloor, 1.0f)

            val combGain = if (targetPitch > 0f) {
                if (useAggressiveComb) {
                    (1.0f - voicedWeight) + voicedWeight * targetComb[k]
                } else {
                    0.78f + 0.22f * targetComb[k]
                }
            } else {
                1.0f
            }

            var mask = (wiener * combGain).coerceIn(0.06f, 1.0f)
            if (interfererComb != null) {
                // Suppress competing speaker's harmonics whenever they do not collide with target harmonics
                val collisionSafe = max(0f, interfererComb[k] - targetComb[k] * 0.85f)
                mask *= (1.0f - 0.78f * collisionSafe).coerceIn(0.18f, 1.0f)
            }

            // Sub-70 Hz rumble suppression
            val freqHz = k * (sampleRate.toFloat() / frameSize)
            if (freqHz < 70f) mask *= 0.12f

            fgMask[k] = mask.coerceIn(0.05f, 1.0f)

            // Residual background mask suppresses dominant foreground harmonics while keeping competing speech
            val fgSuppress = if (targetPitch > 0f) targetComb[k] * 0.82f else fgMask[k] * 0.65f
            bgMask[k] = (1.0f - fgSuppress).coerceIn(0.14f, 1.0f)

            fgEnergy += power * fgMask[k] * fgMask[k]
            bgEnergy += power * bgMask[k] * bgMask[k]
            noiseEnergy += nPsd
        }

        // Synthesize Foreground PCM
        System.arraycopy(real, 0, fgReal, 0, frameSize)
        System.arraycopy(imag, 0, fgImag, 0, frameSize)
        stft.applyMaskSymmetric(fgReal, fgImag, fgMask)
        stft.inverse(fgReal, fgImag, outTime, workImag)
        for (i in 0 until frameSize) fgOlaBuffer[i] += outTime[i]

        val fgOut = ShortArray(hopSize) { i ->
            (fgOlaBuffer[i] * 32768f).roundToInt().coerceIn(-32768, 32767).toShort()
        }
        System.arraycopy(fgOlaBuffer, hopSize, fgOlaBuffer, 0, hopSize)
        fgOlaBuffer.fill(0f, hopSize, frameSize)

        // Synthesize Residual Background PCM
        System.arraycopy(real, 0, bgReal, 0, frameSize)
        System.arraycopy(imag, 0, bgImag, 0, frameSize)
        stft.applyMaskSymmetric(bgReal, bgImag, bgMask)
        stft.inverse(bgReal, bgImag, outTime, workImag)
        for (i in 0 until frameSize) bgOlaBuffer[i] += outTime[i]

        val bgOut = ShortArray(hopSize) { i ->
            (bgOlaBuffer[i] * 32768f).roundToInt().coerceIn(-32768, 32767).toShort()
        }
        System.arraycopy(bgOlaBuffer, hopSize, bgOlaBuffer, 0, hopSize)
        bgOlaBuffer.fill(0f, hopSize, frameSize)

        val snrDb = (10f * log10(fgEnergy / (noiseEnergy + bgEnergy * 0.25f + 1e-7f))).coerceIn(-12f, 35f)
        val fgDb = computePcmRmsDb(fgOut)
        val bgDb = computePcmRmsDb(bgOut)
        val confidence = computeInstantAcousticConfidence(snrDb, features.voicedScore, overlapDetected)

        return IsolatedRealtimeHop(
            foregroundPcm = fgOut,
            backgroundResidualPcm = bgOut,
            foregroundRmsDb = fgDb,
            backgroundRmsDb = bgDb,
            estimatedSnrDb = snrDb,
            dominantPitchHz = targetPitch,
            overlapDetected = overlapDetected,
            instantAcousticConfidence = confidence
        )
    }

    private fun updateNoiseFloor(magSpectrum: FloatArray, voicedScore: Float) {
        if (!noiseInitialized) {
            for (k in 0 until numBins) {
                noisePsd[k] = (magSpectrum[k] * magSpectrum[k] * 0.35f).coerceAtLeast(1e-6f)
            }
            noiseInitialized = true
            return
        }
        val riseAlpha = if (voicedScore > 0.38f) 0.005f else 0.03f
        val fallAlpha = 0.14f
        for (k in 0 until numBins) {
            val p = magSpectrum[k] * magSpectrum[k]
            val alpha = if (p < noisePsd[k]) fallAlpha else riseAlpha
            noisePsd[k] = ((1f - alpha) * noisePsd[k] + alpha * p).coerceAtLeast(1e-7f)
        }
    }

    private fun computePcmRmsDb(pcm: ShortArray): Float {
        var sum = 0.0
        for (s in pcm) {
            val norm = s / 32768.0
            sum += norm * norm
        }
        val rms = Math.sqrt(sum / pcm.size.coerceAtLeast(1)).toFloat()
        return (20f * log10(rms + 1e-6f)).coerceIn(-90f, 0f)
    }

    private fun computeInstantAcousticConfidence(
        snrDb: Float,
        voicedScore: Float,
        overlapDetected: Boolean
    ): Float {
        val snrNorm = ((snrDb + 2f) / 22f).coerceIn(0f, 1f)
        val base = 0.25f + 0.55f * snrNorm + 0.20f * voicedScore
        val penalty = if (overlapDetected) 0.12f else 0f
        return (base - penalty).coerceIn(0.10f, 0.98f)
    }
}
