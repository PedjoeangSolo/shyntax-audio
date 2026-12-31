package com.shyntax.audio

import android.content.Context
import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.UnstableApi
import com.google.common.collect.ImmutableList
import org.json.JSONArray
import java.util.Locale

/**
 * Pure, testable Media3 `MediaLibraryService` browse tree for **Android Auto**,
 * **Wear OS**, and **Bluetooth AVRCP 1.6** head units.
 *
 * Hierarchy:
 * - `shyntax:root`
 *   - `shyntax:all_tracks` (Semua Lagu)
 *   - `shyntax:favorites` (Favorit)
 *   - `shyntax:hires` (Hi-Res / Lossless)
 *   - `shyntax:albums` -> `shyntax:album:<albumName>`
 *   - `shyntax:artists` -> `shyntax:artist:<artistName>`
 *   - `shyntax:playlists` -> `shyntax:playlist:<playlistName>`
 */
@UnstableApi
object ShyntaxMediaLibraryTree {
    const val ROOT_ID = "shyntax:root"
    const val ALL_TRACKS_ID = "shyntax:all_tracks"
    const val FAVORITES_ID = "shyntax:favorites"
    const val HIRES_ID = "shyntax:hires"
    const val ALBUMS_ID = "shyntax:albums"
    const val ARTISTS_ID = "shyntax:artists"
    const val PLAYLISTS_ID = "shyntax:playlists"
    const val ALBUM_PREFIX = "shyntax:album:"
    const val ARTIST_PREFIX = "shyntax:artist:"
    const val PLAYLIST_PREFIX = "shyntax:playlist:"
    const val TRACK_PREFIX = "shyntax:track:"

    data class SavedPlaylistEntry(val name: String, val uris: List<String>)

    fun rootItem(): MediaItem = browsableItem(
        id = ROOT_ID,
        title = "SHYNTAX AUDIO",
        mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_MIXED
    )

    fun loadTracks(context: Context): List<CachedTrack> {
        val loaded = when (val r = LibraryCacheStore.read(context)) {
            is LibraryCacheReadResult.Loaded -> r.tracks
            else -> emptyList()
        }
        val excluded = FolderBlacklistStore.loadExcluded(context)
        if (excluded.isEmpty()) return loaded
        return loaded.filterNot { FolderBlacklistStore.isPathExcluded(it.folderPath.ifBlank { it.folderName }, excluded) }
    }

    fun loadFavoriteUris(context: Context): Set<String> {
        return (context.applicationContext ?: context)
            .getSharedPreferences("shyntax_library", Context.MODE_PRIVATE)
            .getStringSet("favorites", emptySet())
            .orEmpty()
    }

    fun loadPlaylists(context: Context): List<SavedPlaylistEntry> {
        val raw = (context.applicationContext ?: context)
            .getSharedPreferences("shyntax_playlists", Context.MODE_PRIVATE)
            .getString("data", null)
            ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val name = obj.optString("name", "").trim()
                    val urisArr = obj.optJSONArray("uris") ?: continue
                    if (name.isEmpty()) continue
                    val uris = buildList {
                        for (j in 0 until urisArr.length()) {
                            val u = urisArr.optString(j, "").trim()
                            if (u.isNotEmpty()) add(u)
                        }
                    }
                    add(SavedPlaylistEntry(name, uris))
                }
            }
        }.getOrDefault(emptyList())
    }

    fun getChildren(
        parentId: String,
        tracks: List<CachedTrack>,
        favoriteUris: Set<String>,
        playlists: List<SavedPlaylistEntry>,
        page: Int = 0,
        pageSize: Int = 200
    ): ImmutableList<MediaItem> {
        val allItems: List<MediaItem> = when {
            parentId == ROOT_ID -> listOf(
                browsableItem(ALL_TRACKS_ID, "Semua Lagu (${tracks.size})", MediaMetadata.MEDIA_TYPE_FOLDER_MIXED),
                browsableItem(FAVORITES_ID, "Favorit", MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS),
                browsableItem(HIRES_ID, "Hi-Res / Lossless", MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS),
                browsableItem(ALBUMS_ID, "Album", MediaMetadata.MEDIA_TYPE_FOLDER_ALBUMS),
                browsableItem(ARTISTS_ID, "Artis", MediaMetadata.MEDIA_TYPE_FOLDER_ARTISTS),
                browsableItem(PLAYLISTS_ID, "Playlist", MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS)
            )
            parentId == ALL_TRACKS_ID -> tracks.map(::playableItem)
            parentId == FAVORITES_ID -> tracks.filter { it.isFavorite || it.uri in favoriteUris }.map(::playableItem)
            parentId == HIRES_ID -> tracks.filter { SmartPlaylistEngine.isHiResOrLosslessCached(it) }.map(::playableItem)
            parentId == ALBUMS_ID -> tracks.groupBy { it.album.ifBlank { MetadataPrecedence.UNKNOWN_ALBUM } }
                .entries.sortedBy { it.key.lowercase(Locale.US) }
                .map { (album, list) ->
                    browsableItem(
                        id = "$ALBUM_PREFIX$album",
                        title = album,
                        subtitle = "${list.firstOrNull()?.artist ?: ""} • ${list.size} lagu",
                        mediaType = MediaMetadata.MEDIA_TYPE_ALBUM
                    )
                }
            parentId == ARTISTS_ID -> tracks.groupBy { it.artist.ifBlank { MetadataPrecedence.UNKNOWN_ARTIST } }
                .entries.sortedBy { it.key.lowercase(Locale.US) }
                .map { (artist, list) ->
                    browsableItem(
                        id = "$ARTIST_PREFIX$artist",
                        title = artist,
                        subtitle = "${list.size} lagu",
                        mediaType = MediaMetadata.MEDIA_TYPE_ARTIST
                    )
                }
            parentId == PLAYLISTS_ID -> playlists.map { pl ->
                browsableItem(
                    id = "$PLAYLIST_PREFIX${pl.name}",
                    title = pl.name,
                    subtitle = "${pl.uris.size} lagu",
                    mediaType = MediaMetadata.MEDIA_TYPE_PLAYLIST
                )
            }
            parentId.startsWith(ALBUM_PREFIX) -> {
                val target = parentId.removePrefix(ALBUM_PREFIX)
                tracks.filter { it.album.ifBlank { MetadataPrecedence.UNKNOWN_ALBUM } == target }.map(::playableItem)
            }
            parentId.startsWith(ARTIST_PREFIX) -> {
                val target = parentId.removePrefix(ARTIST_PREFIX)
                tracks.filter { it.artist.ifBlank { MetadataPrecedence.UNKNOWN_ARTIST } == target }.map(::playableItem)
            }
            parentId.startsWith(PLAYLIST_PREFIX) -> {
                val target = parentId.removePrefix(PLAYLIST_PREFIX)
                val byUri = tracks.associateBy { it.uri }
                val pl = playlists.firstOrNull { it.name == target }
                pl?.uris?.mapNotNull { byUri[it]?.let(::playableItem) }.orEmpty()
            }
            else -> emptyList()
        }

        val safePage = page.coerceAtLeast(0)
        val safePageSize = pageSize.coerceAtLeast(1)
        val from = (safePage * safePageSize).coerceAtMost(allItems.size)
        val to = (from + safePageSize).coerceAtMost(allItems.size)
        return ImmutableList.copyOf(allItems.subList(from, to))
    }

    fun getItem(mediaId: String, tracks: List<CachedTrack>): MediaItem? {
        if (mediaId == ROOT_ID) return rootItem()
        if (mediaId.startsWith(TRACK_PREFIX)) {
            val uri = mediaId.removePrefix(TRACK_PREFIX)
            return tracks.firstOrNull { it.uri == uri }?.let(::playableItem)
        }
        return tracks.firstOrNull { it.uri == mediaId }?.let(::playableItem)
    }

    fun search(query: String, tracks: List<CachedTrack>, page: Int = 0, pageSize: Int = 50): ImmutableList<MediaItem> {
        val q = query.trim().lowercase(Locale.US)
        if (q.isEmpty()) return ImmutableList.of()
        val matched = tracks.filter {
            it.title.lowercase(Locale.US).contains(q) ||
                it.artist.lowercase(Locale.US).contains(q) ||
                it.album.lowercase(Locale.US).contains(q)
        }.map(::playableItem)
        val from = (page.coerceAtLeast(0) * pageSize.coerceAtLeast(1)).coerceAtMost(matched.size)
        val to = (from + pageSize.coerceAtLeast(1)).coerceAtMost(matched.size)
        return ImmutableList.copyOf(matched.subList(from, to))
    }

    fun resolvePlayableItems(requested: List<MediaItem>, tracks: List<CachedTrack>): List<MediaItem> {
        val byUri = tracks.associateBy { it.uri }
        return requested.map { item ->
            if (item.localConfiguration != null) {
                item
            } else {
                val rawId = item.mediaId.removePrefix(TRACK_PREFIX)
                byUri[rawId]?.let(::playableItem)
                    ?: item.buildUpon().setUri(Uri.parse(rawId)).build()
            }
        }
    }

    private fun browsableItem(
        id: String,
        title: String,
        mediaType: Int,
        subtitle: String = ""
    ): MediaItem {
        val meta = MediaMetadata.Builder()
            .setTitle(title)
            .setSubtitle(subtitle.ifBlank { null })
            .setIsBrowsable(true)
            .setIsPlayable(false)
            .setMediaType(mediaType)
            .build()
        return MediaItem.Builder()
            .setMediaId(id)
            .setMediaMetadata(meta)
            .build()
    }

    fun playableItem(track: CachedTrack): MediaItem {
        val meta = MediaMetadata.Builder()
            .setTitle(track.title)
            .setArtist(track.artist)
            .setAlbumTitle(track.album)
            .setIsBrowsable(false)
            .setIsPlayable(true)
            .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
            .build()
        val builder = MediaItem.Builder()
            .setMediaId("$TRACK_PREFIX${track.uri}")
            .setUri(Uri.parse(track.uri))
            .setMediaMetadata(meta)
        if (track.clipStartMs > 0L || track.clipEndMs > 0L) {
            val clip = MediaItem.ClippingConfiguration.Builder()
                .setStartPositionMs(track.clipStartMs.coerceAtLeast(0L))
            if (track.clipEndMs > track.clipStartMs) {
                clip.setEndPositionMs(track.clipEndMs)
            }
            builder.setClippingConfiguration(clip.build())
        }
        return builder.build()
    }
}
