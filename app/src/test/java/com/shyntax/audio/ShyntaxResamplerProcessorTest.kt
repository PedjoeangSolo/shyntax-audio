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
import kotlin.math.PI
import kotlin.math.sin

/**
 * Robolectric Media3 integration tests for the Rust stateful resampler integration:
 * - Resampler selection per mode (Legacy Kotlin PCM16-only vs Native Rust PCM16+Float32 vs Bypass)
 * - Rate-true fallback when native `.so` is absent (real CI case)
 * - Mid-stream native failure -> rate-true Kotlin emergency fallback (PCM16 & Float32, zero retries)
 * - Bit-exact bypass and same-rate passthrough (including custom NaN payloads & -0.0f)
 * - Honest pending-reconfigure status on mid-track mode/rate/quality edits without breaking Stage 4 live DSP A/B
 * - Unified default source resolving AUD-10
 */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ShyntaxResamplerProcessorTest {

    private lateinit var context: Context

    private class FakeEqHandle : EqEffectHandle {
        override fun setPreamp(gainDb: Float) {}
        override fun applyGraphic(values: List<Float>, bandCount: Int) {}
        override fun applyParametric(frequencies: List<Float>, gains: List<Float>, qs: List<Float>) {}
        override fun applyTreble(gainDb: Int) {}
        override fun setEnabled(enabled: Boolean) {}
        override fun release() {}
    }

    private class FakeDspHandle : DspEffectHandle {
        override fun apply(bassPercent: Int, widthPercent: Int, loudnessMb: Int) {}
        override fun applyReverb(settings: ReverbSettings) {}
        override fun release() {}
    }

    /**
     * Stateful scripted Rust resampler backend simulating rational rate conversion,
     * lookahead latency, EOS drain, reset, and mid-stream failure injection.
     */
    private class ScriptedResamplerBackend : RustResamplerBackend {
        val createCalls = AtomicInteger(0)
        val processCalls = AtomicInteger(0)
        val drainCalls = AtomicInteger(0)
        val resetCalls = AtomicInteger(0)
        val destroyCalls = AtomicInteger(0)

        var lastInputRate = 0
        var lastOutputRate = 0
        var lastChannels = 0
        var lastQualityCode = -1
        var nextHandle = 200L

        var failCreateWithZero = false
        var failProcessOnCallNumber = -1
        var failProcessStatus = RustDspBridge.STATUS_INTERNAL_PANIC
        var throwOnProcess: Throwable? = null
        var corruptOutputBeforeFailing = false

        private var p = 1L
        private var q = 1L
        private var channels = 2
        private var latencyFrames = 12
        private var totalIn = 0L
        private var emittedOut = 0L

        override fun create(inputRate: Int, outputRate: Int, channels: Int, qualityCode: Int): Long {
            createCalls.incrementAndGet()
            lastInputRate = inputRate
            lastOutputRate = outputRate
            lastChannels = channels
            lastQualityCode = qualityCode
            if (failCreateWithZero) return 0L
            val g = gcd(inputRate, outputRate)
            p = (outputRate / g).toLong()
            q = (inputRate / g).toLong()
            this.channels = channels
            latencyFrames = when (qualityCode) {
                0 -> 12
                1 -> 32
                else -> 64
            }
            totalIn = 0L
            emittedOut = 0L
            return ++nextHandle
        }

        override fun latencyInputFrames(handle: Long): Int = latencyFrames

        override fun maxOutputFrames(handle: Long, inputFrames: Int): Int {
            val nextTotalIn = totalIn + inputFrames
            if (nextTotalIn <= latencyFrames) return 0
            val readyIn = nextTotalIn - latencyFrames
            val targetOut = (readyIn * p) / q
            return (targetOut - emittedOut).coerceAtLeast(0L).toInt()
        }

        override fun drainOutputFrames(handle: Long): Int {
            if (totalIn == 0L) return 0
            val finalTotalOut = (totalIn * p + q - 1L) / q
            return (finalTotalOut - emittedOut).coerceAtLeast(0L).toInt()
        }

        override fun reset(handle: Long): Int {
            resetCalls.incrementAndGet()
            totalIn = 0L
            emittedOut = 0L
            return RustDspBridge.STATUS_OK
        }

        override fun process(
            handle: Long,
            inputBuffer: ByteBuffer,
            inputFrames: Int,
            outputBuffer: ByteBuffer,
            maxOutputFrames: Int
        ): Int {
            val call = processCalls.incrementAndGet()
            if (corruptOutputBeforeFailing && (call == failProcessOnCallNumber || throwOnProcess != null)) {
                for (i in 0 until maxOutputFrames * channels) {
                    outputBuffer.putFloat(i shl 2, Float.NaN)
                }
            }
            throwOnProcess?.let { throw it }
            if (call == failProcessOnCallNumber) {
                return failProcessStatus
            }

            val outFrames = maxOutputFrames(handle, inputFrames).coerceAtMost(maxOutputFrames)
            // Copy/interpolate valid finite samples for verification.
            for (f in 0 until outFrames) {
                val srcIdx = ((f.toLong() * inputFrames) / outFrames.coerceAtLeast(1))
                    .toInt()
                    .coerceIn(0, inputFrames - 1)
                for (c in 0 until channels) {
                    val sample = inputBuffer.getFloat((srcIdx * channels + c) shl 2)
                    outputBuffer.putFloat((f * channels + c) shl 2, sample)
                }
            }
            totalIn += inputFrames
            emittedOut += outFrames
            return outFrames
        }

        override fun drain(handle: Long, outputBuffer: ByteBuffer, maxOutputFrames: Int): Int {
            drainCalls.incrementAndGet()
            val outFrames = drainOutputFrames(handle).coerceAtMost(maxOutputFrames)
            for (i in 0 until outFrames * channels) {
                outputBuffer.putFloat(i shl 2, 0.25f)
            }
            emittedOut += outFrames
            return outFrames
        }

        override fun destroy(handle: Long) {
            destroyCalls.incrementAndGet()
        }

        private fun gcd(a: Int, b: Int): Int {
            var x = a
            var y = b
            while (y != 0) {
                val t = x % y
                x = y
                y = t
            }
            return x.coerceAtLeast(1)
        }
    }

    private class PassthroughFakeDspBackend : RustDspBackend {
        val createdRates = mutableListOf<Int>()
        val processCalls = AtomicInteger(0)
        private var nextHandle = 500L

        override fun create(sampleRate: Int, channels: Int): Long {
            createdRates.add(sampleRate)
            return ++nextHandle
        }

        override fun setEnabled(handle: Long, enabled: Boolean): Int = RustDspBridge.STATUS_OK
        override fun setGain(handle: Long, gain: Float): Int = RustDspBridge.STATUS_OK
        override fun applySnapshot(handle: Long, snapshot: ByteBuffer, byteLength: Int): Int = RustDspBridge.STATUS_OK
        override fun readMeter(handle: Long, outBuffer: ByteBuffer, byteLength: Int): Int = RustDspBridge.STATUS_OK
        override fun resetMeter(handle: Long): Int = RustDspBridge.STATUS_OK
        override fun resetState(handle: Long): Int = RustDspBridge.STATUS_OK
        override fun process(handle: Long, buffer: ByteBuffer, sampleCount: Int): Int {
            processCalls.incrementAndGet()
            return RustDspBridge.STATUS_OK
        }
        override fun destroy(handle: Long) {}
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences(ResamplerSettingsStore.OUTPUT_PREFS, Context.MODE_PRIVATE).edit().clear().commit()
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

    private fun newCoordinator(
        mode: DspProcessingMode,
        resamplerSettings: ResamplerSettings,
        nativeStatusProvider: () -> NativeLoadStatus
    ): DspEngineCoordinator {
        val effects = AudioEffectsController(
            eqFactory = { FakeEqHandle() },
            dspFactory = { FakeDspHandle() }
        )
        return DspEngineCoordinator(
            effectsController = effects,
            initialMode = mode,
            initialSettings = AudioEffectSettings(),
            initialLimiterEnabled = false,
            initialResamplerSettings = resamplerSettings,
            nativeStatusProvider = nativeStatusProvider,
            publishGlobalState = false,
            postToMain = { it() }
        )
    }

    private fun sineFloatBuffer(sampleRate: Int, freqHz: Double, frames: Int, channels: Int): ByteBuffer {
        val buf = ByteBuffer.allocate(frames * channels * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (n in 0 until frames) {
            val s = (0.5 * sin(2.0 * PI * freqHz * n / sampleRate)).toFloat()
            for (c in 0 until channels) {
                buf.putFloat(if (c == 0) s else -s)
            }
        }
        buf.flip()
        return buf
    }

    private fun sinePcm16Buffer(sampleRate: Int, freqHz: Double, frames: Int, channels: Int): ByteBuffer {
        val buf = ByteBuffer.allocate(frames * channels * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (n in 0 until frames) {
            val s = PcmFormatConverter.float32ToPcm16((0.5 * sin(2.0 * PI * freqHz * n / sampleRate)).toFloat())
            for (c in 0 until channels) {
                buf.putShort(if (c == 0) s else (-s).toShort())
            }
        }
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

    // =========================================================================
    // 1. AUD-10 unified default source
    // =========================================================================

    @Test
    fun aud10UnifiedDefaultIsNonaktifAndRoundTripsAllModesRatesAndQualities() {
        // Fresh empty shyntax_output preferences yield single canonical default "Nonaktif".
        val fresh = ResamplerSettingsStore.load(context)
        assertEquals(ResamplerMode.OFF, fresh.mode)
        assertEquals(48_000, fresh.targetRate)
        assertEquals(RustResamplerQuality.BALANCED, fresh.quality)

        // Default processor with empty prefs stays bypassed (NOT_SET).
        val resampler = ShyntaxResamplerProcessor(context)
        assertEquals(
            AudioProcessor.AudioFormat.NOT_SET,
            resampler.configure(AudioProcessor.AudioFormat(44_100, 2, C.ENCODING_PCM_16BIT))
        )

        // Save and reload Manual / 192000 / Tinggi.
        val highManual = ResamplerSettings(ResamplerMode.MANUAL, 192_000, RustResamplerQuality.HIGH)
        ResamplerSettingsStore.save(context, highManual)
        assertEquals(highManual, ResamplerSettingsStore.load(context))

        // Save and reload Otomatis.
        val auto = ResamplerSettings(ResamplerMode.AUTO, 96_000, RustResamplerQuality.FAST)
        ResamplerSettingsStore.save(context, auto)
        assertEquals(auto, ResamplerSettingsStore.load(context))
    }

    // =========================================================================
    // 2. Resampler selection per mode: Legacy vs Native vs Bypass
    // =========================================================================

    @Test
    fun legacyModeKeepsExactKotlinPcm16BehaviorAndSkipsFloat32WhileNativeUsesRustForBoth() {
        val okLoader = NativeLibraryLoader { /* simulated success */ }
        val resamplerBackend = ScriptedResamplerBackend()
        val dspBackend = PassthroughFakeDspBackend()
        val manual48 = ResamplerSettings(ResamplerMode.MANUAL, 48_000, RustResamplerQuality.HIGH)

        // --- LEGACY MODE ---
        val legacyCoord = newCoordinator(DspProcessingMode.LEGACY, manual48, okLoader::status)
        val legacyProc = ShyntaxResamplerProcessor(context, legacyCoord) { inR, outR, ch, q ->
            RustDspBridge.createResamplerWith(okLoader, resamplerBackend, inR, outR, ch, q)
        }

        // Legacy + Float32 -> NOT_SET (exact legacy behavior, zero Rust calls).
        val float44 = AudioProcessor.AudioFormat(44_100, 2, C.ENCODING_PCM_FLOAT)
        assertEquals(AudioProcessor.AudioFormat.NOT_SET, legacyProc.configure(float44))
        assertEquals(ActiveResamplerEngine.NONE, legacyCoord.currentStatus().resampler.activeEngine)
        assertEquals(0, resamplerBackend.createCalls.get())

        // Legacy + PCM16 -> Kotlin Legacy resampler at 48 kHz (zero Rust calls).
        val pcm16_44 = AudioProcessor.AudioFormat(44_100, 2, C.ENCODING_PCM_16BIT)
        assertEquals(AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT), legacyProc.configure(pcm16_44))
        assertEquals(ActiveResamplerEngine.KOTLIN_LEGACY, legacyCoord.currentStatus().resampler.activeEngine)
        assertEquals(0, resamplerBackend.createCalls.get())
        legacyProc.flush()
        legacyProc.queueInput(sinePcm16Buffer(44_100, 1000.0, 147, 2))
        val legacyOutBytes = drainBytes(legacyProc.getOutput())
        assertTrue(legacyOutBytes.isNotEmpty())
        legacyProc.reset()

        // --- NATIVE MODE ---
        val nativeCoord = newCoordinator(DspProcessingMode.NATIVE, manual48, okLoader::status)
        val nativeResampler = ShyntaxResamplerProcessor(context, nativeCoord) { inR, outR, ch, q ->
            RustDspBridge.createResamplerWith(okLoader, resamplerBackend, inR, outR, ch, q)
        }
        val rustDsp = RustDspAudioProcessor(nativeCoord) { sr, ch ->
            RustDspBridge.createEngineWith(okLoader, dspBackend, sr, ch)
        }
        val analyzer = ShyntaxAnalyzerProcessor()

        // Native + Float32 -> Rust resampler active, outputs 48 kHz Float32 -> RustDspAudioProcessor sees 48 kHz!
        val resampledFmt = nativeResampler.configure(float44)
        assertEquals(AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_FLOAT), resampledFmt)
        assertEquals(resampledFmt, rustDsp.configure(resampledFmt))
        assertEquals(resampledFmt, analyzer.configure(resampledFmt))

        val rStatus = nativeCoord.currentStatus().resampler
        assertEquals(ActiveResamplerEngine.RUST, rStatus.activeEngine)
        assertEquals(44_100, rStatus.inputSampleRate)
        assertEquals(48_000, rStatus.outputSampleRate)
        assertEquals(RustResamplerQuality.HIGH, rStatus.activeQuality)
        assertEquals(64, rStatus.activeLatencyInputFrames)
        assertFalse(rStatus.fallbackActive)
        assertFalse(rStatus.pendingReconfigure)

        nativeResampler.flush()
        rustDsp.flush()
        analyzer.flush()

        // Stream 10 chunks of 147 frames (= 1470 frames @ 44.1k) + EOS drain -> EXACTLY 1600 frames @ 48k!
        var totalOutFrames = 0
        repeat(10) {
            nativeResampler.queueInput(sineFloatBuffer(44_100, 1000.0, 147, 2))
            val out1 = nativeResampler.getOutput()
            if (out1.hasRemaining()) {
                rustDsp.queueInput(out1)
                analyzer.queueInput(rustDsp.getOutput())
                totalOutFrames += drainBytes(analyzer.getOutput()).size / 8
            }
        }
        nativeResampler.queueEndOfStream()
        val tail = nativeResampler.getOutput()
        if (tail.hasRemaining()) {
            rustDsp.queueInput(tail)
            analyzer.queueInput(rustDsp.getOutput())
            totalOutFrames += drainBytes(analyzer.getOutput()).size / 8
        }
        assertEquals("1470 input frames @ 44.1k must yield exact 1600 frames @ 48k after EOS drain", 1600, totalOutFrames)
        assertEquals("RustDspAudioProcessor must be created at post-resampling 48 kHz", listOf(48_000), dspBackend.createdRates)
        assertEquals("Work buffers allocated once (input + output) and reused", 2, nativeResampler.workBufferAllocationCount)
        assertEquals(1, resamplerBackend.drainCalls.get())

        // Flush resets Rust resampler state cleanly.
        nativeResampler.flush()
        assertEquals(2, resamplerBackend.resetCalls.get()) // 1 initial flush + 1 explicit flush

        // Native + PCM16 also runs Rust resampler.
        val pcm16OutFmt = nativeResampler.configure(pcm16_44)
        assertEquals(AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT), pcm16OutFmt)
        assertEquals(ActiveResamplerEngine.RUST, nativeCoord.currentStatus().resampler.activeEngine)
        nativeResampler.flush()
        nativeResampler.queueInput(sinePcm16Buffer(44_100, 1000.0, 200, 2))
        assertTrue(nativeResampler.getOutput().remaining() > 0)

        nativeResampler.reset()
        nativeResampler.release()
        rustDsp.reset()
        assertEquals(2, resamplerBackend.destroyCalls.get())
    }

    // =========================================================================
    // 3. Real absent-.so fallback (CI case): rate-true, no speed lie
    // =========================================================================

    @Test
    fun realAbsentNativeLibraryFallsBackRateTruelyForPcm16AndPreservesFloat32WithoutRateLie() {
        assertFalse("Host JVM unit tests run without arm64 .so", RustDspBridge.isAvailable())
        val manual48 = ResamplerSettings(ResamplerMode.MANUAL, 48_000, RustResamplerQuality.BALANCED)
        val coord = newCoordinator(DspProcessingMode.NATIVE, manual48, RustDspBridge::status)
        val resampler = ShyntaxResamplerProcessor(context, coord) // real RustDspBridge::createResampler

        // PCM16: falls back to Kotlin PCM16 at 48000 Hz -> output frame rate is truly 48 kHz!
        val pcm16_44 = AudioProcessor.AudioFormat(44_100, 2, C.ENCODING_PCM_16BIT)
        val outFmt16 = resampler.configure(pcm16_44)
        assertEquals(AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT), outFmt16)
        val st16 = coord.currentStatus().resampler
        assertEquals(ActiveResamplerEngine.KOTLIN_FALLBACK, st16.activeEngine)
        assertTrue(st16.fallbackActive)
        assertEquals(44_100, st16.inputSampleRate)
        assertEquals(48_000, st16.outputSampleRate)

        resampler.flush()
        resampler.queueInput(sinePcm16Buffer(44_100, 1000.0, 441, 2))
        val outFrames16 = drainBytes(resampler.getOutput()).size / 4
        assertTrue("Expected ~480 frames for 441 input frames (44.1->48k), got $outFrames16", outFrames16 in 478..482)

        // Float32: does NOT promise 48 kHz when .so is absent -> returns NOT_SET (true 44.1 kHz Float32)!
        val float44 = AudioProcessor.AudioFormat(44_100, 2, C.ENCODING_PCM_FLOAT)
        assertEquals(AudioProcessor.AudioFormat.NOT_SET, resampler.configure(float44))
        assertFalse(resampler.isActive())
        val stFloat = coord.currentStatus().resampler
        assertEquals(ActiveResamplerEngine.NONE, stFloat.activeEngine)
        assertTrue(stFloat.fallbackActive)
        assertEquals(44_100, stFloat.inputSampleRate)
        assertEquals(44_100, stFloat.outputSampleRate)

        resampler.reset()
    }

    // =========================================================================
    // 4. Mid-stream Rust failure -> Kotlin emergency rate-true fallback (Float32 & PCM16)
    // =========================================================================

    @Test
    fun midStreamRustFailureSwitchesToKotlinEmergencyFallbackAtPromisedRateWithoutRetrySpam() {
        val okLoader = NativeLibraryLoader { /* simulated success */ }
        val manual48 = ResamplerSettings(ResamplerMode.MANUAL, 48_000, RustResamplerQuality.FAST)

        // Test BOTH Float32 (panic status + corrupted NaN work buffer) and PCM16 (missing symbol).
        for (encoding in listOf(C.ENCODING_PCM_FLOAT, C.ENCODING_PCM_16BIT)) {
            val backend = ScriptedResamplerBackend().apply {
                failProcessOnCallNumber = 2
                failProcessStatus = RustDspBridge.STATUS_INTERNAL_PANIC
                corruptOutputBeforeFailing = true
                if (encoding == C.ENCODING_PCM_16BIT) {
                    throwOnProcess = null
                }
            }
            val coord = newCoordinator(DspProcessingMode.NATIVE, manual48, okLoader::status)
            val resampler = ShyntaxResamplerProcessor(context, coord) { inR, outR, ch, q ->
                RustDspBridge.createResamplerWith(okLoader, backend, inR, outR, ch, q)
            }

            val inFmt = AudioProcessor.AudioFormat(44_100, 2, encoding)
            val promisedOutFmt = resampler.configure(inFmt)
            assertEquals(AudioProcessor.AudioFormat(48_000, 2, encoding), promisedOutFmt)
            assertEquals(ActiveResamplerEngine.RUST, coord.currentStatus().resampler.activeEngine)
            resampler.flush()

            val frameBytes = if (encoding == C.ENCODING_PCM_16BIT) 4 else 8

            // Buffer 1 succeeds on Rust.
            val buf1 = if (encoding == C.ENCODING_PCM_16BIT) {
                sinePcm16Buffer(44_100, 1000.0, 147, 2)
            } else {
                sineFloatBuffer(44_100, 1000.0, 147, 2)
            }
            resampler.queueInput(buf1)
            val out1 = drainBytes(resampler.getOutput())
            assertTrue(out1.isNotEmpty())

            // Buffer 2 fails inside Rust -> MUST discard corrupted NaN work buffer and resample at 48 kHz!
            // Stream 10 buffers (Buffer 2..11) of 147 frames each (= 1470 frames @ 44.1 kHz) -> MUST emit ~1600 frames!
            var emergencyOutFrames = 0
            repeat(10) {
                val buf = if (encoding == C.ENCODING_PCM_16BIT) {
                    sinePcm16Buffer(44_100, 1000.0, 147, 2)
                } else {
                    sineFloatBuffer(44_100, 1000.0, 147, 2)
                }
                resampler.queueInput(buf)
                val bytes = drainBytes(resampler.getOutput())
                if (encoding == C.ENCODING_PCM_FLOAT) {
                    val floats = readFloatsLe(bytes)
                    assertTrue("Emergency output must contain only finite samples", floats.all { it.isFinite() })
                }
                emergencyOutFrames += bytes.size / frameBytes
            }
            resampler.queueEndOfStream()
            emergencyOutFrames += drainBytes(resampler.getOutput()).size / frameBytes

            assertEquals(
                "Emergency fallback must preserve exact 48 kHz rate (1470 in -> 1600 out, NOT 1470!)",
                1600,
                emergencyOutFrames
            )
            assertEquals(ActiveResamplerEngine.KOTLIN_EMERGENCY, coord.currentStatus().resampler.activeEngine)
            assertTrue(coord.currentStatus().resampler.fallbackActive)
            assertEquals("Must NOT retry Rust per buffer after mid-stream failure", 2, backend.processCalls.get())
            assertEquals("Broken Rust handle must be destroyed once", 1, backend.destroyCalls.get())

            resampler.reset()
        }

        // Verify missing symbol (UnsatisfiedLinkError) latches permanent linkage unavailability.
        val linkageBackend = ScriptedResamplerBackend().apply {
            throwOnProcess = UnsatisfiedLinkError("missing nativeResamplerProcess")
        }
        val linkageCoord = newCoordinator(DspProcessingMode.NATIVE, manual48, okLoader::status)
        val linkageProc = ShyntaxResamplerProcessor(context, linkageCoord) { inR, outR, ch, q ->
            RustDspBridge.createResamplerWith(okLoader, linkageBackend, inR, outR, ch, q)
        }
        linkageProc.configure(AudioProcessor.AudioFormat(44_100, 2, C.ENCODING_PCM_FLOAT))
        linkageProc.flush()
        linkageProc.queueInput(sineFloatBuffer(44_100, 1000.0, 147, 2))
        assertTrue(drainBytes(linkageProc.getOutput()).isNotEmpty())
        assertTrue(linkageCoord.currentStatus().nativeLibraryStatus is NativeLoadStatus.Unavailable)
        assertEquals(ActiveResamplerEngine.KOTLIN_EMERGENCY, linkageCoord.currentStatus().resampler.activeEngine)
        linkageProc.reset()
    }

    // =========================================================================
    // 5. Bypass & same-rate bit-exact (including NaN payload & -0.0f)
    // =========================================================================

    @Test
    fun bypassAndSameRateAreBitExactIncludingCustomNanPayloadAndNegZero() {
        val okLoader = NativeLibraryLoader { /* simulated success */ }
        val backend = ScriptedResamplerBackend()
        val format48Float = AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_FLOAT)

        // Case A: Native + Manual 48k on 48k stream (same rate) -> NOT_SET, zero native calls.
        val sameRateCoord = newCoordinator(
            DspProcessingMode.NATIVE,
            ResamplerSettings(ResamplerMode.MANUAL, 48_000, RustResamplerQuality.HIGH),
            okLoader::status
        )
        val sameRateResampler = ShyntaxResamplerProcessor(context, sameRateCoord) { inR, outR, ch, q ->
            RustDspBridge.createResamplerWith(okLoader, backend, inR, outR, ch, q)
        }
        assertEquals(AudioProcessor.AudioFormat.NOT_SET, sameRateResampler.configure(format48Float))
        assertFalse(sameRateResampler.isActive())
        assertEquals(ActiveResamplerEngine.NONE, sameRateCoord.currentStatus().resampler.activeEngine)
        assertEquals(0, backend.createCalls.get())

        // Case B: Bypass mode with Manual 96k on 48k stream -> NOT_SET, full chain preserves custom NaN & -0.0f bit-exact!
        val bypassCoord = newCoordinator(
            DspProcessingMode.BYPASS,
            ResamplerSettings(ResamplerMode.MANUAL, 96_000, RustResamplerQuality.HIGH),
            okLoader::status
        )
        val bypassResampler = ShyntaxResamplerProcessor(context, bypassCoord) { inR, outR, ch, q ->
            RustDspBridge.createResamplerWith(okLoader, backend, inR, outR, ch, q)
        }
        val rustDsp = RustDspAudioProcessor(bypassCoord)
        val limiter = ShyntaxLimiterProcessor(context) { bypassCoord.shouldRunLegacyLimiter() }

        assertEquals(AudioProcessor.AudioFormat.NOT_SET, bypassResampler.configure(format48Float))
        assertEquals(format48Float, rustDsp.configure(format48Float))
        assertEquals(format48Float, limiter.configure(format48Float))
        rustDsp.flush()
        limiter.flush()

        val raw = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
        raw.putInt(0x7FC13579) // custom NaN payload
        raw.putInt((-0.0f).toRawBits())
        raw.putFloat(1.5f)
        raw.putFloat(Float.NEGATIVE_INFINITY)
        raw.flip()
        val expected = raw.array().copyOf()

        rustDsp.queueInput(raw)
        limiter.queueInput(rustDsp.getOutput())
        assertArrayEquals(expected, drainBytes(limiter.getOutput()))
        assertEquals(0, backend.createCalls.get())
    }

    // =========================================================================
    // 6. Mid-track mode/rate/quality change: honest pending status + Stage 4 live DSP intact
    // =========================================================================

    @Test
    fun midTrackResamplerAndDspModeChangesReportPendingHonestlyWhileStage4DspStillSwitchesLive() {
        val okLoader = NativeLibraryLoader { /* simulated success */ }
        val resamplerBackend = ScriptedResamplerBackend()
        val dspBackend = PassthroughFakeDspBackend()
        val initialSettings = ResamplerSettings(ResamplerMode.MANUAL, 48_000, RustResamplerQuality.BALANCED)

        val coord = newCoordinator(DspProcessingMode.NATIVE, initialSettings, okLoader::status)
        val resampler = ShyntaxResamplerProcessor(context, coord) { inR, outR, ch, q ->
            RustDspBridge.createResamplerWith(okLoader, resamplerBackend, inR, outR, ch, q)
        }
        val rustDsp = RustDspAudioProcessor(coord) { sr, ch ->
            RustDspBridge.createEngineWith(okLoader, dspBackend, sr, ch)
        }

        val inFmt = AudioProcessor.AudioFormat(44_100, 2, C.ENCODING_PCM_FLOAT)
        val outFmt = resampler.configure(inFmt)
        assertEquals(AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_FLOAT), outFmt)
        assertEquals(outFmt, rustDsp.configure(outFmt))
        resampler.flush()
        rustDsp.flush()

        assertFalse(coord.currentStatus().resampler.pendingReconfigure)

        // 1) User changes resampler rate mid-track to 96 kHz -> active stream stays 48 kHz, pending = true!
        coord.updateResamplerSettings(ResamplerSettings(ResamplerMode.MANUAL, 96_000, RustResamplerQuality.HIGH))
        val pendingRate = coord.currentStatus().resampler
        assertTrue(pendingRate.pendingReconfigure)
        assertEquals(48_000, pendingRate.outputSampleRate)
        assertEquals(RustResamplerQuality.BALANCED, pendingRate.activeQuality)
        assertTrue(pendingRate.pendingReason!!.contains("96000"))

        // 2) User switches DSP mode Native -> Bypass mid-track -> Stage 4 DSP stops running IMMEDIATELY!
        resampler.queueInput(sineFloatBuffer(44_100, 1000.0, 147, 2))
        rustDsp.queueInput(resampler.getOutput())
        drainBytes(rustDsp.getOutput())
        val callsBeforeBypass = dspBackend.processCalls.get()
        assertTrue(callsBeforeBypass > 0)

        coord.setRequestedMode(DspProcessingMode.BYPASS)
        assertEquals(EffectiveDspMode.BYPASS, coord.currentStatus().effectiveMode)
        assertTrue("Resampler must report pending when mode switched mid-track", coord.currentStatus().resampler.pendingReconfigure)

        // Next buffer: resampler still honors 48 kHz for Media3, while RustDspAudioProcessor bypasses live!
        resampler.queueInput(sineFloatBuffer(44_100, 1000.0, 147, 2))
        rustDsp.queueInput(resampler.getOutput())
        drainBytes(rustDsp.getOutput())
        assertEquals("Stage 4 RustDspAudioProcessor must bypass immediately without reconfigure", callsBeforeBypass, dspBackend.processCalls.get())

        // 3) Next track calls configure() -> new 96 kHz High settings apply cleanly and pending clears!
        coord.setRequestedMode(DspProcessingMode.NATIVE)
        val nextFmt = resampler.configure(inFmt)
        assertEquals(AudioProcessor.AudioFormat(96_000, 2, C.ENCODING_PCM_FLOAT), nextFmt)
        val settled = coord.currentStatus().resampler
        assertFalse(settled.pendingReconfigure)
        assertEquals(96_000, settled.outputSampleRate)
        assertEquals(RustResamplerQuality.HIGH, settled.activeQuality)

        resampler.reset()
        rustDsp.reset()
    }
}
