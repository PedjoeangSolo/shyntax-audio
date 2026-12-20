package com.shyntax.audio

import android.app.Activity
import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso.pressBack
import androidx.test.espresso.intent.Intents
import androidx.test.espresso.intent.Intents.intended
import androidx.test.espresso.intent.Intents.intending
import androidx.test.espresso.intent.matcher.IntentMatchers.hasAction
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Ignore
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Device/emulator cases from the batch 1+2 plan: the ones that need a real
 * Back key, a real dialog window, a real activity finish, or the real SAF
 * picker (C8, C10, G1, plus the on-device confirmation of A2/A3).
 *
 * State seeding mirrors the Robolectric tests: SharedPreferences only, no
 * production change, and the music-folder prefs are seeded as "scan already
 * completed" so launch does not open the SAF picker by itself.
 *
 * G2-G4 need a real SAF tree, real permissions, real audio files and the
 * playback service. They are written below as ignored manual cases with the
 * exact steps, instead of pretending to automate the system picker.
 */
@RunWith(AndroidJUnit4::class)
class LibraryBackInstrumentedTest {

    @get:Rule
    val composeRule = createEmptyComposeRule()

    private var scenario: ActivityScenario<MainActivity>? = null

    @Before
    fun setUp() {
        Intents.init()
    }

    @After
    fun tearDown() {
        scenario?.close()
        scenario = null
        Intents.release()
    }

    private fun seedAndLaunch(trackUris: List<String>) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        listOf(
            "shyntax_library", "shyntax_music_folder", "shyntax_playlists",
            "shyntax_playback_state", "shyntax_playback", "shyntax_audio",
            "shyntax_dsp", "shyntax_eq", "shyntax_visualizer", "shyntax_lyrics"
        ).forEach { name ->
            context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        }
        val treeUri =
            "content://com.android.externalstorage.documents/tree/primary%3AMusic"
        context.getSharedPreferences("shyntax_music_folder", Context.MODE_PRIVATE).edit()
            .putString("tree_uri", treeUri)
            .putString("scanned_tree_uri", treeUri)
            .putString("scan_metadata_index", "{}")
            .putStringSet("scanned_track_uris", emptySet())
            .commit()
        context.getSharedPreferences("shyntax_library", Context.MODE_PRIVATE).edit()
            .putStringSet("track_uris", trackUris.toSet())
            .commit()
        scenario = ActivityScenario.launch(MainActivity::class.java)
        composeRule.waitForIdle()
    }

    // G1: clean-install equivalent (all app prefs cleared): first launch
    // lands on the library empty state with the one-tap folder CTA. A truly
    // clean install additionally auto-opens the SAF picker after ~700 ms via
    // requestMusicScan(); that part is covered by the manual G2 steps, since
    // here the scan-complete seed suppresses it to keep the UI assertable.
    @Test
    fun g1_firstLaunchEmpty_showsEmptyLibraryCta() {
        seedAndLaunch(emptyList())

        composeRule.onNodeWithText("MUSIC LIBRARY").assertIsDisplayed()
        composeRule.onNodeWithText("Perpustakaan masih kosong").assertIsDisplayed()
        composeRule.onNodeWithText("Pilih folder musik").assertIsDisplayed()
        composeRule.onNodeWithText("atau pilih file audio").assertIsDisplayed()
    }

    // A2 on device: the CTA fires the SAF tree picker exactly once. The
    // picker itself is stubbed to cancel so the test stays in the app.
    @Test
    fun a2_tapChooseFolder_firesSafTreePickerOnce() {
        intending(hasAction(Intent.ACTION_OPEN_DOCUMENT_TREE))
            .respondWith(Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null))
        seedAndLaunch(emptyList())

        composeRule.onNodeWithText("Pilih folder musik").performClick()
        composeRule.waitForIdle()

        intended(hasAction(Intent.ACTION_OPEN_DOCUMENT_TREE), Intents.times(1))
        composeRule.onNodeWithText("Perpustakaan masih kosong").assertIsDisplayed()
    }

    // A3 on device: the secondary path fires the document importer exactly
    // once (stubbed to cancel).
    @Test
    fun a3_tapImportFile_firesDocumentImporterOnce() {
        intending(hasAction(Intent.ACTION_OPEN_DOCUMENT))
            .respondWith(Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null))
        seedAndLaunch(emptyList())

        composeRule.onNodeWithText("atau pilih file audio").performClick()
        composeRule.waitForIdle()

        intended(hasAction(Intent.ACTION_OPEN_DOCUMENT), Intents.times(1))
        composeRule.onNodeWithText("Perpustakaan masih kosong").assertIsDisplayed()
    }

    // C8: Back at the Beranda root goes to Now Playing; Back again leaves
    // the app (activity finishes) instead of being swallowed by the library
    // BackHandler.
    @Test
    fun c8_backAtBerandaRoot_goesToNowPlayingThenExits() {
        seedAndLaunch(emptyList())
        composeRule.onNodeWithText("Perpustakaan masih kosong").assertIsDisplayed()

        pressBack()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(ShyntaxTestTags.NOW_PLAYING_SCREEN).assertIsDisplayed()
        composeRule.onNodeWithText("NOW PLAYING").assertIsDisplayed()

        pressBack()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            scenario?.state == Lifecycle.State.DESTROYED
        }
    }

    // C10: an open dialog handles its own Back press; the library underneath
    // does not also navigate.
    @Test
    fun c10_backWithSettingsDialogOpen_closesOnlyTheDialog() {
        seedAndLaunch(emptyList())
        composeRule.onNodeWithContentDescription("Pengaturan").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Pemutaran, audio, pustaka, dan cadangan")
            .assertIsDisplayed()

        pressBack()
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Pemutaran, audio, pustaka, dan cadangan")
            .assertDoesNotExist()
        composeRule.onNodeWithText("Perpustakaan masih kosong").assertIsDisplayed()
        composeRule.onNodeWithText("MUSIC LIBRARY").assertIsDisplayed()
    }

    // G2 (manual, device): real SAF picker + permission + scan.
    // Steps: clean install -> EmptyLibrary -> tap "Pilih folder musik" once
    // -> system picker opens -> choose a folder with audio -> grant access
    // -> scan runs -> tracks and categories appear, EmptyLibrary gone.
    // Not automated: the system picker and permission grant cannot be driven
    // reliably from inside the app process.
    @Ignore("G2 manual device case: real SAF picker, permission and scan. See steps above.")
    @Test
    fun g2_chooseRealFolder_scanPopulatesLibrary() {
        fail("Manual case G2: run the steps in the comment on a real device.")
    }

    // G3 (manual, device): choose an empty / audio-less folder via the CTA ->
    // scan message is shown ("Folder dipindai: tidak ada file audio yang
    // didukung.") and the CTA still works to pick another folder.
    @Ignore("G3 manual device case: real SAF picker with an empty folder. See steps above.")
    @Test
    fun g3_chooseEmptyFolder_scanMessageAndCtaStillWorks() {
        fail("Manual case G3: run the steps in the comment on a real device.")
    }

    // G4 (manual, device): playback smoke after batch 1+2: play a track,
    // pause, next; the playback engine must be untouched by the library UI
    // changes. Needs real audio files and the playback service.
    @Ignore("G4 manual device case: real audio playback smoke. See steps above.")
    @Test
    fun g4_playbackSmoke_playPauseNext() {
        fail("Manual case G4: run the steps in the comment on a real device.")
    }
}
