package com.shyntax.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EqProfileSyncAndAudiophileTest {

    @Test
    fun profileJsonRoundtripsWindowsShyntaxEqV2Schema() {
        val levels = MutableList(31) { 0f }.apply {
            this[0] = 4.5f
            this[17] = -2.0f
            this[30] = 3.0f
        }
        val orig = AudioEffectSettings(
            bass = 35,
            treble = 4,
            width = 40,
            loudness = 250,
            crossfeed = 65,
            balance = -0.35f,
            mono = true,
            ditherBits = 24,
            eqEnabled = true,
            eqBandCount = 31,
            eqPreamp = -3.5f,
            eqLevels = levels,
            eqParametricActive = true,
            parametricFrequencies = listOf(55f, 220f, 1200f, 3800f, 11000f),
            parametricGains = listOf(3.0f, -1.5f, 2.0f, -2.5f, 1.0f),
            parametricQs = listOf(1.2f, 1.8f, 1.0f, 2.2f, 0.8f)
        )

        val json = EqProfileCodec.exportProfileJson("Studio Night", orig, limiterEnabled = true)
        assertTrue(json.contains("\"format\": \"shyntax-eq-v2\""))
        assertTrue(json.contains("\"crossfeed_pct\": 65.0"))
        assertTrue(json.contains("\"dither_bits\": 24"))

        val imported = EqProfileCodec.importProfileText(json, AudioEffectSettings())
        assertNotNull(imported)
        val restored = imported!!.settings
        assertEquals("Studio Night", imported.name)
        assertEquals(true, imported.limiterEnabled)
        assertEquals(35, restored.bass)
        assertEquals(4, restored.treble)
        assertEquals(40, restored.width)
        assertEquals(250, restored.loudness)
        assertEquals(65, restored.crossfeed)
        assertEquals(-0.35f, restored.balance, 0.01f)
        assertTrue(restored.mono)
        assertEquals(24, restored.ditherBits)
        assertEquals(-3.5f, restored.eqPreamp, 0.01f)
        assertEquals(4.5f, restored.eqLevels[0], 0.01f)
        assertEquals(-2.0f, restored.eqLevels[17], 0.01f)
        assertEquals(3.0f, restored.eqLevels[30], 0.01f)
        assertTrue(restored.eqParametricActive)
        assertEquals(1200f, restored.parametricFrequencies[2], 0.5f)
        assertEquals(2.0f, restored.parametricGains[2], 0.01f)
    }

    @Test
    fun autoEqGraphicEqInterpolatesAndComputesAutoPreamp() {
        val raw = "GraphicEQ: 20 6.0; 1000 0.0; 20000 -4.0"
        val imported = EqProfileCodec.importProfileText(raw, AudioEffectSettings())
        assertNotNull(imported)
        val s = imported!!.settings
        assertTrue(s.eqEnabled)
        assertFalse(s.eqParametricActive)
        assertEquals(31, s.eqBandCount)
        assertEquals(6.0f, s.eqLevels[0], 0.05f)
        assertEquals(0.0f, s.eqLevels[17], 0.1f)
        assertEquals(-4.0f, s.eqLevels[30], 0.05f)
        assertEquals(-6.0f, s.eqPreamp, 0.01f)

        val exported = EqProfileCodec.exportGraphicEq(s.eqLevels)
        assertTrue(exported.startsWith("GraphicEQ: 20 6.0;"))
    }

    @Test
    fun autoEqParametricParsesFiltersIntoFiveAndroidPeqBands() {
        val raw = """
            Preamp: -4.2 dB
            Filter 1: ON PK Fc 105 Hz Gain 4.5 dB Q 0.9
            Filter 2: ON PK Fc 1800 Hz Gain -2.3 dB Q 1.7
            Filter 3: OFF PK Fc 500 Hz Gain 9.0 dB Q 1.0
            Filter 4: ON PK Fc 6500 Hz Gain 3.1 dB Q 2.1
        """.trimIndent()

        val imported = EqProfileCodec.importProfileText(raw, AudioEffectSettings())
        assertNotNull(imported)
        val s = imported!!.settings
        assertTrue(s.eqEnabled)
        assertTrue(s.eqParametricActive)
        assertEquals(-4.2f, s.eqPreamp, 0.01f)
        assertEquals(105f, s.parametricFrequencies[0], 0.5f)
        assertEquals(4.5f, s.parametricGains[0], 0.01f)
        assertEquals(1800f, s.parametricFrequencies[1], 0.5f)
        assertEquals(-2.3f, s.parametricGains[1], 0.01f)
        assertEquals(6500f, s.parametricFrequencies[2], 0.5f)
        assertEquals(3.1f, s.parametricGains[2], 0.01f)

        assertNull(EqProfileCodec.importProfileText("invalid garbage", AudioEffectSettings()))
    }

    @Test
    fun rustDspParamsPropagatesAudiophileFieldsFromAudioEffectSettings() {
        val settings = AudioEffectSettings(
            crossfeed = 55,
            balance = 0.4f,
            mono = true,
            ditherBits = 16
        ).normalized()
        assertTrue(settings.hasActiveDsp())

        val rustParams = RustDspParams.fromAudioEffectSettings(settings, limiterEnabled = true)
        assertEquals(55f, rustParams.crossfeedPct, 0.01f)
        assertEquals(0.4f, rustParams.stereoBalance, 0.01f)
        assertTrue(rustParams.mono)
        assertEquals(16, rustParams.ditherBits)

        // Invalid dither bit depths sanitize cleanly to 0
        val sanitized = AudioEffectSettings(ditherBits = 32, crossfeed = 150, balance = 9f).normalized()
        assertEquals(0, sanitized.ditherBits)
        assertEquals(100, sanitized.crossfeed)
        assertEquals(1f, sanitized.balance, 0.001f)
    }

    @Test
    fun lrcOffsetTagParsesAndSkipsHeaderMetadataLines() {
        val raw = """
            [ti:Neon Blue]
            [ar:Shyntax]
            [offset:-750]
            [00:10.00]Line one
            [00:15.50]Line two
        """.trimIndent()

        assertEquals(-750L, parseLrcOffsetMs(raw))
        val lines = parseLyrics(raw)
        assertEquals(2, lines.size)
        assertEquals(10_000L, lines[0].timeMs)
        assertEquals("Line one", lines[0].text)
        assertEquals(15_500L, lines[1].timeMs)
        assertEquals("Line two", lines[1].text)
    }
}
