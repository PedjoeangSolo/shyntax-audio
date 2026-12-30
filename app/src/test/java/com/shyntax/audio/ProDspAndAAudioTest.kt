package com.shyntax.audio

import android.content.Context
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

@RunWith(RobolectricTestRunner::class)
@UnstableApi
class ProDspAndAAudioTest {

    @Test
    fun proDspExtensionCodec_roundTripsExact292ByteLayoutAndRejectsCorruptPayloads() {
        val bands = ProDspSettings.DEFAULT_PRO_PEQ_BANDS.toMutableList()
        bands[0] = ProParametricBandConfig(
            filterType = RustFilterType.HIGH_PASS,
            slopeOrder = 4,
            frequencyHz = 35f,
            gainDb = 0f,
            q = 0.707f
        )
        bands[5] = ProParametricBandConfig(
            filterType = RustFilterType.NOTCH,
            slopeOrder = 2,
            frequencyHz = 2400f,
            gainDb = 0f,
            q = 12.0f
        )
        bands[8] = ProParametricBandConfig(
            filterType = RustFilterType.BAND_PASS,
            slopeOrder = 3,
            frequencyHz = 6000f,
            gainDb = 0f,
            q = 1.5f
        )
        bands[9] = ProParametricBandConfig(
            filterType = RustFilterType.ALL_PASS,
            slopeOrder = 1,
            frequencyHz = 1000f,
            gainDb = 0f,
            q = 1.0f
        )

        val settings = ProDspSettings(
            proPeqEnabled = true,
            multiband = MultibandPreset.BASS_PROTECT.config,
            oversample2x = true,
            float64Internal = true,
            crossfeedPreset = CrossfeedPreset.JAN_MEIER,
            parametricBands = bands
        )

        val bytes = ProDspExtensionCodec.encodeToByteArray(settings)
        assertEquals(ProDspExtensionCodec.BYTE_SIZE, bytes.size)

        // Verify key header offsets match rust-dsp/src/pro_ext.rs byte-for-byte
        val view = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(1, view.getInt(0))
        val expectedFlags = ProDspExtensionCodec.FLAG_PEQ10_ENABLED or
            ProDspExtensionCodec.FLAG_MULTIBAND_ENABLED or
            ProDspExtensionCodec.FLAG_OVERSAMPLE_2X or
            ProDspExtensionCodec.FLAG_FLOAT64_INTERNAL
        assertEquals(expectedFlags, view.getInt(4))
        assertEquals(CrossfeedPreset.JAN_MEIER.code, view.getInt(8))
        assertEquals(250f, view.getFloat(12), 1e-4f)
        assertEquals(3500f, view.getFloat(16), 1e-4f)
        // Band 0 at offset 80: HighPass(5), slope 4
        assertEquals(RustFilterType.HIGH_PASS.code, view.getInt(80))
        assertEquals(4, view.getInt(84))
        // Reserved zeros at 280..291
        assertEquals(0, view.getInt(280))
        assertEquals(0, view.getInt(284))
        assertEquals(0, view.getInt(288))

        val decoded = ProDspExtensionCodec.decode(bytes)
        assertNotNull(decoded)
        assertEquals(settings.normalized(), decoded)

        // Corrupt version, unknown flag bit, and out-of-range slope must be rejected
        val badVer = bytes.copyOf()
        ByteBuffer.wrap(badVer).order(ByteOrder.LITTLE_ENDIAN).putInt(0, 99)
        assertNull(ProDspExtensionCodec.decode(badVer))

        val badSlope = bytes.copyOf()
        ByteBuffer.wrap(badSlope).order(ByteOrder.LITTLE_ENDIAN).putInt(84, 5)
        assertNull(ProDspExtensionCodec.decode(badSlope))

        assertNull(ProDspExtensionCodec.decode(ByteArray(100)))
    }

    @Test
    fun eqResponse_pro10BandCascadeSlopesNotchBandPassAndAllPassMatchTheory() {
        val bands12 = List(10) { i ->
            if (i == 0) ProParametricBandConfig(RustFilterType.HIGH_PASS, 1, 200f, 0f, 0.7071f)
            else ProDspSettings.DEFAULT_PRO_PEQ_BANDS[i]
        }
        val bands48 = List(10) { i ->
            if (i == 0) ProParametricBandConfig(RustFilterType.HIGH_PASS, 4, 200f, 0f, 0.7071f)
            else ProDspSettings.DEFAULT_PRO_PEQ_BANDS[i]
        }

        val c12 = EqResponse.computeProParametricCurve(eqEnabled = true, bands = bands12, sampleRateHz = 48_000)
        val c48 = EqResponse.computeProParametricCurve(eqEnabled = true, bands = bands48, sampleRateHz = 48_000)
        val mag100Hz12 = c12.points.minBy { abs(it.frequencyHz - 100.0) }.magnitudeDb
        val mag100Hz48 = c48.points.minBy { abs(it.frequencyHz - 100.0) }.magnitudeDb
        assertTrue("12 dB/oct HPF @ 100 Hz should cut ~12 dB, got $mag100Hz12", mag100Hz12 in -15.0..-10.0)
        assertTrue("48 dB/oct HPF @ 100 Hz should cut > 40 dB, got $mag100Hz48", mag100Hz48 < -40.0)

        // AllPass preserves unity magnitude (0 dB flat) across the full audible range
        val allPassBands = List(10) { i ->
            if (i == 4) ProParametricBandConfig(RustFilterType.ALL_PASS, 2, 1000f, 0f, 1.0f)
            else ProDspSettings.DEFAULT_PRO_PEQ_BANDS[i]
        }
        val apCurve = EqResponse.computeProParametricCurve(eqEnabled = true, bands = allPassBands, sampleRateHz = 48_000)
        for (pt in apCurve.points) {
            assertTrue("AllPass must stay 0 dB at ${pt.frequencyHz} Hz, got ${pt.magnitudeDb}", abs(pt.magnitudeDb) < 0.02)
        }

        // Notch deeply attenuates center frequency while leaving passband flat
        val notchBands = List(10) { i ->
            if (i == 5) ProParametricBandConfig(RustFilterType.NOTCH, 1, 2000f, 0f, 6.0f)
            else ProDspSettings.DEFAULT_PRO_PEQ_BANDS[i]
        }
        val notchCurve = EqResponse.computeProParametricCurve(eqEnabled = true, bands = notchBands, sampleRateHz = 48_000)
        val notchCenter = notchCurve.points.minBy { abs(it.frequencyHz - 2000.0) }.magnitudeDb
        val notchAway = notchCurve.points.minBy { abs(it.frequencyHz - 200.0) }.magnitudeDb
        assertTrue("Notch center @ 2 kHz should cut > 30 dB, got $notchCenter", notchCenter < -30.0)
        assertTrue("Notch far away @ 200 Hz should stay ~0 dB, got $notchAway", abs(notchAway) < 0.2)

        // BandPass passes center at ~0 dB and rejects far out-of-band frequencies
        val bpBands = List(10) { i ->
            if (i == 5) ProParametricBandConfig(RustFilterType.BAND_PASS, 1, 1000f, 0f, 2.0f)
            else ProDspSettings.DEFAULT_PRO_PEQ_BANDS[i]
        }
        val bpCurve = EqResponse.computeProParametricCurve(eqEnabled = true, bands = bpBands, sampleRateHz = 48_000)
        val bpCenter = bpCurve.points.minBy { abs(it.frequencyHz - 1000.0) }.magnitudeDb
        val bpLow = bpCurve.points.minBy { abs(it.frequencyHz - 60.0) }.magnitudeDb
        assertTrue("BandPass center should be ~0 dB, got $bpCenter", abs(bpCenter) < 0.2)
        assertTrue("BandPass @ 60 Hz should attenuate > 20 dB, got $bpLow", bpLow < -20.0)
    }

    @Test
    fun proDspSettingsStore_andBackupV3_roundTripAllProSettings() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val expected = ProDspSettings(
            proPeqEnabled = true,
            multiband = MultibandPreset.VOCAL_CLEAR.config,
            oversample2x = true,
            float64Internal = true,
            crossfeedPreset = CrossfeedPreset.CHU_MOY,
            parametricBands = ProDspSettings.DEFAULT_PRO_PEQ_BANDS.mapIndexed { idx, b ->
                if (idx == 2) b.copy(filterType = RustFilterType.NOTCH, slopeOrder = 2, q = 8.5f) else b
            }
        )
        ProDspSettingsStore.save(context, expected)
        AAudioExclusiveSettingsStore.setEnabled(context, true)

        assertEquals(expected.normalized(), ProDspSettingsStore.load(context))
        assertTrue(AAudioExclusiveSettingsStore.isEnabled(context))

        // Export Backup v3 -> wipe prefs -> Restore -> verify preserved
        val baos = ByteArrayOutputStream()
        assertTrue(AppBackupManager.exportToStream(context, baos).isSuccess)
        ProDspSettingsStore.save(context, ProDspSettings())
        AAudioExclusiveSettingsStore.setEnabled(context, false)
        assertFalse(ProDspSettingsStore.load(context).proPeqEnabled)
        assertFalse(AAudioExclusiveSettingsStore.isEnabled(context))

        assertTrue(AppBackupManager.restoreFromStream(context, ByteArrayInputStream(baos.toByteArray())).isSuccess)
        assertEquals(expected.normalized(), ProDspSettingsStore.load(context))
        assertTrue(AAudioExclusiveSettingsStore.isEnabled(context))

        // Clean up singleton controller state so subsequent Robolectric UI tests see default settings
        ProDspController.setForTesting(ProDspSettings())
        AAudioExclusiveController.setEnabledForTesting(false)
    }

    @Test
    fun aaudioExclusiveSink_handlesExclusiveWritePartialRetriesBitPerfectBypassAndHotFallback() {
        val delegateCalls = mutableListOf<String>()
        val fakeDelegate = createRecordingAudioSink(delegateCalls)

        var dspInvocations = 0
        val countingProcessor = object : BaseAudioProcessor() {
            override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat) = inputAudioFormat
            override fun queueInput(inputBuffer: ByteBuffer) {
                dspInvocations++
                val rem = inputBuffer.remaining()
                val out = replaceOutputBuffer(rem)
                out.put(inputBuffer)
                out.flip()
            }
        }

        val format48Float = Format.Builder()
            .setSampleMimeType(MimeTypes.AUDIO_RAW)
            .setSampleRate(48_000)
            .setChannelCount(2)
            .setPcmEncoding(C.ENCODING_PCM_FLOAT)
            .build()

        // 1. Bit-Perfect USB active -> AAudio must stand down and delegate straight to AudioTrack
        var openCount = 0
        val mockBackend = object : AAudioNativeBackend {
            var failNextWrite = false
            var writtenFramesTotal = 0
            var closedHandles = 0

            override fun probe(sampleRate: Int, channels: Int, outStats: IntArray): Int {
                outStats[0] = 0; outStats[1] = 0; outStats[2] = 12; outStats[3] = sampleRate
                outStats[4] = channels; outStats[5] = 2; outStats[6] = 192; outStats[7] = 768
                return 0
            }

            override fun open(sampleRate: Int, channels: Int, format: Int, requestExclusive: Boolean, outStats: IntArray): Long {
                openCount++
                outStats[0] = 0; outStats[1] = 0; outStats[2] = 12; outStats[3] = sampleRate
                outStats[4] = channels; outStats[5] = format; outStats[6] = 192; outStats[7] = 768; outStats[8] = 0
                return 777L
            }

            override fun start(handle: Long): Int = 0
            override fun pause(handle: Long): Int = 0
            override fun flush(handle: Long): Int = 0
            override fun write(handle: Long, buffer: ByteBuffer, byteOffset: Int, numFrames: Int, bytesPerFrame: Int, timeoutNs: Long): Int {
                if (failNextWrite) return -899 // AAUDIO_ERROR_DISCONNECTED
                // Simulate partial write of half frames to verify retry loop writes every frame cleanly
                val chunk = (numFrames / 2).coerceAtLeast(1)
                writtenFramesTotal += chunk
                return chunk
            }

            override fun getStats(handle: Long, outStats: IntArray): Int {
                outStats[0] = 0; outStats[1] = 0; outStats[2] = 12; outStats[3] = 48_000
                outStats[4] = 2; outStats[5] = 2; outStats[6] = 192; outStats[7] = 768; outStats[8] = 0
                return 0
            }

            override fun close(handle: Long) {
                closedHandles++
            }
        }

        val bitPerfectSink = ShyntaxAAudioExclusiveSink(
            delegateSink = fakeDelegate,
            dspProcessors = listOf(countingProcessor),
            backend = mockBackend,
            isExclusiveEnabledProvider = { true },
            isBitPerfectUsbProvider = { true }
        )
        bitPerfectSink.configure(format48Float, 0, null)
        assertFalse(bitPerfectSink.isAAudioStreamActive)
        assertEquals(0, openCount)
        assertTrue(delegateCalls.contains("configure"))

        // 2. Normal exclusive session -> runs DSP processor, writes full frames across partial retries, tracks clock
        delegateCalls.clear()
        val exclusiveSink = ShyntaxAAudioExclusiveSink(
            delegateSink = fakeDelegate,
            dspProcessors = listOf(countingProcessor),
            backend = mockBackend,
            isExclusiveEnabledProvider = { true },
            isBitPerfectUsbProvider = { false }
        )
        exclusiveSink.configure(format48Float, 0, null)
        assertTrue(exclusiveSink.isAAudioStreamActive)
        assertTrue(AAudioExclusiveController.currentSnapshot().isExclusiveGranted)
        exclusiveSink.play()

        val pcmBuf = ByteBuffer.allocateDirect(480 * 8).order(ByteOrder.LITTLE_ENDIAN)
        repeat(480 * 2) { pcmBuf.putFloat(0.25f) }
        pcmBuf.flip()
        assertTrue(exclusiveSink.handleBuffer(pcmBuf, 1_000_000L, 1))
        assertEquals(1, dspInvocations)
        assertEquals(480, mockBackend.writtenFramesTotal)
        // 480 frames @ 48 kHz = 10_000 us -> position = 1_010_000 us
        assertEquals(1_010_000L, exclusiveSink.getCurrentPositionUs(false))

        // 3. Hot disconnect mid-stream -> closes native handle and falls back cleanly to delegate AudioTrack
        mockBackend.failNextWrite = true
        val pcmBuf2 = ByteBuffer.allocateDirect(128 * 8).order(ByteOrder.LITTLE_ENDIAN)
        repeat(128 * 2) { pcmBuf2.putFloat(0.1f) }
        pcmBuf2.flip()
        assertTrue(exclusiveSink.handleBuffer(pcmBuf2, 1_010_000L, 1))
        assertFalse(exclusiveSink.isAAudioStreamActive)
        assertEquals(1, mockBackend.closedHandles)
        assertTrue(delegateCalls.contains("configure"))
        assertTrue(delegateCalls.contains("handleBuffer"))
        assertFalse(AAudioExclusiveController.currentSnapshot().active)

        // 4. Probe device reports honest EXCLUSIVE capability
        val probed = AAudioExclusiveController.probeDevice(48_000, 2, mockBackend)
        assertEquals(AAudioSharingMode.EXCLUSIVE, probed.sharingMode)
        assertEquals(192, probed.framesPerBurst)
    }

    @Test
    fun rustDspEngine_applyProExtension_dispatchesValid292ByteDirectPayload() {
        var capturedBytes: ByteArray? = null
        var capturedLen = -1
        val fakeBackend = object : RustDspBackend {
            override fun create(sampleRate: Int, channels: Int): Long = 42L
            override fun setEnabled(handle: Long, enabled: Boolean): Int = RustDspBridge.STATUS_OK
            override fun setGain(handle: Long, gain: Float): Int = RustDspBridge.STATUS_OK
            override fun applyProExtension(handle: Long, payload: ByteBuffer, byteLength: Int): Int {
                assertTrue(payload.isDirect)
                capturedLen = byteLength
                val out = ByteArray(byteLength)
                for (i in 0 until byteLength) out[i] = payload.get(i)
                capturedBytes = out
                return RustDspBridge.STATUS_OK
            }
            override fun applySnapshot(handle: Long, snapshot: ByteBuffer, byteLength: Int): Int = RustDspBridge.STATUS_OK
            override fun readMeter(handle: Long, outBuffer: ByteBuffer, byteLength: Int): Int = RustDspBridge.STATUS_OK
            override fun resetMeter(handle: Long): Int = RustDspBridge.STATUS_OK
            override fun resetState(handle: Long): Int = RustDspBridge.STATUS_OK
            override fun process(handle: Long, buffer: ByteBuffer, sampleCount: Int): Int = RustDspBridge.STATUS_OK
            override fun destroy(handle: Long) {}
        }

        val engine = RustDspEngine(42L, 48_000, 2, fakeBackend)
        val settings = ProDspSettings(
            proPeqEnabled = true,
            multiband = MultibandPreset.MASTER_GLUE.config,
            oversample2x = true,
            float64Internal = true,
            crossfeedPreset = CrossfeedPreset.CHU_MOY
        )
        assertEquals(RustDspBridge.STATUS_OK, engine.applyProExtension(settings))
        assertEquals(ProDspExtensionCodec.BYTE_SIZE, capturedLen)
        val decoded = ProDspExtensionCodec.decode(capturedBytes!!)
        assertEquals(settings.normalized(), decoded)
        engine.close()
    }

    @Test
    fun aaudioExclusiveSink_regressionPrePlayGuardHalMismatchAndZeroCorruptionFallback() {
        val format96I16 = Format.Builder()
            .setSampleMimeType(MimeTypes.AUDIO_RAW)
            .setSampleRate(96_000)
            .setChannelCount(2)
            .setPcmEncoding(C.ENCODING_PCM_16BIT)
            .build()
        val format48Float = Format.Builder()
            .setSampleMimeType(MimeTypes.AUDIO_RAW)
            .setSampleRate(48_000)
            .setChannelCount(2)
            .setPcmEncoding(C.ENCODING_PCM_FLOAT)
            .build()

        // 1. HAL rate mismatch (requested 96 kHz, HAL grants 48 kHz) -> immediate clean fallback preserving play()
        val mismatchCalls = mutableListOf<String>()
        val mismatchDelegate = createRecordingAudioSink(mismatchCalls)
        var mismatchClosed = 0
        val mismatchBackend = object : AAudioNativeBackend {
            override fun probe(sampleRate: Int, channels: Int, outStats: IntArray) = 0
            override fun open(sampleRate: Int, channels: Int, format: Int, requestExclusive: Boolean, outStats: IntArray): Long {
                outStats[0] = 0; outStats[1] = 1; outStats[2] = 12
                outStats[3] = 48_000 // HAL downgraded 96 kHz -> 48 kHz!
                outStats[4] = channels; outStats[5] = format; outStats[6] = 480; outStats[7] = 1920
                return 101L
            }
            override fun start(handle: Long) = 0
            override fun pause(handle: Long) = 0
            override fun flush(handle: Long) = 0
            override fun write(handle: Long, buffer: ByteBuffer, byteOffset: Int, numFrames: Int, bytesPerFrame: Int, timeoutNs: Long) = numFrames
            override fun getStats(handle: Long, outStats: IntArray) = 0
            override fun close(handle: Long) { mismatchClosed++ }
        }
        val mismatchSink = ShyntaxAAudioExclusiveSink(
            delegateSink = mismatchDelegate,
            dspProcessors = emptyList(),
            backend = mismatchBackend,
            isExclusiveEnabledProvider = { true },
            isBitPerfectUsbProvider = { false }
        )
        mismatchSink.play()
        mismatchSink.configure(format96I16, 0, null)
        assertFalse(mismatchSink.isAAudioStreamActive)
        assertEquals(1, mismatchClosed)
        assertTrue(mismatchCalls.contains("configure"))
        assertTrue(mismatchCalls.contains("play"))

        // 2. Pre-play guard + pause-before-flush + untouched original buffer fallback under delegate backpressure
        var delegateHandleCount = 0
        var lastDelegateBuffer: ByteBuffer? = null
        var lastDelegateRemaining = -1
        var firstDelegateSample = Float.NaN
        var delegateRejectOnce = true
        val strictDelegate = Proxy.newProxyInstance(
            AudioSink::class.java.classLoader,
            arrayOf(AudioSink::class.java)
        ) { _, method, args ->
            when (method.name) {
                "handleBuffer" -> {
                    delegateHandleCount++
                    val incoming = args[0] as ByteBuffer
                    lastDelegateBuffer = incoming
                    lastDelegateRemaining = incoming.remaining()
                    if (incoming.remaining() >= 4) {
                        firstDelegateSample = incoming.duplicate().order(ByteOrder.LITTLE_ENDIAN).getFloat(incoming.position())
                    }
                    if (delegateRejectOnce) {
                        delegateRejectOnce = false
                        false // Simulate DefaultAudioSink backpressure on first handoff attempt!
                    } else {
                        incoming.position(incoming.limit())
                        true
                    }
                }
                else -> when (method.returnType) {
                    Boolean::class.javaPrimitiveType -> true
                    Int::class.javaPrimitiveType -> AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY
                    Long::class.javaPrimitiveType -> 0L
                    else -> null
                }
            }
        } as AudioSink

        var writeCalls = 0
        var startCalls = 0
        var pauseCalls = 0
        var flushCalls = 0
        var forceWriteReturn = 0
        val lifecycleBackend = object : AAudioNativeBackend {
            override fun probe(sampleRate: Int, channels: Int, outStats: IntArray) = 0
            override fun open(sampleRate: Int, channels: Int, format: Int, requestExclusive: Boolean, outStats: IntArray): Long {
                outStats[0] = 0; outStats[1] = 1; outStats[2] = 12
                outStats[3] = sampleRate; outStats[4] = channels; outStats[5] = format
                outStats[6] = 480; outStats[7] = 1920
                return 202L
            }
            override fun start(handle: Long): Int { startCalls++; return 0 }
            override fun pause(handle: Long): Int { pauseCalls++; return 0 }
            override fun flush(handle: Long): Int { flushCalls++; return 0 }
            override fun write(handle: Long, buffer: ByteBuffer, byteOffset: Int, numFrames: Int, bytesPerFrame: Int, timeoutNs: Long): Int {
                writeCalls++
                return forceWriteReturn
            }
            override fun getStats(handle: Long, outStats: IntArray): Int {
                outStats[0] = 0; outStats[1] = 1; outStats[2] = 12; outStats[3] = 48_000
                outStats[4] = 2; outStats[5] = 2; outStats[6] = 480; outStats[7] = 1920
                return 0
            }
            override fun close(handle: Long) {}
        }

        val scaleProcessor = object : BaseAudioProcessor() {
            override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat) = inputAudioFormat
            override fun queueInput(inputBuffer: ByteBuffer) {
                val rem = inputBuffer.remaining()
                val out = replaceOutputBuffer(rem)
                while (inputBuffer.remaining() >= 4) {
                    // Multiply by 2.0 so we can detect if processed buffer was mistakenly sent to delegate!
                    out.putFloat(inputBuffer.getFloat() * 2.0f)
                }
                out.flip()
            }
        }

        val sink = ShyntaxAAudioExclusiveSink(
            delegateSink = strictDelegate,
            dspProcessors = listOf(scaleProcessor),
            backend = lifecycleBackend,
            isExclusiveEnabledProvider = { true },
            isBitPerfectUsbProvider = { false }
        )
        sink.configure(format48Float, 0, null)
        assertTrue(sink.isAAudioStreamActive)

        val callerBuf = ByteBuffer.allocateDirect(128 * 8).order(ByteOrder.LITTLE_ENDIAN)
        repeat(128 * 2) { callerBuf.putFloat(0.25f) }
        callerBuf.flip()

        // Before play(): must return false without touching callerBuf or invoking AAudio write
        assertFalse(sink.handleBuffer(callerBuf, 0L, 1))
        assertEquals(0, writeCalls)
        assertEquals(128 * 8, callerBuf.remaining())
        assertTrue(sink.isAAudioStreamActive)

        // Start playback -> flush while playing must pause before flush -> next handleBuffer lazily restarts
        sink.play()
        assertEquals(1, startCalls)
        sink.flush()
        assertEquals(1, pauseCalls)
        assertEquals(1, flushCalls)

        // Simulate AAudio returning error (-895 INVALID_STATE) on initial write:
        // must restore callerBuf untouched (0.25f, NOT 0.50f processed!), fall back cleanly, and pass
        // exact callerBuf instance even when delegate returns false once and succeeds on retry.
        forceWriteReturn = -895
        assertFalse(sink.handleBuffer(callerBuf, 1000L, 1)) // delegate rejected once (backpressure)
        assertEquals(2, startCalls) // lazily restarted after flush
        assertFalse(sink.isAAudioStreamActive)
        assertEquals(1, delegateHandleCount)
        assertTrue("Delegate must receive exact original caller ByteBuffer", lastDelegateBuffer === callerBuf)
        assertEquals(128 * 8, lastDelegateRemaining)
        assertEquals(0.25f, firstDelegateSample, 1e-6f)

        // Media3 retries with the same untouched callerBuf -> delegate consumes it cleanly
        assertTrue(sink.handleBuffer(callerBuf, 1000L, 1))
        assertEquals(2, delegateHandleCount)
        assertEquals(0, callerBuf.remaining())
    }

    private fun createRecordingAudioSink(calls: MutableList<String>): AudioSink {
        return Proxy.newProxyInstance(
            AudioSink::class.java.classLoader,
            arrayOf(AudioSink::class.java)
        ) { _, method, _ ->
            calls.add(method.name)
            when (method.returnType) {
                Boolean::class.javaPrimitiveType -> true
                Int::class.javaPrimitiveType -> AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY
                Long::class.javaPrimitiveType -> 0L
                else -> null
            }
        } as AudioSink
    }
}
