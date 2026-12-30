package com.shyntax.audio

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

class KotlinIemFineVolumeTest {

    @Test
    fun defaultIsOffAtUnityAndStrictlyAttenuationOnly() {
        val defaults = ProDspSettings()
        assertFalse("IEM fine volume must default to OFF", defaults.fineVolumeEnabled)
        assertEquals(100, defaults.fineVolumeStep)
        assertEquals(0f, defaults.fineVolumeDb, 0.0001f)

        // Step 0..100 must be strictly monotonic and never boost above 0 dB / linear 1.0.
        var prevDb = -100f
        var prevLin = -1.0
        for (step in 0..100) {
            val db = ProDspSettings.fineVolumeStepToDb(step)
            val lin = KotlinFineVolumeEngine.stepToLinearGain(step)
            assertTrue("Step $step must never boost: $db dB", db <= 0f)
            assertTrue("Step $step linear gain must be <= 1.0: $lin", lin in 0.0..1.0)
            assertTrue("Step $step dB must increase monotonically", db > prevDb)
            assertTrue("Step $step linear gain must increase monotonically", lin > prevLin)
            prevDb = db
            prevLin = lin
        }

        // Out-of-bounds steps clamp safely and never boost.
        assertEquals(-60f, ProDspSettings.fineVolumeStepToDb(-50), 0.0001f)
        assertEquals(0.0, KotlinFineVolumeEngine.stepToLinearGain(-50), 1e-9)
        assertEquals(0f, ProDspSettings.fineVolumeStepToDb(500), 0.0001f)
        assertEquals(1.0, KotlinFineVolumeEngine.stepToLinearGain(500), 1e-9)
    }

    @Test
    fun stepConversionsMatchExact0Point4DbResolution() {
        assertEquals(-60f, ProDspSettings.fineVolumeStepToDb(0), 0.001f)
        assertEquals(-39.6f, ProDspSettings.fineVolumeStepToDb(1), 0.001f)
        assertEquals(-20.0f, ProDspSettings.fineVolumeStepToDb(50), 0.001f)
        assertEquals(-6.0f, ProDspSettings.fineVolumeStepToDb(85), 0.001f)
        assertEquals(-0.4f, ProDspSettings.fineVolumeStepToDb(99), 0.001f)
        assertEquals(0f, ProDspSettings.fineVolumeStepToDb(100), 0.001f)
    }

    @Test
    fun fineVolumeEngineAppliesActualIemAttenuationToPcmAudio() {
        val sampleRate = 48_000
        val frames = 4096
        val engine = KotlinFineVolumeEngine()
        engine.configure(sampleRate)

        // When OFF, engine must be inactive and leave PCM bit-exact untouched.
        engine.updateSettings(fineVolumeEnabled = false, fineVolumeStep = 50)
        assertFalse(engine.isActive())
        val untouched = FloatArray(frames * 2) { idx ->
            sin(2.0 * PI * 1000.0 * (idx / 2) / sampleRate).toFloat() * 0.5f
        }
        val originalCopy = untouched.copyOf()
        engine.processInterleavedFloat(untouched, channels = 2)
        assertTrue(untouched.contentEquals(originalCopy))

        // When ON at step 85 (-6.0 dB), steady-state RMS must drop by ~6.0 dB (~0.5012x).
        engine.updateSettings(fineVolumeEnabled = true, fineVolumeStep = 85)
        engine.reset()
        assertTrue(engine.isActive())
        val attenuated = originalCopy.copyOf()
        engine.processInterleavedFloat(attenuated, channels = 2)
        val inRms = rmsOfSecondHalf(originalCopy)
        val outRms = rmsOfSecondHalf(attenuated)
        val expectedRatio = 10.0.pow(-6.0 / 20.0)
        assertEquals(expectedRatio, outRms / inRms, 0.01)

        // When ON at step 0 (Mute), output must be silence.
        engine.updateSettings(fineVolumeEnabled = true, fineVolumeStep = 0)
        engine.reset()
        val muted = originalCopy.copyOf()
        engine.processInterleavedFloat(muted, channels = 2)
        assertEquals(0.0, rmsOfSecondHalf(muted), 1e-6)
    }

    @Test
    fun fineVolumeAudioProcessorPassesBitExactWhenBitPerfectIsActive() {
        var bitPerfect = true
        val settings = ProDspController.VersionedSettings(
            version = 1L,
            settings = ProDspSettings(fineVolumeEnabled = true, fineVolumeStep = 50)
        )
        val processor = KotlinFineVolumeAudioProcessor(
            coordinator = null,
            proSettingsProvider = { settings },
            bypassProvider = { bitPerfect }
        )
        val format = AudioProcessor.AudioFormat(96_000, 2, C.ENCODING_PCM_FLOAT)
        assertEquals(format, processor.configure(format))
        processor.flush()

        val raw = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.LITTLE_ENDIAN).apply {
            putFloat(0.75f); putFloat(-0.5f)
            putFloat(0.25f); putFloat(-0.125f)
            putFloat(0.6f); putFloat(-0.4f)
            putFloat(0.1f); putFloat(-0.2f)
            flip()
        }
        val expected = ByteArray(raw.remaining())
        raw.duplicate().get(expected)

        processor.queueInput(raw)
        val out = processor.getOutput()
        val actual = ByteArray(out.remaining())
        out.get(actual)
        assertArrayEquals("Bit-Perfect USB must bypass Fine Volume bit-exactly", expected, actual)

        // Turn off Bit-Perfect -> attenuation (-20 dB at step 50) must apply.
        bitPerfect = false
        val raw2 = ByteBuffer.allocateDirect(1024 * 2 * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until 1024) {
            val s = sin(2.0 * PI * 1000.0 * i / 96_000.0).toFloat() * 0.5f
            raw2.putFloat(s)
            raw2.putFloat(s)
        }
        raw2.flip()
        processor.queueInput(raw2)
        val out2 = processor.getOutput().order(ByteOrder.LITTLE_ENDIAN)
        val outFloats = FloatArray(out2.remaining() / 4) { out2.float }
        val inRms = 0.5 / sqrt(2.0)
        val outRms = rmsOfSecondHalf(outFloats)
        assertTrue("Expected strong attenuation at step 50 (-20 dB), got ratio ${outRms / inRms}", outRms / inRms < 0.2)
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
