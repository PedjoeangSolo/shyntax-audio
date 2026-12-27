package com.shyntax.audio

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowApplication

/**
 * Theme tests: what a stored choice resolves to, whether both palettes are
 * actually readable, and whether the real [MainActivity] comes up dark or
 * light as asked.
 *
 * The Compose cases measure the drawn window rather than trusting a state
 * flag, because the bug they guard against is exactly a flag that flips
 * while the screens keep painting dark constants. They can't prove the
 * status-bar insets, though: Robolectric gives the window no real system
 * bars, so "the header clears the clock" still needs King's phone.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h915dp-xxhdpi")
class ShyntaxThemeTest {

    @get:Rule
    val composeRule = createEmptyComposeRule()

    private var scenario: ActivityScenario<MainActivity>? = null
    private var launched: MainActivity? = null

    @Before
    fun setUp() {
        // Same proven harness as UiPreviewScreenshotTest: zero animator
        // duration, auto-advancing clock, PendingFrame.settle after clicks.
        android.provider.Settings.Global.putFloat(
            ApplicationProvider.getApplicationContext<Context>().contentResolver,
            android.provider.Settings.Global.ANIMATOR_DURATION_SCALE,
            0f
        )
        DspRuntimeState.resetForTests()
        AudioAnalysisState.reset()
    }

    @After
    fun tearDown() {
        FrameDiagnostics.stopAndReport()
        scenario?.close()
        scenario = null
        launched = null
        DspRuntimeState.resetForTests()
        AudioAnalysisState.reset()
    }

    // ------------------------------------------------------------------
    // Stored choice and migration
    // ------------------------------------------------------------------

    @Test
    fun nothingStoredKeepsTheDarkIceBlueTheAppHasAlwaysShown() {
        assertEquals(
            ShyntaxThemeMode.DARK,
            ShyntaxThemeSettings.resolveStoredMode(null, null, null)
        )
        assertEquals(
            ShyntaxThemeMode.DARK,
            ShyntaxThemeSettings.resolveStoredMode("  ", null, null)
        )
    }

    @Test
    fun currentStoredValuesRoundTrip() {
        ShyntaxThemeMode.entries.forEach { mode ->
            assertEquals(
                mode,
                ShyntaxThemeSettings.resolveStoredMode(mode.storedValue, null, null)
            )
        }
        // Case and stray spaces from a hand-edited backup shouldn't lose the choice.
        assertEquals(
            ShyntaxThemeMode.LIGHT,
            ShyntaxThemeSettings.resolveStoredMode(" Light ", null, null)
        )
    }

    @Test
    fun legacyBooleanAndStringChoicesLandOnTheEquivalentMode() {
        assertEquals(
            ShyntaxThemeMode.DARK,
            ShyntaxThemeSettings.resolveStoredMode(null, legacyDarkBoolean = true, null)
        )
        assertEquals(
            ShyntaxThemeMode.LIGHT,
            ShyntaxThemeSettings.resolveStoredMode(null, legacyDarkBoolean = false, null)
        )
        assertEquals(
            ShyntaxThemeMode.LIGHT,
            ShyntaxThemeSettings.resolveStoredMode(null, null, "Terang")
        )
        assertEquals(
            ShyntaxThemeMode.AUTO,
            ShyntaxThemeSettings.resolveStoredMode(null, null, "sistem")
        )
    }

    @Test
    fun unrecognisedCurrentValueFallsBackWithoutResurrectingAnOlderChoice() {
        // The newest choice is still the newest, even when it's broken.
        assertEquals(
            ShyntaxThemeMode.DARK,
            ShyntaxThemeSettings.resolveStoredMode(
                "sepia",
                legacyDarkBoolean = false,
                legacyThemeString = "Terang"
            )
        )
    }

    @Test
    fun autoFollowsThePhoneAndTheOtherTwoDoNot() {
        assertTrue(ShyntaxThemeMode.AUTO.resolvesToDark(systemInDarkTheme = true))
        assertFalse(ShyntaxThemeMode.AUTO.resolvesToDark(systemInDarkTheme = false))
        assertTrue(ShyntaxThemeMode.DARK.resolvesToDark(systemInDarkTheme = false))
        assertFalse(ShyntaxThemeMode.LIGHT.resolvesToDark(systemInDarkTheme = true))
    }

    @Test
    fun preferencesSaveLoadAndLeaveAnUnknownValueAlone() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences(ShyntaxThemeSettings.PREFS, Context.MODE_PRIVATE)
        prefs.edit().clear().commit()

        assertEquals(ShyntaxThemeMode.DARK, ShyntaxThemeSettings.load(context))

        ShyntaxThemeSettings.save(context, ShyntaxThemeMode.AUTO)
        assertEquals(ShyntaxThemeMode.AUTO, ShyntaxThemeSettings.load(context))
        assertEquals("auto", prefs.getString(ShyntaxThemeSettings.KEY_THEME_MODE, null))

        // A legacy boolean on its own still counts.
        prefs.edit().clear().putBoolean("dark_mode", false).commit()
        assertEquals(ShyntaxThemeMode.LIGHT, ShyntaxThemeSettings.load(context))

        // Reading never rewrites what King has stored.
        prefs.edit().clear().putString(ShyntaxThemeSettings.KEY_THEME_MODE, "sepia").commit()
        assertEquals(ShyntaxThemeMode.DARK, ShyntaxThemeSettings.load(context))
        assertEquals("sepia", prefs.getString(ShyntaxThemeSettings.KEY_THEME_MODE, null))
        prefs.edit().clear().commit()
    }

    // ------------------------------------------------------------------
    // Contrast
    // ------------------------------------------------------------------

    @Test
    fun everyTextTokenIsReadableOnEverySurfaceInBothThemes() {
        listOf("Gelap" to ShyntaxDarkPalette, "Terang" to ShyntaxLightPalette).forEach { (name, p) ->
            val surfaces = listOf(
                "background" to p.background,
                "panel" to p.panel,
                "panelRaised" to p.panelRaised,
                "selectedFill" to p.selectedFill,
                "bottomBar" to p.bottomBar
            )
            val inks = listOf(
                "text" to p.text,
                "muted" to p.muted,
                "ice" to p.ice,
                "warning" to p.warning,
                "danger" to p.danger
            )
            inks.forEach { (inkName, ink) ->
                surfaces.forEach { (surfaceName, surface) ->
                    val ratio = contrastRatio(ink, surface)
                    assertTrue(
                        "$name: $inkName on $surfaceName is ${"%.2f".format(ratio)}:1, under 4.5:1",
                        ratio >= 4.5
                    )
                }
            }
            // Icons and labels that sit on a filled accent.
            assertTrue("$name: onIce on ice", contrastRatio(p.onIce, p.ice) >= 4.5)
            assertTrue(
                "$name: onPlayButton on playButton",
                contrastRatio(p.onPlayButton, p.playButton) >= 4.5
            )
        }
    }

    @Test
    fun darkPaletteKeepsTheOriginalIceBlueValues() {
        // Gelap is the identity King already knows; adding Terang must not
        // quietly repaint it.
        assertEquals(Color(0xFF62D9FF), ShyntaxDarkPalette.ice)
        assertEquals(Color(0xFF000000), ShyntaxDarkPalette.background)
        assertEquals(Color(0xFF0A0D11), ShyntaxDarkPalette.panel)
        assertEquals(Color(0xFF12181F), ShyntaxDarkPalette.panelRaised)
        assertEquals(Color(0xFF93A8BC), ShyntaxDarkPalette.muted)
    }

    // ------------------------------------------------------------------
    // The real app, drawn
    // ------------------------------------------------------------------

    @Test
    fun defaultInstallComesUpDark() {
        val activity = launchWithStoredTheme(null)
        composeRule.onNodeWithTag(ShyntaxTestTags.NOW_PLAYING_SCREEN).assertIsDisplayed()
        val luminance = drawnMeanLuminance(activity)
        assertTrue("Now Playing should be dark by default, mean luminance $luminance", luminance < 0.25)
    }

    @Test
    fun storedTerangComesUpLightOnNowPlayingLibraryAndSoundEngine() {
        val activity = launchWithStoredTheme(ShyntaxThemeMode.LIGHT)
        composeRule.onNodeWithTag(ShyntaxTestTags.NOW_PLAYING_SCREEN).assertIsDisplayed()
        val nowPlaying = drawnMeanLuminance(activity)
        assertTrue("Now Playing should be light, mean luminance $nowPlaying", nowPlaying > 0.55)

        composeRule.onNodeWithTag(ShyntaxTestTags.BOTTOM_NAV_LIBRARY).performClick()
        PendingFrame.settle(composeRule, activity)
        composeRule.onNodeWithTag(ShyntaxTestTags.LIBRARY_SCREEN).assertIsDisplayed()
        val library = drawnMeanLuminance(activity)
        assertTrue("Library should be light, mean luminance $library", library > 0.55)

        PendingFrame.scrollTo(
            composeRule, activity,
            composeRule.onNodeWithText("Mesin Suara")
        ).performClick()
        PendingFrame.settle(composeRule, activity)
        composeRule.onNodeWithTag(ShyntaxTestTags.SOUND_ENGINE_SCREEN).assertIsDisplayed()
        val soundEngine = drawnMeanLuminance(activity)
        assertTrue("Mesin Suara should be light, mean luminance $soundEngine", soundEngine > 0.55)
    }

    @Test
    @Config(sdk = [34], qualifiers = "w411dp-h915dp-night-xxhdpi")
    fun autoOnADarkPhoneComesUpDark() {
        val activity = launchWithStoredTheme(ShyntaxThemeMode.AUTO)
        composeRule.onNodeWithTag(ShyntaxTestTags.NOW_PLAYING_SCREEN).assertIsDisplayed()
        val luminance = drawnMeanLuminance(activity)
        assertTrue("Auto + night should be dark, mean luminance $luminance", luminance < 0.25)
    }

    @Test
    @Config(sdk = [34], qualifiers = "w411dp-h915dp-notnight-xxhdpi")
    fun autoOnALightPhoneComesUpLight() {
        val activity = launchWithStoredTheme(ShyntaxThemeMode.AUTO)
        composeRule.onNodeWithTag(ShyntaxTestTags.NOW_PLAYING_SCREEN).assertIsDisplayed()
        val luminance = drawnMeanLuminance(activity)
        assertTrue("Auto + notnight should be light, mean luminance $luminance", luminance > 0.55)
    }

    @Test
    fun pickingTerangInSettingsRepaintsTheAppAndStoresTheChoice() {
        val activity = launchWithStoredTheme(null)
        composeRule.onNodeWithTag(ShyntaxTestTags.BOTTOM_NAV_LIBRARY).performClick()
        PendingFrame.settle(composeRule, activity)
        composeRule.onNodeWithTag(ShyntaxTestTags.SETTINGS_BUTTON).performClick()
        PendingFrame.await(composeRule, activity) {
            composeRule.onAllNodesWithText("Tampilan dan Nuansa").fetchSemanticsNodes().isNotEmpty()
        }
        // ModalBottomSheet animates its slide-up offset on the Compose clock.
        runCatching { composeRule.mainClock.advanceTimeBy(1_000) }
        PendingFrame.settle(composeRule, activity)
        // Beta.5 Settings sheet nests theme chips under "Tampilan dan Nuansa".
        composeRule.onNodeWithText("Tampilan dan Nuansa").performClick()
        PendingFrame.settle(composeRule, activity)
        PendingFrame.scrollTo(
            composeRule, activity,
            composeRule.onNodeWithTag(ShyntaxTestTags.THEME_OPTION_LIGHT)
        ).assertIsDisplayed()

        composeRule.onNodeWithTag(ShyntaxTestTags.THEME_OPTION_LIGHT).performClick()
        PendingFrame.settle(composeRule, activity)

        val stored = activity
            .getSharedPreferences(ShyntaxThemeSettings.PREFS, Context.MODE_PRIVATE)
            .getString(ShyntaxThemeSettings.KEY_THEME_MODE, null)
        assertEquals("light", stored)

        composeRule.onNodeWithContentDescription("Tutup pengaturan").performClick()
        runCatching { composeRule.mainClock.advanceTimeBy(1_000) }
        PendingFrame.settle(composeRule, activity)
        composeRule.onNodeWithTag(ShyntaxTestTags.LIBRARY_SCREEN).assertIsDisplayed()
        val luminance = drawnMeanLuminance(activity)
        assertTrue(
            "Library should be light after picking Terang, mean luminance $luminance",
            luminance > 0.55
        )
    }

    // ------------------------------------------------------------------

    private fun launchWithStoredTheme(mode: ShyntaxThemeMode?): MainActivity {
        val context = ApplicationProvider.getApplicationContext<Context>()
        // seed() clears the appearance prefs, so the choice under test goes
        // in afterwards and before the activity reads it in onCreate.
        LibraryTestSeed.seed(context, listOf(LibraryTestSeed.SEEDED_TRACK_URI))
        if (mode != null) ShyntaxThemeSettings.save(context, mode)
        ShadowApplication.getInstance()
            .declareActionUnbindable("androidx.media3.session.MediaSessionService")
        composeRule.mainClock.autoAdvance = false
        scenario = ActivityScenario.launch(MainActivity::class.java)
        scenario!!.onActivity { launched = it }
        PendingFrame.await(composeRule, launched!!) {
            composeRule.onAllNodesWithTag(ShyntaxTestTags.NOW_PLAYING_SCREEN)
                .fetchSemanticsNodes().isNotEmpty()
        }
        PendingFrame.await(composeRule, launched!!) {
            composeRule.onAllNodesWithText("Belum ada lagu").fetchSemanticsNodes().isEmpty()
        }
        PendingFrame.settle(composeRule, launched!!)
        FrameDiagnostics.start(javaClass.simpleName, launched!!)
        return launched!!
    }

    /**
     * Mean luminance of the window as drawn, 0.0 black to 1.0 white. A light
     * Now Playing still carries the dark artwork placeholder, so the
     * thresholds sit well away from both real values instead of pretending
     * to be a pixel-perfect screenshot comparison.
     */
    private fun drawnMeanLuminance(activity: MainActivity): Double {
        PendingFrame.settle(composeRule, activity)
        var mean = -1.0
        composeRule.runOnUiThread {
            val view = activity.window.decorView
            check(view.width > 0 && view.height > 0) { "decor view not measured" }
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            try {
                view.draw(Canvas(bitmap))
                var total = 0.0
                var samples = 0
                val stepX = max(1, bitmap.width / 60)
                val stepY = max(1, bitmap.height / 120)
                var y = stepY / 2
                while (y < bitmap.height) {
                    var x = stepX / 2
                    while (x < bitmap.width) {
                        val pixel = bitmap.getPixel(x, y)
                        total += (
                            0.2126 * android.graphics.Color.red(pixel) +
                                0.7152 * android.graphics.Color.green(pixel) +
                                0.0722 * android.graphics.Color.blue(pixel)
                            ) / 255.0
                        samples++
                        x += stepX
                    }
                    y += stepY
                }
                mean = total / samples
            } finally {
                bitmap.recycle()
            }
        }
        println("THEME_LUMINANCE mean=$mean")
        return mean
    }

    private fun contrastRatio(a: Color, b: Color): Double {
        val la = relativeLuminance(a)
        val lb = relativeLuminance(b)
        return (max(la, lb) + 0.05) / (min(la, lb) + 0.05)
    }

    private fun relativeLuminance(color: Color): Double {
        fun channel(c: Float): Double {
            val v = c.toDouble()
            return if (v <= 0.04045) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * channel(color.red) +
            0.7152 * channel(color.green) +
            0.0722 * channel(color.blue)
    }
}
