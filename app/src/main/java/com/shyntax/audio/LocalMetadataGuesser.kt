package com.shyntax.audio

/**
 * Best-effort local metadata guess derived purely from file name and parent/grandparent
 * folder names. Always tagged as [MetadataSource.LOCAL_GUESS] so guesses never masquerade
 * as real embedded tags.
 */
data class LocalMetadataGuess(
    val title: String? = null,
    val artist: String? = null,
    val album: String? = null,
    val trackNumber: String? = null
) {
    val source: MetadataSource get() = MetadataSource.LOCAL_GUESS
}

/**
 * Pure JVM parser for audio file names and folder hierarchies:
 * - Strips known audio file extensions (preserving dots inside titles like "2.5" or "Mr. Brightside")
 * - Strips leading track numbers ("09.", "09 -", "09_", "09)", "1-09.") without damaging
 *   legitimate numeric/decimal titles ("1979", "505", "21 Guns", "2.5 Minutes", "3.14159")
 * - Parses "Artist - Title" patterns on spaced dashes without splitting hyphenated words
 * - Cleans underscores and repeated whitespace
 * - Extracts candidate album (parent folder) and artist (grandparent folder), rejecting
 *   generic/storage directory names ("Music", "Download", "Songs", etc.)
 */
object LocalMetadataGuesser {

    private val AUDIO_EXTENSIONS = setOf(
        "wav", "wave", "mp3", "flac", "m4a", "aac", "ogg", "oga", "opus",
        "wma", "aif", "aiff", "aifc", "alac", "ape", "wv", "dsf", "dff",
        "mp4", "mka", "webm"
    )

    private val GENERIC_FOLDER_NAMES = setOf(
        "music", "musik", "download", "downloads", "unduhan", "songs", "song",
        "lagu", "audio", "audios", "tracks", "track", "mp3", "mp3s", "flac",
        "wav", "wave", "lossless", "hires", "hi-res", "hi res", "sound", "sounds",
        "media", "files", "file", "folder", "new folder", "misc", "other", "others",
        "unknown", "unknown artist", "unknown album", "tidak diketahui",
        "artis tidak diketahui", "album tidak diketahui", "various",
        "various artists", "va", "compilations", "compilation", "playlists",
        "playlist", "favorites", "favourites", "favorit", "albums", "album",
        "artists", "artist", "library", "pustaka", "collection", "koleksi",
        "my music", "bluetooth", "telegram", "whatsapp", "whatsapp audio",
        "recordings", "record", "voice", "podcasts", "podcast", "ringtones",
        "notifications", "alarms", "dcim", "documents", "document", "temp", "tmp",
        "cache", "shared", "public", "sd", "sdcard", "external_sd", "internal",
        "internal storage", "storage", "emulated", "0", "1", "mnt", "tree",
        "primary", "phone", "root", "user", "home"
    )

    private val DISC_FOLDER_REGEX = Regex("^(?:cd|disc|disk)\\s*\\d{1,2}$", RegexOption.IGNORE_CASE)

    // Leading disc-track prefix such as "1-09. Title", "01-09 - Title", "2-03_Title", "1-09) Title"
    private val DISC_TRACK_PREFIX_REGEX = Regex(
        """^(\d{1,2})-(\d{1,3})(?:\.[\s_]+|\s*[-–—]\s+|_+|\)\s*)(.+)$"""
    )

    // Leading 1..3 digit track prefix followed by explicit separator:
    // - "." followed by whitespace/underscore OR a non-digit letter (never matches "2.5" or "3.14")
    // - " - " / " – " / " — " (spaced dash; avoids splitting hyphenated tokens like "10-20")
    // - "_" (e.g. "09_A_Little_Piece")
    // - ")" followed by optional whitespace (e.g. "09) Title")
    private val TRACK_DOT_SPACE_REGEX = Regex("""^(\d{1,3})\.[\s_]+(.+)$""")
    private val TRACK_DOT_LETTER_REGEX = Regex("""^(\d{1,3})\.([^\d.\s_].*)$""")
    private val TRACK_DASH_REGEX = Regex("""^(\d{1,3})\s*[-–—]\s+(.+)$""")
    private val TRACK_UNDERSCORE_REGEX = Regex("""^(\d{1,3})_+(.+)$""")
    private val TRACK_PAREN_REGEX = Regex("""^(\d{1,3})\)\s*(.+)$""")

    private val SPACED_DASH_REGEX = Regex("""\s+[-–—]\s+""")
    private val FOUR_DIGIT_YEAR_REGEX = Regex("""^(?:19|20)\d{2}$""")
    private val SAF_VOLUME_PREFIX_REGEX = Regex("""^[A-Za-z0-9_-]+:""")

    fun guess(fileName: String?, folderPath: String? = null): LocalMetadataGuess {
        val parsedFile = parseFileName(fileName)
        val (folderAlbum, folderArtist) = parseFolderPath(folderPath)
        return LocalMetadataGuess(
            title = parsedFile.title,
            artist = parsedFile.artist ?: folderArtist,
            album = folderAlbum,
            trackNumber = parsedFile.trackNumber
        )
    }

    /**
     * Cleans a raw display title or file name into a search-friendly clean title
     * (strips extension, leading track numbers, and underscores) while keeping
     * legitimate titles containing numbers or dots intact.
     */
    fun cleanTitle(rawName: String?): String? = parseFileName(rawName).title

    internal fun parseFileName(rawName: String?): LocalMetadataGuess {
        if (rawName.isNullOrBlank()) return LocalMetadataGuess()

        // Isolate base name if a path was passed accidentally.
        val baseOnly = rawName.trim()
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .trim()
        if (baseOnly.isBlank()) return LocalMetadataGuess()

        val withoutExt = stripAudioExtension(baseOnly).trim()
        if (withoutExt.isBlank()) return LocalMetadataGuess()

        val (trackNumber, withoutTrackRaw) = stripLeadingTrackNumber(withoutExt)
        val cleaned = normalizeUnderscoresAndSpaces(withoutTrackRaw)
        if (cleaned.isBlank()) {
            val fallback = normalizeUnderscoresAndSpaces(withoutExt)
            return LocalMetadataGuess(
                title = fallback.takeIf { it.isNotBlank() && hasAlphanumeric(it) },
                trackNumber = null
            )
        }

        // Parse "Artist - Title" only on spaced dashes so hyphenated words stay intact.
        val parts = SPACED_DASH_REGEX.split(cleaned)
            .map { it.trim() }
            .filter { it.isNotBlank() }

        if (parts.size >= 2) {
            val candidateArtist = parts[0]
            val candidateTitle = parts.drop(1).joinToString(" - ")
            val artistLooksValid = hasAlphanumeric(candidateArtist) &&
                !FOUR_DIGIT_YEAR_REGEX.matches(candidateArtist) &&
                !candidateArtist.all { it.isDigit() }
            val titleLooksValid = hasAlphanumeric(candidateTitle)
            if (artistLooksValid && titleLooksValid) {
                return LocalMetadataGuess(
                    title = candidateTitle,
                    artist = candidateArtist,
                    trackNumber = trackNumber
                )
            }
        }

        return LocalMetadataGuess(
            title = cleaned.takeIf { hasAlphanumeric(it) },
            artist = null,
            trackNumber = trackNumber
        )
    }

    /**
     * Extracts `(albumCandidate, artistCandidate)` from [folderPath]:
     * - Parent folder = album candidate
     * - Grandparent folder = artist candidate
     * - Generic/storage directory names are rejected.
     * - Disc-only leaf folders ("CD 1", "Disc 2") are stepped over cleanly.
     */
    internal fun parseFolderPath(folderPath: String?): Pair<String?, String?> {
        if (folderPath.isNullOrBlank()) return null to null

        val normalized = folderPath.trim()
            .replace('\\', '/')
            .replace(SAF_VOLUME_PREFIX_REGEX, "")
            .trim('/')
        if (normalized.isBlank()) return null to null

        val rawSegments = normalized.split('/')
            .map { normalizeUnderscoresAndSpaces(it) }
            .filter { it.isNotBlank() }
        if (rawSegments.isEmpty()) return null to null

        // Step up past a disc-only folder such as "CD 1" or "Disc 2".
        val effectiveSegments = if (rawSegments.size >= 2 && DISC_FOLDER_REGEX.matches(rawSegments.last())) {
            rawSegments.dropLast(1)
        } else {
            rawSegments
        }
        if (effectiveSegments.isEmpty()) return null to null

        val parent = effectiveSegments.last()
        val albumCandidate = parent.takeUnless { isGenericFolderName(it) }

        val grandparent = effectiveSegments.getOrNull(effectiveSegments.size - 2)
        val artistCandidate = if (albumCandidate != null && grandparent != null) {
            grandparent.takeUnless { isGenericFolderName(it) }
        } else {
            null
        }

        return albumCandidate to artistCandidate
    }

    internal fun isGenericFolderName(name: String): Boolean {
        val cleaned = name.trim().lowercase()
        if (cleaned.isBlank()) return true
        if (cleaned in GENERIC_FOLDER_NAMES) return true
        if (DISC_FOLDER_REGEX.matches(cleaned)) return true
        // Reject pure numeric storage IDs or single-character folder names
        if (cleaned.length <= 1) return true
        if (cleaned.all { it.isDigit() }) return true
        // Reject Android external SD volume IDs like "1234-5678"
        if (Regex("^[0-9a-f]{4}-[0-9a-f]{4}$").matches(cleaned)) return true
        return false
    }

    private fun stripAudioExtension(name: String): String {
        val dot = name.lastIndexOf('.')
        if (dot <= 0 || dot >= name.lastIndex) return name
        val ext = name.substring(dot + 1).lowercase()
        return if (ext in AUDIO_EXTENSIONS) name.substring(0, dot) else name
    }

    private fun stripLeadingTrackNumber(input: String): Pair<String?, String> {
        fun tryMatch(regex: Regex, trackGroup: Int, restGroup: Int): Pair<String, String>? {
            val match = regex.matchEntire(input) ?: return null
            val trackNum = match.groupValues[trackGroup]
            val rest = match.groupValues[restGroup].trim()
            if (rest.isBlank() || !hasAlphanumeric(rest)) return null
            return trackNum to rest
        }

        tryMatch(DISC_TRACK_PREFIX_REGEX, trackGroup = 2, restGroup = 3)?.let { return it }
        tryMatch(TRACK_DOT_SPACE_REGEX, trackGroup = 1, restGroup = 2)?.let { return it }
        tryMatch(TRACK_DOT_LETTER_REGEX, trackGroup = 1, restGroup = 2)?.let { return it }
        tryMatch(TRACK_DASH_REGEX, trackGroup = 1, restGroup = 2)?.let { return it }
        tryMatch(TRACK_UNDERSCORE_REGEX, trackGroup = 1, restGroup = 2)?.let { return it }
        tryMatch(TRACK_PAREN_REGEX, trackGroup = 1, restGroup = 2)?.let { return it }

        return null to input
    }

    private fun normalizeUnderscoresAndSpaces(text: String): String =
        text.replace('_', ' ')
            .replace(Regex("""\s+"""), " ")
            .trim()

    private fun hasAlphanumeric(text: String): Boolean =
        text.any { it.isLetterOrDigit() }
}
