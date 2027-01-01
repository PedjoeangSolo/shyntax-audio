package com.shyntax.audio

import android.content.Context
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.test.core.app.ApplicationProvider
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
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger

/**
 * Robolectric Media3 integration tests for Stage 4 ([RustDspAudioProcessor],
 * [ShyntaxLimiterProcessor], [ShyntaxAnalyzerProcessor], [AudioEffectsController],
 * and [AudioEffectSettingsStore] mode persistence).
 */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RustDspAudioProcessorTest {

    private lateinit var context: Context

    private class FakeEqHandle(val sessionId: Int) : EqEffectHandle {
        var releaseCount = 0
        override fun setPreamp(gainDb: Float) {}
        override fun applyGraphic(values: List<Float>, bandCount: Int) {}
        override fun applyParametric(frequencies: List<Float>, gains: List<Float>, qs: List<Float>) {}
        override fun applyTreble(gainDb: Int) {}
        override fun setEnabled(enabled: Boolean) {}
        override fun release() { releaseCount++ }
    }

    private class FakeDspHandle(val sessionId: Int) : DspEffectHandle {
        var releaseCount = 0
        override fun apply(bassPercent: Int, widthPercent: Int, loudnessMb: Int) {}
        override fun applyReverb(settings: ReverbSettings) {}
        override fun release() { releaseCount++ }
    }

    /**
     * Configurable fake native backend simulating Rust Float32 DSP processing
     * and failure modes deterministically on host JVM.
     */
    private class ScriptedNativeBackend(
        var gainFactor: Float = 0.5f,
        var fixedOutputValue: Float? = null
    ) : RustDspBackend {
        val createCalls = AtomicInteger(0)
        val applySnapshotCalls = AtomicInteger(0)
        val resetStateCalls = AtomicInteger(0)
        val processCalls = AtomicInteger(0)
        val destroyCalls = AtomicInteger(0)

        var lastCreatedRate = 0
        var lastCreatedChannels = 0
        var nextHandleId = 100L
        var failCreateWithZero = false
        var failProcessOnCallNumber: Int = -1
        var failProcessStatus: Int = RustDspBridge.STATUS_INTERNAL_PANIC
        var throwOnProcess: Throwable? = null
        var corruptWorkBufferBeforeFailing: Boolean = false

        override fun create(sampleRate: Int, channels: Int): Long {
            createCalls.incrementAndGet()
            lastCreatedRate = sampleRate
            lastCreatedChannels = channels
            return if (failCreateWithZero) 0L else ++nextHandleId
        }

        override fun setEnabled(handle: Long, enabled: Boolean): Int = RustDspBridge.STATUS_OK
        override fun setGain(handle: Long, gain: Float): Int = RustDspBridge.STATUS_OK

        override fun applySnapshot(handle: Long, snapshot: ByteBuffer, byteLength: Int): Int {
            applySnapshotCalls.incrementAndGet()
            return RustDspBridge.STATUS_OK
        }

        override fun readMeter(handle: Long, outBuffer: ByteBuffer, byteLength: Int): Int = RustDspBridge.STATUS_OK
        override fun resetMeter(handle: Long): Int = RustDspBridge.STATUS_OK

        override fun resetState(handle: Long): Int {
            resetStateCalls.incrementAndGet()
            return RustDspBridge.STATUS_OK
        }

        override fun process(handle: Long, buffer: ByteBuffer, sampleCount: Int): Int {
            val call = processCalls.incrementAndGet()
            if (corruptWorkBufferBeforeFailing && (call == failProcessOnCallNumber || throwOnProcess != null)) {
                for (i in 0 until sampleCount) {
                    buffer.putFloat(i shl 2, Float.NaN)
                }
            }
            throwOnProcess?.let { throw it }
            if (call == failProcessOnCallNumber) {
                return failProcessStatus
            }
            val fixed = fixedOutputValue
            for (i in 0 until sampleCount) {
                val input = buffer.getFloat(i shl 2)
                val out = fixed ?: (input * gainFactor)
                buffer.putFloat(i shl 2, out)
            }
            return RustDspBridge.STATUS_OK
        }

        override fun destroy(handle: Long) {
            destroyCalls.incrementAndGet()
        }
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences(AudioEffectSettingsStore.DSP_PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences(AudioEffectSettingsStore.EQ_PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        AudioAnalysisState.reset()
        DspRuntimeState.resetForTests()
    }

    @After
    fun tearDown() {
        AudioAnalysisState.reset()
        DspRuntimeState.resetForTests()
    }

    private fun setLimiterPref(enabled: Boolean) {
        context.getSharedPreferences(AudioEffectSettingsStore.DSP_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(AudioEffectSettingsStore.KEY_LIMITER_ENABLED, enabled)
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

    // =========================================================================
    // 1. Persistence & default mode
    // =========================================================================

    @Test
    fun defaultModeIsLegacyAndPersistsWithoutClobberingDspOrLimiterKeys() {
        assertEquals(DspProcessingMode.LEGACY, DspProcessingMode.DEFAULT)
        assertEquals(DspProcessingMode.LEGACY, AudioEffectSettingsStore.loadDspMode(context))

        setLimiterPref(true)
        AudioEffectSettingsStore.saveDspMode(context, DspProcessingMode.NATIVE)
        assertEquals(DspProcessingMode.NATIVE, AudioEffectSettingsStore.loadDspMode(context))

        AudioEffectSettingsStore.saveDsp(context, AudioEffectSettings(bass = 45))
        assertEquals(DspProcessingMode.NATIVE, AudioEffectSettingsStore.loadDspMode(context))
        assertTrue(AudioEffectSettingsStore.loadLimiterEnabled(context))

        AudioEffectSettingsStore.saveDspMode(context, DspProcessingMode.BYPASS)
        assertEquals(DspProcessingMode.BYPASS, AudioEffectSettingsStore.loadDspMode(context))

        // Corrupt/unknown key falls back safely to default.
        context.getSharedPreferences(AudioEffectSettingsStore.DSP_PREFS, Context.MODE_PRIVATE)
            .edit().putString(AudioEffectSettingsStore.KEY_DSP_MODE, "invalid_value").commit()
        assertEquals(DspProcessingMode.LEGACY, AudioEffectSettingsStore.loadDspMode(context))
    }

    // =========================================================================
    // 2. Real absent-.so fallback in CI: requesting Native -> working Legacy
    // =========================================================================

    @Test
    fun requestingNativeWhenRealLibraryIsAbsentFallsBackAutomaticallyToWorkingLegacyChain() {
        // CI host JVM has no arm64 libshyntax_rust_dsp.so -> exercises real production fallback.
        assertFalse(
            "Expected host JVM unit test environment without native .so",
            RustDspBridge.isAvailable()
        )

        val eqSettings = AudioEffectSettings(eqEnabled = true, eqPreamp = 3.0f, bass = 35)
        setLimiterPref(true)
        val effects = AudioEffectsController(
            initialSettings = eqSettings,
            eqFactory = { FakeEqHandle(it) },
            dspFactory = { FakeDspHandle(it) }
        )
        effects.updateSession(501)

        val coordinator = DspEngineCoordinator(
            effectsController = effects,
            initialMode = DspProcessingMode.NATIVE,
            initialSettings = eqSettings,
            initialLimiterEnabled = true,
            nativeStatusProvider = RustDspBridge::status,
            publishGlobalState = true,
            postToMain = { it() }
        )

        val format = AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_FLOAT)
        val rustProcessor = RustDspAudioProcessor(coordinator) // uses real RustDspBridge::createEngine
        val limiter = ShyntaxLimiterProcessor(context) { coordinator.shouldRunLegacyLimiter() }
        val analyzer = ShyntaxAnalyzerProcessor()

        assertEquals(format, rustProcessor.configure(format))
        assertEquals(format, limiter.configure(format))
        assertEquals(format, analyzer.configure(format))
        rustProcessor.flush()
        limiter.flush()
        analyzer.flush()

        // Honest status reports Native requested, Legacy active, Fallback = true, and non-blank reason.
        val status = coordinator.currentStatus()
        assertEquals(DspProcessingMode.NATIVE, status.requestedMode)
        assertEquals(EffectiveDspMode.LEGACY, status.effectiveMode)
        assertTrue(status.fallbackActive)
        assertTrue(status.nativeLibraryStatus is NativeLoadStatus.Unavailable)
        assertTrue(status.statusReason.isNotBlank())
        assertTrue("Legacy Android EQ must remain active when Native falls back", effects.isEqAttached)
        assertTrue("Legacy Android DSP must remain active when Native falls back", effects.isDspAttached)

        // Feed hot 1.5f signal: must NOT go silent; Kotlin limiter must limit to -1 dBFS and analyzer must see -1 dBFS.
        val input = pcmFloatBuffer(1.5f, -1.5f, 1.5f, -1.5f)
        rustProcessor.queueInput(input)
        limiter.queueInput(rustProcessor.getOutput())
        analyzer.queueInput(limiter.getOutput())
        val finalSamples = readFloatsLe(drainBytes(analyzer.getOutput()))

        assertEquals(4, finalSamples.size)
        assertEquals(0.8912509f, finalSamples[0], 1e-5f)
        assertEquals(-0.8912509f, finalSamples[1], 1e-5f)
        assertEquals(-1.0f, AudioAnalysisState.peakDb, 0.05f)
        assertEquals(0L, AudioAnalysisState.clippingSamples)

        rustProcessor.reset()
        rustProcessor.release()
    }

    // =========================================================================
    // 3. Bit-exact Bypass for PCM16 and Float32 (including NaN payload & -0.0)
    // =========================================================================

    @Test
    fun bypassModeIsBitExactForPcm16AndFloat32IncludingCustomNanPayloadAndNegZero() {
        val backend = ScriptedNativeBackend(gainFactor = 0.25f)
        val okLoader = NativeLibraryLoader { /* simulated success */ }
        val eqSettings = AudioEffectSettings(eqEnabled = true, eqPreamp = 6.0f, bass = 60)
        setLimiterPref(true)

        val effects = AudioEffectsController(
            initialSettings = eqSettings,
            eqFactory = { FakeEqHandle(it) },
            dspFactory = { FakeDspHandle(it) }
        )
        effects.updateSession(502)

        val coordinator = DspEngineCoordinator(
            effectsController = effects,
            initialMode = DspProcessingMode.BYPASS,
            initialSettings = eqSettings,
            initialLimiterEnabled = true,
            nativeStatusProvider = okLoader::status,
            publishGlobalState = false,
            postToMain = { it() }
        )

        val rustProcessor = RustDspAudioProcessor(coordinator) { sr, ch ->
            RustDspBridge.createEngineWith(okLoader, backend, sr, ch)
        }
        val limiter = ShyntaxLimiterProcessor(context) { coordinator.shouldRunLegacyLimiter() }

        // Bypass detaches legacy Android EQ & DSP immediately.
        assertFalse(effects.isEqAttached)
        assertFalse(effects.isDspAttached)

        // PCM16 bit-exact bypass (including full-scale peaks).
        val pcm16Format = AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT)
        assertEquals(pcm16Format, rustProcessor.configure(pcm16Format))
        assertEquals(pcm16Format, limiter.configure(pcm16Format))
        rustProcessor.flush()
        limiter.flush()

        val in16 = pcm16Buffer(Short.MAX_VALUE, Short.MIN_VALUE, 12345, -23456)
        val expected16 = in16.array().copyOf()
        rustProcessor.queueInput(in16)
        limiter.queueInput(rustProcessor.getOutput())
        assertArrayEquals(expected16, drainBytes(limiter.getOutput()))

        // Float32 bit-exact bypass (including custom NaN payload, -0.0f, >1.0f, -Infinity).
        val floatFormat = AudioProcessor.AudioFormat(96_000, 2, C.ENCODING_PCM_FLOAT)
        assertEquals(floatFormat, rustProcessor.configure(floatFormat))
        assertEquals(floatFormat, limiter.configure(floatFormat))
        rustProcessor.flush()
        limiter.flush()

        val customNanBits = 0x7FC13579
        val negZeroBits = (-0.0f).toRawBits()
        val inFloat = pcmFloatBitsBuffer(
            customNanBits,
            1.75f.toRawBits(),
            negZeroBits,
            Float.NEGATIVE_INFINITY.toRawBits()
        )
        val expectedFloat = inFloat.array().copyOf()
        rustProcessor.queueInput(inFloat)
        limiter.queueInput(rustProcessor.getOutput())
        assertArrayEquals(expectedFloat, drainBytes(limiter.getOutput()))

        // Zero native calls made while in Bypass.
        assertEquals(0, backend.createCalls.get())
        assertEquals(0, backend.processCalls.get())
        rustProcessor.reset()
    }

    // =========================================================================
    // 4. Native processing (Float32 & PCM16), buffer reuse & versioned snapshots
    // =========================================================================

    @Test
    fun nativeModeProcessesFloat32AndPcm16ReusesWorkBufferAndSendsSnapshotOnlyOnVersionChange() {
        val backend = ScriptedNativeBackend(gainFactor = 0.5f)
        val okLoader = NativeLibraryLoader { /* simulated success */ }
        val effects = AudioEffectsController(
            initialSettings = AudioEffectSettings(eqEnabled = true, eqPreamp = 2f),
            eqFactory = { FakeEqHandle(it) },
            dspFactory = { FakeDspHandle(it) }
        )
        effects.updateSession(503)

        val coordinator = DspEngineCoordinator(
            effectsController = effects,
            initialMode = DspProcessingMode.NATIVE,
            initialSettings = AudioEffectSettings(eqEnabled = true, eqPreamp = 2f),
            initialLimiterEnabled = false,
            nativeStatusProvider = okLoader::status,
            publishGlobalState = false,
            postToMain = { it() }
        )

        val processor = RustDspAudioProcessor(coordinator) { sr, ch ->
            RustDspBridge.createEngineWith(okLoader, backend, sr, ch)
        }

        val floatFormat = AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_FLOAT)
        assertEquals(floatFormat, processor.configure(floatFormat))
        processor.flush()

        // 5 consecutive buffers without parameter edits -> 1 snapshot apply, 1 work buffer allocation!
        repeat(5) {
            processor.queueInput(pcmFloatBuffer(0.8f, -0.4f, 0.2f, -0.6f))
            val out = readFloatsLe(drainBytes(processor.getOutput()))
            assertEquals(0.4f, out[0], 1e-6f)
            assertEquals(-0.2f, out[1], 1e-6f)
            assertEquals(0.1f, out[2], 1e-6f)
            assertEquals(-0.3f, out[3], 1e-6f)
        }
        assertEquals(1, backend.createCalls.get())
        assertEquals("Snapshot must be sent once when version is unchanged", 1, backend.applySnapshotCalls.get())
        assertEquals(5, backend.processCalls.get())
        assertEquals("Work buffer must be reused across same-size buffers", 1, processor.workBufferAllocationCount)

        // Update EQ settings -> version advances -> next 2 buffers trigger exactly 1 more snapshot apply.
        coordinator.updateSettings(AudioEffectSettings(eqEnabled = true, eqPreamp = 4f))
        repeat(2) {
            processor.queueInput(pcmFloatBuffer(0.8f, -0.4f, 0.2f, -0.6f))
            drainBytes(processor.getOutput())
        }
        assertEquals(2, backend.applySnapshotCalls.get())
        assertEquals(1, processor.workBufferAllocationCount)

        // Larger buffer grows work buffer once; subsequent smaller buffer reuses it.
        processor.queueInput(pcmFloatBuffer(0.5f, -0.5f, 0.5f, -0.5f, 0.5f, -0.5f, 0.5f, -0.5f))
        drainBytes(processor.getOutput())
        assertEquals(2, processor.workBufferAllocationCount)

        processor.queueInput(pcmFloatBuffer(0.5f, -0.5f))
        drainBytes(processor.getOutput())
        assertEquals(2, processor.workBufferAllocationCount)

        // Reconfigure to PCM16 at same rate/channels -> converts PCM16 <-> Float32 accurately.
        val pcm16Format = AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT)
        assertEquals(pcm16Format, processor.configure(pcm16Format))
        processor.flush()
        processor.queueInput(pcm16Buffer(16384, -16384, 8192, -8192))
        val out16 = readShortsLe(drainBytes(processor.getOutput()))
        assertEquals(8192.toShort(), out16[0])
        assertEquals((-8192).toShort(), out16[1])
        assertEquals(4096.toShort(), out16[2])
        assertEquals((-4096).toShort(), out16[3])

        processor.reset()
        assertEquals(1, backend.destroyCalls.get())
    }

    // =========================================================================
    // 5. No double limiting & live mid-track Legacy <-> Native <-> Bypass A/B
    // =========================================================================

    @Test
    fun noDoubleLimitingInNativeModeAndLiveMidTrackSwitchingWorksWithoutReconfigure() {
        // Fake native emits 0.95f (> -1 dBFS = 0.8912509f) so any double-limiting by Kotlin limiter is immediately exposed!
        val backend = ScriptedNativeBackend(fixedOutputValue = 0.95f)
        val okLoader = NativeLibraryLoader { /* simulated success */ }
        val eqSettings = AudioEffectSettings(eqEnabled = true, eqPreamp = 3.0f, bass = 40)
        setLimiterPref(true)

        val effects = AudioEffectsController(
            initialSettings = eqSettings,
            eqFactory = { FakeEqHandle(it) },
            dspFactory = { FakeDspHandle(it) }
        )
        effects.updateSession(504)

        val coordinator = DspEngineCoordinator(
            effectsController = effects,
            initialMode = DspProcessingMode.LEGACY,
            initialSettings = eqSettings,
            initialLimiterEnabled = true,
            nativeStatusProvider = okLoader::status,
            publishGlobalState = false,
            postToMain = { it() }
        )

        val format = AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_FLOAT)
        val rustProcessor = RustDspAudioProcessor(coordinator) { sr, ch ->
            RustDspBridge.createEngineWith(okLoader, backend, sr, ch)
        }
        val limiter = ShyntaxLimiterProcessor(context) { coordinator.shouldRunLegacyLimiter() }
        val analyzer = ShyntaxAnalyzerProcessor()

        assertEquals(format, rustProcessor.configure(format))
        assertEquals(format, limiter.configure(format))
        assertEquals(format, analyzer.configure(format))
        rustProcessor.flush()
        limiter.flush()
        analyzer.flush()

        // 1) Start in LEGACY: Rust bypasses, Kotlin limiter clamps 1.5f -> 0.8912509f, legacy EQ attached.
        assertTrue(effects.isEqAttached)
        assertTrue(effects.isDspAttached)
        rustProcessor.queueInput(pcmFloatBuffer(1.5f, -1.5f))
        limiter.queueInput(rustProcessor.getOutput())
        analyzer.queueInput(limiter.getOutput())
        val legacyOut = readFloatsLe(drainBytes(analyzer.getOutput()))
        assertEquals(0.8912509f, legacyOut[0], 1e-5f)
        assertEquals(-0.8912509f, legacyOut[1], 1e-5f)
        assertEquals(0, backend.processCalls.get())

        // 2) Switch LIVE to NATIVE (no configure()!): legacy EQ/DSP detach, Kotlin limiter yields, Rust runs!
        coordinator.setRequestedMode(DspProcessingMode.NATIVE)
        assertFalse(effects.isEqAttached)
        assertFalse(effects.isDspAttached)
        assertFalse(coordinator.shouldRunLegacyLimiter())

        rustProcessor.queueInput(pcmFloatBuffer(1.5f, -1.5f))
        limiter.queueInput(rustProcessor.getOutput())
        analyzer.queueInput(limiter.getOutput())
        val nativeOut = readFloatsLe(drainBytes(analyzer.getOutput()))
        // Remains 0.95f -> proves Kotlin limiter did NOT stack on top of Rust!
        assertEquals(0.95f, nativeOut[0], 1e-6f)
        assertEquals(0.95f, nativeOut[1], 1e-6f)
        assertEquals(1, backend.processCalls.get())

        // 3) Switch LIVE to BYPASS (no configure()!): both Rust and Kotlin limiter pass 1.5f bit-exact!
        coordinator.setRequestedMode(DspProcessingMode.BYPASS)
        assertFalse(effects.isEqAttached)
        assertFalse(effects.isDspAttached)
        rustProcessor.queueInput(pcmFloatBuffer(1.5f, -1.5f))
        limiter.queueInput(rustProcessor.getOutput())
        analyzer.queueInput(limiter.getOutput())
        val bypassOut = readFloatsLe(drainBytes(analyzer.getOutput()))
        assertEquals(1.5f, bypassOut[0], 0f)
        assertEquals(-1.5f, bypassOut[1], 0f)
        assertEquals(1, backend.processCalls.get())

        // 4) Switch LIVE back to LEGACY: legacy EQ/DSP re-attach, Kotlin limiter limits again!
        coordinator.setRequestedMode(DspProcessingMode.LEGACY)
        assertTrue(effects.isEqAttached)
        assertTrue(effects.isDspAttached)
        rustProcessor.queueInput(pcmFloatBuffer(1.5f, -1.5f))
        limiter.queueInput(rustProcessor.getOutput())
        analyzer.queueInput(limiter.getOutput())
        val restoredLegacyOut = readFloatsLe(drainBytes(analyzer.getOutput()))
        assertEquals(0.8912509f, restoredLegacyOut[0], 1e-5f)
        assertEquals(-0.8912509f, restoredLegacyOut[1], 1e-5f)

        rustProcessor.reset()
    }

    // =========================================================================
    // 6. Mid-stream native failure -> sticky fallback, clean audio, no retry spam
    // =========================================================================

    @Test
    fun midStreamNativeFailureFallsBackToLegacyImmediatelyWithoutPerBufferRetryAndPreservesCleanAudio() {
        val backend = ScriptedNativeBackend(gainFactor = 0.5f).apply {
            failProcessOnCallNumber = 2
            failProcessStatus = RustDspBridge.STATUS_INTERNAL_PANIC
            corruptWorkBufferBeforeFailing = true
        }
        val okLoader = NativeLibraryLoader { /* simulated success */ }
        val eqSettings = AudioEffectSettings(eqEnabled = true, eqPreamp = 4.0f, bass = 30)
        setLimiterPref(true)

        val effects = AudioEffectsController(
            initialSettings = eqSettings,
            eqFactory = { FakeEqHandle(it) },
            dspFactory = { FakeDspHandle(it) }
        )
        effects.updateSession(505)

        val coordinator = DspEngineCoordinator(
            effectsController = effects,
            initialMode = DspProcessingMode.NATIVE,
            initialSettings = eqSettings,
            initialLimiterEnabled = true,
            nativeStatusProvider = okLoader::status,
            publishGlobalState = false,
            postToMain = { it() }
        )

        val format = AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_FLOAT)
        val rustProcessor = RustDspAudioProcessor(coordinator) { sr, ch ->
            RustDspBridge.createEngineWith(okLoader, backend, sr, ch)
        }
        val limiter = ShyntaxLimiterProcessor(context) { coordinator.shouldRunLegacyLimiter() }

        assertEquals(format, rustProcessor.configure(format))
        assertEquals(format, limiter.configure(format))
        rustProcessor.flush()
        limiter.flush()

        // Buffer 1 succeeds on native path.
        rustProcessor.queueInput(pcmFloatBuffer(0.6f, -0.6f))
        limiter.queueInput(rustProcessor.getOutput())
        val out1 = readFloatsLe(drainBytes(limiter.getOutput()))
        assertEquals(0.3f, out1[0], 1e-6f)
        assertEquals(-0.3f, out1[1], 1e-6f)
        assertFalse(effects.isEqAttached)

        // Buffer 2 fails inside native (even after corrupting workBuffer with NaN!).
        // Must discard corrupted workBuffer, output clean original signal, immediately activate Kotlin limiter
        // on THIS buffer, and re-attach legacy Android EQ/DSP!
        rustProcessor.queueInput(pcmFloatBuffer(1.5f, -1.5f))
        limiter.queueInput(rustProcessor.getOutput())
        val out2 = readFloatsLe(drainBytes(limiter.getOutput()))
        assertTrue(out2[0].isFinite() && out2[1].isFinite())
        assertEquals(0.8912509f, out2[0], 1e-5f)
        assertEquals(-0.8912509f, out2[1], 1e-5f)

        assertEquals(EffectiveDspMode.LEGACY, coordinator.currentPolicy().effectiveMode)
        assertTrue(coordinator.currentPolicy().fallbackActive)
        assertTrue("Legacy EQ must recover after native failure", effects.isEqAttached)
        assertTrue("Legacy DSP must recover after native failure", effects.isDspAttached)
        assertEquals(1, backend.destroyCalls.get())

        // Buffers 3, 4, 5: MUST NOT retry native per buffer!
        repeat(3) {
            rustProcessor.queueInput(pcmFloatBuffer(1.5f, -1.5f))
            limiter.queueInput(rustProcessor.getOutput())
            val out = readFloatsLe(drainBytes(limiter.getOutput()))
            assertEquals(0.8912509f, out[0], 1e-5f)
        }
        assertEquals("Must not recreate native engine per buffer after failure", 1, backend.createCalls.get())
        assertEquals("Must not retry native process per buffer after failure", 2, backend.processCalls.get())

        rustProcessor.reset()
    }

    @Test
    fun createZeroHandleAndMissingSymbolLinkageErrorBothFallBackToWorkingLegacyWithoutRetry() {
        val okLoader = NativeLibraryLoader { /* simulated success */ }
        val eqSettings = AudioEffectSettings(eqEnabled = true, eqPreamp = 2.0f)
        setLimiterPref(true)

        // Case A: nativeCreate returns 0 (failed handle allocation).
        val zeroCreateBackend = ScriptedNativeBackend().apply { failCreateWithZero = true }
        val effectsA = AudioEffectsController(
            initialSettings = eqSettings,
            eqFactory = { FakeEqHandle(it) },
            dspFactory = { FakeDspHandle(it) }
        )
        effectsA.updateSession(510)
        val coordA = DspEngineCoordinator(
            effectsController = effectsA,
            initialMode = DspProcessingMode.NATIVE,
            initialSettings = eqSettings,
            initialLimiterEnabled = true,
            nativeStatusProvider = okLoader::status,
            publishGlobalState = false,
            postToMain = { it() }
        )
        val procA = RustDspAudioProcessor(coordA) { sr, ch ->
            RustDspBridge.createEngineWith(okLoader, zeroCreateBackend, sr, ch)
        }
        val limA = ShyntaxLimiterProcessor(context) { coordA.shouldRunLegacyLimiter() }
        val fmt = AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_FLOAT)
        procA.configure(fmt)
        limA.configure(fmt)
        procA.flush()
        limA.flush()

        repeat(3) {
            procA.queueInput(pcmFloatBuffer(1.5f, -1.5f))
            limA.queueInput(procA.getOutput())
            val out = readFloatsLe(drainBytes(limA.getOutput()))
            assertEquals(0.8912509f, out[0], 1e-5f)
        }
        assertEquals("Failed create must not retry per buffer", 1, zeroCreateBackend.createCalls.get())
        assertTrue(coordA.currentPolicy().fallbackActive)
        assertTrue(effectsA.isEqAttached)
        procA.reset()

        // Case B: missing JNI symbol throws UnsatisfiedLinkError during process().
        val missingSymBackend = ScriptedNativeBackend().apply {
            throwOnProcess = UnsatisfiedLinkError("missing nativeProcess symbol")
            corruptWorkBufferBeforeFailing = true
        }
        val effectsB = AudioEffectsController(
            initialSettings = eqSettings,
            eqFactory = { FakeEqHandle(it) },
            dspFactory = { FakeDspHandle(it) }
        )
        effectsB.updateSession(511)
        val coordB = DspEngineCoordinator(
            effectsController = effectsB,
            initialMode = DspProcessingMode.NATIVE,
            initialSettings = eqSettings,
            initialLimiterEnabled = true,
            nativeStatusProvider = okLoader::status,
            publishGlobalState = false,
            postToMain = { it() }
        )
        val procB = RustDspAudioProcessor(coordB) { sr, ch ->
            RustDspBridge.createEngineWith(okLoader, missingSymBackend, sr, ch)
        }
        val limB = ShyntaxLimiterProcessor(context) { coordB.shouldRunLegacyLimiter() }
        procB.configure(fmt)
        limB.configure(fmt)
        procB.flush()
        limB.flush()

        repeat(3) {
            procB.queueInput(pcmFloatBuffer(1.5f, -1.5f))
            limB.queueInput(procB.getOutput())
            val out = readFloatsLe(drainBytes(limB.getOutput()))
            assertEquals(0.8912509f, out[0], 1e-5f)
        }
        assertEquals(1, missingSymBackend.createCalls.get())
        assertEquals(1, missingSymBackend.processCalls.get())
        assertEquals(1, missingSymBackend.destroyCalls.get())
        assertTrue(coordB.currentPolicy().fallbackActive)
        assertTrue(coordB.currentStatus().nativeLibraryStatus is NativeLoadStatus.Unavailable)
        assertTrue(effectsB.isEqAttached)
        procB.reset()
    }

    // =========================================================================
    // 7. Unsupported formats pass untouched (NOT_SET) with honest fallback
    // =========================================================================

    @Test
    fun unsupportedFormatsReturnNotSetAndFallBackCleanlyWithoutMutatingAudio() {
        val backend = ScriptedNativeBackend()
        val okLoader = NativeLibraryLoader { /* simulated success */ }
        val eqSettings = AudioEffectSettings(eqEnabled = true, eqPreamp = 2.0f)
        val effects = AudioEffectsController(
            initialSettings = eqSettings,
            eqFactory = { FakeEqHandle(it) },
            dspFactory = { FakeDspHandle(it) }
        )
        effects.updateSession(506)

        val coordinator = DspEngineCoordinator(
            effectsController = effects,
            initialMode = DspProcessingMode.NATIVE,
            initialSettings = eqSettings,
            initialLimiterEnabled = true,
            nativeStatusProvider = okLoader::status,
            publishGlobalState = false,
            postToMain = { it() }
        )

        val processor = RustDspAudioProcessor(coordinator) { sr, ch ->
            RustDspBridge.createEngineWith(okLoader, backend, sr, ch)
        }

        // First run a supported format so an engine is created, then switch to unsupported 24-bit PCM.
        val pcmFloat = AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_FLOAT)
        assertEquals(pcmFloat, processor.configure(pcmFloat))
        processor.flush()
        processor.queueInput(pcmFloatBuffer(0.4f, -0.4f))
        drainBytes(processor.getOutput())
        assertEquals(1, backend.createCalls.get())
        assertFalse(effects.isEqAttached)

        val unsupportedFormats = listOf(
            AudioProcessor.AudioFormat(96_000, 2, C.ENCODING_PCM_24BIT),
            AudioProcessor.AudioFormat(192_000, 2, C.ENCODING_PCM_32BIT),
            AudioProcessor.AudioFormat(44_100, 2, C.ENCODING_PCM_8BIT),
            AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_AC3),
            AudioProcessor.AudioFormat(4_000, 2, C.ENCODING_PCM_16BIT),
            AudioProcessor.AudioFormat(768_000, 2, C.ENCODING_PCM_FLOAT),
            AudioProcessor.AudioFormat(48_000, 0, C.ENCODING_PCM_16BIT),
            AudioProcessor.AudioFormat(48_000, 9, C.ENCODING_PCM_FLOAT)
        )

        for (fmt in unsupportedFormats) {
            assertEquals("Format $fmt must return NOT_SET", AudioProcessor.AudioFormat.NOT_SET, processor.configure(fmt))
            assertFalse(processor.isActive())
            val status = coordinator.currentStatus()
            assertFalse(status.formatSupported)
            assertTrue(status.fallbackActive)
            assertEquals(EffectiveDspMode.LEGACY, status.effectiveMode)
            assertTrue("Legacy EQ must be allowed on unsupported format $fmt", effects.isEqAttached)
        }
        assertEquals("Previous native engine must be destroyed cleanly when format becomes unsupported", 1, backend.destroyCalls.get())
    }

    // =========================================================================
    // 8. Lifecycle: reconfigure, flush, repeated release, empty & non-zero slice
    // =========================================================================

    @Test
    fun lifecycleReconfigureFlushRepeatedReleaseEmptyBufferAndNonZeroSlice() {
        val backend = ScriptedNativeBackend(gainFactor = 0.5f)
        val okLoader = NativeLibraryLoader { /* simulated success */ }
        val effects = AudioEffectsController(
            eqFactory = { FakeEqHandle(it) },
            dspFactory = { FakeDspHandle(it) }
        )
        val coordinator = DspEngineCoordinator(
            effectsController = effects,
            initialMode = DspProcessingMode.NATIVE,
            nativeStatusProvider = okLoader::status,
            publishGlobalState = false,
            postToMain = { it() }
        )
        val processor = RustDspAudioProcessor(coordinator) { sr, ch ->
            RustDspBridge.createEngineWith(okLoader, backend, sr, ch)
        }

        // Configure 44.1 kHz stereo Float32.
        val fmt44 = AudioProcessor.AudioFormat(44_100, 2, C.ENCODING_PCM_FLOAT)
        assertEquals(fmt44, processor.configure(fmt44))
        processor.flush()

        // Empty buffer is a safe no-op and does not allocate engine.
        processor.queueInput(ByteBuffer.allocate(0))
        assertEquals(0, processor.getOutput().remaining())
        assertEquals(0, backend.createCalls.get())

        // Non-zero position slice with leading junk, 1 stereo frame, 3 trailing bytes, and suffix junk.
        val raw = ByteBuffer.allocate(4 + 8 + 3 + 2).order(ByteOrder.LITTLE_ENDIAN)
        raw.putFloat(99.0f) // before slice position -> must be ignored
        raw.putFloat(0.8f)
        raw.putFloat(-0.4f)
        raw.put(0x11.toByte())
        raw.put(0x22.toByte())
        raw.put(0x33.toByte())
        raw.put(0x44.toByte()) // after slice limit -> must be ignored
        raw.put(0x55.toByte())
        raw.position(4)
        raw.limit(4 + 8 + 3)

        processor.queueInput(raw)
        assertEquals(4 + 8 + 3, raw.position())
        val outBytes = drainBytes(processor.getOutput())
        assertEquals(11, outBytes.size)
        val outFloats = readFloatsLe(outBytes.copyOfRange(0, 8))
        assertEquals(0.4f, outFloats[0], 1e-6f)
        assertEquals(-0.2f, outFloats[1], 1e-6f)
        assertEquals(0x11.toByte(), outBytes[8])
        assertEquals(0x22.toByte(), outBytes[9])
        assertEquals(0x33.toByte(), outBytes[10])
        assertEquals(44_100, backend.lastCreatedRate)
        assertEquals(2, backend.lastCreatedChannels)
        assertEquals(1, backend.createCalls.get())

        // Flush/seek resets filter & limiter state in Rust without leaking handle.
        processor.flush()
        assertEquals(1, backend.resetStateCalls.get())
        assertEquals(0, backend.destroyCalls.get())

        // Reconfigure to 96 kHz mono -> destroys old 44.1 kHz handle once and creates new 96 kHz handle on next buffer.
        val fmt96Mono = AudioProcessor.AudioFormat(96_000, 1, C.ENCODING_PCM_FLOAT)
        assertEquals(fmt96Mono, processor.configure(fmt96Mono))
        processor.flush()
        assertEquals(1, backend.destroyCalls.get())

        processor.queueInput(pcmFloatBuffer(0.6f, -0.2f))
        val outMono = readFloatsLe(drainBytes(processor.getOutput()))
        assertEquals(0.3f, outMono[0], 1e-6f)
        assertEquals(-0.1f, outMono[1], 1e-6f)
        assertEquals(2, backend.createCalls.get())
        assertEquals(96_000, backend.lastCreatedRate)
        assertEquals(1, backend.lastCreatedChannels)

        // Repeated reset() and release() destroy the second handle exactly once.
        processor.reset()
        processor.reset()
        processor.release()
        processor.release()
        assertEquals(2, backend.destroyCalls.get())
        assertFalse(processor.hasLiveEngine)
    }
}
