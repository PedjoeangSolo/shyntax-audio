package com.shyntax.audio

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.Executors

/**
 * Pure data representation of a library track persisted in the JSON cache.
 * Keeps every field of [Track] while storing [uri] as a plain [String] so
 * serialization, migration, and title lookup stay decoupled from Android UI
 * and MediaMetadataRetriever.
 */
data class CachedTrack(
    val uri: String,
    val title: String,
    val artist: String,
    val album: String,
    val durationMs: Long,
    val isFavorite: Boolean = false,
    val folderPath: String = "",
    val folderName: String = "",
    val genre: String = "",
    val year: String = "",
    val composer: String = "",
    val albumArtist: String = ""
)

sealed class LibraryCacheReadResult {
    data object Missing : LibraryCacheReadResult()
    data class Loaded(val tracks: List<CachedTrack>) : LibraryCacheReadResult()
    data class Corrupt(val reason: String) : LibraryCacheReadResult()
}

sealed class LibraryRestorePlan {
    /** Library has neither cached tracks nor legacy URIs to migrate. */
    data object Empty : LibraryRestorePlan()

    /** Valid cache loaded: populate tracks directly in saved order without MediaMetadataRetriever. */
    data class FromCache(val tracks: List<CachedTrack>) : LibraryRestorePlan()

    /** Cache missing or unreadable, but legacy URI prefs exist: read once via legacy path then save cache. */
    data class MigrateLegacy(
        val uris: List<String>,
        val recoveredFromCorruption: Boolean
    ) : LibraryRestorePlan()
}

enum class LibraryDisplayState {
    LOADING,
    EMPTY,
    FILLED
}

object LibraryCache {
    const val CURRENT_VERSION = 1
    const val DEFAULT_PLAYBACK_TITLE = "SHYNTAX AUDIO"

    private const val KEY_VERSION = "version"
    private const val KEY_TRACKS = "tracks"
    private const val KEY_URI = "uri"
    private const val KEY_TITLE = "title"
    private const val KEY_ARTIST = "artist"
    private const val KEY_ALBUM = "album"
    private const val KEY_DURATION_MS = "durationMs"
    private const val KEY_IS_FAVORITE = "isFavorite"
    private const val KEY_FOLDER_PATH = "folderPath"
    private const val KEY_FOLDER_NAME = "folderName"
    private const val KEY_GENRE = "genre"
    private const val KEY_YEAR = "year"
    private const val KEY_COMPOSER = "composer"
    private const val KEY_ALBUM_ARTIST = "albumArtist"

    fun encode(tracks: List<CachedTrack>): String {
        val array = JSONArray()
        tracks.forEach { track ->
            array.put(
                JSONObject()
                    .put(KEY_URI, track.uri)
                    .put(KEY_TITLE, track.title)
                    .put(KEY_ARTIST, track.artist)
                    .put(KEY_ALBUM, track.album)
                    .put(KEY_DURATION_MS, track.durationMs.coerceAtLeast(0L))
                    .put(KEY_IS_FAVORITE, track.isFavorite)
                    .put(KEY_FOLDER_PATH, track.folderPath)
                    .put(KEY_FOLDER_NAME, track.folderName)
                    .put(KEY_GENRE, track.genre)
                    .put(KEY_YEAR, track.year)
                    .put(KEY_COMPOSER, track.composer)
                    .put(KEY_ALBUM_ARTIST, track.albumArtist)
            )
        }
        return JSONObject()
            .put(KEY_VERSION, CURRENT_VERSION)
            .put(KEY_TRACKS, array)
            .toString()
    }

    fun decode(raw: String): LibraryCacheReadResult {
        if (raw.isBlank()) {
            return LibraryCacheReadResult.Corrupt("Cache JSON is empty")
        }
        return try {
            val tokener = JSONTokener(raw)
            val parsed = tokener.nextValue()
            val root = parsed as? JSONObject
                ?: return LibraryCacheReadResult.Corrupt("Cache root is not a JSON object")
            if (tokener.nextClean() != '\u0000') {
                return LibraryCacheReadResult.Corrupt("Unexpected trailing data after JSON object")
            }

            val versionRaw = root.opt(KEY_VERSION)
            val version = when (versionRaw) {
                is Int -> versionRaw
                is Long -> if (versionRaw in Int.MIN_VALUE..Int.MAX_VALUE) {
                    versionRaw.toInt()
                } else {
                    return LibraryCacheReadResult.Corrupt("Unsupported cache version: $versionRaw")
                }
                else -> return LibraryCacheReadResult.Corrupt("Missing or non-integer cache version")
            }
            if (version != CURRENT_VERSION) {
                return LibraryCacheReadResult.Corrupt("Unsupported cache version: $version")
            }

            val tracksArray = root.opt(KEY_TRACKS) as? JSONArray
                ?: return LibraryCacheReadResult.Corrupt("Missing or invalid tracks array")

            val result = ArrayList<CachedTrack>(tracksArray.length())
            for (i in 0 until tracksArray.length()) {
                val item = tracksArray.opt(i) as? JSONObject
                    ?: return LibraryCacheReadResult.Corrupt("Track entry at index $i is not an object")
                val uri = item.optStringStrict(KEY_URI)
                if (uri.isNullOrBlank()) {
                    return LibraryCacheReadResult.Corrupt("Track entry at index $i is missing uri")
                }
                result.add(
                    CachedTrack(
                        uri = uri,
                        title = item.optStringStrict(KEY_TITLE) ?: "",
                        artist = item.optStringStrict(KEY_ARTIST) ?: "",
                        album = item.optStringStrict(KEY_ALBUM) ?: "",
                        durationMs = parseDurationMs(item.opt(KEY_DURATION_MS)),
                        isFavorite = item.opt(KEY_IS_FAVORITE) as? Boolean ?: false,
                        folderPath = item.optStringStrict(KEY_FOLDER_PATH) ?: "",
                        folderName = item.optStringStrict(KEY_FOLDER_NAME) ?: "",
                        genre = item.optStringStrict(KEY_GENRE) ?: "",
                        year = item.optStringStrict(KEY_YEAR) ?: "",
                        composer = item.optStringStrict(KEY_COMPOSER) ?: "",
                        albumArtist = item.optStringStrict(KEY_ALBUM_ARTIST) ?: ""
                    )
                )
            }
            LibraryCacheReadResult.Loaded(result)
        } catch (e: Exception) {
            LibraryCacheReadResult.Corrupt(e.message ?: e.javaClass.simpleName)
        }
    }

    /**
     * Merges legacy URI collections (`track_uris` and `scanned_track_uris`) without
     * blanks or duplicates, preserving `track_uris` order first.
     */
    fun mergeLegacyUris(
        trackUris: Collection<String>,
        scannedTrackUris: Collection<String>
    ): List<String> {
        val merged = LinkedHashSet<String>(trackUris.size + scannedTrackUris.size)
        trackUris.forEach { uri -> if (uri.isNotBlank()) merged.add(uri) }
        scannedTrackUris.forEach { uri -> if (uri.isNotBlank()) merged.add(uri) }
        return merged.toList()
    }

    /**
     * Decides the startup restore path from the cache read outcome and legacy URI preferences.
     */
    fun planRestore(
        cacheResult: LibraryCacheReadResult,
        legacyTrackUris: Collection<String>,
        legacyScannedUris: Collection<String>
    ): LibraryRestorePlan {
        val mergedLegacy = mergeLegacyUris(legacyTrackUris, legacyScannedUris)
        return when (cacheResult) {
            is LibraryCacheReadResult.Loaded -> when {
                cacheResult.tracks.isNotEmpty() -> LibraryRestorePlan.FromCache(cacheResult.tracks)
                mergedLegacy.isNotEmpty() -> LibraryRestorePlan.MigrateLegacy(
                    uris = mergedLegacy,
                    recoveredFromCorruption = false
                )
                else -> LibraryRestorePlan.Empty
            }
            LibraryCacheReadResult.Missing -> if (mergedLegacy.isNotEmpty()) {
                LibraryRestorePlan.MigrateLegacy(
                    uris = mergedLegacy,
                    recoveredFromCorruption = false
                )
            } else {
                LibraryRestorePlan.Empty
            }
            is LibraryCacheReadResult.Corrupt -> if (mergedLegacy.isNotEmpty()) {
                LibraryRestorePlan.MigrateLegacy(
                    uris = mergedLegacy,
                    recoveredFromCorruption = true
                )
            } else {
                LibraryRestorePlan.Empty
            }
        }
    }

    /**
     * Decides whether the library UI should display a loading state, empty state,
     * or populated content. Empty state only appears once restore has finished
     * and the library is genuinely empty.
     */
    fun resolveDisplayState(
        trackCount: Int,
        restoreFinished: Boolean
    ): LibraryDisplayState = when {
        trackCount > 0 -> LibraryDisplayState.FILLED
        !restoreFinished -> LibraryDisplayState.LOADING
        else -> LibraryDisplayState.EMPTY
    }

    /**
     * Start-screen decision:
     * - while restore is still running and the user has not chosen a screen, stay on Now Playing;
     * - once restore finishes, open Library only when empty, otherwise Now Playing;
     * - once [userChoice] is set (manually or latched at restore end), keep it.
     */
    fun shouldOpenLibraryOnStart(
        userChoice: Boolean?,
        restoreFinished: Boolean,
        trackCount: Int
    ): Boolean = userChoice ?: (restoreFinished && trackCount == 0)

    fun findTrackByUri(tracks: List<CachedTrack>, uri: String?): CachedTrack? {
        if (uri.isNullOrBlank()) return null
        return tracks.firstOrNull { it.uri == uri }
    }

    fun resolvePlaybackTitle(
        matchedTitle: String?,
        fallbackLastPathSegment: String? = null,
        defaultTitle: String = DEFAULT_PLAYBACK_TITLE
    ): String {
        val fromCache = matchedTitle?.takeIf { it.isNotBlank() }
        if (fromCache != null) return fromCache
        return fallbackLastPathSegment?.takeIf { it.isNotBlank() } ?: defaultTitle
    }

    fun resolveLastPlaybackTitle(
        tracks: List<CachedTrack>,
        uri: String?,
        fallbackLastPathSegment: String? = null,
        defaultTitle: String = DEFAULT_PLAYBACK_TITLE
    ): String = resolvePlaybackTitle(
        matchedTitle = findTrackByUri(tracks, uri)?.title,
        fallbackLastPathSegment = fallbackLastPathSegment,
        defaultTitle = defaultTitle
    )

    private fun JSONObject.optStringStrict(key: String): String? =
        opt(key) as? String

    private fun parseDurationMs(raw: Any?): Long = when (raw) {
        is Int -> raw.toLong()
        is Long -> raw
        is Number -> {
            val d = raw.toDouble()
            if (d.isFinite()) d.toLong() else 0L
        }
        else -> 0L
    }.coerceAtLeast(0L)
}

fun Track.toCachedTrack(): CachedTrack = CachedTrack(
    uri = uri.toString(),
    title = title,
    artist = artist,
    album = album,
    durationMs = durationMs.coerceAtLeast(0L),
    isFavorite = isFavorite,
    folderPath = folderPath,
    folderName = folderName,
    genre = genre,
    year = year,
    composer = composer,
    albumArtist = albumArtist
)

fun CachedTrack.toTrack(): Track? {
    if (uri.isBlank()) return null
    val parsedUri = runCatching { Uri.parse(uri) }.getOrNull() ?: return null
    return Track(
        uri = parsedUri,
        title = title,
        artist = artist,
        album = album,
        durationMs = durationMs.coerceAtLeast(0L),
        isFavorite = isFavorite,
        folderPath = folderPath,
        folderName = folderName,
        genre = genre,
        year = year,
        composer = composer,
        albumArtist = albumArtist
    )
}

/**
 * File-backed persistence for [LibraryCache] inside app-private `filesDir`.
 * Writes are serialized on a single background daemon thread and committed via
 * temp-file + fsync + atomic rename so a crash mid-write never truncates the
 * existing cache and large libraries never block the main thread.
 */
object LibraryCacheStore {
    const val CACHE_FILE_NAME = "library_cache.json"

    private val writeExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "shyntax-library-cache-writer").apply { isDaemon = true }
    }

    fun cacheFile(context: Context): File {
        val appContext = context.applicationContext ?: context
        return File(appContext.filesDir, CACHE_FILE_NAME)
    }

    fun readFile(file: File): LibraryCacheReadResult {
        if (!file.exists()) return LibraryCacheReadResult.Missing
        val raw = try {
            file.readText(Charsets.UTF_8)
        } catch (e: Exception) {
            return LibraryCacheReadResult.Corrupt(
                "Failed to read cache file: ${e.message ?: e.javaClass.simpleName}"
            )
        }
        return LibraryCache.decode(raw)
    }

    fun read(context: Context): LibraryCacheReadResult =
        readFile(cacheFile(context))

    fun saveToFile(file: File, tracks: List<CachedTrack>): Boolean = runCatching {
        val encoded = LibraryCache.encode(tracks)
        writeTextAtomically(file, encoded)
    }.isSuccess

    fun saveBlocking(context: Context, tracks: List<CachedTrack>): Boolean =
        saveToFile(cacheFile(context), tracks)

    fun saveTracksAsync(context: Context, tracks: List<Track>) {
        val target = cacheFile(context)
        val snapshot = tracks.toList()
        writeExecutor.execute {
            saveToFile(target, snapshot.map { it.toCachedTrack() })
        }
    }

    internal fun writeTextAtomically(target: File, content: String) {
        val absoluteTarget = target.absoluteFile
        val parent = absoluteTarget.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        val temp = File(parent, "${absoluteTarget.name}.tmp")
        val bytes = content.toByteArray(Charsets.UTF_8)
        try {
            FileOutputStream(temp).use { out ->
                out.write(bytes)
                out.flush()
                runCatching { out.fd.sync() }
            }
        } catch (e: Exception) {
            runCatching { temp.delete() }
            throw e
        }
        try {
            Files.move(
                temp.toPath(),
                absoluteTarget.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(
                temp.toPath(),
                absoluteTarget.toPath(),
                StandardCopyOption.REPLACE_EXISTING
            )
        } catch (moveError: Exception) {
            if (!temp.renameTo(absoluteTarget)) {
                runCatching { temp.delete() }
                throw moveError
            }
        }
    }
}
