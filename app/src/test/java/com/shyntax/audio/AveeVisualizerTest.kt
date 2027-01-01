package com.shyntax.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Mode visualizer Avee (v3.0.0-beta): matematika segment spectrum
 * melingkar/lurus yang ditulis ulang dari gaya Avee Player.
 */
class AveeVisualizerTest {

    @Test
    fun aveeModeIsOfferedNextToMilkdrop() {
        assertTrue(VISUALIZER_MODE_AVEE in VisualizerModes)
        assertTrue(VISUALIZER_MODE_MILKDROP in VisualizerModes)
        // Avee bukan Milkdrop: ia harus jalan di loop FFT PCM internal,
        // bukan menunggu mesin projectM.
        assertTrue(VISUALIZER_MODE_AVEE != VISUALIZER_MODE_MILKDROP)
    }

    @Test
    fun mirroredBinIsSymmetricAndInRange() {
        val segments = 64
        val bins = 64
        for (i in 0 until segments) {
            val bin = AveeVisualizerMath.mirroredBin(i, segments, bins)
            assertTrue(bin in 0 until bins)
            assertEquals(
                bin,
                AveeVisualizerMath.mirroredBin(segments - 1 - i, segments, bins)
            )
        }
        // Bass di puncak cincin, treble di sisi.
        assertEquals(0, AveeVisualizerMath.mirroredBin(0, segments, bins))
        assertTrue(AveeVisualizerMath.mirroredBin(31, segments, bins) > 48)
    }

    @Test
    fun mirroredBinHandlesDegenerateCounts() {
        assertEquals(0, AveeVisualizerMath.mirroredBin(0, 0, 64))
        assertEquals(0, AveeVisualizerMath.mirroredBin(3, 64, 0))
        assertEquals(0, AveeVisualizerMath.mirroredBin(0, 1, 1))
    }

    @Test
    fun litSegmentsQuantizesAndClamps() {
        assertEquals(1, AveeVisualizerMath.litSegments(0f, 12))
        assertEquals(12, AveeVisualizerMath.litSegments(1f, 12))
        assertEquals(6, AveeVisualizerMath.litSegments(0.5f, 12))
        assertEquals(1, AveeVisualizerMath.litSegments(-3f, 12))
        assertEquals(12, AveeVisualizerMath.litSegments(9f, 12))
        assertEquals(1, AveeVisualizerMath.litSegments(Float.NaN, 12))
        assertEquals(0, AveeVisualizerMath.litSegments(0.5f, 0))
    }

    @Test
    fun segmentHeatRunsColdToHot() {
        assertEquals(0f, AveeVisualizerMath.segmentHeat(0, 12), 0.0001f)
        assertEquals(1f, AveeVisualizerMath.segmentHeat(11, 12), 0.0001f)
        assertTrue(
            AveeVisualizerMath.segmentHeat(3, 12) <
                AveeVisualizerMath.segmentHeat(8, 12)
        )
        assertEquals(0f, AveeVisualizerMath.segmentHeat(0, 1), 0.0001f)
    }
}
