package com.shyntax.audio

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Looper
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Ignore
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import androidx.test.core.app.ActivityScenario
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.printToString
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowApplication

/**
 * Batch 1+2 automated tests, plan option 1: everything goes through the whole
 * [MainActivity]; no production code is changed and the private EmptyLibrary /
 * AudioHome composables are never called directly.
 *
 * State is seeded through the same SharedPreferences the app itself writes:
 *  - "shyntax_library"/"track_uris" is what restoreLibrary() reads on launch;
 *  - "shyntax_music_folder" is seeded as "scan already completed for this
 *    tree" so the delayed requestMusicScan() on launch neither opens the SAF
 *    picker by itself nor rescans. That keeps the picker intents asserted in
 *    A2/A3 attributable to the tap under test only.
 *
 * Seeded track URIs point at files that do not exist, so readTrack() falls
 * back to title "Audio", artist "Artis tidak diketahui",
 * album "Album tidak diketahui" and an empty folderPath. Cases that need a
 * real folder hierarchy therefore cannot be seeded this way; see
 * LibraryBackNavigationTest C4.
 */
internal object LibraryTestSeed {
    const val TREE_URI =
        "content://com.android.externalstorage.documents/tree/primary%3AMusic"
    const val SEEDED_TRACK_URI = "file:///music/seeded-track.mp3"

    private val prefFiles = listOf(
        "shyntax_library",
        "shyntax_music_folder",
        "shyntax_playlists",
        "shyntax_playback_state",
        "shyntax_playback",
        "shyntax_audio",
        "shyntax_dsp",
        "shyntax_eq",
        "shyntax_visualizer",
        "shyntax_lyrics",
        // Theme choice, so a test that picks Terang can't leave the next
        // test in the same JVM looking at a light app.
        "shyntax_appearance"
    )

    fun seed(context: Context, trackUris: List<String>) {
        prefFiles.forEach { name ->
            context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        }
        context.getSharedPreferences("shyntax_music_folder", Context.MODE_PRIVATE).edit()
            .putString("tree_uri", TREE_URI)
            .putString("scanned_tree_uri", TREE_URI)
            .putString("scan_metadata_index", "{}")
            .putStringSet("scanned_track_uris", emptySet())
            .commit()
        context.getSharedPreferences("shyntax_library", Context.MODE_PRIVATE).edit()
            .putStringSet("track_uris", trackUris.toSet())
            .commit()
    }

    fun launch(trackUris: List<String>): ActivityScenario<MainActivity> {
        seed(ApplicationProvider.getApplicationContext(), trackUris)
        // MainActivity.onCreate() binds PlaybackService through
        // MediaController.Builder().buildAsync(). Robolectric does not
        // create the real service for a bind; instead its instrumentation
        // posts onServiceConnected(null, null), and Media3 dereferences
        // name.getPackageName() first thing, so every launch died with a
        // NullPointerException inside setup(). Declaring the session
        // service action unbindable makes bindService() return false,
        // which is a case MainActivity already handles: the controller
        // future fails, runCatching turns it into a null controller, and
        // the library UI under test never needed playback anyway.
        ShadowApplication.getInstance()
            .declareActionUnbindable("androidx.media3.session.MediaSessionService")
        // ActivityScenario, not Robolectric.buildActivity().setup(): the
        // empty Compose rule is designed for a scenario the test launches
        // itself, and the scenario attaches the real window the way
        // AndroidX expects. buildActivity().setup() left external state
        // writes (Back, picker result) never reaching a frame, while
        // Compose test actions still worked (runs #211-#213).
        return ActivityScenario.launch(MainActivity::class.java)
    }

    /**
     * Settles after a state change that did not come through a Compose
     * test action (Back dispatched to the activity, a picker result).
     *
     * Runs #211-#213 ruled the manual-clock approaches out: taking
     * mainClock.autoAdvance off and stepping frames, with idle() or
     * idleFor() between them, left the screen exactly as it was before
     * the mutation in all eight external cases. The reason is the
     * snapshot, not the looper clock. A write outside a Compose test
     * action only lands in the global snapshot; nothing invalidates a
     * scope until apply notifications are sent, and in a paused
     * Robolectric looper the GlobalSnapshotManager coroutine that would
     * normally send them is queued on the Choreographer dispatcher.
     * Compose test actions hide this because their own synchronization
     * flushes notifications first, which is why every performClick case
     * passed throughout.
     *
     * So flush the snapshot explicitly, then draw the pending frame
     * ourselves via PendingFrame.settle. Bare waitForIdle() spins 60 s
     * here: composition/layout finish but AndroidComposeView stays dirty
     * and Robolectric's Choreographer never schedules the frame (run
     * #240, FrameDiagnostics). autoAdvance stays on; turning it off was
     * what kept the pending recomposition from ever being applied.
     */
    fun settleAfterExternalChange(rule: ComposeTestRule, label: String, activity: Activity) {
        Snapshot.sendApplyNotifications()
        shadowOf(Looper.getMainLooper()).idle()
        rule.mainClock.autoAdvance = false
        PendingFrame.settle(rule, activity)
        diagnose(rule, label, activity)
    }

    /** Printed on every external change so a red CI run carries evidence. */
    fun diagnose(rule: ComposeTestRule, label: String, activity: Activity) {
        val callbacks = runCatching {
            val f = activity.let { it as MainActivity }.onBackPressedDispatcher.javaClass
                .getDeclaredField("mOnBackPressedCallbacks").apply { isAccessible = true }
            val deque = f.get((activity as MainActivity).onBackPressedDispatcher) as Collection<*>
            deque.map { cb ->
                val enabled = runCatching {
                    cb!!.javaClass.getMethod("isEnabled").invoke(cb)
                }.getOrNull()
                "${cb?.javaClass?.name}(enabled=$enabled)"
            }.toString()
        }.getOrElse { "unreadable: $it" }
        val prefs = activity.getSharedPreferences("shyntax_library", Context.MODE_PRIVATE)
            .getStringSet("track_uris", emptySet())
        println("DIAG[$label] finishing=${activity.isFinishing} backCallbacks=$callbacks savedTrackUris=$prefs")
        println("DIAG[$label] semantics:")
        println(runCatching { rule.onRoot().printToString() }.getOrElse { "unreadable: $it" })
    }
}

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w800dp-h2000dp")
class EmptyLibraryTest {

    @get:Rule
    val composeRule = createEmptyComposeRule()

    private var controller: ActivityScenario<MainActivity>? = null
    private var launched: MainActivity? = null

    @Before
    fun setUp() {
        android.provider.Settings.Global.putFloat(
            ApplicationProvider.getApplicationContext<Context>().contentResolver,
            android.provider.Settings.Global.ANIMATOR_DURATION_SCALE,
            0f
        )
    }

    @After
    fun tearDown() {
        controller?.close()
        controller = null
    }

    private fun launchEmpty(): MainActivity {
        composeRule.mainClock.autoAdvance = false
        controller = LibraryTestSeed.launch(emptyList())
        controller!!.onActivity { launched = it }
        PendingFrame.settle(composeRule, launched!!)
        return launched!!
    }

    private fun launchSeeded(): MainActivity {
        composeRule.mainClock.autoAdvance = false
        controller = LibraryTestSeed.launch(listOf(LibraryTestSeed.SEEDED_TRACK_URI))
        controller!!.onActivity { launched = it }
        // D2 v2: a filled cold start opens on Now Playing, so wait for async
        // restoreLibrary() to populate the seeded track before switching to
        // Library (same proven harness as SoundEngineNavigationTest).
        PendingFrame.await(composeRule, launched!!) {
            composeRule.onAllNodesWithText("Pustaka").fetchSemanticsNodes().isNotEmpty() ||
                composeRule.onAllNodesWithText("Semua Lagu").fetchSemanticsNodes().isNotEmpty()
        }
        if (composeRule.onAllNodesWithTag(ShyntaxTestTags.NOW_PLAYING_SCREEN)
                .fetchSemanticsNodes().isNotEmpty()
        ) {
            PendingFrame.await(composeRule, launched!!) {
                composeRule.onAllNodesWithText("Belum ada lagu").fetchSemanticsNodes().isEmpty()
            }
            PendingFrame.settle(composeRule, launched!!)
            composeRule.onNodeWithTag(ShyntaxTestTags.BOTTOM_NAV_LIBRARY).performClick()
            PendingFrame.settle(composeRule, launched!!)
        }
        PendingFrame.await(composeRule, launched!!) {
            composeRule.onAllNodesWithText("Semua Lagu").fetchSemanticsNodes().isNotEmpty()
        }
        return launched!!
    }

    private fun drainStartedActivities(activity: Activity) {
        val shadow = shadowOf(activity)
        while (shadow.nextStartedActivityForResult != null) {
            // Discard anything launched during startup; A2/A3 assert only the
            // intent produced by the tap under test.
        }
    }

    // A1: empty library shows title, explanation, primary CTA and the quiet
    // secondary import path.
    @Test
    fun a1_emptyLibrary_showsExplanationCtaAndSecondaryImport() {
        launchEmpty()

        composeRule.onNodeWithText("Perpustakaan masih kosong").assertIsDisplayed()
        composeRule.onNodeWithText(
            "Pilih folder tempat lagu-lagumu disimpan. Shyntax akan memindainya sekali, " +
                "lalu semua lagu di folder itu muncul di sini dan siap diputar."
        ).assertIsDisplayed()
        composeRule.onNodeWithText("Pilih folder musik").assertIsDisplayed()
        composeRule.onNodeWithText("atau pilih file audio").assertIsDisplayed()
    }

    // A2: tapping the CTA launches the existing SAF folder picker exactly
    // once, and does not launch the file importer.
    @Test
    fun a2_tapChooseFolder_launchesFolderPickerExactlyOnce() {
        val activity = launchEmpty()
        drainStartedActivities(activity)

        composeRule.onNodeWithText("Pilih folder musik").performClick()
        PendingFrame.settle(composeRule, launched!!)

        val started = shadowOf(activity).nextStartedActivityForResult
        assertEquals(Intent.ACTION_OPEN_DOCUMENT_TREE, started?.intent?.action)
        assertNull(
            "CTA must launch the folder picker once and nothing else",
            shadowOf(activity).nextStartedActivityForResult
        )
    }

    // A3: tapping the secondary path launches the existing multi-file audio
    // importer exactly once, and does not launch the folder picker.
    @Test
    fun a3_tapImportFile_launchesAudioImporterExactlyOnce() {
        val activity = launchEmpty()
        drainStartedActivities(activity)

        composeRule.onNodeWithText("atau pilih file audio").performClick()
        PendingFrame.settle(composeRule, launched!!)

        val started = shadowOf(activity).nextStartedActivityForResult
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, started?.intent?.action)
        assertTrue(started?.intent?.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false) == true)
        val mimeTypes = started?.intent?.getStringArrayExtra(Intent.EXTRA_MIME_TYPES).orEmpty()
        assertTrue("Importer must offer audio types, was ${mimeTypes.toList()}",
            mimeTypes.contains("audio/*"))
        assertNull(
            "Secondary path must launch the importer once and nothing else",
            shadowOf(activity).nextStartedActivityForResult
        )
    }

    // A4: the same EmptyLibrary state is used outside the Beranda home list.
    // Note: with an empty library the category list (the only route to the
    // other tabs) is hidden and the tab chips are not shown on Beranda, so a
    // non-blank search query is the only in-app route that reaches the second
    // EmptyLibrary branch while empty. That reachability gap is reported to
    // the group instead of being papered over here.
    @Test
    fun a4_emptyLibrary_alsoShownOutsideBerandaHomeList() {
        launchEmpty()
        composeRule.onNodeWithText("Perpustakaan masih kosong").assertIsDisplayed()

        composeRule.onNode(
            hasSetTextAction() and hasAnyDescendant(hasText("Cari lagu, album, atau artis…")),
            useUnmergedTree = true
        ).performTextInput("zzz")
        PendingFrame.settle(composeRule, launched!!)

        composeRule.onNodeWithText("Perpustakaan masih kosong").assertIsDisplayed()
        composeRule.onNodeWithText("Pilih folder musik").assertIsDisplayed()
        composeRule.onNodeWithText("atau pilih file audio").assertIsDisplayed()
    }

    // A5 + B2 (filled side): with a track in the library EmptyLibrary is
    // gone and the categories are shown.
    @Test
    fun a5_filledLibrary_hidesEmptyLibraryAndShowsCategories() {
        launchSeeded()

        composeRule.onNodeWithText("Perpustakaan masih kosong").assertDoesNotExist()
        composeRule.onNodeWithText("Pilih folder musik").assertDoesNotExist()
        composeRule.onNodeWithText("Semua Lagu").assertIsDisplayed()
        composeRule.onNodeWithText("Album").assertIsDisplayed()
        composeRule.onNodeWithText("Daftar Putar").assertIsDisplayed()
    }

    // B1: empty library shows no category rows at all (no all-zero dead ends).
    @Test
    fun b1_emptyLibrary_showsNoCategoryRows() {
        launchEmpty()

        listOf(
            "Semua Lagu", "Hirarki Folder", "Artis Album", "Aliran",
            "Tahun", "Komposer", "Daftar Putar", "Riwayat"
        ).forEach { label ->
            composeRule.onNodeWithText(label).assertDoesNotExist()
        }
    }

    // B2: empty -> filled in the same activity instance (no restart): the
    // categories appear as soon as the import result lands. The picker result
    // is delivered through the activity-result shadow, exactly as the SAF
    // picker would deliver it.
    @Test
    fun b2_emptyToFilled_categoriesAppearWithoutRestart() {
        val activity = launchEmpty()
        composeRule.onNodeWithText("Semua Lagu").assertDoesNotExist()
        drainStartedActivities(activity)

        composeRule.onNodeWithText("atau pilih file audio").performClick()
        PendingFrame.settle(composeRule, launched!!)
        val started = shadowOf(activity).nextStartedActivityForResult
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, started?.intent?.action)

        val result = Intent().setData(Uri.parse(LibraryTestSeed.SEEDED_TRACK_URI))
        // The picker callback adds the track synchronously, so there is no
        // async restore to wait out here; see settleAfterExternalChange.
        composeRule.runOnUiThread {
            shadowOf(activity).receiveResult(started!!.intent, Activity.RESULT_OK, result)
        }
        LibraryTestSeed.settleAfterExternalChange(composeRule, "b2-picker", activity)

        composeRule.onNodeWithText("Semua Lagu").assertIsDisplayed()
        composeRule.onNodeWithText("Perpustakaan masih kosong").assertDoesNotExist()
    }

    // D1: cold start with an empty library opens straight on the library
    // empty state, not on an empty Now Playing screen.
    @Test
    fun d1_coldStartEmpty_opensOnLibraryEmptyState() {
        launchEmpty()

        composeRule.onNodeWithText("MUSIC LIBRARY").assertIsDisplayed()
        composeRule.onNodeWithText("Perpustakaan masih kosong").assertIsDisplayed()
        composeRule.onNodeWithTag(ShyntaxTestTags.NOW_PLAYING_SCREEN).assertDoesNotExist()
        composeRule.onNodeWithText("NOW PLAYING").assertDoesNotExist()
    }

    // D2: cold start with a filled library opens on Now Playing (D2 v2
    // latch). Own launch path, not launchSeeded(): Now Playing also shows
    // while restore is still running, so after asserting it, prove restore
    // finished and the library is filled by opening Pustaka.
    @Test
    fun d2_coldStartFilled_opensOnNowPlaying() {
        composeRule.mainClock.autoAdvance = false
        controller = LibraryTestSeed.launch(listOf(LibraryTestSeed.SEEDED_TRACK_URI))
        controller!!.onActivity { launched = it }

        PendingFrame.await(composeRule, launched!!) {
            composeRule.onAllNodesWithTag(ShyntaxTestTags.NOW_PLAYING_SCREEN)
                .fetchSemanticsNodes().isNotEmpty()
        }
        PendingFrame.await(composeRule, launched!!) {
            composeRule.onAllNodesWithText("Belum ada lagu").fetchSemanticsNodes().isEmpty()
        }
        PendingFrame.settle(composeRule, launched!!)
        composeRule.onNodeWithTag(ShyntaxTestTags.NOW_PLAYING_SCREEN).assertIsDisplayed()
        composeRule.onNodeWithText("NOW PLAYING").assertIsDisplayed()
        composeRule.onNodeWithText("MUSIC LIBRARY").assertDoesNotExist()

        composeRule.onNodeWithTag(ShyntaxTestTags.BOTTOM_NAV_LIBRARY).performClick()
        PendingFrame.settle(composeRule, launched!!)
        PendingFrame.await(composeRule, launched!!) {
            composeRule.onAllNodesWithText("Semua Lagu").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Semua Lagu").assertIsDisplayed()
    }

    // E1/E2 (screenshot, optional in the plan): not wired up in this batch.
    // The project is on AGP 8.7.3 with no screenshot-test plugin and no
    // libs.versions.toml; adding Compose Preview Screenshot Testing (and its
    // deprecated-plugin path below AGP 9.5.0-alpha03) is a separate infra
    // decision, and AGP must not be upgraded silently.
    @Ignore("E1 screenshot: screenshot-test infra not added (AGP 8.7.3); separate decision.")
    @Test
    fun e1_emptyLibraryScreenshot() {
        launchEmpty()
        composeRule.onNodeWithText("Perpustakaan masih kosong").assertIsDisplayed()
        // TODO(screenshot): capture 400x500 at fontScale 1.5 once the
        // screenshot-test setup is approved and added.
    }

    @Ignore("E2 screenshot: screenshot-test infra not added (AGP 8.7.3); separate decision.")
    @Test
    fun e2_filledLibraryScreenshot() {
        launchSeeded()
        composeRule.onNodeWithText("Semua Lagu").assertIsDisplayed()
        // TODO(screenshot): capture 400x500 once the screenshot-test setup is
        // approved and added.
    }
}
