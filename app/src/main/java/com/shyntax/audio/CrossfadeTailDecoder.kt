package com.shyntax.audio

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.nio.ByteOrder

/**
 * Decodes the final outgoing audio tail `[startMs .. startMs + durationMs]` of the current track
 * into an interleaved Float32 buffer for Rust DSP's true equal-power overlapping crossfade blender.
 */
object CrossfadeTailDecoder {
    private const val MAX_TAIL_FRAMES = 48_000 * 12 // Cap at 12s @ 48 kHz equivalent

    data class DecodedTail(
        val interleavedSamples: FloatArray,
        val sampleRate: Int,
        val channels: Int
    )

    fun decodeTail(
        context: Context,
        uri: Uri,
        startMs: Long,
        durationMs: Long
    ): DecodedTail? {
        if (durationMs <= 200L || startMs < 0L) return null
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(context, uri, null)
            var trackIdx = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    trackIdx = i
                    format = fmt
                    break
                }
            }
            if (trackIdx < 0 || format == null) return null

            extractor.selectTrack(trackIdx)
            val startUs = startMs * 1000L
            val endUs = (startMs + durationMs) * 1000L
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

            val mime = format.getString(MediaFormat.KEY_MIME) ?: return null
            var sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 2)
            var pcmEncoding = if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                format.getInteger(MediaFormat.KEY_PCM_ENCODING)
            } else {
                AudioFormat.ENCODING_PCM_16BIT
            }

            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()

            val targetFrames = (((durationMs.coerceAtMost(12_000L)) * sampleRate) / 1000L)
                .toInt()
                .coerceIn(1024, MAX_TAIL_FRAMES)
            val maxSamples = targetFrames * channels
            val out = FloatArray(maxSamples)
            var writtenSamples = 0

            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false

            while (!outputDone && writtenSamples < maxSamples) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(8_000L)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)
                        val size = if (inBuf != null) extractor.readSampleData(inBuf, 0) else -1
                        val pts = extractor.sampleTime
                        if (size < 0 || pts > endUs + 200_000L) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, size, pts.coerceAtLeast(0L), 0)
                            extractor.advance()
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(info, 8_000L)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outFmt = codec.outputFormat
                        sampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        channels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 2)
                        pcmEncoding = if (outFmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                            outFmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
                        } else {
                            AudioFormat.ENCODING_PCM_16BIT
                        }
                    }
                    outIdx >= 0 -> {
                        if (info.size > 0 && info.presentationTimeUs >= startUs - 20_000L) {
                            val outBuf = codec.getOutputBuffer(outIdx)
                            if (outBuf != null) {
                                outBuf.position(info.offset)
                                outBuf.limit(info.offset + info.size)
                                val isFloat = pcmEncoding == AudioFormat.ENCODING_PCM_FLOAT
                                val availableSamples = if (isFloat) info.size / 4 else info.size / 2
                                val toCopy = minOf(availableSamples, maxSamples - writtenSamples)
                                val le = outBuf.slice().order(ByteOrder.LITTLE_ENDIAN)
                                if (isFloat) {
                                    for (i in 0 until toCopy) {
                                        out[writtenSamples + i] = le.getFloat(i * 4)
                                    }
                                } else {
                                    for (i in 0 until toCopy) {
                                        out[writtenSamples + i] = le.getShort(i * 2) / 32_768f
                                    }
                                }
                                writtenSamples += toCopy
                            }
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true
                        }
                    }
                }
            }

            val alignedSamples = (writtenSamples / channels) * channels
            if (alignedSamples < channels * 256) return null
            return DecodedTail(
                interleavedSamples = if (alignedSamples == out.size) out else out.copyOf(alignedSamples),
                sampleRate = sampleRate,
                channels = channels
            )
        } catch (_: Exception) {
            return null
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }
}
