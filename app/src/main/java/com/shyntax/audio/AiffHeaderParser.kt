package com.shyntax.audio

import java.io.ByteArrayInputStream
import java.io.InputStream
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Minimal, pure-JVM AIFF / AIFF-C header metadata returned by [AiffHeaderParser].
 *
 * Used strictly as a fallback for unloaded AIFF/AIFF-C tracks when Android's
 * platform `MediaExtractor` cannot parse the container. Once a track is loaded
 * in ExoPlayer, `Player.currentTracks` (from [AiffExtractor]) takes precedence.
 */
data class AiffHeaderInfo(
    val isAifc: Boolean,
    val channelCount: Int,
    val numSampleFrames: Long,
    val bitsPerSample: Int,
    val sampleRateHz: Int,
    val compressionType: String
) {
    /**
     * Source bit depth is only reported for uncompressed integer PCM (`NONE`, `sowt`).
     * Compressed or floating-point AIFF-C encodings (`ulaw`, `alaw`, `fl32`, etc.)
     * return `null` so decoder/container bit depth is never misrepresented.
     */
    val sourceBitDepth: Int?
        get() = if (
            (compressionType == COMPRESSION_NONE || compressionType == COMPRESSION_SOWT) &&
            bitsPerSample in setOf(8, 16, 24, 32)
        ) {
            bitsPerSample
        } else {
            null
        }

    val estimatedBitrateBps: Int?
        get() {
            val bits = when (compressionType) {
                COMPRESSION_NONE, COMPRESSION_SOWT -> bitsPerSample.toLong()
                COMPRESSION_ULAW, COMPRESSION_ALAW -> 8L
                else -> return null
            }
            val bps = sampleRateHz.toLong() * channelCount.toLong() * bits
            return if (bps in 1L..Int.MAX_VALUE.toLong()) bps.toInt() else null
        }

    val codecOrMimeLabel: String
        get() = when (compressionType) {
            COMPRESSION_NONE -> "audio/aiff (PCM BE)"
            COMPRESSION_SOWT -> "audio/aiff (PCM LE / sowt)"
            COMPRESSION_ULAW -> "audio/g711-mlaw (AIFF-C)"
            COMPRESSION_ALAW -> "audio/g711-alaw (AIFF-C)"
            else -> "audio/aiff ($compressionType)"
        }

    val containerLabel: String
        get() = if (isAifc) "AIFF-C ($compressionType)" else "AIFF"

    fun toAudioSourceLayer(trackUri: String?): AudioSourceLayer = AudioSourceLayer(
        trackUri = trackUri,
        codecOrMime = codecOrMimeLabel,
        containerLabel = containerLabel,
        sampleRateHz = sampleRateHz,
        channelCount = channelCount,
        sourceBitDepth = sourceBitDepth,
        bitrateBps = estimatedBitrateBps,
        metadataOrigin = SourceMetadataOrigin.AIFF_HEADER_PARSER,
        detailNote = "Metadata dibaca langsung dari header chunk COMM $containerLabel sebelum lagu dimuat pemutar."
    )

    companion object {
        const val COMPRESSION_NONE: String = "NONE"
        const val COMPRESSION_SOWT: String = "sowt"
        const val COMPRESSION_ULAW: String = "ulaw"
        const val COMPRESSION_ALAW: String = "alaw"
    }
}

/**
 * Bounded, exception-safe AIFF/AIFF-C header parser reading only the `FORM` header
 * and scanning chunks until `COMM` is found (up to [maxScanBytes]).
 *
 * Rejects non-AIFF, truncated, malformed, or out-of-budget streams cleanly by
 * returning `null` without letting any exception escape.
 */
object AiffHeaderParser {
    const val DEFAULT_MAX_SCAN_BYTES: Int = 512 * 1024
    private const val MAX_CHUNKS: Int = 256
    private const val FORM_HEADER_SIZE: Int = 12
    private const val CHUNK_HEADER_SIZE: Int = 8
    private const val COMM_MIN_SIZE: Int = 18
    private const val MAX_CHANNELS: Int = 64
    private const val MAX_SAMPLE_RATE_HZ: Int = 1_536_000
    private const val SKIP_SCRATCH_SIZE: Int = 4096

    fun parse(bytes: ByteArray, maxScanBytes: Int = DEFAULT_MAX_SCAN_BYTES): AiffHeaderInfo? {
        return parse(ByteArrayInputStream(bytes), maxScanBytes)
    }

    fun parse(input: InputStream, maxScanBytes: Int = DEFAULT_MAX_SCAN_BYTES): AiffHeaderInfo? {
        val budget = maxScanBytes.coerceAtLeast(FORM_HEADER_SIZE)
        return runCatching { parseInternal(input, budget) }.getOrNull()
    }

    private fun parseInternal(input: InputStream, maxScanBytes: Int): AiffHeaderInfo? {
        var bytesReadTotal = 0
        val formHeader = ByteArray(FORM_HEADER_SIZE)
        if (!readExact(input, formHeader, FORM_HEADER_SIZE)) return null
        bytesReadTotal += FORM_HEADER_SIZE

        if (!matchesAscii(formHeader, 0, "FORM")) return null
        val isAifc = matchesAscii(formHeader, 8, "AIFC")
        if (!isAifc && !matchesAscii(formHeader, 8, "AIFF")) return null

        val chunkHeader = ByteArray(CHUNK_HEADER_SIZE)
        val skipScratch = ByteArray(SKIP_SCRATCH_SIZE)
        var chunksVisited = 0

        while (chunksVisited < MAX_CHUNKS && bytesReadTotal + CHUNK_HEADER_SIZE <= maxScanBytes) {
            if (!readExact(input, chunkHeader, CHUNK_HEADER_SIZE)) return null
            bytesReadTotal += CHUNK_HEADER_SIZE
            chunksVisited++

            val chunkId = readAscii4(chunkHeader, 0)
            val chunkSizeUnsigned = readUnsignedInt32BE(chunkHeader, 4)
            // Guard against corrupt huge chunk sizes that would wrap or overflow.
            if (chunkSizeUnsigned > Int.MAX_VALUE.toLong()) return null
            val chunkSize = chunkSizeUnsigned.toInt()
            val paddedSize = chunkSize.toLong() + (chunkSize and 1).toLong()

            if (chunkId == "COMM") {
                return parseCommChunk(input, chunkSize, isAifc)
            }

            if (paddedSize < 0L || bytesReadTotal.toLong() + paddedSize > maxScanBytes.toLong()) {
                return null
            }
            if (!skipExact(input, paddedSize, skipScratch)) return null
            bytesReadTotal += paddedSize.toInt()
        }

        return null
    }

    private fun parseCommChunk(
        input: InputStream,
        chunkSize: Int,
        isAifc: Boolean
    ): AiffHeaderInfo? {
        if (chunkSize < COMM_MIN_SIZE) return null
        val comm = ByteArray(COMM_MIN_SIZE)
        if (!readExact(input, comm, COMM_MIN_SIZE)) return null

        val channels = readInt16BE(comm, 0)
        val numSampleFrames = readUnsignedInt32BE(comm, 2)
        val bitsPerSample = readInt16BE(comm, 6)
        val sampleRate = parseExtended80BitFloat(comm, 8)

        var compressionType = AiffHeaderInfo.COMPRESSION_NONE
        if (isAifc && chunkSize >= COMM_MIN_SIZE + 4) {
            val compBytes = ByteArray(4)
            if (!readExact(input, compBytes, 4)) return null
            compressionType = readAscii4(compBytes, 0)
        }

        if (channels !in 1..MAX_CHANNELS) return null
        if (bitsPerSample !in 1..64) return null
        if (sampleRate !in 1..MAX_SAMPLE_RATE_HZ) return null

        return AiffHeaderInfo(
            isAifc = isAifc,
            channelCount = channels,
            numSampleFrames = numSampleFrames,
            bitsPerSample = bitsPerSample,
            sampleRateHz = sampleRate,
            compressionType = compressionType
        )
    }

    private fun readExact(input: InputStream, buffer: ByteArray, length: Int): Boolean {
        var offset = 0
        while (offset < length) {
            val read = input.read(buffer, offset, length - offset)
            if (read <= 0) return false
            offset += read
        }
        return true
    }

    private fun skipExact(input: InputStream, count: Long, scratch: ByteArray): Boolean {
        var remaining = count
        while (remaining > 0L) {
            val toRead = minOf(remaining, scratch.size.toLong()).toInt()
            val read = input.read(scratch, 0, toRead)
            if (read <= 0) return false
            remaining -= read.toLong()
        }
        return true
    }

    private fun matchesAscii(bytes: ByteArray, offset: Int, expected: String): Boolean {
        if (bytes.size < offset + expected.length) return false
        for (i in expected.indices) {
            if (bytes[offset + i] != expected[i].code.toByte()) return false
        }
        return true
    }

    private fun readAscii4(bytes: ByteArray, offset: Int): String {
        val chars = CharArray(4) { i -> (bytes[offset + i].toInt() and 0xFF).toChar() }
        return String(chars)
    }

    private fun readInt16BE(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() shl 8) or (bytes[offset + 1].toInt() and 0xFF)

    private fun readUnsignedInt32BE(bytes: ByteArray, offset: Int): Long {
        val signed = (bytes[offset].toInt() shl 24) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
            (bytes[offset + 3].toInt() and 0xFF)
        return signed.toLong() and 0xFFFFFFFFL
    }

    /**
     * Parses an 80-bit IEEE 754 extended float (big-endian) representing the AIFF sample rate.
     * Rejects negative values, NaN, Infinity, zero, and out-of-range exponents cleanly (returns 0).
     */
    internal fun parseExtended80BitFloat(bytes: ByteArray, offset: Int): Int {
        if (bytes.size < offset + 10) return 0
        val signNegative = (bytes[offset].toInt() and 0x80) != 0
        if (signNegative) return 0

        val exponent = ((bytes[offset].toInt() and 0x7F) shl 8) or (bytes[offset + 1].toInt() and 0xFF)
        if (exponent == 0x7FFF) return 0 // Inf / NaN

        var mantissa = 0.0
        for (i in 2 until 10) {
            mantissa = mantissa * 256.0 + (bytes[offset + i].toInt() and 0xFF)
        }
        if (exponent == 0 && mantissa == 0.0) return 0
        val shift = exponent - 16383 - 63
        if (shift < -1022 || shift > 1023) return 0

        val value = mantissa * 2.0.pow(shift.toDouble())
        if (!value.isFinite() || value <= 0.0 || value > MAX_SAMPLE_RATE_HZ.toDouble()) return 0
        return value.roundToInt()
    }
}
