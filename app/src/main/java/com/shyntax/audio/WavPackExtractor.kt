package com.shyntax.audio

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.ParserException
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.SeekPoint
import androidx.media3.extractor.TrackOutput
import java.io.ByteArrayOutputStream

/**
 * Media3 [Extractor] for standalone WavPack (`.wv`) lossless/hybrid files.
 *
 * Parses standard 32-byte `wvpk` block headers, chains multichannel sub-blocks cleanly,
 * and feeds complete WavPack packets (`audio/x-wavpack`) into Media3's FFmpeg `wavpack` decoder.
 */
@UnstableApi
class WavPackExtractor : Extractor {

    private var extractorOutput: ExtractorOutput? = null
    private var trackOutput: TrackOutput? = null
    private var formatInitialized = false

    private var sampleRate = 44_100
    private var channelCount = 2
    private var totalSamples = -1L
    private var firstBlockPos = 0L
    private var fileLength = C.LENGTH_UNSET.toLong()
    private var resyncOnRead = false

    private val headerBuf = ByteArray(HEADER_SIZE)
    private val parsable = ParsableByteArray()
    private val packetAccum = ByteArrayOutputStream(16_384)

    override fun sniff(input: ExtractorInput): Boolean {
        val probe = ByteArray(HEADER_SIZE)
        if (!input.peekFully(probe, 0, HEADER_SIZE, true)) return false
        if (!isWvpkMagic(probe, 0)) return false
        val version = readLe16(probe, 8)
        return version in 0x0402..0x0410
    }

    override fun init(output: ExtractorOutput) {
        extractorOutput = output
        trackOutput = output.track(0, C.TRACK_TYPE_AUDIO)
        output.endTracks()
    }

    override fun seek(position: Long, timeUs: Long) {
        resyncOnRead = position > firstBlockPos
    }

    override fun release() = Unit

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
        if (resyncOnRead) {
            if (!resyncToNextWvpk(input)) return Extractor.RESULT_END_OF_INPUT
            resyncOnRead = false
        }

        packetAccum.reset()
        var packetBlockIndex = 0L
        var packetSampleRate = sampleRate
        var packetHasAudio = false

        while (true) {
            val blockStart = input.position
            if (!input.readFully(headerBuf, 0, HEADER_SIZE, true)) {
                return if (packetHasAudio) Extractor.RESULT_CONTINUE else Extractor.RESULT_END_OF_INPUT
            }
            if (!isWvpkMagic(headerBuf, 0)) {
                // Skip trailing APEv2/ID3v1 tags at end of .wv file cleanly.
                return Extractor.RESULT_END_OF_INPUT
            }

            val ckSize = readLe32(headerBuf, 4).toLong() and 0xFFFF_FFFFL
            if (ckSize < 24L || ckSize > MAX_BLOCK_BYTES) {
                throw ParserException.createForMalformedContainer("Invalid WavPack block size: $ckSize", null)
            }
            val payloadSize = (ckSize - 24L).toInt()
            val total = readLe32(headerBuf, 12).toLong() and 0xFFFF_FFFFL
            val blockIdx = readLe32(headerBuf, 16).toLong() and 0xFFFF_FFFFL
            val blockSamples = readLe32(headerBuf, 20)
            val flags = readLe32(headerBuf, 24)

            val payload = ByteArray(payloadSize)
            if (payloadSize > 0 && !input.readFully(payload, 0, payloadSize, true)) {
                return Extractor.RESULT_END_OF_INPUT
            }

            if (!formatInitialized) {
                firstBlockPos = blockStart
                fileLength = input.length
                val srIndex = (flags ushr 23) and 0x0F
                sampleRate = SAMPLE_RATES.getOrElse(srIndex) { 44_100 }.takeIf { it > 0 } ?: 44_100
                val isMono = (flags and FLAG_MONO) != 0
                val isInitial = (flags and FLAG_INITIAL_BLOCK) != 0
                val isFinal = (flags and FLAG_FINAL_BLOCK) != 0
                channelCount = if (isInitial && isFinal) {
                    if (isMono) 1 else 2
                } else {
                    2 // Updated if multichannel blocks appear
                }
                totalSamples = if (total != 0xFFFF_FFFFL) total else -1L
                val durationUs = if (totalSamples > 0L && sampleRate > 0) {
                    (totalSamples * 1_000_000L) / sampleRate
                } else {
                    C.TIME_UNSET
                }
                trackOutput?.format(
                    Format.Builder()
                        .setSampleMimeType(MIME_WAVPACK)
                        .setChannelCount(channelCount)
                        .setSampleRate(sampleRate)
                        .build()
                )
                extractorOutput?.seekMap(WavPackSeekMap(durationUs))
                formatInitialized = true
            }

            if (blockSamples == 0) {
                // Non-audio metadata block (e.g. DSD or MD5), keep scanning
                continue
            }

            if (!packetHasAudio) {
                packetBlockIndex = blockIdx
                val srIndex = (flags ushr 23) and 0x0F
                packetSampleRate = SAMPLE_RATES.getOrElse(srIndex) { sampleRate }.takeIf { it > 0 } ?: sampleRate
                packetHasAudio = true
            }

            // FFmpeg wavpack decoder expects complete raw `wvpk` header + payload blocks.
            packetAccum.write(headerBuf, 0, HEADER_SIZE)
            if (payloadSize > 0) {
                packetAccum.write(payload, 0, payloadSize)
            }

            val isFinal = (flags and FLAG_FINAL_BLOCK) != 0
            if (isFinal) break
        }

        if (packetHasAudio && packetAccum.size() > 0) {
            val packetBytes = packetAccum.toByteArray()
            val ptsUs = (packetBlockIndex * 1_000_000L) / packetSampleRate.coerceAtLeast(1)
            parsable.reset(packetBytes, packetBytes.size)
            trackOutput?.sampleData(parsable, packetBytes.size)
            trackOutput?.sampleMetadata(ptsUs, C.BUFFER_FLAG_KEY_FRAME, packetBytes.size, 0, null)
        }
        return Extractor.RESULT_CONTINUE
    }

    private fun resyncToNextWvpk(input: ExtractorInput): Boolean {
        val window = ByteArray(4096)
        var scanned = 0
        while (scanned < 512 * 1024) {
            val read = input.peek(window, 0, window.size)
            if (read < 4) return false
            for (i in 0..(read - 4)) {
                if (isWvpkMagic(window, i)) {
                    input.resetPeekPosition()
                    if (i > 0) input.skipFully(i)
                    return true
                }
            }
            val advance = (read - 3).coerceAtLeast(1)
            input.resetPeekPosition()
            input.skipFully(advance)
            scanned += advance
        }
        return false
    }

    private inner class WavPackSeekMap(private val durationUs: Long) : SeekMap {
        override fun isSeekable(): Boolean = durationUs > 0L && fileLength > firstBlockPos

        override fun getDurationUs(): Long = durationUs

        override fun getSeekPoints(timeUs: Long): SeekMap.SeekPoints {
            if (!isSeekable()) return SeekMap.SeekPoints(SeekPoint(0L, firstBlockPos))
            val clamped = timeUs.coerceIn(0L, durationUs)
            val audioSpan = (fileLength - firstBlockPos).coerceAtLeast(0L)
            val pos = firstBlockPos + (audioSpan * clamped) / durationUs
            return SeekMap.SeekPoints(SeekPoint(clamped, pos.coerceIn(firstBlockPos, fileLength)))
        }
    }

    companion object {
        const val MIME_WAVPACK = "audio/x-wavpack"
        private const val HEADER_SIZE = 32
        private const val MAX_BLOCK_BYTES = 16L * 1024L * 1024L
        private const val FLAG_MONO = 1 shl 2
        private const val FLAG_INITIAL_BLOCK = 1 shl 11
        private const val FLAG_FINAL_BLOCK = 1 shl 12

        private val SAMPLE_RATES = intArrayOf(
            6_000, 8_000, 9_600, 11_025, 12_000, 16_000, 22_050, 24_000,
            32_000, 44_100, 48_000, 64_000, 88_200, 96_000, 192_000, 0
        )

        private fun isWvpkMagic(b: ByteArray, off: Int): Boolean =
            b[off] == 'w'.code.toByte() && b[off + 1] == 'v'.code.toByte() &&
                b[off + 2] == 'p'.code.toByte() && b[off + 3] == 'k'.code.toByte()

        private fun readLe16(b: ByteArray, off: Int): Int =
            (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)

        private fun readLe32(b: ByteArray, off: Int): Int =
            (b[off].toInt() and 0xFF) or
                ((b[off + 1].toInt() and 0xFF) shl 8) or
                ((b[off + 2].toInt() and 0xFF) shl 16) or
                ((b[off + 3].toInt() and 0xFF) shl 24)
    }
}
