package com.shyntax.audio

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertArrayEquals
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

/**
 * Robolectric persistence tests for Paket 1 Android Pro stores:
 * - [AudioEffectSettingsStore] PEQ filter type persistence
 * - [DeviceAudioProfileStore] per-output-device profile save/load/delete & toggle
 * - [ManualCoverStore] app-private `filesDir/custom_covers/` write/read/clear
 * - [ShyntaxWidgetStore] and [PlaybackWidgetBridge]
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AndroidProPersistenceTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        listOf(
            AudioEffectSettingsStore.DSP_PREFS,
            AudioEffectSettingsStore.EQ_PREFS,
            AudioEffectSettingsStore.AUDIO_PREFS,
            DeviceAudioProfileStore.PREFS,
            ShyntaxWidgetStore.PREFS
        ).forEach { name ->
            context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        }
        ManualCoverStore.coverDir(context).deleteRecursively()
        PlaybackWidgetBridge.onWidgetAction = null
    }

    @After
    fun tearDown() {
        PlaybackWidgetBridge.onWidgetAction = null
        ManualCoverStore.coverDir(context).deleteRecursively()
    }

    @Test
    fun audioEffectSettingsStorePersistsParametricFilterTypes() {
        val types = listOf(
            RustFilterType.HIGH_PASS,
            RustFilterType.LOW_SHELF,
            RustFilterType.PEAKING,
            RustFilterType.HIGH_SHELF,
            RustFilterType.LOW_PASS
        )
        val settings = AudioEffectSettings(
            eqEnabled = true,
            eqParametricActive = true,
            parametricFrequencies = listOf(40f, 120f, 1000f, 6000f, 15000f),
            parametricGains = listOf(0f, 3.0f, -1.5f, 2.5f, 0f),
            parametricQs = listOf(0.71f, 0.8f, 1.4f, 0.7f, 0.71f),
            parametricFilterTypes = types
        )
        AudioEffectSettingsStore.saveEq(context, settings)

        val restored = AudioEffectSettingsStore.load(context)
        assertEquals(types, restored.parametricFilterTypes)
        assertTrue(restored.eqParametricActive)
    }

    @Test
    fun deviceAudioProfileStoreRoundTripsProfilesAndAutoSwitchToggle() {
        assertFalse(DeviceAudioProfileStore.isAutoSwitchEnabled(context))
        DeviceAudioProfileStore.setAutoSwitchEnabled(context, true)
        assertTrue(DeviceAudioProfileStore.isAutoSwitchEnabled(context))

        val btSettings = AudioEffectSettings(
            bass = 40,
            crossfeed = 30,
            eqEnabled = true,
            eqParametricActive = true,
            parametricFilterTypes = listOf(
                RustFilterType.LOW_SHELF,
                RustFilterType.PEAKING,
                RustFilterType.PEAKING,
                RustFilterType.HIGH_SHELF,
                RustFilterType.LOW_PASS
            ),
            parametricGains = listOf(4.0f, 0f, -2.0f, 1.5f, 0f)
        )
        DeviceAudioProfileStore.saveProfile(context, AudioRouteBucket.BLUETOOTH, btSettings, limiterEnabled = true)

        assertEquals(setOf(AudioRouteBucket.BLUETOOTH), DeviceAudioProfileStore.savedBuckets(context))
        val loaded = DeviceAudioProfileStore.loadProfile(context, AudioRouteBucket.BLUETOOTH)
        assertNotNull(loaded)
        assertEquals(40, loaded!!.settings.bass)
        assertEquals(30, loaded.settings.crossfeed)
        assertEquals(true, loaded.limiterEnabled)
        assertEquals(RustFilterType.LOW_SHELF, loaded.settings.parametricFilterTypes[0])
        assertEquals(RustFilterType.LOW_PASS, loaded.settings.parametricFilterTypes[4])

        DeviceAudioProfileStore.deleteProfile(context, AudioRouteBucket.BLUETOOTH)
        assertNull(DeviceAudioProfileStore.loadProfile(context, AudioRouteBucket.BLUETOOTH))
        assertTrue(DeviceAudioProfileStore.savedBuckets(context).isEmpty())
    }

    @Test
    fun manualCoverStoreSavesReadsAndClearsPrivateCoverBytes() {
        val uri = "content://media/external/audio/media/991"
        val sampleJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x11, 0x22, 0xFF.toByte(), 0xD9.toByte())

        assertFalse(ManualCoverStore.hasManualCover(context, uri))
        assertNull(ManualCoverStore.readCoverBytes(context, uri))

        assertTrue(ManualCoverStore.saveCoverBytes(context, uri, sampleJpeg))
        assertTrue(ManualCoverStore.hasManualCover(context, uri))
        assertArrayEquals(sampleJpeg, ManualCoverStore.readCoverBytes(context, uri))

        assertTrue(ManualCoverStore.clearManualCover(context, uri))
        assertFalse(ManualCoverStore.hasManualCover(context, uri))
        assertNull(ManualCoverStore.readCoverBytes(context, uri))
    }

    @Test
    fun widgetStoreAndBridgeRoundTripAndDispatchActions() {
        val state = ShyntaxWidgetState(title = "Ice Horizon", artist = "Shyntax", isPlaying = true)
        ShyntaxWidgetStore.save(context, state)
        assertEquals(state, ShyntaxWidgetStore.load(context))

        // Without active PlaybackService listener, dispatch returns false safely
        assertFalse(PlaybackWidgetBridge.dispatch(ShyntaxWidgetProvider.ACTION_WIDGET_PLAY_PAUSE))

        var received: String? = null
        PlaybackWidgetBridge.onWidgetAction = { action ->
            received = action
            true
        }
        assertTrue(PlaybackWidgetBridge.dispatch(ShyntaxWidgetProvider.ACTION_WIDGET_NEXT))
        assertEquals(ShyntaxWidgetProvider.ACTION_WIDGET_NEXT, received)
    }
}
