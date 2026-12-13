package com.echelon.isolation.dsp

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

object WavEncoder {

    private const val HEADER_SIZE = 44

    fun encodeToBytes(
        pcmSamples: ShortArray,
        sampleRate: Int = 16000,
        channels: Int = 1
    ): ByteArray {
        val dataSize = pcmSamples.size * 2
        val byteRate = sampleRate * channels * 2
        val blockAlign = channels * 2
        val totalFileSizeMinus8 = 36 + dataSize

        val buffer = ByteBuffer.allocate(HEADER_SIZE + dataSize).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put('R'.code.toByte())
        buffer.put('I'.code.toByte())
        buffer.put('F'.code.toByte())
        buffer.put('F'.code.toByte())
        buffer.putInt(totalFileSizeMinus8)
        buffer.put('W'.code.toByte())
        buffer.put('A'.code.toByte())
        buffer.put('V'.code.toByte())
        buffer.put('E'.code.toByte())

        // fmt subchunk
        buffer.put('f'.code.toByte())
        buffer.put('m'.code.toByte())
        buffer.put('t'.code.toByte())
        buffer.put(' '.code.toByte())
        buffer.putInt(16) // PCM subchunk size
        buffer.putShort(1.toShort()) // AudioFormat = 1 (PCM)
        buffer.putShort(channels.toShort())
        buffer.putInt(sampleRate)
        buffer.putInt(byteRate)
        buffer.putShort(blockAlign.toShort())
        buffer.putShort(16.toShort()) // BitsPerSample

        // data subchunk
        buffer.put('d'.code.toByte())
        buffer.put('a'.code.toByte())
        buffer.put('t'.code.toByte())
        buffer.put('a'.code.toByte())
        buffer.putInt(dataSize)

        for (sample in pcmSamples) {
            buffer.putShort(sample)
        }
        return buffer.array()
    }

    fun writeToFile(
        file: File,
        pcmSamples: ShortArray,
        sampleRate: Int = 16000,
        channels: Int = 1
    ): File {
        file.parentFile?.mkdirs()
        file.writeBytes(encodeToBytes(pcmSamples, sampleRate, channels))
        return file
    }

    fun decodeFromBytes(wavBytes: ByteArray): ShortArray {
        require(wavBytes.size >= HEADER_SIZE) { "Invalid WAV byte array length: ${wavBytes.size}" }
        val buf = ByteBuffer.wrap(wavBytes).order(ByteOrder.LITTLE_ENDIAN)
        val riff = ByteArray(4).also { buf.get(it) }.toString(Charsets.US_ASCII)
        require(riff == "RIFF") { "Missing RIFF header" }
        buf.int // chunk size
        val wave = ByteArray(4).also { buf.get(it) }.toString(Charsets.US_ASCII)
        require(wave == "WAVE") { "Missing WAVE header" }

        var channels = 1
        var bitsPerSample = 16

        while (buf.remaining() >= 8) {
            val subId = ByteArray(4).also { buf.get(it) }.toString(Charsets.US_ASCII)
            val subSize = buf.int
            if (subSize < 0) break
            when (subId) {
                "fmt " -> {
                    if (buf.remaining() < 16 || subSize < 16) break
                    buf.short // format
                    channels = buf.short.toInt().coerceAtLeast(1)
                    buf.int // sample rate
                    buf.int // byte rate
                    buf.short // block align
                    bitsPerSample = buf.short.toInt()
                    val extra = subSize - 16
                    val paddedExtra = if ((subSize and 1) == 1 && extra < Int.MAX_VALUE) extra + 1 else extra
                    if (paddedExtra > 0 && buf.remaining() >= paddedExtra) {
                        buf.position(buf.position() + paddedExtra)
                    } else if (extra > 0 && buf.remaining() >= extra) {
                        buf.position(buf.position() + extra)
                    }
                }
                "data" -> {
                    require(bitsPerSample == 16) { "Only 16-bit PCM WAV supported, found $bitsPerSample" }
                    val bytesAvailable = minOf(subSize, buf.remaining())
                    val sampleCount = bytesAvailable / 2
                    val raw = ShortArray(sampleCount)
                    for (i in 0 until sampleCount) {
                        raw[i] = buf.short
                    }
                    return if (channels <= 1) {
                        raw
                    } else {
                        val monoCount = sampleCount / channels
                        ShortArray(monoCount) { idx ->
                            var sum = 0
                            for (c in 0 until channels) {
                                sum += raw[idx * channels + c].toInt()
                            }
                            (sum / channels).toShort()
                        }
                    }
                }
                else -> {
                    val skipBytes = if ((subSize and 1) == 1 && subSize < Int.MAX_VALUE) {
                        subSize + 1
                    } else {
                        subSize
                    }
                    val skip = minOf(skipBytes, buf.remaining())
                    buf.position(buf.position() + skip)
                }
            }
        }
        return ShortArray(0)
    }

    fun readFromFile(file: File): ShortArray = decodeFromBytes(file.readBytes())
}
