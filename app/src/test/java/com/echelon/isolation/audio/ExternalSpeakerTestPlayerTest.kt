package com.echelon.isolation.audio

import android.content.ContextWrapper
import com.echelon.isolation.dsp.WavEncoder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class ExternalSpeakerTestPlayerTest {

    @Test
    fun `instantiating ExternalSpeakerTestPlayer does not throw NullPointerException during StateFlow init`() {
        val player = ExternalSpeakerTestPlayer(ContextWrapper(null))
        assertFalse(player.state.value.isPlaying)

        val refreshed = player.refreshDeviceState(isPlaying = false)
        assertFalse(refreshed.isPlaying)
        assertEquals(refreshed, player.state.value)
    }

    @Test
    fun `WavEncoder decodes bundled external speaker test asset and odd-sized RIFF chunks cleanly`() {
        val rawWav = File("src/main/res/raw/echelon_external_speaker_test.wav")
        val resolvedWav = if (rawWav.exists()) {
            rawWav
        } else {
            File("app/src/main/res/raw/echelon_external_speaker_test.wav")
        }
        assertTrue("Expected bundled external speaker WAV at ${resolvedWav.path}", resolvedWav.exists())

        val decoded = WavEncoder.readFromFile(resolvedWav)
        assertTrue("Bundled WAV should decode non-empty PCM samples", decoded.size > 16000)

        // Build a synthetic WAV containing an odd-sized INFO chunk before data chunk
        val pcmSamples = shortArrayOf(120, -240, 360, -480)
        val dataSize = pcmSamples.size * 2
        val junkPayload = byteArrayOf(1, 2, 3) // odd length = 3 bytes, plus 1 pad byte per RIFF spec
        val buf = ByteBuffer.allocate(12 + (8 + 16) + (8 + junkPayload.size + 1) + (8 + dataSize))
            .order(ByteOrder.LITTLE_ENDIAN)
        buf.put("RIFF".toByteArray(Charsets.US_ASCII))
        buf.putInt(buf.capacity() - 8)
        buf.put("WAVE".toByteArray(Charsets.US_ASCII))
        buf.put("fmt ".toByteArray(Charsets.US_ASCII))
        buf.putInt(16)
        buf.putShort(1)
        buf.putShort(1)
        buf.putInt(16000)
        buf.putInt(32000)
        buf.putShort(2)
        buf.putShort(16)
        buf.put("JUNK".toByteArray(Charsets.US_ASCII))
        buf.putInt(junkPayload.size)
        buf.put(junkPayload)
        buf.put(0) // RIFF word-alignment pad byte
        buf.put("data".toByteArray(Charsets.US_ASCII))
        buf.putInt(dataSize)
        pcmSamples.forEach { buf.putShort(it) }

        val parsed = WavEncoder.decodeFromBytes(buf.array())
        assertEquals(pcmSamples.toList(), parsed.toList())
    }
}
