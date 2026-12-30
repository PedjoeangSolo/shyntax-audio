package com.shyntax.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

class KotlinIemFineVolumeTest {

    @Test
    fun defaultIsOffAtUnityAndStrictlyAttenuationOnly() {
        val defaults = KotlinProDspSettings()
        assertFalse("IEM fine volume must default to OFF", defaults.fineVolumeEnabled)
        assertEquals(100, defaults.fineVolumeStep)
        assertEquals(0f, defaults.fineVolumeDb, 0.0001f)
        assertEquals(1.0, defaults.fineVolumeLinearGain, 1e-9)

        // Step 0..100 must be strictly monotonic and never boost above 0 dB / linear 1.0.
        var prevDb = -100f
        var prevLin = -1.0
        for (step in 0..100) {
            val db = KotlinProDspSettings.fineVolumeStepToDb(step)
            val lin = KotlinProDspSettings.fineVolumeStepToLinearGain(step)
            assertTrue("Step $step must never boost: $db dB", db <= 0f)
            assertTrue("Step $step linear gain must be <= 1.0: $lin", lin in 0.0..1.0)
            assertTrue("Step $step dB must increase monotonically", db > prevDb)
            assertTrue("Step $step linear gain must increase monotonically", lin > prevLin)
            prevDb = db
            prevLin = lin
        }

        // Out-of-bounds steps clamp safely and never boost.
        assertEquals(-60f, KotlinProDspSettings.fineVolumeStepToDb(-50), 0.0001f)
        assertEquals(0.0, KotlinProDspSettings.fineVolumeStepToLinearGain(-50), 1e-9)
        assertEquals(0f, KotlinProDspSettings.fineVolumeStepToDb(500), 0.0001f)
        assertEquals(1.0, KotlinProDspSettings.fineVolumeStepToLinearGain(500), 1e-9)
    }

    @Test
    fun stepAndDbConversionsMatchExact0Point4DbResolution() {
        assertEquals(-60f, KotlinProDspSettings.fineVolumeStepToDb(0), 0.001f)
        assertEquals(-39.6f, KotlinProDspSettings.fineVolumeStepToDb(1), 0.001f)
        assertEquals(-20.0f, KotlinProDspSettings.fineVolumeStepToDb(50), 0.001f)
        assertEquals(-6.0f, KotlinProDspSettings.fineVolumeStepToDb(85), 0.001f)
        assertEquals(-0.4f, KotlinProDspSettings.fineVolumeStepToDb(99), 0.001f)
        assertEquals(0f, KotlinProDspSettings.fineVolumeStepToDb(100), 0.001f)

        assertEquals(0, KotlinProDspSettings.fineVolumeDbToStep(-60f))
        assertEquals(50, KotlinProDspSettings.fineVolumeDbToStep(-20f))
        assertEquals(85, KotlinProDspSettings.fineVolumeDbToStep(-6f))
        assertEquals(100, KotlinProDspSettings.fineVolumeDbToStep(0f))
        assertEquals(100, KotlinProDspSettings.fineVolumeDbToStep(+12f)) // positive dB clamped to unity
        assertEquals(100, KotlinProDspSettings.fineVolumeDbToStep(Float.NaN))
    }

    @Test
    fun biquadEngineAppliesActualIemAttenuationToPcmAudio() {
        val sampleRate = 48_000
        val frames = 4096
        val engine = KotlinBiquadDspEngine()
        engine.configure(sampleRate, 2)

        // When OFF, engine must be inactive and leave PCM bit-exact untouched.
        engine.updateSettings(KotlinProDspSettings(fineVolumeEnabled = false, fineVolumeStep = 50))
        assertFalse(engine.isProcessingActive())
        val untouched = FloatArray(frames * 2) { idx -> sin(2.0 * PI * 1000.0 * (idx / 2) / sampleRate).toFloat() * 0.5f }
        val originalCopy = untouched.copyOf()
        engine.processInterleavedFloat(untouched)
        assertTrue(untouched.contentEquals(originalCopy))

        // When ON at step 85 (-6.0 dB), steady-state RMS must drop by ~6.0 dB (~0.5012x).
        engine.updateSettings(KotlinProDspSettings(fineVolumeEnabled = true, fineVolumeStep = 85))
        engine.reset()
        assertTrue(engine.isProcessingActive())
        val attenuated = originalCopy.copyOf()
        engine.processInterleavedFloat(attenuated)
        val inRms = rmsOfSecondHalf(originalCopy)
        val outRms = rmsOfSecondHalf(attenuated)
        val expectedRatio = 10.0.pow(-6.0 / 20.0)
        assertEquals(expectedRatio, outRms / inRms, 0.01)

        // When ON at step 0 (Mute), output must be silence.
        engine.updateSettings(KotlinProDspSettings(fineVolumeEnabled = true, fineVolumeStep = 0))
        engine.reset()
        val muted = originalCopy.copyOf()
        engine.processInterleavedFloat(muted)
        assertEquals(0.0, rmsOfSecondHalf(muted), 1e-6)
    }

    private fun rmsOfSecondHalf(samples: FloatArray): Double {
        var sumSq = 0.0
        val start = samples.size / 2
        val count = samples.size - start
        for (i in start until samples.size) {
            val v = samples[i].toDouble()
            sumSq += v * v
        }
        return sqrt(sumSq / count.coerceAtLeast(1))
    }
}
