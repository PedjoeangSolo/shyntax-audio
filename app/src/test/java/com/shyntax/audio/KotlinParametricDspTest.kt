package com.shyntax.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

class KotlinParametricDspTest {

    @Test
    fun settingsSerializeAndDeserializeRoundTripSafely() {
        val bands = KotlinProDspSettings.DEFAULT_PRO_PEQ_BANDS.toMutableList()
        bands[0] = ProParametricBandConfig(ProFilterType.LOW_SHELF, 2, 75f, 4.5f, 0.71f)
        bands[4] = ProParametricBandConfig(ProFilterType.NOTCH, 1, 2400f, 0f, 8.0f)
        bands[9] = ProParametricBandConfig(ProFilterType.HIGH_SHELF, 1, 12000f, -2.0f, 0.8f)

        val settings = KotlinProDspSettings(
            eqEnabled = true,
            proPeqEnabled = true,
            preampDb = -3.5f,
            parametricBands = bands,
            fineVolumeEnabled = true,
            fineVolumeStep = 72
        )
        val encoded = settings.serialize()
        val decoded = KotlinProDspSettings.deserialize(encoded)
        assertNotNull(decoded)
        decoded!!
        assertEquals(true, decoded.eqEnabled)
        assertEquals(true, decoded.proPeqEnabled)
        assertEquals(-3.5f, decoded.preampDb, 0.01f)
        assertEquals(true, decoded.fineVolumeEnabled)
        assertEquals(72, decoded.fineVolumeStep)
        assertEquals(ProFilterType.LOW_SHELF, decoded.parametricBands[0].filterType)
        assertEquals(2, decoded.parametricBands[0].slopeOrder)
        assertEquals(4.5f, decoded.parametricBands[0].gainDb, 0.05f)
        assertEquals(ProFilterType.NOTCH, decoded.parametricBands[4].filterType)
        assertEquals(8.0f, decoded.parametricBands[4].q, 0.05f)

        // Corrupt payloads return null safely
        assertNull(KotlinProDspSettings.deserialize(null))
        assertNull(KotlinProDspSettings.deserialize(""))
        assertNull(KotlinProDspSettings.deserialize("corrupt|data"))
        assertNull(KotlinProDspSettings.deserialize("v99,1,1,0,0,100|0,1,100,0,1"))
    }

    @Test
    fun allRbjBiquadFilterTypesAreStableAcrossExtremeRatesAndParameters() {
        val sampleRates = intArrayOf(44_100, 48_000, 96_000, 192_000, 384_000)
        val freqs = doubleArrayOf(10.0, 20.0, 100.0, 1000.0, 10_000.0, 20_000.0)
        val qs = doubleArrayOf(0.1, 0.7071, 2.0, 18.0)
        val gains = doubleArrayOf(-18.0, 0.0, 18.0)

        for (fs in sampleRates) {
            for (ft in ProFilterType.entries) {
                for (f in freqs) {
                    for (q in qs) {
                        for (g in gains) {
                            val coeffs = EqBiquadCoeffs.design(ft, fs, f, q, g)
                            assertTrue(
                                "Unstable biquad for $ft fs=$fs f=$f q=$q g=$g: $coeffs",
                                coeffs.isStable()
                            )
                        }
                    }
                }
            }
        }
    }

    @Test
    fun proParametricBiquadEngineActuallyBoostsNotchesAndHighPassesPcmAudio() {
        val fs = 48_000
        val frames = 8192

        // 1) Peaking +6 dB at 1 kHz boosts 1 kHz sine by ~+6 dB while leaving 100 Hz nearly flat.
        val peakBands = KotlinProDspSettings.DEFAULT_PRO_PEQ_BANDS.toMutableList()
        peakBands[0] = ProParametricBandConfig(ProFilterType.PEAKING, 1, 1000f, 6.0f, 2.0f)
        val peakEngine = KotlinBiquadDspEngine()
        peakEngine.configure(fs, 2)
        peakEngine.updateSettings(
            KotlinProDspSettings(eqEnabled = true, proPeqEnabled = true, preampDb = 0f, parametricBands = peakBands)
        )
        assertTrue(peakEngine.isProcessingActive())
        assertEquals(1, peakEngine.activeBiquadStageCount())

        val gain1kDb = measureSineGainDb(peakEngine, fs, 1000.0, frames)
        val gain100HzDb = measureSineGainDb(peakEngine, fs, 100.0, frames)
        assertEquals(6.0, gain1kDb, 0.35)
        assertEquals(0.0, gain100HzDb, 0.35)

        // 2) Notch at 1 kHz strongly attenuates 1 kHz sine (> 20 dB cut).
        val notchBands = KotlinProDspSettings.DEFAULT_PRO_PEQ_BANDS.toMutableList()
        notchBands[0] = ProParametricBandConfig(ProFilterType.NOTCH, 1, 1000f, 0f, 2.0f)
        val notchEngine = KotlinBiquadDspEngine()
        notchEngine.configure(fs, 2)
        notchEngine.updateSettings(
            KotlinProDspSettings(eqEnabled = true, proPeqEnabled = true, parametricBands = notchBands)
        )
        val notchGainDb = measureSineGainDb(notchEngine, fs, 1000.0, frames)
        assertTrue("Notch should cut 1 kHz strongly, got $notchGainDb dB", notchGainDb < -20.0)

        // 3) 24 dB/oct High-Pass at 500 Hz strongly attenuates 60 Hz (> 30 dB cut).
        val hpBands = KotlinProDspSettings.DEFAULT_PRO_PEQ_BANDS.toMutableList()
        hpBands[0] = ProParametricBandConfig(ProFilterType.HIGH_PASS, 2, 500f, 0f, 0.7071f)
        val hpEngine = KotlinBiquadDspEngine()
        hpEngine.configure(fs, 2)
        hpEngine.updateSettings(
            KotlinProDspSettings(eqEnabled = true, proPeqEnabled = true, parametricBands = hpBands)
        )
        assertEquals(2, hpEngine.activeBiquadStageCount())
        val hp60HzDb = measureSineGainDb(hpEngine, fs, 60.0, frames)
        assertTrue("24 dB/oct HPF@500Hz should heavily cut 60Hz, got $hp60HzDb dB", hp60HzDb < -30.0)
    }

    @Test
    fun eqResponseCurveMatchesPeakingAndBypass() {
        val bands = KotlinProDspSettings.DEFAULT_PRO_PEQ_BANDS.toMutableList()
        bands[0] = ProParametricBandConfig(ProFilterType.PEAKING, 1, 1000f, 6.0f, 2.0f)

        val active = EqResponse.computeProParametricCurve(
            eqEnabled = true,
            bands = bands,
            preampDb = -2.0f,
            sampleRateHz = 48_000
        )
        val near1k = active.points.minByOrNull { abs(it.frequencyHz - 1000.0) }!!
        // +6 dB peaking - 2 dB preamp = +4 dB at 1 kHz
        assertEquals(4.0, near1k.magnitudeDb, 0.25)

        val bypassed = EqResponse.computeProParametricCurve(
            eqEnabled = false,
            bands = bands,
            preampDb = -2.0f,
            sampleRateHz = 48_000
        )
        assertTrue(bypassed.points.all { abs(it.magnitudeDb) < 1e-6 })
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
    fun abSnapshotNormalizesAndDiagnosticsReportIsHonest() {
        val snap = EqAbSnapshot(
            graphicLevels = listOf(50f, Float.NaN, -50f),
            preampDb = 99f,
            proPeqEnabled = true,
            proBands = emptyList()
        ).normalized()
        assertEquals(31, snap.graphicLevels.size)
        assertEquals(12f, snap.graphicLevels[0], 0.001f)
        assertEquals(0f, snap.graphicLevels[1], 0.001f)
        assertEquals(-12f, snap.graphicLevels[2], 0.001f)
        assertEquals(12f, snap.preampDb, 0.001f)
        assertEquals(10, snap.proBands.size)

        val report = KotlinAudioDiagnostics.formatReport(
            KotlinAudioDiagnosticInput(
                appVersion = "1.7.0 (code 22)",
                deviceModel = "Test Device",
                mimeType = "audio/flac",
                sampleRateHz = 96_000,
                channels = 2,
                bitrateBps = 2_800_000,
                pcmEncodingLabel = "32-bit Float PCM",
                eqEnabled = true,
                eqBandCount = 31,
                proSettings = KotlinProDspSettings(eqEnabled = true, proPeqEnabled = true, fineVolumeEnabled = true, fineVolumeStep = 90),
                limiterEnabled = true,
                resamplerMode = "Otomatis",
                resamplerRateHz = 48_000,
                resamplerQuality = "Seimbang",
                speed = 1.0f,
                pitchSemitones = 0,
                peakDb = -3.2f,
                rmsDb = -14.5f,
                clippingSamples = 0L,
                outputs = listOf("Headphone" to "Headphone kabel")
            )
        )
        assertTrue(report.contains("SHYNTAX AUDIO (KOTLIN)"))
        assertTrue(report.contains("Parametrik Pro 10-Band"))
        assertTrue(report.contains("Langkah 90/100"))
        assertTrue(report.contains("khusus tersedia di edisi Shyntax Audio 2.0 Rust"))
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
