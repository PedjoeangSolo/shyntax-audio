package com.shyntax.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoEqTxtParserTest {

    @Test
    fun parsesStandardEqualizerApoAndAutoEqProfile() {
        val raw = """
            # AutoEQ sample profile
            Preamp: -6.2 dB
            Filter 1: ON PK Fc 105 Hz Gain -2.4 dB Q 1.41
            Filter 2: ON LSC Fc 85 Hz Gain 4.5 dB Q 0.71
            Filter 3: ON HSC Fc 8.0 kHz Gain -1.8 dB Q 0.70
            Filter 4: ON HPQ Fc 25 Hz Q 0.707 24 dB
            Filter 5: ON LP48 Fc 18000 Hz Q 0.707
            Filter 6: ON NO Fc 5000 Hz Q 6.0
            Filter 7: ON BP Fc 1000 Hz BW Oct 1.0
            Filter 8: ON AP Fc 400 Hz Q 1.0
            Filter 9: OFF PK Fc 200 Hz Gain 5.0 dB Q 1.0
        """.trimIndent()

        val result = AutoEqTxtParser.parse(raw)
        assertNotNull(result)
        result!!
        assertEquals(-6.2f, result.preampDb!!, 0.01f)
        assertEquals(8, result.importedFilterCount)
        assertEquals(0, result.skippedOverflowCount)
        assertEquals(10, result.bands.size)

        assertEquals(RustFilterType.PEAKING, result.bands[0].filterType)
        assertEquals(105f, result.bands[0].frequencyHz, 0.1f)
        assertEquals(-2.4f, result.bands[0].gainDb, 0.01f)
        assertEquals(1.41f, result.bands[0].q, 0.01f)

        assertEquals(RustFilterType.LOW_SHELF, result.bands[1].filterType)
        assertEquals(4.5f, result.bands[1].gainDb, 0.01f)

        assertEquals(RustFilterType.HIGH_SHELF, result.bands[2].filterType)
        assertEquals(8000f, result.bands[2].frequencyHz, 0.5f)
        assertEquals(-1.8f, result.bands[2].gainDb, 0.01f)

        assertEquals(RustFilterType.HIGH_PASS, result.bands[3].filterType)
        assertEquals(2, result.bands[3].slopeOrder)
        assertEquals(0f, result.bands[3].gainDb, 0.001f)

        assertEquals(RustFilterType.LOW_PASS, result.bands[4].filterType)
        assertEquals(4, result.bands[4].slopeOrder)

        assertEquals(RustFilterType.NOTCH, result.bands[5].filterType)
        assertEquals(6.0f, result.bands[5].q, 0.01f)

        assertEquals(RustFilterType.BAND_PASS, result.bands[6].filterType)
        // BW Oct 1.0 -> Q ~= 1.4142
        assertEquals(1.414f, result.bands[6].q, 0.02f)

        assertEquals(RustFilterType.ALL_PASS, result.bands[7].filterType)
    }

    @Test
    fun parsesCommaDecimalsBomAndCountsOverflowAboveTenBands() {
        val sb = StringBuilder("\uFEFFPreamp: -3,5 dB\n")
        for (i in 1..13) {
            sb.append("Filter $i: ON PK Fc ${50 * i} Hz Gain +1,5 dB Q 1,25 ; inline comment\n")
        }
        val result = AutoEqTxtParser.parse(sb.toString())
        assertNotNull(result)
        result!!
        assertEquals(-3.5f, result.preampDb!!, 0.01f)
        assertEquals(10, result.importedFilterCount)
        assertEquals(3, result.skippedOverflowCount)
        assertEquals(10, result.bands.size)
        assertEquals(500f, result.bands[9].frequencyHz, 0.1f)
    }

    @Test
    fun roundTripsFormatAndParse() {
        val bands = ProDspSettings.DEFAULT_PRO_PEQ_BANDS.toMutableList()
        bands[0] = ProParametricBandConfig(RustFilterType.LOW_SHELF, 1, 80f, 3.5f, 0.71f)
        bands[1] = ProParametricBandConfig(RustFilterType.PEAKING, 1, 1000f, -2.5f, 2.0f)
        bands[2] = ProParametricBandConfig(RustFilterType.HIGH_PASS, 2, 30f, 0f, 0.71f)
        bands[3] = ProParametricBandConfig(RustFilterType.BYPASS, 1, 250f, 0f, 1.0f)

        val formatted = AutoEqTxtParser.formatToEqualizerApoTxt(-4.0f, bands)
        assertTrue(formatted.contains("Preamp: -4.0 dB"))
        assertTrue(formatted.contains("Filter 4: OFF"))

        val reparsed = AutoEqTxtParser.parse(formatted)
        assertNotNull(reparsed)
        reparsed!!
        assertEquals(-4.0f, reparsed.preampDb!!, 0.01f)
        assertEquals(9, reparsed.importedFilterCount)
        assertEquals(RustFilterType.LOW_SHELF, reparsed.bands[0].filterType)
        assertEquals(3.5f, reparsed.bands[0].gainDb, 0.05f)
        assertEquals(RustFilterType.PEAKING, reparsed.bands[1].filterType)
        assertEquals(-2.5f, reparsed.bands[1].gainDb, 0.05f)
        assertEquals(RustFilterType.HIGH_PASS, reparsed.bands[2].filterType)
        assertEquals(2, reparsed.bands[2].slopeOrder)
    }

    @Test
    fun safelyRejectsMalformedCorruptBinaryAndOversizedInputs() {
        assertNull(AutoEqTxtParser.parse(null))
        assertNull(AutoEqTxtParser.parse(""))
        assertNull(AutoEqTxtParser.parse("   \n\t  "))
        assertNull(AutoEqTxtParser.parse("# only comments\n// nothing here"))
        assertNull(AutoEqTxtParser.parse("random garbage text without filters"))
        assertNull(AutoEqTxtParser.parse("PNG\u0000\u0001\u0002binary\u0000payload"))
        assertNull(AutoEqTxtParser.parse("Filter 1: ON PK Fc NaN Hz Gain 3 dB Q 1.0"))
        assertNull(AutoEqTxtParser.parse("Filter 1: ON PK Fc 0 Hz Gain 3 dB Q 1.0"))
        assertNull(AutoEqTxtParser.parse("Filter 1: ON PK Fc -100 Hz Gain 3 dB Q 1.0"))
        assertNull(AutoEqTxtParser.parse("Filter 1: ON PK Fc 99999 Hz Gain 3 dB Q 1.0"))
        assertNull(AutoEqTxtParser.parse("Filter 1: ON UNKNOWN_TYPE Fc 1000 Hz Gain 3 dB Q 1.0"))

        // Mixed valid + corrupt lines should still salvage valid filters without throwing.
        val mixed = """
            Filter 1: ON PK Fc bogus Hz Gain ??? Q -9
            Filter 2: ON PK Fc 500 Hz Gain +2.0 dB Q -5.0
            Filter 3: ON PK Fc 250000 Hz Gain +5.0 dB Q 1.0
        """.trimIndent()
        val partial = AutoEqTxtParser.parse(mixed)
        assertNotNull(partial)
        partial!!
        assertEquals(1, partial.importedFilterCount)
        assertEquals(500f, partial.bands[0].frequencyHz, 0.1f)
        // Negative Q falls back safely to default Q instead of destabilizing biquad.
        assertTrue(partial.bands[0].q in 0.1f..18.0f)

        // Oversized input must terminate cleanly without OOM or exception.
        val hugeGarbage = "X".repeat(AutoEqTxtParser.MAX_INPUT_CHARS + 10_000)
        assertNull(AutoEqTxtParser.parse(hugeGarbage))
    }
}
