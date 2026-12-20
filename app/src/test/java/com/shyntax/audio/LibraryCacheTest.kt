package com.shyntax.audio

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Unit tests for [LibraryCache] and [LibraryCacheStore]:
 * - Full JSON round-trip (all fields, favorites, folders, order, nasty characters)
 * - Corrupt, truncated, empty, and unknown-version cache handling
 * - Legacy URI merging, deduplication, and restore-plan selection
 * - Library display-state and start-screen decisions (loading vs empty vs filled)
 * - Last-playback title lookup from cache
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LibraryCacheTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        LibraryCacheStore.cacheFile(context).delete()
        File(LibraryCacheStore.cacheFile(context).parentFile, "${LibraryCacheStore.CACHE_FILE_NAME}.tmp").delete()
    }

    // =========================================================================
    // 1. Round-trip serialization & atomic file persistence
    // =========================================================================

    @Test
    fun roundTripPreservesAllFieldsFavoritesFoldersOrderAndSpecialCharacters() {
        val original = listOf(
            CachedTrack(
                uri = "content://com.android.externalstorage.documents/tree/primary%3AMusic/document/primary%3AMusic%2F11.%20Afterlife%20(Alternate).flac",
                title = "11. Afterlife (Alternate \"Remix\" \\ Live / Studio)",
                artist = "Avenged Sevenfold — 日本語 & العربية 🎵",
                album = "Self-Titled [Deluxe]\nDisc 1\tSide A",
                durationMs = 353_420L,
                isFavorite = true,
                folderPath = "Music/Metal & Rock/2007 \"Deluxe\"\\Disc 1",
                folderName = "Disc 1",
                genre = "Heavy Metal / Hard Rock",
                year = "2007",
                composer = "James 'The Rev' Sullivan",
                albumArtist = "Avenged Sevenfold"
            ),
            CachedTrack(
                uri = "file:///storage/emulated/0/Music/02-empty-fields.mp3",
                title = "",
                artist = "",
                album = "",
                durationMs = 0L,
                isFavorite = false,
                folderPath = "",
                folderName = "",
                genre = "",
                year = "",
                composer = "",
                albumArtist = ""
            ),
            CachedTrack(
                uri = "content://media/external/audio/media/42",
                title = "Lagu Pertama (Café naïve — «test»)",
                artist = "Artis / Soloist",
                album = "Album #3",
                durationMs = 198_000L,
                isFavorite = true,
                folderPath = "/storage/emulated/0/Musik/Favorit",
                folderName = "Favorit",
                genre = "Pop Indonesia",
                year = "2024",
                composer = "Komposer A & B",
                albumArtist = "Various Artists"
            )
        )

        val encoded = LibraryCache.encode(original)
        val decoded = LibraryCache.decode(encoded)

        assertTrue("Expected Loaded result, got $decoded", decoded is LibraryCacheReadResult.Loaded)
        val loaded = (decoded as LibraryCacheReadResult.Loaded).tracks
        assertEquals(original.size, loaded.size)
        assertEquals(original, loaded)
        // Explicit order verification (unlike legacy StringSet which scrambled order).
        assertEquals(original.map { it.uri }, loaded.map { it.uri })
    }

    @Test
    fun trackAndCachedTrackConversionsPreserveAllFields() {
        val track = Track(
            uri = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3AMusic/document/primary%3AMusic%2Fsong.flac"),
            title = "Nightfall",
            artist = "Blind Guardian",
            album = "Nightfall in Middle-Earth",
            durationMs = 334_000L,
            isFavorite = true,
            folderPath = "Music/Power Metal",
            folderName = "Power Metal",
            genre = "Power Metal",
            year = "1998",
            composer = "Hansi Kürsch",
            albumArtist = "Blind Guardian"
        )

        val cached = track.toCachedTrack()
        val roundTripped = cached.toTrack()

        assertNotNull(roundTripped)
        assertEquals(track, roundTripped)
        assertNull(cached.copy(uri = "   ").toTrack())
    }

    @Test
    fun storeSaveAndReadUsesAtomicRenameAndLeavesNoTempFileBehind() {
        val firstBatch = listOf(
            CachedTrack(
                uri = "content://example/track/2",
                title = "Track Two",
                artist = "Artist B",
                album = "Album B",
                durationMs = 200_000L,
                isFavorite = false,
                folderPath = "Music/B",
                folderName = "B"
            ),
            CachedTrack(
                uri = "content://example/track/1",
                title = "Track One",
                artist = "Artist A",
                album = "Album A",
                durationMs = 100_000L,
                isFavorite = true,
                folderPath = "Music/A",
                folderName = "A"
            )
        )
        val secondBatch = listOf(
            firstBatch[0].copy(isFavorite = true),
            firstBatch[1].copy(isFavorite = false)
        )

        assertTrue(LibraryCacheStore.saveBlocking(context, firstBatch))
        val target = LibraryCacheStore.cacheFile(context)
        val temp = File(target.parentFile, "${LibraryCacheStore.CACHE_FILE_NAME}.tmp")
        assertTrue(target.exists())
        assertFalse("Temp file should be renamed away after atomic write", temp.exists())
        assertEquals(LibraryCacheReadResult.Loaded(firstBatch), LibraryCacheStore.read(context))

        // Overwrite existing cache file atomically with updated favorite flags.
        assertTrue(LibraryCacheStore.saveBlocking(context, secondBatch))
        assertFalse(temp.exists())
        assertEquals(LibraryCacheReadResult.Loaded(secondBatch), LibraryCacheStore.read(context))
    }

    // =========================================================================
    // 2. Corrupt, truncated, empty, and unknown-version caches
    // =========================================================================

    @Test
    fun decodeHandlesEmptyTruncatedCorruptAndTrailingGarbageSafely() {
        val malformedInputs = listOf(
            "",
            "   \n\t  ",
            "{",
            "not json at all",
            "[]",
            "123",
            "\"hello\"",
            "null",
            """{"version":1,"tracks":[{"uri":"content://a","title":"Cut off""",
            """{"version":1,"tracks":[{"uri":"content://a"}]}trailing""",
            """{"version":1}""",
            """{"version":1,"tracks":{}}""",
            """{"version":1,"tracks":null}""",
            """{"version":1,"tracks":[123]}""",
            """{"version":1,"tracks":[{"title":"missing uri"}]}""",
            """{"version":1,"tracks":[{"uri":"   ","title":"blank uri"}]}"""
        )

        malformedInputs.forEach { raw ->
            val result = LibraryCache.decode(raw)
            assertTrue("Expected Corrupt for input <$raw>, got $result", result is LibraryCacheReadResult.Corrupt)
        }
    }

    @Test
    fun decodeRejectsUnknownOrInvalidVersionsSafely() {
        val unsupportedVersionPayloads = listOf(
            """{"tracks":[]}""",
            """{"version":null,"tracks":[]}""",
            """{"version":"1","tracks":[]}""",
            """{"version":1.5,"tracks":[]}""",
            """{"version":0,"tracks":[]}""",
            """{"version":-1,"tracks":[]}""",
            """{"version":3,"tracks":[]}""",
            """{"version":999,"tracks":[]}"""
        )

        unsupportedVersionPayloads.forEach { raw ->
            val result = LibraryCache.decode(raw)
            assertTrue("Expected Corrupt for payload <$raw>, got $result", result is LibraryCacheReadResult.Corrupt)
        }
    }

    @Test
    fun migratesV1CacheSafelyToV2AndRoundTripsMetadataSourcesAndOnlineState() {
        val v1Json = """
            {
              "version": 1,
              "tracks": [
                {
                  "uri": "content://example/tagged.flac",
                  "title": "Afterlife",
                  "artist": "Avenged Sevenfold",
                  "album": "Avenged Sevenfold",
                  "durationMs": 353000,
                  "isFavorite": true,
                  "folderPath": "Music/A7X",
                  "folderName": "A7X",
                  "genre": "Heavy Metal",
                  "year": "2007",
                  "composer": "",
                  "albumArtist": "Avenged Sevenfold"
                },
                {
                  "uri": "content://example/untagged.wav",
                  "title": "09. A Little Piece of Heaven",
                  "artist": "Artis tidak diketahui",
                  "album": "Album tidak diketahui",
                  "durationMs": 480000,
                  "isFavorite": false,
                  "folderPath": "Music",
                  "folderName": "Music"
                }
              ]
            }
        """.trimIndent()

        val decoded = LibraryCache.decode(v1Json)
        assertTrue("Expected v1 cache to migrate cleanly, got $decoded", decoded is LibraryCacheReadResult.Loaded)
        val migrated = (decoded as LibraryCacheReadResult.Loaded).tracks
        assertEquals(2, migrated.size)

        // Tagged v1 entry keeps EMBEDDED_TAG so real tags are never overwritten.
        val tagged = migrated[0]
        assertEquals(MetadataSource.EMBEDDED_TAG, tagged.titleSource)
        assertEquals(MetadataSource.EMBEDDED_TAG, tagged.artistSource)
        assertEquals(MetadataSource.EMBEDDED_TAG, tagged.albumSource)
        assertEquals(OnlineLookupStatus.NONE, tagged.onlineLookupStatus)
        assertTrue(tagged.isFavorite)

        // Untagged v1 WAV entry marks placeholders as NONE and filename fallback as LOCAL_GUESS.
        val untagged = migrated[1]
        assertEquals(MetadataSource.LOCAL_GUESS, untagged.titleSource)
        assertEquals(MetadataSource.NONE, untagged.artistSource)
        assertEquals(MetadataSource.NONE, untagged.albumSource)
        assertEquals(OnlineLookupStatus.NONE, untagged.onlineLookupStatus)

        // Re-encoding writes schema version 2 and round-trips manual/online metadata losslessly.
        val enrichedV2 = listOf(
            tagged.copy(
                title = "Afterlife (Manual)",
                titleSource = MetadataSource.MANUAL
            ),
            untagged.copy(
                title = "A Little Piece of Heaven",
                artist = "Avenged Sevenfold",
                album = "Avenged Sevenfold",
                titleSource = MetadataSource.ONLINE_MUSICBRAINZ,
                artistSource = MetadataSource.ONLINE_MUSICBRAINZ,
                albumSource = MetadataSource.ONLINE_MUSICBRAINZ,
                artworkSource = MetadataSource.ONLINE_MUSICBRAINZ,
                onlineLookupStatus = OnlineLookupStatus.FOUND,
                onlineReleaseMbid = "11111111-2222-3333-4444-555555555555"
            )
        )
        val encodedV2 = LibraryCache.encode(enrichedV2)
        assertTrue("Encoded cache must carry schema version 2", encodedV2.contains("\"version\":2"))
        val decodedV2 = LibraryCache.decode(encodedV2)
        assertEquals(LibraryCacheReadResult.Loaded(enrichedV2), decodedV2)
    }

    @Test
    fun corruptV2CacheStillFallsBackToLegacyMigrationPlan() {
        val corruptV2 = """{"version":2,"tracks":[{"uri":"content://broken","titleSource":"MANUAL"""
        val readResult = LibraryCache.decode(corruptV2)
        assertTrue("Corrupt v2 cache must yield Corrupt", readResult is LibraryCacheReadResult.Corrupt)

        val plan = LibraryCache.planRestore(
            cacheResult = readResult,
            legacyTrackUris = listOf("content://legacy/1"),
            legacyScannedUris = listOf("content://legacy/2")
        )
        assertEquals(
            LibraryRestorePlan.MigrateLegacy(
                uris = listOf("content://legacy/1", "content://legacy/2"),
                recoveredFromCorruption = true
            ),
            plan
        )
    }

    @Test
    fun decodeAcceptsValidEmptyTrackListAndNullOptionalFieldsWithoutStringNull() {
        val emptyResult = LibraryCache.decode("""{"version":1,"tracks":[]}""")
        assertEquals(LibraryCacheReadResult.Loaded(emptyList()), emptyResult)

        val partialResult = LibraryCache.decode(
            """{"version":1,"tracks":[{"uri":"content://a","title":null,"artist":null,"album":null,"durationMs":-50,"isFavorite":"yes","folderPath":null}]}"""
        )
        assertTrue(partialResult is LibraryCacheReadResult.Loaded)
        val track = (partialResult as LibraryCacheReadResult.Loaded).tracks.single()
        assertEquals("content://a", track.uri)
        assertEquals("", track.title)
        assertEquals("", track.artist)
        assertEquals("", track.album)
        assertEquals(0L, track.durationMs)
        assertFalse(track.isFavorite)
        assertEquals("", track.folderPath)
    }

    @Test
    fun storeReadReturnsMissingWhenAbsentAndCorruptWhenFileIsTruncated() {
        val file = LibraryCacheStore.cacheFile(context)
        assertEquals(LibraryCacheReadResult.Missing, LibraryCacheStore.readFile(file))

        file.writeText("""{"version":1,"tracks":[{"uri":"content://a""", Charsets.UTF_8)
        val result = LibraryCacheStore.readFile(file)
        assertTrue("Truncated file must yield Corrupt, not throw", result is LibraryCacheReadResult.Corrupt)
    }

    // =========================================================================
    // 3. Legacy URI migration, merging, deduplication, and restore plan
    // =========================================================================

    @Test
    fun mergeLegacyUrisCombinesBothSourcesWithoutDuplicatesOrBlanks() {
        val merged = LibraryCache.mergeLegacyUris(
            trackUris = listOf("content://a", "", "content://b", "content://a", "   "),
            scannedTrackUris = listOf("content://b", "content://c", "", "content://d", "content://c")
        )

        assertEquals(
            listOf("content://a", "content://b", "content://c", "content://d"),
            merged
        )
    }

    @Test
    fun planRestoreSelectsCorrectPathAcrossCacheAndLegacyCombinations() {
        val cachedTrack = CachedTrack(
            uri = "content://cached/1",
            title = "Cached Song",
            artist = "Artist",
            album = "Album",
            durationMs = 120_000L
        )

        // Valid non-empty cache always wins without legacy migration.
        assertEquals(
            LibraryRestorePlan.FromCache(listOf(cachedTrack)),
            LibraryCache.planRestore(
                cacheResult = LibraryCacheReadResult.Loaded(listOf(cachedTrack)),
                legacyTrackUris = listOf("content://legacy/1"),
                legacyScannedUris = listOf("content://legacy/2")
            )
        )

        // Missing cache with legacy URIs in both prefs -> one-time migration with deduplication.
        assertEquals(
            LibraryRestorePlan.MigrateLegacy(
                uris = listOf("content://track/1", "content://shared", "content://scanned/2"),
                recoveredFromCorruption = false
            ),
            LibraryCache.planRestore(
                cacheResult = LibraryCacheReadResult.Missing,
                legacyTrackUris = listOf("content://track/1", "content://shared"),
                legacyScannedUris = listOf("content://shared", "content://scanned/2")
            )
        )

        // Missing cache with only scanned_track_uris -> still migrates.
        assertEquals(
            LibraryRestorePlan.MigrateLegacy(
                uris = listOf("content://scanned/only"),
                recoveredFromCorruption = false
            ),
            LibraryCache.planRestore(
                cacheResult = LibraryCacheReadResult.Missing,
                legacyTrackUris = emptyList(),
                legacyScannedUris = listOf("content://scanned/only")
            )
        )

        // Corrupt cache with legacy URIs -> falls back to migration and flags corruption recovery.
        assertEquals(
            LibraryRestorePlan.MigrateLegacy(
                uris = listOf("content://legacy/1"),
                recoveredFromCorruption = true
            ),
            LibraryCache.planRestore(
                cacheResult = LibraryCacheReadResult.Corrupt("truncated"),
                legacyTrackUris = listOf("content://legacy/1"),
                legacyScannedUris = emptyList()
            )
        )

        // Corrupt cache with no legacy URIs -> Empty (safe, no crash).
        assertEquals(
            LibraryRestorePlan.Empty,
            LibraryCache.planRestore(
                cacheResult = LibraryCacheReadResult.Corrupt("truncated"),
                legacyTrackUris = emptyList(),
                legacyScannedUris = emptyList()
            )
        )

        // Missing cache with no legacy URIs -> Empty.
        assertEquals(
            LibraryRestorePlan.Empty,
            LibraryCache.planRestore(
                cacheResult = LibraryCacheReadResult.Missing,
                legacyTrackUris = emptyList(),
                legacyScannedUris = emptyList()
            )
        )

        // Valid empty cache with no legacy URIs -> Empty; with legacy URIs -> MigrateLegacy.
        assertEquals(
            LibraryRestorePlan.Empty,
            LibraryCache.planRestore(
                cacheResult = LibraryCacheReadResult.Loaded(emptyList()),
                legacyTrackUris = emptyList(),
                legacyScannedUris = emptyList()
            )
        )
        assertEquals(
            LibraryRestorePlan.MigrateLegacy(
                uris = listOf("content://restored-backup/1"),
                recoveredFromCorruption = false
            ),
            LibraryCache.planRestore(
                cacheResult = LibraryCacheReadResult.Loaded(emptyList()),
                legacyTrackUris = listOf("content://restored-backup/1"),
                legacyScannedUris = emptyList()
            )
        )
    }

    @Test
    fun migratesLegacySharedPreferencesStringSetsWhenCacheIsMissingCorruptOrUnknownVersion() {
        val libPrefs = context.getSharedPreferences("shyntax_library", Context.MODE_PRIVATE)
        val folderPrefs = context.getSharedPreferences("shyntax_folders", Context.MODE_PRIVATE)
        libPrefs.edit().clear().commit()
        folderPrefs.edit().clear().commit()

        try {
            libPrefs.edit()
                .putStringSet("track_uris", setOf("content://legacy/a", "content://legacy/shared", ""))
                .commit()
            folderPrefs.edit()
                .putStringSet("scanned_track_uris", setOf("content://legacy/shared", "content://legacy/b", "   "))
                .commit()

            val legacyTrackUris = libPrefs.getStringSet("track_uris", emptySet()).orEmpty().toList()
            val legacyScannedUris = folderPrefs.getStringSet("scanned_track_uris", emptySet()).orEmpty().toList()
            val expectedUriSet = setOf("content://legacy/a", "content://legacy/shared", "content://legacy/b")

            // 1. Missing cache on disk -> migrates from legacy StringSet prefs without corruption flag.
            val missingRead = LibraryCacheStore.read(context)
            assertEquals(LibraryCacheReadResult.Missing, missingRead)
            val missingPlan = LibraryCache.planRestore(missingRead, legacyTrackUris, legacyScannedUris)
            assertTrue("Expected MigrateLegacy, got $missingPlan", missingPlan is LibraryRestorePlan.MigrateLegacy)
            val missingMigrate = missingPlan as LibraryRestorePlan.MigrateLegacy
            assertFalse(missingMigrate.recoveredFromCorruption)
            assertEquals(expectedUriSet.size, missingMigrate.uris.size)
            assertEquals(expectedUriSet, missingMigrate.uris.toSet())

            // 2. Corrupt JSON file on disk -> recovers safely via legacy StringSet migration.
            val file = LibraryCacheStore.cacheFile(context)
            file.writeText("""{"version":1,"tracks":[{"uri":"content://broken""", Charsets.UTF_8)
            val corruptRead = LibraryCacheStore.read(context)
            assertTrue(corruptRead is LibraryCacheReadResult.Corrupt)
            val corruptPlan = LibraryCache.planRestore(corruptRead, legacyTrackUris, legacyScannedUris)
            assertTrue(corruptPlan is LibraryRestorePlan.MigrateLegacy)
            val corruptMigrate = corruptPlan as LibraryRestorePlan.MigrateLegacy
            assertTrue(corruptMigrate.recoveredFromCorruption)
            assertEquals(expectedUriSet, corruptMigrate.uris.toSet())

            // 3. Unknown future cache version on disk -> treated as Corrupt and recovers via legacy StringSet.
            file.writeText("""{"version":99,"tracks":[]}""", Charsets.UTF_8)
            val futureRead = LibraryCacheStore.read(context)
            assertTrue(futureRead is LibraryCacheReadResult.Corrupt)
            val futurePlan = LibraryCache.planRestore(futureRead, legacyTrackUris, legacyScannedUris)
            assertTrue(futurePlan is LibraryRestorePlan.MigrateLegacy)
            val futureMigrate = futurePlan as LibraryRestorePlan.MigrateLegacy
            assertTrue(futureMigrate.recoveredFromCorruption)
            assertEquals(expectedUriSet, futureMigrate.uris.toSet())
        } finally {
            libPrefs.edit().clear().commit()
            folderPrefs.edit().clear().commit()
        }
    }

    // =========================================================================
    // 4. Display state (loading vs empty vs filled) & start-screen decision
    // =========================================================================

    @Test
    fun resolveDisplayStateSeparatesLoadingEmptyAndFilled() {
        assertEquals(
            LibraryDisplayState.LOADING,
            LibraryCache.resolveDisplayState(trackCount = 0, restoreFinished = false)
        )
        assertEquals(
            LibraryDisplayState.EMPTY,
            LibraryCache.resolveDisplayState(trackCount = 0, restoreFinished = true)
        )
        assertEquals(
            LibraryDisplayState.FILLED,
            LibraryCache.resolveDisplayState(trackCount = 1, restoreFinished = false)
        )
        assertEquals(
            LibraryDisplayState.FILLED,
            LibraryCache.resolveDisplayState(trackCount = 250, restoreFinished = true)
        )
    }

    @Test
    fun shouldOpenLibraryOnStartPreservesLatchAndColdStartRules() {
        // While restoring, keep Now Playing until restore finishes.
        assertFalse(
            LibraryCache.shouldOpenLibraryOnStart(
                userChoice = null,
                restoreFinished = false,
                trackCount = 0
            )
        )
        // Cold start empty (restore finished, 0 tracks) opens Library empty state.
        assertTrue(
            LibraryCache.shouldOpenLibraryOnStart(
                userChoice = null,
                restoreFinished = true,
                trackCount = 0
            )
        )
        // Cold start filled (restore finished, >0 tracks) stays on Now Playing.
        assertFalse(
            LibraryCache.shouldOpenLibraryOnStart(
                userChoice = null,
                restoreFinished = true,
                trackCount = 3
            )
        )
        // Explicit user or latched choice sticks even when trackCount changes later.
        assertTrue(
            LibraryCache.shouldOpenLibraryOnStart(
                userChoice = true,
                restoreFinished = true,
                trackCount = 10
            )
        )
        assertFalse(
            LibraryCache.shouldOpenLibraryOnStart(
                userChoice = false,
                restoreFinished = true,
                trackCount = 0
            )
        )
    }

    // =========================================================================
    // 5. Last-playback title lookup from cache
    // =========================================================================

    @Test
    fun resolveLastPlaybackTitleUsesCachedTitleInsteadOfRawSafPathSegment() {
        val safUri =
            "content://com.android.externalstorage.documents/tree/primary%3AMusic/document/primary%3AMusic%2F11.%20Afterlife%20(Alternate).flac"
        val cachedTracks = listOf(
            CachedTrack(
                uri = safUri,
                title = "Afterlife (Alternate Version)",
                artist = "Avenged Sevenfold",
                album = "Avenged Sevenfold",
                durationMs = 353_000L
            ),
            CachedTrack(
                uri = "content://example/blank-title",
                title = "   ",
                artist = "Artist",
                album = "Album",
                durationMs = 10_000L
            )
        )

        assertEquals(
            "Afterlife (Alternate Version)",
            LibraryCache.resolveLastPlaybackTitle(
                tracks = cachedTracks,
                uri = safUri,
                fallbackLastPathSegment = "primary:Music/11. Afterlife (Alternate"
            )
        )

        // Blank title in cache falls back to path segment rather than returning whitespace.
        assertEquals(
            "fallback-name.mp3",
            LibraryCache.resolveLastPlaybackTitle(
                tracks = cachedTracks,
                uri = "content://example/blank-title",
                fallbackLastPathSegment = "fallback-name.mp3"
            )
        )

        // Cache miss falls back to path segment, then default title.
        assertEquals(
            "unknown-track.flac",
            LibraryCache.resolveLastPlaybackTitle(
                tracks = cachedTracks,
                uri = "content://example/not-in-cache",
                fallbackLastPathSegment = "unknown-track.flac"
            )
        )
        assertEquals(
            LibraryCache.DEFAULT_PLAYBACK_TITLE,
            LibraryCache.resolveLastPlaybackTitle(
                tracks = cachedTracks,
                uri = "content://example/not-in-cache",
                fallbackLastPathSegment = null
            )
        )
        assertNull(LibraryCache.findTrackByUri(cachedTracks, null))
        assertNull(LibraryCache.findTrackByUri(cachedTracks, "   "))
    }
}
