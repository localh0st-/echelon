package com.echelon.isolation.audio

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteOrder
import kotlin.math.roundToInt

/**
 * Decodes downloaded catalog preview tracks (AAC/M4A/MP3) into 16 kHz mono 16-bit PCM
 * using Android's hardware MediaExtractor + MediaCodec so they can be phase-aligned
 * and subtracted in anti-phase from recorded single-microphone venue audio.
 */
object AudioPreviewDecoder {

    suspend fun decodeToMono16kPcm(
        audioFile: File,
        targetSampleRate: Int = 16000,
        maxDurationSec: Int = 30
    ): ShortArray? = withContext(Dispatchers.IO) {
        if (!audioFile.exists() || audioFile.length() < 256L) return@withContext null

        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(audioFile.absolutePath)
            var audioTrackIndex = -1
            var inputFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    audioTrackIndex = i
                    inputFormat = fmt
                    break
                }
            }
            if (audioTrackIndex < 0 || inputFormat == null) return@withContext null

            extractor.selectTrack(audioTrackIndex)
            val mime = inputFormat.getString(MediaFormat.KEY_MIME) ?: return@withContext null
            var sourceSampleRate = inputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channelCount = inputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)

            codec = MediaCodec.createDecoderByType(mime).apply {
                configure(inputFormat, null, null, 0)
                start()
            }

            val maxSourceSamples = sourceSampleRate * maxDurationSec
            val monoAccumulator = ArrayList<Short>(minOf(maxSourceSamples, sourceSampleRate * 10))
            val bufferInfo = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false

            while (!outputDone && monoAccumulator.size < maxSourceSamples) {
                if (!inputDone) {
                    val inIndex = codec.dequeueInputBuffer(10_000L)
                    if (inIndex >= 0) {
                        val inBuf = codec.getInputBuffer(inIndex) ?: continue
                        val sampleSize = extractor.readSampleData(inBuf, 0)
                        if (sampleSize < 0) {
                            codec.queueInputBuffer(inIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIndex, 0, sampleSize, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }

                val outIndex = codec.dequeueOutputBuffer(bufferInfo, 10_000L)
                when {
                    outIndex >= 0 -> {
                        val outBuf = codec.getOutputBuffer(outIndex)
                        if (outBuf != null && bufferInfo.size > 0) {
                            outBuf.position(bufferInfo.offset)
                            outBuf.limit(bufferInfo.offset + bufferInfo.size)
                            val shortBuf = outBuf.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                            val count = shortBuf.remaining()
                            val chunk = ShortArray(count)
                            shortBuf.get(chunk)

                            val frames = count / channelCount
                            for (f in 0 until frames) {
                                var sum = 0
                                for (c in 0 until channelCount) {
                                    sum += chunk[f * channelCount + c].toInt()
                                }
                                monoAccumulator.add((sum / channelCount).toShort())
                                if (monoAccumulator.size >= maxSourceSamples) break
                            }
                        }
                        codec.releaseOutputBuffer(outIndex, false)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true
                        }
                    }
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outFmt = codec.outputFormat
                        if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            sourceSampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        }
                        if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            channelCount = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
                        }
                    }
                }
            }

            if (monoAccumulator.isEmpty()) return@withContext null
            val monoSource = ShortArray(monoAccumulator.size) { monoAccumulator[it] }
            resampleLinear(monoSource, sourceSampleRate, targetSampleRate)
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }

    fun resampleLinear(
        input: ShortArray,
        sourceRate: Int,
        targetRate: Int
    ): ShortArray {
        if (input.isEmpty() || sourceRate <= 0 || targetRate <= 0) return input
        if (sourceRate == targetRate) return input

        val ratio = sourceRate.toDouble() / targetRate.toDouble()
        val outLen = (input.size / ratio).roundToInt().coerceAtLeast(1)
        return ShortArray(outLen) { i ->
            val srcPos = i * ratio
            val idx0 = srcPos.toInt().coerceIn(0, input.lastIndex)
            val idx1 = (idx0 + 1).coerceIn(0, input.lastIndex)
            val frac = (srcPos - idx0).toFloat()
            val sample = input[idx0] * (1f - frac) + input[idx1] * frac
            sample.roundToInt().coerceIn(-32768, 32767).toShort()
        }
    }
}
