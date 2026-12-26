package com.shyntax.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShyntaxFeatureLogicTest {

    @Test
    fun crossfadeFadesInAndOut() {
        assertEquals(1f, ShyntaxFeatureLogic.crossfadeVolume(30_000, 60_000, 0), 0.001f)
        assertEquals(0f, ShyntaxFeatureLogic.crossfadeVolume(0, 60_000, 4), 0.001f)
        assertEquals(0.5f, ShyntaxFeatureLogic.crossfadeVolume(2_000, 60_000, 4), 0.001f)
        assertEquals(1f, ShyntaxFeatureLogic.crossfadeVolume(30_000, 60_000, 4), 0.001f)
        assertEquals(0.5f, ShyntaxFeatureLogic.crossfadeVolume(58_000, 60_000, 4), 0.001f)
    }

    @Test
    fun replayGainParsesTagAndNeverBoostsPastOne() {
        assertEquals(
            -7.5,
            ShyntaxFeatureLogic.replayGainDbFromTagText("REPLAYGAIN_TRACK_GAIN=-7.50 dB")!!,
            0.001
        )
        assertNull(ShyntaxFeatureLogic.replayGainDbFromTagText("tidak ada tag"))
        assertEquals(1f, ShyntaxFeatureLogic.replayGainVolume(null), 0.001f)
        assertEquals(1f, ShyntaxFeatureLogic.replayGainVolume(6.0), 0.001f)
        assertTrue(ShyntaxFeatureLogic.replayGainVolume(-6.0) in 0.49f..0.51f)
    }

    @Test
    fun presetDurationAdvancesOnlyWhenSet() {
        assertFalse(ShyntaxFeatureLogic.presetShouldAdvance(999_000, 0))
        assertFalse(ShyntaxFeatureLogic.presetShouldAdvance(29_999, 30))
        assertTrue(ShyntaxFeatureLogic.presetShouldAdvance(30_000, 30))
    }

    @Test
    fun settingsExportImportRoundTripsAndSanitizes() {
        val settings = ShyntaxFeatureSettings(
            crossfadeSeconds = 99,
            replayGainEnabled = true,
            controlTransparency = 0.3f,
            presetDurationSeconds = 45,
            backgroundBlurDp = 20,
            backgroundIntensity = 0.5f,
            backgroundSaturation = 1.4f,
            headsetPause = false,
            headsetResume = true,
            crashEmailEnabled = true
        )
        val restored = ShyntaxFeatureLogic.importSettingsJson(
            ShyntaxFeatureLogic.exportSettingsJson(settings)
        )
        assertEquals(settings.sanitized(), restored)
        assertNull(ShyntaxFeatureLogic.importSettingsJson("{}"))
    }

    @Test
    fun searchCategoryFiltersByField() {
        assertTrue(
            trackMatchesSearchCategory(
                "On My Way", "Alan Walker", "Diamonds", "Alan Walker",
                "Music", "Album", "diamonds"
            )
        )
        assertFalse(
            trackMatchesSearchCategory(
                "On My Way", "Alan Walker", "Diamonds", "Alan Walker",
                "Music", "Album", "alan"
            )
        )
        assertTrue(
            trackMatchesSearchCategory(
                "On My Way", "Alan Walker", "Diamonds", "Alan Walker",
                "Music", "Folder", "music"
            )
        )
    }
}
