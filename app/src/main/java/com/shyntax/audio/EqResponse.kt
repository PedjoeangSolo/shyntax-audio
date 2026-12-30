package com.shyntax.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

enum class EqCurveMode {
    GRAPHIC_31,
    GRAPHIC_10,
    PARAMETRIC_5,
    PRO_PARAMETRIC_10
}

data class EqResponsePoint(
    val frequencyHz: Double,
    val logPosition: Float,
    val magnitudeDb: Double
)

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
 * Pure Kotlin (zero Android/Compose imports).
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

    /** Schur-Cohn stability criterion for `1 + a1*z^-1 + a2*z^-2`. */
    fun isStable(): Boolean =
        b0.isFinite() &&
            b1.isFinite() &&
            b2.isFinite() &&
            a1.isFinite() &&
            a2.isFinite() &&
            abs(a2) < 1.0 &&
            abs(a1) < 1.0 + a2

    /**
     * Evaluates `20 * log10(|H(e^(j*w))|)` at [freqHz] using the half-angle
     * `phi = sin^2(pi * f / fs)` identity to avoid low-frequency cancellation.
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

        val IDENTITY = EqBiquadCoeffs(1.0, 0.0, 0.0, 0.0, 0.0)

        /**
         * Designs stable Double-precision RBJ Audio EQ Cookbook coefficients.
         */
        fun design(
            filterType: ProFilterType,
            sampleRateHz: Int,
            freqHz: Double,
            q: Double,
            gainDb: Double
        ): EqBiquadCoeffs {
            if (filterType == ProFilterType.BYPASS ||
                sampleRateHz <= 0 ||
                !freqHz.isFinite() ||
                !q.isFinite() ||
                !gainDb.isFinite()
            ) {
                return IDENTITY
            }

            if (filterType.isUnityAtZeroDb && abs(gainDb) < 1.0e-9) {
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
                ProFilterType.BYPASS -> return IDENTITY
                ProFilterType.LOW_PASS -> {
                    val oneMinusCos = 1.0 - cosW0
                    rawB0 = oneMinusCos * 0.5
                    rawB1 = oneMinusCos
                    rawB2 = oneMinusCos * 0.5
                    rawA0 = 1.0 + alpha
                    rawA1 = -2.0 * cosW0
                    rawA2 = 1.0 - alpha
                }
                ProFilterType.HIGH_PASS -> {
                    val onePlusCos = 1.0 + cosW0
                    rawB0 = onePlusCos * 0.5
                    rawB1 = -onePlusCos
                    rawB2 = onePlusCos * 0.5
                    rawA0 = 1.0 + alpha
                    rawA1 = -2.0 * cosW0
                    rawA2 = 1.0 - alpha
                }
                ProFilterType.BAND_PASS -> {
                    rawB0 = alpha
                    rawB1 = 0.0
                    rawB2 = -alpha
                    rawA0 = 1.0 + alpha
                    rawA1 = -2.0 * cosW0
                    rawA2 = 1.0 - alpha
                }
                ProFilterType.NOTCH -> {
                    rawB0 = 1.0
                    rawB1 = -2.0 * cosW0
                    rawB2 = 1.0
                    rawA0 = 1.0 + alpha
                    rawA1 = -2.0 * cosW0
                    rawA2 = 1.0 - alpha
                }
                ProFilterType.ALL_PASS -> {
                    rawB0 = 1.0 - alpha
                    rawB1 = -2.0 * cosW0
                    rawB2 = 1.0 + alpha
                    rawA0 = 1.0 + alpha
                    rawA1 = -2.0 * cosW0
                    rawA2 = 1.0 - alpha
                }
                ProFilterType.PEAKING -> {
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
                ProFilterType.LOW_SHELF -> {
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
                ProFilterType.HIGH_SHELF -> {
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

            if (!rawA0.isFinite() || abs(rawA0) < 1.0e-12) return IDENTITY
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
         * Designs 1..4 cascaded second-order biquad stages for 12/24/36/48 dB/oct slopes.
         * For LP/HP with slopeOrder > 1, uses Butterworth pole Q distribution scaled smoothly
         * by user Q around 0.7071 so 24/36/48 dB/oct slopes are flat in the passband.
         */
        fun designCascaded(
            band: ProParametricBandConfig,
            sampleRateHz: Int
        ): List<EqBiquadCoeffs> {
            val safe = band.normalized()
            if (safe.filterType == ProFilterType.BYPASS) return emptyList()
            val stages = safe.slopeOrder.coerceIn(1, 4)
            if (stages == 1) {
                val c = design(
                    safe.filterType,
                    sampleRateHz,
                    safe.frequencyHz.toDouble(),
                    safe.q.toDouble(),
                    safe.gainDb.toDouble()
                )
                return if (c.isIdentity()) emptyList() else listOf(c)
            }
            val result = ArrayList<EqBiquadCoeffs>(stages)
            when (safe.filterType) {
                ProFilterType.LOW_PASS, ProFilterType.HIGH_PASS -> {
                    val totalOrder = stages * 2
                    val userQRatio = (safe.q.toDouble() / 0.70710678).coerceIn(0.25, 4.0)
                    for (k in 0 until stages) {
                        val angle = PI * (2 * k + 1) / (2.0 * totalOrder)
                        val butterQ = 1.0 / (2.0 * sin(angle))
                        val stageQ = (butterQ * if (k == stages - 1) userQRatio else 1.0)
                            .coerceIn(EqResponse.MIN_FILTER_Q, EqResponse.MAX_FILTER_Q)
                        val c = design(safe.filterType, sampleRateHz, safe.frequencyHz.toDouble(), stageQ, 0.0)
                        if (!c.isIdentity()) result.add(c)
                    }
                }
                else -> {
                    val perStageGain = if (safe.filterType.isUnityAtZeroDb) {
                        safe.gainDb.toDouble() / stages.toDouble()
                    } else {
                        0.0
                    }
                    val c = design(
                        safe.filterType,
                        sampleRateHz,
                        safe.frequencyHz.toDouble(),
                        safe.q.toDouble(),
                        perStageGain
                    )
                    if (!c.isIdentity()) {
                        repeat(stages) { result.add(c) }
                    }
                }
            }
            return result
        }
    }
}

/**
 * Pure-Kotlin frequency response curve evaluator (`20 Hz .. 20 kHz` logarithmic scale).
 */
object EqResponse {
    const val DEFAULT_SAMPLE_RATE_HZ = 48_000
    const val MIN_CURVE_FREQ_HZ = 20.0
    const val MAX_CURVE_FREQ_HZ = 20_000.0
    const val MIN_FILTER_FREQ_HZ = 10.0
    const val NYQUIST_SAFETY_RATIO = 0.45
    const val MIN_FILTER_Q = 0.1
    const val MAX_FILTER_Q = 18.0
    const val GRAPHIC_31_Q = 4.318
    const val GRAPHIC_10_Q = 1.41421356
    const val TONE_SHELF_Q = 0.70710678
    const val BASS_SHELF_FREQ_HZ = 100.0
    const val TREBLE_SHELF_FREQ_HZ = 6300.0
    const val BASS_MAX_GAIN_DB = 9.0

    val GRAPHIC_10_FREQS_HZ = doubleArrayOf(
        31.0, 62.0, 125.0, 250.0, 500.0, 1000.0, 2000.0, 4000.0, 8000.0, 16000.0
    )

    val GRAPHIC_31_FREQS_HZ = doubleArrayOf(
        20.0, 25.0, 31.5, 40.0, 50.0, 63.0, 80.0, 100.0, 125.0, 160.0,
        200.0, 250.0, 315.0, 400.0, 500.0, 630.0, 800.0, 1000.0, 1250.0, 1600.0,
        2000.0, 2500.0, 3150.0, 4000.0, 5000.0, 6300.0, 8000.0, 10000.0, 12500.0, 16000.0, 20000.0
    )

    private val LN_MIN_CURVE_FREQ = ln(MIN_CURVE_FREQ_HZ)
    private val LN_CURVE_SPAN = ln(MAX_CURVE_FREQ_HZ / MIN_CURVE_FREQ_HZ)

    fun logPositionFor(freqHz: Double): Float {
        if (!freqHz.isFinite() || freqHz <= MIN_CURVE_FREQ_HZ) return 0f
        if (freqHz >= MAX_CURVE_FREQ_HZ) return 1f
        return ((ln(freqHz) - LN_MIN_CURVE_FREQ) / LN_CURVE_SPAN).toFloat().coerceIn(0f, 1f)
    }

    fun selectScaleHalfRangeDb(maxAbsDb: Double): Int = when {
        !maxAbsDb.isFinite() || maxAbsDb <= 12.0 -> 12
        maxAbsDb <= 18.0 -> 18
        maxAbsDb <= 24.0 -> 24
        else -> 36
    }

    fun computeGraphicCurve(
        eqEnabled: Boolean,
        bandCount: Int,
        levels31: List<Float>,
        preampDb: Float,
        bassBoostPercent: Int = 0,
        trebleDb: Int = 0,
        sampleRateHz: Int = DEFAULT_SAMPLE_RATE_HZ,
        pointCount: Int = 96
    ): EqResponseCurve {
        val fs = if (sampleRateHz > 0) sampleRateHz else DEFAULT_SAMPLE_RATE_HZ
        val filters = ArrayList<EqBiquadCoeffs>(34)
        val centers = ArrayList<Double>(31)
        val safePreamp = if (preampDb.isFinite()) preampDb.toDouble().coerceIn(-12.0, 12.0) else 0.0

        if (eqEnabled) {
            if (bandCount == 31) {
                for (i in GRAPHIC_31_FREQS_HZ.indices) {
                    val f = GRAPHIC_31_FREQS_HZ[i]
                    val g = sanitizeGain(levels31.getOrElse(i) { 0f }, 12.0)
                    if (isRepresentableFrequency(f, fs)) {
                        centers.add(f)
                        if (abs(g) >= 1.0e-5) {
                            val c = EqBiquadCoeffs.design(ProFilterType.PEAKING, fs, f, GRAPHIC_31_Q, g)
                            if (!c.isIdentity()) filters.add(c)
                        }
                    }
                }
            } else {
                for (i in GRAPHIC_10_FREQS_HZ.indices) {
                    val f = GRAPHIC_10_FREQS_HZ[i]
                    val srcIdx = (i * 30 / 9).coerceIn(0, 30)
                    val g = sanitizeGain(levels31.getOrElse(srcIdx) { 0f }, 12.0)
                    if (isRepresentableFrequency(f, fs)) {
                        centers.add(f)
                        if (abs(g) >= 1.0e-5) {
                            val c = EqBiquadCoeffs.design(ProFilterType.PEAKING, fs, f, GRAPHIC_10_Q, g)
                            if (!c.isIdentity()) filters.add(c)
                        }
                    }
                }
            }
        }
        appendToneShelves(filters, bassBoostPercent, trebleDb, fs)
        return evaluate(filters, centers, if (eqEnabled) safePreamp else 0.0, fs, pointCount)
    }

    fun computeParametric5Curve(
        eqEnabled: Boolean,
        frequenciesHz: List<Float>,
        gainsDb: List<Float>,
        qs: List<Float>,
        preampDb: Float,
        bassBoostPercent: Int = 0,
        trebleDb: Int = 0,
        sampleRateHz: Int = DEFAULT_SAMPLE_RATE_HZ,
        pointCount: Int = 96
    ): EqResponseCurve {
        val fs = if (sampleRateHz > 0) sampleRateHz else DEFAULT_SAMPLE_RATE_HZ
        val filters = ArrayList<EqBiquadCoeffs>(10)
        val centers = ArrayList<Double>(5)
        val safePreamp = if (preampDb.isFinite()) preampDb.toDouble().coerceIn(-12.0, 12.0) else 0.0

        if (eqEnabled) {
            val count = minOf(frequenciesHz.size, gainsDb.size, qs.size)
            for (i in 0 until count) {
                val f = frequenciesHz[i].toDouble()
                val g = sanitizeGain(gainsDb[i], 12.0)
                val q = if (qs[i].isFinite()) qs[i].toDouble().coerceIn(MIN_FILTER_Q, MAX_FILTER_Q) else 1.0
                if (f.isFinite() && isRepresentableFrequency(f, fs)) {
                    centers.add(f)
                    if (abs(g) >= 1.0e-5) {
                        val c = EqBiquadCoeffs.design(ProFilterType.PEAKING, fs, f, q, g)
                        if (!c.isIdentity()) filters.add(c)
                    }
                }
            }
        }
        appendToneShelves(filters, bassBoostPercent, trebleDb, fs)
        return evaluate(filters, centers, if (eqEnabled) safePreamp else 0.0, fs, pointCount)
    }

    fun computeProParametricCurve(
        eqEnabled: Boolean,
        bands: List<ProParametricBandConfig>,
        preampDb: Float,
        bassBoostPercent: Int = 0,
        trebleDb: Int = 0,
        sampleRateHz: Int = DEFAULT_SAMPLE_RATE_HZ,
        pointCount: Int = 112
    ): EqResponseCurve {
        val fs = if (sampleRateHz > 0) sampleRateHz else DEFAULT_SAMPLE_RATE_HZ
        val filters = ArrayList<EqBiquadCoeffs>(44)
        val centers = ArrayList<Double>(10)
        val safePreamp = if (preampDb.isFinite()) preampDb.toDouble().coerceIn(-12.0, 12.0) else 0.0

        if (eqEnabled) {
            for (band in bands.take(KotlinProDspSettings.PRO_PARAMETRIC_BAND_COUNT)) {
                val safe = band.normalized()
                val stages = EqBiquadCoeffs.designCascaded(safe, fs)
                filters.addAll(stages)
                val f = safe.frequencyHz.toDouble()
                if (safe.filterType != ProFilterType.BYPASS && f in MIN_CURVE_FREQ_HZ..MAX_CURVE_FREQ_HZ) {
                    centers.add(f)
                }
            }
        }
        appendToneShelves(filters, bassBoostPercent, trebleDb, fs)
        return evaluate(filters, centers, if (eqEnabled) safePreamp else 0.0, fs, pointCount)
    }

    private fun appendToneShelves(
        filters: MutableList<EqBiquadCoeffs>,
        bassBoostPercent: Int,
        trebleDb: Int,
        fs: Int
    ) {
        val bassGainDb = bassBoostPercent.coerceIn(0, 100) / 100.0 * BASS_MAX_GAIN_DB
        if (abs(bassGainDb) >= 1.0e-5 && isRepresentableFrequency(BASS_SHELF_FREQ_HZ, fs)) {
            val c = EqBiquadCoeffs.design(ProFilterType.LOW_SHELF, fs, BASS_SHELF_FREQ_HZ, TONE_SHELF_Q, bassGainDb)
            if (!c.isIdentity()) filters.add(c)
        }
        val trebleGainDb = trebleDb.coerceIn(-12, 12).toDouble()
        if (abs(trebleGainDb) >= 1.0e-5 && isRepresentableFrequency(TREBLE_SHELF_FREQ_HZ, fs)) {
            val c = EqBiquadCoeffs.design(ProFilterType.HIGH_SHELF, fs, TREBLE_SHELF_FREQ_HZ, TONE_SHELF_Q, trebleGainDb)
            if (!c.isIdentity()) filters.add(c)
        }
    }

    private fun evaluate(
        filters: List<EqBiquadCoeffs>,
        centers: List<Double>,
        preampDb: Double,
        fs: Int,
        pointCount: Int
    ): EqResponseCurve {
        val frequencies = buildEvaluationFrequencies(pointCount.coerceAtLeast(32), centers)
        val points = ArrayList<EqResponsePoint>(frequencies.size)
        var minDb = Double.POSITIVE_INFINITY
        var maxDb = Double.NEGATIVE_INFINITY
        for (f in frequencies) {
            var totalDb = preampDb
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

    private fun isRepresentableFrequency(freqHz: Double, fs: Int): Boolean =
        freqHz.isFinite() && freqHz >= MIN_FILTER_FREQ_HZ && freqHz <= fs.toDouble() * NYQUIST_SAFETY_RATIO

    private fun sanitizeGain(gainDb: Float, limit: Double): Double =
        if (gainDb.isFinite()) gainDb.toDouble().coerceIn(-limit, limit) else 0.0

    private fun buildEvaluationFrequencies(baseCount: Int, extraCenters: List<Double>): List<Double> {
        val raw = ArrayList<Double>(baseCount + extraCenters.size)
        val denom = (baseCount - 1).coerceAtLeast(1).toDouble()
        for (i in 0 until baseCount) {
            val t = i.toDouble() / denom
            val f = when (i) {
                0 -> MIN_CURVE_FREQ_HZ
                baseCount - 1 -> MAX_CURVE_FREQ_HZ
                else -> exp(LN_MIN_CURVE_FREQ + t * LN_CURVE_SPAN)
            }
            raw.add(f)
        }
        for (c in extraCenters) {
            if (c.isFinite() && c in MIN_CURVE_FREQ_HZ..MAX_CURVE_FREQ_HZ) raw.add(c)
        }
        raw.sort()
        val deduped = ArrayList<Double>(raw.size)
        for (f in raw) {
            if (deduped.isEmpty() || f > deduped[deduped.lastIndex] * (1.0 + 1.0e-5)) {
                deduped.add(f)
            }
        }
        return deduped
    }
}
