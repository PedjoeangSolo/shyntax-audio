package com.shyntax.audio

import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.test.core.app.ApplicationProvider
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.math.abs

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@UnstableApi
class PaketAbcProSuiteTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        clearPrefs()
    }

    @After
    fun tearDown() {
        clearPrefs()
    }

    private fun clearPrefs() {
        AppBackupManager.preferenceFiles.forEach { name ->
            context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        }
        context.getSharedPreferences("shyntax_widget_state", Context.MODE_PRIVATE).edit().clear().commit()
    }

    // -------------------------------------------------------------------------
    // Paket A1: Auto-Preamp EQ/PEQ Headroom Guard & Offline AutoEQ Catalog
    // -------------------------------------------------------------------------

    @Test
    fun eqHeadroomGuardComputesSafeNegativePreampForGeqAndPeq() {
        val flat = List(31) { 0f }
        assertEquals(
            0f,
            EqHeadroomGuard.computeSafePreampDb(
                eqEnabled = true,
                parametricActive = false,
                bandCount = 31,
                graphicLevels = flat
            ),
            1e-4f
        )

        val boostedGeq = MutableList(31) { 0f }.apply {
            this[17] = 6.0f // 1 kHz +6 dB
            this[18] = 4.0f // 1.25 kHz +4 dB
        }
        val geqPreamp = EqHeadroomGuard.computeSafePreampDb(
            eqEnabled = true,
            parametricActive = false,
            bandCount = 31,
            graphicLevels = boostedGeq
        )
        assertTrue("GEQ boost must produce negative preamp, got $geqPreamp", geqPreamp <= -6.0f)
        assertTrue("Preamp must stay within [-12, 0]", geqPreamp in -12f..0f)
        // Verify 0.5 dB step alignment
        assertEquals(0f, abs(geqPreamp * 2f - kotlin.math.round(geqPreamp * 2f)), 1e-4f)

        val peqPreamp = EqHeadroomGuard.computeSafePreampDb(
            eqEnabled = true,
            parametricActive = true,
            bandCount = 31,
            graphicLevels = flat,
            parametricFrequencies = listOf(80f, 300f, 1000f, 4000f, 10000f),
            parametricGains = listOf(5.5f, 0f, 0f, 0f, 0f),
            parametricQs = listOf(0.7f, 1f, 1f, 1f, 1f),
            parametricFilterTypes = listOf(
                RustFilterType.LOW_SHELF,
                RustFilterType.PEAKING,
                RustFilterType.PEAKING,
                RustFilterType.PEAKING,
                RustFilterType.PEAKING
            )
        )
        assertTrue("PEQ shelf boost must produce negative preamp <= -5.5 dB, got $peqPreamp", peqPreamp <= -5.5f)
    }

    @Test
    fun autoEqCatalogHasCuratedProfilesAndAppliesCleanPeqWithSafePreamp() {
        assertTrue("Expected at least 30 AutoEQ profiles", AutoEqCatalog.profiles.size >= 30)
        assertEquals(
            "Profile IDs must be unique",
            AutoEqCatalog.profiles.size,
            AutoEqCatalog.profiles.map { it.id }.distinct().size
        )
        HeadphoneEqCategory.entries.forEach { cat ->
            assertTrue("Category $cat must have profiles", AutoEqCatalog.search("", cat).isNotEmpty())
        }

        val matches = AutoEqCatalog.search("Chu")
        assertTrue(matches.any { it.id == "moondrop_chu2" })

        val imported = matches.first().toImportedProfile(AudioEffectSettings())
        assertTrue(imported.settings.eqEnabled)
        assertTrue(imported.settings.eqParametricActive)
        assertTrue("AutoEQ preamp should be <= 0 dB", imported.settings.eqPreamp <= 0f)
        assertEquals(AudioEffectSettings.PARAMETRIC_BAND_COUNT, imported.settings.parametricFrequencies.size)
    }

    // -------------------------------------------------------------------------
    // Paket A2: Anti-Pop USB DAC Micro Fade-In/Out Ramp Processor
    // -------------------------------------------------------------------------

    @Test
    fun antiPopRampProcessorFadesInPcm16AndFloat32AndBypassesInBitPerfect() {
        // 1) Bit-Perfect active -> full bypass (NOT_SET)
        val bypassed = AntiPopRampProcessor(rampMsProvider = { 35 }, bypassProvider = { true })
        val pcm16Fmt = AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT)
        assertEquals(AudioProcessor.AudioFormat.NOT_SET, bypassed.configure(pcm16Fmt))

        // 2) Ramp disabled (0 ms) -> full bypass (NOT_SET)
        val disabled = AntiPopRampProcessor(rampMsProvider = { 0 }, bypassProvider = { false })
        assertEquals(AudioProcessor.AudioFormat.NOT_SET, disabled.configure(pcm16Fmt))

        // 3) PCM16 10 ms ramp at 48 kHz = 480 frames
        val proc16 = AntiPopRampProcessor(rampMsProvider = { 10 }, bypassProvider = { false })
        assertEquals(pcm16Fmt, proc16.configure(pcm16Fmt))
        proc16.flush()

        val frames = 960
        val in16 = ByteBuffer.allocateDirect(frames * 2 * 2).order(ByteOrder.LITTLE_ENDIAN)
        repeat(frames * 2) { in16.putShort(20_000) }
        in16.flip()

        proc16.queueInput(in16)
        val out16 = proc16.output.order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(frames * 4, out16.remaining())
        val firstSample = out16.getShort(0).toInt()
        val midSample = out16.getShort(240 * 4).toInt()
        val settledSample = out16.getShort(600 * 4).toInt()
        assertEquals("Frame 0 must start at 0 to eliminate DC step pop", 0, firstSample)
        assertTrue("Mid-ramp must be smoothly attenuated (~10000), got $midSample", midSample in 8_000..12_000)
        assertEquals("Post-ramp sample must be bit-exact 20000", 20_000, settledSample)

        // 4) Float32 ramp-in & fade-out request
        val floatFmt = AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_FLOAT)
        val procF = AntiPopRampProcessor(rampMsProvider = { 5 }, bypassProvider = { false })
        assertEquals(floatFmt, procF.configure(floatFmt))
        procF.flush()

        val fFrames = 480
        val inF = ByteBuffer.allocateDirect(fFrames * 2 * 4).order(ByteOrder.LITTLE_ENDIAN)
        repeat(fFrames * 2) { inF.putFloat(0.8f) }
        inF.flip()
        procF.queueInput(inF)
        val outF1 = procF.output.order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0f, outF1.getFloat(0), 1e-5f)
        assertEquals(0.8f, outF1.getFloat(350 * 8), 1e-5f)

        // Request fade-out -> last sample smoothly reaches 0f
        procF.requestFadeOut()
        val inF2 = ByteBuffer.allocateDirect(fFrames * 2 * 4).order(ByteOrder.LITTLE_ENDIAN)
        repeat(fFrames * 2) { inF2.putFloat(0.8f) }
        inF2.flip()
        procF.queueInput(inF2)
        val outF2 = procF.output.order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0.8f, outF2.getFloat(0), 1e-4f)
        assertEquals(0f, outF2.getFloat((fFrames - 1) * 8), 1e-5f)
    }

    // -------------------------------------------------------------------------
    // Paket A3: ReplayGain Pro Binary Tag Parser & Volume Calculation
    // -------------------------------------------------------------------------

    @Test
    fun replayGainParserHandlesFlacOpusMp3Mp4AndPeakClippingGuard() {
        // 1) FLAC VORBIS_COMMENT
        val flacBytes = buildTestFlac(
            comments = listOf(
                "TITLE=Track One",
                "REPLAYGAIN_TRACK_GAIN=-6.50 dB",
                "REPLAYGAIN_TRACK_PEAK=0.980000",
                "REPLAYGAIN_ALBUM_GAIN=-4.00 dB",
                "REPLAYGAIN_ALBUM_PEAK=1.000000"
            ),
            audioPayload = byteArrayOf(0x11, 0x22, 0x33, 0x44)
        )
        val flacRg = ReplayGainTagParser.parseBytes(flacBytes)
        assertEquals(-6.50, flacRg.trackGainDb!!, 1e-3)
        assertEquals(0.98, flacRg.trackPeak!!, 1e-3)
        assertEquals(-4.00, flacRg.albumGainDb!!, 1e-3)

        // Track vs Album mode selection
        val trackVol = ReplayGainTagParser.computeLinearVolume(
            flacRg,
            ReplayGainConfig(mode = ReplayGainMode.TRACK, preampWithTagDb = 0f)
        )
        val albumVol = ReplayGainTagParser.computeLinearVolume(
            flacRg,
            ReplayGainConfig(mode = ReplayGainMode.ALBUM, preampWithTagDb = 0f)
        )
        assertTrue("Track (-6.5 dB) should be quieter than Album (-4.0 dB)", trackVol < albumVol)

        // Peak clipping guard: +6 dB gain on peak=0.98 must clamp linear gain <= 1/0.98 (<= 1.0)
        val highGainTags = ReplayGainTags(trackGainDb = 6.0, trackPeak = 0.98)
        val guardedVol = ReplayGainTagParser.computeLinearVolume(
            highGainTags,
            ReplayGainConfig(mode = ReplayGainMode.TRACK, preampWithTagDb = 0f, preventClipping = true)
        )
        assertTrue("Peak guard must stay <= 1.0f", guardedVol <= 1.0f)

        // 2) Ogg Opus R128_TRACK_GAIN (-512 / 256 = -2.0 dB + 5.0 dB offset = +3.0 dB)
        val opusOut = ByteArrayOutputStream()
        opusOut.write("OggS".toByteArray(Charsets.US_ASCII))
        opusOut.write(ByteArray(24))
        opusOut.write("OpusTags".toByteArray(Charsets.US_ASCII))
        writeLe32(opusOut, 4)
        opusOut.write("opus".toByteArray(Charsets.US_ASCII))
        writeLe32(opusOut, 1)
        val r128 = "R128_TRACK_GAIN=-512".toByteArray(Charsets.UTF_8)
        writeLe32(opusOut, r128.size)
        opusOut.write(r128)
        val opusRg = ReplayGainTagParser.parseBytes(opusOut.toByteArray())
        assertEquals(3.0, opusRg.trackGainDb!!, 1e-3)

        // 3) MP3 ID3v2.3 TXXX
        val mp3Bytes = buildTestMp3WithId3(
            txxxDesc = "REPLAYGAIN_TRACK_GAIN",
            txxxVal = "-7.25 dB",
            mpegPayload = byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x90.toByte(), 0x00)
        )
        val mp3Rg = ReplayGainTagParser.parseBytes(mp3Bytes)
        assertEquals(-7.25, mp3Rg.trackGainDb!!, 1e-3)

        // 4) MP4 freeform ---- atom
        val mp4Bytes = buildTestMp4Freeform("replaygain_track_gain", "-5.10 dB")
        val mp4Rg = ReplayGainTagParser.parseBytes(mp4Bytes)
        assertEquals(-5.10, mp4Rg.trackGainDb!!, 1e-3)
    }

    // -------------------------------------------------------------------------
    // Paket A/D: .shyntax-preset Multi-Preset Bundle Export/Import + SHA-256
    // -------------------------------------------------------------------------

    @Test
    fun presetBundleRoundTripsAndRejectsTamperedSha256() {
        val base = AudioEffectSettings()
        val p1 = base.copy(
            eqEnabled = true,
            eqPreamp = -2.5f,
            eqLevels = List(31) { if (it == 0) 4.0f else 0f }
        )
        val p2 = base.copy(
            eqEnabled = true,
            eqParametricActive = true,
            eqPreamp = -1.5f,
            parametricGains = listOf(2.5f, -1.0f, 0f, 1.5f, 0f)
        )
        val bundle = EqProfileCodec.exportPresetBundleJson(
            listOf("IEM [Warm]" to p1, "Studio {Flat}" to p2),
            limiterEnabled = true
        )
        assertTrue(bundle.contains("\"shyntax-preset-bundle-v1\""))
        assertTrue(bundle.contains("\"sha256\""))

        val imported = EqProfileCodec.importPresetBundleJson(bundle, base)
        assertEquals(2, imported.size)
        assertEquals("IEM [Warm]", imported[0].name)
        assertEquals(4.0f, imported[0].settings.eqLevels[0], 1e-2f)
        assertEquals("Studio {Flat}", imported[1].name)
        assertTrue(imported[1].settings.eqParametricActive)
        assertEquals(2.5f, imported[1].settings.parametricGains[0], 1e-2f)

        // Tamper a single gain value without updating sha256 -> must be rejected
        val tampered = bundle.replace("4.00", "9.00")
        assertTrue("Tampered bundle must fail SHA-256 verification", EqProfileCodec.importPresetBundleJson(tampered, base).isEmpty())
    }

    // -------------------------------------------------------------------------
    // Paket B1: Lyrics Sync Offset Persistence
    // -------------------------------------------------------------------------

    @Test
    fun applyLrcOffsetInsertsReplacesAndClearsCleanly() {
        val raw = "[00:10.00]Line one\n[00:15.50]Line two"
        val withPos = applyLrcOffset(raw, 300L)
        assertEquals(300L, parseLrcOffsetMs(withPos))
        assertEquals(2, parseLyrics(withPos).size)

        val replaced = applyLrcOffset(withPos, -500L)
        assertEquals(-500L, parseLrcOffsetMs(replaced))
        assertEquals(2, parseLyrics(replaced).size)

        val cleared = applyLrcOffset(replaced, 0L)
        assertEquals(0L, parseLrcOffsetMs(cleared))
        assertFalse(cleared.contains("[offset:"))
    }

    // -------------------------------------------------------------------------
    // Paket B2 & B3: Folder Browser/Blacklist, Smart Playlists & Stats
    // -------------------------------------------------------------------------

    @Test
    fun folderTreeBlacklistAndSmartPlaylistsWorkEndToEnd() {
        val t1 = Track(
            uri = Uri.parse("content://shyntax/1.flac"),
            title = "Audiophile Test",
            artist = "Miles",
            album = "Kind of Blue",
            durationMs = 300_000L,
            folderPath = "Music/Jazz/Miles",
            folderName = "Miles"
        )
        val t2 = Track(
            uri = Uri.parse("content://shyntax/2.mp3"),
            title = "Voice Note",
            artist = "Unknown",
            album = "WA",
            durationMs = 15_000L,
            folderPath = "WhatsApp/Media/WhatsApp Audio",
            folderName = "WhatsApp Audio"
        )
        val t3 = Track(
            uri = Uri.parse("content://shyntax/3.mp3"),
            title = "Never Played",
            artist = "Daft",
            album = "RAM",
            durationMs = 240_000L,
            folderPath = "Music/Electronic",
            folderName = "Electronic"
        )

        FolderBlacklistStore.saveExcluded(context, setOf("WhatsApp Audio"))
        val excluded = FolderBlacklistStore.loadExcluded(context)
        assertTrue(FolderBlacklistStore.isPathExcluded(t2.folderPath, excluded))
        assertFalse(FolderBlacklistStore.isPathExcluded(t1.folderPath, excluded))

        val rootFolders = FolderTreeBuilder.childFoldersAt(listOf(t1, t2, t3), "", excluded)
        assertEquals(2, rootFolders.size)
        val musicChildren = FolderTreeBuilder.childFoldersAt(listOf(t1, t2, t3), "Music", excluded)
        assertEquals(listOf("Electronic", "Jazz"), musicChildren.map { it.name })

        // Ratings & stats
        TrackStatsAndRatingsStore.recordPlay(context, t1.uri.toString(), t1.durationMs, nowMs = 1_000L)
        TrackStatsAndRatingsStore.recordPlay(context, t1.uri.toString(), t1.durationMs, nowMs = 2_000L)
        val stats = TrackStatsAndRatingsStore.setRating(context, t1.uri.toString(), 5, nowMs = 3_000L)
        assertEquals(2, stats[t1.uri.toString()]?.playCount)
        assertEquals(5, stats[t1.uri.toString()]?.rating)

        val visible = listOf(t1, t3)
        assertEquals(listOf(t1), SmartPlaylistEngine.resolve(SmartPlaylistKind.HIRES_LOSSLESS, visible, stats))
        assertEquals(listOf(t1), SmartPlaylistEngine.resolve(SmartPlaylistKind.MOST_PLAYED, visible, stats))
        assertEquals(listOf(t1), SmartPlaylistEngine.resolve(SmartPlaylistKind.TOP_RATED, visible, stats))
        assertEquals(listOf(t3), SmartPlaylistEngine.resolve(SmartPlaylistKind.NEVER_PLAYED, visible, stats))

        val summary = SmartPlaylistEngine.computeSummary(visible, stats)
        assertEquals(2, summary.totalPlays)
        assertEquals(10L, summary.totalListenMinutes)
        assertEquals(1, summary.ratedCount)
        assertEquals("Miles", summary.topArtists.first().first)
    }

    // -------------------------------------------------------------------------
    // Paket B4: Streaming SAF-Safe Binary Audio Tag Editor (FLAC & MP3)
    // -------------------------------------------------------------------------

    @Test
    fun audioTagEditorRewritesFlacAndMp3WhilePreservingReplayGainArtworkAndAudioFrames() {
        val flacAudioPayload = byteArrayOf(0xFF.toByte(), 0xF8.toByte(), 0x69, 0x18, 0x42, 0x77)
        val origFlac = buildTestFlac(
            comments = listOf("TITLE=Old Title", "REPLAYGAIN_TRACK_GAIN=-5.50 dB"),
            audioPayload = flacAudioPayload,
            includeFakePicture = true
        )
        val flacOut = ByteArrayOutputStream()
        val flacRes = AudioTagEditor.rewriteStream(
            ByteArrayInputStream(origFlac),
            flacOut,
            EditableTrackTags(
                title = "New FLAC Title",
                artist = "New Artist",
                album = "Master Album",
                year = "2026",
                genre = "Jazz",
                trackNumber = "03"
            )
        )
        assertTrue("FLAC rewrite must succeed: $flacRes", flacRes is TagWriteResult.Success)
        val rewrittenFlac = flacOut.toByteArray()
        assertEquals("fLaC", String(rewrittenFlac, 0, 4, Charsets.US_ASCII))
        val textFlac = String(rewrittenFlac, Charsets.UTF_8)
        assertTrue(textFlac.contains("TITLE=New FLAC Title"))
        assertTrue(textFlac.contains("ARTIST=New Artist"))
        assertTrue(textFlac.contains("ALBUM=Master Album"))
        assertTrue(textFlac.contains("DATE=2026"))
        assertTrue(textFlac.contains("GENRE=Jazz"))
        assertTrue(textFlac.contains("TRACKNUMBER=03"))
        // Preserved ReplayGain & PICTURE block & raw audio bytes at tail
        assertEquals(-5.50, ReplayGainTagParser.parseBytes(rewrittenFlac).trackGainDb!!, 1e-3)
        assertTrue("PICTURE block payload must be preserved", textFlac.contains("FAKEJPEG"))
        assertArrayEquals(
            "Audio frames must be bit-for-bit identical",
            flacAudioPayload,
            rewrittenFlac.copyOfRange(rewrittenFlac.size - flacAudioPayload.size, rewrittenFlac.size)
        )

        // MP3 with existing ID3v2.3 TXXX ReplayGain + APIC cover art
        val mpegPayload = byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x90.toByte(), 0x64, 0x12, 0x34, 0x56)
        val origMp3 = buildTestMp3WithId3(
            txxxDesc = "REPLAYGAIN_TRACK_GAIN",
            txxxVal = "-4.75 dB",
            mpegPayload = mpegPayload,
            includeFakeApic = true
        )
        val mp3Out = ByteArrayOutputStream()
        val mp3Res = AudioTagEditor.rewriteStream(
            ByteArrayInputStream(origMp3),
            mp3Out,
            EditableTrackTags(title = "New MP3 Title", artist = "MP3 Artist", album = "MP3 Album", year = "2025")
        )
        assertTrue("MP3 rewrite must succeed: $mp3Res", mp3Res is TagWriteResult.Success)
        val rewrittenMp3 = mp3Out.toByteArray()
        assertEquals("ID3", String(rewrittenMp3, 0, 3, Charsets.US_ASCII))
        assertEquals(-4.75, ReplayGainTagParser.parseBytes(rewrittenMp3).trackGainDb!!, 1e-3)
        assertTrue("APIC frame must be preserved", String(rewrittenMp3, Charsets.ISO_8859_1).contains("APIC"))
        assertArrayEquals(
            "MPEG audio frames must be bit-for-bit identical",
            mpegPayload,
            rewrittenMp3.copyOfRange(rewrittenMp3.size - mpegPayload.size, rewrittenMp3.size)
        )

        // Unsupported container (RIFF WAV) must fail safely as Unsupported
        val wavBytes = "RIFF\u0024\u0000\u0000\u0000WAVEfmt ".toByteArray(Charsets.ISO_8859_1)
        val wavRes = AudioTagEditor.rewriteStream(
            ByteArrayInputStream(wavBytes),
            ByteArrayOutputStream(),
            EditableTrackTags("T", "A", "B")
        )
        assertTrue(wavRes is TagWriteResult.Unsupported)
    }

    // -------------------------------------------------------------------------
    // Paket C1: Android Auto / Wear OS MediaLibraryTree
    // -------------------------------------------------------------------------

    @Test
    fun mediaLibraryTreeProvidesRootCategoriesDrilldownSearchAndPlayableResolution() {
        val tracks = listOf(
            CachedTrack("content://lib/1.flac", "Blue in Green", "Miles Davis", "Kind of Blue", 327_000L, isFavorite = true),
            CachedTrack("content://lib/2.mp3", "So What", "Miles Davis", "Kind of Blue", 562_000L, isFavorite = false)
        )
        val playlists = listOf(
            ShyntaxMediaLibraryTree.SavedPlaylistEntry("Malam", listOf("content://lib/1.flac"))
        )

        val rootChildren = ShyntaxMediaLibraryTree.getChildren(ShyntaxMediaLibraryTree.ROOT_ID, tracks, emptySet(), playlists)
        assertEquals(6, rootChildren.size)
        assertTrue(rootChildren.all { it.mediaMetadata.isBrowsable == true && it.mediaMetadata.isPlayable == false })

        val hires = ShyntaxMediaLibraryTree.getChildren(ShyntaxMediaLibraryTree.HIRES_ID, tracks, emptySet(), playlists)
        assertEquals(1, hires.size)
        assertEquals("Blue in Green", hires[0].mediaMetadata.title.toString())
        assertEquals(true, hires[0].mediaMetadata.isPlayable)

        val albumItems = ShyntaxMediaLibraryTree.getChildren("${ShyntaxMediaLibraryTree.ALBUM_PREFIX}Kind of Blue", tracks, emptySet(), playlists)
        assertEquals(2, albumItems.size)

        val searchHits = ShyntaxMediaLibraryTree.search("green", tracks)
        assertEquals(1, searchHits.size)

        val unresolved = MediaItem.Builder().setMediaId("${ShyntaxMediaLibraryTree.TRACK_PREFIX}content://lib/1.flac").build()
        val resolved = ShyntaxMediaLibraryTree.resolvePlayableItems(listOf(unresolved), tracks)
        assertNotNull(resolved.first().localConfiguration)
        assertEquals("content://lib/1.flac", resolved.first().localConfiguration?.uri?.toString())
    }

    // -------------------------------------------------------------------------
    // Paket C2: Sleep Timer Pro Fade-Out & End-of-Track
    // -------------------------------------------------------------------------

    @Test
    fun sleepTimerLogicComputesRaisedCosineFadeOutAndExpiry() {
        val timer = SleepTimerState(mode = SleepTimerMode.COUNTDOWN, endTimeMs = 100_000L, fadeOutSeconds = 10)
        assertEquals(1f, SleepTimerLogic.fadeOutVolumeMultiplier(timer, 85_000L), 1e-4f)
        assertEquals(0.5f, SleepTimerLogic.fadeOutVolumeMultiplier(timer, 95_000L), 1e-2f)
        assertEquals(0f, SleepTimerLogic.fadeOutVolumeMultiplier(timer, 100_000L), 1e-4f)
        assertFalse(SleepTimerLogic.isExpired(timer, 99_999L))
        assertTrue(SleepTimerLogic.isExpired(timer, 100_000L))

        val endOfTrack = SleepTimerState(mode = SleepTimerMode.END_OF_TRACK, fadeOutSeconds = 10)
        assertEquals(1f, SleepTimerLogic.fadeOutVolumeMultiplier(endOfTrack, 999_999L), 1e-4f)
        assertFalse(SleepTimerLogic.isExpired(endOfTrack, 999_999L))
    }

    // -------------------------------------------------------------------------
    // Paket C3 & C4: Widget State & Backup/Restore v3 SHA-256 Integrity
    // -------------------------------------------------------------------------

    @Test
    fun widgetStatePersistsBadgeFavoriteAndTrackUri() {
        val state = ShyntaxWidgetState(
            title = "Nocturne",
            artist = "Chopin",
            isPlaying = true,
            formatBadge = "FLAC 24/96",
            isFavorite = true,
            trackUri = "content://track/nocturne.flac"
        )
        ShyntaxWidgetStore.save(context, state)
        val loaded = ShyntaxWidgetStore.load(context)
        assertEquals(state, loaded)
        assertEquals("FLAC 24/96", loaded.displayBadge())
    }

    @Test
    fun backupV3RoundTripsNewStoresAndRejectsTamperedSha256Integrity() {
        // Seed Paket A-C stores
        FolderBlacklistStore.saveExcluded(context, setOf("WhatsApp Audio", "Recordings"))
        TrackStatsAndRatingsStore.setRating(context, "content://track/star", 5, nowMs = 5_000L)
        DeviceAudioProfileStore.setAutoSwitchEnabled(context, true)

        val zipOut = ByteArrayOutputStream()
        assertTrue(AppBackupManager.exportToStream(context, zipOut).isSuccess)
        val zipBytes = zipOut.toByteArray()

        // Inspect backup JSON -> must be schemaVersion 3 with SHA-256 integrity
        var jsonText = ""
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                if (entry.name == AppBackupManager.ENTRY) {
                    jsonText = zis.readBytes().toString(Charsets.UTF_8)
                }
                zis.closeEntry()
            }
        }
        val root = JSONObject(jsonText)
        assertEquals(3, root.getInt("schemaVersion"))
        assertEquals("SHA-256", root.getJSONObject("integrity").getString("algorithm"))

        // Clear and restore cleanly
        clearPrefs()
        val restoreOk = AppBackupManager.restoreFromStream(context, ByteArrayInputStream(zipBytes))
        assertTrue("Valid V3 restore must succeed: ${restoreOk.exceptionOrNull()}", restoreOk.isSuccess)
        assertTrue(FolderBlacklistStore.loadExcluded(context).contains("whatsapp audio"))
        assertEquals(5, TrackStatsAndRatingsStore.loadAll(context)["content://track/star"]?.rating)
        assertTrue(DeviceAudioProfileStore.isAutoSwitchEnabled(context))

        // Tamper a preference inside shyntax-backup.json without updating integrity SHA-256
        root.getJSONObject("preferences")
            .getJSONObject(DeviceAudioProfileStore.PREFS)
            .put("auto_switch_enabled", JSONObject().put("type", "boolean").put("value", false))
        val tamperedZip = ByteArrayOutputStream().apply {
            ZipOutputStream(this).use { zip ->
                zip.putNextEntry(ZipEntry(AppBackupManager.ENTRY))
                zip.write(root.toString(2).toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }.toByteArray()

        val tamperedRes = AppBackupManager.restoreFromStream(context, ByteArrayInputStream(tamperedZip))
        assertTrue("Tampered V3 backup must be rejected", tamperedRes.isFailure)
        assertTrue("Existing local state must remain untouched after tampered restore", DeviceAudioProfileStore.isAutoSwitchEnabled(context))
    }

    // -------------------------------------------------------------------------
    // Synthetic binary test builders
    // -------------------------------------------------------------------------

    private fun buildTestFlac(
        comments: List<String>,
        audioPayload: ByteArray,
        includeFakePicture: Boolean = false
    ): ByteArray {
        val out = ByteArrayOutputStream()
        out.write("fLaC".toByteArray(Charsets.US_ASCII))
        // STREAMINFO (type 0, length 34, not last)
        out.write(0x00)
        out.write(byteArrayOf(0, 0, 34))
        out.write(ByteArray(34))

        // VORBIS_COMMENT (type 4)
        val vc = ByteArrayOutputStream()
        val vendor = "shyntax-test".toByteArray(Charsets.UTF_8)
        writeLe32(vc, vendor.size)
        vc.write(vendor)
        writeLe32(vc, comments.size)
        for (c in comments) {
            val b = c.toByteArray(Charsets.UTF_8)
            writeLe32(vc, b.size)
            vc.write(b)
        }
        val vcBytes = vc.toByteArray()
        out.write(if (includeFakePicture) 0x04 else 0x84)
        out.write(byteArrayOf((vcBytes.size shr 16).toByte(), (vcBytes.size shr 8).toByte(), vcBytes.size.toByte()))
        out.write(vcBytes)

        if (includeFakePicture) {
            val pic = "FAKEJPEGDATA".toByteArray(Charsets.US_ASCII)
            out.write(0x86) // last + PICTURE (type 6)
            out.write(byteArrayOf(0, 0, pic.size.toByte()))
            out.write(pic)
        }
        out.write(audioPayload)
        return out.toByteArray()
    }

    private fun buildTestMp3WithId3(
        txxxDesc: String,
        txxxVal: String,
        mpegPayload: ByteArray,
        includeFakeApic: Boolean = false
    ): ByteArray {
        val frames = ByteArrayOutputStream()
        val txxxBody = ByteArrayOutputStream().apply {
            write(0) // ISO-8859-1
            write(txxxDesc.toByteArray(Charsets.ISO_8859_1))
            write(0)
            write(txxxVal.toByteArray(Charsets.ISO_8859_1))
        }.toByteArray()
        writeId3Frame(frames, "TXXX", txxxBody)
        if (includeFakeApic) {
            writeId3Frame(frames, "APIC", byteArrayOf(0, 'j'.code.toByte(), 'p'.code.toByte(), 'g'.code.toByte(), 0, 3, 0, 1, 2, 3))
        }
        val frameBytes = frames.toByteArray()
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 3, 0, 0))
        val sz = frameBytes.size
        out.write((sz shr 21) and 0x7F)
        out.write((sz shr 14) and 0x7F)
        out.write((sz shr 7) and 0x7F)
        out.write(sz and 0x7F)
        out.write(frameBytes)
        out.write(mpegPayload)
        return out.toByteArray()
    }

    private fun writeId3Frame(out: ByteArrayOutputStream, id: String, body: ByteArray) {
        out.write(id.toByteArray(Charsets.ISO_8859_1))
        out.write((body.size shr 24) and 0xFF)
        out.write((body.size shr 16) and 0xFF)
        out.write((body.size shr 8) and 0xFF)
        out.write(body.size and 0xFF)
        out.write(0)
        out.write(0)
        out.write(body)
    }

    private fun buildTestMp4Freeform(name: String, value: String): ByteArray {
        val meanPayload = ByteArray(4) + "com.apple.iTunes".toByteArray(Charsets.US_ASCII)
        val namePayload = ByteArray(4) + name.toByteArray(Charsets.UTF_8)
        val dataPayload = ByteArray(8) + value.toByteArray(Charsets.UTF_8)
        val freeformBody = mp4Atom("mean", meanPayload) + mp4Atom("name", namePayload) + mp4Atom("data", dataPayload)
        return mp4Atom("ftyp", "M4A \u0000\u0000\u0000\u0000M4A ".toByteArray(Charsets.ISO_8859_1)) +
            mp4Atom("----", freeformBody)
    }

    private fun mp4Atom(type: String, payload: ByteArray): ByteArray {
        val total = 8 + payload.size
        return ByteArrayOutputStream().apply {
            write((total shr 24) and 0xFF)
            write((total shr 16) and 0xFF)
            write((total shr 8) and 0xFF)
            write(total and 0xFF)
            write(type.toByteArray(Charsets.ISO_8859_1))
            write(payload)
        }.toByteArray()
    }

    private fun writeLe32(out: ByteArrayOutputStream, v: Int) {
        out.write(v and 0xFF)
        out.write((v shr 8) and 0xFF)
        out.write((v shr 16) and 0xFF)
        out.write((v shr 24) and 0xFF)
    }
}
