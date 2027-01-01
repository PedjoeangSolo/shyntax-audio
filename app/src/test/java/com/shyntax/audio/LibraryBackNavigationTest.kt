package com.shyntax.audio

import androidx.compose.ui.test.assertIsDisplayed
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
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import androidx.test.core.app.ActivityScenario
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Batch 1 tiered Back behaviour, plan option 1: driven through the whole
 * [MainActivity] UI with one seeded track (see [LibraryTestSeed] for how the
 * state is seeded and why the seeded track has an empty folderPath).
 *
 * Back is dispatched through the activity's OnBackPressedDispatcher, which is
 * what the library BackHandler registers with. The cases that need a real
 * device Back key, a dialog window, or leaving the app (C8, C10) live in
 * LibraryBackInstrumentedTest instead.
 *
 * F (unit-testing hierarchyRootPath) is intentionally not a test here: the
 * value is still computed inline in AudioHome, and extracting it would be a
 * production change that was explicitly deferred. C4 covers the root-stop
 * behaviour that is reachable through the UI.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w800dp-h2000dp")
class LibraryBackNavigationTest {

    @get:Rule
    val composeRule = createEmptyComposeRule()

    private var controller: ActivityScenario<MainActivity>? = null
    private var launched: MainActivity? = null

    @Before
    fun setUp() {
        android.provider.Settings.Global.putFloat(
            androidx.test.core.app.ApplicationProvider
                .getApplicationContext<android.content.Context>().contentResolver,
            android.provider.Settings.Global.ANIMATOR_DURATION_SCALE,
            0f
        )
    }

    @After
    fun tearDown() {
        controller?.close()
        controller = null
    }

    private fun launchSeededLibrary(): MainActivity {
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

    private fun pressBack(activity: MainActivity) {
        // Back is an external mutation, not a Compose test action; see
        // LibraryTestSeed.settleAfterExternalChange.
        LibraryTestSeed.diagnose(composeRule, "before-back", activity)
        composeRule.runOnUiThread { activity.onBackPressedDispatcher.onBackPressed() }
        // If no BackHandler callback were registered or enabled, the
        // dispatcher's fallback would finish the activity. Asserting this
        // here separates "Back never reached the handler" from "the handler
        // ran but the frame was never drawn" in any future CI failure.
        org.junit.Assert.assertFalse(
            "Back fell through to the dispatcher fallback and finished the activity",
            activity.isFinishing
        )
        LibraryTestSeed.settleAfterExternalChange(composeRule, "after-back", activity)
    }

    private fun openPlaylistsAndCreate(name: String) {
        composeRule.onNodeWithText("Daftar Putar").performClick()
        PendingFrame.settle(composeRule, launched!!)
        composeRule.onNode(
            hasSetTextAction() and hasAnyDescendant(hasText("Nama daftar putar baru")),
            useUnmergedTree = true
        ).performTextInput(name)
        composeRule.onNodeWithText("Buat").performClick()
        PendingFrame.settle(composeRule, launched!!)
        composeRule.onNodeWithText(name).assertIsDisplayed()
    }

    // C1: Back while picking songs for a playlist only cancels picking; the
    // playlist itself stays open.
    @Test
    fun c1_backWhilePickingForPlaylist_onlyCancelsPicking() {
        val activity = launchSeededLibrary()
        openPlaylistsAndCreate("Tes C1")
        composeRule.onNodeWithText("Tes C1").performClick()
        PendingFrame.settle(composeRule, launched!!)
        composeRule.onNodeWithText("Tambah Lagu").performClick()
        PendingFrame.settle(composeRule, launched!!)
        composeRule.onNodeWithText("Selesai memilih").assertIsDisplayed()

        pressBack(activity)

        composeRule.onNodeWithText("Selesai memilih").assertDoesNotExist()
        composeRule.onNodeWithText("Tambah Lagu").assertIsDisplayed()
        composeRule.onNodeWithText("MUSIC LIBRARY").assertIsDisplayed()
    }

    // C2: Back with a playlist open closes the playlist and returns to the
    // playlist list, still inside the library.
    @Test
    fun c2_backWithPlaylistOpen_returnsToPlaylistList() {
        val activity = launchSeededLibrary()
        openPlaylistsAndCreate("Tes C2")
        composeRule.onNodeWithText("Tes C2").performClick()
        PendingFrame.settle(composeRule, launched!!)
        composeRule.onNodeWithText("Tambah Lagu").assertIsDisplayed()

        pressBack(activity)

        composeRule.onNodeWithText("Tambah Lagu").assertDoesNotExist()
        composeRule.onNodeWithText("Buat").assertIsDisplayed()
        composeRule.onNodeWithText("Tes C2").assertIsDisplayed()
        composeRule.onNodeWithText("MUSIC LIBRARY").assertIsDisplayed()
    }

    // C3: Back with a search query clears the query before doing anything
    // else; the library home categories come back.
    @Test
    fun c3_backWithQuery_clearsQueryFirst() {
        val activity = launchSeededLibrary()
        composeRule.onNode(
            hasSetTextAction() and hasAnyDescendant(hasText("Cari lagu, album, atau artis…")),
            useUnmergedTree = true
        ).performTextInput("zzz")
        PendingFrame.settle(composeRule, launched!!)
        composeRule.onNodeWithText("Tidak ada lagu yang cocok.").assertIsDisplayed()

        pressBack(activity)

        composeRule.onNodeWithText("zzz").assertDoesNotExist()
        composeRule.onNodeWithText("Tidak ada lagu yang cocok.").assertDoesNotExist()
        composeRule.onNodeWithText("Semua Lagu").assertIsDisplayed()
    }

    // C4 (root stop, the part reachable with seeded state): in Hirarki at the
    // root, Back does not descend below the root; it returns to Beranda.
    // Climbing one nested folder level per Back cannot be seeded through
    // SharedPreferences: folderPath only comes from a real SAF scan (relative
    // path) or a MediaStore DATA column, and option 1 forbids the production
    // change that would make hierarchyRootPath directly testable. The nested
    // climb stays a device/manual case (G-series) until a SAF/MediaStore
    // fixture exists.
    @Test
    fun c4_backAtHierarchyRoot_returnsToBeranda() {
        val activity = launchSeededLibrary()
        composeRule.onNodeWithText("Hirarki Folder").performClick()
        PendingFrame.settle(composeRule, launched!!)
        composeRule.onNodeWithText("HIRARKI FOLDER").assertIsDisplayed()
        composeRule.onNodeWithText("Lihat 1 lagu di folder ini").assertIsDisplayed()

        pressBack(activity)

        composeRule.onNodeWithText("HIRARKI FOLDER").assertDoesNotExist()
        composeRule.onNodeWithText("Semua Lagu").assertIsDisplayed()
        composeRule.onNodeWithText("MUSIC LIBRARY").assertIsDisplayed()
    }

    // C5: Back inside an album group clears the group filter and returns to
    // the group list.
    @Test
    fun c5_backInsideGroup_clearsGroupFilter() {
        val activity = launchSeededLibrary()
        composeRule.onNodeWithText("Album").performClick()
        PendingFrame.settle(composeRule, launched!!)
        composeRule.onNodeWithText("Album tidak diketahui").performClick()
        PendingFrame.settle(composeRule, launched!!)
        composeRule.onNodeWithText("ALBUM TIDAK DIKETAHUI").assertIsDisplayed()

        pressBack(activity)

        composeRule.onNodeWithText("ALBUM TIDAK DIKETAHUI").assertDoesNotExist()
        composeRule.onNodeWithText("Album tidak diketahui").assertIsDisplayed()
        composeRule.onNodeWithText("Kembali ke pustaka").assertIsDisplayed()
    }

    // C6: Back from favorites-only turns favorites off and lands on Beranda
    // (the favorites entry sets tab = "Lagu", and Back maps that to Beranda).
    @Test
    fun c6_backFromFavoritesOnly_landsOnBeranda() {
        val activity = launchSeededLibrary()
        composeRule.onNodeWithText("Favorit").performClick()
        PendingFrame.settle(composeRule, launched!!)
        composeRule.onNodeWithText("LAGU FAVORIT").assertIsDisplayed()

        pressBack(activity)

        composeRule.onNodeWithText("LAGU FAVORIT").assertDoesNotExist()
        composeRule.onNodeWithText("PUSTAKA").assertIsDisplayed()
        composeRule.onNodeWithText("Semua Lagu").assertIsDisplayed()
    }

    // C7: Back from another tab returns to Beranda and clears the hierarchy
    // position.
    @Test
    fun c7_backFromOtherTab_returnsToBeranda() {
        val activity = launchSeededLibrary()
        composeRule.onNodeWithText("Album").performClick()
        PendingFrame.settle(composeRule, launched!!)
        composeRule.onNodeWithText("Kembali ke pustaka").assertIsDisplayed()

        pressBack(activity)

        composeRule.onNodeWithText("Kembali ke pustaka").assertDoesNotExist()
        composeRule.onNodeWithText("PUSTAKA").assertIsDisplayed()
        composeRule.onNodeWithText("Semua Lagu").assertIsDisplayed()
    }

    // C9 (batch-1 regression): library position is not reset when leaving to
    // Now Playing and coming back. Set tab + group filter, leave via the
    // bottom bar, re-enter, and the same group must still be open.
    @Test
    fun c9_leaveAndReenterLibrary_keepsTabAndGroupPosition() {
        launchSeededLibrary()
        composeRule.onNodeWithText("Album").performClick()
        PendingFrame.settle(composeRule, launched!!)
        composeRule.onNodeWithText("Album tidak diketahui").performClick()
        PendingFrame.settle(composeRule, launched!!)
        composeRule.onNodeWithText("ALBUM TIDAK DIKETAHUI").assertIsDisplayed()

        composeRule.onNodeWithTag(ShyntaxTestTags.BOTTOM_NAV_PLAYER).performClick()
        PendingFrame.settle(composeRule, launched!!)
        composeRule.onNodeWithTag(ShyntaxTestTags.NOW_PLAYING_SCREEN).assertIsDisplayed()
        composeRule.onNodeWithText("NOW PLAYING").assertIsDisplayed()

        composeRule.onNodeWithTag(ShyntaxTestTags.BOTTOM_NAV_LIBRARY).performClick()
        PendingFrame.settle(composeRule, launched!!)

        composeRule.onNodeWithText("ALBUM TIDAK DIKETAHUI").assertIsDisplayed()
        composeRule.onNodeWithText("Semua Lagu").assertDoesNotExist()
    }
}
