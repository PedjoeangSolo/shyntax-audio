package com.shyntax.audio

import java.io.File

/**
 * Virtual track entry extracted from a `.cue` sheet paired with a backing lossless image
 * (`.flac`, `.wav`, `.ape`, `.wv`, `.aiff`). Played via Media3 `ClippingConfiguration`.
 */
data class CueTrackEntry(
    val trackNumber: Int,
    val title: String,
    val artist: String,
    val album: String,
    val genre: String,
    val year: String,
    val backingFileName: String,
    val clipStartMs: Long,
    val clipEndMs: Long // 0L means end of backing audio file
) {
    val estimatedDurationMs: Long
        get() = if (clipEndMs > clipStartMs) clipEndMs - clipStartMs else 0L
}

data class ParsedCueSheet(
    val albumTitle: String,
    val albumPerformer: String,
    val genre: String,
    val year: String,
    val tracks: List<CueTrackEntry>
)

/**
 * Pure-JVM CUE Sheet parser (`PERFORMER`, `TITLE`, `FILE`, `TRACK nn AUDIO`,
 * `INDEX 01 mm:ss:ff`, `REM GENRE`, `REM DATE`).
 *
 * Uses exact Red Book CD-DA timing: 75 frames per second (`1 frame = 1000 / 75 ms`).
 */
object CueSheetParser {
    const val MAX_CUE_CHARS = 512_000

    private data class MutableTrack(
        val number: Int,
        var title: String = "",
        var performer: String = "",
        var fileName: String = "",
        var index01Ms: Long? = null,
        var index00Ms: Long? = null
    )

    fun parse(rawText: String?): ParsedCueSheet? {
        if (rawText.isNullOrBlank() || rawText.length > MAX_CUE_CHARS) return null
        val text = rawText.removePrefix("\uFEFF")

        var albumTitle = ""
        var albumPerformer = ""
        var genre = ""
        var year = ""
        var currentFile = ""
        val tracks = mutableListOf<MutableTrack>()
        var currentTrack: MutableTrack? = null

        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            val upper = line.uppercase()

            when {
                upper.startsWith("REM ") -> {
                    val rest = line.substring(4).trim()
                    val restUpper = rest.uppercase()
                    if (restUpper.startsWith("GENRE ")) {
                        genre = unquote(rest.substring(6).trim())
                    } else if (restUpper.startsWith("DATE ")) {
                        year = unquote(rest.substring(5).trim())
                    }
                }
                upper.startsWith("FILE ") -> {
                    val extracted = parseFileDirective(line.substring(5).trim())
                    if (extracted.isNotBlank()) currentFile = extracted
                }
                upper.startsWith("TRACK ") -> {
                    val parts = line.split(Regex("\\s+"))
                    if (parts.size >= 3 && parts[2].equals("AUDIO", ignoreCase = true)) {
                        val num = parts[1].toIntOrNull() ?: (tracks.size + 1)
                        val t = MutableTrack(number = num, fileName = currentFile)
                        tracks.add(t)
                        currentTrack = t
                    } else {
                        currentTrack = null
                    }
                }
                upper.startsWith("TITLE ") -> {
                    val value = unquote(line.substring(6).trim())
                    if (currentTrack != null) {
                        currentTrack.title = value
                    } else {
                        albumTitle = value
                    }
                }
                upper.startsWith("PERFORMER ") -> {
                    val value = unquote(line.substring(10).trim())
                    if (currentTrack != null) {
                        currentTrack.performer = value
                    } else {
                        albumPerformer = value
                    }
                }
                upper.startsWith("INDEX ") && currentTrack != null -> {
                    val parts = line.split(Regex("\\s+"))
                    if (parts.size >= 3) {
                        val idxCode = parts[1].toIntOrNull()
                        val ms = parseTimestampMs(parts[2])
                        if (ms != null) {
                            when (idxCode) {
                                1 -> currentTrack.index01Ms = ms
                                0 -> currentTrack.index00Ms = ms
                            }
                        }
                    }
                }
            }
        }

        val valid = tracks.filter { (it.index01Ms ?: it.index00Ms) != null && it.fileName.isNotBlank() }
        if (valid.isEmpty()) return null

        val result = valid.mapIndexed { idx, cur ->
            val startMs = (cur.index01Ms ?: cur.index00Ms ?: 0L).coerceAtLeast(0L)
            val next = valid.getOrNull(idx + 1)
            val endMs = if (next != null && next.fileName.equals(cur.fileName, ignoreCase = true)) {
                val boundary = next.index00Ms ?: next.index01Ms ?: 0L
                if (boundary > startMs) boundary else (next.index01Ms ?: 0L).takeIf { it > startMs } ?: 0L
            } else {
                0L
            }
            CueTrackEntry(
                trackNumber = cur.number,
                title = cur.title.ifBlank { "Track ${cur.number.toString().padStart(2, '0')}" },
                artist = cur.performer.ifBlank { albumPerformer }.ifBlank { "Artis Tidak Dikenal" },
                album = albumTitle.ifBlank { cur.fileName.substringBeforeLast('.') },
                genre = genre,
                year = year,
                backingFileName = cur.fileName,
                clipStartMs = startMs,
                clipEndMs = endMs
            )
        }

        return ParsedCueSheet(
            albumTitle = albumTitle,
            albumPerformer = albumPerformer,
            genre = genre,
            year = year,
            tracks = result
        )
    }

    /**
     * Parses CD-DA CUE timestamp `MM:SS:FF` (75 frames per second) into milliseconds.
     */
    fun parseTimestampMs(raw: String): Long? {
        val parts = raw.trim().split(':')
        if (parts.size != 3) return null
        val mins = parts[0].toLongOrNull() ?: return null
        val secs = parts[1].toLongOrNull() ?: return null
        val frames = parts[2].toLongOrNull() ?: return null
        if (mins < 0 || secs !in 0..59 || frames !in 0..74) return null
        return (mins * 60L + secs) * 1_000L + (frames * 1_000L + 37L) / 75L
    }

    /**
     * Resolves a CUE `FILE "..."` target inside [directory], handling case differences
     * and common re-encoding swaps (e.g. CUE references `.wav` while folder holds `.flac`).
     */
    fun resolveBackingAudioFile(directory: File, cueFileName: String): File? {
        if (!directory.isDirectory) return null
        val baseName = cueFileName.substringAfterLast('/').substringAfterLast('\\').trim()
        val exact = File(directory, baseName)
        if (exact.isFile) return exact

        val files = directory.listFiles() ?: return null
        files.firstOrNull { it.isFile && it.name.equals(baseName, ignoreCase = true) }?.let { return it }

        val stem = baseName.substringBeforeLast('.')
        val preferredExts = listOf("flac", "wav", "wv", "ape", "alac", "m4a", "aiff", "aif", "dsf", "dff", "mp3", "opus")
        for (ext in preferredExts) {
            files.firstOrNull {
                it.isFile && it.name.substringBeforeLast('.').equals(stem, ignoreCase = true) &&
                    it.extension.equals(ext, ignoreCase = true)
            }?.let { return it }
        }
        return null
    }

    private fun parseFileDirective(raw: String): String {
        if (raw.startsWith("\"")) {
            val endQuote = raw.indexOf('"', startIndex = 1)
            if (endQuote > 1) return raw.substring(1, endQuote).trim()
        }
        return raw.substringBeforeLast(' ').trim().removeSurrounding("\"")
    }

    private fun unquote(s: String): String =
        if (s.length >= 2 && s.startsWith("\"") && s.endsWith("\"")) s.substring(1, s.length - 1) else s
}
