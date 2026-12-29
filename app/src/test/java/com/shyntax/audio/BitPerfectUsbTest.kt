package com.shyntax.audio

import android.content.Context
import android.media.AudioFormat
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.test.core.app.ApplicationProvider
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Unit tests for Android 14+ (API 34+) USB DAC Bit-Perfect support:
 * - [BitPerfectMixerMatcher] format/rate/channel matching & no-downgrade policy
 * - [BitPerfectPcmPacker] bit-exact 24-bit Float32 roundtrip & 16-bit lossless zero-padding
 * - [BitPerfectOutputFormatProcessor] Media3 AudioProcessor activation & byte packing
 * - [BitPerfectSettingsStore] persistence & diagnostic text report honesty
 */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BitPerfectUsbTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences(ResamplerSettingsStore.OUTPUT_PREFS, Context.MODE_PRIVATE)
            .edit().clear().commit()
        BitPerfectUsbController.setEnabled(context, false)
    }

    @Test
    fun appPathBitExactRequiresBypassAndUnitySpeedPitch() {
        assertTrue(BitPerfectMixerMatcher.isAppPathBitExact(DspProcessingMode.BYPASS, 1.0f, 0))
        assertFalse(BitPerfectMixerMatcher.isAppPathBitExact(DspProcessingMode.NATIVE, 1.0f, 0))
        assertFalse(BitPerfectMixerMatcher.isAppPathBitExact(DspProcessingMode.LEGACY, 1.0f, 0))
        assertFalse(BitPerfectMixerMatcher.isAppPathBitExact(DspProcessingMode.BYPASS, 1.05f, 0))
        assertFalse(BitPerfectMixerMatcher.isAppPathBitExact(DspProcessingMode.BYPASS, 1.0f, 1))
        assertFalse(BitPerfectMixerMatcher.isAppPathBitExact(DspProcessingMode.BYPASS, 1.0f, -2))
    }

    @Test
    fun mixerMatcherPrefersExactLosslessFormatsAndNeverDowngradesHiResTo16Bit() {
        val candidates = listOf(
            BitPerfectMixerCandidate(AndroidAudioEncodings.ENCODING_PCM_16BIT, 44100, AudioFormat.CHANNEL_OUT_STEREO, 2, true),
            BitPerfectMixerCandidate(AndroidAudioEncodings.ENCODING_PCM_32BIT, 44100, AudioFormat.CHANNEL_OUT_STEREO, 2, true),
            BitPerfectMixerCandidate(AndroidAudioEncodings.ENCODING_PCM_16BIT, 96000, AudioFormat.CHANNEL_OUT_STEREO, 2, true),
            BitPerfectMixerCandidate(AndroidAudioEncodings.ENCODING_PCM_24BIT_PACKED, 96000, AudioFormat.CHANNEL_OUT_STEREO, 2, false),
            BitPerfectMixerCandidate(AndroidAudioEncodings.ENCODING_PCM_32BIT, 192000, AudioFormat.CHANNEL_OUT_STEREO, 2, true),
            BitPerfectMixerCandidate(AndroidAudioEncodings.ENCODING_PCM_24BIT_PACKED, 192000, AudioFormat.CHANNEL_OUT_STEREO, 2, true)
        )

        // 16-bit 44.1 kHz prefers PCM_16BIT directly
        val m16 = BitPerfectMixerMatcher.selectBestCandidate(
            candidates = candidates,
            inputEncoding = AndroidAudioEncodings.ENCODING_PCM_16BIT,
            sampleRateHz = 44100,
            channelCount = 2,
            preferredChannelMask = AudioFormat.CHANNEL_OUT_STEREO
        )
        assertNotNull(m16)
        assertEquals(AndroidAudioEncodings.ENCODING_PCM_16BIT, m16!!.encoding)

        // Hi-Res Float32 at 96 kHz MUST NOT downgrade to PCM_16BIT (and 24-bit entry has isBitPerfect=false)
        val noDowngrade = BitPerfectMixerMatcher.selectBestCandidate(
            candidates = candidates,
            inputEncoding = AndroidAudioEncodings.ENCODING_PCM_FLOAT,
            sampleRateHz = 96000,
            channelCount = 2,
            preferredChannelMask = AudioFormat.CHANNEL_OUT_STEREO
        )
        assertNull(noDowngrade)

        // Hi-Res Float32 at 192 kHz prefers PCM_32BIT over PCM_24BIT_PACKED for maximum Android HAL compatibility
        val m192 = BitPerfectMixerMatcher.selectBestCandidate(
            candidates = candidates,
            inputEncoding = AndroidAudioEncodings.ENCODING_PCM_FLOAT,
            sampleRateHz = 192000,
            channelCount = 2,
            preferredChannelMask = AudioFormat.CHANNEL_OUT_STEREO
        )
        assertNotNull(m192)
        assertEquals(AndroidAudioEncodings.ENCODING_PCM_32BIT, m192!!.encoding)

        // 16-bit source on a 32-bit-only DAC at 192 kHz falls back losslessly to PCM_24BIT_PACKED / PCM_32BIT
        val m16ZeroPad = BitPerfectMixerMatcher.selectBestCandidate(
            candidates = listOf(
                BitPerfectMixerCandidate(AndroidAudioEncodings.ENCODING_PCM_32BIT, 44100, AudioFormat.CHANNEL_OUT_STEREO, 2, true)
            ),
            inputEncoding = AndroidAudioEncodings.ENCODING_PCM_16BIT,
            sampleRateHz = 44100,
            channelCount = 2
        )
        assertNotNull(m16ZeroPad)
        assertEquals(AndroidAudioEncodings.ENCODING_PCM_32BIT, m16ZeroPad!!.encoding)
    }

    @Test
    fun pcmPackerRoundTrips24BitThroughMedia3Float32BitForBitExactly() {
        val factor = 1.0 / 0x7FFFFFFF
        val testSamples = intArrayOf(
            -8_388_608, -8_388_607, -4_194_304, -123_456, -1,
            0, 1, 123_456, 4_194_303, 8_388_606, 8_388_607
        )

        val floatIn = ByteBuffer.allocate(testSamples.size * 4).order(ByteOrder.nativeOrder())
        for (s24 in testSamples) {
            val f = (factor * (s24 shl 8)).toFloat()
            floatIn.putFloat(f)
        }
        floatIn.flip()

        // Test 24-bit packed output
        val out24 = ByteBuffer.allocate(testSamples.size * 3).order(ByteOrder.LITTLE_ENDIAN)
        BitPerfectPcmPacker.packFloat32ToPcm24Le(floatIn.duplicate().order(floatIn.order()), out24)
        out24.flip()
        for (expected in testSamples) {
            val b0 = out24.get().toInt() and 0xFF
            val b1 = out24.get().toInt() and 0xFF
            val b2 = out24.get().toInt() // sign-extended top byte
            val actual = b0 or (b1 shl 8) or (b2 shl 16)
            assertEquals("24-bit roundtrip mismatch", expected, actual)
        }

        // Test 32-bit exact 24-bit-in-32 output (zero lower 8 bits)
        val out32 = ByteBuffer.allocate(testSamples.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        BitPerfectPcmPacker.packFloat32ToPcm32Le(floatIn.duplicate().order(floatIn.order()), out32, exact24BitIn32 = true)
        out32.flip()
        for (expected in testSamples) {
            val actual32 = out32.int
            assertEquals("32-bit MSB-aligned 24-bit roundtrip mismatch", expected shl 8, actual32)
            assertEquals("Lower 8 bits must stay zero", 0, actual32 and 0xFF)
        }
    }

    @Test
    fun pcmPackerZeroPads16BitLosslesslyTo24And32Bit() {
        val samples = shortArrayOf(Short.MIN_VALUE, -1, 0, 1, 12345, Short.MAX_VALUE)
        val in16 = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        samples.forEach { in16.putShort(it) }
        in16.flip()

        val out32 = ByteBuffer.allocate(samples.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        BitPerfectPcmPacker.packPcm16ToPcm32Le(in16.duplicate().order(ByteOrder.LITTLE_ENDIAN), out32)
        out32.flip()
        for (s in samples) {
            val actual32 = out32.int
            assertEquals(s.toInt() shl 16, actual32)
        }

        val out24 = ByteBuffer.allocate(samples.size * 3).order(ByteOrder.LITTLE_ENDIAN)
        BitPerfectPcmPacker.packPcm16ToPcm24Le(in16.duplicate().order(ByteOrder.LITTLE_ENDIAN), out24)
        out24.flip()
        for (s in samples) {
            val b0 = out24.get().toInt() and 0xFF
            val b1 = out24.get().toInt() and 0xFF
            val b2 = out24.get().toInt()
            val actual24 = b0 or (b1 shl 8) or (b2 shl 16)
            assertEquals(0, b0)
            assertEquals(s.toInt() shl 8, actual24)
        }
    }

    @Test
    fun outputFormatProcessorIsInactiveWhenOffAndPacksFloat32ToPcm32WhenNegotiated() {
        val inactiveProc = BitPerfectOutputFormatProcessor(
            targetEncodingResolver = { _, _, _ -> null }
        )
        val floatFmt = AudioProcessor.AudioFormat(96_000, 2, C.ENCODING_PCM_FLOAT)
        assertEquals(AudioProcessor.AudioFormat.NOT_SET, inactiveProc.configure(floatFmt))
        assertFalse(inactiveProc.isActive())

        val pack32Proc = BitPerfectOutputFormatProcessor(
            targetEncodingResolver = { _, _, _ -> C.ENCODING_PCM_32BIT },
            sourceBitDepthProvider = { 24 }
        )
        val outFmt = pack32Proc.configure(floatFmt)
        assertEquals(96_000, outFmt.sampleRate)
        assertEquals(2, outFmt.channelCount)
        assertEquals(C.ENCODING_PCM_32BIT, outFmt.encoding)
        pack32Proc.flush()
        assertTrue(pack32Proc.isActive())

        val inBuf = ByteBuffer.allocateDirect(8).order(ByteOrder.nativeOrder())
        val s24 = 0x123456
        val f = ((1.0 / 0x7FFFFFFF) * (s24 shl 8)).toFloat()
        inBuf.putFloat(f).putFloat(-f).flip()
        pack32Proc.queueInput(inBuf)
        val outBuf = pack32Proc.output.order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(8, outBuf.remaining())
        assertEquals(s24 shl 8, outBuf.int)
        assertEquals((-s24) shl 8, outBuf.int)

        // Gapless: configuring a subsequent 16-bit -> 24-bit format must not disturb draining of
        // the active Float32 -> 32-bit stream until flush() is called.
        val nextProc = BitPerfectOutputFormatProcessor(
            targetEncodingResolver = { inEnc, _, _ ->
                if (inEnc == C.ENCODING_PCM_FLOAT) C.ENCODING_PCM_32BIT else C.ENCODING_PCM_24BIT
            },
            sourceBitDepthProvider = { 24 }
        )
        nextProc.configure(floatFmt)
        nextProc.flush()
        val nextFmt = nextProc.configure(AudioProcessor.AudioFormat(44_100, 2, C.ENCODING_PCM_16BIT))
        assertEquals(C.ENCODING_PCM_24BIT, nextFmt.encoding)
        val drainIn = ByteBuffer.allocateDirect(8).order(ByteOrder.nativeOrder())
        drainIn.putFloat(f).putFloat(-f).flip()
        nextProc.queueInput(drainIn)
        val drainOut = nextProc.output.order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(8, drainOut.remaining())
        assertEquals(s24 shl 8, drainOut.int)
        assertEquals((-s24) shl 8, drainOut.int)
    }

    @Test
    fun bitPerfectKeepsSavedPlaybackSettingsAcrossRestartsAndRepeatedToggles() {
        val manual = ResamplerSettings(ResamplerMode.MANUAL, 96_000, RustResamplerQuality.HIGH)
        ResamplerSettingsStore.save(context, manual)
        context.getSharedPreferences("shyntax_playback", Context.MODE_PRIVATE).edit()
            .putFloat("speed", 1.25f).putInt("pitch", -3).apply()
        for (mode in DspProcessingMode.entries) {
            AudioEffectSettingsStore.saveDspMode(context, mode)
            BitPerfectSettingsStore.setEnabled(context, true)
            val forced = PlaybackSettings(DspProcessingMode.BYPASS, manual.copy(mode = ResamplerMode.OFF), 1f, 0)
            assertEquals(forced, PlaybackSettings.load(context))
            BitPerfectUsbController.initialize(context)
            assertEquals(forced, PlaybackSettings.load(context))
            assertEquals(manual, ResamplerSettingsStore.load(context))
            assertEquals(mode, AudioEffectSettingsStore.loadDspMode(context))
            BitPerfectUsbController.setEnabled(context, false)
            assertEquals(PlaybackSettings(mode, manual, 1.25f, -3), PlaybackSettings.load(context))
        }
    }

    @Test
    fun beta7MigrationRecoversDspOnceWithoutGrantingVolumeConsent() {
        val prefs = context.getSharedPreferences(ResamplerSettingsStore.OUTPUT_PREFS, Context.MODE_PRIVATE)
        prefs.edit().putBoolean("bit_perfect_usb_enabled", true)
            .putString("bit_perfect_prev_dsp_mode", "native").apply()
        AudioEffectSettingsStore.saveDspMode(context, DspProcessingMode.BYPASS)
        BitPerfectSettingsStore.migrateLegacy(context)
        assertFalse(BitPerfectSettingsStore.isEnabled(context))
        assertEquals(DspProcessingMode.NATIVE, PlaybackSettings.load(context).dspMode)
        AudioEffectSettingsStore.saveDspMode(context, DspProcessingMode.BYPASS)
        BitPerfectSettingsStore.migrateLegacy(context)
        assertEquals(DspProcessingMode.BYPASS, PlaybackSettings.load(context).dspMode)
    }

    @Test
    fun bitPerfectSettingsStoreAndDiagnosticsReportStayHonest() {
        assertFalse(BitPerfectSettingsStore.isEnabled(context))
        BitPerfectSettingsStore.setEnabled(context, true)
        assertTrue(BitPerfectSettingsStore.isEnabled(context))

        val bpSnap = BitPerfectRuntimeSnapshot(
            enabled = true,
            state = BitPerfectState.ACTIVE_VERIFIED,
            deviceName = "FiiO KA13",
            negotiatedSampleRateHz = 96_000,
            negotiatedEncoding = AndroidAudioEncodings.ENCODING_PCM_32BIT,
            negotiatedChannels = 2,
            detailNote = "Verified MIXER_BEHAVIOR_BIT_PERFECT"
        )
        val diag = AudioDiagnosticsBuilder.build(
            source = AudioSourceLayer(codecOrMime = "FLAC", sampleRateHz = 96_000, channelCount = 2, sourceBitDepth = 24),
            dspStatus = DspRuntimeStatus(requestedMode = DspProcessingMode.BYPASS, effectiveMode = EffectiveDspMode.BYPASS),
            limiterEnabled = false,
            playbackSpeed = 1f,
            pitchSemitones = 0,
            output = AudioOutputLayer.INITIAL.copy(bitPerfect = bpSnap)
        )
        val text = diag.toDiagnosticReportText(appVersion = "2.0.0-beta.6")
        assertTrue(text.contains("USB Bit-Perfect : Aktif • USB Bit-Perfect (Android 14+)"))
        assertTrue(text.contains("96 kHz • 2 ch • PCM 32-bit"))
    }

    @Test
    fun androidAudioFormatAndMedia3EncodingBridgeMatchAndHandleLegacyConstants() {
        // Verify Media3 1.5.1 C constants match Android API 31+ AudioFormat constants directly
        assertEquals(AudioFormat.ENCODING_PCM_16BIT, C.ENCODING_PCM_16BIT)
        assertEquals(AudioFormat.ENCODING_PCM_FLOAT, C.ENCODING_PCM_FLOAT)
        assertEquals(AudioFormat.ENCODING_PCM_24BIT_PACKED, C.ENCODING_PCM_24BIT)
        assertEquals(AudioFormat.ENCODING_PCM_32BIT, C.ENCODING_PCM_32BIT)

        // Verify explicit bridge round-trips all standard PCM encodings
        assertEquals(AudioFormat.ENCODING_PCM_24BIT_PACKED, BitPerfectEncodingBridge.media3ToAndroidPcmEncoding(C.ENCODING_PCM_24BIT))
        assertEquals(AudioFormat.ENCODING_PCM_32BIT, BitPerfectEncodingBridge.media3ToAndroidPcmEncoding(C.ENCODING_PCM_32BIT))
        assertEquals(C.ENCODING_PCM_24BIT, BitPerfectEncodingBridge.androidToMedia3PcmEncoding(AudioFormat.ENCODING_PCM_24BIT_PACKED))
        assertEquals(C.ENCODING_PCM_32BIT, BitPerfectEncodingBridge.androidToMedia3PcmEncoding(AudioFormat.ENCODING_PCM_32BIT))

        // Defensive: even legacy Media3/ExoPlayer synthetic constants translate cleanly
        assertEquals(AudioFormat.ENCODING_PCM_24BIT_PACKED, BitPerfectEncodingBridge.media3ToAndroidPcmEncoding(0x20000000))
        assertEquals(AudioFormat.ENCODING_PCM_32BIT, BitPerfectEncodingBridge.media3ToAndroidPcmEncoding(0x30000000))
        assertEquals(C.ENCODING_PCM_24BIT, BitPerfectEncodingBridge.androidToMedia3PcmEncoding(0x20000000))
        assertEquals(C.ENCODING_PCM_32BIT, BitPerfectEncodingBridge.androidToMedia3PcmEncoding(0x30000000))
    }

    @Test
    fun endToEnd24BitFlacActivatesPackerWithRealAndroidAudioFormatConstants() {
        // Real Android 14 USB DAC candidates using android.media.AudioFormat constants (21 / 22)
        val dac24Only = listOf(
            BitPerfectMixerCandidate(AudioFormat.ENCODING_PCM_24BIT_PACKED, 96_000, AudioFormat.CHANNEL_OUT_STEREO, 2, true)
        )
        val dac32And24 = listOf(
            BitPerfectMixerCandidate(AudioFormat.ENCODING_PCM_24BIT_PACKED, 96_000, AudioFormat.CHANNEL_OUT_STEREO, 2, true),
            BitPerfectMixerCandidate(AudioFormat.ENCODING_PCM_32BIT, 96_000, AudioFormat.CHANNEL_OUT_STEREO, 2, true)
        )

        val flacSamples = intArrayOf(-8_388_608, -1_234_567, -1, 0, 1, 1_234_567, 8_388_607)
        val floatInputFmt = AudioProcessor.AudioFormat(96_000, 2, C.ENCODING_PCM_FLOAT)

        // 1) DAC exposing only AudioFormat.ENCODING_PCM_24BIT_PACKED (21) with AOSP C2SoftFlacDec float scale (s24 / 2^23)
        val proc24 = BitPerfectOutputFormatProcessor(
            targetEncodingResolver = { media3InEnc, sr, ch ->
                val androidIn = BitPerfectEncodingBridge.media3ToAndroidPcmEncoding(media3InEnc)
                BitPerfectMixerMatcher.selectBestCandidate(
                    candidates = dac24Only,
                    inputEncoding = androidIn,
                    sampleRateHz = sr,
                    channelCount = ch,
                    preferredChannelMask = AudioFormat.CHANNEL_OUT_STEREO
                )?.encoding // returns raw Android AudioFormat.ENCODING_PCM_24BIT_PACKED (21)
            },
            sourceBitDepthProvider = { 24 }
        )
        val out24Fmt = proc24.configure(floatInputFmt)
        assertEquals(C.ENCODING_PCM_24BIT, out24Fmt.encoding)
        assertEquals(AudioFormat.ENCODING_PCM_24BIT_PACKED, out24Fmt.encoding)
        proc24.flush()
        assertTrue(proc24.isActive())

        val aospFloatIn = ByteBuffer.allocateDirect(flacSamples.size * 4).order(ByteOrder.nativeOrder())
        for (s24 in flacSamples) {
            aospFloatIn.putFloat((s24.toDouble() / 8_388_608.0).toFloat())
        }
        aospFloatIn.flip()
        proc24.queueInput(aospFloatIn)
        val out24 = proc24.output.order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(flacSamples.size * 3, out24.remaining())
        for (expected in flacSamples) {
            val b0 = out24.get().toInt() and 0xFF
            val b1 = out24.get().toInt() and 0xFF
            val b2 = out24.get().toInt()
            assertEquals("AOSP FLAC 24-bit roundtrip mismatch", expected, b0 or (b1 shl 8) or (b2 shl 16))
        }

        // 2) DAC exposing AudioFormat.ENCODING_PCM_32BIT (22) with Media3 ToFloatPcmAudioProcessor scale
        val proc32 = BitPerfectOutputFormatProcessor(
            targetEncodingResolver = { media3InEnc, sr, ch ->
                val androidIn = BitPerfectEncodingBridge.media3ToAndroidPcmEncoding(media3InEnc)
                BitPerfectMixerMatcher.selectBestCandidate(
                    candidates = dac32And24,
                    inputEncoding = androidIn,
                    sampleRateHz = sr,
                    channelCount = ch,
                    preferredChannelMask = AudioFormat.CHANNEL_OUT_STEREO
                )?.encoding // returns raw Android AudioFormat.ENCODING_PCM_32BIT (22)
            },
            sourceBitDepthProvider = { 24 }
        )
        val out32Fmt = proc32.configure(floatInputFmt)
        assertEquals(C.ENCODING_PCM_32BIT, out32Fmt.encoding)
        assertEquals(AudioFormat.ENCODING_PCM_32BIT, out32Fmt.encoding)
        proc32.flush()
        assertTrue(proc32.isActive())

        val media3FloatIn = ByteBuffer.allocateDirect(flacSamples.size * 4).order(ByteOrder.nativeOrder())
        for (s24 in flacSamples) {
            media3FloatIn.putFloat(((1.0 / 0x7FFFFFFF) * (s24 shl 8)).toFloat())
        }
        media3FloatIn.flip()
        proc32.queueInput(media3FloatIn)
        val out32 = proc32.output.order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(flacSamples.size * 4, out32.remaining())
        for (expected in flacSamples) {
            assertEquals(expected shl 8, out32.int)
        }

        // 3) Direct PCM_24BIT_PACKED -> PCM_32BIT lossless zero-pad
        val direct24To32 = BitPerfectOutputFormatProcessor(
            targetEncodingResolver = { _, _, _ -> AudioFormat.ENCODING_PCM_32BIT }
        )
        val directFmt = direct24To32.configure(AudioProcessor.AudioFormat(96_000, 2, C.ENCODING_PCM_24BIT))
        assertEquals(C.ENCODING_PCM_32BIT, directFmt.encoding)
        direct24To32.flush()
        val in24 = ByteBuffer.allocateDirect(6).order(ByteOrder.LITTLE_ENDIAN)
        val sA = 0x123456
        val sB = -0x234567
        in24.put((sA and 0xFF).toByte()).put(((sA shr 8) and 0xFF).toByte()).put(((sA shr 16) and 0xFF).toByte())
        in24.put((sB and 0xFF).toByte()).put(((sB shr 8) and 0xFF).toByte()).put(((sB shr 16) and 0xFF).toByte())
        in24.flip()
        direct24To32.queueInput(in24)
        val outDirect32 = direct24To32.output.order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(8, outDirect32.remaining())
        assertEquals(sA shl 8, outDirect32.int)
        assertEquals(sB shl 8, outDirect32.int)
    }
}
