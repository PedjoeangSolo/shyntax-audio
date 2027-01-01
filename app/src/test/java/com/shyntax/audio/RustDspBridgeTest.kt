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
 * Pure JVM unit tests for [RustDspBridge], [NativeLibraryLoader], [RustDspEngine],
 * [RustDspParams] mapping from [AudioEffectSettings], and [RustDspSnapshotCodec].
 *
 * Test strategy for native availability:
 * - In CI/JVM unit tests, `libshyntax_rust_dsp.so` is built for `arm64-v8a` Android
 *   and is NOT on the host JVM `java.library.path`, so [RustDspBridge.status] exercises
 *   the real [NativeLoadStatus.Unavailable] fallback path.
 * - Deterministic tests also drive [NativeLibraryLoader] and [RustDspEngine] with
 *   explicit `UnsatisfiedLinkError`, `LinkageError`, and `SecurityException` failures
 *   so every fallback path is verified unconditionally.
 */
class RustDspBridgeTest {

    private class FakeBackend(
        private val nextHandle: Long = 42L,
        var throwLinkageError: Boolean = false
    ) : RustDspBackend {
        val createCalls = AtomicInteger(0)
        val setEnabledCalls = AtomicInteger(0)
        val setGainCalls = AtomicInteger(0)
        val applySnapshotCalls = AtomicInteger(0)
        val readMeterCalls = AtomicInteger(0)
        val resetMeterCalls = AtomicInteger(0)
        val resetStateCalls = AtomicInteger(0)
        val processCalls = AtomicInteger(0)
        val destroyCalls = AtomicInteger(0)

        var lastEnabled: Boolean? = null
        var lastGain: Float? = null
        var lastSnapshotBytes: ByteArray? = null
        var lastSampleCount: Int? = null
        var lastDestroyedHandle: Long? = null
        var nextMeterBytes: ByteArray? = null

        override fun create(sampleRate: Int, channels: Int): Long {
            createCalls.incrementAndGet()
            if (throwLinkageError) throw UnsatisfiedLinkError("missing nativeCreate")
            return nextHandle
        }

        override fun setEnabled(handle: Long, enabled: Boolean): Int {
            setEnabledCalls.incrementAndGet()
            if (throwLinkageError) throw UnsatisfiedLinkError("missing nativeSetEnabled")
            lastEnabled = enabled
            return RustDspBridge.STATUS_OK
        }

        override fun setGain(handle: Long, gain: Float): Int {
            setGainCalls.incrementAndGet()
            if (throwLinkageError) throw UnsatisfiedLinkError("missing nativeSetGain")
            lastGain = gain
            return RustDspBridge.STATUS_OK
        }

        override fun applySnapshot(handle: Long, snapshot: ByteBuffer, byteLength: Int): Int {
            applySnapshotCalls.incrementAndGet()
            if (throwLinkageError) throw UnsatisfiedLinkError("missing nativeApplySnapshot")
            val copy = ByteArray(byteLength)
            val dup = snapshot.duplicate()
            dup.position(0)
            dup.get(copy)
            lastSnapshotBytes = copy
            return RustDspBridge.STATUS_OK
        }

        override fun readMeter(handle: Long, outBuffer: ByteBuffer, byteLength: Int): Int {
            readMeterCalls.incrementAndGet()
            if (throwLinkageError) throw UnsatisfiedLinkError("missing nativeReadMeter")
            val payload = nextMeterBytes ?: return RustDspBridge.STATUS_OK
            val dup = outBuffer.duplicate()
            dup.position(0)
            dup.put(payload, 0, minOf(payload.size, byteLength))
            return RustDspBridge.STATUS_OK
        }

        override fun resetMeter(handle: Long): Int {
            resetMeterCalls.incrementAndGet()
            if (throwLinkageError) throw UnsatisfiedLinkError("missing nativeResetMeter")
            return RustDspBridge.STATUS_OK
        }

        override fun resetState(handle: Long): Int {
            resetStateCalls.incrementAndGet()
            if (throwLinkageError) throw UnsatisfiedLinkError("missing nativeResetState")
            return RustDspBridge.STATUS_OK
        }

        override fun process(handle: Long, buffer: ByteBuffer, sampleCount: Int): Int {
            processCalls.incrementAndGet()
            if (throwLinkageError) throw UnsatisfiedLinkError("missing nativeProcess")
            lastSampleCount = sampleCount
            return RustDspBridge.STATUS_OK
        }

        override fun destroy(handle: Long) {
            destroyCalls.incrementAndGet()
            lastDestroyedHandle = handle
            if (throwLinkageError) throw UnsatisfiedLinkError("missing nativeDestroy")
        }
    }

    // =========================================================================
    // Stage 2 bridge & lifecycle tests (preserved intact)
    // =========================================================================

    @Test
    fun realBridgeStatusIsHonestStableAndNeverThrows() {
        val firstStatus = RustDspBridge.status()
        val secondStatus = RustDspBridge.status()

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

        val direct = ByteBuffer.allocateDirect(16).order(ByteOrder.nativeOrder())
        assertEquals(RustDspBridge.STATUS_INVALID_HANDLE, instance.setEnabled(true))
        assertEquals(RustDspBridge.STATUS_INVALID_HANDLE, instance.setGain(1.0f))
        assertEquals(RustDspBridge.STATUS_INVALID_HANDLE, instance.applyParams(RustDspParams()))
        assertNull(instance.readMeter())
        assertEquals(RustDspBridge.STATUS_INVALID_HANDLE, instance.resetMeter())
        assertEquals(RustDspBridge.STATUS_INVALID_HANDLE, instance.resetState())
        assertEquals(RustDspBridge.STATUS_INVALID_HANDLE, instance.process(direct, 4))
        assertEquals(1, backend.setEnabledCalls.get())
        assertEquals(1, backend.setGainCalls.get())
        assertEquals(0, backend.applySnapshotCalls.get())
        assertEquals(0, backend.readMeterCalls.get())
        assertEquals(0, backend.resetMeterCalls.get())
        assertEquals(0, backend.resetStateCalls.get())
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

        assertEquals(RustDspBridge.STATUS_INVALID_GAIN, engine.setGain(Float.NaN))
        assertEquals(RustDspBridge.STATUS_INVALID_GAIN, engine.setGain(Float.POSITIVE_INFINITY))
        assertEquals(RustDspBridge.STATUS_INVALID_GAIN, engine.setGain(Float.NEGATIVE_INFINITY))
        assertEquals(RustDspBridge.STATUS_INVALID_GAIN, engine.setGain(-0.1f))
        assertEquals(RustDspBridge.STATUS_INVALID_GAIN, engine.setGain(RustDspBridge.MAX_GAIN + 0.1f))
        assertEquals(0, backend.setGainCalls.get())
        assertEquals(0, backend.processCalls.get())

        assertEquals(RustDspBridge.STATUS_OK, engine.process(smallDirect, 0))
        assertEquals(0, backend.processCalls.get())

        assertEquals(RustDspBridge.STATUS_OK, engine.process(validDirect, 4))
        assertEquals(1, backend.processCalls.get())
        assertEquals(4, backend.lastSampleCount)

        engine.close()
    }

    // =========================================================================
    // Stage 3 AudioEffectSettings mapping, snapshot codec & fallback tests
    // =========================================================================

    @Test
    fun mapsAudioEffectSettingsGraphic31AndParametricAccurately() {
        val levels31 = List(31) { idx -> ((idx - 15) * 0.5f).coerceIn(-12f, 12f) }
        val settings31 = AudioEffectSettings(
            bass = 70,
            treble = 5,
            width = 65,
            loudness = 400,
            eqEnabled = true,
            eqBandCount = 31,
            eqPreamp = -2.5f,
            eqLevels = levels31,
            eqParametricActive = false
        )

        val mapped31 = RustDspParams.fromAudioEffectSettings(
            settings = settings31,
            limiterEnabled = true
        )
        assertTrue(mapped31.enabled)
        assertTrue(mapped31.eqEnabled)
        assertEquals(RustEqMode.GRAPHIC_31, mapped31.eqMode)
        assertEquals(-2.5f, mapped31.preampDb, 1e-6f)
        assertEquals(0.65f, mapped31.stereoWidth, 1e-6f)
        assertEquals(0f, mapped31.stereoBalance, 1e-6f)
        assertTrue(mapped31.limiterEnabled)
        assertEquals(RustDspBridge.DEFAULT_LIMITER_CEILING, mapped31.limiterCeiling, 1e-6f)
        assertEquals(RustDspBridge.DEFAULT_LIMITER_RELEASE_MS, mapped31.limiterReleaseMs, 1e-6f)
        assertEquals(levels31, mapped31.graphicGainsDb)

        val paramSettings = AudioEffectSettings(
            eqEnabled = true,
            eqParametricActive = true,
            parametricFrequencies = listOf(55f, 220f, 1200f, 4500f, 14000f),
            parametricGains = listOf(4f, -3f, 2f, -1.5f, 3.5f),
            parametricQs = listOf(0.5f, 1.0f, 2.5f, 3.0f, 4.0f)
        )
        val mappedParam = RustDspParams.fromAudioEffectSettings(paramSettings)
        assertEquals(RustEqMode.PARAMETRIC, mappedParam.eqMode)
        assertEquals(5, mappedParam.parametricBands.size)
        for (i in 0 until 5) {
            assertEquals(RustFilterType.PEAKING, mappedParam.parametricBands[i].filterType)
            assertEquals(paramSettings.parametricFrequencies[i], mappedParam.parametricBands[i].frequencyHz, 1e-6f)
            assertEquals(paramSettings.parametricGains[i], mappedParam.parametricBands[i].gainDb, 1e-6f)
            assertEquals(paramSettings.parametricQs[i], mappedParam.parametricBands[i].q, 1e-6f)
        }
    }

    @Test
    fun mapsAudioEffectSettingsGraphic10UsingExactNativeEqEngineIndexFormula() {
        // Put distinct markers at every 31-band slot so we can prove exact (i * 30 / 9) selection.
        val distinct31 = List(31) { idx -> (idx - 15) * 0.75f }
        val settings10 = AudioEffectSettings(
            eqEnabled = true,
            eqBandCount = 10,
            eqLevels = distinct31,
            eqParametricActive = false
        )

        val mapped = RustDspParams.fromAudioEffectSettings(settings10)
        assertEquals(RustEqMode.GRAPHIC_10, mapped.eqMode)
        assertEquals(31, mapped.graphicGainsDb.size)

        val expectedIndices = intArrayOf(0, 3, 6, 10, 13, 16, 20, 23, 26, 30)
        for (i in 0 until 10) {
            assertEquals(i * 30 / 9, expectedIndices[i])
            assertEquals(
                "Band $i should map from 31-band index ${expectedIndices[i]}",
                distinct31[expectedIndices[i]],
                mapped.graphicGainsDb[i],
                1e-6f
            )
        }
        // Remaining 21 unused slots must be zeroed.
        for (i in 10 until 31) {
            assertEquals(0f, mapped.graphicGainsDb[i], 1e-6f)
        }
    }

    @Test
    fun mapsCorruptAudioEffectSettingsSafelyViaNormalization() {
        val corrupt = AudioEffectSettings(
            width = 999,
            eqEnabled = true,
            eqBandCount = 31,
            eqPreamp = Float.NaN,
            eqLevels = listOf(Float.POSITIVE_INFINITY, -99f, 42f),
            eqParametricActive = true,
            parametricFrequencies = listOf(Float.NaN, 5f, 99999f),
            parametricGains = listOf(Float.NEGATIVE_INFINITY, 25f),
            parametricQs = listOf(0.01f, 99f, Float.NaN)
        )
        val mapped = RustDspParams.fromAudioEffectSettings(corrupt, balance = Float.NaN)
        assertTrue(RustDspSnapshotCodec.isValid(mapped))
        assertEquals(1.0f, mapped.stereoWidth, 1e-6f)
        assertEquals(0.0f, mapped.stereoBalance, 1e-6f)
        assertEquals(0.0f, mapped.preampDb, 1e-6f)
        assertEquals(0.0f, mapped.graphicGainsDb[0], 1e-6f)
        assertEquals(-12.0f, mapped.graphicGainsDb[1], 1e-6f)
        assertEquals(12.0f, mapped.graphicGainsDb[2], 1e-6f)
        assertEquals(20.0f, mapped.parametricBands[1].frequencyHz, 1e-6f)
        assertEquals(20000.0f, mapped.parametricBands[2].frequencyHz, 1e-6f)
        assertEquals(0.3f, mapped.parametricBands[0].q, 1e-6f)
        assertEquals(4.0f, mapped.parametricBands[1].q, 1e-6f)
        assertEquals(1.0f, mapped.parametricBands[2].q, 1e-6f)
    }

    @Test
    fun snapshotCodecProducesExactV2LittleEndianBinaryLayoutMatchingRustAndRejectsInvalidParams() {
        val gains = MutableList(31) { 0f }.also { it[17] = 5.5f }
        val bands = RustDspParams.DEFAULT_PARAMETRIC_BANDS.toMutableList().also {
            it[0] = RustParametricBand(RustFilterType.LOW_SHELF, 90f, 4.0f, 0.707f)
            it[4] = RustParametricBand(RustFilterType.HIGH_PASS, 40f, 0f, 0.707f)
        }
        val params = RustDspParams(
            enabled = true,
            eqEnabled = true,
            eqMode = RustEqMode.PARAMETRIC,
            preampDb = -3.0f,
            stereoWidth = 0.5f,
            stereoBalance = 0.25f,
            limiterEnabled = true,
            graphicGainsDb = gains,
            parametricBands = bands,
            bassBoost = 0.75f,
            trebleDb = -6.0f,
            loudnessMb = 500.0f,
            reverb = ReverbSettings(
                enabled = true,
                damp = 0.50f,
                filter = 0.35f,
                decay = 0.70f,
                preDelay = 0.15f,
                preDelayMix = 0.30f,
                size = 0.70f,
                mix = 0.50f
            )
        )

        val bytes = RustDspSnapshotCodec.encodeToByteArray(params)
        assertNotNull(bytes)
        assertEquals(RustDspBridge.SNAPSHOT_V2_BYTE_SIZE, bytes!!.size)

        // Exact FNV-1a 64-bit byte-for-byte parity with Rust `params::tests::snapshot_v2_golden_byte_vector_for_kotlin_parity`.
        var fnv = 0xcbf29ce484222325UL.toLong()
        for (b in bytes) {
            fnv = fnv xor (b.toInt() and 0xFF).toLong()
            fnv *= 0x00000100000001b3L
        }
        assertEquals(0xab2f17cbfce8d1f6UL.toLong(), fnv)

        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(RustDspBridge.SNAPSHOT_VERSION, buf.getInt(0))
        assertEquals(
            RustDspBridge.FLAG_ENABLED or
                RustDspBridge.FLAG_EQ_ENABLED or
                RustDspBridge.FLAG_LIMITER_ENABLED or
                RustDspBridge.FLAG_REVERB_ENABLED,
            buf.getInt(4)
        )
        assertEquals(RustEqMode.PARAMETRIC.code, buf.getInt(8))
        assertEquals(-3.0f, buf.getFloat(12), 1e-6f)
        assertEquals(0.5f, buf.getFloat(16), 1e-6f)
        assertEquals(0.25f, buf.getFloat(20), 1e-6f)
        assertEquals(RustDspBridge.DEFAULT_LIMITER_CEILING, buf.getFloat(24), 1e-6f)
        assertEquals(RustDspBridge.DEFAULT_LIMITER_RELEASE_MS, buf.getFloat(28), 1e-6f)
        assertEquals(5.5f, buf.getFloat(32 + 17 * 4), 1e-6f)
        assertEquals(RustFilterType.LOW_SHELF.code, buf.getInt(156))
        assertEquals(90f, buf.getFloat(160), 1e-6f)
        assertEquals(4.0f, buf.getFloat(164), 1e-6f)
        assertEquals(0.707f, buf.getFloat(168), 1e-6f)
        assertEquals(RustFilterType.HIGH_PASS.code, buf.getInt(156 + 4 * 16))
        assertEquals(0.75f, buf.getFloat(236), 1e-6f)
        assertEquals(-6.0f, buf.getFloat(240), 1e-6f)
        assertEquals(500.0f, buf.getFloat(244), 1e-6f)
        assertEquals(0.50f, buf.getFloat(248), 1e-6f)
        assertEquals(0.35f, buf.getFloat(252), 1e-6f)
        assertEquals(0.70f, buf.getFloat(256), 1e-6f)
        assertEquals(0.15f, buf.getFloat(260), 1e-6f)
        assertEquals(0.30f, buf.getFloat(264), 1e-6f)
        assertEquals(0.70f, buf.getFloat(268), 1e-6f)
        assertEquals(0.50f, buf.getFloat(272), 1e-6f)

        // Invalid params (NaN, out-of-range, wrong list length, V2 effect fields) must be rejected.
        assertNull(RustDspSnapshotCodec.encodeToByteArray(params.copy(preampDb = Float.NaN)))
        assertNull(RustDspSnapshotCodec.encodeToByteArray(params.copy(preampDb = 15f)))
        assertNull(RustDspSnapshotCodec.encodeToByteArray(params.copy(stereoWidth = -0.1f)))
        assertNull(RustDspSnapshotCodec.encodeToByteArray(params.copy(graphicGainsDb = listOf(0f))))
        assertNull(RustDspSnapshotCodec.encodeToByteArray(params.copy(parametricBands = emptyList())))
        assertNull(RustDspSnapshotCodec.encodeToByteArray(params.copy(bassBoost = 1.05f)))
        assertNull(RustDspSnapshotCodec.encodeToByteArray(params.copy(bassBoost = Float.NaN)))
        assertNull(RustDspSnapshotCodec.encodeToByteArray(params.copy(trebleDb = 12.5f)))
        assertNull(RustDspSnapshotCodec.encodeToByteArray(params.copy(trebleDb = -12.5f)))
        assertNull(RustDspSnapshotCodec.encodeToByteArray(params.copy(loudnessMb = -1f)))
        assertNull(RustDspSnapshotCodec.encodeToByteArray(params.copy(loudnessMb = 1001f)))
        assertNull(RustDspSnapshotCodec.encodeToByteArray(params.copy(reverb = params.reverb.copy(decay = 1.1f))))
        assertNull(RustDspSnapshotCodec.encodeToByteArray(params.copy(reverb = params.reverb.copy(mix = Float.NaN))))
    }

    @Test
    fun meterCodecDecodesV1PayloadAndRejectsCorruptOrWrongVersionPayloads() {
        val raw = ByteArray(RustDspBridge.METER_V1_BYTE_SIZE)
        val buf = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(0, RustDspBridge.METER_VERSION)
        buf.putFloat(4, 0.5f)
        buf.putFloat(8, 0.35355f)
        buf.putFloat(12, -6.0206f)
        buf.putFloat(16, -9.0309f)
        buf.putFloat(20, 0.5f)
        buf.putLong(24, 3L)
        buf.putLong(32, 9600L)

        val decoded = RustDspSnapshotCodec.decodeMeter(raw)
        assertNotNull(decoded)
        assertEquals(1, decoded!!.version)
        assertEquals(0.5f, decoded.peakLinear, 1e-6f)
        assertEquals(0.35355f, decoded.rmsLinear, 1e-5f)
        assertEquals(-6.0206f, decoded.peakDbfs, 1e-4f)
        assertEquals(-9.0309f, decoded.rmsDbfs, 1e-4f)
        assertEquals(0.5f, decoded.limiterMinGain, 1e-6f)
        assertEquals(-6.0206f, decoded.limiterGainReductionDb, 1e-3f)
        assertEquals(3L, decoded.clippingSamples)
        assertEquals(9600L, decoded.sampleCount)

        // Wrong version & truncated buffer return null.
        val badVersion = raw.clone()
        ByteBuffer.wrap(badVersion).order(ByteOrder.LITTLE_ENDIAN).putInt(0, 99)
        assertNull(RustDspSnapshotCodec.decodeMeter(badVersion))
        assertNull(RustDspSnapshotCodec.decodeMeter(ByteArray(12)))
    }

    @Test
    fun engineStage3MethodsValidateInputsForwardSnapshotsAndFallBackSafelyOnLinkageError() {
        val okLoader = NativeLibraryLoader { /* simulated success */ }
        val backend = FakeBackend(nextHandle = 321L)
        val engine = RustDspBridge.createEngineWith(okLoader, backend, 48_000, 2)!!

        // Invalid params rejected before JNI call.
        assertEquals(
            RustDspBridge.STATUS_INVALID_SNAPSHOT,
            engine.applyParams(RustDspParams(preampDb = Float.NaN))
        )
        assertEquals(0, backend.applySnapshotCalls.get())

        // Raw applySnapshot validates null, heap, length (rejecting V1 236 bytes), capacity.
        val heap = ByteBuffer.allocate(RustDspBridge.SNAPSHOT_V2_BYTE_SIZE)
        val smallDirect = ByteBuffer.allocateDirect(16)
        val validDirect = ByteBuffer.allocateDirect(RustDspBridge.SNAPSHOT_V2_BYTE_SIZE)
        assertEquals(RustDspBridge.STATUS_NULL_BUFFER, engine.applySnapshot(null, RustDspBridge.SNAPSHOT_V2_BYTE_SIZE))
        assertEquals(RustDspBridge.STATUS_NOT_DIRECT_BUFFER, engine.applySnapshot(heap, RustDspBridge.SNAPSHOT_V2_BYTE_SIZE))
        assertEquals(RustDspBridge.STATUS_INVALID_SNAPSHOT, engine.applySnapshot(validDirect, RustDspBridge.SNAPSHOT_V1_BYTE_SIZE))
        assertEquals(RustDspBridge.STATUS_INVALID_SNAPSHOT, engine.applySnapshot(validDirect, 100))
        assertEquals(RustDspBridge.STATUS_BUFFER_TOO_SMALL, engine.applySnapshot(smallDirect, RustDspBridge.SNAPSHOT_V2_BYTE_SIZE))
        assertEquals(0, backend.applySnapshotCalls.get())

        // Valid applyParams forwards encoded 276-byte V2 snapshot.
        val params = RustDspParams(eqEnabled = true, preampDb = 3.0f, limiterEnabled = true)
        assertEquals(RustDspBridge.STATUS_OK, engine.applyParams(params))
        assertEquals(1, backend.applySnapshotCalls.get())
        assertEquals(RustDspBridge.SNAPSHOT_V2_BYTE_SIZE, backend.lastSnapshotBytes?.size)

        // Meter read & reset & resetState.
        val meterBytes = ByteArray(RustDspBridge.METER_V1_BYTE_SIZE)
        ByteBuffer.wrap(meterBytes).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(0, RustDspBridge.METER_VERSION)
            putFloat(4, 0.8f)
            putFloat(8, 0.5f)
            putFloat(12, -1.94f)
            putFloat(16, -6.02f)
            putFloat(20, 1.0f)
            putLong(24, 0L)
            putLong(32, 480L)
        }
        backend.nextMeterBytes = meterBytes
        val meter = engine.readMeter()
        assertNotNull(meter)
        assertEquals(0.8f, meter!!.peakLinear, 1e-6f)
        assertEquals(480L, meter.sampleCount)
        assertEquals(RustDspBridge.STATUS_OK, engine.resetMeter())
        assertEquals(RustDspBridge.STATUS_OK, engine.resetState())

        // Simulated missing symbol (LinkageError) on new Stage 3 JNI entry points never throws.
        backend.throwLinkageError = true
        assertEquals(RustDspBridge.STATUS_NATIVE_UNAVAILABLE, engine.applyParams(params))
        assertEquals(
            RustDspBridge.STATUS_NATIVE_UNAVAILABLE,
            engine.applySnapshot(validDirect, RustDspBridge.SNAPSHOT_V2_BYTE_SIZE)
        )
        assertNull(engine.readMeter())
        assertEquals(RustDspBridge.STATUS_NATIVE_UNAVAILABLE, engine.resetMeter())
        assertEquals(RustDspBridge.STATUS_NATIVE_UNAVAILABLE, engine.resetState())

        engine.close()
        assertTrue(engine.isClosed)
    }

    @Test
    fun mapsStageAEffectsFromUiSettingsIncludingReverbAndSanitizesOutOfRangeInputs() {
        val uiSettings = AudioEffectSettings(
            bass = 80,
            treble = -7,
            width = 45,
            loudness = 650,
            reverb = ReverbSettings(
                enabled = true,
                damp = 0.55f,
                filter = 0.40f,
                decay = 0.90f,
                preDelay = 0.25f,
                preDelayMix = 0.35f,
                size = 0.95f,
                mix = 0.55f
            ),
            eqEnabled = false,
            eqPreamp = 4.0f
        )
        val mapped = RustDspParams.fromAudioEffectSettings(uiSettings, limiterEnabled = true)
        assertTrue(RustDspSnapshotCodec.isValid(mapped))
        assertEquals(0.80f, mapped.bassBoost, 1e-6f)
        assertEquals(-7.0f, mapped.trebleDb, 1e-6f)
        assertEquals(650.0f, mapped.loudnessMb, 1e-6f)
        assertEquals(uiSettings.reverb, mapped.reverb)

        // Corrupt/out-of-range UI values are sanitized cleanly before encoding.
        val corrupt = AudioEffectSettings(
            bass = 250,
            treble = -99,
            loudness = 5000,
            reverb = ReverbSettings(
                enabled = true,
                damp = Float.NaN,
                filter = -2f,
                decay = 5f,
                preDelay = Float.POSITIVE_INFINITY,
                preDelayMix = 0.5f,
                size = 2f,
                mix = -0.5f
            )
        )
        val safeMapped = RustDspParams.fromAudioEffectSettings(corrupt)
        assertTrue(RustDspSnapshotCodec.isValid(safeMapped))
        assertEquals(1.0f, safeMapped.bassBoost, 1e-6f)
        assertEquals(-12.0f, safeMapped.trebleDb, 1e-6f)
        assertEquals(1000.0f, safeMapped.loudnessMb, 1e-6f)
        assertEquals(0f, safeMapped.reverb.damp, 1e-6f)
        assertEquals(0f, safeMapped.reverb.filter, 1e-6f)
        assertEquals(1f, safeMapped.reverb.decay, 1e-6f)
        assertEquals(0f, safeMapped.reverb.preDelay, 1e-6f)
        assertEquals(0.5f, safeMapped.reverb.preDelayMix, 1e-6f)
        assertEquals(1f, safeMapped.reverb.size, 1e-6f)
        assertEquals(0f, safeMapped.reverb.mix, 1e-6f)
        assertNotNull(RustDspSnapshotCodec.encodeToByteArray(safeMapped))
    }
}
