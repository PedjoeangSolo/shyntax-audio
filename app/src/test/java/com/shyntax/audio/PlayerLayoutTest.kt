package com.shyntax.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Logika tata letak pemutar beta.5: waveform transport + cari lagu. */
class PlayerLayoutTest {

    @Test
    fun waveformBarsAreBoundedAndReflectFft() {
        val empty = waveformBarHeights(FloatArray(0), 48)
        assertEquals(48, empty.size)
        assertTrue(empty.all { it in 0.10f..1f })

        val fft = FloatArray(64) { if (it < 32) 1f else 0f }
        val bars = waveformBarHeights(fft, 48)
        assertEquals(48, bars.size)
        assertTrue(bars.all { it in 0.10f..1f })
        assertTrue(bars.first() > bars.last())
        assertTrue(waveformBarHeights(fft, 0).isEmpty())
    }

    @Test
    fun searchMatchesTitleArtistAlbumCaseInsensitive() {
        assertTrue(trackMatchesQuery("On My Way", "Alan Walker", "Diamonds", "alan"))
        assertTrue(trackMatchesQuery("On My Way", "Alan Walker", "Diamonds", "DIAMONDS"))
        assertTrue(trackMatchesQuery("On My Way", "Alan Walker", "Diamonds", "my way"))
        assertTrue(trackMatchesQuery("On My Way", "Alan Walker", "Diamonds", "  "))
        assertFalse(trackMatchesQuery("On My Way", "Alan Walker", "Diamonds", "linkin"))
    }
}
