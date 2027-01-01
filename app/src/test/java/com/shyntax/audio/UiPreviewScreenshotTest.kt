package com.shyntax.audio

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.test.core.app.ActivityScenario
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.FileOutputStream

/**
 * Device-free UI preview screenshot capture using Robolectric 4.14.1 native graphics.
 *
 * Navigation and visibility assertions ALWAYS run strictly. PNG rendering is
 * best-effort and logged so CI never turns red if the runner's native graphics
 * backend is unavailable, and single-color/blank bitmaps are reported honestly
 * in test stdout instead of hidden.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
class UiPreviewScreenshotTest {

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

    private fun launchSeeded(): MainActivity {
        composeRule.mainClock.autoAdvance = false
        scenario = LibraryTestSeed.launch(listOf(LibraryTestSeed.SEEDED_TRACK_URI))
        scenario!!.onActivity { launched = it }
        PendingFrame.await(composeRule, launched!!) {
            composeRule.onAllNodesWithTag(ShyntaxTestTags.NOW_PLAYING_SCREEN)
                .fetchSemanticsNodes().isNotEmpty()
        }
        // Restore is async: wait for the seeded track so previews do not
        // capture the transient "Belum ada lagu" state.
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

    @Test
    @Config(sdk = [34], qualifiers = "w411dp-h915dp-xxhdpi")
    fun captureStandardPhone411dpPreviews() {
        val activity = launchSeeded()

        // 1. Now Playing
        composeRule.onNodeWithTag(ShyntaxTestTags.NOW_PLAYING_SCREEN).assertIsDisplayed()
        captureActivityView(activity, "phone_411dp_now_playing.png")

        // 2. Full-screen Equalizer (Graphic + per-bar numeric input + Parametric tabs)
        composeRule.onNodeWithTag(ShyntaxTestTags.BOTTOM_NAV_AUDIO).performClick()
        PendingFrame.await(composeRule, activity) {
            composeRule.onAllNodesWithTag(ShyntaxTestTags.EQUALIZER_SCREEN)
                .fetchSemanticsNodes().isNotEmpty()
        }
        PendingFrame.settle(composeRule, activity)
        composeRule.onNodeWithTag(ShyntaxTestTags.EQUALIZER_SCREEN).assertIsDisplayed()
        composeRule.onNodeWithText("Kontrol nada, tempo & efek DSP").assertIsDisplayed()

        // Tap preset "Bass" so the glowing frequency curve & fader dots are visibly shaped
        composeRule.onNodeWithText("Bass").performClick()
        PendingFrame.settle(composeRule, activity)
        captureActivityView(activity, "phone_411dp_equalizer.png")

        // Verify per-bar numeric typing: tap band 0 numeric pill, type 7.3, apply
        PendingFrame.scrollTo(
            composeRule, activity,
            composeRule.onNodeWithTag("eq_band_number_0")
        ).performClick()
        PendingFrame.await(composeRule, activity) {
            composeRule.onAllNodesWithText("Terapkan").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNode(hasSetTextAction()).performTextClearance()
        composeRule.onNode(hasSetTextAction()).performTextInput("7.3")
        composeRule.onNodeWithText("Terapkan").performClick()
        PendingFrame.settle(composeRule, activity)
        composeRule.onNodeWithText("+7.3").assertIsDisplayed()

        composeRule.onNodeWithText("Parametrik").performClick()
        PendingFrame.settle(composeRule, activity)
        composeRule.onNodeWithText("FREKUENSI (LOG)").assertIsDisplayed()
        captureActivityView(activity, "phone_411dp_equalizer_parametric.png")

        composeRule.onNodeWithTag(ShyntaxTestTags.EQUALIZER_BACK).performClick()
        PendingFrame.settle(composeRule, activity)
        composeRule.onNodeWithTag(ShyntaxTestTags.NOW_PLAYING_SCREEN).assertIsDisplayed()
    }

    // Separate activity on purpose. Continuing straight from a dismissed
    // Equalizer dialog into Sound Engine left Robolectric unable to reach
    // idle on some CI runs (50643221706, 50643983715), while the same Sound
    // Engine navigation from a fresh activity passes in
    // SoundEngineNavigationTest and in the compact preview below. The
    // navigation assertions stay strict; only the sequencing changes.
    @Test
    @Config(sdk = [34], qualifiers = "w411dp-h915dp-xxhdpi")
    fun captureStandardPhone411dpSoundEngineAndLibraryPreviews() {
        val activity = launchSeeded()

        // 3. Sound Engine — Mesin tab
        composeRule.onNodeWithContentDescription("Menu").performClick()
        PendingFrame.await(composeRule, activity) {
            composeRule.onAllNodesWithText("Mesin Suara").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Mesin Suara").performClick()
        PendingFrame.settle(composeRule, activity)
        composeRule.onNodeWithTag(ShyntaxTestTags.SOUND_ENGINE_PANEL_ENGINE).assertIsDisplayed()
        captureActivityView(activity, "phone_411dp_sound_engine_mesin.png")

        // 4. Sound Engine — Diagnostik tab
        composeRule.onNodeWithTag(ShyntaxTestTags.SOUND_ENGINE_TAB_DIAGNOSTICS).performClick()
        PendingFrame.settle(composeRule, activity)
        composeRule.onNodeWithTag(ShyntaxTestTags.SOUND_ENGINE_PANEL_DIAGNOSTICS).assertIsDisplayed()
        captureActivityView(activity, "phone_411dp_sound_engine_diagnostik.png")

        // 5. Library Home (seeded) + Semua Lagu track list
        composeRule.onNodeWithTag(ShyntaxTestTags.BOTTOM_NAV_LIBRARY).performClick()
        PendingFrame.settle(composeRule, activity)
        PendingFrame.await(composeRule, launched!!) {
            composeRule.onAllNodesWithText("Semua Lagu").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(ShyntaxTestTags.LIBRARY_SCREEN).assertIsDisplayed()
        captureActivityView(activity, "phone_411dp_library.png")

        composeRule.onNodeWithText("Semua Lagu").performClick()
        PendingFrame.settle(composeRule, activity)
        composeRule.onNodeWithText("SEMUA LAGU").assertIsDisplayed()
        captureActivityView(activity, "phone_411dp_library_tracks.png")
    }

    @Test
    @Config(sdk = [34], qualifiers = "w360dp-h640dp-xxhdpi")
    fun captureCompactPhone360dpPreviews() {
        val activity = launchSeeded()

        // 1. Now Playing on compact 360x640dp screen
        composeRule.onNodeWithTag(ShyntaxTestTags.NOW_PLAYING_SCREEN).assertIsDisplayed()
        captureActivityView(activity, "compact_360dp_now_playing.png")

        // 2. Sound Engine — Mesin tab on compact 360x640dp screen.
        // On a short 360x640dp verticalScroll viewport, raw touch injection
        // triggers a focus-scroll between ACTION_DOWN and ACTION_UP that moves
        // the Menu button out from under ACTION_UP (run 52035321136); assert
        // visibility and invoke its OnClick semantics action directly.
        composeRule.onNodeWithContentDescription("Menu")
            .assertIsDisplayed()
            .performSemanticsAction(SemanticsActions.OnClick)
        PendingFrame.await(composeRule, activity) {
            composeRule.onAllNodesWithText("Mesin Suara").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Mesin Suara").performClick()
        PendingFrame.settle(composeRule, activity)
        composeRule.onNodeWithTag(ShyntaxTestTags.SOUND_ENGINE_PANEL_ENGINE).assertIsDisplayed()
        captureActivityView(activity, "compact_360dp_sound_engine_mesin.png")

        // 3. Library on compact 360x640dp screen
        composeRule.onNodeWithTag(ShyntaxTestTags.BOTTOM_NAV_LIBRARY).performClick()
        PendingFrame.settle(composeRule, activity)
        PendingFrame.await(composeRule, launched!!) {
            composeRule.onAllNodesWithText("Semua Lagu").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(ShyntaxTestTags.LIBRARY_SCREEN).assertIsDisplayed()
        captureActivityView(activity, "compact_360dp_library.png")

        // 4. Full-screen Equalizer on compact 360x640dp screen
        composeRule.onNodeWithTag(ShyntaxTestTags.BOTTOM_NAV_AUDIO).performClick()
        PendingFrame.await(composeRule, activity) {
            composeRule.onAllNodesWithTag(ShyntaxTestTags.EQUALIZER_SCREEN)
                .fetchSemanticsNodes().isNotEmpty()
        }
        PendingFrame.settle(composeRule, activity)
        composeRule.onNodeWithTag(ShyntaxTestTags.EQUALIZER_SCREEN).assertIsDisplayed()
        captureActivityView(activity, "compact_360dp_equalizer.png")
    }

    private fun captureActivityView(activity: Activity, fileName: String) {
        composeRule.runOnUiThread {
            captureViewToPng(activity.window.decorView, fileName)
        }
    }

    private fun captureTopDialogWindowOrLog(fileName: String) {
        composeRule.runOnUiThread {
            runCatching {
                val wmgClass = Class.forName("android.view.WindowManagerGlobal")
                val instance = wmgClass.getMethod("getInstance").invoke(null)
                val viewsField = wmgClass.getDeclaredField("mViews").apply { isAccessible = true }
                val views = (viewsField.get(instance) as? List<*>)?.filterIsInstance<View>().orEmpty()
                val dialogRoot = views.lastOrNull()
                if (dialogRoot == null || views.size < 2) {
                    println("UI_PREVIEW[$fileName]: skipped (dialog window root not found; windowCount=${views.size})")
                } else {
                    captureViewToPng(dialogRoot, fileName)
                }
            }.onFailure { err ->
                println("UI_PREVIEW[$fileName]: dialog capture skipped (${err.javaClass.simpleName}: ${err.message})")
            }
        }
    }

    private fun captureViewToPng(view: View, fileName: String) {
        runCatching {
            val width = view.width
            val height = view.height
            if (width <= 0 || height <= 0) {
                println("UI_PREVIEW[$fileName]: skipped (unmeasured view ${width}x${height})")
                return
            }
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(bitmap)
                view.draw(canvas)
                val nonUniform = hasMoreThanOneColor(bitmap)
                val outDir = File("build/outputs/ui-previews")
                outDir.mkdirs()
                val outFile = File(outDir, fileName)
                FileOutputStream(outFile).use { stream ->
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)
                }
                println(
                    "UI_PREVIEW[$fileName]: ${width}x${height} bytes=${outFile.length()} " +
                        "nonUniform=$nonUniform path=${outFile.absolutePath}"
                )
            } finally {
                bitmap.recycle()
            }
        }.onFailure { err ->
            println("UI_PREVIEW[$fileName]: capture failed (${err.javaClass.simpleName}: ${err.message})")
        }
    }

    private fun hasMoreThanOneColor(bitmap: Bitmap): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return false
        val first = bitmap.getPixel(0, 0)
        val stepX = (w / 32).coerceAtLeast(1)
        val stepY = (h / 32).coerceAtLeast(1)
        var y = 0
        while (y < h) {
            var x = 0
            while (x < w) {
                if (bitmap.getPixel(x, y) != first) return true
                x += stepX
            }
            y += stepY
        }
        return false
    }
}
