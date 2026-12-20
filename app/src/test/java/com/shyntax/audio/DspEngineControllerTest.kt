package com.shyntax.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Pure JVM unit tests for Stage 4 core building blocks:
 * - [PcmFormatConverter] exhaustive PCM16 <-> Float32 round-trip, extremes, clipping, rounding
 * - [DspRoutingDecision] pure mode/fallback/no-double-effect policy matrix
 * - [DspEngineCoordinator] structural handoff with [AudioEffectsController]
 * - [DspParameterMailbox] lock-free atomic snapshot consistency under concurrency
 * - [RustDspEngine] lock-free handle pinning during concurrent process & close
 */
class DspEngineControllerTest {

    private class FakeEqHandle(val sessionId: Int) : EqEffectHandle {
        var releaseCount = 0
        var lastPreamp = 0f
        var lastEnabled = false
        override fun setPreamp(gainDb: Float) { lastPreamp = gainDb }
        override fun applyGraphic(values: List<Float>, bandCount: Int) {}
        override fun applyParametric(frequencies: List<Float>, gains: List<Float>, qs: List<Float>) {}
        override fun applyTreble(gainDb: Int) {}
        override fun setEnabled(enabled: Boolean) { lastEnabled = enabled }
        override fun release() { releaseCount++ }
    }

    private class FakeDspHandle(val sessionId: Int) : DspEffectHandle {
        var releaseCount = 0
        var lastBass = 0
        override fun apply(bassPercent: Int, widthPercent: Int, loudnessMb: Int) { lastBass = bassPercent }
        override fun applyReverb(settings: ReverbSettings) {}
        override fun release() { releaseCount++ }
    }

    // =========================================================================
    // 1. PCM16 <-> Float32 conversion (exhaustive round-trip, rounding, clipping)
    // =========================================================================

    @Test
    fun pcm16Float32RoundTripIsBitExactForAll65536ShortValues() {
        assertEquals(-1.0f, PcmFormatConverter.pcm16ToFloat32(Short.MIN_VALUE), 0f)
        assertEquals(0.0f, PcmFormatConverter.pcm16ToFloat32(0), 0f)
        assertEquals(32767.0f / 32768.0f, PcmFormatConverter.pcm16ToFloat32(Short.MAX_VALUE), 0f)

        for (raw in Short.MIN_VALUE.toInt()..Short.MAX_VALUE.toInt()) {
            val original = raw.toShort()
            val asFloat = PcmFormatConverter.pcm16ToFloat32(original)
            assertTrue("Converted float must stay in [-1.0, 1.0)", asFloat >= -1.0f && asFloat < 1.0f)
            val roundTripped = PcmFormatConverter.float32ToPcm16(asFloat)
            assertEquals("Round-trip mismatch for PCM16 sample $raw", original, roundTripped)
        }

        // Verify zero-allocation ByteBuffer LE <-> native Float32 path matches exact values.
        val testShorts = shortArrayOf(Short.MIN_VALUE, -16384, -1, 0, 1, 16384, Short.MAX_VALUE)
        val inBuf = ByteBuffer.allocate(testShorts.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        testShorts.forEach { inBuf.putShort(it) }
        inBuf.flip()

        val work = ByteBuffer.allocateDirect(testShorts.size * 4).order(ByteOrder.nativeOrder())
        PcmFormatConverter.pcm16LeBytesToFloat32Native(inBuf, 0, work, testShorts.size)

        assertEquals(-1.0f, work.getFloat(0), 0f)
        assertEquals(-0.5f, work.getFloat(4), 0f)
        assertEquals(0.0f, work.getFloat(12), 0f)
        assertEquals(0.5f, work.getFloat(20), 0f)
        assertEquals(32767f / 32768f, work.getFloat(24), 0f)

        val outBuf = ByteBuffer.allocate(testShorts.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        PcmFormatConverter.float32NativeToPcm16LeBytes(work, outBuf, testShorts.size)
        outBuf.flip()
        for (expected in testShorts) {
            assertEquals(expected, outBuf.short)
        }
    }

    @Test
    fun float32ToPcm16HandlesExtremesClippingRoundingAndNonFiniteSamples() {
        // Non-finite safety.
        assertEquals(0.toShort(), PcmFormatConverter.float32ToPcm16(Float.NaN))
        assertEquals(Short.MAX_VALUE, PcmFormatConverter.float32ToPcm16(Float.POSITIVE_INFINITY))
        assertEquals(Short.MIN_VALUE, PcmFormatConverter.float32ToPcm16(Float.NEGATIVE_INFINITY))

        // Full-scale and overshoot clipping.
        assertEquals(Short.MAX_VALUE, PcmFormatConverter.float32ToPcm16(1.0f))
        assertEquals(Short.MAX_VALUE, PcmFormatConverter.float32ToPcm16(1.5f))
        assertEquals(Short.MAX_VALUE, PcmFormatConverter.float32ToPcm16(100.0f))
        assertEquals(Short.MIN_VALUE, PcmFormatConverter.float32ToPcm16(-1.0f))
        assertEquals(Short.MIN_VALUE, PcmFormatConverter.float32ToPcm16(-1.5f))
        assertEquals(Short.MIN_VALUE, PcmFormatConverter.float32ToPcm16(-100.0f))

        // Zero and negative zero.
        assertEquals(0.toShort(), PcmFormatConverter.float32ToPcm16(0.0f))
        assertEquals(0.toShort(), PcmFormatConverter.float32ToPcm16(-0.0f))

        // Symmetric round-half-away-from-zero and double-precision sub-half ULP guard.
        val halfLsb = 0.5f / 32768.0f
        val justBelowHalfLsb = Float.fromBits(halfLsb.toRawBits() - 1)
        assertEquals(1.toShort(), PcmFormatConverter.float32ToPcm16(halfLsb))
        assertEquals((-1).toShort(), PcmFormatConverter.float32ToPcm16(-halfLsb))
        assertEquals(0.toShort(), PcmFormatConverter.float32ToPcm16(justBelowHalfLsb))
        assertEquals(0.toShort(), PcmFormatConverter.float32ToPcm16(-justBelowHalfLsb))

        val oneAndHalfLsb = 1.5f / 32768.0f
        val justBelowOneAndHalf = Float.fromBits(oneAndHalfLsb.toRawBits() - 1)
        assertEquals(2.toShort(), PcmFormatConverter.float32ToPcm16(oneAndHalfLsb))
        assertEquals(1.toShort(), PcmFormatConverter.float32ToPcm16(justBelowOneAndHalf))
        assertEquals((-2).toShort(), PcmFormatConverter.float32ToPcm16(-oneAndHalfLsb))
        assertEquals((-1).toShort(), PcmFormatConverter.float32ToPcm16(-justBelowOneAndHalf))

        // Just below +1.0f rounds to +32768 and clamps cleanly to Short.MAX_VALUE (32767).
        val justBelowOne = Float.fromBits(1.0f.toRawBits() - 1)
        assertEquals(Short.MAX_VALUE, PcmFormatConverter.float32ToPcm16(justBelowOne))
        assertEquals(Short.MIN_VALUE, PcmFormatConverter.float32ToPcm16(-justBelowOne))
    }

    // =========================================================================
    // 2. Pure routing policy & structural no-double-effect invariants
    // =========================================================================

    @Test
    fun routingDecisionEnforcesStructuralNoDoubleEffectsAcrossAllModesAndFailureStates() {
        val libStates: List<NativeLoadStatus?> = listOf(
            null,
            NativeLoadStatus.Available,
            NativeLoadStatus.Unavailable("UnsatisfiedLinkError: missing .so")
        )

        for (mode in DspProcessingMode.entries) {
            for (lib in libStates) {
                for (configured in listOf(false, true)) {
                    for (supported in listOf(false, true)) {
                        for (failed in listOf(false, true)) {
                            val policy = DspRoutingDecision.resolve(
                                requestedMode = mode,
                                nativeLibraryStatus = lib,
                                streamConfigured = configured,
                                formatSupported = supported,
                                formatDescription = "48000 Hz • 2 ch • 16-bit PCM",
                                sessionNativeFailed = failed,
                                sessionFailureReason = if (failed) "panic" else null
                            )

                            // Structural anti-double-effect invariants MUST hold universally.
                            assertFalse(
                                "Rust DSP and legacy limiter must NEVER both run ($policy)",
                                policy.runRustDsp && policy.runLegacyLimiter
                            )
                            assertFalse(
                                "Rust DSP and legacy Android EQ must NEVER both run ($policy)",
                                policy.runRustDsp && policy.attachLegacyEq
                            )
                            assertFalse(
                                "Rust DSP and legacy Android DSP must NEVER both run ($policy)",
                                policy.runRustDsp && policy.attachLegacyDsp
                            )

                            when (policy.effectiveMode) {
                                EffectiveDspMode.BYPASS -> {
                                    assertFalse(policy.runRustDsp)
                                    assertFalse(policy.runLegacyLimiter)
                                    assertFalse(policy.attachLegacyEq)
                                    assertFalse(policy.attachLegacyDsp)
                                    assertFalse(policy.fallbackActive)
                                }

                                EffectiveDspMode.NATIVE -> {
                                    assertTrue(policy.runRustDsp)
                                    assertFalse(policy.runLegacyLimiter)
                                    assertFalse(policy.attachLegacyEq)
                                    assertFalse(policy.attachLegacyDsp)
                                    assertFalse(policy.fallbackActive)
                                }

                                EffectiveDspMode.LEGACY -> {
                                    assertFalse(policy.runRustDsp)
                                    assertTrue(policy.runLegacyLimiter)
                                    assertTrue(policy.attachLegacyEq)
                                    assertTrue(policy.attachLegacyDsp)
                                    assertEquals(mode == DspProcessingMode.NATIVE, policy.fallbackActive)
                                }
                            }
                        }
                    }
                }
            }
        }

        // Verify specific fallback reasons are honest and non-blank.
        val missingLib = DspRoutingDecision.resolve(
            requestedMode = DspProcessingMode.NATIVE,
            nativeLibraryStatus = NativeLoadStatus.Unavailable("no shyntax_rust_dsp"),
            streamConfigured = true,
            formatSupported = true,
            formatDescription = "48000 Hz • 2 ch • 16-bit PCM",
            sessionNativeFailed = false,
            sessionFailureReason = null
        )
        assertEquals(EffectiveDspMode.LEGACY, missingLib.effectiveMode)
        assertTrue(missingLib.fallbackActive)
        assertTrue(missingLib.reason.contains("no shyntax_rust_dsp"))

        val unsupported24 = DspRoutingDecision.resolve(
            requestedMode = DspProcessingMode.NATIVE,
            nativeLibraryStatus = NativeLoadStatus.Available,
            streamConfigured = true,
            formatSupported = false,
            formatDescription = "96000 Hz • 2 ch • 24-bit packed PCM",
            sessionNativeFailed = false,
            sessionFailureReason = null
        )
        assertEquals(EffectiveDspMode.LEGACY, unsupported24.effectiveMode)
        assertTrue(unsupported24.fallbackActive)
        assertTrue(unsupported24.reason.contains("24-bit packed PCM"))
    }

    // =========================================================================
    // 3. Coordinator + AudioEffectsController handoff & fallback recovery
    // =========================================================================

    @Test
    fun coordinatorSwitchesLegacyNativeBypassAndRestoresLegacyEffectsOnFallbackWithoutDoubleAttach() {
        val createdEq = mutableListOf<FakeEqHandle>()
        val createdDsp = mutableListOf<FakeDspHandle>()
        val activeSettings = AudioEffectSettings(
            bass = 50,
            width = 40,
            eqEnabled = true,
            eqPreamp = 3.0f
        )
        val effects = AudioEffectsController(
            initialSettings = activeSettings,
            eqFactory = { sid -> FakeEqHandle(sid).also { createdEq.add(it) } },
            dspFactory = { sid -> FakeDspHandle(sid).also { createdDsp.add(it) } }
        )
        effects.updateSession(77)

        val coordinator = DspEngineCoordinator(
            effectsController = effects,
            initialMode = DspProcessingMode.LEGACY,
            initialSettings = activeSettings,
            initialLimiterEnabled = true,
            nativeStatusProvider = { NativeLoadStatus.Available },
            publishGlobalState = false,
            postToMain = { it() }
        )

        // Legacy mode: Android EQ & DSP attached, legacy limiter allowed.
        assertTrue(effects.isEqAttached)
        assertTrue(effects.isDspAttached)
        assertTrue(coordinator.shouldRunLegacyLimiter())
        assertFalse(coordinator.canRunNative())
        assertEquals(1, createdEq.size)
        assertEquals(1, createdDsp.size)

        // Switch to Native: Android EQ & DSP detach immediately, Kotlin limiter yields.
        coordinator.onFormatConfigured(48_000, 2, 4, "32-bit Float PCM", supported = true)
        coordinator.setRequestedMode(DspProcessingMode.NATIVE)

        assertEquals(EffectiveDspMode.NATIVE, coordinator.currentPolicy().effectiveMode)
        assertTrue(coordinator.canRunNative())
        assertFalse(coordinator.shouldRunLegacyLimiter())
        assertFalse("Legacy Android EQ must detach when Native is active", effects.isEqAttached)
        assertFalse("Legacy Android DSP must detach when Native is active", effects.isDspAttached)
        assertEquals(1, createdEq[0].releaseCount)
        assertEquals(1, createdDsp[0].releaseCount)

        // User edits EQ preamp while in Native: settings stay in single source of truth without re-attaching legacy EQ.
        coordinator.updateSettings(activeSettings.copy(eqPreamp = 5.5f, bass = 80))
        assertFalse(effects.isEqAttached)
        assertEquals(5.5f, coordinator.mailbox.current().rustParams.preampDb, 1e-6f)

        // Mid-stream transient native failure -> falls back to Legacy and re-attaches EQ/DSP with latest settings!
        coordinator.reportNativeFailureFromAudioThread("nativeProcess error -10", permanentLinkage = false)
        assertEquals(EffectiveDspMode.LEGACY, coordinator.currentPolicy().effectiveMode)
        assertTrue(coordinator.currentPolicy().fallbackActive)
        assertFalse(coordinator.canRunNative())
        assertTrue(coordinator.shouldRunLegacyLimiter())
        assertTrue("Legacy Android EQ must re-attach on fallback", effects.isEqAttached)
        assertTrue("Legacy Android DSP must re-attach on fallback", effects.isDspAttached)
        assertEquals(2, createdEq.size)
        assertEquals(2, createdDsp.size)
        assertEquals(5.5f, createdEq[1].lastPreamp, 1e-6f)
        assertEquals(80, createdDsp[1].lastBass)

        // Switching to Bypass detaches legacy effects and disables limiter.
        coordinator.setRequestedMode(DspProcessingMode.BYPASS)
        assertEquals(EffectiveDspMode.BYPASS, coordinator.currentPolicy().effectiveMode)
        assertFalse(effects.isEqAttached)
        assertFalse(effects.isDspAttached)
        assertFalse(coordinator.shouldRunLegacyLimiter())
        assertFalse(coordinator.canRunNative())

        // Explicit user switch back to Native clears transient failure.
        coordinator.setRequestedMode(DspProcessingMode.NATIVE)
        assertEquals(EffectiveDspMode.NATIVE, coordinator.currentPolicy().effectiveMode)
        assertTrue(coordinator.canRunNative())

        // Permanent linkage error (missing symbol) stays permanently latched even after explicit retry or refresh.
        coordinator.reportNativeFailureFromAudioThread("UnsatisfiedLinkError: nativeProcess", permanentLinkage = true)
        assertEquals(EffectiveDspMode.LEGACY, coordinator.currentPolicy().effectiveMode)
        assertTrue(effects.isEqAttached)

        coordinator.setRequestedMode(DspProcessingMode.LEGACY)
        coordinator.setRequestedMode(DspProcessingMode.NATIVE)
        assertEquals(EffectiveDspMode.LEGACY, coordinator.currentPolicy().effectiveMode)
        assertTrue(coordinator.currentPolicy().fallbackActive)
        assertTrue(coordinator.currentStatus().nativeLibraryStatus is NativeLoadStatus.Unavailable)

        coordinator.refreshNativeStatus()
        assertTrue(coordinator.currentStatus().nativeLibraryStatus is NativeLoadStatus.Unavailable)
        assertEquals(EffectiveDspMode.LEGACY, coordinator.currentPolicy().effectiveMode)
    }

    // =========================================================================
    // 4. Lock-free parameter mailbox atomic snapshot consistency
    // =========================================================================

    @Test
    fun mailboxPublishesAtomicMonotonicSnapshotsUnderConcurrentWritersAndReaders() {
        val mailbox = DspParameterMailbox(
            initialMode = DspProcessingMode.LEGACY,
            initialSettings = AudioEffectSettings(eqEnabled = true, eqPreamp = 0f),
            initialLimiterEnabled = false
        )

        // Verify EQ disabled zeros preamp in rustParams (matching legacy AudioEffectsController).
        val eqOff = mailbox.updateSettings(AudioEffectSettings(eqEnabled = false, eqPreamp = 6.0f))
        assertEquals(0.0f, eqOff.rustParams.preampDb, 0f)
        assertFalse(eqOff.rustParams.eqEnabled)

        val profiles = listOf(
            Triple(DspProcessingMode.NATIVE, AudioEffectSettings(eqEnabled = true, eqPreamp = 4.0f, eqLevels = List(31) { 4.0f }, width = 50), true),
            Triple(DspProcessingMode.LEGACY, AudioEffectSettings(eqEnabled = true, eqPreamp = -3.0f, eqLevels = List(31) { -3.0f }, width = 20), false),
            Triple(DspProcessingMode.BYPASS, AudioEffectSettings(eqEnabled = true, eqPreamp = 6.0f, eqLevels = List(31) { 6.0f }, width = 90), true),
            Triple(DspProcessingMode.NATIVE, AudioEffectSettings(eqEnabled = true, eqPreamp = -6.0f, eqLevels = List(31) { -6.0f }, width = 0), false)
        )

        val stop = AtomicBoolean(false)
        val failure = AtomicReference<Throwable?>(null)
        val executor = Executors.newFixedThreadPool(4)
        val startGate = CountDownLatch(1)
        val writersDone = CountDownLatch(2)
        val readersDone = CountDownLatch(2)

        try {
            // 2 writer threads publishing complete atomic profiles.
            repeat(2) { writerIdx ->
                executor.execute {
                    try {
                        startGate.await(5, TimeUnit.SECONDS)
                        for (iter in 0 until 2_000) {
                            val (mode, settings, limiter) = profiles[(iter + writerIdx) % profiles.size]
                            mailbox.updateAll(mode, settings, limiter)
                        }
                    } catch (t: Throwable) {
                        failure.compareAndSet(null, t)
                    } finally {
                        writersDone.countDown()
                    }
                }
            }

            // 2 reader threads simulating the audio thread verifying zero torn snapshots & monotonic versions.
            repeat(2) {
                executor.execute {
                    try {
                        startGate.await(5, TimeUnit.SECONDS)
                        var prevVersion = 0L
                        while (!stop.get()) {
                            val snap = mailbox.current()
                            assertTrue("Version must never go backwards", snap.version >= prevVersion)
                            prevVersion = snap.version

                            // Every field inside rustParams must match the accompanying settings/mode/limiter atomically.
                            assertEquals(snap.requestedMode == DspProcessingMode.NATIVE, snap.rustParams.enabled)
                            assertEquals(snap.limiterEnabled, snap.rustParams.limiterEnabled)
                            assertEquals(snap.settings.eqEnabled, snap.rustParams.eqEnabled)
                            val expectedPreamp = if (snap.settings.eqEnabled) snap.settings.eqPreamp else 0f
                            assertEquals(expectedPreamp, snap.rustParams.preampDb, 0f)
                            assertEquals(snap.settings.width / 100f, snap.rustParams.stereoWidth, 1e-6f)
                            if (snap.settings.eqEnabled) {
                                // In all our profiles, all 31 bands match eqPreamp -> proves no torn band array!
                                for (g in snap.rustParams.graphicGainsDb) {
                                    assertEquals(snap.settings.eqPreamp, g, 0f)
                                }
                            }
                        }
                    } catch (t: Throwable) {
                        failure.compareAndSet(null, t)
                    } finally {
                        readersDone.countDown()
                    }
                }
            }

            startGate.countDown()
            assertTrue(writersDone.await(10, TimeUnit.SECONDS))
            stop.set(true)
            assertTrue(readersDone.await(10, TimeUnit.SECONDS))
        } finally {
            stop.set(true)
            executor.shutdownNow()
        }

        val err = failure.get()
        if (err != null) {
            throw AssertionError("Concurrent mailbox test failed", err)
        }
        assertTrue("Mailbox version should have advanced by all 4000 writes", mailbox.current().version >= 4_002L)
    }

    // =========================================================================
    // 5. Lock-free handle pinning on RustDspEngine (process vs concurrent close)
    // =========================================================================

    @Test
    fun rustDspEngineLockFreeCloseDefersDestroyUntilInFlightProcessCompletes() {
        val enteredProcess = CountDownLatch(1)
        val allowProcessExit = CountDownLatch(1)
        val destroyCalls = AtomicInteger(0)
        val destroyedDuringProcess = AtomicBoolean(false)

        val backend = object : RustDspBackend {
            override fun create(sampleRate: Int, channels: Int): Long = 777L
            override fun setEnabled(handle: Long, enabled: Boolean): Int = RustDspBridge.STATUS_OK
            override fun setGain(handle: Long, gain: Float): Int = RustDspBridge.STATUS_OK
            override fun applySnapshot(handle: Long, snapshot: ByteBuffer, byteLength: Int): Int = RustDspBridge.STATUS_OK
            override fun readMeter(handle: Long, outBuffer: ByteBuffer, byteLength: Int): Int = RustDspBridge.STATUS_OK
            override fun resetMeter(handle: Long): Int = RustDspBridge.STATUS_OK
            override fun resetState(handle: Long): Int = RustDspBridge.STATUS_OK
            override fun process(handle: Long, buffer: ByteBuffer, sampleCount: Int): Int {
                enteredProcess.countDown()
                allowProcessExit.await(5, TimeUnit.SECONDS)
                if (destroyCalls.get() > 0) {
                    destroyedDuringProcess.set(true)
                }
                return RustDspBridge.STATUS_OK
            }
            override fun destroy(handle: Long) {
                destroyCalls.incrementAndGet()
            }
        }

        val loader = NativeLibraryLoader { /* simulated success */ }
        val engine = RustDspBridge.createEngineWith(loader, backend, 48_000, 2)
        assertNotNull(engine)
        val live = engine!!

        val audioThread = Executors.newSingleThreadExecutor()
        try {
            val processStatusRef = AtomicInteger(Int.MIN_VALUE)
            val processFuture = audioThread.submit {
                val direct = ByteBuffer.allocateDirect(16).order(ByteOrder.nativeOrder())
                processStatusRef.set(live.process(direct, 4))
            }

            assertTrue(enteredProcess.await(5, TimeUnit.SECONDS))

            // Close from another thread while process() is actively inside native code.
            live.close()
            assertTrue("Engine must report closed immediately", live.isClosed)
            assertEquals("Handle MUST NOT be destroyed while process() is in flight", 0, destroyCalls.get())

            // New calls must be rejected immediately without touching backend.
            val otherBuf = ByteBuffer.allocateDirect(16).order(ByteOrder.nativeOrder())
            assertEquals(RustDspBridge.STATUS_INVALID_HANDLE, live.process(otherBuf, 4))

            // Let process() complete -> last exiting call destroys the handle exactly once.
            allowProcessExit.countDown()
            processFuture.get(5, TimeUnit.SECONDS)

            assertEquals(RustDspBridge.STATUS_OK, processStatusRef.get())
            assertFalse("Destroy must never race with active process()", destroyedDuringProcess.get())
            assertEquals("Destroy must run exactly once after in-flight process exits", 1, destroyCalls.get())

            // Repeated close remains idempotent.
            live.close()
            assertEquals(1, destroyCalls.get())
        } finally {
            allowProcessExit.countDown()
            audioThread.shutdownNow()
        }
    }

    // =========================================================================
    // 6. Stage A DSP effects handoff (no Android session effects in Native) & honest dialog status
    // =========================================================================

    @Test
    fun stageAEffectsStayInRustMailboxWithoutAttachingAndroidEffectsInNativeAndReturnInLegacy() {
        val createdEq = mutableListOf<FakeEqHandle>()
        val createdDsp = mutableListOf<FakeDspHandle>()
        val stageASettings = AudioEffectSettings(
            bass = 70,
            treble = 6,
            width = 50,
            loudness = 600,
            reverb = ReverbSettings(
                enabled = true,
                damp = 0.5f,
                filter = 0.35f,
                decay = 0.7f,
                preDelay = 0.15f,
                preDelayMix = 0.3f,
                size = 0.7f,
                mix = 0.5f
            ),
            eqEnabled = false,
            eqPreamp = 5.0f
        )

        val effects = AudioEffectsController(
            initialSettings = stageASettings,
            eqFactory = { sid -> FakeEqHandle(sid).also { createdEq.add(it) } },
            dspFactory = { sid -> FakeDspHandle(sid).also { createdDsp.add(it) } }
        )
        effects.updateSession(88)

        val coordinator = DspEngineCoordinator(
            effectsController = effects,
            initialMode = DspProcessingMode.NATIVE,
            initialSettings = stageASettings,
            initialLimiterEnabled = true,
            nativeStatusProvider = { NativeLoadStatus.Available },
            publishGlobalState = false,
            postToMain = { it() }
        )

        // Native active: Android session EQ & DSP MUST NOT attach even with all Stage A effects enabled.
        assertEquals(EffectiveDspMode.NATIVE, coordinator.currentPolicy().effectiveMode)
        assertFalse(effects.isEqAttached)
        assertFalse(effects.isDspAttached)

        // Mailbox zeroes preamp when eqEnabled=false, while preserving DSP-panel Bass/Treble/Loudness/Reverb.
        val rustParams = coordinator.mailbox.current().rustParams
        assertEquals(0.0f, rustParams.preampDb, 0f)
        assertEquals(0.70f, rustParams.bassBoost, 1e-6f)
        assertEquals(6.0f, rustParams.trebleDb, 1e-6f)
        assertEquals(600.0f, rustParams.loudnessMb, 1e-6f)
        assertEquals(stageASettings.reverb, rustParams.reverb)

        // Switching to Legacy re-attaches Android DSP (and EQ once eqEnabled=true) without duplicates.
        coordinator.setRequestedMode(DspProcessingMode.LEGACY)
        assertTrue(effects.isDspAttached)
        assertFalse(effects.isEqAttached)
        coordinator.updateSettings(stageASettings.copy(eqEnabled = true))
        assertTrue(effects.isEqAttached)
        assertEquals(1, createdEq.size)
        assertEquals(2, createdDsp.size) // 1 from pre-coordinator Legacy default, 1 on return to Legacy
    }

    @Test
    fun dialogStatusDescriptionsAreHonestAcrossNativeLegacyFallbackAndBypassModes() {
        val nativeStatus = DspRuntimeStatus(
            requestedMode = DspProcessingMode.NATIVE,
            effectiveMode = EffectiveDspMode.NATIVE,
            nativeLibraryStatus = NativeLoadStatus.Available,
            fallbackActive = false
        )
        assertTrue(nativeStatus.nativeEffectsSummary.contains("Bass"))
        assertTrue(nativeStatus.nativeEffectsSummary.contains("Treble"))
        assertTrue(nativeStatus.nativeEffectsSummary.contains("Loudness"))
        assertTrue(nativeStatus.nativeEffectsSummary.contains("Reverb"))
        assertTrue(nativeStatus.nativeEffectsSummary.contains("6 dtk"))
        assertNotNull(nativeStatus.hiResNativeNotice)
        assertTrue(nativeStatus.hiResNativeNotice!!.contains("sebelum limiter"))
        assertTrue(
            "Native notice must state that -1 dBFS peak capping applies when limiter is active",
            nativeStatus.hiResNativeNotice!!.contains("saat aktif")
        )
        assertFalse(
            "Native notice must not unconditionally imply peaks never exceed -1 dBFS when limiter is off",
            nativeStatus.hiResNativeNotice!!.contains("atau puncak melampaui -1 dBFS")
        )
        assertFalse(
            "Native DSP note must not falsely claim device-dependent Android effects",
            nativeStatus.dspPanelStatusNote.contains("bergantung pada implementasi")
        )
        assertTrue(nativeStatus.dspPanelStatusNote.contains("Rust"))
        assertFalse(
            "Native Reverb note must not claim Android built-in reverb",
            nativeStatus.reverbPanelStatusNote.contains("bawaan Android")
        )
        assertTrue(nativeStatus.reverbPanelStatusNote.contains("0,2–6,0 dtk"))

        val legacyStatus = DspRuntimeStatus(
            requestedMode = DspProcessingMode.LEGACY,
            effectiveMode = EffectiveDspMode.LEGACY,
            fallbackActive = false
        )
        assertNull(legacyStatus.hiResNativeNotice)
        assertTrue(legacyStatus.dspPanelStatusNote.contains("Mode Legacy"))
        assertTrue(legacyStatus.reverbPanelStatusNote.contains("bawaan Android"))

        val fallbackStatus = DspRuntimeStatus(
            requestedMode = DspProcessingMode.NATIVE,
            effectiveMode = EffectiveDspMode.LEGACY,
            nativeLibraryStatus = NativeLoadStatus.Unavailable("missing .so"),
            fallbackActive = true
        )
        assertTrue(fallbackStatus.nativeEffectsSummary.contains("fallback"))
        assertTrue(fallbackStatus.dspPanelStatusNote.contains("Fallback ke Legacy"))

        val bypassStatus = DspRuntimeStatus(
            requestedMode = DspProcessingMode.BYPASS,
            effectiveMode = EffectiveDspMode.BYPASS,
            fallbackActive = false
        )
        assertTrue(bypassStatus.nativeEffectsSummary.contains("bypass"))
        assertTrue(bypassStatus.dspPanelStatusNote.contains("Bypass"))
        assertTrue(bypassStatus.reverbPanelStatusNote.contains("Bypass"))
    }
}
