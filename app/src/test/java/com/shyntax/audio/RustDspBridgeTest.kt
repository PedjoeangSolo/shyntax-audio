package com.shyntax.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pure JVM unit tests for [RustDspBridge], [NativeLibraryLoader], and [RustDspEngine].
 *
 * Test strategy for native availability:
 * - In CI/JVM unit tests, `libshyntax_rust_dsp.so` is built for `arm64-v8a` Android
 *   and is NOT on the host JVM `java.library.path`, so [RustDspBridge.status] exercises
 *   the real [NativeLoadStatus.Unavailable] fallback path.
 * - To avoid brittle failures if a host `.so` is ever added to the unit-test classpath
 *   in the future, the test against the real [RustDspBridge] singleton branches on the
 *   observed [NativeLoadStatus] and asserts full invariants for whichever state is
 *   actually present, while separate deterministic tests drive [NativeLibraryLoader]
 *   with explicit `UnsatisfiedLinkError`, `LinkageError`, and `SecurityException`
 *   failures so fallback guarantees are always verified unconditionally.
 */
class RustDspBridgeTest {

    private class FakeBackend(
        private val nextHandle: Long = 42L
    ) : RustDspBackend {
        val createCalls = AtomicInteger(0)
        val setEnabledCalls = AtomicInteger(0)
        val setGainCalls = AtomicInteger(0)
        val processCalls = AtomicInteger(0)
        val destroyCalls = AtomicInteger(0)

        var lastEnabled: Boolean? = null
        var lastGain: Float? = null
        var lastSampleCount: Int? = null
        var lastDestroyedHandle: Long? = null

        override fun create(sampleRate: Int, channels: Int): Long {
            createCalls.incrementAndGet()
            return nextHandle
        }

        override fun setEnabled(handle: Long, enabled: Boolean): Int {
            setEnabledCalls.incrementAndGet()
            lastEnabled = enabled
            return RustDspBridge.STATUS_OK
        }

        override fun setGain(handle: Long, gain: Float): Int {
            setGainCalls.incrementAndGet()
            lastGain = gain
            return RustDspBridge.STATUS_OK
        }

        override fun process(handle: Long, buffer: ByteBuffer, sampleCount: Int): Int {
            processCalls.incrementAndGet()
            lastSampleCount = sampleCount
            return RustDspBridge.STATUS_OK
        }

        override fun destroy(handle: Long) {
            destroyCalls.incrementAndGet()
            lastDestroyedHandle = handle
        }
    }

    @Test
    fun realBridgeStatusIsHonestStableAndNeverThrows() {
        val firstStatus = RustDspBridge.status()
        val secondStatus = RustDspBridge.status()

        // Lazy one-shot result must stay identical across calls.
        assertSame(firstStatus, secondStatus)

        when (firstStatus) {
            is NativeLoadStatus.Unavailable -> {
                assertFalse(RustDspBridge.isAvailable())
                assertTrue(
                    "Unavailability reason should explain why loading failed",
                    firstStatus.reason.isNotBlank()
                )
                assertNull(RustDspBridge.createEngine(48_000, 2))
                assertSame(firstStatus, RustDspBridge.status())
            }

            is NativeLoadStatus.Available -> {
                assertTrue(RustDspBridge.isAvailable())
                val engine = RustDspBridge.createEngine(48_000, 2)
                assertNotNull(engine)
                engine!!.use {
                    val direct = ByteBuffer.allocateDirect(16).order(ByteOrder.nativeOrder())
                    assertEquals(RustDspBridge.STATUS_OK, it.process(direct, 4))
                }
                assertTrue(engine.isClosed)
            }
        }
    }

    @Test
    fun loaderIsLazyRunsOnceAndCapturesUnsatisfiedLinkError() {
        val attempts = AtomicInteger(0)
        val loader = NativeLibraryLoader {
            attempts.incrementAndGet()
            throw UnsatisfiedLinkError("no shyntax_rust_dsp in java.library.path")
        }

        // Lazy: constructing the loader must not attempt loading yet.
        assertEquals(0, attempts.get())

        val first = loader.status()
        val second = loader.status()

        assertEquals(1, attempts.get())
        assertSame(first, second)
        assertFalse(loader.isAvailable())
        assertTrue(first is NativeLoadStatus.Unavailable)
        val reason = (first as NativeLoadStatus.Unavailable).reason
        assertTrue(reason.contains("UnsatisfiedLinkError"))
        assertTrue(reason.contains("shyntax_rust_dsp"))

        // createEngine must return null without calling the backend or retrying load.
        val backend = FakeBackend()
        assertNull(RustDspBridge.createEngineWith(loader, backend, 48_000, 2))
        assertEquals(1, attempts.get())
        assertEquals(0, backend.createCalls.get())
    }

    @Test
    fun loaderCapturesGenericLinkageErrorAndSecurityException() {
        val linkageLoader = NativeLibraryLoader {
            throw ExceptionInInitializerError("simulated linkage error")
        }
        val linkageStatus = linkageLoader.status()
        assertTrue(linkageStatus is NativeLoadStatus.Unavailable)
        assertTrue((linkageStatus as NativeLoadStatus.Unavailable).reason.isNotBlank())
        assertFalse(linkageLoader.isAvailable())

        val securityLoader = NativeLibraryLoader {
            throw SecurityException("native library loading blocked")
        }
        val securityStatus = securityLoader.status()
        assertTrue(securityStatus is NativeLoadStatus.Unavailable)
        assertTrue((securityStatus as NativeLoadStatus.Unavailable).reason.contains("SecurityException"))
        assertFalse(securityLoader.isAvailable())
    }

    @Test
    fun createEngineRejectsInvalidConfigAndZeroHandle() {
        val okLoader = NativeLibraryLoader { /* simulated success */ }
        val backend = FakeBackend(nextHandle = 77L)

        assertNull(RustDspBridge.createEngineWith(okLoader, backend, 0, 2))
        assertNull(RustDspBridge.createEngineWith(okLoader, backend, 7_999, 2))
        assertNull(RustDspBridge.createEngineWith(okLoader, backend, 384_001, 2))
        assertNull(RustDspBridge.createEngineWith(okLoader, backend, 48_000, 0))
        assertNull(RustDspBridge.createEngineWith(okLoader, backend, 48_000, 9))
        assertEquals(0, backend.createCalls.get())

        val zeroBackend = FakeBackend(nextHandle = 0L)
        assertNull(RustDspBridge.createEngineWith(okLoader, zeroBackend, 48_000, 2))
        assertEquals(1, zeroBackend.createCalls.get())
    }

    @Test
    fun engineCloseIsIdempotentAndRejectsCallsAfterClose() {
        val okLoader = NativeLibraryLoader { /* simulated success */ }
        val backend = FakeBackend(nextHandle = 123L)
        val engine = RustDspBridge.createEngineWith(okLoader, backend, 48_000, 2)
        assertNotNull(engine)
        val instance = engine!!

        assertFalse(instance.isClosed)
        assertEquals(RustDspBridge.STATUS_OK, instance.setEnabled(false))
        assertEquals(RustDspBridge.STATUS_OK, instance.setGain(0.5f))

        instance.close()
        instance.close()
        instance.close()

        assertTrue(instance.isClosed)
        assertEquals(1, backend.destroyCalls.get())
        assertEquals(123L, backend.lastDestroyedHandle)

        // All calls after close must fail cleanly without touching the backend.
        val direct = ByteBuffer.allocateDirect(16).order(ByteOrder.nativeOrder())
        assertEquals(RustDspBridge.STATUS_INVALID_HANDLE, instance.setEnabled(true))
        assertEquals(RustDspBridge.STATUS_INVALID_HANDLE, instance.setGain(1.0f))
        assertEquals(RustDspBridge.STATUS_INVALID_HANDLE, instance.process(direct, 4))
        assertEquals(1, backend.setEnabledCalls.get())
        assertEquals(1, backend.setGainCalls.get())
        assertEquals(0, backend.processCalls.get())
    }

    @Test
    fun engineCloseAcrossMultipleThreadsDestroysExactlyOnce() {
        val okLoader = NativeLibraryLoader { /* simulated success */ }
        val backend = FakeBackend(nextHandle = 999L)
        val engine = RustDspBridge.createEngineWith(okLoader, backend, 48_000, 2)!!

        val threadCount = 8
        val startGate = CountDownLatch(1)
        val doneGate = CountDownLatch(threadCount)
        val executor = Executors.newFixedThreadPool(threadCount)

        try {
            repeat(threadCount) {
                executor.execute {
                    try {
                        startGate.await(5, TimeUnit.SECONDS)
                        engine.close()
                    } finally {
                        doneGate.countDown()
                    }
                }
            }
            startGate.countDown()
            assertTrue(doneGate.await(5, TimeUnit.SECONDS))
        } finally {
            executor.shutdownNow()
        }

        assertTrue(engine.isClosed)
        assertEquals(1, backend.destroyCalls.get())
    }

    @Test
    fun engineValidatesDirectBufferCapacityAlignmentAndGainOnKotlinSide() {
        val okLoader = NativeLibraryLoader { /* simulated success */ }
        val backend = FakeBackend(nextHandle = 55L)
        val engine = RustDspBridge.createEngineWith(okLoader, backend, 48_000, 2)!!

        val heapBuffer = ByteBuffer.allocate(16)
        val smallDirect = ByteBuffer.allocateDirect(8).order(ByteOrder.nativeOrder())
        val validDirect = ByteBuffer.allocateDirect(16).order(ByteOrder.nativeOrder())

        assertEquals(RustDspBridge.STATUS_NULL_BUFFER, engine.process(null, 2))
        assertEquals(RustDspBridge.STATUS_NOT_DIRECT_BUFFER, engine.process(heapBuffer, 2))
        assertEquals(RustDspBridge.STATUS_INVALID_SAMPLE_COUNT, engine.process(validDirect, -1))
        assertEquals(RustDspBridge.STATUS_BUFFER_TOO_SMALL, engine.process(smallDirect, 4))
        assertEquals(RustDspBridge.STATUS_UNALIGNED_FRAME_COUNT, engine.process(validDirect, 3))

        // Invalid gains rejected before touching native layer.
        assertEquals(RustDspBridge.STATUS_INVALID_GAIN, engine.setGain(Float.NaN))
        assertEquals(RustDspBridge.STATUS_INVALID_GAIN, engine.setGain(Float.POSITIVE_INFINITY))
        assertEquals(RustDspBridge.STATUS_INVALID_GAIN, engine.setGain(Float.NEGATIVE_INFINITY))
        assertEquals(RustDspBridge.STATUS_INVALID_GAIN, engine.setGain(-0.1f))
        assertEquals(RustDspBridge.STATUS_INVALID_GAIN, engine.setGain(RustDspBridge.MAX_GAIN + 0.1f))
        assertEquals(0, backend.setGainCalls.get())
        assertEquals(0, backend.processCalls.get())

        // Zero sample count is a valid no-op on a direct buffer.
        assertEquals(RustDspBridge.STATUS_OK, engine.process(smallDirect, 0))
        assertEquals(0, backend.processCalls.get())

        // Valid direct buffer forwards to backend.
        assertEquals(RustDspBridge.STATUS_OK, engine.process(validDirect, 4))
        assertEquals(1, backend.processCalls.get())
        assertEquals(4, backend.lastSampleCount)

        engine.close()
    }
}
