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
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Media3 [Extractor] for Monkey's Audio (`.ape`) lossless files (versions 3.80 – 3.99+).
 *
 * Parses the `MAC ` descriptor/header + seektable, builds FFmpeg's exact 6-byte `extradata`
 * (`[version_le16, compression_le16, formatFlags_le16]`), and emits frame packets prefixed
 * with FFmpeg's 8-byte `libavformat/ape.c` framing (`[nblocks_le32, align_offset_le32]`)
 * directly into Media3's FFmpeg `ape` decoder (`audio/x-ape`).
 */
@UnstableApi
class ApeExtractor : Extractor {

    private data class ApeFrame(
        val fileOffset: Long,
        val alignedOffset: Long,
        val skipBytes: Int,
        val sizeBytes: Int,
        val nBlocks: Int,
        val ptsUs: Long
    )

    private var extractorOutput: ExtractorOutput? = null
    private var trackOutput: TrackOutput? = null
    private var parsed = false

    private var sampleRate = 44_100
    private var channelCount = 2
    private var durationUs = C.TIME_UNSET
    private var frames: List<ApeFrame> = emptyList()
    private var currentFrameIndex = 0
    private val parsable = ParsableByteArray()

    override fun sniff(input: ExtractorInput): Boolean {
        val magic = ByteArray(6)
        if (!input.peekFully(magic, 0, 6, true)) return false
        if (magic[0] != 'M'.code.toByte() || magic[1] != 'A'.code.toByte() ||
            magic[2] != 'C'.code.toByte() || magic[3] != ' '.code.toByte()
        ) {
            return false
        }
        val version = readLe16(magic, 4)
        return version in 3800..4500
    }

    override fun init(output: ExtractorOutput) {
        extractorOutput = output
        trackOutput = output.track(0, C.TRACK_TYPE_AUDIO)
        output.endTracks()
    }

    override fun seek(position: Long, timeUs: Long) {
        if (frames.isEmpty()) {
            currentFrameIndex = 0
            return
        }
        val idx = frames.indexOfLast { it.ptsUs <= timeUs }.coerceAtLeast(0)
        currentFrameIndex = idx
    }

    override fun release() = Unit

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
        if (!parsed) {
            parseHeader(input)
            parsed = true
        }
        if (currentFrameIndex >= frames.size) {
            return Extractor.RESULT_END_OF_INPUT
        }
        val frame = frames[currentFrameIndex]
        if (input.position != frame.alignedOffset) {
            seekPosition.position = frame.alignedOffset
            return Extractor.RESULT_SEEK
        }

        val packetLen = 8 + frame.sizeBytes
        val packet = ByteArray(packetLen)
        val bb = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(0, frame.nBlocks)
        bb.putInt(4, frame.skipBytes)

        val readLen = if (frame.sizeBytes > 0) {
            readUpTo(input, packet, 8, frame.sizeBytes)
        } else {
            0
        }
        if (readLen <= 0) {
            return Extractor.RESULT_END_OF_INPUT
        }

        val validBytes = 8 + readLen
        parsable.reset(packet, validBytes)
        trackOutput?.sampleData(parsable, validBytes)
        trackOutput?.sampleMetadata(frame.ptsUs, C.BUFFER_FLAG_KEY_FRAME, validBytes, 0, null)
        currentFrameIndex++
        return Extractor.RESULT_CONTINUE
    }

    private fun parseHeader(input: ExtractorInput) {
        val head6 = ByteArray(6)
        if (!input.readFully(head6, 0, 6, true)) {
            throw ParserException.createForMalformedContainer("Truncated APE header", null)
        }
        val version = readLe16(head6, 4)

        val compressionLevel: Int
        val formatFlags: Int
        val blocksPerFrame: Int
        val finalFrameBlocks: Int
        val totalFrames: Int
        val bitsPerSample: Int
        val seekTableEntries: Int

        if (version >= 3980) {
            // APE >= 3.98: 52-byte descriptor (6 already read -> 46 remaining)
            val desc = ByteArray(46)
            if (!input.readFully(desc, 0, 46, true)) {
                throw ParserException.createForMalformedContainer("Truncated APE descriptor", null)
            }
            val descriptorBytes = readLe32(desc, 2)
            val headerBytes = readLe32(desc, 6)
            val seekTableBytes = readLe32(desc, 10)
            if (descriptorBytes > 52) {
                input.skipFully(descriptorBytes - 52)
            }
            val hdrSize = headerBytes.coerceAtLeast(24)
            val hdr = ByteArray(hdrSize)
            if (!input.readFully(hdr, 0, hdrSize, true)) {
                throw ParserException.createForMalformedContainer("Truncated APE header block", null)
            }
            compressionLevel = readLe16(hdr, 0)
            formatFlags = readLe16(hdr, 2)
            blocksPerFrame = readLe32(hdr, 4)
            finalFrameBlocks = readLe32(hdr, 8)
            totalFrames = readLe32(hdr, 12)
            bitsPerSample = readLe16(hdr, 16)
            channelCount = readLe16(hdr, 18).coerceIn(1, 8)
            sampleRate = readLe32(hdr, 20).coerceAtLeast(8_000)
            seekTableEntries = seekTableBytes / 4
        } else {
            // Legacy APE 3.80..3.97: 26 bytes after magic+version
            val legacy = ByteArray(26)
            if (!input.readFully(legacy, 0, 26, true)) {
                throw ParserException.createForMalformedContainer("Truncated legacy APE header", null)
            }
            compressionLevel = readLe16(legacy, 0)
            formatFlags = readLe16(legacy, 2)
            channelCount = readLe16(legacy, 4).coerceIn(1, 8)
            sampleRate = readLe32(legacy, 6).coerceAtLeast(8_000)
            val wavHeaderBytes = readLe32(legacy, 10)
            totalFrames = readLe32(legacy, 18)
            finalFrameBlocks = readLe32(legacy, 22)
            blocksPerFrame = if (version >= 3900 || (version >= 3800 && compressionLevel >= 4000)) {
                73_728
            } else {
                9_216
            }
            bitsPerSample = when {
                (formatFlags and 1) != 0 -> 8
                (formatFlags and 8) != 0 -> 24
                else -> 16
            }
            if ((formatFlags and 4) != 0) {
                input.skipFully(4) // peak level
            }
            seekTableEntries = if ((formatFlags and 16) != 0) {
                val b = ByteArray(4)
                input.readFully(b, 0, 4)
                readLe32(b, 0)
            } else {
                totalFrames
            }
            if ((formatFlags and 32) == 0 && wavHeaderBytes > 0) {
                input.skipFully(wavHeaderBytes)
            }
        }

        if (totalFrames <= 0 || totalFrames > MAX_APE_FRAMES || blocksPerFrame <= 0) {
            throw ParserException.createForMalformedContainer("Invalid APE frame layout", null)
        }
        val entriesToRead = minOf(seekTableEntries.coerceAtLeast(totalFrames), MAX_APE_FRAMES)
        val seekRaw = ByteArray(entriesToRead * 4)
        if (!input.readFully(seekRaw, 0, seekRaw.size, true)) {
            throw ParserException.createForMalformedContainer("Truncated APE seektable", null)
        }
        val seekOffsets = LongArray(totalFrames) { i ->
            readLe32(seekRaw, i * 4).toLong() and 0xFFFF_FFFFL
        }

        val fileLen = input.length.takeIf { it > 0L } ?: (seekOffsets.last() + 262_144L)
        val builtFrames = ArrayList<ApeFrame>(totalFrames)
        var sampleCursor = 0L
        val firstOffset = seekOffsets[0]

        for (i in 0 until totalFrames) {
            val offset = seekOffsets[i]
            val nextOffset = if (i + 1 < totalFrames) seekOffsets[i + 1] else fileLen
            val skip = ((offset - firstOffset) and 3L).toInt()
            val alignedOffset = (offset - skip).coerceAtLeast(0L)
            val rawSize = (nextOffset - alignedOffset).coerceIn(0L, MAX_FRAME_BYTES).toInt()
            val nBlocks = if (i == totalFrames - 1) finalFrameBlocks else blocksPerFrame
            val ptsUs = (sampleCursor * 1_000_000L) / sampleRate
            builtFrames.add(
                ApeFrame(
                    fileOffset = offset,
                    alignedOffset = alignedOffset,
                    skipBytes = skip,
                    sizeBytes = rawSize,
                    nBlocks = nBlocks,
                    ptsUs = ptsUs
                )
            )
            sampleCursor += nBlocks.toLong()
        }

        frames = builtFrames
        durationUs = if (sampleRate > 0) (sampleCursor * 1_000_000L) / sampleRate else C.TIME_UNSET

        // Exact 6-byte FFmpeg libavcodec/apedec.c extradata: version, compression, formatFlags (all LE16)
        val extraData = ByteArray(6)
        ByteBuffer.wrap(extraData).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(0, version.toShort())
            putShort(2, compressionLevel.toShort())
            putShort(4, formatFlags.toShort())
        }

        trackOutput?.format(
            Format.Builder()
                .setSampleMimeType(MIME_APE)
                .setChannelCount(channelCount)
                .setSampleRate(sampleRate)
                .setInitializationData(listOf(extraData))
                .setAverageBitrate(sampleRate * channelCount * bitsPerSample)
                .build()
        )
        extractorOutput?.seekMap(ApeSeekMap())
    }

    private fun readUpTo(input: ExtractorInput, dest: ByteArray, offset: Int, maxLen: Int): Int {
        var total = 0
        while (total < maxLen) {
            val n = input.read(dest, offset + total, maxLen - total)
            if (n == C.RESULT_END_OF_INPUT) break
            total += n
        }
        return total
    }

    private inner class ApeSeekMap : SeekMap {
        override fun isSeekable(): Boolean = frames.isNotEmpty() && durationUs > 0L

        override fun getDurationUs(): Long = durationUs

        override fun getSeekPoints(timeUs: Long): SeekMap.SeekPoints {
            if (frames.isEmpty()) return SeekMap.SeekPoints(SeekPoint.START)
            val idx = frames.indexOfLast { it.ptsUs <= timeUs }.coerceAtLeast(0)
            val f = frames[idx]
            return SeekMap.SeekPoints(SeekPoint(f.ptsUs, f.alignedOffset))
        }
    }

    companion object {
        const val MIME_APE = "audio/x-ape"
        private const val MAX_APE_FRAMES = 200_000
        private const val MAX_FRAME_BYTES = 8L * 1024L * 1024L

        private fun readLe16(b: ByteArray, off: Int): Int =
            (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)

        private fun readLe32(b: ByteArray, off: Int): Int =
            (b[off].toInt() and 0xFF) or
                ((b[off + 1].toInt() and 0xFF) shl 8) or
                ((b[off + 2].toInt() and 0xFF) shl 16) or
                ((b[off + 3].toInt() and 0xFF) shl 24)
    }
}
