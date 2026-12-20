package com.shyntax.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

class EqResponseTest {

    @Test
    fun peaking1kPlus6Db_31BandQ_matchesRbjReferenceValues() {
        val c = EqBiquadCoeffs.design(
            filterType = RustFilterType.PEAKING,
            sampleRateHz = 48_000,
            freqHz = 1_000.0,
            q = EqResponse.GRAPHIC_31_Q,
            gainDb = 6.0
        )
        assertTrue(c.isStable())
        assertEquals(6.0000, c.magnitudeDb(1_000.0, 48_000), 0.01)
        assertEquals(1.2937, c.magnitudeDb(1_250.0, 48_000), 0.01)
        assertEquals(1.2964, c.magnitudeDb(800.0, 48_000), 0.01)
        assertEquals(0.0035, c.magnitudeDb(100.0, 48_000), 0.01)
    }

    @Test
    fun peaking1kMinus12Db_10BandQ_matchesRbjReferenceValues() {
        val c = EqBiquadCoeffs.design(
            filterType = RustFilterType.PEAKING,
            sampleRateHz = 48_000,
            freqHz = 1_000.0,
            q = sqrt(2.0),
            gainDb = -12.0
        )
        assertTrue(c.isStable())
        assertEquals(-12.0000, c.magnitudeDb(1_000.0, 48_000), 0.01)
        assertEquals(-2.4907, c.magnitudeDb(2_000.0, 48_000), 0.01)
        assertEquals(-2.5100, c.magnitudeDb(500.0, 48_000), 0.01)
    }

    @Test
    fun lowShelf100HzPlus9Db_matchesRbjReferenceValues() {
        val c = EqBiquadCoeffs.design(
            filterType = RustFilterType.LOW_SHELF,
            sampleRateHz = 48_000,
            freqHz = 100.0,
            q = 1.0 / sqrt(2.0),
            gainDb = 9.0
        )
        assertTrue(c.isStable())
        assertEquals(8.9829, c.magnitudeDb(20.0, 48_000), 0.01)
        assertEquals(8.7367, c.magnitudeDb(40.0, 48_000), 0.01)
        assertEquals(4.5000, c.magnitudeDb(100.0, 48_000), 0.01)
        assertEquals(0.0011, c.magnitudeDb(1_000.0, 48_000), 0.01)
    }

    @Test
    fun highShelf6300HzPlus12Db_matchesRbjReferenceValues() {
        val c = EqBiquadCoeffs.design(
            filterType = RustFilterType.HIGH_SHELF,
            sampleRateHz = 48_000,
            freqHz = 6_300.0,
            q = 1.0 / sqrt(2.0),
            gainDb = 12.0
        )
        assertTrue(c.isStable())
        assertEquals(0.0082, c.magnitudeDb(1_000.0, 48_000), 0.01)
        assertEquals(6.0000, c.magnitudeDb(6_300.0, 48_000), 0.01)
        assertEquals(11.9347, c.magnitudeDb(16_000.0, 48_000), 0.01)
    }

    @Test
    fun adjacent31BandsOverlap_sumsFilterResponsesProperly() {
        // Index 17 = 1000 Hz, Index 18 = 1250 Hz in ISO 31-band table.
        val levels = MutableList(31) { 0f }.apply {
            this[17] = 6f
            this[18] = 6f
        }
        val at1000 = EqResponse.evaluateAt(
            freqHz = 1_000.0,
            mode = EqCurveMode.GRAPHIC_31,
            eqEnabled = true,
            graphicLevelsDb = levels,
            sampleRateHz = 48_000
        )
        val at1118 = EqResponse.evaluateAt(
            freqHz = 1_118.0,
            mode = EqCurveMode.GRAPHIC_31,
            eqEnabled = true,
            graphicLevelsDb = levels,
            sampleRateHz = 48_000
        )
        assertEquals(7.2937, at1000, 0.01)
        assertEquals(6.1809, at1118, 0.01)
    }

    @Test
    fun all31BandsPlus12Db_showsRealStackingAndRippleAndAutoScales() {
        val allPlus12 = List(31) { 12f }
        val at1000 = EqResponse.evaluateAt(
            freqHz = 1_000.0,
            mode = EqCurveMode.GRAPHIC_31,
            eqEnabled = true,
            graphicLevelsDb = allPlus12,
            sampleRateHz = 48_000
        )
        val at1118 = EqResponse.evaluateAt(
            freqHz = 1_118.0,
            mode = EqCurveMode.GRAPHIC_31,
            eqEnabled = true,
            graphicLevelsDb = allPlus12,
            sampleRateHz = 48_000
        )
        assertEquals(20.94, at1000, 0.05)
        assertEquals(17.42, at1118, 0.05)

        val curve = EqResponse.computeCurve(
            mode = EqCurveMode.GRAPHIC_31,
            eqEnabled = true,
            graphicLevelsDb = allPlus12,
            sampleRateHz = 48_000
        )
        assertEquals(24, curve.scaleHalfRangeDb)
        assertTrue(curve.maxDb <= curve.scaleHalfRangeDb.toDouble())
    }

    @Test
    fun peaking20kAt44100Hz_staysRepresentableAndHitsExactCenterGain() {
        val levels = MutableList(31) { 0f }.apply { this[30] = 6f }
        val at20k = EqResponse.evaluateAt(
            freqHz = 20_000.0,
            mode = EqCurveMode.GRAPHIC_31,
            eqEnabled = true,
            graphicLevelsDb = levels,
            sampleRateHz = 44_100
        )
        assertEquals(6.0000, at20k, 0.01)
    }

    @Test
    fun allFlat_isZeroDbAtEveryPoint() {
        val curve = EqResponse.computeCurve(
            mode = EqCurveMode.GRAPHIC_31,
            eqEnabled = true,
            preampDb = 0f,
            graphicLevelsDb = List(31) { 0f },
            bassBoostPercent = 0,
            trebleDb = 0,
            sampleRateHz = 48_000
        )
        assertTrue(curve.points.isNotEmpty())
        for (pt in curve.points) {
            assertEquals(0.0, pt.magnitudeDb, 1e-9)
        }
        assertEquals(12, curve.scaleHalfRangeDb)
    }

    @Test
    fun preampOnly_shiftsEntireCurveByExactPreampDb() {
        for (preamp in listOf(5.5f, -7.25f)) {
            val curve = EqResponse.computeCurve(
                mode = EqCurveMode.GRAPHIC_31,
                eqEnabled = true,
                preampDb = preamp,
                graphicLevelsDb = List(31) { 0f },
                bassBoostPercent = 0,
                trebleDb = 0,
                sampleRateHz = 48_000
            )
            for (pt in curve.points) {
                assertEquals(preamp.toDouble(), pt.magnitudeDb, 1e-6)
            }
        }
    }

    @Test
    fun eqDisabled_skipsEqBandsButRetainsPreampAndToneShelves() {
        val levels = MutableList(31) { 0f }.apply { this[17] = 12f }
        val at1000 = EqResponse.evaluateAt(
            freqHz = 1_000.0,
            mode = EqCurveMode.GRAPHIC_31,
            eqEnabled = false,
            preampDb = -2f,
            graphicLevelsDb = levels,
            bassBoostPercent = 100, // +9 dB low shelf @ 100 Hz
            trebleDb = 12,          // +12 dB high shelf @ 6.3 kHz
            sampleRateHz = 48_000
        )
        val at20 = EqResponse.evaluateAt(
            freqHz = 20.0,
            mode = EqCurveMode.GRAPHIC_31,
            eqEnabled = false,
            preampDb = -2f,
            graphicLevelsDb = levels,
            bassBoostPercent = 100,
            trebleDb = 12,
            sampleRateHz = 48_000
        )
        val at16k = EqResponse.evaluateAt(
            freqHz = 16_000.0,
            mode = EqCurveMode.GRAPHIC_31,
            eqEnabled = false,
            preampDb = -2f,
            graphicLevelsDb = levels,
            bassBoostPercent = 100,
            trebleDb = 12,
            sampleRateHz = 48_000
        )
        // 1 kHz graphic band must NOT apply when eqEnabled == false; preamp + tiny shelf tails remain.
        assertEquals(-2.0 + 0.0011 + 0.0082, at1000, 0.02)
        // Low shelf +9 dB at 20 Hz minus 2 dB preamp.
        assertEquals(-2.0 + 8.9829, at20, 0.02)
        // High shelf +12 dB at 16 kHz minus 2 dB preamp.
        assertEquals(-2.0 + 11.9347, at16k, 0.02)
    }

    @Test
    fun graphic10Band_usesRustIndexMappingAndSqrt2Q() {
        // 10-band index 5 (1000 Hz) reads levels[5 * 30 / 9] = levels[16].
        val levels = MutableList(31) { 0f }.apply { this[16] = -12f }
        val at1k = EqResponse.evaluateAt(
            freqHz = 1_000.0,
            mode = EqCurveMode.GRAPHIC_10,
            eqEnabled = true,
            graphicLevelsDb = levels,
            sampleRateHz = 48_000
        )
        val at2k = EqResponse.evaluateAt(
            freqHz = 2_000.0,
            mode = EqCurveMode.GRAPHIC_10,
            eqEnabled = true,
            graphicLevelsDb = levels,
            sampleRateHz = 48_000
        )
        assertEquals(-12.0000, at1k, 0.01)
        assertEquals(-2.4907, at2k, 0.01)
    }

    @Test
    fun parametric5Band_evaluatesCenterAndBandwidthAccurately() {
        val freqs = listOf(60f, 250f, 1_337f, 4_000f, 12_000f)
        val gains = listOf(0f, 0f, 8f, 0f, 0f)
        val qs = listOf(1f, 1f, 3.5f, 1f, 1f)

        val atCenter = EqResponse.evaluateAt(
            freqHz = 1_337.0,
            mode = EqCurveMode.PARAMETRIC,
            eqEnabled = true,
            parametricFrequenciesHz = freqs,
            parametricGainsDb = gains,
            parametricQs = qs,
            sampleRateHz = 48_000
        )
        assertEquals(8.0000, atCenter, 0.01)

        val curve = EqResponse.computeCurve(
            mode = EqCurveMode.PARAMETRIC,
            eqEnabled = true,
            parametricFrequenciesHz = freqs,
            parametricGainsDb = gains,
            parametricQs = qs,
            sampleRateHz = 48_000
        )
        // Because active band centers are merged, the exact 1337 Hz peak is not missed.
        assertEquals(8.0, curve.maxDb, 0.02)
    }

    @Test
    fun lowSampleRate8kHz_skipsGraphicBandsAndTrebleAboveNyquistMargin() {
        // At 8 kHz, 0.48 * 8000 = 3840 Hz -> graphic bands >= 4 kHz and 6.3 kHz treble are skipped.
        val highBandsOnly = MutableList(31) { i ->
            if (EqResponse.GRAPHIC_31_FREQS_HZ[i] >= 4_000.0) 12f else 0f
        }
        val curveSkipped = EqResponse.computeCurve(
            mode = EqCurveMode.GRAPHIC_31,
            eqEnabled = true,
            graphicLevelsDb = highBandsOnly,
            trebleDb = 12,
            sampleRateHz = 8_000
        )
        for (pt in curveSkipped.points) {
            assertEquals(0.0, pt.magnitudeDb, 1e-9)
        }

        // Meanwhile, a band below 3840 Hz (1 kHz) still applies cleanly at 8 kHz.
        val with1k = highBandsOnly.toMutableList().apply { this[17] = 6f }
        val at1k = EqResponse.evaluateAt(
            freqHz = 1_000.0,
            mode = EqCurveMode.GRAPHIC_31,
            eqEnabled = true,
            graphicLevelsDb = with1k,
            trebleDb = 12,
            sampleRateHz = 8_000
        )
        assertEquals(6.0000, at1k, 0.01)
    }

    @Test
    fun extremeAndNonFiniteInputs_neverProduceNaNOrInfinity() {
        val wildLevels = List(31) { i ->
            when (i % 4) {
                0 -> Float.NaN
                1 -> Float.POSITIVE_INFINITY
                2 -> Float.NEGATIVE_INFINITY
                else -> 12f
            }
        }
        for (fs in listOf(0, 8_000, 44_100, 48_000, 96_000, 384_000)) {
            val curve = EqResponse.computeCurve(
                mode = EqCurveMode.GRAPHIC_31,
                eqEnabled = true,
                preampDb = Float.NaN,
                graphicLevelsDb = wildLevels,
                bassBoostPercent = 200,
                trebleDb = 99,
                sampleRateHz = fs
            )
            assertTrue(curve.minDb.isFinite())
            assertTrue(curve.maxDb.isFinite())
            for (pt in curve.points) {
                assertTrue("Non-finite magnitude at ${pt.frequencyHz} Hz (fs=$fs)", pt.magnitudeDb.isFinite())
                assertTrue("Non-finite logPosition at ${pt.frequencyHz} Hz", pt.logPosition.isFinite())
            }
        }

        // Direct biquad design stability check at extreme frequencies, Q, and gains.
        val types = listOf(RustFilterType.PEAKING, RustFilterType.LOW_SHELF, RustFilterType.HIGH_SHELF)
        for (fs in listOf(8_000, 48_000, 384_000)) {
            for (type in types) {
                for (f in listOf(0.0, 10.0, 20_000.0, 1_000_000.0, Double.NaN)) {
                    for (q in listOf(0.01, 0.1, 20.0, 1000.0, Double.POSITIVE_INFINITY)) {
                        for (g in listOf(-48.0, 0.0, 48.0, Double.NaN)) {
                            val c = EqBiquadCoeffs.design(type, fs, f, q, g)
                            assertTrue("Unstable coeffs for $type fs=$fs f=$f q=$q g=$g", c.isStable())
                            assertTrue(c.magnitudeDb(1_000.0, fs).isFinite())
                        }
                    }
                }
            }
        }
    }

    @Test
    fun chartScaleRoundsUpCleanlyAndNeverClipsExtremeCurve() {
        assertEquals(12, EqResponse.selectScaleHalfRangeDb(0.0))
        assertEquals(12, EqResponse.selectScaleHalfRangeDb(12.0))
        assertEquals(18, EqResponse.selectScaleHalfRangeDb(12.1))
        assertEquals(24, EqResponse.selectScaleHalfRangeDb(20.94))
        assertEquals(36, EqResponse.selectScaleHalfRangeDb(33.0))
        assertEquals(48, EqResponse.selectScaleHalfRangeDb(42.5))
        assertEquals(60, EqResponse.selectScaleHalfRangeDb(51.0))

        // Extreme worst case: all 31 bands +12 dB + preamp +12 dB + bass 100% + treble +12 dB.
        val extreme = EqResponse.computeCurve(
            mode = EqCurveMode.GRAPHIC_31,
            eqEnabled = true,
            preampDb = 12f,
            graphicLevelsDb = List(31) { 12f },
            bassBoostPercent = 100,
            trebleDb = 12,
            sampleRateHz = 48_000
        )
        val peakAbs = max(abs(extreme.minDb), abs(extreme.maxDb))
        assertTrue(
            "Scale ±${extreme.scaleHalfRangeDb} dB clipped extreme peak $peakAbs dB",
            peakAbs <= extreme.scaleHalfRangeDb.toDouble()
        )
    }

    @Test
    fun curveFrequencies_areStrictlyMonotonicInLogScale() {
        val curve = EqResponse.computeCurve(
            mode = EqCurveMode.GRAPHIC_31,
            eqEnabled = true,
            graphicLevelsDb = List(31) { 3f },
            sampleRateHz = 48_000,
            pointCount = 240
        )
        assertTrue(curve.points.size >= 240)
        assertEquals(20.0, curve.points.first().frequencyHz, 1e-6)
        assertEquals(20_000.0, curve.points.last().frequencyHz, 1e-6)
        assertEquals(0f, curve.points.first().logPosition, 1e-6f)
        assertEquals(1f, curve.points.last().logPosition, 1e-6f)

        for (i in 1 until curve.points.size) {
            val prev = curve.points[i - 1]
            val curr = curve.points[i]
            assertTrue(
                "Frequencies must strictly increase: ${prev.frequencyHz} -> ${curr.frequencyHz}",
                curr.frequencyHz > prev.frequencyHz
            )
            assertTrue(
                "Log positions must strictly increase: ${prev.logPosition} -> ${curr.logPosition}",
                curr.logPosition > prev.logPosition
            )
            assertTrue(curr.logPosition in 0f..1f)
        }
    }
}
