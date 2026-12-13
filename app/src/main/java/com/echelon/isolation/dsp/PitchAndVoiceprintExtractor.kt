package com.echelon.isolation.dsp

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

data class FrameAcousticFeatures(
    val rmsDb: Float,
    val voicedScore: Float,
    val primaryPitchHz: Float,
    val primarySalience: Float,
    val secondaryPitchHz: Float,
    val secondarySalience: Float,
    val spectralCentroidHz: Float,
    val voiceprint: FloatArray
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is FrameAcousticFeatures) return false
        return rmsDb == other.rmsDb &&
            voicedScore == other.voicedScore &&
            primaryPitchHz == other.primaryPitchHz &&
            primarySalience == other.primarySalience &&
            secondaryPitchHz == other.secondaryPitchHz &&
            secondarySalience == other.secondarySalience &&
            spectralCentroidHz == other.spectralCentroidHz &&
            voiceprint.contentEquals(other.voiceprint)
    }

    override fun hashCode(): Int {
        var result = rmsDb.hashCode()
        result = 31 * result + voicedScore.hashCode()
        result = 31 * result + primaryPitchHz.hashCode()
        result = 31 * result + primarySalience.hashCode()
        result = 31 * result + secondaryPitchHz.hashCode()
        result = 31 * result + secondarySalience.hashCode()
        result = 31 * result + spectralCentroidHz.hashCode()
        result = 31 * result + voiceprint.contentHashCode()
        return result
    }
}

class PitchAndVoiceprintExtractor(
    private val sampleRate: Int = 16000,
    private val frameSize: Int = 512
) {
    private val numBins = frameSize / 2 + 1
    private val binHz = sampleRate.toFloat() / frameSize.toFloat()

    // 12 Mel triangular filters spanning 80 Hz .. 7600 Hz
    private val numMelBands = 12
    private val melFilters: Array<FloatArray> = buildMelFilterbank()

    fun extractFrameFeatures(
        pcmFrame: FloatArray,
        magSpectrum: FloatArray
    ): FrameAcousticFeatures {
        var sumSq = 0f
        for (s in pcmFrame) {
            sumSq += s * s
        }
        val rms = sqrt(sumSq / pcmFrame.size.coerceAtLeast(1))
        val rmsDb = (20f * log10(rms + 1e-6f)).coerceIn(-90f, 0f)

        var totalMag = 1e-6f
        var weightedFreqSum = 0f
        var logMagSum = 0f
        var bandCount = 0
        val speechMinBin = (80f / binHz).toInt().coerceAtLeast(1)
        val speechMaxBin = (4500f / binHz).toInt().coerceAtMost(numBins - 1)
        for (k in speechMinBin..speechMaxBin) {
            val m = magSpectrum[k]
            totalMag += m
            weightedFreqSum += m * (k * binHz)
            logMagSum += ln(m + 1e-6f)
            bandCount++
        }
        val spectralCentroidHz = weightedFreqSum / totalMag
        val geomMean = exp(logMagSum / bandCount.coerceAtLeast(1))
        val arithMean = totalMag / bandCount.coerceAtLeast(1)
        val spectralFlatness = (geomMean / (arithMean + 1e-6f)).coerceIn(0f, 1f)

        var totalMagEnergy = 1e-6f
        for (k in 2 until numBins) {
            totalMagEnergy += magSpectrum[k]
        }

        val (primaryPitchHz, primarySalience) = estimatePitchHss(
            magSpectrum = magSpectrum,
            referenceTotalEnergy = totalMagEnergy
        )
        val harmonicRatio = computeHarmonicEnergyRatio(magSpectrum, primaryPitchHz)
        val voicedScore = ((1f - spectralFlatness) * 0.5f + harmonicRatio * 0.5f).coerceIn(0f, 1f)

        val suppressedSpectrum = magSpectrum.copyOf()
        if (primaryPitchHz > 0f) {
            suppressHarmonics(suppressedSpectrum, primaryPitchHz, bandwidthHz = 28f)
        }
        val (secondaryPitchHz, secondarySalience) = estimatePitchHss(
            magSpectrum = suppressedSpectrum,
            excludedPitchHz = primaryPitchHz,
            referenceTotalEnergy = totalMagEnergy
        )

        val voiceprint = computeVoiceprint16D(
            magSpectrum = magSpectrum,
            pitchHz = primaryPitchHz,
            spectralCentroidHz = spectralCentroidHz,
            harmonicRatio = harmonicRatio
        )

        return FrameAcousticFeatures(
            rmsDb = rmsDb,
            voicedScore = voicedScore,
            primaryPitchHz = primaryPitchHz,
            primarySalience = primarySalience,
            secondaryPitchHz = secondaryPitchHz,
            secondarySalience = secondarySalience,
            spectralCentroidHz = spectralCentroidHz,
            voiceprint = voiceprint
        )
    }

    private fun estimatePitchHss(
        magSpectrum: FloatArray,
        excludedPitchHz: Float = 0f,
        referenceTotalEnergy: Float = 0f
    ): Pair<Float, Float> {
        var totalEnergy = referenceTotalEnergy
        if (totalEnergy <= 1e-6f) {
            totalEnergy = 1e-6f
            for (k in 2 until numBins) {
                totalEnergy += magSpectrum[k]
            }
        }

        fun isExcluded(freq: Float): Boolean {
            if (excludedPitchHz <= 0f) return false
            val ratio = freq / excludedPitchHz
            val nearUnison = abs(freq - excludedPitchHz) < excludedPitchHz * 0.12f
            val nearOctave = abs(ratio - 2f) < 0.12f || abs(ratio - 0.5f) < 0.08f
            val nearThird = abs(ratio - 3f) < 0.12f || abs(ratio - (1f / 3f)) < 0.06f
            return nearUnison || nearOctave || nearThird
        }

        var bestFreq = 0f
        var bestScore = 0f

        // Coarse-to-fine scan over human fundamental range 75..360 Hz
        var freq = 75f
        while (freq <= 360f) {
            if (isExcluded(freq)) {
                freq += 4f
                continue
            }

            val score = scorePitchCandidate(magSpectrum, freq)
            if (score > bestScore) {
                bestScore = score
                bestFreq = freq
            }
            freq += 4f
        }

        // Local 1 Hz refinement around bestFreq
        if (bestFreq > 0f) {
            var refinedFreq = bestFreq
            var refinedScore = bestScore
            var f = (bestFreq - 4f).coerceAtLeast(75f)
            val end = (bestFreq + 4f).coerceAtMost(360f)
            while (f <= end) {
                if (!isExcluded(f)) {
                    val score = scorePitchCandidate(magSpectrum, f)
                    if (score > refinedScore) {
                        refinedScore = score
                        refinedFreq = f
                    }
                }
                f += 1f
            }
            bestFreq = refinedFreq
            bestScore = refinedScore
        }

        val salience = (bestScore * 6f / totalEnergy).coerceIn(0f, 1f)
        return if (salience < 0.08f) 0f to 0f else bestFreq to salience
    }

    private fun scorePitchCandidate(magSpectrum: FloatArray, freq: Float): Float {
        var harmonicSum = 0f
        var weightSum = 0f
        var h1 = 0f
        var h2 = 0f
        var h3 = 0f
        var h4 = 0f
        var h5 = 0f
        for (h in 1..5) {
            val hf = freq * h
            if (hf >= sampleRate * 0.46f) break
            val mag = interpolateMagnitude(magSpectrum, hf)
            when (h) {
                1 -> h1 = mag
                2 -> h2 = mag
                3 -> h3 = mag
                4 -> h4 = mag
                5 -> h5 = mag
            }
            val w = 1f / Math.pow(h.toDouble(), 0.7).toFloat()
            harmonicSum += w * mag
            weightSum += w
        }
        val meanHarmonic = harmonicSum / weightSum.coerceAtLeast(1f)
        // Sub-harmonic guard: penalize f/2 and f/3 aliases whose own fundamental and odd harmonics are missing
        val fundamentalPresence = (h1 / (meanHarmonic + 1e-6f)).coerceIn(0f, 1.2f)
        val fundamentalFactor = 0.20f + 0.80f * min(1f, fundamentalPresence * 1.45f)
        val oddMag = h1 + 0.65f * h3 + 0.45f * h5
        val evenMag = h2 + 0.65f * h4
        val subOctaveGuard = if (evenMag > 1e-5f && oddMag < 0.35f * evenMag) 0.35f else 1.0f
        val subTwelfthGuard = if (h3 > 1e-5f && (h1 + h2) < 0.32f * h3) 0.35f else 1.0f
        return meanHarmonic * fundamentalFactor * subOctaveGuard * subTwelfthGuard
    }

    private fun interpolateMagnitude(mag: FloatArray, freqHz: Float): Float {
        val exactBin = freqHz / binHz
        val low = exactBin.toInt().coerceIn(0, numBins - 2)
        val frac = (exactBin - low).coerceIn(0f, 1f)
        return mag[low] * (1f - frac) + mag[low + 1] * frac
    }

    private fun suppressHarmonics(
        magSpectrum: FloatArray,
        pitchHz: Float,
        bandwidthHz: Float
    ) {
        val maxHarmonic = ((sampleRate * 0.45f) / pitchHz).toInt().coerceAtMost(12)
        val bwBins = (bandwidthHz / binHz).coerceAtLeast(1f)
        for (h in 1..maxHarmonic) {
            val centerBin = (pitchHz * h) / binHz
            val start = (centerBin - bwBins * 1.5f).toInt().coerceAtLeast(1)
            val end = (centerBin + bwBins * 1.5f).toInt().coerceAtMost(numBins - 1)
            for (k in start..end) {
                val dist = abs(k - centerBin) / bwBins
                val atten = 1f - 0.92f * exp(-0.5f * dist * dist)
                magSpectrum[k] *= atten
            }
        }
    }

    private fun computeHarmonicEnergyRatio(magSpectrum: FloatArray, pitchHz: Float): Float {
        if (pitchHz <= 0f) return 0f
        var harmonicEnergy = 0f
        var totalEnergy = 1e-6f
        val maxBin = (4000f / binHz).toInt().coerceAtMost(numBins - 1)
        for (k in 2..maxBin) {
            val m2 = magSpectrum[k] * magSpectrum[k]
            totalEnergy += m2
            val harmonicIdx = (k * binHz / pitchHz).roundToInt()
            if (harmonicIdx in 1..16) {
                val distHz = abs(k * binHz - harmonicIdx * pitchHz)
                if (distHz <= binHz * 0.9f) {
                    harmonicEnergy += m2
                }
            }
        }
        return (harmonicEnergy / totalEnergy).coerceIn(0f, 1f)
    }

    private fun computeVoiceprint16D(
        magSpectrum: FloatArray,
        pitchHz: Float,
        spectralCentroidHz: Float,
        harmonicRatio: Float
    ): FloatArray {
        val features = FloatArray(16)
        var meanLogMel = 0f
        val logMels = FloatArray(numMelBands)

        for (m in 0 until numMelBands) {
            val weights = melFilters[m]
            var energy = 1e-9f
            for (k in 1 until numBins) {
                energy += weights[k] * magSpectrum[k] * magSpectrum[k]
            }
            val lm = ln(energy)
            logMels[m] = lm
            meanLogMel += lm
        }
        meanLogMel /= numMelBands.toFloat()

        // Cepstral-mean-normalized log-Mel -> liftered DCT-II cepstral shape (features[0..7])
        // plus 4 coarse vocal-register sub-bands (features[8..11]) for phoneme resilience
        val centered = FloatArray(numMelBands) { m -> logMels[m] - meanLogMel }
        for (c in 1..8) {
            var sum = 0f
            for (m in 0 until numMelBands) {
                sum += centered[m] * cos(PI * c * (m + 0.5) / numMelBands.toDouble()).toFloat()
            }
            features[c - 1] = sum * (0.24f / sqrt(c.toFloat()))
        }
        for (b in 0 until 4) {
            val base = b * 3
            features[8 + b] = ((centered[base] + centered[base + 1] + centered[base + 2]) / 3f) * 0.22f
        }

        // Rolloff frequency at 85% spectral energy
        var totalPower = 1e-6f
        for (k in 1 until numBins) totalPower += magSpectrum[k] * magSpectrum[k]
        var accum = 0f
        var rolloffHz = 3500f
        for (k in 1 until numBins) {
            accum += magSpectrum[k] * magSpectrum[k]
            if (accum >= 0.85f * totalPower) {
                rolloffHz = k * binHz
                break
            }
        }

        features[12] = if (pitchHz > 0f) {
            (ln(pitchHz.coerceIn(75f, 360f) / 75f) / ln(360f / 75f)).coerceIn(0f, 1f) * 1.35f
        } else {
            0.65f
        }
        features[13] = (spectralCentroidHz / 4000f).coerceIn(0f, 1f) * 0.75f
        features[14] = (rolloffHz / 7000f).coerceIn(0f, 1f) * 0.75f
        features[15] = harmonicRatio.coerceIn(0f, 1f) * 0.65f

        return l2Normalize(features)
    }

    private fun buildMelFilterbank(): Array<FloatArray> {
        fun hzToMel(hz: Float): Float = (2595.0 * log10(1.0 + hz / 700.0)).toFloat()
        fun melToHz(mel: Float): Float = (700.0 * (Math.pow(10.0, mel / 2595.0) - 1.0)).toFloat()

        val lowMel = hzToMel(80f)
        val highMel = hzToMel(7600f)
        val melPoints = FloatArray(numMelBands + 2) { i ->
            lowMel + (highMel - lowMel) * i / (numMelBands + 1)
        }
        val binPoints = FloatArray(numMelBands + 2) { i ->
            melToHz(melPoints[i]) / binHz
        }

        return Array(numMelBands) { m ->
            val filter = FloatArray(numBins)
            val left = binPoints[m]
            val center = binPoints[m + 1]
            val right = binPoints[m + 2]
            for (k in 1 until numBins) {
                val kf = k.toFloat()
                filter[k] = when {
                    kf >= left && kf <= center && center > left -> (kf - left) / (center - left)
                    kf > center && kf <= right && right > center -> (right - kf) / (right - center)
                    else -> 0f
                }
            }
            filter
        }
    }

    companion object {
        fun l2Normalize(vec: FloatArray): FloatArray {
            var normSq = 0f
            for (v in vec) normSq += v * v
            val norm = sqrt(normSq)
            if (norm < 1e-6f) return vec.copyOf()
            return FloatArray(vec.size) { i -> vec[i] / norm }
        }

        fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
            if (a.size != b.size || a.isEmpty()) return 0f
            var dot = 0f
            var na = 0f
            var nb = 0f
            for (i in a.indices) {
                dot += a[i] * b[i]
                na += a[i] * a[i]
                nb += b[i] * b[i]
            }
            val denom = sqrt(na * nb)
            return if (denom < 1e-6f) 0f else (dot / denom).coerceIn(-1f, 1f)
        }

        fun semitoneDistance(pitchA: Float, pitchB: Float): Float {
            if (pitchA <= 0f || pitchB <= 0f) return Float.MAX_VALUE
            return (12.0 * abs(ln(pitchA.toDouble() / pitchB.toDouble()) / ln(2.0))).toFloat()
        }

        fun semitonePitchCompatibility(pitchA: Float, pitchB: Float): Float {
            if (pitchA <= 0f || pitchB <= 0f) return 0f
            val semitones = semitoneDistance(pitchA, pitchB)
            return when {
                semitones <= 3.5f -> 0.12f * (1f - semitones / 3.5f)
                semitones <= 6.0f -> -0.14f * ((semitones - 3.5f) / 2.5f)
                else -> -0.14f - 0.38f * ((semitones - 6.0f) / 5.0f).coerceIn(0f, 1f)
            }
        }

        fun buildHarmonicCombMask(
            pitchHz: Float,
            numBins: Int,
            sampleRate: Int = 16000,
            frameSize: Int = 512,
            bandwidthHz: Float = 26f
        ): FloatArray {
            val mask = FloatArray(numBins) { 0.12f }
            if (pitchHz <= 0f) return FloatArray(numBins) { 1.0f }
            val binHz = sampleRate.toFloat() / frameSize.toFloat()
            val maxHarmonic = ((sampleRate * 0.46f) / pitchHz).toInt().coerceAtMost(24)
            for (k in 1 until numBins) {
                val freq = k * binHz
                if (freq < 65f) {
                    mask[k] = 0.05f
                    continue
                }
                var maxResponse = 0f
                for (h in 1..maxHarmonic) {
                    val dist = abs(freq - h * pitchHz)
                    val sigma = bandwidthHz * (1f + 0.04f * h)
                    val resp = exp(-0.5f * (dist / sigma) * (dist / sigma))
                    if (resp > maxResponse) maxResponse = resp
                }
                // Preserve high-frequency sibilants/consonants (> 3200 Hz) gently
                val consonantFloor = if (freq > 3200f) 0.45f else 0.08f
                mask[k] = max(consonantFloor, maxResponse).coerceIn(0.05f, 1.0f)
            }
            return mask
        }
    }
}
