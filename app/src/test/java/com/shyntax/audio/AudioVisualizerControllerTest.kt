package com.shyntax.audio

import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Tes visualizer PCM internal (pengganti API Visualizer Android):
 * ring buffer feed, FFT bin, kebijakan restore cepat. Tanpa izin
 * mikrofon, tanpa sesi audio.
 */
class AudioVisualizerControllerTest {

    @Before
    fun setUp() {
        PcmVisualizerFeed.reset()
    }

    @Test
    fun feedSnapshotReturnsLastSamplesInOrderWithZeroPadding() {
        repeat(10) { PcmVisualizerFeed.writeMono(it / 10f) }
        val out = FloatArray(16)
        PcmVisualizerFeed.snapshotInto(out)
        for (i in 0 until 6) assertEquals(0f, out[i], 0.0001f)
        for (i in 0 until 10) assertEquals(i / 10f, out[6 + i], 0.0001f)
        assertEquals(10L, PcmVisualizerFeed.totalWritten())
    }

    @Test
    fun feedWrapsAroundAndClampsAndIgnoresNonFinite() {
        repeat(PcmVisualizerFeed.CAPACITY + 5) { PcmVisualizerFeed.writeMono(2f) }
        PcmVisualizerFeed.writeMono(Float.NaN)
        PcmVisualizerFeed.writeMono(Float.POSITIVE_INFINITY)
        val out = FloatArray(8)
        PcmVisualizerFeed.snapshotInto(out)
        out.forEach { assertEquals(1f, it, 0.0001f) }
    }

    @Test
    fun fftBinsPeakNearSineFrequencyAndStayInRange() {
        val n = PcmVisualizerFeed.FFT_SIZE
        val samples = FloatArray(n) { i -> sin(2.0 * PI * 32 * i / n).toFloat() * 0.8f }
        val bins = PcmVisualizerMath.computeBins(samples, 64)
        assertEquals(64, bins.size)
        bins.forEach { assertTrue(it in 0f..1f) }
        val peakBin = bins.indices.maxByOrNull { bins[it] } ?: -1
        assertTrue("peakBin=$peakBin", peakBin in 28..44)
        assertTrue(bins[peakBin] > 0.5f)
        assertTrue(bins[63] < bins[peakBin] * 0.5f)
    }

    @Test
    fun fftOfSilenceIsZero() {
        val bins = PcmVisualizerMath.computeBins(FloatArray(1024), 32)
        bins.forEach { assertEquals(0f, it, 0.0001f) }
    }

    @Test
    fun fastRestoreWithSavedUriNeverWaitsForLibrary() {
        val paused = FastRestorePolicy.decide("content://x/1", false, forcePlay = false, wasPlaying = false)
        assertEquals(FastRestorePolicy.Action.RESTORE_NOW, paused.action)
        assertFalse(paused.shouldPlay)
        val wasPlaying = FastRestorePolicy.decide("content://x/1", false, forcePlay = false, wasPlaying = true)
        assertEquals(FastRestorePolicy.Action.RESTORE_NOW, wasPlaying.action)
        assertTrue(wasPlaying.shouldPlay)
        val forced = FastRestorePolicy.decide("content://x/1", false, forcePlay = true, wasPlaying = false)
        assertTrue(forced.shouldPlay)
    }

    @Test
    fun fastRestoreWithoutSavedUriOnlyWaitsWhenPlayPressed() {
        assertEquals(
            FastRestorePolicy.Action.NONE,
            FastRestorePolicy.decide(null, false, forcePlay = false, wasPlaying = true).action
        )
        assertEquals(
            FastRestorePolicy.Action.WAIT_FOR_LIBRARY,
            FastRestorePolicy.decide(null, false, forcePlay = true, wasPlaying = false).action
        )
        assertEquals(
            FastRestorePolicy.Action.RESTORE_NOW,
            FastRestorePolicy.decide("", true, forcePlay = true, wasPlaying = false).action
        )
    }

    @Test
    fun queueExpansionOnlyForSingleRestoredItem() {
        assertEquals(3 to 3, FastRestorePolicy.queueExpansion(1, 1, 3, 10, false))
        assertEquals(0 to 0, FastRestorePolicy.queueExpansion(1, 0, 0, 10, false))
        assertNull(FastRestorePolicy.queueExpansion(10, 10, 3, 10, false))
        assertNull(FastRestorePolicy.queueExpansion(1, 5, 3, 10, false))
        assertNull(FastRestorePolicy.queueExpansion(1, 1, -1, 10, false))
        assertNull(FastRestorePolicy.queueExpansion(1, 1, 0, 1, false))
        assertNull(FastRestorePolicy.queueExpansion(1, 1, 3, 10, true))
    }
}
