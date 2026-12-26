package com.shyntax.audio

import android.content.Context
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.test.core.app.ApplicationProvider
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Unit tests for Stage 1 analyzer separation ([ShyntaxAnalyzerProcessor] and
 * [AudioAnalysisState]) and neutral bypass behaviour of [ShyntaxResamplerProcessor]
 * and [ShyntaxLimiterProcessor]. Runs without an Android device.
 */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ShyntaxAnalyzerProcessorTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("shyntax_output", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("shyntax_dsp", Context.MODE_PRIVATE).edit().clear().commit()
        AudioAnalysisState.reset()
    }

    @After
    fun tearDown() {
        AudioAnalysisState.reset()
    }

    private fun pcm16Buffer(vararg samples: Short): ByteBuffer {
        val buf = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        samples.forEach { buf.putShort(it) }
        buf.flip()
        return buf
    }

    private fun pcmFloatBuffer(vararg samples: Float): ByteBuffer {
        val buf = ByteBuffer.allocate(samples.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        samples.forEach { buf.putFloat(it) }
        buf.flip()
        return buf
    }

    private fun pcm24Buffer(vararg samples: Int): ByteBuffer {
        val buf = ByteBuffer.allocate(samples.size * 3).order(ByteOrder.LITTLE_ENDIAN)
        samples.forEach { value ->
            buf.put((value and 0xFF).toByte())
            buf.put(((value shr 8) and 0xFF).toByte())
            buf.put(((value shr 16) and 0xFF).toByte())
        }
        buf.flip()
        return buf
    }

    private fun pcm32Buffer(vararg samples: Int): ByteBuffer {
        val buf = ByteBuffer.allocate(samples.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        samples.forEach { buf.putInt(it) }
        buf.flip()
        return buf
    }

    private fun drainBytes(buffer: ByteBuffer): ByteArray {
        val out = ByteArray(buffer.remaining())
        buffer.get(out)
        return out
    }

    @Test
    fun analyzerUpdatesPeakAndRmsWhenResamplerAndLimiterAreBypassed() {
        context.getSharedPreferences("shyntax_output", Context.MODE_PRIVATE).edit()
            .putString("resampler_mode", "Nonaktif")
            .commit()
        context.getSharedPreferences("shyntax_dsp", Context.MODE_PRIVATE).edit()
            .putBoolean("limiter_enabled", false)
            .commit()

        val format = AudioProcessor.AudioFormat(48000, 2, C.ENCODING_PCM_16BIT)
        val resampler = ShyntaxResamplerProcessor(context)
        val limiter = ShyntaxLimiterProcessor(context)
        val analyzer = ShyntaxAnalyzerProcessor()

        assertEquals(AudioProcessor.AudioFormat.NOT_SET, resampler.configure(format))
        assertFalse(resampler.isActive())
        // AUD-04: the limiter now stays in the chain while switched off so a
        // mid-track toggle takes effect; its bypass must be bit-exact instead.
        assertEquals(format, limiter.configure(format))
        assertTrue(limiter.isActive())
        limiter.flush()

        val analyzerOut = analyzer.configure(format)
        assertEquals(format, analyzerOut)
        assertTrue(analyzer.isActive())
        analyzer.flush()

        // Half-scale square wave: amplitude = 16384 / 32768 = 0.5 -> -6.0206 dBFS.
        val input = pcm16Buffer(16384, -16384, 16384, -16384)
        val expectedBytes = input.array().copyOf()

        limiter.queueInput(input)
        analyzer.queueInput(limiter.getOutput())
        assertEquals(0, input.remaining())
        val outputBytes = drainBytes(analyzer.getOutput())

        assertArrayEquals("Analyzer must pass PCM16 bytes through unchanged", expectedBytes, outputBytes)
        assertEquals(-6.02f, AudioAnalysisState.peakDb, 0.05f)
        assertEquals(-6.02f, AudioAnalysisState.rmsDb, 0.05f)
        assertEquals(0L, AudioAnalysisState.clippingSamples)
    }

    @Test
    fun resamplerAutoModeStaysBypassedWhileAnalyzerStillMeasures() {
        context.getSharedPreferences("shyntax_output", Context.MODE_PRIVATE).edit()
            .putString("resampler_mode", "Otomatis")
            .putInt("resampler_rate", 96000)
            .commit()

        val format = AudioProcessor.AudioFormat(44100, 2, C.ENCODING_PCM_16BIT)
        val resampler = ShyntaxResamplerProcessor(context)
        val analyzer = ShyntaxAnalyzerProcessor()

        assertEquals(AudioProcessor.AudioFormat.NOT_SET, resampler.configure(format))
        assertFalse(resampler.isActive())

        assertEquals(format, analyzer.configure(format))
        analyzer.flush()

        val input = pcm16Buffer(8192, -8192) // 0.25 -> -12.0412 dBFS
        analyzer.queueInput(input)
        analyzer.getOutput()

        assertEquals(-12.04f, AudioAnalysisState.peakDb, 0.05f)
        assertEquals(-12.04f, AudioAnalysisState.rmsDb, 0.05f)
        assertEquals(0L, AudioAnalysisState.clippingSamples)
    }

    @Test
    fun pcm16SilenceClippingAndResetAreAccurate() {
        val format = AudioProcessor.AudioFormat(48000, 2, C.ENCODING_PCM_16BIT)
        val analyzer = ShyntaxAnalyzerProcessor()
        analyzer.configure(format)
        analyzer.flush()

        analyzer.queueInput(pcm16Buffer(0, 0, 0, 0))
        analyzer.getOutput()
        assertEquals(-120f, AudioAnalysisState.peakDb, 0.01f)
        assertEquals(-120f, AudioAnalysisState.rmsDb, 0.01f)
        assertEquals(0L, AudioAnalysisState.clippingSamples)

        analyzer.queueInput(pcm16Buffer(Short.MAX_VALUE, Short.MIN_VALUE, 0, 0))
        analyzer.getOutput()
        assertEquals(0f, AudioAnalysisState.peakDb, 0.02f)
        assertEquals(-3.01f, AudioAnalysisState.rmsDb, 0.05f)
        assertEquals(2L, AudioAnalysisState.clippingSamples)

        analyzer.queueInput(pcm16Buffer(Short.MAX_VALUE, 0))
        analyzer.getOutput()
        assertEquals(3L, AudioAnalysisState.clippingSamples)

        AudioAnalysisState.reset()
        assertEquals(-120f, AudioAnalysisState.peakDb, 0.01f)
        assertEquals(-120f, AudioAnalysisState.rmsDb, 0.01f)
        assertEquals(0L, AudioAnalysisState.clippingSamples)
    }

    @Test
    fun pcmFloat32PathIsMeasuredAndPassedThroughUnchanged() {
        context.getSharedPreferences("shyntax_output", Context.MODE_PRIVATE).edit()
            .putString("resampler_mode", "Manual")
            .putInt("resampler_rate", 48000)
            .commit()

        val format = AudioProcessor.AudioFormat(96000, 2, C.ENCODING_PCM_FLOAT)
        val resampler = ShyntaxResamplerProcessor(context)
        val analyzer = ShyntaxAnalyzerProcessor()

        // Resampler intentionally leaves non-PCM16 untouched; analyzer must still handle Float32.
        assertEquals(AudioProcessor.AudioFormat.NOT_SET, resampler.configure(format))
        assertFalse(resampler.isActive())
        assertEquals(format, analyzer.configure(format))
        assertTrue(analyzer.isActive())
        analyzer.flush()

        val input = pcmFloatBuffer(0.5f, -0.5f, 0.0f, 1.0f)
        val expectedBytes = input.array().copyOf()
        analyzer.queueInput(input)
        val outputBytes = drainBytes(analyzer.getOutput())

        assertArrayEquals("Analyzer must pass Float32 bytes through unchanged", expectedBytes, outputBytes)
        // Peak = 1.0 (0 dBFS), RMS = sqrt((0.25 + 0.25 + 0 + 1.0) / 4) = sqrt(0.375) -> -4.2597 dBFS.
        assertEquals(0f, AudioAnalysisState.peakDb, 0.02f)
        assertEquals(-4.26f, AudioAnalysisState.rmsDb, 0.05f)
        assertEquals(1L, AudioAnalysisState.clippingSamples)
    }

    @Test
    fun pcmFloat32NonFiniteSamplesDoNotPoisonMetrics() {
        val format = AudioProcessor.AudioFormat(48000, 2, C.ENCODING_PCM_FLOAT)
        val analyzer = ShyntaxAnalyzerProcessor()
        analyzer.configure(format)
        analyzer.flush()

        val input = pcmFloatBuffer(Float.NaN, 0.25f, Float.POSITIVE_INFINITY, -0.25f)
        val expectedBytes = input.array().copyOf()
        analyzer.queueInput(input)
        val outputBytes = drainBytes(analyzer.getOutput())

        assertArrayEquals(expectedBytes, outputBytes)
        assertTrue(AudioAnalysisState.peakDb.isFinite())
        assertTrue(AudioAnalysisState.rmsDb.isFinite())
        assertEquals(-12.04f, AudioAnalysisState.peakDb, 0.05f)
        assertEquals(-12.04f, AudioAnalysisState.rmsDb, 0.05f)
        assertEquals(1L, AudioAnalysisState.clippingSamples)
    }

    @Test
    fun pcm24Bit32BitAnd8BitAreMeasuredAndPassedThroughUnchanged() {
        // 24-bit LE packed: +0.5 (0x400000) and -1.0 (-8388608 = 0x800000).
        val fmt24 = AudioProcessor.AudioFormat(96000, 2, C.ENCODING_PCM_24BIT)
        val analyzer24 = ShyntaxAnalyzerProcessor()
        assertEquals(fmt24, analyzer24.configure(fmt24))
        analyzer24.flush()
        val in24 = pcm24Buffer(0x400000, -8388608)
        val expected24 = in24.array().copyOf()
        analyzer24.queueInput(in24)
        assertArrayEquals(expected24, drainBytes(analyzer24.getOutput()))
        assertEquals(0f, AudioAnalysisState.peakDb, 0.02f)
        assertEquals(1L, AudioAnalysisState.clippingSamples)

        // 32-bit LE: +0.5 and -0.5.
        AudioAnalysisState.reset()
        val fmt32 = AudioProcessor.AudioFormat(192000, 2, C.ENCODING_PCM_32BIT)
        val analyzer32 = ShyntaxAnalyzerProcessor()
        assertEquals(fmt32, analyzer32.configure(fmt32))
        analyzer32.flush()
        val in32 = pcm32Buffer(1 shl 30, -(1 shl 30))
        val expected32 = in32.array().copyOf()
        analyzer32.queueInput(in32)
        assertArrayEquals(expected32, drainBytes(analyzer32.getOutput()))
        assertEquals(-6.02f, AudioAnalysisState.peakDb, 0.05f)
        assertEquals(-6.02f, AudioAnalysisState.rmsDb, 0.05f)
        assertEquals(0L, AudioAnalysisState.clippingSamples)

        // 8-bit unsigned: 128 (0.0), 192 (+0.5), 0 (-1.0), 128 (0.0).
        AudioAnalysisState.reset()
        val fmt8 = AudioProcessor.AudioFormat(44100, 2, C.ENCODING_PCM_8BIT)
        val analyzer8 = ShyntaxAnalyzerProcessor()
        assertEquals(fmt8, analyzer8.configure(fmt8))
        analyzer8.flush()
        val in8 = ByteBuffer.wrap(byteArrayOf(128.toByte(), 192.toByte(), 0.toByte(), 128.toByte()))
        val expected8 = in8.array().copyOf()
        analyzer8.queueInput(in8)
        assertArrayEquals(expected8, drainBytes(analyzer8.getOutput()))
        assertEquals(0f, AudioAnalysisState.peakDb, 0.02f)
        assertEquals(1L, AudioAnalysisState.clippingSamples)
    }

    @Test
    fun encodedPassthroughAndInvalidFormatsReturnNotSet() {
        val analyzer = ShyntaxAnalyzerProcessor()
        assertEquals(
            AudioProcessor.AudioFormat.NOT_SET,
            analyzer.configure(AudioProcessor.AudioFormat(48000, 2, C.ENCODING_AC3))
        )
        assertFalse(analyzer.isActive())

        assertEquals(
            AudioProcessor.AudioFormat.NOT_SET,
            analyzer.configure(AudioProcessor.AudioFormat(48000, 2, C.ENCODING_INVALID))
        )
        assertFalse(analyzer.isActive())

        assertEquals(
            AudioProcessor.AudioFormat.NOT_SET,
            analyzer.configure(AudioProcessor.AudioFormat(0, 2, C.ENCODING_PCM_16BIT))
        )
        assertFalse(analyzer.isActive())

        assertEquals(
            AudioProcessor.AudioFormat.NOT_SET,
            analyzer.configure(AudioProcessor.AudioFormat(48000, 0, C.ENCODING_PCM_16BIT))
        )
        assertFalse(analyzer.isActive())
    }

    @Test
    fun nonZeroPositionSliceAndEmptyBufferAreHandledSafely() {
        val format = AudioProcessor.AudioFormat(48000, 2, C.ENCODING_PCM_16BIT)
        val analyzer = ShyntaxAnalyzerProcessor()
        analyzer.configure(format)
        analyzer.flush()

        // Empty buffer must be a safe no-op.
        analyzer.queueInput(ByteBuffer.allocate(0))
        assertEquals(-120f, AudioAnalysisState.peakDb, 0.01f)

        // Buffer with leading clipped samples outside [position, limit) must not be analyzed.
        val raw = pcm16Buffer(Short.MAX_VALUE, Short.MAX_VALUE, 16384, -16384, Short.MAX_VALUE)
        raw.position(4)
        raw.limit(8)
        analyzer.queueInput(raw)
        assertEquals(8, raw.position())
        val output = drainBytes(analyzer.getOutput())

        assertEquals(4, output.size)
        assertEquals(-6.02f, AudioAnalysisState.peakDb, 0.05f)
        assertEquals(0L, AudioAnalysisState.clippingSamples)
    }

    @Test
    fun manualResamplerNoLongerMutatesAudioAnalysisStateDirectly() {
        context.getSharedPreferences("shyntax_output", Context.MODE_PRIVATE).edit()
            .putString("resampler_mode", "Manual")
            .putInt("resampler_rate", 48000)
            .putString("resampler_quality", "Cepat")
            .commit()

        val inputFormat = AudioProcessor.AudioFormat(44100, 2, C.ENCODING_PCM_16BIT)
        val resampler = ShyntaxResamplerProcessor(context)
        val resamplerOutFormat = resampler.configure(inputFormat)
        assertEquals(AudioProcessor.AudioFormat(48000, 2, C.ENCODING_PCM_16BIT), resamplerOutFormat)
        assertTrue(resampler.isActive())
        resampler.flush()

        val analyzer = ShyntaxAnalyzerProcessor()
        assertEquals(resamplerOutFormat, analyzer.configure(resamplerOutFormat))
        analyzer.flush()

        val input = pcm16Buffer(16384, -16384, 16384, -16384, 16384, -16384, 16384, -16384)
        resampler.queueInput(input)
        val resampled = resampler.getOutput()
        assertTrue("Resampler should emit PCM16 frames", resampled.remaining() > 0)

        // Resampler alone must no longer touch AudioAnalysisState.
        assertEquals(-120f, AudioAnalysisState.peakDb, 0.01f)
        assertEquals(-120f, AudioAnalysisState.rmsDb, 0.01f)

        // Downstream analyzer measures the resampled buffer.
        analyzer.queueInput(resampled)
        analyzer.getOutput()
        assertEquals(-6.02f, AudioAnalysisState.peakDb, 0.1f)
        assertEquals(-6.02f, AudioAnalysisState.rmsDb, 0.1f)
    }

    @Test
    fun analyzerFeedsVisualizerRingBufferWithMonoMixdown() {
        PcmVisualizerFeed.reset()
        val format = AudioProcessor.AudioFormat(44100, 2, C.ENCODING_PCM_16BIT)
        val analyzer = ShyntaxAnalyzerProcessor()
        assertEquals(format, analyzer.configure(format))
        analyzer.flush()
        // Stereo frames: (0.5,-0.5) -> 0.0, (0.5,0.5) -> 0.5
        analyzer.queueInput(pcm16Buffer(16384, -16384, 16384, 16384))
        analyzer.getOutput()
        assertEquals(2L, PcmVisualizerFeed.totalWritten())
        val out = FloatArray(2)
        PcmVisualizerFeed.snapshotInto(out)
        assertEquals(0f, out[0], 0.001f)
        assertEquals(0.5f, out[1], 0.001f)
        PcmVisualizerFeed.reset()
    }
}
