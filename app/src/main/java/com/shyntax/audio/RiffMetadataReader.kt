package com.shyntax.audio

import android.content.ContentResolver
import android.net.Uri
import java.io.BufferedInputStream
import java.io.InputStream
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets

/**
 * Embedded tag metadata extracted directly from container chunks (e.g. RIFF/WAVE
 * LIST INFO and embedded ID3v2 chunks) when Android's MediaMetadataRetriever
 * returns incomplete or empty metadata.
 *
 * Strictly read-only: audio files are never modified.
 */
data class EmbeddedTagMetadata(
    val title: String? = null,
    val artist: String? = null,
    val album: String? = null,
    val year: String? = null,
    val genre: String? = null,
    val trackNumber: String? = null,
    val albumArtist: String? = null,
    val composer: String? = null,
    val durationMs: Long? = null,
    val hasEmbeddedArtwork: Boolean = false
) {
    fun hasAnyTag(): Boolean =
        !title.isNullOrBlank() ||
            !artist.isNullOrBlank() ||
            !album.isNullOrBlank() ||
            !year.isNullOrBlank() ||
            !genre.isNullOrBlank() ||
            !trackNumber.isNullOrBlank() ||
            !albumArtist.isNullOrBlank() ||
            !composer.isNullOrBlank() ||
            hasEmbeddedArtwork
}

data class RiffMetadataResult(
    val tags: EmbeddedTagMetadata,
    val artworkBytes: ByteArray? = null
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is RiffMetadataResult) return false
        return tags == other.tags && artworkBytes.contentEquals(other.artworkBytes)
    }

    override fun hashCode(): Int = 31 * tags.hashCode() + (artworkBytes?.contentHashCode() ?: 0)
}

/**
 * Safe, bounded RIFF/WAVE metadata reader supporting:
 * - RIFF `LIST` -> `INFO` sub-chunks (`INAM`, `IART`, `IPRD`, `ICRD`, `IGNR`, `ITRK`, `IPRT`)
 * - Embedded ID3v2 chunks (`id3 ` / `ID3 `) with frames `TIT2`, `TPE1`, `TALB`, `TPE2`,
 *   `TCOM`, `TRCK`, `TYER`, `TDRC`, `TCON`, and `APIC` (plus ID3v2.2 equivalents)
 * - Optional PCM duration fallback from `fmt ` byteRate + `data` chunk size
 *
 * Walks top-level RIFF chunks using bounded skips so large WAV files (e.g. 80 MB+)
 * are never loaded into memory. Malformed or truncated inputs fail cleanly without
 * throwing exceptions.
 */
object RiffMetadataReader {
    internal const val MAX_CHUNKS = 256
    internal const val MAX_INFO_CHUNK_BYTES = 1 * 1024 * 1024 // 1 MB
    internal const val MAX_ID3_CHUNK_BYTES = 6 * 1024 * 1024 // 6 MB
    internal const val MAX_APIC_BYTES = 4 * 1024 * 1024 // 4 MB
    private const val SKIP_BUFFER_SIZE = 8192

    fun read(resolver: ContentResolver, uri: Uri): EmbeddedTagMetadata? =
        runCatching {
            resolver.openInputStream(uri)?.use { raw ->
                parse(BufferedInputStream(raw), readArtworkBytes = false)?.tags
            }
        }.getOrNull()

    fun readArtwork(resolver: ContentResolver, uri: Uri): ByteArray? =
        runCatching {
            resolver.openInputStream(uri)?.use { raw ->
                parse(BufferedInputStream(raw), readArtworkBytes = true)?.artworkBytes
            }
        }.getOrNull()

    /**
     * Pure JVM parser for RIFF/WAVE streams.
     * Returns `null` if the stream is not a RIFF/WAVE file or carries neither tags
     * nor computable duration.
     */
    fun parse(input: InputStream, readArtworkBytes: Boolean = false): RiffMetadataResult? =
        runCatching {
            val riffHeader = ByteArray(12)
            if (!readFully(input, riffHeader, 0, 12)) return@runCatching null
            val containerId = ascii(riffHeader, 0, 4)
            val formType = ascii(riffHeader, 8, 4)
            if (containerId != "RIFF" || formType != "WAVE") return@runCatching null

            val riffSize = readUInt32LE(riffHeader, 4)
            val payloadLimit = if (riffSize > 4L) riffSize - 4L else Long.MAX_VALUE

            var infoTags: EmbeddedTagMetadata? = null
            var id3Result: RiffMetadataResult? = null
            var byteRate: Long = 0L
            var dataChunkSize: Long = 0L

            val chunkHeader = ByteArray(8)
            val skipScratch = ByteArray(SKIP_BUFFER_SIZE)
            var consumed = 0L
            var chunkCount = 0

            while (chunkCount < MAX_CHUNKS && consumed + 8L <= payloadLimit) {
                if (!readFully(input, chunkHeader, 0, 8)) break
                chunkCount++
                val chunkId = ascii(chunkHeader, 0, 4)
                val chunkSize = readUInt32LE(chunkHeader, 4)
                val padByte = if ((chunkSize and 1L) != 0L) 1L else 0L
                val paddedSize = chunkSize + padByte
                consumed += 8L

                when {
                    chunkId == "fmt " && chunkSize in 16L..1024L -> {
                        val fmtBytes = ByteArray(chunkSize.toInt())
                        if (!readFully(input, fmtBytes, 0, fmtBytes.size)) break
                        byteRate = readUInt32LE(fmtBytes, 8)
                        if (padByte == 1L && !skipFully(input, 1L, skipScratch)) break
                    }

                    chunkId == "data" -> {
                        dataChunkSize = chunkSize
                        if (!skipFully(input, paddedSize, skipScratch)) break
                    }

                    chunkId == "LIST" && chunkSize in 4L..MAX_INFO_CHUNK_BYTES.toLong() -> {
                        val listTypeBytes = ByteArray(4)
                        if (!readFully(input, listTypeBytes, 0, 4)) break
                        val listType = ascii(listTypeBytes, 0, 4)
                        val remaining = (chunkSize - 4L).toInt()
                        if (listType == "INFO" && remaining > 0) {
                            val infoPayload = ByteArray(remaining)
                            val actuallyRead = readUpTo(input, infoPayload)
                            if (actuallyRead > 0) {
                                infoTags = mergeTags(infoTags, parseListInfo(infoPayload, actuallyRead))
                            }
                            if (actuallyRead < remaining) break
                            if (padByte == 1L && !skipFully(input, 1L, skipScratch)) break
                        } else {
                            if (!skipFully(input, remaining.toLong() + padByte, skipScratch)) break
                        }
                    }

                    chunkId.equals("id3 ", ignoreCase = true) &&
                        chunkSize in 10L..MAX_ID3_CHUNK_BYTES.toLong() -> {
                        val id3Bytes = ByteArray(chunkSize.toInt())
                        val actuallyRead = readUpTo(input, id3Bytes)
                        if (actuallyRead >= 10) {
                            val parsed = parseId3v2(id3Bytes, actuallyRead, readArtworkBytes)
                            if (parsed != null) {
                                id3Result = mergeId3Results(id3Result, parsed)
                            }
                        }
                        if (actuallyRead < id3Bytes.size) break
                        if (padByte == 1L && !skipFully(input, 1L, skipScratch)) break
                    }

                    else -> {
                        if (!skipFully(input, paddedSize, skipScratch)) break
                    }
                }
                consumed += paddedSize
            }

            val computedDurationMs = if (byteRate > 0L && dataChunkSize > 0L) {
                (dataChunkSize * 1000L) / byteRate
            } else {
                null
            }

            // ID3v2 is richer (Unicode + artwork), so prefer ID3v2 non-blank fields and fall
            // back to LIST INFO for any missing field.
            val merged = mergeTags(id3Result?.tags, infoTags)?.let { tags ->
                if (tags.durationMs == null && computedDurationMs != null && computedDurationMs > 0L) {
                    tags.copy(durationMs = computedDurationMs)
                } else {
                    tags
                }
            } ?: computedDurationMs?.takeIf { it > 0L }?.let { EmbeddedTagMetadata(durationMs = it) }

            if (merged == null) return@runCatching null
            if (!merged.hasAnyTag() && merged.durationMs == null) return@runCatching null

            RiffMetadataResult(
                tags = merged,
                artworkBytes = id3Result?.artworkBytes
            )
        }.getOrNull()

    internal fun parseListInfo(payload: ByteArray, length: Int): EmbeddedTagMetadata? {
        var title: String? = null
        var artist: String? = null
        var album: String? = null
        var year: String? = null
        var genre: String? = null
        var trackNumber: String? = null

        var pos = 0
        var subChunks = 0
        while (pos + 8 <= length && subChunks < MAX_CHUNKS) {
            subChunks++
            val id = ascii(payload, pos, 4)
            val sizeLong = readUInt32LE(payload, pos + 4)
            pos += 8
            if (sizeLong < 0L || sizeLong > (length - pos).toLong()) break
            val size = sizeLong.toInt()
            val value = decodeInfoString(payload, pos, size)
            if (!value.isNullOrBlank()) {
                when (id) {
                    "INAM" -> if (title == null) title = value
                    "IART" -> if (artist == null) artist = value
                    "IPRD" -> if (album == null) album = value
                    "ICRD" -> if (year == null) year = extractFourDigitYear(value) ?: value
                    "IGNR" -> if (genre == null) genre = value
                    "ITRK", "IPRT" -> if (trackNumber == null) trackNumber = value
                }
            }
            pos += size
            if ((size and 1) != 0 && pos < length) pos++
        }

        val result = EmbeddedTagMetadata(
            title = title,
            artist = artist,
            album = album,
            year = year,
            genre = genre,
            trackNumber = trackNumber
        )
        return result.takeIf { it.hasAnyTag() }
    }

    internal fun parseId3v2(
        rawBytes: ByteArray,
        length: Int,
        readArtworkBytes: Boolean
    ): RiffMetadataResult? {
        if (length < 10 || ascii(rawBytes, 0, 3) != "ID3") return null
        val major = rawBytes[3].toInt() and 0xFF
        if (major !in 2..4) return null
        val flags = rawBytes[5].toInt() and 0xFF
        val declaredTagSize = synchsafe(rawBytes, 6)
        if (declaredTagSize <= 0) return null

        val availableBody = (length - 10).coerceAtMost(declaredTagSize)
        if (availableBody <= 0) return null

        val unsyncAll = (flags and 0x80) != 0 && major < 4
        val body = if (unsyncAll) {
            deUnsynchronize(rawBytes, 10, availableBody)
        } else {
            rawBytes.copyOfRange(10, 10 + availableBody)
        }

        var pos = 0
        // Skip optional ID3v2.3 / v2.4 extended header cleanly.
        if (major >= 3 && (flags and 0x40) != 0 && body.size >= 4) {
            val extSize = if (major == 4) synchsafe(body, 0) else readUInt32BE(body, 0).toInt()
            if (extSize < 0) return null
            pos = if (major == 4) extSize else extSize + 4
            if (pos < 0 || pos > body.size) return null
        }

        var title: String? = null
        var artist: String? = null
        var album: String? = null
        var albumArtist: String? = null
        var composer: String? = null
        var year: String? = null
        var genre: String? = null
        var trackNumber: String? = null
        var hasArtwork = false
        var bestArtwork: ByteArray? = null
        var bestArtworkIsFrontCover = false

        val frameHeaderSize = if (major == 2) 6 else 10
        val idLen = if (major == 2) 3 else 4
        var frameCount = 0

        while (pos + frameHeaderSize <= body.size && frameCount < MAX_CHUNKS) {
            frameCount++
            if (body[pos].toInt() == 0) break // Padding reached
            val frameId = ascii(body, pos, idLen)
            if (!isValidId3FrameId(frameId)) break

            val frameSize = when (major) {
                2 -> ((body[pos + 3].toInt() and 0xFF) shl 16) or
                    ((body[pos + 4].toInt() and 0xFF) shl 8) or
                    (body[pos + 5].toInt() and 0xFF)
                4 -> synchsafe(body, pos + 4)
                else -> readUInt32BE(body, pos + 4).toInt()
            }
            if (frameSize <= 0 || frameSize > body.size - pos - frameHeaderSize) break

            val frameFlags = if (major >= 3) {
                ((body[pos + 8].toInt() and 0xFF) shl 8) or (body[pos + 9].toInt() and 0xFF)
            } else {
                0
            }

            val payloadStart = pos + frameHeaderSize
            val payloadEnd = payloadStart + frameSize
            pos = payloadEnd

            // Skip compressed/encrypted frames safely.
            val isCompressedOrEncrypted = if (major == 3) {
                (frameFlags and 0x00C0) != 0
            } else if (major == 4) {
                (frameFlags and 0x000C) != 0
            } else {
                false
            }
            if (isCompressedOrEncrypted) continue

            var framePayloadStart = payloadStart
            var framePayloadLen = frameSize
            // ID3v2.4 data length indicator adds 4 synchsafe bytes before payload.
            if (major == 4 && (frameFlags and 0x0001) != 0) {
                if (framePayloadLen <= 4) continue
                framePayloadStart += 4
                framePayloadLen -= 4
            }

            val frameUnsync = major == 4 && ((flags and 0x80) != 0 || (frameFlags and 0x0002) != 0)
            val payload = if (frameUnsync) {
                deUnsynchronize(body, framePayloadStart, framePayloadLen)
            } else {
                body.copyOfRange(framePayloadStart, framePayloadStart + framePayloadLen)
            }

            when (frameId) {
                "TIT2", "TT2" -> if (title == null) title = decodeId3TextFrame(payload)
                "TPE1", "TP1" -> if (artist == null) artist = decodeId3TextFrame(payload)
                "TALB", "TAL" -> if (album == null) album = decodeId3TextFrame(payload)
                "TPE2", "TP2" -> if (albumArtist == null) albumArtist = decodeId3TextFrame(payload)
                "TCOM", "TCM" -> if (composer == null) composer = decodeId3TextFrame(payload)
                "TRCK", "TRK" -> if (trackNumber == null) trackNumber = decodeId3TextFrame(payload)
                "TDRC", "TYER", "TYE" -> {
                    val decoded = decodeId3TextFrame(payload)
                    val normalizedYear = extractFourDigitYear(decoded)
                    if (year == null && normalizedYear != null) year = normalizedYear
                }
                "TCON", "TCO" -> {
                    val decoded = decodeId3TextFrame(payload)
                    if (genre == null && !decoded.isNullOrBlank()) {
                        genre = cleanId3Genre(decoded)
                    }
                }
                "APIC", "PIC" -> {
                    val parsedApic = parseApicFrame(payload, isV22 = (major == 2))
                    if (parsedApic != null) {
                        hasArtwork = true
                        if (readArtworkBytes && (!bestArtworkIsFrontCover || parsedApic.isFrontCover)) {
                            bestArtwork = parsedApic.imageBytes
                            bestArtworkIsFrontCover = parsedApic.isFrontCover
                        }
                    }
                }
            }
        }

        val tags = EmbeddedTagMetadata(
            title = title,
            artist = artist,
            album = album,
            year = year,
            genre = genre,
            trackNumber = trackNumber,
            albumArtist = albumArtist,
            composer = composer,
            hasEmbeddedArtwork = hasArtwork
        )
        if (!tags.hasAnyTag()) return null
        return RiffMetadataResult(tags = tags, artworkBytes = bestArtwork)
    }

    private data class ParsedApic(
        val isFrontCover: Boolean,
        val imageBytes: ByteArray
    )

    private fun parseApicFrame(payload: ByteArray, isV22: Boolean): ParsedApic? {
        if (payload.size < 6) return null
        val encoding = payload[0].toInt() and 0xFF
        val picTypeIndex: Int
        val descStart: Int
        if (isV22) {
            // [encoding:1][format:3][pictureType:1][description:null-terminated][imageData]
            picTypeIndex = 4
            descStart = 5
        } else {
            // [encoding:1][mime:null-terminated][pictureType:1][description:null-terminated][imageData]
            val mimeEnd = findNullTerminator(payload, 1, encoding = 0)
            if (mimeEnd < 0 || mimeEnd + 2 >= payload.size) return null
            picTypeIndex = mimeEnd + 1
            descStart = picTypeIndex + 1
        }
        val picType = payload[picTypeIndex].toInt() and 0xFF
        val descEnd = findNullTerminator(payload, descStart, encoding)
        if (descEnd < 0) return null
        val termWidth = if (encoding == 1 || encoding == 2) 2 else 1
        val imageStart = descEnd + termWidth
        val imageLen = payload.size - imageStart
        if (imageLen <= 0 || imageLen > MAX_APIC_BYTES) return null
        return ParsedApic(
            isFrontCover = (picType == 0x03),
            imageBytes = payload.copyOfRange(imageStart, payload.size)
        )
    }

    private fun decodeId3TextFrame(payload: ByteArray): String? {
        if (payload.size < 2) return null
        val encoding = payload[0].toInt() and 0xFF
        val raw = payload.copyOfRange(1, payload.size)
        val charset = when (encoding) {
            0 -> StandardCharsets.ISO_8859_1
            1 -> Charset.forName("UTF-16")
            2 -> StandardCharsets.UTF_16BE
            3 -> StandardCharsets.UTF_8
            else -> StandardCharsets.UTF_8
        }
        val decoded = runCatching { String(raw, charset) }.getOrNull() ?: return null
        // Multiple null-separated values in ID3v2.4: keep first non-blank value cleanly.
        val cleaned = decoded
            .substringBefore('\u0000')
            .trim('\u0000', '\uFEFF', ' ', '\t', '\r', '\n')
        return cleaned.takeIf { it.isNotBlank() }
    }

    private fun decodeInfoString(bytes: ByteArray, offset: Int, length: Int): String? {
        var actualLen = length
        while (actualLen > 0 && bytes[offset + actualLen - 1].toInt() == 0) {
            actualLen--
        }
        if (actualLen <= 0) return null
        val slice = bytes.copyOfRange(offset, offset + actualLen)
        val utf8 = String(slice, StandardCharsets.UTF_8)
        val chosen = if (utf8.contains('\uFFFD')) {
            String(slice, StandardCharsets.ISO_8859_1)
        } else {
            utf8
        }
        return chosen.trim('\u0000', '\uFEFF', ' ', '\t', '\r', '\n').takeIf { it.isNotBlank() }
    }

    private fun cleanId3Genre(raw: String): String {
        val trimmed = raw.trim()
        // Handle "(17)Rock" -> "Rock"
        val match = Regex("^\\(\\d+\\)\\s*(.+)$").matchEntire(trimmed)
        if (match != null) {
            return match.groupValues[1].trim()
        }
        return trimmed
    }

    private fun extractFourDigitYear(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        return Regex("\\b(\\d{4})\\b").find(raw)?.groupValues?.get(1)
    }

    private fun findNullTerminator(data: ByteArray, start: Int, encoding: Int): Int {
        val wide = encoding == 1 || encoding == 2
        var i = start
        while (i < data.size) {
            if (data[i].toInt() == 0 && (!wide || (i + 1 < data.size && data[i + 1].toInt() == 0))) {
                return i
            }
            i += if (wide) 2 else 1
        }
        return -1
    }

    private fun deUnsynchronize(src: ByteArray, offset: Int, length: Int): ByteArray {
        val out = ByteArray(length)
        var outPos = 0
        var i = 0
        while (i < length) {
            val b = src[offset + i]
            out[outPos++] = b
            if ((b.toInt() and 0xFF) == 0xFF && i + 1 < length && src[offset + i + 1].toInt() == 0x00) {
                i += 2
            } else {
                i++
            }
        }
        return out.copyOf(outPos)
    }

    private fun isValidId3FrameId(id: String): Boolean =
        id.all { it in 'A'..'Z' || it in '0'..'9' }

    private fun mergeTags(primary: EmbeddedTagMetadata?, fallback: EmbeddedTagMetadata?): EmbeddedTagMetadata? {
        if (primary == null) return fallback
        if (fallback == null) return primary
        return EmbeddedTagMetadata(
            title = primary.title ?: fallback.title,
            artist = primary.artist ?: fallback.artist,
            album = primary.album ?: fallback.album,
            year = primary.year ?: fallback.year,
            genre = primary.genre ?: fallback.genre,
            trackNumber = primary.trackNumber ?: fallback.trackNumber,
            albumArtist = primary.albumArtist ?: fallback.albumArtist,
            composer = primary.composer ?: fallback.composer,
            durationMs = primary.durationMs ?: fallback.durationMs,
            hasEmbeddedArtwork = primary.hasEmbeddedArtwork || fallback.hasEmbeddedArtwork
        )
    }

    private fun mergeId3Results(primary: RiffMetadataResult?, secondary: RiffMetadataResult?): RiffMetadataResult? {
        if (primary == null) return secondary
        if (secondary == null) return primary
        val mergedTags = mergeTags(primary.tags, secondary.tags) ?: return null
        return RiffMetadataResult(
            tags = mergedTags,
            artworkBytes = primary.artworkBytes ?: secondary.artworkBytes
        )
    }

    private fun ascii(bytes: ByteArray, offset: Int, length: Int): String =
        String(bytes, offset, length, StandardCharsets.US_ASCII)

    private fun readUInt32LE(bytes: ByteArray, offset: Int): Long =
        (bytes[offset].toLong() and 0xFFL) or
            ((bytes[offset + 1].toLong() and 0xFFL) shl 8) or
            ((bytes[offset + 2].toLong() and 0xFFL) shl 16) or
            ((bytes[offset + 3].toLong() and 0xFFL) shl 24)

    private fun readUInt32BE(bytes: ByteArray, offset: Int): Long =
        ((bytes[offset].toLong() and 0xFFL) shl 24) or
            ((bytes[offset + 1].toLong() and 0xFFL) shl 16) or
            ((bytes[offset + 2].toLong() and 0xFFL) shl 8) or
            (bytes[offset + 3].toLong() and 0xFFL)

    private fun synchsafe(bytes: ByteArray, offset: Int): Int {
        if (offset + 4 > bytes.size) return -1
        return ((bytes[offset].toInt() and 0x7F) shl 21) or
            ((bytes[offset + 1].toInt() and 0x7F) shl 14) or
            ((bytes[offset + 2].toInt() and 0x7F) shl 7) or
            (bytes[offset + 3].toInt() and 0x7F)
    }

    private fun readFully(input: InputStream, buffer: ByteArray, offset: Int, length: Int): Boolean {
        var total = 0
        while (total < length) {
            val n = input.read(buffer, offset + total, length - total)
            if (n <= 0) return false
            total += n
        }
        return true
    }

    private fun readUpTo(input: InputStream, buffer: ByteArray): Int {
        var total = 0
        while (total < buffer.size) {
            val n = input.read(buffer, total, buffer.size - total)
            if (n <= 0) break
            total += n
        }
        return total
    }

    private fun skipFully(input: InputStream, bytesToSkip: Long, scratch: ByteArray): Boolean {
        var remaining = bytesToSkip
        while (remaining > 0L) {
            val skipped = input.skip(remaining)
            if (skipped > 0L) {
                remaining -= skipped
            } else {
                val toRead = minOf(remaining, scratch.size.toLong()).toInt()
                val n = input.read(scratch, 0, toRead)
                if (n <= 0) return false
                remaining -= n.toLong()
            }
        }
        return true
    }
}
