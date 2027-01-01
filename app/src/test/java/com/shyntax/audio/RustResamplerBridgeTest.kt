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

/**
 * Pure JVM unit tests for the Rust resampler bridge ([RustResamplerEngine],
 * [RustDspBridge.createResamplerWith]), [ResamplerMode]/[ResamplerSettings] defaults
 * (AUD-10), and [ResamplerPendingEvaluator].
 */
class RustResamplerBridgeTest {

    private class FakeResamplerBackend(
        private val nextHandle: Long = 88L,
        var throwLinkageError: Boolean = false
    ) : RustResamplerBackend {
        val createCalls = AtomicInteger(0)
        val latencyCalls = AtomicInteger(0)
        val maxOutCalls = AtomicInteger(0)
        val drainOutCalls = AtomicInteger(0)
        val resetCalls = AtomicInteger(0)
        val processCalls = AtomicInteger(0)
        val drainCalls = AtomicInteger(0)
        val destroyCalls = AtomicInteger(0)

        override fun create(inputRate: Int, outputRate: Int, channels: Int, qualityCode: Int): Long {
            createCalls.incrementAndGet()
            if (throwLinkageError) throw UnsatisfiedLinkError("missing nativeResamplerCreate")
            return nextHandle
        }

        override fun latencyInputFrames(handle: Long): Int {
            latencyCalls.incrementAndGet()
            if (throwLinkageError) throw UnsatisfiedLinkError("missing nativeResamplerLatencyInputFrames")
            return 32
        }

        override fun maxOutputFrames(handle: Long, inputFrames: Int): Int {
            maxOutCalls.incrementAndGet()
            if (throwLinkageError) throw UnsatisfiedLinkError("missing nativeResamplerMaxOutputFrames")
            return inputFrames
        }

        override fun drainOutputFrames(handle: Long): Int {
            drainOutCalls.incrementAndGet()
            if (throwLinkageError) throw UnsatisfiedLinkError("missing nativeResamplerDrainOutputFrames")
            return 4
        }

        override fun reset(handle: Long): Int {
            resetCalls.incrementAndGet()
            if (throwLinkageError) throw UnsatisfiedLinkError("missing nativeResamplerReset")
            return RustDspBridge.STATUS_OK
        }

        override fun process(
            handle: Long,
            inputBuffer: ByteBuffer,
            inputFrames: Int,
            outputBuffer: ByteBuffer,
            maxOutputFrames: Int
        ): Int {
            processCalls.incrementAndGet()
            if (throwLinkageError) throw UnsatisfiedLinkError("missing nativeResamplerProcess")
            return inputFrames.coerceAtMost(maxOutputFrames)
        }

        override fun drain(handle: Long, outputBuffer: ByteBuffer, maxOutputFrames: Int): Int {
            drainCalls.incrementAndGet()
            if (throwLinkageError) throw UnsatisfiedLinkError("missing nativeResamplerDrain")
            return 4.coerceAtMost(maxOutputFrames)
        }

        override fun destroy(handle: Long) {
            destroyCalls.incrementAndGet()
            if (throwLinkageError) throw UnsatisfiedLinkError("missing nativeResamplerDestroy")
        }
    }

    @Test
    fun createResamplerValidatesBoundsHandlesMissingLibraryAndValidatesBuffers() {
        val absentLoader = NativeLibraryLoader { throw UnsatisfiedLinkError("no .so") }
        val okLoader = NativeLibraryLoader { /* simulated success */ }
        val backend = FakeResamplerBackend(nextHandle = 404L)

        // Absent native library returns null without calling backend.
        assertNull(
            RustDspBridge.createResamplerWith(
                absentLoader, backend, 44_100, 48_000, 2, RustResamplerQuality.BALANCED
            )
        )
        assertEquals(0, backend.createCalls.get())

        // Out-of-range rates/channels rejected before JNI call.
        assertNull(RustDspBridge.createResamplerWith(okLoader, backend, 4_000, 48_000, 2, RustResamplerQuality.FAST))
        assertNull(RustDspBridge.createResamplerWith(okLoader, backend, 44_100, 500_000, 2, RustResamplerQuality.FAST))
        assertNull(RustDspBridge.createResamplerWith(okLoader, backend, 44_100, 48_000, 0, RustResamplerQuality.FAST))
        assertNull(RustDspBridge.createResamplerWith(okLoader, backend, 44_100, 48_000, 9, RustResamplerQuality.FAST))
        assertEquals(0, backend.createCalls.get())

        // Zero handle rejected cleanly.
        val zeroBackend = FakeResamplerBackend(nextHandle = 0L)
        assertNull(
            RustDspBridge.createResamplerWith(
                okLoader, zeroBackend, 44_100, 48_000, 2, RustResamplerQuality.HIGH
            )
        )
        assertEquals(1, zeroBackend.createCalls.get())

        // Valid handle validates buffer types, capacities, counts, and catches LinkageError.
        val engine = RustDspBridge.createResamplerWith(
            okLoader, backend, 44_100, 48_000, 2, RustResamplerQuality.BALANCED
        )
        assertNotNull(engine)
        val live = engine!!

        val heapBuf = ByteBuffer.allocate(32)
        val smallDirect = ByteBuffer.allocateDirect(8)
        val validDirect = ByteBuffer.allocateDirect(64).order(ByteOrder.nativeOrder())

        assertEquals(32, live.latencyInputFrames())
        assertEquals(4, live.maxOutputFrames(4))
        assertEquals(0, live.maxOutputFrames(0))
        assertEquals(RustDspBridge.STATUS_INVALID_SAMPLE_COUNT, live.maxOutputFrames(-1))
        assertEquals(4, live.drainOutputFrames())

        assertEquals(RustDspBridge.STATUS_NULL_BUFFER, live.process(null, 2, validDirect, 2))
        assertEquals(RustDspBridge.STATUS_NOT_DIRECT_BUFFER, live.process(heapBuf, 2, validDirect, 2))
        assertEquals(RustDspBridge.STATUS_BUFFER_TOO_SMALL, live.process(smallDirect, 4, validDirect, 4))
        assertEquals(RustDspBridge.STATUS_NULL_BUFFER, live.process(validDirect, 2, null, 2))
        assertEquals(RustDspBridge.STATUS_NOT_DIRECT_BUFFER, live.process(validDirect, 2, heapBuf, 2))
        assertEquals(RustDspBridge.STATUS_BUFFER_TOO_SMALL, live.process(validDirect, 2, smallDirect, 4))
        assertEquals(0, live.process(null, 0, null, 0))
        assertEquals(0, backend.processCalls.get())

        assertEquals(4, live.process(validDirect, 4, validDirect, 4))
        assertEquals(4, live.drain(validDirect, 4))
        assertEquals(RustDspBridge.STATUS_OK, live.reset())

        backend.throwLinkageError = true
        assertEquals(RustDspBridge.STATUS_NATIVE_UNAVAILABLE, live.latencyInputFrames())
        assertEquals(RustDspBridge.STATUS_NATIVE_UNAVAILABLE, live.maxOutputFrames(4))
        assertEquals(RustDspBridge.STATUS_NATIVE_UNAVAILABLE, live.drainOutputFrames())
        assertEquals(RustDspBridge.STATUS_NATIVE_UNAVAILABLE, live.process(validDirect, 4, validDirect, 4))
        assertEquals(RustDspBridge.STATUS_NATIVE_UNAVAILABLE, live.drain(validDirect, 4))
        assertEquals(RustDspBridge.STATUS_NATIVE_UNAVAILABLE, live.reset())

        live.close()
        assertTrue(live.isClosed)
        assertEquals(RustDspBridge.STATUS_INVALID_HANDLE, live.process(validDirect, 4, validDirect, 4))
        assertEquals(RustDspBridge.STATUS_INVALID_HANDLE, live.drain(validDirect, 4))
        assertEquals(1, backend.destroyCalls.get())
    }

    @Test
    fun rustResamplerEngineLockFreeCloseDefersDestroyUntilInFlightProcessCompletes() {
        val entered = CountDownLatch(1)
        val allowExit = CountDownLatch(1)
        val destroyCalls = AtomicInteger(0)
        val destroyedDuringProcess = AtomicBoolean(false)

        val backend = object : RustResamplerBackend {
            override fun create(inputRate: Int, outputRate: Int, channels: Int, qualityCode: Int): Long = 555L
            override fun latencyInputFrames(handle: Long): Int = 12
            override fun maxOutputFrames(handle: Long, inputFrames: Int): Int = inputFrames
            override fun drainOutputFrames(handle: Long): Int = 0
            override fun reset(handle: Long): Int = RustDspBridge.STATUS_OK
            override fun process(
                handle: Long,
                inputBuffer: ByteBuffer,
                inputFrames: Int,
                outputBuffer: ByteBuffer,
                maxOutputFrames: Int
            ): Int {
                entered.countDown()
                allowExit.await(5, TimeUnit.SECONDS)
                if (destroyCalls.get() > 0) destroyedDuringProcess.set(true)
                return inputFrames
            }
            override fun drain(handle: Long, outputBuffer: ByteBuffer, maxOutputFrames: Int): Int = 0
            override fun destroy(handle: Long) { destroyCalls.incrementAndGet() }
        }

        val okLoader = NativeLibraryLoader { /* simulated success */ }
        val engine = RustDspBridge.createResamplerWith(
            okLoader, backend, 44_100, 48_000, 2, RustResamplerQuality.FAST
        )!!

        val worker = Executors.newSingleThreadExecutor()
        try {
            val result = AtomicInteger(Int.MIN_VALUE)
            val future = worker.submit {
                val buf = ByteBuffer.allocateDirect(64).order(ByteOrder.nativeOrder())
                result.set(engine.process(buf, 4, buf, 4))
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))

            engine.close()
            assertTrue(engine.isClosed)
            assertEquals("Destroy must wait for in-flight process()", 0, destroyCalls.get())

            allowExit.countDown()
            future.get(5, TimeUnit.SECONDS)

            assertEquals(4, result.get())
            assertFalse(destroyedDuringProcess.get())
            assertEquals(1, destroyCalls.get())
            engine.close()
            assertEquals(1, destroyCalls.get())
        } finally {
            allowExit.countDown()
            worker.shutdownNow()
        }
    }

    @Test
    fun pendingEvaluatorFlagsOnlyRealReconfigureNeedsAndNeverFalseAlarms() {
        // 1. Not configured yet -> never pending.
        val idle = ResamplerPendingEvaluator.evaluate(
            configured = false,
            activeEngine = ActiveResamplerEngine.NONE,
            inputSampleRate = 0,
            outputSampleRate = 0,
            activeQuality = null,
            activePcmEncoding = 0,
            requestedDspMode = DspProcessingMode.NATIVE,
            requestedSettings = ResamplerSettings(ResamplerMode.MANUAL, 96_000, RustResamplerQuality.HIGH),
            nativeLibraryAvailable = true
        )
        assertFalse(idle.pending)

        // 2. Active Rust 44.1 -> 48k Balanced; changing rate to 96k or quality to High flags pending.
        val rateChange = ResamplerPendingEvaluator.evaluate(
            configured = true,
            activeEngine = ActiveResamplerEngine.RUST,
            inputSampleRate = 44_100,
            outputSampleRate = 48_000,
            activeQuality = RustResamplerQuality.BALANCED,
            activePcmEncoding = 4, // Float32
            requestedDspMode = DspProcessingMode.NATIVE,
            requestedSettings = ResamplerSettings(ResamplerMode.MANUAL, 96_000, RustResamplerQuality.BALANCED),
            nativeLibraryAvailable = true
        )
        assertTrue(rateChange.pending)
        assertTrue(rateChange.reason!!.contains("96000"))

        val qualityChange = ResamplerPendingEvaluator.evaluate(
            configured = true,
            activeEngine = ActiveResamplerEngine.RUST,
            inputSampleRate = 44_100,
            outputSampleRate = 48_000,
            activeQuality = RustResamplerQuality.BALANCED,
            activePcmEncoding = 4,
            requestedDspMode = DspProcessingMode.NATIVE,
            requestedSettings = ResamplerSettings(ResamplerMode.MANUAL, 48_000, RustResamplerQuality.HIGH),
            nativeLibraryAvailable = true
        )
        assertTrue(qualityChange.pending)
        assertTrue(qualityChange.reason!!.contains("Tinggi"))

        // 3. Switching Legacy -> Native mid-track on Float32 with Manual 48k flags pending.
        val legacyFloatToNative = ResamplerPendingEvaluator.evaluate(
            configured = true,
            activeEngine = ActiveResamplerEngine.NONE,
            inputSampleRate = 44_100,
            outputSampleRate = 44_100,
            activeQuality = null,
            activePcmEncoding = 4, // Float32 (bypassed in Legacy)
            requestedDspMode = DspProcessingMode.NATIVE,
            requestedSettings = ResamplerSettings(ResamplerMode.MANUAL, 48_000, RustResamplerQuality.BALANCED),
            nativeLibraryAvailable = true
        )
        assertTrue(legacyFloatToNative.pending)

        // 4. Switching Nonaktif <-> Otomatis (both bypass) does NOT false-alarm.
        val offToAuto = ResamplerPendingEvaluator.evaluate(
            configured = true,
            activeEngine = ActiveResamplerEngine.NONE,
            inputSampleRate = 44_100,
            outputSampleRate = 44_100,
            activeQuality = null,
            activePcmEncoding = 2,
            requestedDspMode = DspProcessingMode.NATIVE,
            requestedSettings = ResamplerSettings(ResamplerMode.AUTO, 96_000, RustResamplerQuality.HIGH),
            nativeLibraryAvailable = true
        )
        assertFalse(offToAuto.pending)

        // 5. Same-rate Manual 48k on 48k stream switching Legacy <-> Native does NOT false-alarm.
        val sameRateSwitch = ResamplerPendingEvaluator.evaluate(
            configured = true,
            activeEngine = ActiveResamplerEngine.NONE,
            inputSampleRate = 48_000,
            outputSampleRate = 48_000,
            activeQuality = null,
            activePcmEncoding = 4,
            requestedDspMode = DspProcessingMode.NATIVE,
            requestedSettings = ResamplerSettings(ResamplerMode.MANUAL, 48_000, RustResamplerQuality.HIGH),
            nativeLibraryAvailable = true
        )
        assertFalse(sameRateSwitch.pending)
    }

    @Test
    fun singleDefaultSourceResolvesAud10AndNormalizesValues() {
        assertEquals(ResamplerMode.OFF, ResamplerMode.DEFAULT)
        assertEquals("Nonaktif", ResamplerMode.DEFAULT.storageKey)
        assertEquals(48_000, ResamplerSettings.DEFAULT.targetRate)
        assertEquals(RustResamplerQuality.BALANCED, ResamplerSettings.DEFAULT.quality)
        assertEquals(ResamplerMode.OFF, ResamplerMode.fromStorageKey(null))
        assertEquals(ResamplerMode.OFF, ResamplerMode.fromStorageKey("unknown"))
        assertEquals(ResamplerMode.AUTO, ResamplerMode.fromStorageKey("Otomatis"))
        assertEquals(ResamplerMode.MANUAL, ResamplerMode.fromStorageKey("Manual"))
        assertEquals(RustResamplerQuality.FAST, RustResamplerQuality.fromStorageKey("Cepat"))
        assertEquals(RustResamplerQuality.BALANCED, RustResamplerQuality.fromStorageKey("Seimbang"))
        assertEquals(RustResamplerQuality.HIGH, RustResamplerQuality.fromStorageKey("Tinggi"))
        assertEquals(48_000, ResamplerSettings(targetRate = -5).normalized().targetRate)
    }
}
