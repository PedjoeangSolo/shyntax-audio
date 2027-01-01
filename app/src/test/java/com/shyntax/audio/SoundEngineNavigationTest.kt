package com.shyntax.audio

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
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
        // Zero animator duration before any window attaches, so Compose
        // animations finish instantly instead of racing Robolectric's
        // idling strategy. This replaces the frozen test clock of runs
        // #233-#236; see the launch helper for why that clock was the bug.
        android.provider.Settings.Global.putFloat(
            androidx.test.core.app.ApplicationProvider
                .getApplicationContext<android.content.Context>().contentResolver,
            android.provider.Settings.Global.ANIMATOR_DURATION_SCALE,
            0f
        )
        DspRuntimeState.resetForTests()
        AudioAnalysisState.reset()
    }

    @After
    fun tearDown() {
        // Bukti watchdog dicetak di sini, di thread tes, supaya exception
        // 60 detiknya tidak menelan diagnostiknya.
        FrameDiagnostics.stopAndReport()
        scenario?.close()
        scenario = null
        launched = null
        DspRuntimeState.resetForTests()
        AudioAnalysisState.reset()
    }

    private fun launchSeededNowPlaying(): MainActivity {
        composeRule.mainClock.autoAdvance = false
        scenario = LibraryTestSeed.launch(listOf(LibraryTestSeed.SEEDED_TRACK_URI))
        scenario!!.onActivity { launched = it }
        PendingFrame.await(composeRule, launched!!) {
            composeRule.onAllNodesWithTag(ShyntaxTestTags.NOW_PLAYING_SCREEN)
                .fetchSemanticsNodes().isNotEmpty()
        }
        // Restore is async, and this helper used to return while it was
        // still running. Opening Sound Engine in that window races the
        // restore's state writes against the screen's own refresh, which
        // is exactly where run #237 lost idle for 60 s in four tests --
        // while UiPreviewScreenshotTest, whose helper already waits for
        // the seeded track, drove the identical navigation and passed.
        // Same proven wait here, so every test starts from a settled app.
        PendingFrame.await(composeRule, launched!!) {
            composeRule.onAllNodesWithText("Belum ada lagu").fetchSemanticsNodes().isEmpty()
        }
        PendingFrame.settle(composeRule, launched!!)
        // Aplikasi sudah settled; mulai merekam penulisan state dan pasang
        // watchdog sebelum navigasi ke Mesin Suara. Lihat FrameDiagnostics.
        FrameDiagnostics.start(javaClass.simpleName, launched!!)
        // The clock stays auto-advancing on purpose. Runs #233-#236 froze
        // it after launch and stepped advanceTimeBy() after most clicks,
        // and that harness, not the screen, produced every failure: the
        // one click with no manual step after it (Pustaka) left its
        // recomposition pending forever, so waitUntil("Semua Lagu") timed
        // out in three tests, and performScrollTo() toward a diagnostics
        // layer below the fold started a scroll animation a frozen clock
        // cannot move, so the idling loop spun until OutOfMemoryError
        // after ~17 minutes. LibraryTestSeed.settleAfterExternalChange
        // already documented the same mechanism in runs #211-#213.
        // Animator duration scale is zeroed in setUp() instead, the
        // standard Espresso approach: ripples, selection and scroll
        // animations snap to their end state, while recomposition,
        // navigation and every assertion run for real. The screen itself
        // has no infinite animation or polling delay, and the TabRow
        // indicator and in-composition refresh behind the original
        // AppNotIdle runs are already gone (3a86af6, 27ed730).
        return launched!!
    }

    private fun pressBack(activity: MainActivity) {
        composeRule.runOnUiThread { activity.onBackPressedDispatcher.onBackPressed() }
        assertFalse(
            "Back fell through and finished the activity unexpectedly",
            activity.isFinishing
        )
        PendingFrame.settle(composeRule, activity)
        LibraryTestSeed.settleAfterExternalChange(composeRule, "sound-engine-back", activity)
    }

    private fun openSoundEngineFromMenu(activity: MainActivity) {
        composeRule.onNodeWithContentDescription("Menu").performClick()
        PendingFrame.await(composeRule, activity) {
            composeRule.onAllNodesWithText("Mesin Suara").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Mesin Suara").performClick()
        PendingFrame.settle(composeRule, activity)
    }

    @Test
    fun openFromNowPlaying_bottomAudioTab_showsMesinTabAndThreeModeOptions() {
        val activity = launchSeededNowPlaying()

        openSoundEngineFromMenu(activity)

        composeRule.onNodeWithTag(ShyntaxTestTags.SOUND_ENGINE_SCREEN).assertIsDisplayed()
        composeRule.onNodeWithTag(ShyntaxTestTags.SOUND_ENGINE_PANEL_ENGINE).assertIsDisplayed()
        PendingFrame.scrollTo(
            composeRule, activity,
            composeRule.onNodeWithTag(ShyntaxTestTags.SOUND_ENGINE_MODE_LEGACY)
        ).assertIsDisplayed()
        PendingFrame.scrollTo(
            composeRule, activity,
            composeRule.onNodeWithTag(ShyntaxTestTags.SOUND_ENGINE_MODE_NATIVE)
        ).assertIsDisplayed()
        PendingFrame.scrollTo(
            composeRule, activity,
            composeRule.onNodeWithTag(ShyntaxTestTags.SOUND_ENGINE_MODE_BYPASS)
        ).assertIsDisplayed()
    }

    @Test
    fun bitPerfectRequiresConfirmationAndRestoresPlaybackAfterTurningOff() {
        val activity = launchSeededNowPlaying()
        openSoundEngineFromMenu(activity)
        val original = PlaybackSettings.load(activity)
        val toggle = composeRule.onNodeWithTag(ShyntaxTestTags.BIT_PERFECT_SWITCH)
        fun requestActivation() {
            PendingFrame.scrollTo(composeRule, activity, toggle).assertIsDisplayed().assertIsOff()
                .performSemanticsAction(SemanticsActions.OnClick)
            // The test clock is paused. Render the new dialog window before checking it.
            PendingFrame.await(composeRule, activity) {
                composeRule.onAllNodesWithText("Turunkan volume DAC dulu").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithText("Turunkan volume DAC dulu").assertIsDisplayed()
        }
        requestActivation()
        assertFalse(BitPerfectSettingsStore.isEnabled(activity))
        composeRule.onNodeWithText("Batal").performClick()
        PendingFrame.settle(composeRule, activity)
        composeRule.onNodeWithText("Turunkan volume DAC dulu").assertDoesNotExist()
        toggle.assertIsOff()
        assertEquals(original, PlaybackSettings.load(activity))

        requestActivation()
        composeRule.onNodeWithText("Jeda dan aktifkan").performClick()
        PendingFrame.settle(composeRule, activity)
        toggle.assertIsOn()
        assertEquals(DspProcessingMode.BYPASS, PlaybackSettings.load(activity).dspMode)
        PendingFrame.scrollTo(composeRule, activity, toggle).assertIsDisplayed()
            .performSemanticsAction(SemanticsActions.OnClick)
        PendingFrame.settle(composeRule, activity)
        toggle.assertIsOff()
        assertEquals(original, PlaybackSettings.load(activity))
    }

    @Test
    fun switchToDiagnostikTab_showsAllThreeDiagnosticLayers() {
        val activity = launchSeededNowPlaying()

        openSoundEngineFromMenu(activity)
        composeRule.onNodeWithTag(ShyntaxTestTags.SOUND_ENGINE_TAB_DIAGNOSTICS).performClick()
        PendingFrame.settle(composeRule, activity)

        composeRule.onNodeWithTag(ShyntaxTestTags.SOUND_ENGINE_PANEL_DIAGNOSTICS).assertIsDisplayed()
        PendingFrame.scrollTo(
            composeRule, activity,
            composeRule.onNodeWithTag(ShyntaxTestTags.DIAGNOSTICS_LAYER_SOURCE)
        ).assertIsDisplayed()
        PendingFrame.scrollTo(
            composeRule, activity,
            composeRule.onNodeWithTag(ShyntaxTestTags.DIAGNOSTICS_LAYER_PROCESS)
        ).assertIsDisplayed()
        PendingFrame.scrollTo(
            composeRule, activity,
            composeRule.onNodeWithTag(ShyntaxTestTags.DIAGNOSTICS_LAYER_OUTPUT)
        ).assertIsDisplayed()
    }

    @Test
    fun backFromSoundEngine_openedFromNowPlaying_returnsToNowPlaying() {
        val activity = launchSeededNowPlaying()

        openSoundEngineFromMenu(activity)
        composeRule.onNodeWithTag(ShyntaxTestTags.SOUND_ENGINE_SCREEN).assertIsDisplayed()

        pressBack(activity)

        composeRule.onNodeWithTag(ShyntaxTestTags.SOUND_ENGINE_SCREEN).assertDoesNotExist()
        composeRule.onNodeWithTag(ShyntaxTestTags.NOW_PLAYING_SCREEN).assertIsDisplayed()
    }

    @Test
    fun backFromSoundEngine_openedFromLibrary_returnsToLibrary() {
        val activity = launchSeededNowPlaying()

        composeRule.onNodeWithTag(ShyntaxTestTags.BOTTOM_NAV_LIBRARY).performClick()
        PendingFrame.settle(composeRule, activity)
        PendingFrame.await(composeRule, launched!!) {
            composeRule.onAllNodesWithText("Semua Lagu")
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(ShyntaxTestTags.LIBRARY_SCREEN).assertIsDisplayed()
        PendingFrame.scrollTo(
            composeRule, activity,
            composeRule.onNodeWithText("Mesin Suara")
        ).performClick()
        PendingFrame.settle(composeRule, activity)
        composeRule.onNodeWithTag(ShyntaxTestTags.SOUND_ENGINE_SCREEN).assertIsDisplayed()

        pressBack(activity)

        composeRule.onNodeWithTag(ShyntaxTestTags.SOUND_ENGINE_SCREEN).assertDoesNotExist()
        composeRule.onNodeWithTag(ShyntaxTestTags.LIBRARY_SCREEN).assertIsDisplayed()
        composeRule.onNodeWithText("MUSIC LIBRARY").assertIsDisplayed()
    }

    @Test
    fun tapNowPlayingStatusCard_opensDiagnostikTabDirectly_andBackReturnsToNowPlaying() {
        val activity = launchSeededNowPlaying()

        // Beta.5 replaced NowPlayingStatusCard with the compact output status
        // pill on Now Playing, which opens Diagnostik (tab 1) directly on tap.
        PendingFrame.scrollTo(
            composeRule, activity,
            composeRule.onNodeWithText("Sumber belum terbaca", substring = true)
        ).performClick()
        PendingFrame.settle(composeRule, activity)

        composeRule.onNodeWithTag(ShyntaxTestTags.SOUND_ENGINE_SCREEN).assertIsDisplayed()
        composeRule.onNodeWithTag(ShyntaxTestTags.SOUND_ENGINE_PANEL_DIAGNOSTICS).assertIsDisplayed()
        PendingFrame.scrollTo(
            composeRule, activity,
            composeRule.onNodeWithTag(ShyntaxTestTags.DIAGNOSTICS_LAYER_SOURCE)
        ).assertIsDisplayed()

        pressBack(activity)

        composeRule.onNodeWithTag(ShyntaxTestTags.SOUND_ENGINE_SCREEN).assertDoesNotExist()
        composeRule.onNodeWithTag(ShyntaxTestTags.NOW_PLAYING_SCREEN).assertIsDisplayed()
    }

    @Test
    fun selectBypassMode_inMesinTab_persistsAndUpdatesRuntimeStateSafely() {
        val activity = launchSeededNowPlaying()

        openSoundEngineFromMenu(activity)

        PendingFrame.scrollTo(
            composeRule, activity,
            composeRule.onNodeWithTag(ShyntaxTestTags.SOUND_ENGINE_MODE_BYPASS)
        ).performClick()
        PendingFrame.settle(composeRule, activity)

        assertEquals(DspProcessingMode.BYPASS, AudioEffectSettingsStore.loadDspMode(activity))
        assertEquals(DspProcessingMode.BYPASS, DspRuntimeState.uiStatus.requestedMode)
        assertEquals(EffectiveDspMode.BYPASS, DspRuntimeState.uiStatus.effectiveMode)
    }
}
