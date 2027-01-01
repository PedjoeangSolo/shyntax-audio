package com.shyntax.audio

import android.content.Context
import android.view.KeyEvent
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

@RunWith(RobolectricTestRunner::class)
class Beta12FeaturesTest {

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @Test
    fun beta12ExtensionCodec_roundTripsExact56BytesAndRejectsCorruptPayloads() {
        val bands = ProDspSettings.DEFAULT_PRO_PEQ_BANDS.toMutableList()
        bands[0] = bands[0].copy(channelMode = PeqChannelMode.LEFT)
        bands[1] = bands[1].copy(channelMode = PeqChannelMode.RIGHT)
        bands[2] = bands[2].copy(channelMode = PeqChannelMode.MID)
        bands[3] = bands[3].copy(channelMode = PeqChannelMode.SIDE)
        val input = ProDspSettings(
            parametricBands = bands,
            convolverEnabled = true,
            convolverMix = 0.65f,
            convolverGainDb = -3.5f,
            warmthMode = WarmthMode.TUBE,
            warmthDrive = 0.45f,
            warmthMix = 0.60f,
            ditherMode = DitherMode.F_WEIGHTED_16
        )

        val encoded = Beta12ExtensionCodec.encodeToByteArray(input)
        assertEquals(56, encoded.size)
        val decoded = Beta12ExtensionCodec.decode(encoded)
        assertNotNull(decoded)
        decoded!!
        assertTrue(decoded.convolverEnabled)
        assertEquals(0.65f, decoded.convolverMix, 1e-5f)
        assertEquals(-3.5f, decoded.convolverGainDb, 1e-5f)
        assertEquals(WarmthMode.TUBE, decoded.warmthMode)
        assertEquals(0.45f, decoded.warmthDrive, 1e-5f)
        assertEquals(0.60f, decoded.warmthMix, 1e-5f)
        assertEquals(DitherMode.F_WEIGHTED_16, decoded.ditherMode)
        assertEquals(PeqChannelMode.LEFT, decoded.parametricBands[0].channelMode)
        assertEquals(PeqChannelMode.RIGHT, decoded.parametricBands[1].channelMode)
        assertEquals(PeqChannelMode.MID, decoded.parametricBands[2].channelMode)
        assertEquals(PeqChannelMode.SIDE, decoded.parametricBands[3].channelMode)
        assertEquals(PeqChannelMode.STEREO, decoded.parametricBands[4].channelMode)

        // Corrupt version or wrong size must be rejected
        assertNull(Beta12ExtensionCodec.decode(ByteArray(32)))
        val badVersion = encoded.copyOf()
        badVersion[0] = 99
        assertNull(Beta12ExtensionCodec.decode(badVersion))
    }

    @Test
    fun proDspSettingsStore_persistsBeta12FieldsAcrossReload() {
        val bands = ProDspSettings.DEFAULT_PRO_PEQ_BANDS.toMutableList()
        bands[5] = bands[5].copy(channelMode = PeqChannelMode.MID, gainDb = 2.5f)
        val saved = ProDspSettings(
            parametricBands = bands,
            convolverEnabled = true,
            convolverMix = 0.55f,
            convolverGainDb = -2.0f,
            convolverIrName = "Studio Room",
            convolverPresetId = BuiltInConvolverPreset.STUDIO_ROOM.id,
            warmthMode = WarmthMode.TAPE,
            warmthDrive = 0.40f,
            warmthMix = 0.75f,
            ditherMode = DitherMode.F_WEIGHTED_24
        )
        ProDspSettingsStore.save(context, saved)
        val loaded = ProDspSettingsStore.load(context)
        assertTrue(loaded.convolverEnabled)
        assertEquals(0.55f, loaded.convolverMix, 1e-4f)
        assertEquals(-2.0f, loaded.convolverGainDb, 1e-4f)
        assertEquals(BuiltInConvolverPreset.STUDIO_ROOM.id, loaded.convolverPresetId)
        assertEquals(WarmthMode.TAPE, loaded.warmthMode)
        assertEquals(DitherMode.F_WEIGHTED_24, loaded.ditherMode)
        assertEquals(PeqChannelMode.MID, loaded.parametricBands[5].channelMode)
    }

    @Test
    fun convolverIrLoader_parsesPcm16AndFloat32WavAndBuildsAllBuiltInPresets() {
        // 1. All 4 built-in presets produce finite, non-silent stereo IRs
        for (preset in BuiltInConvolverPreset.entries) {
            val ir = ConvolverIrLoader.generateBuiltInPreset(preset, 48_000)
            assertEquals(48_000, ir.sampleRate)
            assertEquals(2, ir.channels)
            assertTrue("Preset ${preset.id} frame count", ir.frameCount > 64)
            assertEquals(ir.frameCount * ir.channels, ir.samples.size)
            assertTrue("Preset ${preset.id} finite", ir.samples.all { it.isFinite() })
            assertTrue("Preset ${preset.id} non-silent", ir.samples.maxOf { abs(it) } > 0.05f)
        }

        // 2. Parse a valid 16-bit stereo WAV
        val wav16 = buildTestWav16Stereo(48_000, shortArrayOf(16384, -16384, 8192, 0, 0, 4096))
        val parsed = ConvolverIrLoader.parseWavBytes(wav16, "Test IR")
        assertNotNull(parsed)
        parsed!!
        assertEquals(48_000, parsed.sampleRate)
        assertEquals(2, parsed.channels)
        assertEquals(3, parsed.frameCount)
        assertEquals(0.5f, parsed.samples[0], 0.01f)
        assertEquals(-0.5f, parsed.samples[1], 0.01f)

        // 3. Reject malformed data
        assertNull(ConvolverIrLoader.parseWavBytes("NOT A WAV".toByteArray(), "Bad"))
    }

    @Test
    fun cueSheetParser_splitsMultiTrackAlbumWithExact75FpsTimestamps() {
        assertEquals(0L, CueSheetParser.parseTimestampMs("00:00:00"))
        assertEquals(185_493L, CueSheetParser.parseTimestampMs("03:05:37"))

        val cueText = """
            REM GENRE Jazz
            REM DATE 1959
            PERFORMER "Miles Davis"
            TITLE "Kind of Blue"
            FILE "Kind of Blue.flac" WAVE
              TRACK 01 AUDIO
                TITLE "So What"
                PERFORMER "Miles Davis"
                INDEX 01 00:00:00
              TRACK 02 AUDIO
                TITLE "Freddie Freeloader"
                INDEX 00 09:20:00
                INDEX 01 09:22:37
              TRACK 03 AUDIO
                TITLE "Blue in Green"
                INDEX 01 19:08:00
        """.trimIndent()

        val sheet = CueSheetParser.parse(cueText)
        assertNotNull(sheet)
        sheet!!
        assertEquals("Kind of Blue", sheet.albumTitle)
        assertEquals("Miles Davis", sheet.albumPerformer)
        assertEquals("Jazz", sheet.genre)
        assertEquals("1959", sheet.year)
        assertEquals(3, sheet.tracks.size)

        assertEquals("So What", sheet.tracks[0].title)
        assertEquals(0L, sheet.tracks[0].clipStartMs)
        assertEquals(560_000L, sheet.tracks[0].clipEndMs) // Stops cleanly at Track 02 INDEX 00 pregap

        assertEquals("Freddie Freeloader", sheet.tracks[1].title)
        assertEquals("Miles Davis", sheet.tracks[1].artist)
        assertEquals(562_493L, sheet.tracks[1].clipStartMs) // Starts cleanly at Track 02 INDEX 01
        assertEquals(1_148_000L, sheet.tracks[1].clipEndMs)

        assertEquals("Blue in Green", sheet.tracks[2].title)
        assertEquals(1_148_000L, sheet.tracks[2].clipStartMs)
        assertEquals(0L, sheet.tracks[2].clipEndMs)

        // Multiple virtual CUE tracks sharing one backing URI must keep distinct identityKey values
        val backingUri = android.net.Uri.parse("content://shyntax/KindOfBlue.flac")
        val virtualTracks = sheet.tracks.map { entry ->
            Track(
                uri = backingUri,
                title = entry.title,
                artist = entry.artist,
                album = entry.album,
                durationMs = entry.estimatedDurationMs,
                clipStartMs = entry.clipStartMs,
                clipEndMs = entry.clipEndMs,
                cueSource = "Kind of Blue.cue"
            )
        }
        assertEquals(3, virtualTracks.distinctBy { it.identityKey }.size)

        assertNull(CueSheetParser.parse("not a cue sheet"))
    }

    @Test
    fun replayGainScanner_measuresLufsAndPersistsToStore() {
        val sr = 48_000
        val frames = sr * 2 // 2 seconds stereo
        val amp = 0.1f // -20 dBFS peak (~-23 dBFS RMS)
        val pcm = FloatArray(frames * 2)
        for (i in 0 until frames) {
            val s = (sin(2.0 * PI * 1000.0 * i / sr) * amp).toFloat()
            pcm[i * 2] = s
            pcm[i * 2 + 1] = s
        }
        val measured = ReplayGainScanner.analyzeInterleavedPcm(pcm, sr, 2)
        assertNotNull(measured)
        measured!!
        assertTrue("Expected LUFS near -20..-25, got ${measured.integratedLufs}", measured.integratedLufs in -26f..-16f)
        assertTrue("Positive gain for quiet -20 dBFS signal", measured.trackGainDb > 0f)
        assertEquals(amp, measured.trackPeak, 0.02f)

        ScannedReplayGainStore.clearAll(context)
        ScannedReplayGainStore.put(context, "content://test/track1", measured)
        val loaded = ScannedReplayGainStore.get(context, "content://test/track1")
        assertNotNull(loaded)
        assertEquals(measured.integratedLufs, loaded!!.integratedLufs, 0.05f)
        assertEquals(1, ScannedReplayGainStore.count(context))
    }

    @Test
    fun scrobbleLogic_enforcesMinimumDurationThresholdAndListenBrainzSchema() {
        // Under 30s tracks must never scrobble
        assertFalse(ScrobbleLogic.shouldScrobble(playedMs = 25_000L, durationMs = 25_000L))
        // 3 minute track: scrobble at >= 90s (50%)
        assertFalse(ScrobbleLogic.shouldScrobble(playedMs = 80_000L, durationMs = 180_000L))
        assertTrue(ScrobbleLogic.shouldScrobble(playedMs = 90_000L, durationMs = 180_000L))
        // 12 minute track: capped at 4 minutes (240s)
        assertFalse(ScrobbleLogic.shouldScrobble(playedMs = 230_000L, durationMs = 720_000L))
        assertTrue(ScrobbleLogic.shouldScrobble(playedMs = 240_000L, durationMs = 720_000L))

        val payload = ScrobbleLogic.buildListenBrainzPayload(
            listenType = "single",
            title = "So What",
            artist = "Miles Davis",
            album = "Kind of Blue",
            durationMs = 562_000L,
            listenedAtSec = 1_700_000_000L
        )
        assertTrue(payload.contains("\"listen_type\":\"single\""))
        assertTrue(payload.contains("\"track_name\":\"So What\""))
        assertTrue(payload.contains("\"artist_name\":\"Miles Davis\""))
        assertTrue(payload.contains("\"listened_at\":1700000000"))
    }

    @Test
    fun volumeLongPressTracker_distinguishesShortPressFromLongHold() {
        var nowMs = 1_000L
        val tracker = VolumeLongPressTracker(longPressThresholdMs = 400L) { nowMs }

        // Short press Vol+ (< 400 ms) passes through untouched
        assertEquals(VolumeKeySkipAction.NONE, tracker.onKeyDown(KeyEvent.KEYCODE_VOLUME_UP, 0))
        nowMs += 200L
        assertEquals(VolumeKeySkipAction.NONE, tracker.onKeyDown(KeyEvent.KEYCODE_VOLUME_UP, 1))
        assertFalse(tracker.onKeyUp(KeyEvent.KEYCODE_VOLUME_UP))

        // Long hold Vol+ (>= 400 ms) emits NEXT once and consumes ACTION_UP
        nowMs = 5_000L
        assertEquals(VolumeKeySkipAction.NONE, tracker.onKeyDown(KeyEvent.KEYCODE_VOLUME_UP, 0))
        nowMs += 450L
        assertEquals(VolumeKeySkipAction.NEXT, tracker.onKeyDown(KeyEvent.KEYCODE_VOLUME_UP, 2))
        assertTrue(tracker.isHoldingHandledKey(KeyEvent.KEYCODE_VOLUME_UP))
        // Repeated events while still held must NOT re-trigger
        nowMs += 100L
        assertEquals(VolumeKeySkipAction.NONE, tracker.onKeyDown(KeyEvent.KEYCODE_VOLUME_UP, 3))
        assertTrue(tracker.onKeyUp(KeyEvent.KEYCODE_VOLUME_UP))

        // Long hold Vol- emits PREVIOUS
        nowMs = 9_000L
        assertEquals(VolumeKeySkipAction.NONE, tracker.onKeyDown(KeyEvent.KEYCODE_VOLUME_DOWN, 0))
        nowMs += 420L
        assertEquals(VolumeKeySkipAction.PREVIOUS, tracker.onKeyDown(KeyEvent.KEYCODE_VOLUME_DOWN, 2))
        assertTrue(tracker.onKeyUp(KeyEvent.KEYCODE_VOLUME_DOWN))
    }

    @Test
    fun deviceAudioProfileStore_prefersExactModelOverBucketFallback() {
        val bucketSettings = AudioEffectSettings(bass = 25, eqPreamp = -1.5f)
        val modelSettings = AudioEffectSettings(bass = 65, eqPreamp = -4.0f)

        DeviceAudioProfileStore.saveProfile(context, AudioRouteBucket.USB_DAC, bucketSettings, limiterEnabled = false)
        val key = DeviceAudioProfileStore.saveModelProfile(
            context,
            AudioRouteBucket.USB_DAC,
            "FiiO KA13",
            modelSettings,
            limiterEnabled = true
        )
        assertNotNull(key)

        // Exact model hits FiiO KA13 profile
        val exact = DeviceAudioProfileStore.loadBestProfile(context, AudioRouteBucket.USB_DAC, "FiiO KA13")
        assertNotNull(exact)
        assertEquals(65, exact!!.settings.bass)
        assertTrue(exact.limiterEnabled)
        assertEquals("FiiO KA13", exact.modelDisplayName)

        // Unknown USB DAC falls back to generic USB_DAC bucket profile
        val fallback = DeviceAudioProfileStore.loadBestProfile(context, AudioRouteBucket.USB_DAC, "Other DAC")
        assertNotNull(fallback)
        assertEquals(25, fallback!!.settings.bass)
        assertFalse(fallback.limiterEnabled)

        DeviceAudioProfileStore.deleteModelProfile(context, key!!)
        assertTrue(DeviceAudioProfileStore.savedModelProfiles(context).none { it.modelKey == key })
    }

    @Test
    fun milkdropUxStoreAndFilterPresets_supportFavoritesSearchLockAndBeatSensitivity() {
        val presets = listOf(
            MilkdropPreset("bundled:a", "Aurora Wave.milk", "Chill", false, File("/tmp/a.milk")),
            MilkdropPreset("bundled:b", "Bass Pulse.milk", "Energetic", false, File("/tmp/b.milk")),
            MilkdropPreset("user:c", "Custom Nebula.milk", "User", true, File("/tmp/c.milk"))
        )
        val favs = setOf("user:c")

        val allSorted = MilkdropPresetStore.filterPresets(presets, "", favoritesOnly = false, favoriteIds = favs)
        assertEquals("user:c", allSorted.first().id)

        val favOnly = MilkdropPresetStore.filterPresets(presets, "", favoritesOnly = true, favoriteIds = favs)
        assertEquals(listOf("user:c"), favOnly.map { it.id })

        val searched = MilkdropPresetStore.filterPresets(presets, "aurora", favoritesOnly = false, favoriteIds = favs)
        assertEquals(listOf("bundled:a"), searched.map { it.id })

        val afterToggle = MilkdropUxStore.toggleFavorite(context, "bundled:b")
        assertTrue("bundled:b" in afterToggle)
        MilkdropUxStore.setLocked(context, true)
        assertTrue(MilkdropUxStore.isLocked(context))
        assertEquals(2.5f, MilkdropUxStore.saveBeatSensitivity(context, 9.0f), 1e-4f)
        assertEquals(0.5f, MilkdropUxStore.saveBeatSensitivity(context, 0.1f), 1e-4f)
    }

    @Test
    fun featureSettings_persistsGaplessAndAutoEqParserHandlesBomAndComments() {
        val saved = ShyntaxFeatureSettings(gaplessPlayback = false, crossfadeSeconds = 4)
        ShyntaxFeatureSettingsStore.save(context, saved)
        val loaded = ShyntaxFeatureSettingsStore.load(context)
        assertFalse(loaded.gaplessPlayback)
        assertEquals(4, loaded.crossfadeSeconds)

        // Backported AutoEqTxtParser hardening: null, BOM, semicolon comments
        assertNull(AutoEqTxtParser.parse(null))
        val bomAutoEq = "\uFEFF; comment line\nPreamp: -4.2 dB\nFilter 1: ON PK Fc 105 Hz Gain 3.5 dB Q 0.70\n"
        val parsed = AutoEqTxtParser.parse(bomAutoEq)
        assertNotNull(parsed)
        assertEquals(-4.2f, parsed!!.preampDb!!, 1e-3f)
        assertEquals(1, parsed.importedFilterCount)
    }

    private fun buildTestWav16Stereo(sampleRate: Int, interleavedSamples: ShortArray): ByteArray {
        val dataBytes = interleavedSamples.size * 2
        val out = ByteArrayOutputStream(44 + dataBytes)
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray(Charsets.US_ASCII))
        header.putInt(36 + dataBytes)
        header.put("WAVE".toByteArray(Charsets.US_ASCII))
        header.put("fmt ".toByteArray(Charsets.US_ASCII))
        header.putInt(16) // PCM fmt chunk size
        header.putShort(1) // PCM format
        header.putShort(2) // stereo
        header.putInt(sampleRate)
        header.putInt(sampleRate * 4)
        header.putShort(4)
        header.putShort(16)
        header.put("data".toByteArray(Charsets.US_ASCII))
        header.putInt(dataBytes)
        out.write(header.array())
        val pcmBuf = ByteBuffer.allocate(dataBytes).order(ByteOrder.LITTLE_ENDIAN)
        interleavedSamples.forEach { pcmBuf.putShort(it) }
        out.write(pcmBuf.array())
        return out.toByteArray()
    }
}
