package com.echelon.isolation.dsp

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class WavEncoderTest {

    @Test
    fun `wav encode and decode round trip preserves header and exact samples`() {
        val samples = ShortArray(1600) { idx ->
            ((idx * 137) % 30000 - 15000).toShort()
        }

        val wavBytes = WavEncoder.encodeToBytes(samples, sampleRate = 16000, channels = 1)
        assertEquals(44 + samples.size * 2, wavBytes.size)

        assertEquals("RIFF", wavBytes.copyOfRange(0, 4).toString(Charsets.US_ASCII))
        assertEquals("WAVE", wavBytes.copyOfRange(8, 12).toString(Charsets.US_ASCII))
        assertEquals("fmt ", wavBytes.copyOfRange(12, 16).toString(Charsets.US_ASCII))
        assertEquals("data", wavBytes.copyOfRange(36, 40).toString(Charsets.US_ASCII))

        val headerBuf = ByteBuffer.wrap(wavBytes).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(16000, headerBuf.getInt(24))
        assertEquals(1.toShort(), headerBuf.getShort(22))
        assertEquals(16.toShort(), headerBuf.getShort(34))

        val decoded = WavEncoder.decodeFromBytes(wavBytes)
        assertArrayEquals(samples, decoded)
    }
}
