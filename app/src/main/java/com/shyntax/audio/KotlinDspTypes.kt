package com.shyntax.audio

import kotlin.math.log10

/**
 * Pure-Kotlin edition status model (no JNI / no native Rust DSP library loaded).
 */
sealed class NativeLoadStatus {
    data object Available : NativeLoadStatus()
    data class Unavailable(val reason: String) : NativeLoadStatus()
}

/** Equalizer mode codes shared across UI, backup codec, and DSP settings. */
enum class RustEqMode(val code: Int) {
    GRAPHIC_31(0),
    GRAPHIC_10(1),
    PARAMETRIC(2)
}

/** Biquad filter topologies supported by [EqBiquadCoeffs] and [KotlinBiquadDspEngine]. */
enum class RustFilterType(val code: Int) {
    BYPASS(0),
    PEAKING(1),
    LOW_SHELF(2),
    HIGH_SHELF(3),
    LOW_PASS(4),
    HIGH_PASS(5),
    BAND_PASS(6),
    NOTCH(7),
    ALL_PASS(8);

    val isUnityAtZeroDb: Boolean
        get() = this == BYPASS || this == PEAKING || this == LOW_SHELF || this == HIGH_SHELF

    companion object {
        fun fromCode(code: Int): RustFilterType? = entries.firstOrNull { it.code == code }
    }
}

/** Resampler quality tier labels shared across UI and [ShyntaxResamplerProcessor]. */
enum class RustResamplerQuality(
    val code: Int,
    val storageKey: String,
    val label: String
) {
    FAST(0, "Cepat", "Cepat"),
    BALANCED(1, "Seimbang", "Seimbang"),
    HIGH(2, "Tinggi", "Tinggi");

    companion object {
        val DEFAULT: RustResamplerQuality = BALANCED

        fun fromStorageKey(raw: String?): RustResamplerQuality {
            if (raw.isNullOrBlank()) return DEFAULT
            return entries.firstOrNull { it.storageKey.equals(raw.trim(), ignoreCase = true) }
                ?: DEFAULT
        }
    }
}

/** Configuration of a single parametric EQ band. */
data class RustParametricBand(
    val filterType: RustFilterType = RustFilterType.PEAKING,
    val frequencyHz: Float,
    val gainDb: Float = 0f,
    val q: Float = 1f
)

/** Complete pure-Kotlin parameter snapshot mirroring [AudioEffectSettings]. */
data class RustDspParams(
    val enabled: Boolean = true,
    val eqEnabled: Boolean = false,
    val eqMode: RustEqMode = RustEqMode.GRAPHIC_31,
    val preampDb: Float = 0f,
    val stereoWidth: Float = 0f,
    val stereoBalance: Float = 0f,
    val limiterEnabled: Boolean = false,
    val limiterCeiling: Float = RustDspBridge.DEFAULT_LIMITER_CEILING,
    val limiterReleaseMs: Float = RustDspBridge.DEFAULT_LIMITER_RELEASE_MS,
    val graphicGainsDb: List<Float> = DEFAULT_GRAPHIC_GAINS,
    val parametricBands: List<RustParametricBand> = DEFAULT_PARAMETRIC_BANDS,
    val bassBoost: Float = 0f,
    val trebleDb: Float = 0f,
    val loudnessMb: Float = 0f,
    val reverb: ReverbSettings = ReverbSettings(),
    val crossfeedPct: Float = 0f,
    val mono: Boolean = false,
    val ditherBits: Int = 0
) {
    companion object {
        val GRAPHIC_31_FREQUENCIES_HZ: FloatArray = floatArrayOf(
            20f, 25f, 31.5f, 40f, 50f, 63f, 80f, 100f, 125f, 160f,
            200f, 250f, 315f, 400f, 500f, 630f, 800f, 1000f, 1250f, 1600f,
            2000f, 2500f, 3150f, 4000f, 5000f, 6300f, 8000f, 10000f, 12500f, 16000f,
            20000f
        )

        val GRAPHIC_10_FREQUENCIES_HZ: FloatArray = floatArrayOf(
            31f, 62f, 125f, 250f, 500f, 1000f, 2000f, 4000f, 8000f, 16000f
        )

        val DEFAULT_GRAPHIC_GAINS: List<Float> = List(RustDspBridge.GRAPHIC_31_BAND_COUNT) { 0f }

        val DEFAULT_PARAMETRIC_BANDS: List<RustParametricBand> =
            AudioEffectSettings.DEFAULT_PARAMETRIC_FREQUENCIES.map { freq ->
                RustParametricBand(
                    filterType = RustFilterType.PEAKING,
                    frequencyHz = freq,
                    gainDb = 0f,
                    q = 1f
                )
            }

        fun fromAudioEffectSettings(
            settings: AudioEffectSettings,
            limiterEnabled: Boolean = false,
            enabled: Boolean = true,
            balance: Float = settings.balance
        ): RustDspParams {
            val safe = settings.normalized()
            val eqMode = when {
                safe.eqParametricActive -> RustEqMode.PARAMETRIC
                safe.eqBandCount == RustDspBridge.GRAPHIC_10_BAND_COUNT -> RustEqMode.GRAPHIC_10
                else -> RustEqMode.GRAPHIC_31
            }
            val graphicGains = if (eqMode == RustEqMode.GRAPHIC_10) {
                List(RustDspBridge.GRAPHIC_31_BAND_COUNT) { index ->
                    if (index < RustDspBridge.GRAPHIC_10_BAND_COUNT) {
                        val sourceIndex = (index * 30 / 9).coerceIn(0, 30)
                        safe.eqLevels.getOrElse(sourceIndex) { 0f }
                    } else {
                        0f
                    }
                }
            } else {
                List(RustDspBridge.GRAPHIC_31_BAND_COUNT) { index ->
                    safe.eqLevels.getOrElse(index) { 0f }
                }
            }
            val parametricBands = List(RustDspBridge.PARAMETRIC_BAND_COUNT) { index ->
                RustParametricBand(
                    filterType = safe.parametricFilterTypes[index],
                    frequencyHz = safe.parametricFrequencies[index],
                    gainDb = safe.parametricGains[index],
                    q = safe.parametricQs[index]
                )
            }
            val safeBalance = if (balance.isFinite()) {
                balance.coerceIn(RustDspBridge.MIN_STEREO_BALANCE, RustDspBridge.MAX_STEREO_BALANCE)
            } else {
                0f
            }
            return RustDspParams(
                enabled = enabled,
                eqEnabled = safe.eqEnabled,
                eqMode = eqMode,
                preampDb = safe.eqPreamp,
                stereoWidth = safe.width.coerceIn(0, 100) / 100f,
                stereoBalance = safeBalance,
                limiterEnabled = limiterEnabled,
                limiterCeiling = RustDspBridge.DEFAULT_LIMITER_CEILING,
                limiterReleaseMs = RustDspBridge.DEFAULT_LIMITER_RELEASE_MS,
                graphicGainsDb = graphicGains,
                parametricBands = parametricBands,
                bassBoost = safe.bass.coerceIn(0, 100) / 100f,
                trebleDb = safe.treble.coerceIn(-12, 12).toFloat(),
                loudnessMb = safe.loudness.coerceIn(0, 1000).toFloat(),
                reverb = safe.reverb,
                crossfeedPct = safe.crossfeed.toFloat(),
                mono = safe.mono,
                ditherBits = safe.ditherBits
            )
        }
    }
}

/** Post-DSP meter snapshot structure (pure Kotlin edition). */
data class RustDspMeterSnapshot(
    val version: Int = 1,
    val peakLinear: Float = 0f,
    val rmsLinear: Float = 0f,
    val peakDbfs: Float = -120f,
    val rmsDbfs: Float = -120f,
    val limiterMinGain: Float = 1f,
    val clippingSamples: Long = 0L,
    val sampleCount: Long = 0L
) {
    val limiterGainReductionDb: Float
        get() = if (limiterMinGain in 1e-6f..0.99999f) (20.0 * log10(limiterMinGain.toDouble())).toFloat() else 0f
}

/**
 * Pure-Kotlin constants holder (zero JNI, zero native `.so` library loading).
 */
object RustDspBridge {
    const val STATUS_OK: Int = 0
    const val STATUS_NATIVE_UNAVAILABLE: Int = -100

    const val MIN_SAMPLE_RATE: Int = 8_000
    const val MAX_SAMPLE_RATE: Int = 384_000
    const val MIN_CHANNELS: Int = 1
    const val MAX_CHANNELS: Int = 8

    const val GRAPHIC_31_BAND_COUNT: Int = 31
    const val GRAPHIC_10_BAND_COUNT: Int = 10
    const val PARAMETRIC_BAND_COUNT: Int = 5

    const val MIN_STEREO_BALANCE: Float = -1f
    const val MAX_STEREO_BALANCE: Float = 1f

    const val DEFAULT_LIMITER_CEILING: Float = 0.8912509f // -1.0 dBFS
    const val DEFAULT_LIMITER_RELEASE_MS: Float = 80f

    fun status(): NativeLoadStatus =
        NativeLoadStatus.Unavailable("Edisi Kotlin Murni (tanpa library native Rust)")
}
