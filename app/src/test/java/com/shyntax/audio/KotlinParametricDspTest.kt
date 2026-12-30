package com.shyntax.audio

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

class KotlinParametricDspTest {

    @Test
    fun allRbjBiquadFilterTypesAreStableAcrossExtremeRatesAndParameters() {
        val sampleRates = intArrayOf(44_100, 48_000, 96_000, 192_000, 384_000)
        val freqs = doubleArrayOf(10.0, 20.0, 100.0, 1000.0, 10_000.0, 20_000.0)
        val qs = doubleArrayOf(0.1, 0.7071, 2.0, 18.0)
        val gains = doubleArrayOf(-18.0, 0.0, 18.0)

        for (fs in sampleRates) {
            for (ft in RustFilterType.entries) {
                for (f in freqs) {
                    for (q in qs) {
                        for (g in gains) {
                            val sections = EqBiquadCoeffs.designCascade(
                                type = ft,
                                slopeOrder = 2,
                                sampleRateHz = fs.toDouble(),
                                freqHz = f,
                                q = q,
                                gainDb = g
                            )
                            for (c in sections) {
                                assertTrue(
                                    "Unstable biquad for $ft fs=$fs f=$f q=$q g=$g: $c",
                                    c.b0.isFinite() && c.b1.isFinite() && c.b2.isFinite() &&
                                        c.a1.isFinite() && c.a2.isFinite() &&
                                        abs(c.a2) < 1.0 && abs(c.a1) < 1.0 + c.a2 + 1e-6
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    @Test
    fun proParametricBiquadEngineBoostsNotchesHighPassesAndAllPassesPcmAudio() {
        val fs = 48_000
        val frames = 8192

        // 1) Peaking +6 dB at 1 kHz boosts 1 kHz sine by ~+6 dB while leaving 100 Hz nearly flat.
        val peakBands = ProDspSettings.DEFAULT_PRO_PEQ_BANDS.toMutableList()
        peakBands[0] = ProParametricBandConfig(RustFilterType.PEAKING, 1, 1000f, 6.0f, 2.0f)
        val peakEngine = KotlinBiquadDspEngine()
        peakEngine.configure(fs, 2)
        peakEngine.updateSettings(
            eqEnabled = true,
            preampDb = 0f,
            proSettings = ProDspSettings(proPeqEnabled = true, parametricBands = peakBands)
        )
        assertTrue(peakEngine.isProcessingActive())
        assertEquals(1, peakEngine.activeBiquadStageCount())

        val gain1kDb = measureSineGainDb(peakEngine, fs, 1000.0, frames)
        val gain100HzDb = measureSineGainDb(peakEngine, fs, 100.0, frames)
        assertEquals(6.0, gain1kDb, 0.35)
        assertEquals(0.0, gain100HzDb, 0.35)

        // 2) Notch at 1 kHz strongly attenuates 1 kHz sine (> 20 dB cut).
        val notchBands = ProDspSettings.DEFAULT_PRO_PEQ_BANDS.toMutableList()
        notchBands[0] = ProParametricBandConfig(RustFilterType.NOTCH, 1, 1000f, 0f, 2.0f)
        val notchEngine = KotlinBiquadDspEngine()
        notchEngine.configure(fs, 2)
        notchEngine.updateSettings(
            eqEnabled = true,
            preampDb = 0f,
            proSettings = ProDspSettings(proPeqEnabled = true, parametricBands = notchBands)
        )
        val notchGainDb = measureSineGainDb(notchEngine, fs, 1000.0, frames)
        assertTrue("Notch should cut 1 kHz strongly, got $notchGainDb dB", notchGainDb < -20.0)

        // 3) 48 dB/oct High-Pass (slopeOrder=4) at 500 Hz builds 4 cascaded biquads and strongly cuts 60 Hz.
        val hpBands = ProDspSettings.DEFAULT_PRO_PEQ_BANDS.toMutableList()
        hpBands[0] = ProParametricBandConfig(RustFilterType.HIGH_PASS, 4, 500f, 0f, 0.7071f)
        val hpEngine = KotlinBiquadDspEngine()
        hpEngine.configure(fs, 2)
        hpEngine.updateSettings(
            eqEnabled = true,
            preampDb = 0f,
            proSettings = ProDspSettings(proPeqEnabled = true, parametricBands = hpBands)
        )
        assertEquals(4, hpEngine.activeBiquadStageCount())
        val hp60HzDb = measureSineGainDb(hpEngine, fs, 60.0, frames)
        assertTrue("48 dB/oct HPF@500Hz should heavily cut 60Hz, got $hp60HzDb dB", hp60HzDb < -50.0)

        // 4) All-Pass preserves flat unity magnitude (0 dB) across frequency.
        val apBands = ProDspSettings.DEFAULT_PRO_PEQ_BANDS.toMutableList()
        apBands[0] = ProParametricBandConfig(RustFilterType.ALL_PASS, 1, 1000f, 0f, 1.0f)
        val apEngine = KotlinBiquadDspEngine()
        apEngine.configure(fs, 2)
        apEngine.updateSettings(
            eqEnabled = true,
            preampDb = 0f,
            proSettings = ProDspSettings(proPeqEnabled = true, parametricBands = apBands)
        )
        assertEquals(0.0, measureSineGainDb(apEngine, fs, 1000.0, frames), 0.15)
    }

    @Test
    fun channelAndPhaseUtilitiesSwapInvertAndSoloMidSideAccurately() {
        val engine = KotlinBiquadDspEngine()
        engine.configure(48_000, 2)

        // Swap L <-> R
        engine.updateSettings(
            eqEnabled = false,
            preampDb = 0f,
            proSettings = ProDspSettings(swapLr = true)
        )
        assertTrue(engine.isProcessingActive())
        val swapFrame = doubleArrayOf(0.6, -0.2)
        engine.processFrameInPlace(swapFrame)
        assertEquals(-0.2, swapFrame[0], 1e-9)
        assertEquals(0.6, swapFrame[1], 1e-9)

        // Invert L only
        engine.updateSettings(
            eqEnabled = false,
            preampDb = 0f,
            proSettings = ProDspSettings(invertL = true)
        )
        val invL = doubleArrayOf(0.4, 0.3)
        engine.processFrameInPlace(invL)
        assertEquals(-0.4, invL[0], 1e-9)
        assertEquals(0.3, invL[1], 1e-9)

        // Invert R only
        engine.updateSettings(
            eqEnabled = false,
            preampDb = 0f,
            proSettings = ProDspSettings(invertR = true)
        )
        val invR = doubleArrayOf(0.4, 0.3)
        engine.processFrameInPlace(invR)
        assertEquals(0.4, invR[0], 1e-9)
        assertEquals(-0.3, invR[1], 1e-9)

        // Mid Solo (Mono): M = (L + R) * 0.5
        engine.updateSettings(
            eqEnabled = false,
            preampDb = 0f,
            proSettings = ProDspSettings(msMonitorMode = MsMonitorMode.MID_ONLY)
        )
        val midFrame = doubleArrayOf(0.8, 0.2)
        engine.processFrameInPlace(midFrame)
        assertEquals(0.5, midFrame[0], 1e-9)
        assertEquals(0.5, midFrame[1], 1e-9)

        // Side Solo (L - R): S = (L - R) * 0.5 -> [S, -S]
        engine.updateSettings(
            eqEnabled = false,
            preampDb = 0f,
            proSettings = ProDspSettings(msMonitorMode = MsMonitorMode.SIDE_ONLY)
        )
        val sideFrame = doubleArrayOf(0.8, 0.2)
        engine.processFrameInPlace(sideFrame)
        assertEquals(0.3, sideFrame[0], 1e-9)
        assertEquals(-0.3, sideFrame[1], 1e-9)
    }

    @Test
    fun parametricProcessorIsBitExactWhenBitPerfectIsActive() {
        val proSettings = ProDspController.VersionedSettings(
            version = 1L,
            settings = ProDspSettings(
                proPeqEnabled = true,
                swapLr = true,
                invertL = true
            )
        )
        val processor = ShyntaxParametricDspProcessor(
            coordinator = null,
            proSettingsProvider = { proSettings },
            bypassProvider = { true }
        )
        val format = AudioProcessor.AudioFormat(96_000, 2, C.ENCODING_PCM_FLOAT)
        assertEquals(format, processor.configure(format))
        processor.flush()

        val raw = ByteBuffer.allocateDirect(16).order(ByteOrder.LITTLE_ENDIAN)
            .putFloat(0.6f).putFloat(-0.2f).putFloat(-0.0f).putFloat(0.125f)
        raw.flip()
        val expected = ByteArray(16)
        raw.duplicate().get(expected)

        processor.queueInput(raw)
        val out = processor.getOutput()
        val actual = ByteArray(out.remaining())
        out.get(actual)
        assertArrayEquals("Bit-Perfect USB must bypass Kotlin Pro PEQ & Channel/Phase bit-exactly", expected, actual)
    }

    @Test
    fun rtaLogCurveLocalizesSineWaveFrequency() {
        val fs = 48_000
        val n = 1024
        val sine1k = FloatArray(n) { i -> sin(2.0 * PI * 1000.0 * i / fs).toFloat() * 0.8f }
        val rta = PcmVisualizerMath.computeLogRtaCurve(sine1k, fs, points = 48)
        var peakIdx = 0
        for (i in rta.indices) {
            if (rta[i] > rta[peakIdx]) peakIdx = i
        }
        val expectedIdx = (EqResponse.logPositionFor(1000.0) * 47f).toInt()
        assertTrue(
            "RTA peak index $peakIdx should be near expected 1 kHz bin $expectedIdx",
            abs(peakIdx - expectedIdx) <= 2
        )
        assertTrue("RTA peak should be strong (> 0.7)", rta[peakIdx] > 0.7f)
    }

    @Test
    fun pureKotlinRoutingNeverTriggersNativeFallbackWarning() {
        for (mode in DspProcessingMode.entries) {
            val policy = DspRoutingDecision.resolve(
                requestedMode = mode,
                nativeLibraryStatus = NativeLoadStatus.Unavailable("pure kotlin"),
                streamConfigured = true,
                formatSupported = true,
                formatDescription = "96000 Hz • 2 ch • 32-bit Float PCM",
                sessionNativeFailed = false,
                sessionFailureReason = null
            )
            assertFalse("Pure Kotlin edition must never show fallbackActive for $mode", policy.fallbackActive)
            assertFalse("Pure Kotlin edition must never enable runRustDsp for $mode", policy.runRustDsp)
        }
    }

    private fun measureSineGainDb(engine: KotlinBiquadDspEngine, fs: Int, freqHz: Double, frames: Int): Double {
        engine.reset()
        val input = FloatArray(frames * 2) { idx ->
            sin(2.0 * PI * freqHz * (idx / 2) / fs).toFloat() * 0.25f
        }
        val output = input.copyOf()
        engine.processInterleavedFloat(output)
        val inRms = rmsTail(input)
        val outRms = rmsTail(output)
        return 20.0 * log10((outRms / inRms).coerceAtLeast(1e-9))
    }

    private fun rmsTail(samples: FloatArray): Double {
        var sumSq = 0.0
        val start = samples.size / 2
        val count = samples.size - start
        for (i in start until samples.size) {
            val v = samples[i].toDouble()
            sumSq += v * v
        }
        return sqrt(sumSq / count.coerceAtLeast(1))
    }
}
