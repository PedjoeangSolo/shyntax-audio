package com.shyntax.audio

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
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

    private fun launchSeeded(): MainActivity {
        scenario = LibraryTestSeed.launch(listOf(LibraryTestSeed.SEEDED_TRACK_URI))
        scenario!!.onActivity { launched = it }
        composeRule.waitUntil(timeoutMillis = 10_000) {
            composeRule.onAllNodesWithTag(ShyntaxTestTags.NOW_PLAYING_SCREEN)
                .fetchSemanticsNodes().isNotEmpty()
        }
        // Restore is async: wait for the seeded track so previews do not
        // capture the transient "Belum ada lagu" state.
        composeRule.waitUntil(timeoutMillis = 10_000) {
            composeRule.onAllNodesWithText("Belum ada lagu").fetchSemanticsNodes().isEmpty()
        }
        composeRule.waitForIdle()
        return launched!!
    }

    @Test
    @Config(sdk = [34], qualifiers = "w411dp-h915dp-xxhdpi")
    fun captureStandardPhone411dpPreviews() {
        val activity = launchSeeded()

        // 1. Now Playing
        composeRule.onNodeWithTag(ShyntaxTestTags.NOW_PLAYING_SCREEN).assertIsDisplayed()
        captureActivityView(activity, "phone_411dp_now_playing.png")

        // 2. Equalizer dialog (best-effort top window capture)
        composeRule.onNodeWithText("EQ").performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Equalizer").assertIsDisplayed()
        captureTopDialogWindowOrLog("phone_411dp_equalizer.png")
        composeRule.onNodeWithText("SELESAI").performClick()
        composeRule.waitForIdle()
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
        composeRule.onNodeWithTag(ShyntaxTestTags.BOTTOM_NAV_AUDIO).performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(ShyntaxTestTags.SOUND_ENGINE_PANEL_ENGINE).assertIsDisplayed()
        captureActivityView(activity, "phone_411dp_sound_engine_mesin.png")

        // 4. Sound Engine — Diagnostik tab
        composeRule.onNodeWithTag(ShyntaxTestTags.SOUND_ENGINE_TAB_DIAGNOSTICS).performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(ShyntaxTestTags.SOUND_ENGINE_PANEL_DIAGNOSTICS).assertIsDisplayed()
        captureActivityView(activity, "phone_411dp_sound_engine_diagnostik.png")

        // 5. Library (seeded)
        composeRule.onNodeWithTag(ShyntaxTestTags.BOTTOM_NAV_LIBRARY).performClick()
        composeRule.waitUntil(timeoutMillis = 10_000) {
            composeRule.onAllNodesWithText("Semua Lagu").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(ShyntaxTestTags.LIBRARY_SCREEN).assertIsDisplayed()
        captureActivityView(activity, "phone_411dp_library.png")
    }

    @Test
    @Config(sdk = [34], qualifiers = "w360dp-h640dp-xxhdpi")
    fun captureCompactPhone360dpPreviews() {
        val activity = launchSeeded()

        // 1. Now Playing on compact 360x640dp screen
        composeRule.onNodeWithTag(ShyntaxTestTags.NOW_PLAYING_SCREEN).assertIsDisplayed()
        captureActivityView(activity, "compact_360dp_now_playing.png")

        // 2. Sound Engine — Mesin tab on compact 360x640dp screen
        composeRule.onNodeWithTag(ShyntaxTestTags.BOTTOM_NAV_AUDIO).performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(ShyntaxTestTags.SOUND_ENGINE_PANEL_ENGINE).assertIsDisplayed()
        captureActivityView(activity, "compact_360dp_sound_engine_mesin.png")

        // 3. Library on compact 360x640dp screen
        composeRule.onNodeWithTag(ShyntaxTestTags.BOTTOM_NAV_LIBRARY).performClick()
        composeRule.waitUntil(timeoutMillis = 10_000) {
            composeRule.onAllNodesWithText("Semua Lagu").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(ShyntaxTestTags.LIBRARY_SCREEN).assertIsDisplayed()
        captureActivityView(activity, "compact_360dp_library.png")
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
