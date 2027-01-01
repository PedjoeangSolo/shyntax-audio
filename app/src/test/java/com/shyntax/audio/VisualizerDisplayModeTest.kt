package com.shyntax.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * State machine 3 mode visualizer layar Putar + timer fade fullscreen:
 * Mati berhenti total, Background tetap tampil, BackgroundFullscreen
 * menyembunyikan UI sesudah 2 detik tanpa sentuhan, sentuh memunculkan
 * lagi, Back keluar ke Background.
 */
class VisualizerDisplayModeTest {

    @Test
    fun offModeStopsVisualizerAndNeverHidesUi() {
        val state = VisualizerDisplayState()
            .onModeSelected(VisualizerDisplayMode.Off, nowMs = 1_000)
        assertFalse(state.visualizerActive)
        assertTrue(state.uiVisible)
        val later = state.onTimerElapsed(nowMs = 60_000)
        assertTrue(later.uiVisible)
        assertFalse(later.isFullscreenHidden)
    }

    @Test
    fun backgroundModeKeepsUiVisibleForever() {
        val state = VisualizerDisplayState()
            .onModeSelected(VisualizerDisplayMode.Background, nowMs = 0)
        assertTrue(state.visualizerActive)
        val later = state.onTimerElapsed(nowMs = 120_000)
        assertTrue(later.uiVisible)
        assertFalse(later.isFullscreenHidden)
    }

    @Test
    fun fullscreenHidesUiAfterTwoSecondsWithoutTouch() {
        val state = VisualizerDisplayState()
            .onModeSelected(VisualizerDisplayMode.BackgroundFullscreen, nowMs = 10_000)
        assertTrue(state.onTimerElapsed(nowMs = 11_999).uiVisible)
        val hidden = state.onTimerElapsed(nowMs = 12_000)
        assertFalse(hidden.uiVisible)
        assertTrue(hidden.isFullscreenHidden)
        assertTrue(hidden.visualizerActive)
    }

    @Test
    fun touchShowsUiAgainAndRestartsTimer() {
        val hidden = VisualizerDisplayState(
            mode = VisualizerDisplayMode.BackgroundFullscreen,
            uiVisible = false,
            lastTouchMs = 0
        )
        val touched = hidden.onTouch(nowMs = 50_000)
        assertTrue(touched.uiVisible)
        assertFalse(touched.isFullscreenHidden)
        // Timer mulai ulang dari sentuhan itu, bukan dari awal.
        assertTrue(touched.onTimerElapsed(nowMs = 51_999).uiVisible)
        assertFalse(touched.onTimerElapsed(nowMs = 52_000).uiVisible)
    }

    @Test
    fun touchWhileVisiblePostponesFade() {
        val state = VisualizerDisplayState()
            .onModeSelected(VisualizerDisplayMode.BackgroundFullscreen, nowMs = 0)
            .onTouch(nowMs = 1_900)
        assertTrue(state.onTimerElapsed(nowMs = 2_000).uiVisible)
        assertFalse(state.onTimerElapsed(nowMs = 3_900).uiVisible)
    }

    @Test
    fun backFromHiddenFullscreenReturnsToBackground() {
        val hidden = VisualizerDisplayState(
            mode = VisualizerDisplayMode.BackgroundFullscreen,
            uiVisible = false,
            lastTouchMs = 0
        )
        val back = hidden.onBack(nowMs = 5_000)
        assertEquals(VisualizerDisplayMode.Background, back?.mode)
        assertTrue(back?.uiVisible == true)
        // Di Background, Back bukan urusan visualizer lagi.
        assertNull(back?.onBack(nowMs = 6_000))
    }

    @Test
    fun backIsNotConsumedOutsideHiddenFullscreen() {
        assertNull(VisualizerDisplayState().onBack(nowMs = 0))
        assertNull(
            VisualizerDisplayState(mode = VisualizerDisplayMode.Background).onBack(nowMs = 0)
        )
        assertNull(
            VisualizerDisplayState(
                mode = VisualizerDisplayMode.BackgroundFullscreen,
                uiVisible = true
            ).onBack(nowMs = 0)
        )
    }

    @Test
    fun switchingModeAlwaysShowsUi() {
        val hidden = VisualizerDisplayState(
            mode = VisualizerDisplayMode.BackgroundFullscreen,
            uiVisible = false,
            lastTouchMs = 0
        )
        VisualizerDisplayMode.entries.forEach { mode ->
            val switched = hidden.onModeSelected(mode, nowMs = 7_000)
            assertEquals(mode, switched.mode)
            assertTrue(switched.uiVisible)
            assertEquals(7_000L, switched.lastTouchMs)
        }
    }

    @Test
    fun oneButtonCyclesOffBackgroundFullscreenOff() {
        var state = VisualizerDisplayState()
        assertEquals(VisualizerDisplayMode.Off, state.mode)
        state = state.onCycleMode(nowMs = 1_000)
        assertEquals(VisualizerDisplayMode.Background, state.mode)
        assertTrue(state.visualizerActive)
        state = state.onCycleMode(nowMs = 2_000)
        assertEquals(VisualizerDisplayMode.BackgroundFullscreen, state.mode)
        assertTrue(state.uiVisible)
        state = state.onCycleMode(nowMs = 3_000)
        assertEquals(VisualizerDisplayMode.Off, state.mode)
        assertFalse(state.visualizerActive)
        // Siklus penuh kembali ke awal, timer tiap ketuk mulai ulang.
        assertEquals(3_000L, state.lastTouchMs)
        assertEquals(
            VisualizerDisplayMode.Background,
            VisualizerDisplayMode.Off.next()
        )
        assertEquals(
            VisualizerDisplayMode.BackgroundFullscreen,
            VisualizerDisplayMode.Background.next()
        )
        assertEquals(
            VisualizerDisplayMode.Off,
            VisualizerDisplayMode.BackgroundFullscreen.next()
        )
    }

    @Test
    fun prefValuesRoundTripAndDefaultToOff() {
        VisualizerDisplayMode.entries.forEach { mode ->
            assertEquals(mode, VisualizerDisplayMode.fromPref(mode.prefValue))
        }
        assertEquals(VisualizerDisplayMode.Off, VisualizerDisplayMode.fromPref(null))
        assertEquals(VisualizerDisplayMode.Off, VisualizerDisplayMode.fromPref("tidak-dikenal"))
        assertEquals(2_000L, VisualizerDisplayState.FADE_DELAY_MS)
    }
}
