package com.shyntax.audio

import android.content.Context
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.test.core.app.ApplicationProvider
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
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
 * Unit tests for AUD-04 ([ShyntaxLimiterProcessor] Float32 + PCM16 support,
 * neutral bit-exact bypass while active in Media3's chain, mid-stream toggling,
 * non-finite sample safety, and edge buffers).
 */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ShyntaxLimiterProcessorTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("shyntax_dsp", Context.MODE_PRIVATE).edit().clear().commit()
        AudioAnalysisState.reset()
    }

    @After
    fun tearDown() {
        AudioAnalysisState.reset()
    }

    private fun setLimiterEnabled(enabled: Boolean) {
        context.getSharedPreferences("shyntax_dsp", Context.MODE_PRIVATE).edit()
            .putBoolean("limiter_enabled", enabled)
            .commit()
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

    private fun pcmFloatBitsBuffer(vararg rawBits: Int): ByteBuffer {
        val buf = ByteBuffer.allocate(rawBits.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        rawBits.forEach { buf.putInt(it) }
        buf.flip()
        return buf
    }

    private fun drainBytes(buffer: ByteBuffer): ByteArray {
        val out = ByteArray(buffer.remaining())
        buffer.get(out)
        return out
    }

    private fun readFloatsLe(bytes: ByteArray): FloatArray {
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        return FloatArray(bytes.size / 4) { buf.getFloat() }
    }

    private fun readShortsLe(bytes: ByteArray): ShortArray {
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        return ShortArray(bytes.size / 2) { buf.getShort() }
    }

    @Test
    fun configureAcceptsPcm16AndFloat32EvenWhenSwitchIsOffAndRejectsOthers() {
        setLimiterEnabled(false)
        val limiter = ShyntaxLimiterProcessor(context)

        val pcm16 = AudioProcessor.AudioFormat(48000, 2, C.ENCODING_PCM_16BIT)
        assertEquals(pcm16, limiter.configure(pcm16))
        assertTrue("Limiter must remain active for PCM16 when disabled for live toggle", limiter.isActive())

        val pcmFloat = AudioProcessor.AudioFormat(96000, 2, C.ENCODING_PCM_FLOAT)
        assertEquals(pcmFloat, limiter.configure(pcmFloat))
        assertTrue("Limiter must remain active for Float32 when disabled for live toggle", limiter.isActive())

        assertEquals(
            AudioProcessor.AudioFormat.NOT_SET,
            limiter.configure(AudioProcessor.AudioFormat(48000, 2, C.ENCODING_AC3))
        )
        assertFalse(limiter.isActive())

        assertEquals(
            AudioProcessor.AudioFormat.NOT_SET,
            limiter.configure(AudioProcessor.AudioFormat(48000, 2, C.ENCODING_PCM_24BIT))
        )
        assertFalse(limiter.isActive())

        assertEquals(
            AudioProcessor.AudioFormat.NOT_SET,
            limiter.configure(AudioProcessor.AudioFormat(48000, 2, C.ENCODING_PCM_32BIT))
        )
        assertFalse(limiter.isActive())

        assertEquals(
            AudioProcessor.AudioFormat.NOT_SET,
            limiter.configure(AudioProcessor.AudioFormat(0, 2, C.ENCODING_PCM_FLOAT))
        )
        assertFalse(limiter.isActive())

        assertEquals(
            AudioProcessor.AudioFormat.NOT_SET,
            limiter.configure(AudioProcessor.AudioFormat(48000, 0, C.ENCODING_PCM_16BIT))
        )
        assertFalse(limiter.isActive())
    }

    @Test
    fun bypassWhenDisabledIsBitExactForPcm16AndFloat32IncludingCustomNanPayload() {
        setLimiterEnabled(false)

        // PCM16 bit-exact bypass (including full-scale peaks above -1 dBFS).
        val pcm16Format = AudioProcessor.AudioFormat(48000, 2, C.ENCODING_PCM_16BIT)
        val limiter16 = ShyntaxLimiterProcessor(context)
        assertEquals(pcm16Format, limiter16.configure(pcm16Format))
        assertTrue(limiter16.isActive())
        limiter16.flush()

        val in16 = pcm16Buffer(Short.MAX_VALUE, Short.MIN_VALUE, 12345, -23456)
        val expected16 = in16.array().copyOf()
        limiter16.queueInput(in16)
        assertEquals(0, in16.remaining())
        assertArrayEquals(expected16, drainBytes(limiter16.getOutput()))

        // Float32 bit-exact bypass (including custom NaN payload, -0.0f, and >1.0f peaks).
        val floatFormat = AudioProcessor.AudioFormat(96000, 2, C.ENCODING_PCM_FLOAT)
        val limiterFloat = ShyntaxLimiterProcessor(context)
        assertEquals(floatFormat, limiterFloat.configure(floatFormat))
        assertTrue(limiterFloat.isActive())
        limiterFloat.flush()

        val customNanBits = 0x7FC12345
        val negZeroBits = (-0.0f).toRawBits()
        val inFloat = pcmFloatBitsBuffer(
            customNanBits,
            1.75f.toRawBits(),
            negZeroBits,
            Float.NEGATIVE_INFINITY.toRawBits()
        )
        val expectedFloat = inFloat.array().copyOf()
        limiterFloat.queueInput(inFloat)
        assertEquals(0, inFloat.remaining())
        assertArrayEquals(expectedFloat, drainBytes(limiterFloat.getOutput()))
    }

    @Test
    fun float32BelowThresholdIsUnchangedAndAboveThresholdIsLimitedLinkedChannel() {
        setLimiterEnabled(true)
        val format = AudioProcessor.AudioFormat(48000, 2, C.ENCODING_PCM_FLOAT)
        val limiter = ShyntaxLimiterProcessor(context)
        assertEquals(format, limiter.configure(format))
        limiter.flush()

        // 1) Below -1 dBFS threshold from full gain -> bit-exact unchanged.
        val quiet = pcmFloatBuffer(0.25f, -0.5f, 0.8f, -0.89f)
        val expectedQuiet = quiet.array().copyOf()
        limiter.queueInput(quiet)
        assertArrayEquals(expectedQuiet, drainBytes(limiter.getOutput()))

        // 2) Above threshold -> linked-channel attenuation brings peak to -1 dBFS (0.8912509f)
        //    and scales the companion channel by the exact same gain ratio.
        val loud = pcmFloatBuffer(2.0f, 0.5f, -1.5f, 0.3f)
        limiter.queueInput(loud)
        val out = readFloatsLe(drainBytes(limiter.getOutput()))

        val threshold = 0.8912509f
        // Frame 0: peak = 2.0 -> gain = threshold / 2.0
        assertEquals(threshold, out[0], 1e-5f)
        assertEquals(0.5f * (threshold / 2.0f), out[1], 1e-5f)
        assertTrue("Linked channels must preserve L/R ratio", abs((out[0] / out[1]) - 4.0f) < 1e-4f)
        // Frame 1: gain was already threshold/2.0 (0.4456) < threshold/1.5 (0.5942), so smooth release applies
        // and both channels remain safely below ceiling.
        assertTrue(abs(out[2]) <= threshold + 1e-6f)
        assertTrue(abs(out[3]) <= threshold + 1e-6f)
    }

    @Test
    fun float32NanAndInfinityAreSanitizedAndDoNotPoisonGain() {
        setLimiterEnabled(true)
        val format = AudioProcessor.AudioFormat(48000, 2, C.ENCODING_PCM_FLOAT)
        val limiter = ShyntaxLimiterProcessor(context)
        assertEquals(format, limiter.configure(format))
        limiter.flush()

        val threshold = 0.8912509f
        val toxic = pcmFloatBuffer(
            Float.NaN, 0.4f,
            Float.POSITIVE_INFINITY, -0.3f,
            Float.NEGATIVE_INFINITY, Float.NaN
        )
        limiter.queueInput(toxic)
        val out = readFloatsLe(drainBytes(limiter.getOutput()))

        for (sample in out) {
            assertTrue("Active limiter must never emit NaN or Infinity, got $sample", sample.isFinite())
            assertTrue("Active limiter output must stay within ceiling, got $sample", abs(sample) <= threshold + 1e-6f)
        }
        assertEquals(0f, out[0], 0f)
        assertEquals(0.4f, out[1], 1e-6f)
        assertEquals(threshold, out[2], 1e-6f)
        assertEquals(-0.3f, out[3], 1e-6f)
        assertEquals(-threshold, out[4], 1e-6f)
        assertEquals(0f, out[5], 0f)

        // Following finite buffer below threshold must pass through unchanged (gain was not poisoned).
        val clean = pcmFloatBuffer(0.5f, -0.5f)
        val expectedClean = clean.array().copyOf()
        limiter.queueInput(clean)
        assertArrayEquals(expectedClean, drainBytes(limiter.getOutput()))
    }

    @Test
    fun midStreamToggleTakesEffectWithoutReconfigureAndReturnsToBitExactBypass() {
        setLimiterEnabled(false)
        val format = AudioProcessor.AudioFormat(48000, 2, C.ENCODING_PCM_FLOAT)
        val limiter = ShyntaxLimiterProcessor(context)
        assertEquals(format, limiter.configure(format))
        assertTrue(limiter.isActive())
        limiter.flush()

        // Buffer 1: limiter OFF -> hot peak passes through bit-exact.
        val buf1 = pcmFloatBuffer(1.5f, -1.5f)
        val expected1 = buf1.array().copyOf()
        limiter.queueInput(buf1)
        assertArrayEquals(expected1, drainBytes(limiter.getOutput()))

        // Toggle ON mid-stream (no configure() call!).
        setLimiterEnabled(true)
        val buf2 = pcmFloatBuffer(1.5f, -1.5f)
        limiter.queueInput(buf2)
        val out2 = readFloatsLe(drainBytes(limiter.getOutput()))
        assertEquals(0.8912509f, out2[0], 1e-5f)
        assertEquals(-0.8912509f, out2[1], 1e-5f)

        // Toggle OFF mid-stream (no configure() call!) -> immediately bit-exact again.
        setLimiterEnabled(false)
        val buf3 = pcmFloatBuffer(1.5f, -1.5f)
        val expected3 = buf3.array().copyOf()
        limiter.queueInput(buf3)
        assertArrayEquals(expected3, drainBytes(limiter.getOutput()))

        // Toggle ON again -> gain must have been reset during bypass so quiet sample is untouched.
        setLimiterEnabled(true)
        val buf4 = pcmFloatBuffer(0.5f, -0.5f)
        val expected4 = buf4.array().copyOf()
        limiter.queueInput(buf4)
        assertArrayEquals(expected4, drainBytes(limiter.getOutput()))
    }

    @Test
    fun midStreamToggleWorksForPcm16WithoutReconfigure() {
        setLimiterEnabled(false)
        val format = AudioProcessor.AudioFormat(48000, 2, C.ENCODING_PCM_16BIT)
        val limiter = ShyntaxLimiterProcessor(context)
        assertEquals(format, limiter.configure(format))
        limiter.flush()

        val buf1 = pcm16Buffer(Short.MAX_VALUE, Short.MIN_VALUE)
        val expected1 = buf1.array().copyOf()
        limiter.queueInput(buf1)
        assertArrayEquals(expected1, drainBytes(limiter.getOutput()))

        setLimiterEnabled(true)
        limiter.queueInput(pcm16Buffer(Short.MAX_VALUE, Short.MIN_VALUE))
        val out2 = readShortsLe(drainBytes(limiter.getOutput()))
        assertTrue("Positive peak should be attenuated <= 29205, was ${out2[0]}", out2[0] in 29100..29205)
        assertTrue("Negative peak should be attenuated >= -29205, was ${out2[1]}", out2[1] in -29205..-29100)

        setLimiterEnabled(false)
        val buf3 = pcm16Buffer(Short.MAX_VALUE, Short.MIN_VALUE)
        val expected3 = buf3.array().copyOf()
        limiter.queueInput(buf3)
        assertArrayEquals(expected3, drainBytes(limiter.getOutput()))
    }

    @Test
    fun handlesEmptyBufferNonZeroPositionSliceAndTrailingIncompleteSampleBytes() {
        setLimiterEnabled(true)

        // Float32: empty buffer, non-zero position slice, and 3 trailing non-sample bytes.
        val floatFormat = AudioProcessor.AudioFormat(48000, 2, C.ENCODING_PCM_FLOAT)
        val limiterFloat = ShyntaxLimiterProcessor(context)
        limiterFloat.configure(floatFormat)
        limiterFloat.flush()

        limiterFloat.queueInput(ByteBuffer.allocate(0))
        assertEquals(0, limiterFloat.getOutput().remaining())

        // Layout: [4 leading junk bytes][1.5f][0.5f][3 trailing bytes: 0x11, 0x22, 0x33][2 suffix bytes]
        val rawFloat = ByteBuffer.allocate(4 + 8 + 3 + 2).order(ByteOrder.LITTLE_ENDIAN)
        rawFloat.putFloat(99.0f) // before slice position -> must be ignored
        rawFloat.putFloat(1.5f)
        rawFloat.putFloat(0.5f)
        rawFloat.put(0x11.toByte())
        rawFloat.put(0x22.toByte())
        rawFloat.put(0x33.toByte())
        rawFloat.put(0x44.toByte()) // after slice limit -> must be ignored
        rawFloat.put(0x55.toByte())
        rawFloat.position(4)
        rawFloat.limit(4 + 8 + 3)

        limiterFloat.queueInput(rawFloat)
        assertEquals(4 + 8 + 3, rawFloat.position())
        val outFloatBytes = drainBytes(limiterFloat.getOutput())
        assertEquals(11, outFloatBytes.size)
        val outFloats = readFloatsLe(outFloatBytes.copyOfRange(0, 8))
        assertEquals(0.8912509f, outFloats[0], 1e-5f)
        assertEquals(0.5f * (0.8912509f / 1.5f), outFloats[1], 1e-5f)
        assertEquals(0x11.toByte(), outFloatBytes[8])
        assertEquals(0x22.toByte(), outFloatBytes[9])
        assertEquals(0x33.toByte(), outFloatBytes[10])

        // PCM16: non-zero position slice + 1 trailing byte preserved verbatim.
        val pcm16Format = AudioProcessor.AudioFormat(48000, 2, C.ENCODING_PCM_16BIT)
        val limiter16 = ShyntaxLimiterProcessor(context)
        limiter16.configure(pcm16Format)
        limiter16.flush()

        val raw16 = ByteBuffer.allocate(2 + 4 + 1).order(ByteOrder.LITTLE_ENDIAN)
        raw16.putShort(Short.MAX_VALUE) // before position -> must not trigger gain reduction
        raw16.putShort(8192)
        raw16.putShort(-8192)
        raw16.put(0x7A.toByte()) // trailing incomplete sample byte
        raw16.position(2)
        raw16.limit(7)

        limiter16.queueInput(raw16)
        assertEquals(7, raw16.position())
        val out16Bytes = drainBytes(limiter16.getOutput())
        assertEquals(5, out16Bytes.size)
        val outShorts = readShortsLe(out16Bytes.copyOfRange(0, 4))
        assertEquals(8192.toShort(), outShorts[0])
        assertEquals((-8192).toShort(), outShorts[1])
        assertEquals(0x7A.toByte(), out16Bytes[4])
    }

    @Test
    fun analyzerDownstreamOfLimiterMeasuresPostLimiterFloat32Output() {
        setLimiterEnabled(true)
        val format = AudioProcessor.AudioFormat(96000, 2, C.ENCODING_PCM_FLOAT)
        val limiter = ShyntaxLimiterProcessor(context)
        val analyzer = ShyntaxAnalyzerProcessor()

        assertEquals(format, limiter.configure(format))
        assertEquals(format, analyzer.configure(format))
        limiter.flush()
        analyzer.flush()

        limiter.queueInput(pcmFloatBuffer(1.5f, -1.5f, 1.5f, -1.5f))
        val limited = limiter.getOutput()
        analyzer.queueInput(limited)
        analyzer.getOutput()

        // -1 dBFS peak and 0 clipping samples because limiter precedes analyzer in the chain.
        assertEquals(-1.0f, AudioAnalysisState.peakDb, 0.05f)
        assertEquals(0L, AudioAnalysisState.clippingSamples)
    }
}
