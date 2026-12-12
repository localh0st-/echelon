package com.echelon.isolation.dsp

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

class StftProcessor(
    val frameSize: Int = 512,
    val hopSize: Int = 256
) {
    init {
        require(frameSize > 0 && (frameSize and (frameSize - 1)) == 0) {
            "frameSize must be a positive power of 2"
        }
        require(hopSize == frameSize / 2) {
            "hopSize must equal frameSize / 2 for COLA Hann overlap-add"
        }
    }

    val numBins: Int = frameSize / 2 + 1

    // Periodic Hann window: w[n] + w[n + frameSize/2] == 1.0f everywhere (exact COLA)
    private val window = FloatArray(frameSize) { n ->
        (0.5 * (1.0 - cos(2.0 * PI * n / frameSize))).toFloat()
    }

    private val bitReverse = IntArray(frameSize).apply {
        val bits = Integer.numberOfTrailingZeros(frameSize)
        for (i in 0 until frameSize) {
            var x = i
            var r = 0
            for (b in 0 until bits) {
                r = (r shl 1) or (x and 1)
                x = x ushr 1
            }
            this[i] = r
        }
    }

    private val cosTable = FloatArray(frameSize / 2) { k ->
        cos(-2.0 * PI * k / frameSize).toFloat()
    }
    private val sinTable = FloatArray(frameSize / 2) { k ->
        sin(-2.0 * PI * k / frameSize).toFloat()
    }

    fun forward(
        timeFrame: FloatArray,
        outReal: FloatArray,
        outImag: FloatArray
    ) {
        for (i in 0 until frameSize) {
            outReal[i] = timeFrame[i] * window[i]
            outImag[i] = 0f
        }
        fftInPlace(outReal, outImag, inverse = false)
    }

    fun inverse(
        inReal: FloatArray,
        inImag: FloatArray,
        outTimeFrame: FloatArray,
        workImag: FloatArray = FloatArray(frameSize)
    ) {
        System.arraycopy(inReal, 0, outTimeFrame, 0, frameSize)
        System.arraycopy(inImag, 0, workImag, 0, frameSize)
        fftInPlace(outTimeFrame, workImag, inverse = true)
    }

    fun computeMagnitude(real: FloatArray, imag: FloatArray, outMag: FloatArray) {
        for (k in 0 until numBins) {
            outMag[k] = hypot(real[k], imag[k])
        }
    }

    fun applyMaskSymmetric(
        real: FloatArray,
        imag: FloatArray,
        mask: FloatArray
    ) {
        real[0] *= mask[0]
        imag[0] *= mask[0]
        val nyquist = frameSize / 2
        real[nyquist] *= mask[nyquist]
        imag[nyquist] *= mask[nyquist]
        for (k in 1 until nyquist) {
            val g = mask[k]
            real[k] *= g
            imag[k] *= g
            val mirror = frameSize - k
            real[mirror] *= g
            imag[mirror] *= g
        }
    }

    fun fftInPlace(real: FloatArray, imag: FloatArray, inverse: Boolean) {
        val n = frameSize
        for (i in 0 until n) {
            val j = bitReverse[i]
            if (i < j) {
                val tr = real[i]
                real[i] = real[j]
                real[j] = tr
                val ti = imag[i]
                imag[i] = imag[j]
                imag[j] = ti
            }
        }

        var len = 2
        while (len <= n) {
            val halfLen = len ushr 1
            val step = n / len
            var i = 0
            while (i < n) {
                var tableIdx = 0
                for (j in 0 until halfLen) {
                    val c = cosTable[tableIdx]
                    val s = if (inverse) -sinTable[tableIdx] else sinTable[tableIdx]
                    val evenIdx = i + j
                    val oddIdx = evenIdx + halfLen
                    val oddR = real[oddIdx]
                    val oddI = imag[oddIdx]
                    val tReal = oddR * c - oddI * s
                    val tImag = oddR * s + oddI * c
                    real[oddIdx] = real[evenIdx] - tReal
                    imag[oddIdx] = imag[evenIdx] - tImag
                    real[evenIdx] += tReal
                    imag[evenIdx] += tImag
                    tableIdx += step
                }
                i += len
            }
            len = len shl 1
        }

        if (inverse) {
            val invN = 1f / n.toFloat()
            for (i in 0 until n) {
                real[i] *= invN
                imag[i] *= invN
            }
        }
    }

    fun analyzeAndSynthesizeFull(samples: FloatArray, transformBins: ((Int, FloatArray, FloatArray) -> Unit)? = null): FloatArray {
        val padSamples = FloatArray(samples.size + frameSize)
        System.arraycopy(samples, 0, padSamples, hopSize, samples.size)
        val out = FloatArray(padSamples.size)
        val frame = FloatArray(frameSize)
        val real = FloatArray(frameSize)
        val imag = FloatArray(frameSize)
        val timeOut = FloatArray(frameSize)
        val workImag = FloatArray(frameSize)

        var frameIdx = 0
        var pos = 0
        while (pos + frameSize <= padSamples.size) {
            System.arraycopy(padSamples, pos, frame, 0, frameSize)
            forward(frame, real, imag)
            transformBins?.invoke(frameIdx, real, imag)
            inverse(real, imag, timeOut, workImag)
            for (i in 0 until frameSize) {
                out[pos + i] += timeOut[i]
            }
            pos += hopSize
            frameIdx++
        }
        return out.copyOfRange(hopSize, hopSize + samples.size)
    }
}
