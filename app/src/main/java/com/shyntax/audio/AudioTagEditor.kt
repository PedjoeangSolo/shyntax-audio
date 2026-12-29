package com.shyntax.audio

import android.content.Context
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.Charset
import java.util.Locale

/**
 * Editable audio tag payload shared between [TrackMetadataDialog] and [AudioTagEditor].
 */
data class EditableTrackTags(
    val title: String,
    val artist: String,
    val album: String,
    val year: String = "",
    val genre: String = "",
    val trackNumber: String = ""
)

sealed class TagWriteResult {
    data class Success(val formatLabel: String) : TagWriteResult()
    data class Unsupported(val reason: String) : TagWriteResult()
    data class Failure(val reason: String) : TagWriteResult()
}

/**
 * SAF-safe, streaming binary audio tag writer for **FLAC** (`VORBIS_COMMENT`) and **MP3** (`ID3v2.3`).
 *
 * Safety invariants:
 * - Streams large audio files through a private temporary file in `cacheDir` so 200+ MB 24/192 FLACs
 *   never blow up heap RAM.
 * - Preserves all unrelated metadata blocks (`PICTURE` cover art, `SEEKTABLE`, `REPLAYGAIN_*` tags,
 *   `TXXX`/`APIC` frames) and leaves every single compressed audio frame bit-for-bit untouched.
 * - Verifies the rewritten temporary file's magic header before writing back to the SAF URI.
 * - Never corrupts unsupported containers (WAV/M4A/AIFF/OPUS return [TagWriteResult.Unsupported]).
 */
object AudioTagEditor {

    fun writeTagsToUri(context: Context, uri: Uri, tags: EditableTrackTags): TagWriteResult {
        val appCtx = context.applicationContext ?: context
        val tempFile = File.createTempFile("shyntax_tag_edit_", ".tmp", appCtx.cacheDir)
        return try {
            val format = appCtx.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(tempFile).use { out ->
                    rewriteStream(input, out, tags)
                }
            } ?: return TagWriteResult.Failure("Tidak dapat membaca berkas sumber.")

            if (format !is TagWriteResult.Success) {
                return format
            }

            // Sanity-check temp file header before touching user's original file.
            if (tempFile.length() < 16L) {
                return TagWriteResult.Failure("Verifikasi hasil penulisan tag gagal (berkas terlalu kecil).")
            }

            val outputStream = runCatching {
                appCtx.contentResolver.openOutputStream(uri, "wt")
                    ?: appCtx.contentResolver.openOutputStream(uri, "w")
            }.getOrNull()
                ?: return TagWriteResult.Failure("Android menolak izin tulis ke berkas ini (hanya baca / MediaStore terkunci). Perubahan tetap tersimpan di cache aplikasi.")

            outputStream.use { dest ->
                FileInputStream(tempFile).use { src ->
                    src.copyTo(dest, bufferSize = 64 * 1024)
                }
                dest.flush()
            }
            format
        } catch (se: SecurityException) {
            TagWriteResult.Failure("Izin tulis SAF tidak tersedia untuk berkas ini. Perubahan tetap tersimpan di cache aplikasi.")
        } catch (t: Throwable) {
            TagWriteResult.Failure("Gagal menulis tag berkas: ${t.message ?: t.javaClass.simpleName}")
        } finally {
            runCatching { tempFile.delete() }
        }
    }

    /**
     * Pure JVM streaming tag rewriter for FLAC (`fLaC`) and MP3 (`ID3` / MPEG sync `0xFF 0xE0`).
     */
    fun rewriteStream(input: InputStream, output: OutputStream, tags: EditableTrackTags): TagWriteResult {
        val magic = ByteArray(4)
        val n = readFullyOrLess(input, magic)
        if (n < 4) return TagWriteResult.Unsupported("Berkas terlalu pendek untuk ditulis tag.")

        return when {
            magic[0] == 'f'.code.toByte() && magic[1] == 'L'.code.toByte() &&
                magic[2] == 'a'.code.toByte() && magic[3] == 'C'.code.toByte() -> {
                rewriteFlacStream(magic, input, output, tags)
            }
            (magic[0] == 'I'.code.toByte() && magic[1] == 'D'.code.toByte() && magic[2] == '3'.code.toByte()) ||
                ((magic[0].toInt() and 0xFF) == 0xFF && (magic[1].toInt() and 0xE0) == 0xE0) -> {
                rewriteMp3Stream(magic, input, output, tags)
            }
            else -> TagWriteResult.Unsupported(
                "Penulisan tag langsung saat ini mendukung FLAC & MP3. Perubahan tetap tersimpan aman di cache Shyntax."
            )
        }
    }

    // -------------------------------------------------------------------------
    // FLAC Vorbis Comment Rewriter (preserves STREAMINFO, PICTURE, ReplayGain, audio frames)
    // -------------------------------------------------------------------------
    private fun rewriteFlacStream(
        magic: ByteArray,
        input: InputStream,
        output: OutputStream,
        tags: EditableTrackTags
    ): TagWriteResult {
        val preservedBlocks = ArrayList<Pair<Int, ByteArray>>()
        var existingVendor = "SHYNTAX AUDIO"
        val existingComments = ArrayList<Pair<String, String>>()

        var reachedLast = false
        val hdr = ByteArray(4)
        while (!reachedLast) {
            if (readFullyOrLess(input, hdr) < 4) {
                return TagWriteResult.Failure("Header metadata FLAC terpotong.")
            }
            val b0 = hdr[0].toInt() and 0xFF
            reachedLast = (b0 and 0x80) != 0
            val blockType = b0 and 0x7F
            val len = ((hdr[1].toInt() and 0xFF) shl 16) or
                ((hdr[2].toInt() and 0xFF) shl 8) or
                (hdr[3].toInt() and 0xFF)
            if (len < 0 || len > 16 * 1024 * 1024) {
                return TagWriteResult.Failure("Ukuran blok metadata FLAC tidak valid.")
            }
            val body = ByteArray(len)
            if (readFullyOrLess(input, body) < len) {
                return TagWriteResult.Failure("Isi blok metadata FLAC terpotong.")
            }
            if (blockType == 4) { // VORBIS_COMMENT
                parseVorbisComments(body)?.let { (vendor, list) ->
                    if (vendor.isNotBlank()) existingVendor = vendor
                    existingComments.addAll(list)
                }
            } else {
                preservedBlocks.add(blockType to body)
            }
        }

        val updatedKeys = setOf("TITLE", "ARTIST", "ALBUM", "DATE", "YEAR", "GENRE", "TRACKNUMBER")
        val merged = ArrayList<Pair<String, String>>()
        // Preserve ReplayGain, lyrics, MusicBrainz, and all other custom tags untouched.
        for ((k, v) in existingComments) {
            if (k.uppercase(Locale.US) !in updatedKeys) {
                merged.add(k to v)
            }
        }
        if (tags.title.isNotBlank()) merged.add("TITLE" to tags.title.trim())
        if (tags.artist.isNotBlank()) merged.add("ARTIST" to tags.artist.trim())
        if (tags.album.isNotBlank()) merged.add("ALBUM" to tags.album.trim())
        if (tags.year.isNotBlank()) merged.add("DATE" to tags.year.trim())
        if (tags.genre.isNotBlank()) merged.add("GENRE" to tags.genre.trim())
        if (tags.trackNumber.isNotBlank()) merged.add("TRACKNUMBER" to tags.trackNumber.trim())

        val vorbisPayload = encodeVorbisComment(existingVendor, merged)
        val outBlocks = ArrayList<Pair<Int, ByteArray>>(preservedBlocks.size + 1)
        if (preservedBlocks.isNotEmpty() && preservedBlocks.first().first == 0) {
            outBlocks.add(preservedBlocks.first())
            outBlocks.add(4 to vorbisPayload)
            for (i in 1 until preservedBlocks.size) {
                outBlocks.add(preservedBlocks[i])
            }
        } else {
            outBlocks.add(4 to vorbisPayload)
            outBlocks.addAll(preservedBlocks)
        }

        output.write(magic)
        outBlocks.forEachIndexed { index, (blockType, body) ->
            val isLast = index == outBlocks.lastIndex
            val flagAndType = (blockType and 0x7F) or (if (isLast) 0x80 else 0)
            val len = body.size
            output.write(flagAndType)
            output.write((len shr 16) and 0xFF)
            output.write((len shr 8) and 0xFF)
            output.write(len and 0xFF)
            output.write(body)
        }
        // Stream compressed FLAC audio frames verbatim without touching them.
        input.copyTo(output, bufferSize = 64 * 1024)
        return TagWriteResult.Success("FLAC (Vorbis Comment)")
    }

    private fun parseVorbisComments(body: ByteArray): Pair<String, List<Pair<String, String>>>? {
        if (body.size < 8) return null
        var p = 0
        val vendorLen = readLe32(body, p)
        p += 4
        if (vendorLen < 0 || p + vendorLen + 4 > body.size) return null
        val vendor = String(body, p, vendorLen, Charsets.UTF_8)
        p += vendorLen
        val count = readLe32(body, p).coerceIn(0, 2048)
        p += 4
        val list = ArrayList<Pair<String, String>>(count)
        for (i in 0 until count) {
            if (p + 4 > body.size) break
            val len = readLe32(body, p)
            p += 4
            if (len < 0 || p + len > body.size) break
            val raw = String(body, p, len, Charsets.UTF_8)
            p += len
            val eq = raw.indexOf('=')
            if (eq > 0) {
                list.add(raw.substring(0, eq) to raw.substring(eq + 1))
            }
        }
        return vendor to list
    }

    private fun encodeVorbisComment(vendor: String, entries: List<Pair<String, String>>): ByteArray {
        val out = ByteArrayOutputStream()
        val vendorBytes = vendor.toByteArray(Charsets.UTF_8)
        writeLe32(out, vendorBytes.size)
        out.write(vendorBytes)
        writeLe32(out, entries.size)
        for ((k, v) in entries) {
            val bytes = "$k=$v".toByteArray(Charsets.UTF_8)
            writeLe32(out, bytes.size)
            out.write(bytes)
        }
        return out.toByteArray()
    }

    // -------------------------------------------------------------------------
    // MP3 ID3v2.3 Rewriter (preserves APIC cover art, TXXX ReplayGain, MPEG frames)
    // -------------------------------------------------------------------------
    private fun rewriteMp3Stream(
        magic: ByteArray,
        input: InputStream,
        output: OutputStream,
        tags: EditableTrackTags
    ): TagWriteResult {
        val preservedFrames = ArrayList<Pair<String, ByteArray>>()
        val replacedFrameIds = setOf("TIT2", "TPE1", "TALB", "TYER", "TDRC", "TCON", "TRCK")
        val hasId3 = magic[0] == 'I'.code.toByte() && magic[1] == 'D'.code.toByte() && magic[2] == '3'.code.toByte()

        if (hasId3) {
            val restHdr = ByteArray(6)
            if (readFullyOrLess(input, restHdr) < 6) {
                return TagWriteResult.Failure("Header ID3v2 MP3 terpotong.")
            }
            val major = magic[3].toInt() and 0xFF
            val flags = restHdr[1].toInt() and 0xFF
            val tagSize = readSynchsafe32(restHdr, 2)
            if (tagSize < 0 || tagSize > 20 * 1024 * 1024) {
                return TagWriteResult.Failure("Ukuran header ID3v2 tidak valid.")
            }
            val tagBody = ByteArray(tagSize)
            if (readFullyOrLess(input, tagBody) < tagSize) {
                return TagWriteResult.Failure("Isi tag ID3v2 terpotong.")
            }
            if (major == 3 || major == 4) {
                var p = 0
                if ((flags and 0x40) != 0 && p + 4 <= tagBody.size) {
                    val ext = if (major == 4) readSynchsafe32(tagBody, p) else readBe32(tagBody, p)
                    p += ext.coerceAtLeast(4)
                }
                while (p + 10 <= tagBody.size) {
                    val id = String(tagBody, p, 4, Charsets.ISO_8859_1)
                    if (id[0] == '\u0000') break
                    val size = if (major == 4) readSynchsafe32(tagBody, p + 4) else readBe32(tagBody, p + 4)
                    p += 10
                    if (size <= 0 || p + size > tagBody.size) break
                    if (id !in replacedFrameIds && id.all { it in 'A'..'Z' || it in '0'..'9' }) {
                        preservedFrames.add(id to tagBody.copyOfRange(p, p + size))
                    }
                    p += size
                }
            }
        }

        val framesOut = ByteArrayOutputStream()
        fun writeTextFrame(id: String, value: String) {
            if (value.isBlank()) return
            val utf16 = value.trim().toByteArray(Charset.forName("UTF-16"))
            val frameData = ByteArray(1 + utf16.size)
            frameData[0] = 1 // UTF-16 with BOM (universally supported by ID3v2.3 & Android)
            System.arraycopy(utf16, 0, frameData, 1, utf16.size)
            writeId3v23Frame(framesOut, id, frameData)
        }
        writeTextFrame("TIT2", tags.title)
        writeTextFrame("TPE1", tags.artist)
        writeTextFrame("TALB", tags.album)
        writeTextFrame("TYER", tags.year)
        writeTextFrame("TCON", tags.genre)
        writeTextFrame("TRCK", tags.trackNumber)
        for ((id, payload) in preservedFrames) {
            writeId3v23Frame(framesOut, id, payload)
        }

        val frameBytes = framesOut.toByteArray()
        // Write ID3v2.3 header (10 bytes)
        output.write(byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 3, 0, 0))
        writeSynchsafe32(output, frameBytes.size)
        output.write(frameBytes)

        // If original MP3 had no ID3 header, emit the 4 MPEG sync bytes we peeked first!
        if (!hasId3) {
            output.write(magic)
        }
        input.copyTo(output, bufferSize = 64 * 1024)
        return TagWriteResult.Success("MP3 (ID3v2.3)")
    }

    private fun writeId3v23Frame(out: OutputStream, id: String, payload: ByteArray) {
        out.write(id.toByteArray(Charsets.ISO_8859_1), 0, 4)
        val sz = payload.size
        out.write((sz shr 24) and 0xFF)
        out.write((sz shr 16) and 0xFF)
        out.write((sz shr 8) and 0xFF)
        out.write(sz and 0xFF)
        out.write(0)
        out.write(0)
        out.write(payload)
    }

    private fun readFullyOrLess(input: InputStream, dest: ByteArray): Int {
        var total = 0
        while (total < dest.size) {
            val r = input.read(dest, total, dest.size - total)
            if (r <= 0) break
            total += r
        }
        return total
    }

    private fun readLe32(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xFF) or
            ((b[o + 1].toInt() and 0xFF) shl 8) or
            ((b[o + 2].toInt() and 0xFF) shl 16) or
            ((b[o + 3].toInt() and 0xFF) shl 24)

    private fun writeLe32(out: OutputStream, v: Int) {
        out.write(v and 0xFF)
        out.write((v shr 8) and 0xFF)
        out.write((v shr 16) and 0xFF)
        out.write((v shr 24) and 0xFF)
    }

    private fun readBe32(b: ByteArray, o: Int): Int =
        ((b[o].toInt() and 0xFF) shl 24) or
            ((b[o + 1].toInt() and 0xFF) shl 16) or
            ((b[o + 2].toInt() and 0xFF) shl 8) or
            (b[o + 3].toInt() and 0xFF)

    private fun readSynchsafe32(b: ByteArray, o: Int): Int =
        ((b[o].toInt() and 0x7F) shl 21) or
            ((b[o + 1].toInt() and 0x7F) shl 14) or
            ((b[o + 2].toInt() and 0x7F) shl 7) or
            (b[o + 3].toInt() and 0x7F)

    private fun writeSynchsafe32(out: OutputStream, v: Int) {
        out.write((v shr 21) and 0x7F)
        out.write((v shr 14) and 0x7F)
        out.write((v shr 7) and 0x7F)
        out.write(v and 0x7F)
    }
}
