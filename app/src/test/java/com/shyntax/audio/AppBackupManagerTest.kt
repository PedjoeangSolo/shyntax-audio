package com.shyntax.audio

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Unit tests for [AppBackupManager] ZIP backup & restore:
 * - Full V2 round-trip (all 9 SharedPreferences including playlists, output/resampler,
 *   custom EQ presets, plus `library_cache.json`) and live bridge sync.
 * - Backward-compatible restore of legacy V1 backups without wiping newer prefs or cache.
 * - Strict validation on corrupt/truncated backups leaving existing state untouched.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppBackupManagerTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        clearAllBackupTargets()
        DspRuntimeState.resetForTests()
    }

    @After
    fun tearDown() {
        clearAllBackupTargets()
        DspRuntimeState.resetForTests()
    }

    private fun clearAllBackupTargets() {
        AppBackupManager.preferenceFiles.forEach { name ->
            context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        }
        val cache = LibraryCacheStore.cacheFile(context)
        if (cache.exists()) cache.delete()
    }

    @Test
    fun restoringBackupNeverEnablesFullVolumeUsb() {
        BitPerfectSettingsStore.setEnabled(context, true)
        val bytes = ByteArrayOutputStream()
        AppBackupManager.exportToStream(context, bytes).getOrThrow()
        BitPerfectSettingsStore.setEnabled(context, false)
        AppBackupManager.restoreFromStream(context, ByteArrayInputStream(bytes.toByteArray())).getOrThrow()
        assertFalse(BitPerfectSettingsStore.isEnabled(context))
    }

    @Test
    fun exportAndRestoreRoundTripsAllNinePrefsLibraryCacheAndSyncsLiveBridge() {
        // Populate all 9 pref files + library_cache.json.
        context.getSharedPreferences("shyntax_library", Context.MODE_PRIVATE).edit()
            .putStringSet("favorites", setOf("content://track/1", "content://track/2"))
            .commit()
        context.getSharedPreferences("shyntax_lyrics", Context.MODE_PRIVATE).edit()
            .putString("content://track/1", "[00:01.00]Hello Shyntax")
            .commit()
        context.getSharedPreferences("shyntax_playback", Context.MODE_PRIVATE).edit()
            .putFloat("speed", 1.25f)
            .putInt("pitch", -2)
            .commit()
        context.getSharedPreferences("shyntax_visualizer", Context.MODE_PRIVATE).edit()
            .putString("mode", "Spectrum")
            .putInt("fps", 60)
            .putInt("quality", 128)
            .commit()
        context.getSharedPreferences("shyntax_dsp", Context.MODE_PRIVATE).edit()
            .putInt("bass", 75)
            .putInt("treble", 4)
            .putInt("loudness", 550)
            .putBoolean("limiter_enabled", true)
            .putString("dsp_mode", "native")
            .commit()
        context.getSharedPreferences("shyntax_eq", Context.MODE_PRIVATE).edit()
            .putBoolean("enabled", true)
            .putFloat("preamp", -1.5f)
            .commit()
        context.getSharedPreferences("shyntax_playlists", Context.MODE_PRIVATE).edit()
            .putString("data", """[{"name":"Favorit Malam","uris":["content://track/1"]}]""")
            .commit()
        context.getSharedPreferences("shyntax_output", Context.MODE_PRIVATE).edit()
            .putString("resampler_mode", "Manual")
            .putInt("resampler_rate", 96_000)
            .putString("resampler_quality", "Tinggi")
            .putBoolean("gapless", true)
            .commit()
        context.getSharedPreferences("shyntax_eq_custom_presets", Context.MODE_PRIVATE).edit()
            .putString("Warm", List(31) { if (it < 5) "3.0" else "0.0" }.joinToString(","))
            .commit()

        val cachedTracks = listOf(
            CachedTrack(
                uri = "content://track/1",
                title = "Nocturne",
                artist = "Chopin",
                album = "Complete",
                durationMs = 245_000L,
                isFavorite = true
            ),
            CachedTrack(
                uri = "content://track/2",
                title = "Clair de Lune",
                artist = "Debussy",
                album = "Suite",
                durationMs = 301_000L
            )
        )
        assertTrue(LibraryCacheStore.saveBlocking(context, cachedTracks))

        // Export to ZIP bytes.
        val zipOut = ByteArrayOutputStream()
        val exportResult = AppBackupManager.exportToStream(context, zipOut)
        assertTrue("Export should succeed: ${exportResult.exceptionOrNull()}", exportResult.isSuccess)
        val zipBytes = zipOut.toByteArray()

        // Verify ZIP contains both shyntax-backup.json and library_cache.json.
        val entryNames = mutableSetOf<String>()
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                entryNames.add(entry.name)
                zis.closeEntry()
            }
        }
        assertTrue(AppBackupManager.ENTRY in entryNames)
        assertTrue(AppBackupManager.LIBRARY_CACHE_ENTRY in entryNames)

        // Wipe local state completely.
        clearAllBackupTargets()
        assertTrue(LibraryCacheStore.read(context) is LibraryCacheReadResult.Missing)

        // Attach a live coordinator on AudioEffectsBridge to prove restore syncs resampler & DSP settings.
        val effects = AudioEffectsController(
            initialSettings = AudioEffectSettings(),
            eqFactory = {
                object : EqEffectHandle {
                    override fun setPreamp(gainDb: Float) {}
                    override fun applyGraphic(values: List<Float>, bandCount: Int) {}
                    override fun applyParametric(frequencies: List<Float>, gains: List<Float>, qs: List<Float>) {}
                    override fun applyTreble(gainDb: Int) {}
                    override fun setEnabled(enabled: Boolean) {}
                    override fun release() {}
                }
            },
            dspFactory = {
                object : DspEffectHandle {
                    override fun apply(bassPercent: Int, widthPercent: Int, loudnessMb: Int) {}
                    override fun applyReverb(settings: ReverbSettings) {}
                    override fun release() {}
                }
            }
        )
        val coordinator = DspEngineCoordinator(
            effectsController = effects,
            initialMode = DspProcessingMode.LEGACY,
            initialSettings = AudioEffectSettings(),
            initialLimiterEnabled = false,
            initialResamplerSettings = ResamplerSettings.DEFAULT,
            nativeStatusProvider = { NativeLoadStatus.Available },
            publishGlobalState = false,
            postToMain = { it() }
        )
        AudioEffectsBridge.attachCoordinator(coordinator)
        try {
            val restoreResult = AppBackupManager.restoreFromStream(context, ByteArrayInputStream(zipBytes))
            assertTrue("Restore should succeed: ${restoreResult.exceptionOrNull()}", restoreResult.isSuccess)

            // Verify all 9 prefs restored.
            assertEquals(
                setOf("content://track/1", "content://track/2"),
                context.getSharedPreferences("shyntax_library", Context.MODE_PRIVATE).getStringSet("favorites", emptySet())
            )
            assertEquals(
                """[{"name":"Favorit Malam","uris":["content://track/1"]}]""",
                context.getSharedPreferences("shyntax_playlists", Context.MODE_PRIVATE).getString("data", null)
            )
            assertEquals(
                "Manual",
                context.getSharedPreferences("shyntax_output", Context.MODE_PRIVATE).getString("resampler_mode", null)
            )
            assertEquals(
                96_000,
                context.getSharedPreferences("shyntax_output", Context.MODE_PRIVATE).getInt("resampler_rate", 0)
            )
            assertEquals(
                "Tinggi",
                context.getSharedPreferences("shyntax_output", Context.MODE_PRIVATE).getString("resampler_quality", null)
            )
            assertTrue(
                context.getSharedPreferences("shyntax_eq_custom_presets", Context.MODE_PRIVATE)
                    .getString("Warm", null)!!.startsWith("3.0,3.0")
            )

            // Verify library_cache.json restored cleanly.
            val readCache = LibraryCacheStore.read(context)
            assertTrue(readCache is LibraryCacheReadResult.Loaded)
            assertEquals(cachedTracks, (readCache as LibraryCacheReadResult.Loaded).tracks)

            // Verify live bridge synced resampler, DSP, limiter, and mode.
            assertEquals(ResamplerMode.MANUAL, coordinator.requestedResamplerSettings().mode)
            assertEquals(96_000, coordinator.requestedResamplerSettings().targetRate)
            assertEquals(RustResamplerQuality.HIGH, coordinator.requestedResamplerSettings().quality)
            assertEquals(DspProcessingMode.NATIVE, coordinator.requestedMode())
            assertTrue(coordinator.mailbox.current().limiterEnabled)
            assertEquals(75, coordinator.mailbox.current().settings.bass)
            assertEquals(4, coordinator.mailbox.current().settings.treble)
            assertEquals(550, coordinator.mailbox.current().settings.loudness)
        } finally {
            AudioEffectsBridge.detachCoordinator(coordinator)
            effects.release()
        }
    }

    @Test
    fun restoringLegacyV1BackupSucceedsAndPreservesExistingPlaylistsOutputCustomPresetsAndCache() {
        // Pre-populate newer local data that a legacy V1 backup does not contain.
        context.getSharedPreferences("shyntax_playlists", Context.MODE_PRIVATE).edit()
            .putString("data", """[{"name":"Playlist Lokal","uris":["content://local/1"]}]""")
            .commit()
        context.getSharedPreferences("shyntax_output", Context.MODE_PRIVATE).edit()
            .putString("resampler_mode", "Manual")
            .putInt("resampler_rate", 192_000)
            .commit()
        context.getSharedPreferences("shyntax_eq_custom_presets", Context.MODE_PRIVATE).edit()
            .putString("MyCustom", List(31) { "1.0" }.joinToString(","))
            .commit()
        val existingCache = listOf(
            CachedTrack("content://local/1", "Local Song", "Artist", "Album", 180_000L)
        )
        assertTrue(LibraryCacheStore.saveBlocking(context, existingCache))

        // Craft an old V1 backup ZIP with only the original 6 preference files and NO library_cache.json.
        val v1Json = JSONObject()
            .put("app", "SHYNTAX AUDIO")
            .put("schemaVersion", 1)
            .put("createdAt", 1_700_000_000_000L)
            .put(
                "preferences",
                JSONObject()
                    .put("shyntax_library", JSONObject())
                    .put("shyntax_lyrics", JSONObject())
                    .put(
                        "shyntax_playback",
                        JSONObject().put("speed", JSONObject().put("type", "float").put("value", 1.5))
                    )
                    .put("shyntax_visualizer", JSONObject())
                    .put(
                        "shyntax_dsp",
                        JSONObject().put("bass", JSONObject().put("type", "int").put("value", 40))
                    )
                    .put("shyntax_eq", JSONObject())
            )
            .toString()
            .toByteArray(Charsets.UTF_8)

        val v1Zip = ByteArrayOutputStream().apply {
            ZipOutputStream(this).use { zip ->
                zip.putNextEntry(ZipEntry(AppBackupManager.ENTRY))
                zip.write(v1Json)
                zip.closeEntry()
            }
        }.toByteArray()

        val result = AppBackupManager.restoreFromStream(context, ByteArrayInputStream(v1Zip))
        assertTrue("Legacy V1 restore must succeed: ${result.exceptionOrNull()}", result.isSuccess)

        // V1 fields were applied.
        assertEquals(1.5f, context.getSharedPreferences("shyntax_playback", Context.MODE_PRIVATE).getFloat("speed", 1f), 1e-5f)
        assertEquals(40, context.getSharedPreferences("shyntax_dsp", Context.MODE_PRIVATE).getInt("bass", 0))

        // Newer prefs and library_cache.json were NOT wiped silently!
        assertEquals(
            """[{"name":"Playlist Lokal","uris":["content://local/1"]}]""",
            context.getSharedPreferences("shyntax_playlists", Context.MODE_PRIVATE).getString("data", null)
        )
        assertEquals(
            192_000,
            context.getSharedPreferences("shyntax_output", Context.MODE_PRIVATE).getInt("resampler_rate", 0)
        )
        assertTrue(
            context.getSharedPreferences("shyntax_eq_custom_presets", Context.MODE_PRIVATE)
                .contains("MyCustom")
        )
        val cacheAfter = LibraryCacheStore.read(context)
        assertTrue(cacheAfter is LibraryCacheReadResult.Loaded)
        assertEquals(existingCache, (cacheAfter as LibraryCacheReadResult.Loaded).tracks)
    }

    @Test
    fun corruptCacheOrTruncatedZipFailsCleanlyWithoutLeavingPartialState() {
        // Seed known-good local data.
        context.getSharedPreferences("shyntax_dsp", Context.MODE_PRIVATE).edit()
            .putInt("bass", 25)
            .commit()
        val originalCache = listOf(
            CachedTrack("content://keep/1", "Keep Me", "Artist", "Album", 120_000L)
        )
        assertTrue(LibraryCacheStore.saveBlocking(context, originalCache))

        // Case 1: Valid prefs JSON + CORRUPT library_cache.json -> must fail and NOT overwrite shyntax_dsp!
        val validPrefsJson = JSONObject()
            .put("app", "SHYNTAX AUDIO")
            .put("schemaVersion", 2)
            .put(
                "preferences",
                JSONObject().put(
                    "shyntax_dsp",
                    JSONObject().put("bass", JSONObject().put("type", "int").put("value", 99))
                )
            )
            .toString()
            .toByteArray(Charsets.UTF_8)

        val corruptCacheZip = ByteArrayOutputStream().apply {
            ZipOutputStream(this).use { zip ->
                zip.putNextEntry(ZipEntry(AppBackupManager.ENTRY))
                zip.write(validPrefsJson)
                zip.closeEntry()
                zip.putNextEntry(ZipEntry(AppBackupManager.LIBRARY_CACHE_ENTRY))
                zip.write("{not valid json!!!".toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }.toByteArray()

        val corruptCacheResult = AppBackupManager.restoreFromStream(context, ByteArrayInputStream(corruptCacheZip))
        assertTrue("Corrupt cache entry must fail restore", corruptCacheResult.isFailure)
        assertEquals(
            "Local shyntax_dsp must remain intact after failed restore",
            25,
            context.getSharedPreferences("shyntax_dsp", Context.MODE_PRIVATE).getInt("bass", -1)
        )
        assertEquals(
            originalCache,
            (LibraryCacheStore.read(context) as LibraryCacheReadResult.Loaded).tracks
        )

        // Case 2: Truncated ZIP archive -> must fail and leave local data untouched.
        val truncated = corruptCacheZip.copyOf(corruptCacheZip.size / 2)
        val truncatedResult = AppBackupManager.restoreFromStream(context, ByteArrayInputStream(truncated))
        assertTrue("Truncated ZIP must fail restore", truncatedResult.isFailure)
        assertEquals(25, context.getSharedPreferences("shyntax_dsp", Context.MODE_PRIVATE).getInt("bass", -1))

        // Case 3: Unsupported schema version -> fails cleanly.
        val futureJson = JSONObject()
            .put("app", "SHYNTAX AUDIO")
            .put("schemaVersion", 99)
            .put("preferences", JSONObject())
            .toString()
            .toByteArray(Charsets.UTF_8)
        val futureZip = ByteArrayOutputStream().apply {
            ZipOutputStream(this).use { zip ->
                zip.putNextEntry(ZipEntry(AppBackupManager.ENTRY))
                zip.write(futureJson)
                zip.closeEntry()
            }
        }.toByteArray()
        assertFalse(AppBackupManager.restoreFromStream(context, ByteArrayInputStream(futureZip)).isSuccess)
        assertEquals(25, context.getSharedPreferences("shyntax_dsp", Context.MODE_PRIVATE).getInt("bass", -1))
    }
}
