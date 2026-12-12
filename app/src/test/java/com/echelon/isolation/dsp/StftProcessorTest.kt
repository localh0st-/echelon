package com.echelon.isolation.dsp

import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class StftProcessorTest {

    @Test
    fun `fft and ifft round trip preserves multi-tone frame`() {
        val stft = StftProcessor(frameSize = 512, hopSize = 256)
        val input = FloatArray(512) { n ->
            (0.6 * sin(2.0 * PI * 440.0 * n / 16000.0) +
                0.3 * sin(2.0 * PI * 1320.0 * n / 16000.0)).toFloat()
        }
        val real = input.copyOf()
        val imag = FloatArray(512)

        stft.fftInPlace(real, imag, inverse = false)
        stft.fftInPlace(real, imag, inverse = true)

        var maxErr = 0f
        for (i in input.indices) {
            val err = abs(input[i] - real[i])
            if (err > maxErr) maxErr = err
        }
        assertTrue("Expected FFT/IFFT max error < 1e-4, got $maxErr", maxErr < 1e-4f)
    }

    @Test
    fun `unmasked stft overlap add reconstructs signal accurately`() {
        val stft = StftProcessor(frameSize = 512, hopSize = 256)
        val samples = FloatArray(4096) { n ->
            (0.45 * sin(2.0 * PI * 220.0 * n / 16000.0) +
                0.25 * sin(2.0 * PI * 680.0 * n / 16000.0)).toFloat()
        }

        val reconstructed = stft.analyzeAndSynthesizeFull(samples)
        var maxErr = 0f
        for (i in 256 until (samples.size - 256)) {
            val err = abs(samples[i] - reconstructed[i])
            if (err > maxErr) maxErr = err
        }
        assertTrue("Expected overlap-add interior max error < 1e-4, got $maxErr", maxErr < 1e-4f)
    }
}
