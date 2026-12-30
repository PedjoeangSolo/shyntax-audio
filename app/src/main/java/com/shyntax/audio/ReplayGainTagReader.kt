package com.shyntax.audio

import android.content.Context
import android.net.Uri
import java.nio.charset.Charset
import java.util.Locale
import kotlin.math.min
import kotlin.math.pow

enum class ReplayGainMode(val storageKey: String, val label: String) {
    OFF("off", "Mati"),
    TRACK("track", "Track"),
    ALBUM("album", "Album");

    companion object {
        fun fromStorageKey(raw: String?, fallbackEnabled: Boolean = false): ReplayGainMode {
            return when (raw?.trim()?.lowercase(Locale.US)) {
                "track" -> TRACK
                "album" -> ALBUM
                "off" -> OFF
                else -> if (fallbackEnabled) TRACK else OFF
            }
        }
    }
}

data class ReplayGainTags(
    val trackGainDb: Double? = null,
    val albumGainDb: Double? = null,
    val trackPeak: Double? = null,
    val albumPeak: Double? = null,
    val sourceFormat: String = ""
) {
    val hasAnyGain: Boolean get() = trackGainDb != null || albumGainDb != null

    companion object {
        val EMPTY = ReplayGainTags()
    }
}

data class ReplayGainConfig(
    val mode: ReplayGainMode = ReplayGainMode.OFF,
    val preampWithTagDb: Float = 0f,
    val preampWithoutTagDb: Float = -3f,
    val preventClipping: Boolean = true
) {
    fun sanitized(): ReplayGainConfig = copy(
        preampWithTagDb = if (preampWithTagDb.isFinite()) preampWithTagDb.coerceIn(-12f, 12f) else 0f,
        preampWithoutTagDb = if (preampWithoutTagDb.isFinite()) preampWithoutTagDb.coerceIn(-12f, 6f) else -3f
    )
}

/**
 * Pure JVM ReplayGain & R128 binary tag parser supporting:
 * - FLAC (`VORBIS_COMMENT` metadata block)
 * - Ogg Vorbis & Ogg Opus (`OpusTags` / `\x03vorbis`, including RFC 7845 `R128_TRACK_GAIN` / `R128_ALBUM_GAIN`)
 * - MP3 (`ID3v2.3` / `ID3v2.4` `TXXX` frames)
 * - MP4 / M4A / ALAC (freeform `----` iTunes `mean`/`name`/`data` atoms)
 * - Generic UTF-8/ISO-8859-1 fallback scan
 */
object ReplayGainTagParser {
    // ReplayGain 2.0 target is -18 LUFS; Opus/RFC 7845 R128 target is -23 LUFS -> +5.0 dB offset.
    private const val R128_TO_RG_OFFSET_DB = 5.0

    fun parseBytes(bytes: ByteArray): ReplayGainTags {
        if (bytes.size < 12) return ReplayGainTags.EMPTY
        val fromStructured = when {
            startsWithAscii(bytes, 0, "fLaC") -> parseFlacVorbisComment(bytes)
            startsWithAscii(bytes, 0, "OggS") -> parseOggComments(bytes)
            startsWithAscii(bytes, 0, "ID3") -> parseId3v2Txxx(bytes)
            bytes.size >= 8 && startsWithAscii(bytes, 4, "ftyp") -> parseMp4Freeform(bytes)
            else -> ReplayGainTags.EMPTY
        }
        if (fromStructured.hasAnyGain || fromStructured.trackPeak != null || fromStructured.albumPeak != null) {
            return fromStructured
        }
        return parseFallbackText(String(bytes, Charsets.ISO_8859_1))
    }

    fun parseFromUri(context: Context, uri: Uri, maxHeaderBytes: Int = 262_144): ReplayGainTags {
        return runCatching {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                val buf = ByteArray(maxHeaderBytes)
                var total = 0
                while (total < buf.size) {
                    val read = stream.read(buf, total, buf.size - total)
                    if (read <= 0) break
                    total += read
                }
                if (total <= 0) ReplayGainTags.EMPTY
                else parseBytes(if (total == buf.size) buf else buf.copyOf(total))
            } ?: ReplayGainTags.EMPTY
        }.getOrDefault(ReplayGainTags.EMPTY)
    }

    /**
     * Computes linear player volume multiplier `[0f, 1f]` for Media3 `player.volume`.
     * Applies Track/Album selection, separate preamps (with/without tag), and peak-tag clipping guard.
     */
    fun computeLinearVolume(tags: ReplayGainTags, config: ReplayGainConfig): Float {
        val safe = config.sanitized()
        if (safe.mode == ReplayGainMode.OFF) return 1f

        val chosenGainDb: Double?
        val chosenPeak: Double?
        when (safe.mode) {
            ReplayGainMode.ALBUM -> {
                chosenGainDb = tags.albumGainDb ?: tags.trackGainDb
                chosenPeak = if (tags.albumGainDb != null) tags.albumPeak ?: tags.trackPeak else tags.trackPeak
            }
            ReplayGainMode.TRACK -> {
                chosenGainDb = tags.trackGainDb ?: tags.albumGainDb
                chosenPeak = if (tags.trackGainDb != null) tags.trackPeak ?: tags.albumPeak else tags.albumPeak
            }
            ReplayGainMode.OFF -> return 1f
        }

        val totalDb = if (chosenGainDb != null) {
            chosenGainDb + safe.preampWithTagDb.toDouble()
        } else {
            safe.preampWithoutTagDb.toDouble()
        }
        var linear = 10.0.pow(totalDb.coerceIn(-30.0, 12.0) / 20.0)
        if (safe.preventClipping && chosenPeak != null && chosenPeak > 0.0 && chosenPeak.isFinite()) {
            linear = min(linear, 1.0 / chosenPeak)
        }
        return linear.toFloat().coerceIn(0f, 1f)
    }

    private fun parseFlacVorbisComment(bytes: ByteArray): ReplayGainTags {
        var offset = 4
        while (offset + 4 <= bytes.size) {
            val header = bytes[offset].toInt() and 0xFF
            val isLast = (header and 0x80) != 0
            val blockType = header and 0x7F
            val length = ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
                ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
                (bytes[offset + 3].toInt() and 0xFF)
            offset += 4
            if (length < 0 || offset + length > bytes.size) break
            if (blockType == 4) { // VORBIS_COMMENT
                return parseVorbisCommentBlock(bytes, offset, offset + length, "FLAC VorbisComment")
            }
            offset += length
            if (isLast) break
        }
        return ReplayGainTags.EMPTY
    }

    private fun parseOggComments(bytes: ByteArray): ReplayGainTags {
        val opusIdx = indexOfAscii(bytes, "OpusTags")
        if (opusIdx >= 0 && opusIdx + 8 < bytes.size) {
            return parseVorbisCommentBlock(bytes, opusIdx + 8, bytes.size, "Ogg OpusTags")
        }
        val vorbisMarker = byteArrayOf(3, 'v'.code.toByte(), 'o'.code.toByte(), 'r'.code.toByte(), 'b'.code.toByte(), 'i'.code.toByte(), 's'.code.toByte())
        val vIdx = indexOfBytes(bytes, vorbisMarker)
        if (vIdx >= 0 && vIdx + vorbisMarker.size < bytes.size) {
            return parseVorbisCommentBlock(bytes, vIdx + vorbisMarker.size, bytes.size, "Ogg VorbisComment")
        }
        return ReplayGainTags.EMPTY
    }

    private fun parseVorbisCommentBlock(bytes: ByteArray, start: Int, end: Int, source: String): ReplayGainTags {
        var p = start
        if (p + 4 > end) return ReplayGainTags.EMPTY
        val vendorLen = readLe32(bytes, p)
        p += 4
        if (vendorLen < 0 || p + vendorLen + 4 > end) return ReplayGainTags.EMPTY
        p += vendorLen
        val count = readLe32(bytes, p).coerceIn(0, 1024)
        p += 4

        val map = LinkedHashMap<String, String>()
        for (i in 0 until count) {
            if (p + 4 > end) break
            val len = readLe32(bytes, p)
            p += 4
            if (len <= 0 || p + len > end) break
            val entry = String(bytes, p, len, Charsets.UTF_8)
            p += len
            val eq = entry.indexOf('=')
            if (eq > 0) {
                map[entry.substring(0, eq).trim().uppercase(Locale.US)] = entry.substring(eq + 1).trim()
            }
        }
        return tagsFromKeyValueMap(map, source)
    }

    private fun parseId3v2Txxx(bytes: ByteArray): ReplayGainTags {
        if (bytes.size < 10) return ReplayGainTags.EMPTY
        val major = bytes[3].toInt() and 0xFF
        if (major < 3 || major > 4) return ReplayGainTags.EMPTY
        val tagSize = readSynchsafe32(bytes, 6)
        val end = min(bytes.size, 10 + tagSize)
        var p = 10
        val flags = bytes[5].toInt() and 0xFF
        if ((flags and 0x40) != 0 && p + 4 <= end) {
            val extSize = if (major == 4) readSynchsafe32(bytes, p) else readBe32(bytes, p)
            p += extSize.coerceAtLeast(4)
        }

        val map = LinkedHashMap<String, String>()
        while (p + 10 <= end) {
            val id = String(bytes, p, 4, Charsets.ISO_8859_1)
            if (id[0] == '\u0000') break
            val size = if (major == 4) readSynchsafe32(bytes, p + 4) else readBe32(bytes, p + 4)
            p += 10
            if (size <= 0 || p + size > end) break
            if (id == "TXXX" && size >= 2) {
                val encByte = bytes[p].toInt() and 0xFF
                val decoded = decodeId3Text(bytes, p + 1, size - 1, encByte)
                val nul = decoded.indexOf('\u0000')
                if (nul > 0 && nul + 1 < decoded.length) {
                    val key = decoded.substring(0, nul).trim().uppercase(Locale.US)
                    val value = decoded.substring(nul + 1).trimEnd('\u0000').trim()
                    if (key.isNotEmpty() && value.isNotEmpty()) {
                        map[key] = value
                    }
                }
            }
            p += size
        }
        return tagsFromKeyValueMap(map, "ID3v2.$major TXXX")
    }

    private fun parseMp4Freeform(bytes: ByteArray): ReplayGainTags {
        val map = LinkedHashMap<String, String>()
        val marker = byteArrayOf('-'.code.toByte(), '-'.code.toByte(), '-'.code.toByte(), '-'.code.toByte())
        var searchFrom = 0
        while (searchFrom + 8 < bytes.size) {
            val idx = indexOfBytes(bytes, marker, searchFrom)
            if (idx < 4) break
            val atomSize = readBe32(bytes, idx - 4)
            if (atomSize < 24 || idx - 4 + atomSize > bytes.size) {
                searchFrom = idx + 4
                continue
            }
            val atomEnd = idx - 4 + atomSize
            var sub = idx + 4
            var name: String? = null
            var value: String? = null
            while (sub + 8 <= atomEnd) {
                val subSize = readBe32(bytes, sub)
                if (subSize < 8 || sub + subSize > atomEnd) break
                val subType = String(bytes, sub + 4, 4, Charsets.ISO_8859_1)
                when (subType) {
                    "name" -> if (subSize > 12) {
                        name = String(bytes, sub + 12, subSize - 12, Charsets.UTF_8).trim().uppercase(Locale.US)
                    }
                    "data" -> if (subSize > 16) {
                        value = String(bytes, sub + 16, subSize - 16, Charsets.UTF_8).trim()
                    }
                }
                sub += subSize
            }
            if (!name.isNullOrBlank() && !value.isNullOrBlank()) {
                map[name] = value
            }
            searchFrom = atomEnd
        }
        return tagsFromKeyValueMap(map, "MP4 iTunes ----")
    }

    private fun parseFallbackText(text: String): ReplayGainTags {
        fun findDb(tag: String): Double? = Regex(
            """$tag[^0-9+\-]{0,10}([+-]?\d+(?:\.\d+)?)\s*dB""",
            RegexOption.IGNORE_CASE
        ).find(text)?.groupValues?.get(1)?.toDoubleOrNull()?.coerceIn(-24.0, 12.0)

        fun findPeak(tag: String): Double? = Regex(
            """$tag[^0-9.]{0,10}(\d+(?:\.\d+)?)""",
            RegexOption.IGNORE_CASE
        ).find(text)?.groupValues?.get(1)?.toDoubleOrNull()?.takeIf { it > 0.0 && it <= 4.0 }

        val tg = findDb("REPLAYGAIN_TRACK_GAIN")
        val ag = findDb("REPLAYGAIN_ALBUM_GAIN")
        val tp = findPeak("REPLAYGAIN_TRACK_PEAK")
        val ap = findPeak("REPLAYGAIN_ALBUM_PEAK")
        return if (tg != null || ag != null || tp != null || ap != null) {
            ReplayGainTags(tg, ag, tp, ap, "Tag teks")
        } else {
            ReplayGainTags.EMPTY
        }
    }

    private fun tagsFromKeyValueMap(map: Map<String, String>, source: String): ReplayGainTags {
        if (map.isEmpty()) return ReplayGainTags.EMPTY
        val trackGain = parseDbValue(map["REPLAYGAIN_TRACK_GAIN"])
            ?: parseR128Gain(map["R128_TRACK_GAIN"])
        val albumGain = parseDbValue(map["REPLAYGAIN_ALBUM_GAIN"])
            ?: parseR128Gain(map["R128_ALBUM_GAIN"])
        val trackPeak = parsePeakValue(map["REPLAYGAIN_TRACK_PEAK"])
        val albumPeak = parsePeakValue(map["REPLAYGAIN_ALBUM_PEAK"])
        return if (trackGain != null || albumGain != null || trackPeak != null || albumPeak != null) {
            ReplayGainTags(trackGain, albumGain, trackPeak, albumPeak, source)
        } else {
            ReplayGainTags.EMPTY
        }
    }

    private fun parseDbValue(raw: String?): Double? {
        if (raw.isNullOrBlank()) return null
        val cleaned = raw.replace("dB", "", ignoreCase = true).replace(',', '.').trim()
        return cleaned.toDoubleOrNull()?.takeIf { it.isFinite() }?.coerceIn(-24.0, 12.0)
    }

    private fun parseR128Gain(raw: String?): Double? {
        if (raw.isNullOrBlank()) return null
        val q78 = raw.trim().toIntOrNull() ?: return null
        return ((q78 / 256.0) + R128_TO_RG_OFFSET_DB).coerceIn(-24.0, 12.0)
    }

    private fun parsePeakValue(raw: String?): Double? {
        if (raw.isNullOrBlank()) return null
        return raw.replace(',', '.').trim().toDoubleOrNull()
            ?.takeIf { it.isFinite() && it > 0.0 && it <= 4.0 }
    }

    private fun decodeId3Text(bytes: ByteArray, offset: Int, len: Int, encodingByte: Int): String {
        val charset: Charset = when (encodingByte) {
            1 -> Charsets.UTF_16
            2 -> Charsets.UTF_16BE
            3 -> Charsets.UTF_8
            else -> Charsets.ISO_8859_1
        }
        return runCatching { String(bytes, offset, len, charset) }.getOrDefault("")
    }

    private fun startsWithAscii(bytes: ByteArray, offset: Int, text: String): Boolean {
        if (offset + text.length > bytes.size) return false
        for (i in text.indices) {
            if ((bytes[offset + i].toInt() and 0xFF) != text[i].code) return false
        }
        return true
    }

    private fun indexOfAscii(bytes: ByteArray, text: String, from: Int = 0): Int {
        return indexOfBytes(bytes, text.toByteArray(Charsets.ISO_8859_1), from)
    }

    private fun indexOfBytes(haystack: ByteArray, needle: ByteArray, from: Int = 0): Int {
        if (needle.isEmpty() || haystack.size < needle.size) return -1
        val limit = haystack.size - needle.size
        var i = from.coerceAtLeast(0)
        while (i <= limit) {
            var match = true
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) {
                    match = false
                    break
                }
            }
            if (match) return i
            i++
        }
        return -1
    }

    private fun readLe32(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xFF) or
            ((b[o + 1].toInt() and 0xFF) shl 8) or
            ((b[o + 2].toInt() and 0xFF) shl 16) or
            ((b[o + 3].toInt() and 0xFF) shl 24)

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
}

object ReplayGainSettingsStore {
    private const val KEY_MODE = "replay_gain_mode"
    private const val KEY_PREAMP_TAG = "replay_gain_preamp_tag"
    private const val KEY_PREAMP_UNTAGGED = "replay_gain_preamp_untagged"
    private const val KEY_PREVENT_CLIPPING = "replay_gain_prevent_clipping"

    fun load(context: Context): ReplayGainConfig {
        val p = (context.applicationContext ?: context)
            .getSharedPreferences(ShyntaxFeatureSettingsStore.PREFS, Context.MODE_PRIVATE)
        val legacyEnabled = p.getBoolean("replay_gain", false)
        val mode = ReplayGainMode.fromStorageKey(p.getString(KEY_MODE, null), legacyEnabled)
        return ReplayGainConfig(
            mode = mode,
            preampWithTagDb = p.getFloat(KEY_PREAMP_TAG, 0f),
            preampWithoutTagDb = p.getFloat(KEY_PREAMP_UNTAGGED, -3f),
            preventClipping = p.getBoolean(KEY_PREVENT_CLIPPING, true)
        ).sanitized()
    }

    fun save(context: Context, config: ReplayGainConfig) {
        val safe = config.sanitized()
        (context.applicationContext ?: context)
            .getSharedPreferences(ShyntaxFeatureSettingsStore.PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean("replay_gain", safe.mode != ReplayGainMode.OFF)
            .putString(KEY_MODE, safe.mode.storageKey)
            .putFloat(KEY_PREAMP_TAG, safe.preampWithTagDb)
            .putFloat(KEY_PREAMP_UNTAGGED, safe.preampWithoutTagDb)
            .putBoolean(KEY_PREVENT_CLIPPING, safe.preventClipping)
            .apply()
    }
}
