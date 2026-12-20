package com.shyntax.audio

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ActivityScenario
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Navigation and live-state tests for the full-screen Sound Engine hub
 * (Mesin + Diagnostik tabs) driven through [MainActivity] under Robolectric.
 */
@RunWith(RobolectricTestRunner::class)
// Same proven configuration as UiPreviewScreenshotTest, which drives the
// identical navigation and passes. The default legacy graphics mode at
// mdpi never reached idle around the TabRow (60 s AppNotIdleException in
// every case, CI run 50641770385), while native graphics settles at once.
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h915dp-xxhdpi")
class SoundEngineNavigationTest {

    @get:Rule
    val composeRule = createEmptyComposeRule()

    private var scenario: ActivityScenario<MainActivity>? = null
    private var launched: MainActivity? = null

    @Before
    fun setUp() {
        // Material3 selection/ripple animations on the Sound Engine screen
        // (chips, switch, bottom bar) intermittently never reach idle under
        // Robolectric's auto-advancing clock: 60 s AppNotIdleException on
        // CI 50643221706 / 50643983715 / 50644789545, while the identical
        // navigation passed on other runs and in the compact preview.
        // These tests assert navigation and capture previews, not animation
        // timing, so the clock stays manual and waitForIdle() waits for
        // recomposition instead of for animations that Robolectric will
        // not finish. waitUntil() still advances time where a condition
        // genuinely needs it.
        composeRule.mainClock.autoAdvance = false
        DspRuntimeState.resetForTests()
        AudioAnalysisState.reset()
    }

    @After
    fun tearDown() {
        scenario?.close()
        scenario = null
        launched = null
        DspRuntimeState.resetForTests()
        AudioAnalysisState.reset()
    }

    private fun launchSeededNowPlaying(): MainActivity {
        scenario = LibraryTestSeed.launch(listOf(LibraryTestSeed.SEEDED_TRACK_URI))
        scenario!!.onActivity { launched = it }
        composeRule.waitUntil(timeoutMillis = 10_000) {
            composeRule.onAllNodesWithTag(ShyntaxTestTags.NOW_PLAYING_SCREEN)
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitForIdle()
        return launched!!
    }

    private fun pressBack(activity: MainActivity) {
        composeRule.runOnUiThread { activity.onBackPressedDispatcher.onBackPressed() }
        assertFalse(
            "Back fell through and finished the activity unexpectedly",
            activity.isFinishing
        )
        LibraryTestSeed.settleAfterExternalChange(composeRule, "sound-engine-back", activity)
        // settleAfterExternalChange re-enables autoAdvance; see setUp().
        composeRule.mainClock.autoAdvance = false
    }

    @Test
    fun openFromNowPlaying_bottomAudioTab_showsMesinTabAndThreeModeOptions() {
        launchSeededNowPlaying()

        composeRule.onNodeWithTag(ShyntaxTestTags.BOTTOM_NAV_AUDIO).performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithTag(ShyntaxTestTags.SOUND_ENGINE_SCREEN).assertIsDisplayed()
        composeRule.onNodeWithTag(ShyntaxTestTags.SOUND_ENGINE_PANEL_ENGINE).assertIsDisplayed()
        composeRule.onNodeWithTag(ShyntaxTestTags.SOUND_ENGINE_MODE_LEGACY).performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag(ShyntaxTestTags.SOUND_ENGINE_MODE_NATIVE).performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag(ShyntaxTestTags.SOUND_ENGINE_MODE_BYPASS).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun switchToDiagnostikTab_showsAllThreeDiagnosticLayers() {
        launchSeededNowPlaying()

        composeRule.onNodeWithTag(ShyntaxTestTags.BOTTOM_NAV_AUDIO).performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(ShyntaxTestTags.SOUND_ENGINE_TAB_DIAGNOSTICS).performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithTag(ShyntaxTestTags.SOUND_ENGINE_PANEL_DIAGNOSTICS).assertIsDisplayed()
        composeRule.onNodeWithTag(ShyntaxTestTags.DIAGNOSTICS_LAYER_SOURCE).performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag(ShyntaxTestTags.DIAGNOSTICS_LAYER_PROCESS).performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag(ShyntaxTestTags.DIAGNOSTICS_LAYER_OUTPUT).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun backFromSoundEngine_openedFromNowPlaying_returnsToNowPlaying() {
        val activity = launchSeededNowPlaying()

        composeRule.onNodeWithTag(ShyntaxTestTags.BOTTOM_NAV_AUDIO).performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(ShyntaxTestTags.SOUND_ENGINE_SCREEN).assertIsDisplayed()

        pressBack(activity)

        composeRule.onNodeWithTag(ShyntaxTestTags.SOUND_ENGINE_SCREEN).assertDoesNotExist()
        composeRule.onNodeWithTag(ShyntaxTestTags.NOW_PLAYING_SCREEN).assertIsDisplayed()
    }

    @Test
    fun backFromSoundEngine_openedFromLibrary_returnsToLibrary() {
        val activity = launchSeededNowPlaying()

        composeRule.onNodeWithTag(ShyntaxTestTags.BOTTOM_NAV_LIBRARY).performClick()
        composeRule.waitUntil(timeoutMillis = 10_000) {
            composeRule.onAllNodesWithText("Semua Lagu")
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(ShyntaxTestTags.LIBRARY_SCREEN).assertIsDisplayed()
        composeRule.onNodeWithTag(ShyntaxTestTags.BOTTOM_NAV_AUDIO).performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(ShyntaxTestTags.SOUND_ENGINE_SCREEN).assertIsDisplayed()

        pressBack(activity)

        composeRule.onNodeWithTag(ShyntaxTestTags.SOUND_ENGINE_SCREEN).assertDoesNotExist()
        composeRule.onNodeWithTag(ShyntaxTestTags.LIBRARY_SCREEN).assertIsDisplayed()
        composeRule.onNodeWithText("MUSIC LIBRARY").assertIsDisplayed()
    }

    @Test
    fun tapNowPlayingStatusCard_opensDiagnostikTabDirectly_andBackReturnsToNowPlaying() {
        val activity = launchSeededNowPlaying()

        composeRule.onNodeWithTag(ShyntaxTestTags.NOW_PLAYING_STATUS_CARD)
            .performScrollTo()
            .performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithTag(ShyntaxTestTags.SOUND_ENGINE_SCREEN).assertIsDisplayed()
        composeRule.onNodeWithTag(ShyntaxTestTags.SOUND_ENGINE_PANEL_DIAGNOSTICS).assertIsDisplayed()
        composeRule.onNodeWithTag(ShyntaxTestTags.DIAGNOSTICS_LAYER_SOURCE).performScrollTo().assertIsDisplayed()

        pressBack(activity)

        composeRule.onNodeWithTag(ShyntaxTestTags.SOUND_ENGINE_SCREEN).assertDoesNotExist()
        composeRule.onNodeWithTag(ShyntaxTestTags.NOW_PLAYING_SCREEN).assertIsDisplayed()
    }

    @Test
    fun selectBypassMode_inMesinTab_persistsAndUpdatesRuntimeStateSafely() {
        val activity = launchSeededNowPlaying()

        composeRule.onNodeWithTag(ShyntaxTestTags.BOTTOM_NAV_AUDIO).performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithTag(ShyntaxTestTags.SOUND_ENGINE_MODE_BYPASS)
            .performScrollTo()
            .performClick()
        composeRule.waitForIdle()

        assertEquals(DspProcessingMode.BYPASS, AudioEffectSettingsStore.loadDspMode(activity))
        assertEquals(DspProcessingMode.BYPASS, DspRuntimeState.uiStatus.requestedMode)
        assertEquals(EffectiveDspMode.BYPASS, DspRuntimeState.uiStatus.effectiveMode)
    }
}
