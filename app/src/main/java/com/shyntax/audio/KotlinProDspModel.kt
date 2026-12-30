package com.shyntax.audio

import java.util.Locale
import kotlin.math.pow
import kotlin.math.round

/**
 * Filter types supported by the pure-Kotlin 10-band Pro Parametric EQ biquad engine.
 */
enum class ProFilterType(
    val code: Int,
    val shortLabel: String,
    val fullLabel: String,
    val isUnityAtZeroDb: Boolean
) {
    BYPASS(0, "OFF", "Bypass (Off)", true),
    PEAKING(1, "PK", "Peaking (Bell)", true),
    LOW_SHELF(2, "LS", "Low Shelf", true),
    HIGH_SHELF(3, "HS", "High Shelf", true),
    LOW_PASS(4, "LP", "Low Pass", false),
    HIGH_PASS(5, "HP", "High Pass", false),
    BAND_PASS(6, "BP", "Band Pass", false),
    NOTCH(7, "NO", "Notch", false),
    ALL_PASS(8, "AP", "All Pass", false);

    companion object {
        fun fromCode(code: Int): ProFilterType = entries.firstOrNull { it.code == code } ?: PEAKING
    }
}

/**
 * Configuration for one band in the 10-band Pro Parametric EQ.
 */
data class ProParametricBandConfig(
    val filterType: ProFilterType = ProFilterType.PEAKING,
    val slopeOrder: Int = 1,
    val frequencyHz: Float = 1000f,
    val gainDb: Float = 0f,
    val q: Float = 1.0f
) {
    val slopeDbPerOct: Int
        get() = slopeOrder.coerceIn(1, 4) * 12

    fun normalized(defaultFreqHz: Float = 1000f): ProParametricBandConfig = ProParametricBandConfig(
        filterType = filterType,
        slopeOrder = slopeOrder.coerceIn(1, 4),
        frequencyHz = sanitizeFloat(frequencyHz, defaultFreqHz).coerceIn(10f, 20_000f),
        gainDb = sanitizeFloat(gainDb, 0f).coerceIn(-18f, 18f),
        q = sanitizeFloat(q, 1.0f).coerceIn(0.1f, 18.0f)
    )
}

/**
 * Complete pure-Kotlin Pro DSP configuration (10-band biquad PEQ + IEM 100-step attenuation).
 *
 * Notice what is intentionally NOT here: multiband GR, LUFS/True Peak, phase/M-S,
 * USB Bit-Perfect, AAudio Exclusive, and Milkdrop belong exclusively to the Rust edition.
 */
data class KotlinProDspSettings(
    val eqEnabled: Boolean = false,
    val proPeqEnabled: Boolean = false,
    val preampDb: Float = 0f,
    val parametricBands: List<ProParametricBandConfig> = DEFAULT_PRO_PEQ_BANDS,
    /** Precision IEM fine volume (attenuation only). Default OFF. */
    val fineVolumeEnabled: Boolean = false,
    /** 0..100: 0 = Mute (-60 dB), 1..100 = -39.6..0.0 dB in 0.4 dB/step. Never boosts. */
    val fineVolumeStep: Int = FINE_VOLUME_MAX_STEP
) {
    val fineVolumeDb: Float
        get() = fineVolumeStepToDb(fineVolumeStep)

    /** Attenuation-only linear gain in [0.0, 1.0]. Never exceeds 1.0. */
    val fineVolumeLinearGain: Double
        get() = if (!fineVolumeEnabled) 1.0 else fineVolumeStepToLinearGain(fineVolumeStep)

    val isProPeqActive: Boolean
        get() = eqEnabled && proPeqEnabled

    val isAnyProcessingActive: Boolean
        get() = isProPeqActive || (fineVolumeEnabled && fineVolumeStep < FINE_VOLUME_MAX_STEP)

    fun normalized(): KotlinProDspSettings {
        val safeBands = List(PRO_PARAMETRIC_BAND_COUNT) { i ->
            val defFreq = DEFAULT_PRO_PEQ_FREQS_HZ[i]
            parametricBands.getOrElse(i) { ProParametricBandConfig(frequencyHz = defFreq) }.normalized(defFreq)
        }
        return copy(
            preampDb = sanitizeFloat(preampDb, 0f).coerceIn(-12f, 12f),
            parametricBands = safeBands,
            fineVolumeStep = fineVolumeStep.coerceIn(0, FINE_VOLUME_MAX_STEP)
        )
    }

    /**
     * Compact, locale-invariant serialization without external JSON dependencies so it
     * can be verified directly on plain JVM and stored in SharedPreferences.
     */
    fun serialize(): String {
        val s = normalized()
        val header = listOf(
            "v1",
            if (s.eqEnabled) "1" else "0",
            if (s.proPeqEnabled) "1" else "0",
            String.format(Locale.US, "%.3f", s.preampDb),
            if (s.fineVolumeEnabled) "1" else "0",
            s.fineVolumeStep.toString()
        ).joinToString(",")
        val bands = s.parametricBands.joinToString(";") { b ->
            listOf(
                b.filterType.code.toString(),
                b.slopeOrder.toString(),
                String.format(Locale.US, "%.2f", b.frequencyHz),
                String.format(Locale.US, "%.2f", b.gainDb),
                String.format(Locale.US, "%.4f", b.q)
            ).joinToString(",")
        }
        return "$header|$bands"
    }

    companion object {
        const val PRO_PARAMETRIC_BAND_COUNT = 10
        const val FINE_VOLUME_MAX_STEP = 100
        const val FINE_VOLUME_STEP_DB = 0.4f
        const val FINE_VOLUME_MUTE_DB = -60f

        fun fineVolumeStepToDb(step: Int): Float {
            val clamped = step.coerceIn(0, FINE_VOLUME_MAX_STEP)
            return when (clamped) {
                0 -> FINE_VOLUME_MUTE_DB
                FINE_VOLUME_MAX_STEP -> 0f
                else -> -((FINE_VOLUME_MAX_STEP - clamped) * FINE_VOLUME_STEP_DB)
            }
        }

        fun fineVolumeDbToStep(db: Float): Int {
            if (!db.isFinite() || db >= -0.05f) return FINE_VOLUME_MAX_STEP
            if (db <= -59.5f) return 0
            val stepsDown = round((-db) / FINE_VOLUME_STEP_DB).toInt()
            return (FINE_VOLUME_MAX_STEP - stepsDown).coerceIn(1, FINE_VOLUME_MAX_STEP)
        }

        /**
         * Converts a 0..100 fine volume step into an attenuation-only linear multiplier in [0.0, 1.0].
         * Step 0 produces exact silence (0.0); step 100 produces exact unity (1.0).
         */
        fun fineVolumeStepToLinearGain(step: Int): Double {
            val clamped = step.coerceIn(0, FINE_VOLUME_MAX_STEP)
            if (clamped == 0) return 0.0
            if (clamped == FINE_VOLUME_MAX_STEP) return 1.0
            val db = fineVolumeStepToDb(clamped).toDouble()
            return 10.0.pow(db / 20.0).coerceIn(0.0, 1.0)
        }

        val DEFAULT_PRO_PEQ_FREQS_HZ: FloatArray = floatArrayOf(
            32f, 64f, 125f, 250f, 500f, 1000f, 2000f, 4000f, 8000f, 16000f
        )

        val DEFAULT_PRO_PEQ_BANDS: List<ProParametricBandConfig> =
            DEFAULT_PRO_PEQ_FREQS_HZ.map { f ->
                ProParametricBandConfig(
                    filterType = ProFilterType.PEAKING,
                    slopeOrder = 1,
                    frequencyHz = f,
                    gainDb = 0f,
                    q = 1.0f
                )
            }

        fun deserialize(raw: String?): KotlinProDspSettings? {
            if (raw.isNullOrBlank()) return null
            val parts = raw.split('|')
            if (parts.size != 2) return null
            val header = parts[0].split(',')
            if (header.size < 6 || header[0] != "v1") return null
            val eqEnabled = header[1] == "1"
            val proPeqEnabled = header[2] == "1"
            val preampDb = header[3].toFloatOrNull()?.takeIf { it.isFinite() } ?: return null
            val fineVolEnabled = header[4] == "1"
            val fineVolStep = header[5].toIntOrNull() ?: return null
            val rawBands = parts[1].split(';')
            if (rawBands.isEmpty()) return null
            val parsedBands = List(PRO_PARAMETRIC_BAND_COUNT) { idx ->
                val defFreq = DEFAULT_PRO_PEQ_FREQS_HZ[idx]
                val fields = rawBands.getOrNull(idx)?.split(',') ?: return@List ProParametricBandConfig(frequencyHz = defFreq)
                if (fields.size < 5) return@List ProParametricBandConfig(frequencyHz = defFreq)
                val code = fields[0].toIntOrNull() ?: ProFilterType.PEAKING.code
                val slope = fields[1].toIntOrNull() ?: 1
                val freq = fields[2].toFloatOrNull() ?: defFreq
                val gain = fields[3].toFloatOrNull() ?: 0f
                val q = fields[4].toFloatOrNull() ?: 1.0f
                ProParametricBandConfig(
                    filterType = ProFilterType.fromCode(code),
                    slopeOrder = slope,
                    frequencyHz = freq,
                    gainDb = gain,
                    q = q
                ).normalized(defFreq)
            }
            return KotlinProDspSettings(
                eqEnabled = eqEnabled,
                proPeqEnabled = proPeqEnabled,
                preampDb = preampDb,
                parametricBands = parsedBands,
                fineVolumeEnabled = fineVolEnabled,
                fineVolumeStep = fineVolStep
            ).normalized()
        }
    }
}

/**
 * Snapshot for instant A/B EQ comparison (Graphic 31-band + Pro 10-band PEQ + Preamp).
 */
data class EqAbSnapshot(
    val graphicLevels: List<Float>,
    val preampDb: Float,
    val proPeqEnabled: Boolean,
    val proBands: List<ProParametricBandConfig>
) {
    fun normalized(): EqAbSnapshot = EqAbSnapshot(
        graphicLevels = List(31) { idx ->
            sanitizeFloat(graphicLevels.getOrElse(idx) { 0f }, 0f).coerceIn(-12f, 12f)
        },
        preampDb = sanitizeFloat(preampDb, 0f).coerceIn(-12f, 12f),
        proPeqEnabled = proPeqEnabled,
        proBands = List(KotlinProDspSettings.PRO_PARAMETRIC_BAND_COUNT) { idx ->
            val defFreq = KotlinProDspSettings.DEFAULT_PRO_PEQ_FREQS_HZ[idx]
            proBands.getOrElse(idx) { ProParametricBandConfig(frequencyHz = defFreq) }.normalized(defFreq)
        }
    )

    companion object {
        val FLAT = EqAbSnapshot(
            graphicLevels = List(31) { 0f },
            preampDb = 0f,
            proPeqEnabled = false,
            proBands = KotlinProDspSettings.DEFAULT_PRO_PEQ_BANDS
        )
    }
}

private fun sanitizeFloat(value: Float, fallback: Float): Float =
    if (value.isFinite()) value else fallback
