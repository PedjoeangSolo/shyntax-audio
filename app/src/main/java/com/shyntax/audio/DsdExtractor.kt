package com.shyntax.audio

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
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
 * Native Media3 [Extractor] for 1-bit DSD audiophile files:
 * - **Sony DSF** (`.dsf` — planar block-interleaved, LSB-first, DSD64 / DSD128 / DSD256)
 * - **Philips DSDIFF** (`.dff` — byte-interleaved, MSB-first, uncompressed DSD)
 *
 * Decimates 1-bit PDM directly to Float32 PCM (`C.ENCODING_PCM_FLOAT`) using the
 * Rust 64-tap Kaiser FIR LUT decimator (`rust-dsp/src/dsd.rs`), with a deterministic
 * pure-Kotlin fallback when running on JVM tests without native `.so`.
 */
@UnstableApi
class DsdExtractor : Extractor {

    private enum class Container { NONE, DSF, DFF }

    private var extractorOutput: ExtractorOutput? = null
    private var trackOutput: TrackOutput? = null
    private var container = Container.NONE
    private var parsed = false

    private var channelCount = 2
    private var dsdSampleRate = 2_822_400
    private var pcmSampleRate = 88_200
    private var decimationFactor = 32
    private var lsbFirst = true
    private var blockSizePerChannel = 4096
    private var totalDsdSamplesPerChannel = 0L

    private var dataStartPosition = 0L
    private var dataEndPosition = 0L
    private var currentPcmFrame = 0L

    private var nativeDsdHandle: Long = 0L
    private var readBuf = ByteArray(0)
    private var pcmFloats = FloatArray(0)
    private var pcmOutBytes = ByteArray(0)
    private val parsable = ParsableByteArray()

    override fun sniff(input: ExtractorInput): Boolean {
        val header = ByteArray(16)
        if (!input.peekFully(header, 0, 16, true)) return false
        val isDsf = header[0] == 'D'.code.toByte() && header[1] == 'S'.code.toByte() &&
            header[2] == 'D'.code.toByte() && header[3] == ' '.code.toByte()
        if (isDsf) return true
        val isDff = header[0] == 'F'.code.toByte() && header[1] == 'R'.code.toByte() &&
            header[2] == 'M'.code.toByte() && header[3] == '8'.code.toByte() &&
            header[12] == 'D'.code.toByte() && header[13] == 'S'.code.toByte() &&
            header[14] == 'D'.code.toByte() && header[15] == ' '.code.toByte()
        return isDff
    }

    override fun init(output: ExtractorOutput) {
        extractorOutput = output
        trackOutput = output.track(0, C.TRACK_TYPE_AUDIO)
        output.endTracks()
    }

    override fun seek(position: Long, timeUs: Long) {
        if (nativeDsdHandle != 0L) {
            RustDspBridge.dsdReset(nativeDsdHandle)
        }
        currentPcmFrame = if (pcmSampleRate > 0) (timeUs * pcmSampleRate) / 1_000_000L else 0L
    }

    override fun release() {
        if (nativeDsdHandle != 0L) {
            RustDspBridge.dsdDestroy(nativeDsdHandle)
            nativeDsdHandle = 0L
        }
    }

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
        if (!parsed) {
            parseHeader(input)
            if (input.position != dataStartPosition) {
                seekPosition.position = dataStartPosition
                return Extractor.RESULT_SEEK
            }
            return Extractor.RESULT_CONTINUE
        }
        return when (container) {
            Container.DSF -> readDsfBlock(input)
            Container.DFF -> readDffChunk(input)
            Container.NONE -> Extractor.RESULT_END_OF_INPUT
        }
    }

    private fun parseHeader(input: ExtractorInput) {
        val magic = ByteArray(16)
        if (!input.readFully(magic, 0, 16, true)) {
            throw ParserException.createForMalformedContainer("Truncated DSD header", null)
        }
        if (magic[0] == 'D'.code.toByte() && magic[1] == 'S'.code.toByte() &&
            magic[2] == 'D'.code.toByte() && magic[3] == ' '.code.toByte()
        ) {
            container = Container.DSF
            parseDsf(input, magic)
        } else if (magic[0] == 'F'.code.toByte() && magic[1] == 'R'.code.toByte() &&
            magic[2] == 'M'.code.toByte() && magic[3] == '8'.code.toByte() &&
            magic[12] == 'D'.code.toByte() && magic[13] == 'S'.code.toByte() &&
            magic[14] == 'D'.code.toByte() && magic[15] == ' '.code.toByte()
        ) {
            container = Container.DFF
            parseDff(input)
        } else {
            throw ParserException.createForMalformedContainer("Unrecognized DSD magic", null)
        }

        // Choose clean decimation factor so output stays <= 176.4 kHz (DSD64 -> 88.2 kHz, DSD128 -> 88.2 kHz)
        decimationFactor = if (dsdSampleRate > 3_500_000) 64 else 32
        pcmSampleRate = (dsdSampleRate / decimationFactor).coerceIn(44_100, 352_800)

        nativeDsdHandle = RustDspBridge.dsdCreate(channelCount, decimationFactor, lsbFirst)
        val out = trackOutput ?: throw IllegalStateException("TrackOutput not initialized")
        val format = Format.Builder()
            .setSampleMimeType(MimeTypes.AUDIO_RAW)
            .setChannelCount(channelCount)
            .setSampleRate(pcmSampleRate)
            .setPcmEncoding(C.ENCODING_PCM_FLOAT)
            .setAverageBitrate(dsdSampleRate * channelCount)
            .build()
        out.format(format)

        val durationUs = if (dsdSampleRate > 0 && totalDsdSamplesPerChannel > 0L) {
            (totalDsdSamplesPerChannel * 1_000_000L) / dsdSampleRate
        } else {
            val dataBytes = (dataEndPosition - dataStartPosition).coerceAtLeast(0L)
            val totalBitsPerCh = if (channelCount > 0) (dataBytes / channelCount) * 8L else 0L
            if (dsdSampleRate > 0) (totalBitsPerCh * 1_000_000L) / dsdSampleRate else C.TIME_UNSET
        }
        extractorOutput?.seekMap(DsdSeekMap(durationUs))
        parsed = true
    }

    private fun parseDsf(input: ExtractorInput, first16: ByteArray) {
        // DSD chunk is 28 bytes total; 16 bytes already read -> read remaining 12 bytes
        val restDsd = ByteArray(12)
        if (!input.readFully(restDsd, 0, 12, true)) {
            throw ParserException.createForMalformedContainer("Truncated DSF DSD chunk", null)
        }
        val dsdChunkSize = readLe64(first16, 4)
        if (dsdChunkSize > 28L) {
            input.skipFully((dsdChunkSize - 28L).toInt())
        }

        // fmt chunk: 52 bytes standard
        val fmt = ByteArray(52)
        if (!input.readFully(fmt, 0, 52, true)) {
            throw ParserException.createForMalformedContainer("Truncated DSF fmt chunk", null)
        }
        if (String(fmt, 0, 4, Charsets.US_ASCII) != "fmt ") {
            throw ParserException.createForMalformedContainer("Missing DSF fmt chunk", null)
        }
        val fmtSize = readLe64(fmt, 4)
        val formatId = readLe32(fmt, 16)
        if (formatId != 0) {
            throw ParserException.createForUnsupportedContainerFeature("Compressed DSF not supported")
        }
        channelCount = readLe32(fmt, 24).coerceIn(1, 8)
        dsdSampleRate = readLe32(fmt, 28).coerceAtLeast(2_822_400)
        val bitsPerSample = readLe32(fmt, 32)
        lsbFirst = bitsPerSample == 1
        totalDsdSamplesPerChannel = readLe64(fmt, 36).coerceAtLeast(0L)
        blockSizePerChannel = readLe32(fmt, 44).coerceIn(64, 65_536)
        if (fmtSize > 52L) {
            input.skipFully((fmtSize - 52L).toInt())
        }

        // data chunk header: 12 bytes ("data" + uint64 size)
        val dataHdr = ByteArray(12)
        if (!input.readFully(dataHdr, 0, 12, true) ||
            String(dataHdr, 0, 4, Charsets.US_ASCII) != "data"
        ) {
            throw ParserException.createForMalformedContainer("Missing DSF data chunk", null)
        }
        val dataChunkSize = readLe64(dataHdr, 4)
        dataStartPosition = input.position
        val payloadBytes = (dataChunkSize - 12L).coerceAtLeast(0L)
        dataEndPosition = if (payloadBytes > 0L) {
            dataStartPosition + payloadBytes
        } else {
            input.length.takeIf { it > dataStartPosition } ?: dataStartPosition
        }
    }

    private fun parseDff(input: ExtractorInput) {
        lsbFirst = false // DSDIFF is MSB-first byte-interleaved
        val hdr = ByteArray(12)
        var foundData = false
        while (!foundData) {
            if (!input.readFully(hdr, 0, 12, true)) break
            val id = String(hdr, 0, 4, Charsets.US_ASCII)
            val size = readBe64(hdr, 4)
            val chunkStart = input.position
            when (id) {
                "PROP" -> {
                    val propType = ByteArray(4)
                    if (!input.readFully(propType, 0, 4, true)) break
                    val propEnd = chunkStart + size
                    while (input.position + 12L <= propEnd) {
                        if (!input.readFully(hdr, 0, 12, true)) break
                        val subId = String(hdr, 0, 4, Charsets.US_ASCII)
                        val subSize = readBe64(hdr, 4)
                        val subStart = input.position
                        when (subId) {
                            "FS  " -> if (subSize >= 4) {
                                val b = ByteArray(4)
                                input.readFully(b, 0, 4)
                                dsdSampleRate = readBe32(b, 0).coerceAtLeast(2_822_400)
                            }
                            "CHNL" -> if (subSize >= 2) {
                                val b = ByteArray(2)
                                input.readFully(b, 0, 2)
                                channelCount = (((b[0].toInt() and 0xFF) shl 8) or (b[1].toInt() and 0xFF))
                                    .coerceIn(1, 8)
                            }
                            "CMPR" -> if (subSize >= 4) {
                                val b = ByteArray(4)
                                input.readFully(b, 0, 4)
                                val cmpr = String(b, 0, 4, Charsets.US_ASCII)
                                if (cmpr != "DSD ") {
                                    throw ParserException.createForUnsupportedContainerFeature("DST compressed DFF not supported")
                                }
                            }
                        }
                        val subNext = subStart + subSize + (subSize and 1L)
                        val skip = (subNext - input.position).coerceAtLeast(0L)
                        if (skip > 0L) input.skipFully(skip.toInt())
                    }
                }
                "DSD " -> {
                    dataStartPosition = chunkStart
                    dataEndPosition = chunkStart + size
                    totalDsdSamplesPerChannel = if (channelCount > 0) (size / channelCount) * 8L else 0L
                    foundData = true
                }
                else -> {
                    val skip = size + (size and 1L)
                    if (skip > 0L) input.skipFully(skip.toInt())
                }
            }
        }
        if (!foundData) {
            throw ParserException.createForMalformedContainer("Missing DSD audio chunk in DFF", null)
        }
    }

    private fun readDsfBlock(input: ExtractorInput): Int {
        val remaining = dataEndPosition - input.position
        val fullBlockBytes = blockSizePerChannel * channelCount
        if (remaining < fullBlockBytes || fullBlockBytes <= 0) {
            return Extractor.RESULT_END_OF_INPUT
        }
        if (readBuf.size < fullBlockBytes) readBuf = ByteArray(fullBlockBytes)
        if (!input.readFully(readBuf, 0, fullBlockBytes, true)) {
            return Extractor.RESULT_END_OF_INPUT
        }

        val stepBytes = decimationFactor / 8
        val maxPcmFrames = blockSizePerChannel / stepBytes
        val pcmSamplesNeeded = maxPcmFrames * channelCount
        if (pcmFloats.size < pcmSamplesNeeded) pcmFloats = FloatArray(pcmSamplesNeeded)

        val decodedFrames = if (nativeDsdHandle != 0L) {
            val n = RustDspBridge.dsdDecodePlanar(nativeDsdHandle, readBuf, blockSizePerChannel, pcmFloats)
            if (n > 0) n else decodePlanarFallback(readBuf, blockSizePerChannel, pcmFloats)
        } else {
            decodePlanarFallback(readBuf, blockSizePerChannel, pcmFloats)
        }
        if (decodedFrames <= 0) return Extractor.RESULT_END_OF_INPUT

        val totalMaxFrames = if (totalDsdSamplesPerChannel > 0L) {
            totalDsdSamplesPerChannel / decimationFactor
        } else {
            Long.MAX_VALUE
        }
        val framesToEmit = minOf(decodedFrames.toLong(), (totalMaxFrames - currentPcmFrame).coerceAtLeast(0L)).toInt()
        if (framesToEmit <= 0) return Extractor.RESULT_END_OF_INPUT

        emitPcmFloat(framesToEmit)
        return Extractor.RESULT_CONTINUE
    }

    private fun readDffChunk(input: ExtractorInput): Int {
        val stepBytes = decimationFactor / 8
        val bytesPerPcmFrame = stepBytes * channelCount
        val targetFrames = 512
        val maxBytes = minOf((targetFrames * bytesPerPcmFrame).toLong(), (dataEndPosition - input.position).coerceAtLeast(0L))
        val alignedBytes = ((maxBytes / bytesPerPcmFrame) * bytesPerPcmFrame).toInt()
        if (alignedBytes <= 0) return Extractor.RESULT_END_OF_INPUT

        if (readBuf.size < alignedBytes) readBuf = ByteArray(alignedBytes)
        if (!input.readFully(readBuf, 0, alignedBytes, true)) {
            return Extractor.RESULT_END_OF_INPUT
        }

        val outFrames = alignedBytes / bytesPerPcmFrame
        val samplesNeeded = outFrames * channelCount
        if (pcmFloats.size < samplesNeeded) pcmFloats = FloatArray(samplesNeeded)

        val decodedFrames = if (nativeDsdHandle != 0L) {
            val n = RustDspBridge.dsdDecodeInterleaved(nativeDsdHandle, readBuf, alignedBytes, pcmFloats)
            if (n > 0) n else decodeInterleavedFallback(readBuf, alignedBytes, pcmFloats)
        } else {
            decodeInterleavedFallback(readBuf, alignedBytes, pcmFloats)
        }
        if (decodedFrames <= 0) return Extractor.RESULT_END_OF_INPUT

        emitPcmFloat(decodedFrames)
        return Extractor.RESULT_CONTINUE
    }

    private fun emitPcmFloat(frames: Int) {
        val samples = frames * channelCount
        val byteLen = samples * 4
        if (pcmOutBytes.size < byteLen) pcmOutBytes = ByteArray(byteLen)
        val bb = ByteBuffer.wrap(pcmOutBytes, 0, byteLen).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until samples) {
            bb.putFloat(pcmFloats[i])
        }
        val ptsUs = (currentPcmFrame * 1_000_000L) / pcmSampleRate
        parsable.reset(pcmOutBytes, byteLen)
        trackOutput?.sampleData(parsable, byteLen)
        trackOutput?.sampleMetadata(ptsUs, C.BUFFER_FLAG_KEY_FRAME, byteLen, 0, null)
        currentPcmFrame += frames.toLong()
    }

    private fun decodePlanarFallback(planar: ByteArray, bytesPerCh: Int, out: FloatArray): Int {
        val step = decimationFactor / 8
        val frames = bytesPerCh / step
        val invBits = 1f / decimationFactor.toFloat()
        for (f in 0 until frames) {
            val off = f * step
            for (ch in 0 until channelCount) {
                var sum = 0
                val base = ch * bytesPerCh + off
                for (b in 0 until step) {
                    val ones = Integer.bitCount(planar[base + b].toInt() and 0xFF)
                    sum += ones * 2 - 8
                }
                out[f * channelCount + ch] = (sum * invBits * 0.92f).coerceIn(-1f, 1f)
            }
        }
        return frames
    }

    private fun decodeInterleavedFallback(interleaved: ByteArray, len: Int, out: FloatArray): Int {
        val step = decimationFactor / 8
        val frameBytes = step * channelCount
        val frames = len / frameBytes
        val invBits = 1f / decimationFactor.toFloat()
        for (f in 0 until frames) {
            val base = f * frameBytes
            for (ch in 0 until channelCount) {
                var sum = 0
                for (b in 0 until step) {
                    val ones = Integer.bitCount(interleaved[base + b * channelCount + ch].toInt() and 0xFF)
                    sum += ones * 2 - 8
                }
                out[f * channelCount + ch] = (sum * invBits * 0.92f).coerceIn(-1f, 1f)
            }
        }
        return frames
    }

    private inner class DsdSeekMap(private val durationUs: Long) : SeekMap {
        override fun isSeekable(): Boolean = durationUs > 0L && dataEndPosition > dataStartPosition

        override fun getDurationUs(): Long = durationUs

        override fun getSeekPoints(timeUs: Long): SeekMap.SeekPoints {
            if (!isSeekable()) return SeekMap.SeekPoints(SeekPoint(0L, dataStartPosition))
            val clampedUs = timeUs.coerceIn(0L, durationUs)
            val dsdBitsPerCh = (clampedUs * dsdSampleRate) / 1_000_000L
            val byteOff = when (container) {
                Container.DSF -> {
                    val blockBits = blockSizePerChannel.toLong() * 8L
                    val blockIdx = if (blockBits > 0L) dsdBitsPerCh / blockBits else 0L
                    blockIdx * blockSizePerChannel.toLong() * channelCount.toLong()
                }
                Container.DFF -> {
                    val step = (decimationFactor / 8).toLong()
                    val pcmFrame = dsdBitsPerCh / decimationFactor
                    pcmFrame * step * channelCount.toLong()
                }
                Container.NONE -> 0L
            }
            val pos = (dataStartPosition + byteOff).coerceIn(dataStartPosition, dataEndPosition)
            return SeekMap.SeekPoints(SeekPoint(clampedUs, pos))
        }
    }

    private companion object {
        fun readLe32(b: ByteArray, off: Int): Int =
            (b[off].toInt() and 0xFF) or
                ((b[off + 1].toInt() and 0xFF) shl 8) or
                ((b[off + 2].toInt() and 0xFF) shl 16) or
                ((b[off + 3].toInt() and 0xFF) shl 24)

        fun readLe64(b: ByteArray, off: Int): Long {
            var v = 0L
            for (i in 7 downTo 0) {
                v = (v shl 8) or (b[off + i].toLong() and 0xFFL)
            }
            return v
        }

        fun readBe32(b: ByteArray, off: Int): Int =
            ((b[off].toInt() and 0xFF) shl 24) or
                ((b[off + 1].toInt() and 0xFF) shl 16) or
                ((b[off + 2].toInt() and 0xFF) shl 8) or
                (b[off + 3].toInt() and 0xFF)

        fun readBe64(b: ByteArray, off: Int): Long {
            var v = 0L
            for (i in 0 until 8) {
                v = (v shl 8) or (b[off + i].toLong() and 0xFFL)
            }
            return v
        }
    }
}
