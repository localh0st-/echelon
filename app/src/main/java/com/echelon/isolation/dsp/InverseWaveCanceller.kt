package com.echelon.isolation.dsp

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

data class PhaseAlignmentResult(
    val bestLagSamples: Int,
    val normalizedCorrelation: Float,
    val isLocked: Boolean
)

data class InverseWaveHopResult(
    val cleanedPcm: ShortArray,
    val antiPhaseWave: FloatArray,
    val cancellationDb: Float,
    val isPhaseLocked: Boolean
)

/**
 * Adaptive Phase-Aligned Reference Inverse-Wave Canceller.
 *
 * Aligns a loaded reference song/audio track to the single-microphone stream via
 * coarse-to-fine normalized cross-correlation and synthesizes a room-impulse-matched
 * anti-phase waveform using Normalized Least Mean Squares (NLMS) with double-talk
 * speech preservation.
 */
class InverseWaveCanceller(
    private val numTaps: Int = 64,
    private val stepSize: Float = 0.28f,
    private val regularization: Float = 1e-4f,
    private val leakage: Float = 0.9997f
) {
    private val weights = FloatArray(numTaps)
    private val refDelayLine = FloatArray(numTaps)

    @Volatile
    private var referenceTrack: FloatArray? = null

    @Volatile
    private var playbackCursor: Int = 0

    @Volatile
    private var isLocked: Boolean = false

    @Volatile
    private var smoothedCancellationDb: Float = 0f

    fun loadReferenceTrack(pcmSamples: ShortArray, initialOffsetSamples: Int = 0) {
        val normalized = FloatArray(pcmSamples.size) { i -> pcmSamples[i] / 32768f }
        loadReferenceTrackFloat(normalized, initialOffsetSamples)
    }

    fun loadReferenceTrackFloat(samples: FloatArray, initialOffsetSamples: Int = 0) {
        synchronized(this) {
            referenceTrack = samples.copyOf()
            playbackCursor = initialOffsetSamples.coerceIn(0, samples.lastIndex.coerceAtLeast(0))
            weights.fill(0f)
            refDelayLine.fill(0f)
            isLocked = false
            smoothedCancellationDb = 0f
        }
    }

    fun clearReference() {
        synchronized(this) {
            referenceTrack = null
            playbackCursor = 0
            weights.fill(0f)
            refDelayLine.fill(0f)
            isLocked = false
            smoothedCancellationDb = 0f
        }
    }

    fun hasReference(): Boolean = referenceTrack != null

    /**
     * Searches the loaded reference track for the sample offset that best phase-aligns
     * with [recentMicPcm]. Uses an energy-envelope coarse pass followed by fine sample
     * normalized cross-correlation so 30s previews align in milliseconds.
     */
    fun alignToMicBuffer(
        recentMicPcm: ShortArray,
        minLockCorrelation: Float = 0.20f
    ): PhaseAlignmentResult {
        val ref = referenceTrack ?: return PhaseAlignmentResult(0, 0f, false)
        if (recentMicPcm.size < 512 || ref.size < recentMicPcm.size) {
            return PhaseAlignmentResult(0, 0f, false)
        }

        val mic = FloatArray(recentMicPcm.size) { i -> recentMicPcm[i] / 32768f }
        val result = findBestAlignment(mic, ref, minLockCorrelation)
        synchronized(this) {
            if (result.isLocked) {
                // Position cursor at the end of the aligned mic buffer so the next live hop matches in phase
                playbackCursor = (result.bestLagSamples + mic.size) % ref.size
                isLocked = true
            } else {
                isLocked = false
            }
        }
        return result
    }

    fun setPhaseLockedCursor(cursorSample: Int) {
        synchronized(this) {
            val ref = referenceTrack ?: return
            if (ref.isEmpty()) return
            playbackCursor = ((cursorSample % ref.size) + ref.size) % ref.size
            isLocked = true
        }
    }

    fun processHop(micHop: ShortArray): InverseWaveHopResult {
        val ref = referenceTrack
        if (ref == null || ref.isEmpty() || !isLocked) {
            return InverseWaveHopResult(
                cleanedPcm = micHop.copyOf(),
                antiPhaseWave = FloatArray(micHop.size),
                cancellationDb = 0f,
                isPhaseLocked = false
            )
        }

        val outPcm = ShortArray(micHop.size)
        val antiPhase = FloatArray(micHop.size)

        var inputEnergy = 1e-8f
        var outputEnergy = 1e-8f
        var refEnergy = 1e-8f

        synchronized(this) {
            for (n in micHop.indices) {
                val x = micHop[n] / 32768f
                val r = ref[playbackCursor]
                playbackCursor++
                if (playbackCursor >= ref.size) {
                    playbackCursor = 0
                }

                // Shift reference tap delay line
                for (k in (numTaps - 1) downTo 1) {
                    refDelayLine[k] = refDelayLine[k - 1]
                }
                refDelayLine[0] = r

                // Synthesize room-matched reference estimate y[n] and invert its phase (-y[n])
                var y = 0f
                var tapPower = regularization
                for (k in 0 until numTaps) {
                    val rk = refDelayLine[k]
                    y += weights[k] * rk
                    tapPower += rk * rk
                }

                val e = x - y
                antiPhase[n] = -y

                // Double-talk guard: slow adaptation when near-field speech power dominates the reference
                val ratio = (e * e) / (y * y + tapPower * 0.08f + 1e-5f)
                val mu = if (ratio > 4.0f) stepSize * 0.25f else stepSize
                val normStep = (mu * e) / tapPower

                for (k in 0 until numTaps) {
                    weights[k] = (weights[k] * leakage + normStep * refDelayLine[k]).coerceIn(-2.5f, 2.5f)
                }

                inputEnergy += x * x
                outputEnergy += e * e
                refEnergy += r * r

                outPcm[n] = (e * 32768f).roundToInt().coerceIn(-32768, 32767).toShort()
            }
        }

        val instantDb = if (refEnergy > 1e-6f && outputEnergy < inputEnergy) {
            (10f * log10(inputEnergy / outputEnergy)).coerceIn(0f, 36f)
        } else {
            0f
        }
        smoothedCancellationDb = 0.80f * smoothedCancellationDb + 0.20f * instantDb

        return InverseWaveHopResult(
            cleanedPcm = outPcm,
            antiPhaseWave = antiPhase,
            cancellationDb = smoothedCancellationDb,
            isPhaseLocked = true
        )
    }

    /**
     * Runs NLMS reference cancellation over a contiguous block (used for batch verification & tests).
     */
    fun processBlock(
        micPcm: ShortArray,
        referencePcm: ShortArray,
        alignedStartOffset: Int = 0
    ): InverseWaveHopResult {
        loadReferenceTrack(referencePcm, alignedStartOffset)
        setPhaseLockedCursor(alignedStartOffset)
        return processHop(micPcm)
    }

    companion object {
        fun findBestAlignment(
            mic: FloatArray,
            ref: FloatArray,
            minLockCorrelation: Float = 0.20f
        ): PhaseAlignmentResult {
            val probeLen = minOf(mic.size, 2048)
            val probeStart = mic.size - probeLen
            val maxLag = ref.size - probeLen
            if (maxLag <= 0) return PhaseAlignmentResult(0, 0f, false)

            // Coarse envelope search (stride 16 samples = 1 ms)
            val block = 64
            val micBlocks = probeLen / block
            val micEnv = FloatArray(micBlocks) { b ->
                var e = 0f
                val base = probeStart + b * block
                for (i in 0 until block) e += abs(mic[base + i])
                e / block
            }

            var coarseBestLag = 0
            var coarseBestScore = -1f
            val coarseStep = 32
            var lag = 0
            while (lag <= maxLag) {
                var dot = 0f
                var nm = 1e-8f
                var nr = 1e-8f
                for (b in 0 until micBlocks) {
                    val mVal = micEnv[b]
                    var rEnv = 0f
                    val rBase = lag + b * block
                    for (i in 0 until block step 4) {
                        rEnv += abs(ref[rBase + i])
                    }
                    rEnv /= (block / 4)
                    dot += mVal * rEnv
                    nm += mVal * mVal
                    nr += rEnv * rEnv
                }
                val score = dot / sqrt(nm * nr)
                if (score > coarseBestScore) {
                    coarseBestScore = score
                    coarseBestLag = lag
                }
                lag += coarseStep
            }

            // Fine sample-level normalized cross-correlation around coarse peak (+/- 96 samples)
            // Using the exact same probeStart anchor as the coarse search!
            val fineStart = max(0, coarseBestLag - 96)
            val fineEnd = minOf(maxLag, coarseBestLag + 96)
            val fineLen = minOf(probeLen, 1024)

            var micNormSq = 1e-8f
            for (i in 0 until fineLen) {
                val s = mic[probeStart + i]
                micNormSq += s * s
            }

            var bestLag = coarseBestLag
            var bestCorr = 0f
            for (l in fineStart..fineEnd) {
                var dot = 0f
                var refNormSq = 1e-8f
                for (i in 0 until fineLen) {
                    val m = mic[probeStart + i]
                    val r = ref[l + i]
                    dot += m * r
                    refNormSq += r * r
                }
                val corr = abs(dot) / sqrt(micNormSq * refNormSq)
                if (corr > bestCorr) {
                    bestCorr = corr
                    bestLag = l
                }
            }

            // Adjust lag relative to start of mic buffer (probeStart samples earlier)
            val fullMicLag = max(0, bestLag - probeStart)
            return PhaseAlignmentResult(
                bestLagSamples = fullMicLag,
                normalizedCorrelation = bestCorr,
                isLocked = bestCorr >= minLockCorrelation
            )
        }
    }
}
