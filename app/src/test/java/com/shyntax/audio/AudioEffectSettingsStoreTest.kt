package com.shyntax.audio

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Unit tests for [AudioEffectSettingsStore] persistence (graphic EQ, parametric EQ,
 * DSP/reverb, band_count retention, limiter key isolation, and audio session ID clearing).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AudioEffectSettingsStoreTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        listOf(
            AudioEffectSettingsStore.DSP_PREFS,
            AudioEffectSettingsStore.EQ_PREFS,
            AudioEffectSettingsStore.AUDIO_PREFS
        ).forEach { name ->
            context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        }
    }

    @Test
    fun roundTripPersistsGraphicEqDspReverbAndParametricEqExactly() {
        val levels = List(31) { idx -> ((idx - 15) * 0.5f).coerceIn(-12f, 12f) }
        val original = AudioEffectSettings(
            bass = 65,
            treble = -4,
            width = 35,
            loudness = 450,
            reverb = ReverbSettings(
                enabled = true,
                damp = 0.55f,
                filter = 0.40f,
                decay = 0.85f,
                preDelay = 0.20f,
                preDelayMix = 0.35f,
                size = 0.75f,
                mix = 0.50f
            ),
            eqEnabled = true,
            eqBandCount = 10,
            eqPreamp = 3.5f,
            eqLevels = levels,
            eqParametricActive = true,
            parametricFrequencies = listOf(55f, 220f, 950f, 3800f, 11500f),
            parametricGains = listOf(4.5f, -3.0f, 1.25f, -1.5f, 2.75f),
            parametricQs = listOf(0.7f, 1.4f, 2.1f, 0.9f, 3.2f)
        )

        AudioEffectSettingsStore.save(context, original)
        val restored = AudioEffectSettingsStore.load(context)

        assertEquals(original, restored)
    }

    @Test
    fun defaultsTo31BandPlainPathWhenEmptyAndPreservesLimiterKeyOnDspSave() {
        context.getSharedPreferences(AudioEffectSettingsStore.DSP_PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean("limiter_enabled", true)
            .commit()

        val initial = AudioEffectSettingsStore.load(context)
        assertEquals(31, initial.eqBandCount)
        assertFalse(initial.eqEnabled)
        assertFalse(initial.eqParametricActive)
        assertFalse(initial.hasActiveDsp())
        assertFalse(initial.hasNonFlatEq())

        AudioEffectSettingsStore.saveDsp(context, initial.copy(bass = 30))

        val limiterStillEnabled = context
            .getSharedPreferences(AudioEffectSettingsStore.DSP_PREFS, Context.MODE_PRIVATE)
            .getBoolean("limiter_enabled", false)
        assertTrue("Saving DSP settings must not clobber limiter_enabled", limiterStillEnabled)
        assertEquals(30, AudioEffectSettingsStore.load(context).bass)
    }

    @Test
    fun audioSessionIdWriteAndClearPreventStaleSessionReads() {
        AudioEffectSettingsStore.writeAudioSessionId(context, 4242)
        assertEquals(
            4242,
            context.getSharedPreferences(AudioEffectSettingsStore.AUDIO_PREFS, Context.MODE_PRIVATE)
                .getInt(AudioEffectSettingsStore.KEY_AUDIO_SESSION_ID, 0)
        )

        AudioEffectSettingsStore.clearAudioSessionId(context)
        assertEquals(
            0,
            context.getSharedPreferences(AudioEffectSettingsStore.AUDIO_PREFS, Context.MODE_PRIVATE)
                .getInt(AudioEffectSettingsStore.KEY_AUDIO_SESSION_ID, -1)
        )
    }

    @Test
    fun upgradesLegacyEqAndDspPrefsWithoutParametricBandCountOrDspMode() {
        val legacyLevels = List(31) { idx -> if (idx == 0) 4.0f else if (idx == 17) -3.5f else 0f }
        // Simulate pre-2.0 prefs: only legacy graphic EQ + basic DSP keys, no band_count,
        // no parametric_* keys, no reverb_* keys, and no dsp_mode key.
        context.getSharedPreferences(AudioEffectSettingsStore.EQ_PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean("enabled", true)
            .putFloat("preamp", -2.5f)
            .putString("levels", legacyLevels.joinToString(","))
            .commit()
        context.getSharedPreferences(AudioEffectSettingsStore.DSP_PREFS, Context.MODE_PRIVATE).edit()
            .putInt("bass", 55)
            .putInt("treble", 3)
            .putInt("width", 20)
            .putInt("loudness", 300)
            .commit()

        val loaded = AudioEffectSettingsStore.load(context)
        assertTrue(loaded.eqEnabled)
        assertEquals(AudioEffectSettings.DEFAULT_EQ_BAND_COUNT, loaded.eqBandCount)
        assertEquals(-2.5f, loaded.eqPreamp, 1e-5f)
        assertEquals(legacyLevels, loaded.eqLevels)
        assertFalse(loaded.eqParametricActive)
        assertEquals(AudioEffectSettings.DEFAULT_PARAMETRIC_FREQUENCIES, loaded.parametricFrequencies)
        assertEquals(AudioEffectSettings.DEFAULT_PARAMETRIC_GAINS, loaded.parametricGains)
        assertEquals(AudioEffectSettings.DEFAULT_PARAMETRIC_QS, loaded.parametricQs)
        assertEquals(55, loaded.bass)
        assertEquals(3, loaded.treble)
        assertEquals(20, loaded.width)
        assertEquals(300, loaded.loudness)
        assertEquals(ReverbSettings(), loaded.reverb)

        // Native DSP remains opt-in on upgrade; limiter stays off by default.
        assertEquals(DspProcessingMode.LEGACY, AudioEffectSettingsStore.loadDspMode(context))
        assertFalse(AudioEffectSettingsStore.loadLimiterEnabled(context))
    }

    @Test
    fun sanitizesCorruptAndOutOfRangeLegacyPrefsWithoutCrashing() {
        context.getSharedPreferences(AudioEffectSettingsStore.EQ_PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean("enabled", true)
            .putInt("band_count", 5) // invalid legacy/corrupt band count
            .putFloat("preamp", Float.NaN)
            .putString("levels", "1.0,not_a_number,3.0") // malformed short CSV
            .putString("parametric_frequencies", "bad")
            .putString("parametric_gains", "")
            .putString("parametric_qs", "1.0,2.0")
            .commit()
        context.getSharedPreferences(AudioEffectSettingsStore.DSP_PREFS, Context.MODE_PRIVATE).edit()
            .putInt("bass", 999)
            .putInt("treble", -99)
            .putInt("width", -10)
            .putInt("loudness", 5000)
            .putString(AudioEffectSettingsStore.KEY_DSP_MODE, "unknown_future_mode")
            .commit()

        val loaded = AudioEffectSettingsStore.load(context)
        assertEquals(AudioEffectSettings.DEFAULT_EQ_BAND_COUNT, loaded.eqBandCount)
        assertEquals(0f, loaded.eqPreamp, 1e-5f)
        assertEquals(AudioEffectSettings.DEFAULT_EQ_LEVELS, loaded.eqLevels)
        assertEquals(AudioEffectSettings.DEFAULT_PARAMETRIC_FREQUENCIES, loaded.parametricFrequencies)
        assertEquals(AudioEffectSettings.DEFAULT_PARAMETRIC_GAINS, loaded.parametricGains)
        assertEquals(AudioEffectSettings.DEFAULT_PARAMETRIC_QS, loaded.parametricQs)
        assertEquals(100, loaded.bass)
        assertEquals(-12, loaded.treble)
        assertEquals(0, loaded.width)
        assertEquals(1000, loaded.loudness)
        assertEquals(DspProcessingMode.LEGACY, AudioEffectSettingsStore.loadDspMode(context))
    }
}
