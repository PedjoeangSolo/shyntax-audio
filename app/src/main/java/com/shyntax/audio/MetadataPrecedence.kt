package com.shyntax.audio

/**
 * Origin of a track metadata field, ordered by strict precedence:
 * MANUAL (4) > EMBEDDED_TAG (3) > ONLINE_MUSICBRAINZ (2) > LOCAL_GUESS (1) > NONE (0).
 */
enum class MetadataSource(val rank: Int, val label: String) {
    NONE(0, "Tidak diketahui"),
    LOCAL_GUESS(1, "Tebakan lokal"),
    ONLINE_MUSICBRAINZ(2, "MusicBrainz (online)"),
    EMBEDDED_TAG(3, "Tag berkas"),
    MANUAL(4, "Edit manual");

    companion object {
        fun fromWire(raw: String?): MetadataSource {
            if (raw.isNullOrBlank()) return NONE
            return entries.firstOrNull { it.name.equals(raw.trim(), ignoreCase = true) } ?: NONE
        }
    }
}

/**
 * Persisted result of online lookup so tracks (including not-found results) are not
 * queried repeatedly on every app launch.
 *
 * Only *definitive* answers are persisted here. A busy server (503/429), a missing
 * connection, or a timeout never lands in this enum: the track keeps its previous
 * status so a later launch, playback, or manual retry can try again.
 * [FOUND_NO_COVER] is the one definitive cover answer (Cover Art Archive answered
 * 404, or the matched release has no MBID to ask about) — without it, every launch
 * would re-ask the archive about the same coverless release forever.
 */
enum class OnlineLookupStatus(val label: String) {
    NONE("Belum dicari"),
    FOUND("Ditemukan (MusicBrainz)"),
    FOUND_NO_COVER("Ditemukan, sampul tidak ada"),
    NOT_FOUND("Tidak ditemukan");

    companion object {
        fun fromWire(raw: String?): OnlineLookupStatus {
            if (raw.isNullOrBlank()) return NONE
            return entries.firstOrNull { it.name.equals(raw.trim(), ignoreCase = true) } ?: NONE
        }
    }
}

data class MetadataFieldValue(
    val value: String,
    val source: MetadataSource
)

/**
 * Pure JVM resolver enforcing strict metadata precedence:
 * **Edit manual > Tag asli berkas > Online (MusicBrainz) > Tebakan lokal > Tidak diketahui**.
 */
object MetadataPrecedence {
    const val UNKNOWN_ARTIST = "Artis tidak diketahui"
    const val UNKNOWN_ALBUM = "Album tidak diketahui"
    const val DEFAULT_TITLE = "Audio"

    fun isPlaceholderTitle(value: String?): Boolean =
        value.isNullOrBlank() || value.trim().equals(DEFAULT_TITLE, ignoreCase = true)

    fun isPlaceholderArtist(value: String?): Boolean =
        value.isNullOrBlank() || value.trim().equals(UNKNOWN_ARTIST, ignoreCase = true)

    fun isPlaceholderAlbum(value: String?): Boolean =
        value.isNullOrBlank() || value.trim().equals(UNKNOWN_ALBUM, ignoreCase = true)

    /**
     * Resolves [existing] vs [incoming] according to strict rank precedence.
     *
     * - Placeholder or NONE values never displace a valid non-placeholder value.
     * - Higher rank always wins (MANUAL > EMBEDDED_TAG > ONLINE_MUSICBRAINZ > LOCAL_GUESS).
     * - On equal rank, [incoming] wins (allowing updated file tags or newer manual edits).
     */
    fun pick(
        existing: MetadataFieldValue,
        incoming: MetadataFieldValue,
        isPlaceholder: (String?) -> Boolean
    ): MetadataFieldValue {
        val existingValid = !isPlaceholder(existing.value) && existing.source != MetadataSource.NONE
        val incomingValid = !isPlaceholder(incoming.value) && incoming.source != MetadataSource.NONE
        if (!existingValid && !incomingValid) {
            return if (incoming.value.isNotBlank()) incoming else existing
        }
        if (!existingValid) return incoming
        if (!incomingValid) return existing
        return if (incoming.source.rank >= existing.source.rank) incoming else existing
    }

    /**
     * Merges a newly scanned/read [fresh] track with a previously cached [existing] track
     * (matched by URI), preserving manual edits over everything, embedded tags over online
     * and local guesses, and cached online enrichments over local guesses during rescans.
     */
    fun mergeTrack(existing: CachedTrack, fresh: CachedTrack): CachedTrack {
        val mergedTitle = pick(
            existing = MetadataFieldValue(existing.title, existing.titleSource),
            incoming = MetadataFieldValue(fresh.title, fresh.titleSource),
            isPlaceholder = ::isPlaceholderTitle
        )
        val mergedArtist = pick(
            existing = MetadataFieldValue(existing.artist, existing.artistSource),
            incoming = MetadataFieldValue(fresh.artist, fresh.artistSource),
            isPlaceholder = ::isPlaceholderArtist
        )
        val mergedAlbum = pick(
            existing = MetadataFieldValue(existing.album, existing.albumSource),
            incoming = MetadataFieldValue(fresh.album, fresh.albumSource),
            isPlaceholder = ::isPlaceholderAlbum
        )
        val mergedArtworkSource = if (fresh.artworkSource.rank >= existing.artworkSource.rank) {
            fresh.artworkSource
        } else {
            existing.artworkSource
        }
        val mergedOnlineStatus = when {
            fresh.onlineLookupStatus != OnlineLookupStatus.NONE -> fresh.onlineLookupStatus
            else -> existing.onlineLookupStatus
        }
        val mergedReleaseMbid = fresh.onlineReleaseMbid.ifBlank { existing.onlineReleaseMbid }

        return fresh.copy(
            title = mergedTitle.value.ifBlank { DEFAULT_TITLE },
            artist = mergedArtist.value.ifBlank { UNKNOWN_ARTIST },
            album = mergedAlbum.value.ifBlank { UNKNOWN_ALBUM },
            durationMs = if (fresh.durationMs > 0L) fresh.durationMs else existing.durationMs,
            isFavorite = existing.isFavorite || fresh.isFavorite,
            folderPath = fresh.folderPath.ifBlank { existing.folderPath },
            folderName = fresh.folderName.ifBlank { existing.folderName },
            genre = fresh.genre.ifBlank { existing.genre },
            year = fresh.year.ifBlank { existing.year },
            composer = fresh.composer.ifBlank { existing.composer },
            albumArtist = fresh.albumArtist.ifBlank { existing.albumArtist },
            titleSource = mergedTitle.source,
            artistSource = mergedArtist.source,
            albumSource = mergedAlbum.source,
            artworkSource = mergedArtworkSource,
            onlineLookupStatus = mergedOnlineStatus,
            onlineReleaseMbid = mergedReleaseMbid
        )
    }

    /**
     * Applies an online MusicBrainz enrichment to [track], strictly refusing to overwrite
     * any [MetadataSource.MANUAL] or [MetadataSource.EMBEDDED_TAG] field.
     */
    fun applyOnlineResult(
        track: CachedTrack,
        match: MusicBrainzMatch?,
        hasOnlineArtwork: Boolean
    ): CachedTrack {
        if (match == null) {
            return track.copy(onlineLookupStatus = OnlineLookupStatus.NOT_FOUND)
        }
        val nextTitle = pick(
            existing = MetadataFieldValue(track.title, track.titleSource),
            incoming = MetadataFieldValue(match.title, MetadataSource.ONLINE_MUSICBRAINZ),
            isPlaceholder = ::isPlaceholderTitle
        )
        val nextArtist = pick(
            existing = MetadataFieldValue(track.artist, track.artistSource),
            incoming = MetadataFieldValue(match.artist, MetadataSource.ONLINE_MUSICBRAINZ),
            isPlaceholder = ::isPlaceholderArtist
        )
        val nextAlbum = if (!match.album.isNullOrBlank()) {
            pick(
                existing = MetadataFieldValue(track.album, track.albumSource),
                incoming = MetadataFieldValue(match.album, MetadataSource.ONLINE_MUSICBRAINZ),
                isPlaceholder = ::isPlaceholderAlbum
            )
        } else {
            MetadataFieldValue(track.album, track.albumSource)
        }
        val nextArtworkSource = if (hasOnlineArtwork &&
            MetadataSource.ONLINE_MUSICBRAINZ.rank >= track.artworkSource.rank
        ) {
            MetadataSource.ONLINE_MUSICBRAINZ
        } else {
            track.artworkSource
        }
        val nextYear = track.year.ifBlank { match.year.orEmpty() }
        return track.copy(
            title = nextTitle.value,
            artist = nextArtist.value,
            album = nextAlbum.value,
            year = nextYear,
            titleSource = nextTitle.source,
            artistSource = nextArtist.source,
            albumSource = nextAlbum.source,
            artworkSource = nextArtworkSource,
            onlineLookupStatus = OnlineLookupStatus.FOUND,
            onlineReleaseMbid = match.releaseMbid.orEmpty()
        )
    }

    /**
     * Applies manual user edits to [track]. Non-blank edited values are marked
     * [MetadataSource.MANUAL] and override every other source.
     */
    fun applyManualEdit(
        track: CachedTrack,
        title: String,
        artist: String,
        album: String
    ): CachedTrack {
        val cleanTitle = title.trim()
        val cleanArtist = artist.trim()
        val cleanAlbum = album.trim()

        val nextTitle = if (cleanTitle.isNotBlank()) cleanTitle else track.title
        val nextTitleSource = if (cleanTitle.isNotBlank()) MetadataSource.MANUAL else track.titleSource

        val nextArtist = if (cleanArtist.isNotBlank() && !isPlaceholderArtist(cleanArtist)) {
            cleanArtist
        } else if (cleanArtist.isBlank()) {
            UNKNOWN_ARTIST
        } else {
            track.artist
        }
        val nextArtistSource = if (cleanArtist.isNotBlank() && !isPlaceholderArtist(cleanArtist)) {
            MetadataSource.MANUAL
        } else if (cleanArtist.isBlank()) {
            MetadataSource.NONE
        } else {
            track.artistSource
        }

        val nextAlbum = if (cleanAlbum.isNotBlank() && !isPlaceholderAlbum(cleanAlbum)) {
            cleanAlbum
        } else if (cleanAlbum.isBlank()) {
            UNKNOWN_ALBUM
        } else {
            track.album
        }
        val nextAlbumSource = if (cleanAlbum.isNotBlank() && !isPlaceholderAlbum(cleanAlbum)) {
            MetadataSource.MANUAL
        } else if (cleanAlbum.isBlank()) {
            MetadataSource.NONE
        } else {
            track.albumSource
        }

        return track.copy(
            title = nextTitle,
            artist = nextArtist,
            album = nextAlbum,
            titleSource = nextTitleSource,
            artistSource = nextArtistSource,
            albumSource = nextAlbumSource
        )
    }

    /**
     * Human-readable summary of a track's metadata sources for diagnostics / track details
     * so local guesses or online lookups never masquerade as embedded file tags.
     */
    fun summarizeSources(
        titleSource: MetadataSource,
        artistSource: MetadataSource,
        albumSource: MetadataSource
    ): String {
        val active = listOf(titleSource, artistSource, albumSource)
            .filter { it != MetadataSource.NONE }
            .distinct()
        if (active.isEmpty()) return MetadataSource.NONE.label
        if (active.size == 1) return active.single().label
        return active.sortedByDescending { it.rank }.joinToString(" + ") { it.label }
    }
}
