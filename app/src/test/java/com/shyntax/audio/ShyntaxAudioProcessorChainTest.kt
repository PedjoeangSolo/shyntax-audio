package com.shyntax.audio

import android.content.Context
import androidx.media3.common.C
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.audio.AudioProcessingPipeline
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.SonicAudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.SilenceSkippingAudioProcessor
import androidx.test.core.app.ApplicationProvider
import com.google.common.collect.ImmutableList
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [ShyntaxAudioProcessorChain] and its [Pcm16OnlyAudioProcessor] guard: the chain must be safe
 * to run on Media3's float output path (high-res sources) without Sonic/SilenceSkipping throwing,
 * while PCM16 keeps the exact `DefaultAudioProcessorChain` behaviour.
 */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ShyntaxAudioProcessorChainTest {

    private lateinit var context: Context

    private val pcm16 = AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT)
    private val float32 = AudioProcessor.AudioFormat(96_000, 2, C.ENCODING_PCM_FLOAT)

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("shyntax_dsp", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("shyntax_output", Context.MODE_PRIVATE).edit().clear().commit()
    }

    // ---------------------------------------------------------------------
    // Pcm16OnlyAudioProcessor
    // ---------------------------------------------------------------------

    @Test
    fun guardForwardsEveryCallToDelegateForPcm16() {
        val fake = RecordingAudioProcessor()
        val guard = Pcm16OnlyAudioProcessor(fake)

        val output = guard.configure(pcm16)
        assertEquals(pcm16, output)
        assertEquals(listOf(pcm16), fake.configuredFormats)
        assertTrue(guard.isActive())

        guard.flush()
        assertEquals(1, fake.flushCount)

        guard.queueInput(directBuffer(byteArrayOf(1, 2, 3, 4)))
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), drain(guard.getOutput()))
        assertEquals(1, fake.queuedInputCount)

        guard.queueEndOfStream()
        assertTrue(fake.endOfStreamQueued)
        assertTrue(guard.isEnded())
        assertEquals(0, fake.resetCount)
    }

    @Test
    fun guardSkipsFloat32ResetsDelegateAndRecoversForPcm16() {
        val fake = RecordingAudioProcessor()
        val guard = Pcm16OnlyAudioProcessor(fake)
        guard.configure(pcm16)
        guard.flush()

        val floatOutput = guard.configure(float32)
        assertEquals(AudioProcessor.AudioFormat.NOT_SET, floatOutput)
        assertFalse(guard.isActive())
        // The delegate is never shown the Float32 format it cannot handle.
        assertEquals(listOf(pcm16), fake.configuredFormats)

        guard.flush()
        assertEquals("PCM16 state must not leak into the float stream", 1, fake.resetCount)
        assertFalse(guard.isActive())
        assertEquals(0, guard.getOutput().remaining())
        guard.queueEndOfStream()
        assertTrue(guard.isEnded())

        // Back to PCM16: the delegate works again.
        assertEquals(pcm16, guard.configure(pcm16))
        assertTrue(guard.isActive())
        guard.flush()
        guard.queueInput(directBuffer(byteArrayOf(9, 8)))
        assertArrayEquals(byteArrayOf(9, 8), drain(guard.getOutput()))
        assertEquals(1, fake.resetCount)
    }

    @Test
    fun guardKeepsServingDrainingPcm16StreamUntilFlushAppliesFloat() {
        val fake = RecordingAudioProcessor()
        val guard = Pcm16OnlyAudioProcessor(fake)
        guard.configure(pcm16)
        guard.flush()

        // Media3 configures the next track before the old pipeline finishes draining.
        guard.configure(float32)
        guard.queueInput(directBuffer(byteArrayOf(5, 6)))
        assertArrayEquals(byteArrayOf(5, 6), drain(guard.getOutput()))
        assertEquals(0, fake.resetCount)

        guard.flush()
        assertEquals(1, fake.resetCount)
    }

    @Test
    fun guardLetsRealSonicAndSilenceSkippingSitInAFloatStream() {
        // Upstream processors reject Float32 outright, which is why Media3 drops the chain.
        assertThrows(AudioProcessor.UnhandledAudioFormatException::class.java) {
            SonicAudioProcessor().configure(float32)
        }
        assertThrows(AudioProcessor.UnhandledAudioFormatException::class.java) {
            SilenceSkippingAudioProcessor().configure(float32)
        }

        val sonicGuard = Pcm16OnlyAudioProcessor(SonicAudioProcessor())
        val silenceGuard = Pcm16OnlyAudioProcessor(SilenceSkippingAudioProcessor())
        assertEquals(AudioProcessor.AudioFormat.NOT_SET, sonicGuard.configure(float32))
        assertEquals(AudioProcessor.AudioFormat.NOT_SET, silenceGuard.configure(float32))
        sonicGuard.flush()
        silenceGuard.flush()
        assertFalse(sonicGuard.isActive())
        assertFalse(silenceGuard.isActive())
    }

    // ---------------------------------------------------------------------
    // ShyntaxAudioProcessorChain
    // ---------------------------------------------------------------------

    @Test
    fun chainKeepsAppProcessorOrderThenGuardedSilenceSkippingThenSonic() {
        val first = RecordingAudioProcessor()
        val second = RecordingAudioProcessor()
        val third = RecordingAudioProcessor()
        val chain = ShyntaxAudioProcessorChain(listOf(first, second, third))

        val processors = chain.getAudioProcessors()
        assertEquals(5, processors.size)
        assertSame(first, processors[0])
        assertSame(second, processors[1])
        assertSame(third, processors[2])
        assertTrue(processors[3] is Pcm16OnlyAudioProcessor)
        assertTrue(processors[4] is Pcm16OnlyAudioProcessor)
        // Media3 reads the array once; it must stay the same instance.
        assertSame(processors, chain.getAudioProcessors())

        // Prove index 3 is SilenceSkipping and index 4 is Sonic (not swapped).
        chain.applySkipSilenceEnabled(true)
        processors[3].configure(pcm16)
        processors[4].configure(pcm16)
        assertTrue("Processor at index 3 must be the silence-skipping guard", processors[3].isActive())
        assertFalse("Sonic at index 4 must stay inactive at 1x speed/pitch", processors[4].isActive())

        chain.applySkipSilenceEnabled(false)
        chain.applyPlaybackParameters(PlaybackParameters(1.5f, 1f))
        assertFalse(processors[3].isActive())
        assertTrue("Processor at index 4 must be the Sonic guard", processors[4].isActive())
    }

    @Test
    fun mediaDurationIsIdentityUnlessSonicIsActiveOnPcm16() {
        val silence = SilenceSkippingAudioProcessor()
        val sonic = SonicAudioProcessor()
        val chain = ShyntaxAudioProcessorChain(emptyList(), silence, sonic)
        val sonicGuard = chain.getAudioProcessors()[1]

        assertEquals(12_345L, chain.getMediaDuration(12_345L))

        val applied = chain.applyPlaybackParameters(PlaybackParameters(2f, 1f))
        assertEquals(2f, applied.speed, 0f)

        // Float32: Sonic sits out, so durations are not rescaled even with speed 2x requested.
        sonicGuard.configure(float32)
        sonicGuard.flush()
        assertEquals(12_345L, chain.getMediaDuration(12_345L))
        assertEquals(1_000L, sonicGuard.getDurationAfterProcessorApplied(1_000L))

        // PCM16 with speed 2x: Sonic is active and maps playout to media time like upstream.
        sonicGuard.configure(pcm16)
        sonicGuard.flush()
        assertTrue(sonicGuard.isActive())
        assertEquals(2_000L, chain.getMediaDuration(1_000L))
        assertEquals(500L, sonicGuard.getDurationAfterProcessorApplied(1_000L))
    }

    @Test
    fun skipSilenceIsForwardedToSilenceSkippingProcessor() {
        val silence = SilenceSkippingAudioProcessor()
        val chain = ShyntaxAudioProcessorChain(emptyList(), silence, SonicAudioProcessor())
        val silenceGuard = chain.getAudioProcessors()[0]

        assertTrue(chain.applySkipSilenceEnabled(true))
        silenceGuard.configure(pcm16)
        assertTrue(silenceGuard.isActive())

        assertFalse(chain.applySkipSilenceEnabled(false))
        assertFalse(silenceGuard.isActive())
        assertEquals(0L, chain.getSkippedOutputFrameCount())
    }

    @Test
    fun bypassFloat32ThroughFullAppChainIsBitExactIncludingCustomNanAndNegZero() {
        // Turn limiter pref ON and manual resampler ON to prove Bypass mode actually overrides both.
        context.getSharedPreferences(AudioEffectSettingsStore.DSP_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(AudioEffectSettingsStore.KEY_LIMITER_ENABLED, true)
            .commit()
        val coordinator = newCoordinator(
            mode = DspProcessingMode.BYPASS,
            limiterEnabled = true,
            resamplerSettings = ResamplerSettings(mode = ResamplerMode.MANUAL, targetRate = 48_000)
        )
        var analyzedPeak = -1f
        val resampler = ShyntaxResamplerProcessor(context, coordinator)
        val parametricDsp = ShyntaxParametricDspProcessor(coordinator)
        val limiter = ShyntaxLimiterProcessor(context) { coordinator.shouldRunLegacyLimiter() }
        val fineVolume = KotlinFineVolumeAudioProcessor(coordinator)
        val analyzer = ShyntaxAnalyzerProcessor { peak, _, _ -> analyzedPeak = peak }
        val chain = ShyntaxAudioProcessorChain(listOf(resampler, parametricDsp, limiter, fineVolume, analyzer))

        val customNanBits = 0x7FC12345
        val rawSamples = intArrayOf(
            0.5f.toRawBits(),
            (-0.25f).toRawBits(),
            (-0.0f).toRawBits(),
            customNanBits,
            1.5f.toRawBits(),
            Float.POSITIVE_INFINITY.toRawBits(),
            (-1.0f).toRawBits(),
            0.125f.toRawBits()
        )
        val inputBytes = ByteBuffer.allocate(rawSamples.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        rawSamples.forEach { inputBytes.putInt(it) }
        val expected = inputBytes.array().copyOf()

        lateinit var activeStatus: DspRuntimeStatus
        val output = runThroughRealPipeline(chain, float32, expected) {
            activeStatus = coordinator.currentStatus()
        }

        assertArrayEquals("Bypass Float32 must pass bit-exact (custom NaN and -0.0 included)", expected, output)
        assertEquals(1.5f, analyzedPeak, 0f)
        assertTrue("Pure-Kotlin DSP stage must report configured Float32 stream", activeStatus.streamConfigured)
        assertEquals(96_000, activeStatus.sampleRate)
        assertEquals(C.ENCODING_PCM_FLOAT, activeStatus.pcmEncoding)
        assertTrue("Resampler stage must report configured stream", activeStatus.resampler.configured)
        assertEquals(ActiveResamplerEngine.NONE, activeStatus.resampler.activeEngine)
    }

    @Test
    fun legacyFloat32ThroughFullAppChainSkipsResamplerAndRunsKotlinLimiter() {
        context.getSharedPreferences(AudioEffectSettingsStore.DSP_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(AudioEffectSettingsStore.KEY_LIMITER_ENABLED, true)
            .commit()
        val coordinator = newCoordinator(
            mode = DspProcessingMode.LEGACY,
            limiterEnabled = true,
            resamplerSettings = ResamplerSettings(mode = ResamplerMode.MANUAL, targetRate = 48_000)
        )
        var analyzedPeak = -1f
        val resampler = ShyntaxResamplerProcessor(context, coordinator)
        val parametricDsp = ShyntaxParametricDspProcessor(coordinator)
        val limiter = ShyntaxLimiterProcessor(context) { coordinator.shouldRunLegacyLimiter() }
        val fineVolume = KotlinFineVolumeAudioProcessor(coordinator)
        val analyzer = ShyntaxAnalyzerProcessor { peak, _, _ -> analyzedPeak = peak }
        val chain = ShyntaxAudioProcessorChain(listOf(resampler, parametricDsp, limiter, fineVolume, analyzer))

        val inputBytes = ByteBuffer.allocate(4 * 4).order(ByteOrder.LITTLE_ENDIAN)
            .putFloat(1.5f).putFloat(-1.5f).putFloat(1.5f).putFloat(-1.5f)
        lateinit var activeStatus: DspRuntimeStatus
        val output = runThroughRealPipeline(chain, float32, inputBytes.array()) {
            activeStatus = coordinator.currentStatus()
        }

        val outFloats = ByteBuffer.wrap(output).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0.8912509f, outFloats.float, 1e-5f)
        assertEquals(-0.8912509f, outFloats.float, 1e-5f)
        assertEquals(0.8912509f, analyzedPeak, 1e-5f)
        assertTrue(activeStatus.streamConfigured)
        assertEquals(96_000, activeStatus.sampleRate)
        assertEquals(ActiveResamplerEngine.NONE, activeStatus.resampler.activeEngine)
    }

    // ---------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------

    /**
     * Drives the chain through Media3's real [AudioProcessingPipeline], verifying configure,
     * flush, queueInput, queueEndOfStream, and drain against the actual Media3 1.5.1 pipeline.
     */
    private fun runThroughRealPipeline(
        chain: ShyntaxAudioProcessorChain,
        format: AudioProcessor.AudioFormat,
        input: ByteArray,
        beforeReset: () -> Unit = {}
    ): ByteArray {
        val pipeline = AudioProcessingPipeline(ImmutableList.copyOf(chain.getAudioProcessors()))
        val outFormat = pipeline.configure(format)
        assertEquals(format, outFormat)
        pipeline.flush()
        assertTrue(pipeline.isOperational())

        val collected = ByteArrayOutputStream()
        val inBuffer = directBuffer(input)
        pipeline.queueInput(inBuffer)
        assertEquals(0, inBuffer.remaining())
        while (true) {
            val chunk = pipeline.getOutput()
            if (!chunk.hasRemaining()) break
            collected.write(drain(chunk))
        }
        pipeline.queueEndOfStream()
        while (!pipeline.isEnded()) {
            val chunk = pipeline.getOutput()
            if (chunk.hasRemaining()) {
                collected.write(drain(chunk))
            } else {
                break
            }
        }
        assertTrue(pipeline.isEnded())
        beforeReset()
        pipeline.reset()
        return collected.toByteArray()
    }

    private fun newCoordinator(
        mode: DspProcessingMode,
        limiterEnabled: Boolean,
        resamplerSettings: ResamplerSettings
    ): DspEngineCoordinator {
        val effects = AudioEffectsController(
            initialSettings = AudioEffectSettings(),
            eqFactory = { NoOpEqHandle },
            dspFactory = { NoOpDspHandle }
        )
        return DspEngineCoordinator(
            effectsController = effects,
            initialMode = mode,
            initialSettings = AudioEffectSettings(),
            initialLimiterEnabled = limiterEnabled,
            initialResamplerSettings = resamplerSettings,
            nativeStatusProvider = { NativeLoadStatus.Unavailable("test") },
            publishGlobalState = false,
            postToMain = { it() }
        )
    }

    private object NoOpEqHandle : EqEffectHandle {
        override fun setPreamp(gainDb: Float) {}
        override fun applyGraphic(values: List<Float>, bandCount: Int) {}
        override fun applyParametric(frequencies: List<Float>, gains: List<Float>, qs: List<Float>) {}
        override fun applyTreble(gainDb: Int) {}
        override fun setEnabled(enabled: Boolean) {}
        override fun release() {}
    }

    private object NoOpDspHandle : DspEffectHandle {
        override fun apply(bassPercent: Int, widthPercent: Int, loudnessMb: Int) {}
        override fun applyReverb(settings: ReverbSettings) {}
        override fun release() {}
    }

    private fun directBuffer(bytes: ByteArray): ByteBuffer {
        val buffer = ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder())
        buffer.put(bytes)
        buffer.flip()
        return buffer
    }

    private fun drain(buffer: ByteBuffer): ByteArray {
        val bytes = ByteArray(buffer.remaining())
        buffer.get(bytes)
        return bytes
    }

    /** Pass-through processor that records every call the guard forwards. */
    private class RecordingAudioProcessor : AudioProcessor {
        val configuredFormats = mutableListOf<AudioProcessor.AudioFormat>()
        var flushCount = 0
        var resetCount = 0
        var queuedInputCount = 0
        var endOfStreamQueued = false
        private var configured = false
        private var output: ByteBuffer = AudioProcessor.EMPTY_BUFFER

        override fun configure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
            configuredFormats += inputAudioFormat
            configured = true
            return inputAudioFormat
        }

        override fun isActive(): Boolean = configured

        override fun queueInput(inputBuffer: ByteBuffer) {
            queuedInputCount++
            val copy = ByteBuffer.allocateDirect(inputBuffer.remaining()).order(ByteOrder.nativeOrder())
            copy.put(inputBuffer)
            copy.flip()
            output = copy
        }

        override fun queueEndOfStream() {
            endOfStreamQueued = true
        }

        override fun getOutput(): ByteBuffer {
            val current = output
            output = AudioProcessor.EMPTY_BUFFER
            return current
        }

        override fun isEnded(): Boolean = endOfStreamQueued && !output.hasRemaining()

        override fun flush() {
            flushCount++
            output = AudioProcessor.EMPTY_BUFFER
            endOfStreamQueued = false
        }

        override fun reset() {
            resetCount++
            configured = false
            output = AudioProcessor.EMPTY_BUFFER
            endOfStreamQueued = false
        }
    }
}
