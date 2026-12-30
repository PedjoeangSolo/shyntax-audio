package com.shyntax.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure JVM frequency-response calculator mirroring the Native (Rust) RBJ biquad
 * tone chain in `rust-dsp/src/biquad.rs`, `params.rs`, and `engine.rs`.
 *
 * Scope:
 * - Preamp (-12..+12 dB)
 * - Active EQ bands when `eqEnabled == true` (Graphic 31, Graphic 10, or Parametric 5)
 * - Bass Boost LowShelf at 100 Hz (0..100% -> 0..+9 dB, Q = 1/sqrt(2))
 * - Treble HighShelf at 6300 Hz (-12..+12 dB, Q = 1/sqrt(2))
 *
 * Preamp and both tone shelves apply in Rust independently of `eqEnabled`.
 * Dynamic loudness, stereo reverb, stereo width, and peak limiter are intentionally
 * excluded because they are nonlinear/time-varying or spatial rather than a static
 * linear magnitude curve.
 *
 * Contains zero Android or Compose imports so it can be unit-tested on plain JVM
 * and never touches the audio thread.
 */
enum class EqCurveMode {
    GRAPHIC_31,
    GRAPHIC_10,
    PARAMETRIC
}

/**
 * Single point on the log-frequency magnitude response curve.
 *
 * @property frequencyHz Evaluation frequency in Hz.
 * @property logPosition Normalized horizontal position in `[0f, 1f]` across `20 Hz..20 kHz`.
 * @property magnitudeDb Total magnitude response in dB at [frequencyHz].
 */
data class EqResponsePoint(
    val frequencyHz: Double,
    val logPosition: Float,
    val magnitudeDb: Double
)

/**
 * Complete computed magnitude response curve plus automatic vertical scale.
 */
data class EqResponseCurve(
    val sampleRateHz: Int,
    val points: List<EqResponsePoint>,
    val minDb: Double,
    val maxDb: Double,
    val scaleHalfRangeDb: Int
)

/**
 * Normalized second-order IIR biquad coefficients for
 * `H(z) = (b0 + b1*z^-1 + b2*z^-2) / (1 + a1*z^-1 + a2*z^-2)`.
 */
data class EqBiquadCoeffs(
    val b0: Double,
    val b1: Double,
    val b2: Double,
    val a1: Double,
    val a2: Double
) {
    fun isIdentity(): Boolean =
        b0 == 1.0 && b1 == 0.0 && b2 == 0.0 && a1 == 0.0 && a2 == 0.0

    /**
     * Schur-Cohn stability criterion for `1 + a1*z^-1 + a2*z^-2`, matching `biquad.rs`.
     */
    fun isStable(): Boolean =
        b0.isFinite() &&
            b1.isFinite() &&
            b2.isFinite() &&
            a1.isFinite() &&
            a2.isFinite() &&
            abs(a2) < 1.0 &&
            abs(a1) < 1.0 + a2

    /**
     * Evaluates `20 * log10(|H(e^(j*w))|)` at [freqHz] using the numerically well-conditioned
     * half-angle `phi = sin^2(pi * f / fs)` identity so low frequencies at high sample
     * rates (e.g. 20 Hz at 384 kHz) avoid catastrophic cancellation.
     */
    fun magnitudeDb(freqHz: Double, sampleRateHz: Int): Double {
        if (isIdentity()) return 0.0
        if (!freqHz.isFinite() || freqHz <= 0.0 || sampleRateHz <= 0) return 0.0
        val fs = sampleRateHz.toDouble()
        val halfW = PI * freqHz / fs
        val sinHalfW = sin(halfW)
        val phi = sinHalfW * sinHalfW

        val sumB = b0 + b1 + b2
        val sumA = 1.0 + a1 + a2
        val numMagSq = sumB * sumB -
            4.0 * (b0 * b1 + 4.0 * b0 * b2 + b1 * b2) * phi +
            16.0 * b0 * b2 * phi * phi
        val denMagSq = sumA * sumA -
            4.0 * (a1 + 4.0 * a2 + a1 * a2) * phi +
            16.0 * a2 * phi * phi

        if (!numMagSq.isFinite() || !denMagSq.isFinite()) return 0.0
        val ratio = max(numMagSq, MIN_MAG_SQ) / max(denMagSq, MIN_MAG_SQ)
        val db = 10.0 * log10(ratio)
        return if (db.isFinite()) db else 0.0
    }

    companion object {
        private const val MIN_MAG_SQ: Double = 1.0e-30

        val IDENTITY = EqBiquadCoeffs(
            b0 = 1.0,
            b1 = 0.0,
            b2 = 0.0,
            a1 = 0.0,
            a2 = 0.0
        )

        /**
         * Designs stable `f64` RBJ Audio EQ Cookbook coefficients mirroring
         * `BiquadCoeffs::design` in `rust-dsp/src/biquad.rs`.
         */
        fun design(
            filterType: RustFilterType,
            sampleRateHz: Int,
            freqHz: Double,
            q: Double,
            gainDb: Double
        ): EqBiquadCoeffs {
            if (filterType == RustFilterType.BYPASS ||
                sampleRateHz <= 0 ||
                !freqHz.isFinite() ||
                !q.isFinite() ||
                !gainDb.isFinite()
            ) {
                return IDENTITY
            }

            val unityAtZeroDb = filterType == RustFilterType.PEAKING ||
                filterType == RustFilterType.LOW_SHELF ||
                filterType == RustFilterType.HIGH_SHELF
            if (unityAtZeroDb && abs(gainDb) < 1.0e-9) {
                return IDENTITY
            }

            val fs = sampleRateHz.toDouble()
            val maxFreq = max(fs * EqResponse.NYQUIST_SAFETY_RATIO, EqResponse.MIN_FILTER_FREQ_HZ)
            val f0 = freqHz.coerceIn(EqResponse.MIN_FILTER_FREQ_HZ, maxFreq)
            val safeQ = q.coerceIn(EqResponse.MIN_FILTER_Q, EqResponse.MAX_FILTER_Q)

            val w0 = 2.0 * PI * f0 / fs
            val sinW0 = sin(w0)
            val cosW0 = cos(w0)
            val alpha = sinW0 / (2.0 * safeQ)

            val rawB0: Double
            val rawB1: Double
            val rawB2: Double
            val rawA0: Double
            val rawA1: Double
            val rawA2: Double

            when (filterType) {
                RustFilterType.BYPASS -> return IDENTITY
                RustFilterType.LOW_PASS -> {
                    val oneMinusCos = 1.0 - cosW0
                    rawB0 = oneMinusCos * 0.5
                    rawB1 = oneMinusCos
                    rawB2 = oneMinusCos * 0.5
                    rawA0 = 1.0 + alpha
                    rawA1 = -2.0 * cosW0
                    rawA2 = 1.0 - alpha
                }
                RustFilterType.HIGH_PASS -> {
                    val onePlusCos = 1.0 + cosW0
                    rawB0 = onePlusCos * 0.5
                    rawB1 = -onePlusCos
                    rawB2 = onePlusCos * 0.5
                    rawA0 = 1.0 + alpha
                    rawA1 = -2.0 * cosW0
                    rawA2 = 1.0 - alpha
                }
                RustFilterType.BAND_PASS -> {
                    rawB0 = alpha
                    rawB1 = 0.0
                    rawB2 = -alpha
                    rawA0 = 1.0 + alpha
                    rawA1 = -2.0 * cosW0
                    rawA2 = 1.0 - alpha
                }
                RustFilterType.NOTCH -> {
                    rawB0 = 1.0
                    rawB1 = -2.0 * cosW0
                    rawB2 = 1.0
                    rawA0 = 1.0 + alpha
                    rawA1 = -2.0 * cosW0
                    rawA2 = 1.0 - alpha
                }
                RustFilterType.ALL_PASS -> {
                    rawB0 = 1.0 - alpha
                    rawB1 = -2.0 * cosW0
                    rawB2 = 1.0 + alpha
                    rawA0 = 1.0 + alpha
                    rawA1 = -2.0 * cosW0
                    rawA2 = 1.0 - alpha
                }
                RustFilterType.PEAKING -> {
                    val a = 10.0.pow(gainDb / 40.0)
                    val alphaMulA = alpha * a
                    val alphaDivA = alpha / a
                    rawB0 = 1.0 + alphaMulA
                    rawB1 = -2.0 * cosW0
                    rawB2 = 1.0 - alphaMulA
                    rawA0 = 1.0 + alphaDivA
                    rawA1 = -2.0 * cosW0
                    rawA2 = 1.0 - alphaDivA
                }
                RustFilterType.LOW_SHELF -> {
                    val a = 10.0.pow(gainDb / 40.0)
                    val beta = 2.0 * sqrt(a) * alpha
                    val aPlus1 = a + 1.0
                    val aMinus1 = a - 1.0
                    val aMinus1Cos = aMinus1 * cosW0
                    val aPlus1Cos = aPlus1 * cosW0
                    rawB0 = a * (aPlus1 - aMinus1Cos + beta)
                    rawB1 = 2.0 * a * (aMinus1 - aPlus1Cos)
                    rawB2 = a * (aPlus1 - aMinus1Cos - beta)
                    rawA0 = aPlus1 + aMinus1Cos + beta
                    rawA1 = -2.0 * (aMinus1 + aPlus1Cos)
                    rawA2 = aPlus1 + aMinus1Cos - beta
                }
                RustFilterType.HIGH_SHELF -> {
                    val a = 10.0.pow(gainDb / 40.0)
                    val beta = 2.0 * sqrt(a) * alpha
                    val aPlus1 = a + 1.0
                    val aMinus1 = a - 1.0
                    val aMinus1Cos = aMinus1 * cosW0
                    val aPlus1Cos = aPlus1 * cosW0
                    rawB0 = a * (aPlus1 + aMinus1Cos + beta)
                    rawB1 = -2.0 * a * (aMinus1 + aPlus1Cos)
                    rawB2 = a * (aPlus1 + aMinus1Cos - beta)
                    rawA0 = aPlus1 - aMinus1Cos + beta
                    rawA1 = 2.0 * (aMinus1 - aPlus1Cos)
                    rawA2 = aPlus1 - aMinus1Cos - beta
                }
            }

            if (!rawA0.isFinite() || abs(rawA0) < 1.0e-12) {
                return IDENTITY
            }
            val invA0 = 1.0 / rawA0
            val coeffs = EqBiquadCoeffs(
                b0 = rawB0 * invA0,
                b1 = rawB1 * invA0,
                b2 = rawB2 * invA0,
                a1 = rawA1 * invA0,
                a2 = rawA2 * invA0
            )
            return if (coeffs.isStable()) coeffs else IDENTITY
        }

        /**
         * Designs a cascaded multi-stage biquad (`slopeOrder` in `1..4` -> 12/24/36/48 dB/oct),
         * mirroring `BiquadCoeffs::design_cascade` in `rust-dsp/src/biquad.rs`.
         */
        fun designCascade(
            filterType: RustFilterType,
            sampleRateHz: Int,
            freqHz: Double,
            q: Double,
            gainDb: Double,
            slopeOrder: Int
        ): List<EqBiquadCoeffs> {
            val count = slopeOrder.coerceIn(1, 4)
            if (filterType == RustFilterType.BYPASS ||
                (filterType.isUnityAtZeroDb && abs(gainDb) < 1.0e-9)
            ) {
                return emptyList()
            }
            if (count == 1) {
                val c = design(filterType, sampleRateHz, freqHz, q, gainDb)
                return if (c.isIdentity()) emptyList() else listOf(c)
            }
            val out = ArrayList<EqBiquadCoeffs>(count)
            when (filterType) {
                RustFilterType.LOW_PASS, RustFilterType.HIGH_PASS -> {
                    val totalPoles = (count * 2).toDouble()
                    val qScale = (q / (1.0 / sqrt(2.0))).coerceIn(0.25, 4.0)
                    for (k in 0 until count) {
                        val theta = PI * (2.0 * k + 1.0) / (2.0 * totalPoles)
                        val butterQ = 1.0 / (2.0 * cos(theta))
                        val stageQ = if (k == count - 1) butterQ * qScale else butterQ
                        val c = design(filterType, sampleRateHz, freqHz, stageQ, 0.0)
                        if (!c.isIdentity()) out.add(c)
                    }
                }
                RustFilterType.PEAKING, RustFilterType.LOW_SHELF, RustFilterType.HIGH_SHELF -> {
                    val perStageGain = gainDb / count.toDouble()
                    for (k in 0 until count) {
                        val c = design(filterType, sampleRateHz, freqHz, q, perStageGain)
                        if (!c.isIdentity()) out.add(c)
                    }
                }
                else -> {
                    for (k in 0 until count) {
                        val c = design(filterType, sampleRateHz, freqHz, q, 0.0)
                        if (!c.isIdentity()) out.add(c)
                    }
                }
            }
            return out
        }
    }
}

object EqResponse {
    const val DEFAULT_SAMPLE_RATE_HZ: Int = 48_000
    const val DEFAULT_POINT_COUNT: Int = 240
    const val MIN_CURVE_FREQ_HZ: Double = 20.0
    const val MAX_CURVE_FREQ_HZ: Double = 20_000.0

    /** Matches `NYQUIST_SAFETY_RATIO` in `rust-dsp/src/biquad.rs`. */
    const val NYQUIST_SAFETY_RATIO: Double = 0.48
    /** Matches `MIN_FILTER_FREQ_HZ` in `rust-dsp/src/biquad.rs`. */
    const val MIN_FILTER_FREQ_HZ: Double = 10.0
    /** Matches `MIN_FILTER_Q` in `rust-dsp/src/biquad.rs`. */
    const val MIN_FILTER_Q: Double = 0.1
    /** Matches `MAX_FILTER_Q` in `rust-dsp/src/biquad.rs`. */
    const val MAX_FILTER_Q: Double = 20.0

    /** ISO 1/3-octave center frequencies (Hz), matching `GRAPHIC_31_FREQS_HZ` in `params.rs`. */
    val GRAPHIC_31_FREQS_HZ: DoubleArray = doubleArrayOf(
        20.0, 25.0, 31.5, 40.0, 50.0, 63.0, 80.0, 100.0, 125.0, 160.0, 200.0, 250.0,
        315.0, 400.0, 500.0, 630.0, 800.0, 1_000.0, 1_250.0, 1_600.0, 2_000.0, 2_500.0,
        3_150.0, 4_000.0, 5_000.0, 6_300.0, 8_000.0, 10_000.0, 12_500.0, 16_000.0, 20_000.0
    )

    /** 1-octave center frequencies (Hz), matching `GRAPHIC_10_FREQS_HZ` in `params.rs`. */
    val GRAPHIC_10_FREQS_HZ: DoubleArray = doubleArrayOf(
        31.0, 62.0, 125.0, 250.0, 500.0, 1_000.0, 2_000.0, 4_000.0, 8_000.0, 16_000.0
    )

    /** Constant-Q for 1/3-octave graphic bands, matching `GRAPHIC_31_Q` in `params.rs`. */
    const val GRAPHIC_31_Q: Double = 4.318_473_171_369_986

    /** Constant-Q for 1-octave graphic bands, matching `GRAPHIC_10_Q` in `params.rs`. */
    val GRAPHIC_10_Q: Double = sqrt(2.0)

    /** Bass Boost shelf corner frequency (Hz), matching `BASS_SHELF_FREQ_HZ` in `engine.rs`. */
    const val BASS_SHELF_FREQ_HZ: Double = 100.0

    /** Maximum Bass Boost gain at 100% (`0..100% -> 0..+9.0 dB`), matching `engine.rs`. */
    const val BASS_MAX_GAIN_DB: Double = 9.0

    /** Treble shelf midpoint frequency (Hz), matching `TREBLE_SHELF_FREQ_HZ` in `engine.rs`. */
    const val TREBLE_SHELF_FREQ_HZ: Double = 6_300.0

    /** Butterworth shelf Q (`1 / sqrt(2)`), matching `TONE_SHELF_Q` in `engine.rs`. */
    val TONE_SHELF_Q: Double = 1.0 / sqrt(2.0)

    private val SCALE_STEPS_DB: IntArray = intArrayOf(12, 18, 24, 36, 48)
    private val LN_MIN_CURVE_FREQ: Double = ln(MIN_CURVE_FREQ_HZ)
    private val LN_CURVE_SPAN: Double = ln(MAX_CURVE_FREQ_HZ / MIN_CURVE_FREQ_HZ)

    /**
     * Returns `true` when [freqHz] lies inside `[10 Hz, 0.48 * sampleRateHz]`.
     * Graphic bands above `0.48 * fs` are skipped instead of stacked on the Nyquist ceiling.
     */
    fun isRepresentableFrequency(freqHz: Double, sampleRateHz: Int): Boolean {
        if (!freqHz.isFinite() || sampleRateHz <= 0) return false
        val maxFreq = sampleRateHz.toDouble() * NYQUIST_SAFETY_RATIO
        return freqHz >= MIN_FILTER_FREQ_HZ && freqHz <= maxFreq
    }

    /**
     * Maps a frequency in `[20 Hz, 20 kHz]` to normalized horizontal position `[0f, 1f]`.
     */
    fun logPositionFor(freqHz: Double): Float {
        if (!freqHz.isFinite() || freqHz <= MIN_CURVE_FREQ_HZ) return 0f
        if (freqHz >= MAX_CURVE_FREQ_HZ) return 1f
        return ((ln(freqHz) - LN_MIN_CURVE_FREQ) / LN_CURVE_SPAN).toFloat().coerceIn(0f, 1f)
    }

    /**
     * Selects a symmetric ±dB chart scale (`12 / 18 / 24 / 36 / 48`, or next multiple of 12)
     * that is strictly >= [maxAbsDb] so the curve is never clipped silently.
     */
    fun selectScaleHalfRangeDb(maxAbsDb: Double): Int {
        val safeMax = if (maxAbsDb.isFinite() && maxAbsDb > 0.0) maxAbsDb else 0.0
        for (step in SCALE_STEPS_DB) {
            if (safeMax <= step.toDouble()) return step
        }
        return (ceil(safeMax / 12.0).toInt().coerceAtLeast(5)) * 12
    }

    /**
     * Builds the active biquad chain (excluding constant preamp) matching `rust-dsp/src/engine.rs`.
     */
    fun buildFilterChain(
        mode: EqCurveMode,
        eqEnabled: Boolean,
        graphicLevelsDb: List<Float>,
        parametricFrequenciesHz: List<Float> = AudioEffectSettings.DEFAULT_PARAMETRIC_FREQUENCIES,
        parametricGainsDb: List<Float> = AudioEffectSettings.DEFAULT_PARAMETRIC_GAINS,
        parametricQs: List<Float> = AudioEffectSettings.DEFAULT_PARAMETRIC_QS,
        bassBoostPercent: Int = 0,
        trebleDb: Int = 0,
        sampleRateHz: Int = DEFAULT_SAMPLE_RATE_HZ,
        parametricFilterTypes: List<RustFilterType> = AudioEffectSettings.DEFAULT_PARAMETRIC_FILTER_TYPES
    ): List<EqBiquadCoeffs> {
        val fs = normalizeSampleRate(sampleRateHz)
        val filters = ArrayList<EqBiquadCoeffs>(33)

        if (eqEnabled) {
            when (mode) {
                EqCurveMode.GRAPHIC_31 -> {
                    for (i in GRAPHIC_31_FREQS_HZ.indices) {
                        val freq = GRAPHIC_31_FREQS_HZ[i]
                        if (!isRepresentableFrequency(freq, fs)) continue
                        val gain = sanitizeGainDb(graphicLevelsDb.getOrElse(i) { 0f })
                        if (abs(gain) < 1.0e-5) continue
                        val c = EqBiquadCoeffs.design(RustFilterType.PEAKING, fs, freq, GRAPHIC_31_Q, gain)
                        if (!c.isIdentity()) filters.add(c)
                    }
                }
                EqCurveMode.GRAPHIC_10 -> {
                    for (i in GRAPHIC_10_FREQS_HZ.indices) {
                        val freq = GRAPHIC_10_FREQS_HZ[i]
                        if (!isRepresentableFrequency(freq, fs)) continue
                        // Exact same 10-band index mapping as RustDspParams.fromAudioEffectSettings.
                        val sourceIndex = (i * 30 / 9).coerceIn(0, 30)
                        val gain = sanitizeGainDb(graphicLevelsDb.getOrElse(sourceIndex) { 0f })
                        if (abs(gain) < 1.0e-5) continue
                        val c = EqBiquadCoeffs.design(RustFilterType.PEAKING, fs, freq, GRAPHIC_10_Q, gain)
                        if (!c.isIdentity()) filters.add(c)
                    }
                }
                EqCurveMode.PARAMETRIC -> {
                    val count = minOf(
                        AudioEffectSettings.PARAMETRIC_BAND_COUNT,
                        parametricFrequenciesHz.size,
                        parametricGainsDb.size,
                        parametricQs.size
                    )
                    for (i in 0 until count) {
                        val filterType = parametricFilterTypes.getOrElse(i) { RustFilterType.PEAKING }
                        if (filterType == RustFilterType.BYPASS) continue
                        val freq = parametricFrequenciesHz[i].toDouble()
                        val gain = sanitizeGainDb(parametricGainsDb[i])
                        val q = parametricQs[i].toDouble()
                        val isPassFilter = filterType == RustFilterType.LOW_PASS || filterType == RustFilterType.HIGH_PASS
                        if (!freq.isFinite() || !q.isFinite() || (!isPassFilter && abs(gain) < 1.0e-5)) continue
                        val c = EqBiquadCoeffs.design(filterType, fs, freq, q, gain)
                        if (!c.isIdentity()) filters.add(c)
                    }
                }
            }
        }

        // Bass and Treble shelves run in Rust independently of `eqEnabled`.
        val bassGainDb = bassBoostPercent.coerceIn(0, 100) / 100.0 * BASS_MAX_GAIN_DB
        if (abs(bassGainDb) >= 1.0e-5 && isRepresentableFrequency(BASS_SHELF_FREQ_HZ, fs)) {
            val c = EqBiquadCoeffs.design(RustFilterType.LOW_SHELF, fs, BASS_SHELF_FREQ_HZ, TONE_SHELF_Q, bassGainDb)
            if (!c.isIdentity()) filters.add(c)
        }

        val trebleGainDb = trebleDb.coerceIn(-12, 12).toDouble()
        if (abs(trebleGainDb) >= 1.0e-5 && isRepresentableFrequency(TREBLE_SHELF_FREQ_HZ, fs)) {
            val c = EqBiquadCoeffs.design(RustFilterType.HIGH_SHELF, fs, TREBLE_SHELF_FREQ_HZ, TONE_SHELF_Q, trebleGainDb)
            if (!c.isIdentity()) filters.add(c)
        }

        return filters
    }

    /**
     * Evaluates the total Native tone magnitude (dB) at a single frequency [freqHz].
     */
    fun evaluateAt(
        freqHz: Double,
        mode: EqCurveMode,
        eqEnabled: Boolean,
        preampDb: Float = 0f,
        graphicLevelsDb: List<Float> = AudioEffectSettings.DEFAULT_EQ_LEVELS,
        parametricFrequenciesHz: List<Float> = AudioEffectSettings.DEFAULT_PARAMETRIC_FREQUENCIES,
        parametricGainsDb: List<Float> = AudioEffectSettings.DEFAULT_PARAMETRIC_GAINS,
        parametricQs: List<Float> = AudioEffectSettings.DEFAULT_PARAMETRIC_QS,
        bassBoostPercent: Int = 0,
        trebleDb: Int = 0,
        sampleRateHz: Int = DEFAULT_SAMPLE_RATE_HZ,
        parametricFilterTypes: List<RustFilterType> = AudioEffectSettings.DEFAULT_PARAMETRIC_FILTER_TYPES
    ): Double {
        val fs = normalizeSampleRate(sampleRateHz)
        val safePreamp = sanitizeGainDb(preampDb)
        val filters = buildFilterChain(
            mode = mode,
            eqEnabled = eqEnabled,
            graphicLevelsDb = graphicLevelsDb,
            parametricFrequenciesHz = parametricFrequenciesHz,
            parametricGainsDb = parametricGainsDb,
            parametricQs = parametricQs,
            bassBoostPercent = bassBoostPercent,
            trebleDb = trebleDb,
            sampleRateHz = fs,
            parametricFilterTypes = parametricFilterTypes
        )
        var totalDb = safePreamp
        for (filter in filters) {
            totalDb += filter.magnitudeDb(freqHz, fs)
        }
        return if (totalDb.isFinite()) totalDb else 0.0
    }

    /**
     * Computes a log-spaced magnitude curve from 20 Hz to 20 kHz, merging active band
     * center frequencies so high-Q peaks are never missed.
     */
    fun computeCurve(
        mode: EqCurveMode,
        eqEnabled: Boolean,
        preampDb: Float = 0f,
        graphicLevelsDb: List<Float> = AudioEffectSettings.DEFAULT_EQ_LEVELS,
        parametricFrequenciesHz: List<Float> = AudioEffectSettings.DEFAULT_PARAMETRIC_FREQUENCIES,
        parametricGainsDb: List<Float> = AudioEffectSettings.DEFAULT_PARAMETRIC_GAINS,
        parametricQs: List<Float> = AudioEffectSettings.DEFAULT_PARAMETRIC_QS,
        bassBoostPercent: Int = 0,
        trebleDb: Int = 0,
        sampleRateHz: Int = DEFAULT_SAMPLE_RATE_HZ,
        pointCount: Int = DEFAULT_POINT_COUNT,
        parametricFilterTypes: List<RustFilterType> = AudioEffectSettings.DEFAULT_PARAMETRIC_FILTER_TYPES
    ): EqResponseCurve {
        val fs = normalizeSampleRate(sampleRateHz)
        val safePreamp = sanitizeGainDb(preampDb)
        val filters = buildFilterChain(
            mode = mode,
            eqEnabled = eqEnabled,
            graphicLevelsDb = graphicLevelsDb,
            parametricFrequenciesHz = parametricFrequenciesHz,
            parametricGainsDb = parametricGainsDb,
            parametricQs = parametricQs,
            bassBoostPercent = bassBoostPercent,
            trebleDb = trebleDb,
            sampleRateHz = fs,
            parametricFilterTypes = parametricFilterTypes
        )

        val extraCenters = collectActiveCenterFrequencies(
            mode = mode,
            eqEnabled = eqEnabled,
            parametricFrequenciesHz = parametricFrequenciesHz,
            fs = fs
        )
        val frequencies = buildEvaluationFrequencies(pointCount.coerceAtLeast(32), extraCenters)

        val points = ArrayList<EqResponsePoint>(frequencies.size)
        var minDb = Double.POSITIVE_INFINITY
        var maxDb = Double.NEGATIVE_INFINITY
        for (f in frequencies) {
            var totalDb = safePreamp
            for (filter in filters) {
                totalDb += filter.magnitudeDb(f, fs)
            }
            val safeDb = if (totalDb.isFinite()) totalDb else 0.0
            if (safeDb < minDb) minDb = safeDb
            if (safeDb > maxDb) maxDb = safeDb
            points.add(
                EqResponsePoint(
                    frequencyHz = f,
                    logPosition = logPositionFor(f),
                    magnitudeDb = safeDb
                )
            )
        }

        if (!minDb.isFinite()) minDb = 0.0
        if (!maxDb.isFinite()) maxDb = 0.0
        val extreme = max(abs(minDb), abs(maxDb))
        return EqResponseCurve(
            sampleRateHz = fs,
            points = points,
            minDb = minDb,
            maxDb = maxDb,
            scaleHalfRangeDb = selectScaleHalfRangeDb(extreme)
        )
    }

    /**
     * Computes the analytical magnitude response curve for the 10-band Pro Parametric EQ
     * (all 9 topologies + 12/24/36/48 dB/oct cascade slopes + bass/treble shelves).
     */
    fun computeProParametricCurve(
        eqEnabled: Boolean,
        preampDb: Float = 0f,
        bands: List<ProParametricBandConfig> = ProDspSettings.DEFAULT_PRO_PEQ_BANDS,
        bassBoostPercent: Int = 0,
        trebleDb: Int = 0,
        sampleRateHz: Int = DEFAULT_SAMPLE_RATE_HZ,
        pointCount: Int = DEFAULT_POINT_COUNT
    ): EqResponseCurve {
        val fs = normalizeSampleRate(sampleRateHz)
        val safePreamp = sanitizeGainDb(preampDb)
        val filters = ArrayList<EqBiquadCoeffs>(44)
        val centers = ArrayList<Double>(12)

        if (eqEnabled) {
            val maxF = fs.toDouble() * NYQUIST_SAFETY_RATIO
            for (b in bands.take(ProDspSettings.PRO_PARAMETRIC_BAND_COUNT)) {
                if (b.filterType == RustFilterType.BYPASS) continue
                val f = b.frequencyHz.toDouble()
                val q = b.q.toDouble()
                val g = if (b.gainDb.isFinite()) b.gainDb.toDouble().coerceIn(-18.0, 18.0) else 0.0
                if (!f.isFinite() || !q.isFinite()) continue
                val stages = EqBiquadCoeffs.designCascade(b.filterType, fs, f, q, g, b.slopeOrder)
                if (stages.isNotEmpty()) {
                    filters.addAll(stages)
                    val clamped = f.coerceIn(MIN_FILTER_FREQ_HZ, max(maxF, MIN_FILTER_FREQ_HZ))
                    if (clamped in MIN_CURVE_FREQ_HZ..MAX_CURVE_FREQ_HZ) centers.add(clamped)
                }
            }
        }

        val bassGainDb = bassBoostPercent.coerceIn(0, 100) / 100.0 * BASS_MAX_GAIN_DB
        if (abs(bassGainDb) >= 1.0e-5 && isRepresentableFrequency(BASS_SHELF_FREQ_HZ, fs)) {
            val c = EqBiquadCoeffs.design(RustFilterType.LOW_SHELF, fs, BASS_SHELF_FREQ_HZ, TONE_SHELF_Q, bassGainDb)
            if (!c.isIdentity()) filters.add(c)
        }
        val trebleGainDb = trebleDb.coerceIn(-12, 12).toDouble()
        if (abs(trebleGainDb) >= 1.0e-5 && isRepresentableFrequency(TREBLE_SHELF_FREQ_HZ, fs)) {
            val c = EqBiquadCoeffs.design(RustFilterType.HIGH_SHELF, fs, TREBLE_SHELF_FREQ_HZ, TONE_SHELF_Q, trebleGainDb)
            if (!c.isIdentity()) filters.add(c)
        }

        val frequencies = buildEvaluationFrequencies(pointCount.coerceAtLeast(32), centers)
        val points = ArrayList<EqResponsePoint>(frequencies.size)
        var minDb = Double.POSITIVE_INFINITY
        var maxDb = Double.NEGATIVE_INFINITY
        for (f in frequencies) {
            var totalDb = safePreamp
            for (filter in filters) {
                totalDb += filter.magnitudeDb(f, fs)
            }
            val safeDb = if (totalDb.isFinite()) totalDb.coerceIn(-48.0, 48.0) else 0.0
            if (safeDb < minDb) minDb = safeDb
            if (safeDb > maxDb) maxDb = safeDb
            points.add(EqResponsePoint(f, logPositionFor(f), safeDb))
        }
        if (!minDb.isFinite()) minDb = 0.0
        if (!maxDb.isFinite()) maxDb = 0.0
        val extreme = max(abs(minDb), abs(maxDb))
        return EqResponseCurve(
            sampleRateHz = fs,
            points = points,
            minDb = minDb,
            maxDb = maxDb,
            scaleHalfRangeDb = selectScaleHalfRangeDb(extreme.coerceAtMost(36.0))
        )
    }

    private fun normalizeSampleRate(sampleRateHz: Int): Int =
        if (sampleRateHz > 0) sampleRateHz else DEFAULT_SAMPLE_RATE_HZ

    private fun sanitizeGainDb(gainDb: Float): Double =
        if (gainDb.isFinite()) gainDb.toDouble().coerceIn(-12.0, 12.0) else 0.0

    private fun collectActiveCenterFrequencies(
        mode: EqCurveMode,
        eqEnabled: Boolean,
        parametricFrequenciesHz: List<Float>,
        fs: Int
    ): List<Double> {
        if (!eqEnabled) return emptyList()
        val centers = ArrayList<Double>(31)
        when (mode) {
            EqCurveMode.GRAPHIC_31 -> {
                for (f in GRAPHIC_31_FREQS_HZ) {
                    if (isRepresentableFrequency(f, fs)) centers.add(f)
                }
            }
            EqCurveMode.GRAPHIC_10 -> {
                for (f in GRAPHIC_10_FREQS_HZ) {
                    if (isRepresentableFrequency(f, fs)) centers.add(f)
                }
            }
            EqCurveMode.PARAMETRIC -> {
                val maxF = fs.toDouble() * NYQUIST_SAFETY_RATIO
                for (raw in parametricFrequenciesHz.take(AudioEffectSettings.PARAMETRIC_BAND_COUNT)) {
                    val f = raw.toDouble()
                    if (f.isFinite()) {
                        val clamped = f.coerceIn(MIN_FILTER_FREQ_HZ, max(maxF, MIN_FILTER_FREQ_HZ))
                        if (clamped in MIN_CURVE_FREQ_HZ..MAX_CURVE_FREQ_HZ) {
                            centers.add(clamped)
                        }
                    }
                }
            }
        }
        return centers
    }

    private fun buildEvaluationFrequencies(baseCount: Int, extraCenters: List<Double>): List<Double> {
        val raw = ArrayList<Double>(baseCount + extraCenters.size)
        val denom = (baseCount - 1).coerceAtLeast(1).toDouble()
        for (i in 0 until baseCount) {
            val t = i.toDouble() / denom
            val f = if (i == 0) {
                MIN_CURVE_FREQ_HZ
            } else if (i == baseCount - 1) {
                MAX_CURVE_FREQ_HZ
            } else {
                exp(LN_MIN_CURVE_FREQ + t * LN_CURVE_SPAN)
            }
            raw.add(f)
        }
        for (c in extraCenters) {
            if (c.isFinite() && c in MIN_CURVE_FREQ_HZ..MAX_CURVE_FREQ_HZ) {
                raw.add(c)
            }
        }
        raw.sort()

        val deduped = ArrayList<Double>(raw.size)
        for (f in raw) {
            if (deduped.isEmpty()) {
                deduped.add(f)
            } else {
                val prev = deduped[deduped.lastIndex]
                // Keep points strictly increasing in both Hz and logPosition.
                if (f > prev * (1.0 + 1.0e-5)) {
                    deduped.add(f)
                }
            }
        }
        return deduped
    }
}
