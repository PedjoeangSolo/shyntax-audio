package com.shyntax.audio

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicReference

/**
 * Selectable BS2B headphone crossfeed profiles matching `CrossfeedPreset` in `rust-dsp/src/pro_ext.rs`.
 */
enum class CrossfeedPreset(
    val code: Int,
    val label: String,
    val detail: String
) {
    BAUER(0, "Bauer", "700 Hz • 4.5 dB"),
    CHU_MOY(1, "Chu Moy", "700 Hz • 6.0 dB"),
    JAN_MEIER(2, "Jan Meier", "650 Hz • 9.5 dB");

    companion object {
        fun fromCode(code: Int): CrossfeedPreset = entries.firstOrNull { it.code == code } ?: BAUER
    }
}

/**
 * Single band parameters for the 3-band Linkwitz-Riley 24 dB/oct Multiband Compressor.
 */
data class MultibandBandConfig(
    val thresholdDb: Float = -12f,
    val ratio: Float = 2.5f,
    val attackMs: Float = 12f,
    val releaseMs: Float = 140f,
    val makeupDb: Float = 0f
) {
    fun normalized(): MultibandBandConfig = MultibandBandConfig(
        thresholdDb = sanitize(thresholdDb, -12f).coerceIn(-36f, 0f),
        ratio = sanitize(ratio, 2.5f).coerceIn(1f, 12f),
        attackMs = sanitize(attackMs, 12f).coerceIn(1f, 100f),
        releaseMs = sanitize(releaseMs, 140f).coerceIn(20f, 600f),
        makeupDb = sanitize(makeupDb, 0f).coerceIn(-6f, 12f)
    )
}

/**
 * 3-band (Bass / Mid / Treble) Multiband Compressor settings.
 * Solves bass-boost ducking permanently: loud bass compresses only the Bass band,
 * leaving Mid vocals and Treble air untouched.
 */
data class MultibandConfig(
    val enabled: Boolean = false,
    val lowXoverHz: Float = 250f,
    val highXoverHz: Float = 3500f,
    val bass: MultibandBandConfig = DEFAULT_BASS,
    val mid: MultibandBandConfig = DEFAULT_MID,
    val treble: MultibandBandConfig = DEFAULT_TREBLE
) {
    fun normalized(): MultibandConfig {
        val low = sanitize(lowXoverHz, 250f).coerceIn(80f, 600f)
        val high = sanitize(highXoverHz, 3500f).coerceIn(1200f, 8000f)
        return copy(
            lowXoverHz = low,
            highXoverHz = if (high > low) high else 3500f,
            bass = bass.normalized(),
            mid = mid.normalized(),
            treble = treble.normalized()
        )
    }

    fun bandAt(index: Int): MultibandBandConfig = when (index) {
        0 -> bass
        1 -> mid
        else -> treble
    }

    fun withBandAt(index: Int, next: MultibandBandConfig): MultibandConfig = when (index) {
        0 -> copy(bass = next.normalized())
        1 -> copy(mid = next.normalized())
        else -> copy(treble = next.normalized())
    }

    companion object {
        val DEFAULT_BASS = MultibandBandConfig(
            thresholdDb = -10f,
            ratio = 3.5f,
            attackMs = 15f,
            releaseMs = 160f,
            makeupDb = 0f
        )
        val DEFAULT_MID = MultibandBandConfig(
            thresholdDb = -14f,
            ratio = 1.8f,
            attackMs = 12f,
            releaseMs = 140f,
            makeupDb = 0f
        )
        val DEFAULT_TREBLE = MultibandBandConfig(
            thresholdDb = -14f,
            ratio = 2.2f,
            attackMs = 6f,
            releaseMs = 90f,
            makeupDb = 0f
        )
    }
}

enum class MultibandPreset(val label: String, val config: MultibandConfig) {
    BASS_PROTECT(
        label = "Pelindung Bass",
        config = MultibandConfig(
            enabled = true,
            lowXoverHz = 250f,
            highXoverHz = 3500f,
            bass = MultibandBandConfig(thresholdDb = -12f, ratio = 4.5f, attackMs = 10f, releaseMs = 150f, makeupDb = 1.0f),
            mid = MultibandBandConfig(thresholdDb = -6f, ratio = 1.3f, attackMs = 18f, releaseMs = 180f, makeupDb = 0f),
            treble = MultibandBandConfig(thresholdDb = -10f, ratio = 1.8f, attackMs = 8f, releaseMs = 110f, makeupDb = 0f)
        )
    ),
    MASTER_GLUE(
        label = "Master Glue",
        config = MultibandConfig(
            enabled = true,
            lowXoverHz = 220f,
            highXoverHz = 3800f,
            bass = MultibandBandConfig(thresholdDb = -14f, ratio = 2.6f, attackMs = 18f, releaseMs = 180f, makeupDb = 0.5f),
            mid = MultibandBandConfig(thresholdDb = -14f, ratio = 2.0f, attackMs = 15f, releaseMs = 150f, makeupDb = 0.5f),
            treble = MultibandBandConfig(thresholdDb = -15f, ratio = 2.2f, attackMs = 7f, releaseMs = 100f, makeupDb = 0.5f)
        )
    ),
    VOCAL_CLEAR(
        label = "Vokal Jernih",
        config = MultibandConfig(
            enabled = true,
            lowXoverHz = 260f,
            highXoverHz = 3200f,
            bass = MultibandBandConfig(thresholdDb = -14f, ratio = 4.0f, attackMs = 12f, releaseMs = 140f, makeupDb = -0.5f),
            mid = MultibandBandConfig(thresholdDb = -16f, ratio = 2.2f, attackMs = 14f, releaseMs = 160f, makeupDb = 1.5f),
            treble = MultibandBandConfig(thresholdDb = -14f, ratio = 2.5f, attackMs = 5f, releaseMs = 80f, makeupDb = 0.5f)
        )
    ),
    NEUTRAL(
        label = "Netral",
        config = MultibandConfig(
            enabled = true,
            lowXoverHz = 250f,
            highXoverHz = 3500f,
            bass = MultibandBandConfig(thresholdDb = 0f, ratio = 1.0f, attackMs = 15f, releaseMs = 160f, makeupDb = 0f),
            mid = MultibandBandConfig(thresholdDb = 0f, ratio = 1.0f, attackMs = 12f, releaseMs = 140f, makeupDb = 0f),
            treble = MultibandBandConfig(thresholdDb = 0f, ratio = 1.0f, attackMs = 6f, releaseMs = 90f, makeupDb = 0f)
        )
    )
}

/**
 * Per-band channel routing for 10-band Pro Parametric EQ matching `PeqChannelMode`
 * in `rust-dsp/src/beta12_ext.rs` (Dual-Mono L/R & Mid/Side EQ).
 */
enum class PeqChannelMode(
    val code: Int,
    val shortLabel: String,
    val label: String
) {
    STEREO(0, "L+R", "Stereo"),
    LEFT(1, "L", "Kiri"),
    RIGHT(2, "R", "Kanan"),
    MID(3, "Mid", "Mid"),
    SIDE(4, "Side", "Side");

    companion object {
        fun fromCode(code: Int): PeqChannelMode = entries.firstOrNull { it.code == code } ?: STEREO
    }
}

/**
 * Analog harmonic warmth topology matching `WarmthMode` in `rust-dsp/src/warmth.rs`.
 * Automatically activates 2× Kaiser FIR oversampling in Rust DSP to prevent harmonic aliasing.
 */
enum class WarmthMode(
    val code: Int,
    val label: String,
    val detail: String
) {
    OFF(0, "Mati", "Bypass murni"),
    TUBE(1, "Tabung Triode", "Harmonik genap 2nd • Auto 2× OS"),
    TAPE(2, "Pita Analog", "Saturasi halus + silk HF • Auto 2× OS");

    companion object {
        fun fromCode(code: Int): WarmthMode = entries.firstOrNull { it.code == code } ?: OFF
    }
}

/**
 * Output dither & psychoacoustic noise shaping matching `DitherMode` in `rust-dsp/src/dither.rs`.
 */
enum class DitherMode(
    val code: Int,
    val label: String
) {
    OFF(0, "Mati"),
    TPDF_16(1, "TPDF 16-bit"),
    TPDF_24(2, "TPDF 24-bit"),
    F_WEIGHTED_16(3, "F-Weighted 16-bit"),
    F_WEIGHTED_24(4, "F-Weighted 24-bit");

    companion object {
        fun fromCode(code: Int): DitherMode = entries.firstOrNull { it.code == code } ?: OFF
    }
}

/**
 * Single band in the 10-band Pro Parametric EQ with cascade slope order `1..4` (12/24/36/48 dB/oct)
 * and independent Dual-Mono (L/R) or Mid/Side (M/S) routing.
 */
data class ProParametricBandConfig(
    val filterType: RustFilterType = RustFilterType.PEAKING,
    val slopeOrder: Int = 1,
    val frequencyHz: Float = 1000f,
    val gainDb: Float = 0f,
    val q: Float = 1.0f,
    val channelMode: PeqChannelMode = PeqChannelMode.STEREO
) {
    val slopeDbPerOct: Int
        get() = slopeOrder.coerceIn(1, 4) * 12

    fun normalized(defaultFreqHz: Float = 1000f): ProParametricBandConfig = ProParametricBandConfig(
        filterType = filterType,
        slopeOrder = slopeOrder.coerceIn(1, 4),
        frequencyHz = sanitize(frequencyHz, defaultFreqHz).coerceIn(10f, 20_000f),
        gainDb = sanitize(gainDb, 0f).coerceIn(-18f, 18f),
        q = sanitize(q, 1.0f).coerceIn(0.1f, 18.0f),
        channelMode = channelMode
    )
}

/**
 * Mid/Side studio monitoring mode matching `MsMonitorMode` in `rust-dsp/src/pro_ext.rs`.
 */
enum class MsMonitorMode(
    val code: Int,
    val label: String
) {
    NORMAL(0, "Normal"),
    MID_ONLY(1, "Mid (Mono)"),
    SIDE_ONLY(2, "Side (L−R)");

    companion object {
        fun fromCode(code: Int): MsMonitorMode = entries.firstOrNull { it.code == code } ?: NORMAL
    }
}

/**
 * Complete Pro DSP Extension V1 + Beta.12 Extension V2 configuration synchronized lock-free
 * to the Rust DSP engine.
 */
data class ProDspSettings(
    val proPeqEnabled: Boolean = false,
    val multiband: MultibandConfig = MultibandConfig(),
    val oversample2x: Boolean = false,
    val float64Internal: Boolean = false,
    val crossfeedPreset: CrossfeedPreset = CrossfeedPreset.BAUER,
    val parametricBands: List<ProParametricBandConfig> = DEFAULT_PRO_PEQ_BANDS,
    val swapLr: Boolean = false,
    val invertL: Boolean = false,
    val invertR: Boolean = false,
    val msMonitorMode: MsMonitorMode = MsMonitorMode.NORMAL,
    val fineVolumeEnabled: Boolean = false,
    /** Precision IEM volume step `0..100` (0 = Mute -60 dB; 1..100 = -39.6..0.0 dB in 0.4 dB/step). */
    val fineVolumeStep: Int = FINE_VOLUME_MAX_STEP,
    // Beta.12 Audiophile Pro DSP additions
    val convolverEnabled: Boolean = false,
    val convolverMix: Float = 0.70f,
    val convolverGainDb: Float = 0f,
    val convolverIrName: String = "",
    val convolverPresetId: String = "",
    val warmthMode: WarmthMode = WarmthMode.OFF,
    val warmthDrive: Float = 0.35f,
    val warmthMix: Float = 0.50f,
    val ditherMode: DitherMode = DitherMode.OFF
) {
    val fineVolumeDb: Float
        get() = fineVolumeStepToDb(fineVolumeStep)

    fun normalized(): ProDspSettings {
        val safeBands = List(PRO_PARAMETRIC_BAND_COUNT) { i ->
            val defFreq = DEFAULT_PRO_PEQ_FREQS_HZ[i]
            parametricBands.getOrElse(i) { ProParametricBandConfig(frequencyHz = defFreq) }.normalized(defFreq)
        }
        return copy(
            multiband = multiband.normalized(),
            parametricBands = safeBands,
            fineVolumeStep = fineVolumeStep.coerceIn(0, FINE_VOLUME_MAX_STEP),
            convolverMix = sanitize(convolverMix, 0.70f).coerceIn(0f, 1f),
            convolverGainDb = sanitize(convolverGainDb, 0f).coerceIn(-18f, 12f),
            warmthDrive = sanitize(warmthDrive, 0.35f).coerceIn(0f, 1f),
            warmthMix = sanitize(warmthMix, 0.50f).coerceIn(0f, 1f)
        )
    }

    companion object {
        const val PRO_PARAMETRIC_BAND_COUNT = 10
        const val FINE_VOLUME_MAX_STEP = 100
        const val FINE_VOLUME_STEP_DB = 0.4f

        fun fineVolumeStepToDb(step: Int): Float {
            val clamped = step.coerceIn(0, FINE_VOLUME_MAX_STEP)
            return when (clamped) {
                0 -> -60f
                FINE_VOLUME_MAX_STEP -> 0f
                else -> -((FINE_VOLUME_MAX_STEP - clamped) * FINE_VOLUME_STEP_DB)
            }
        }

        fun fineVolumeDbToStep(db: Float): Int {
            if (!db.isFinite() || db >= -0.05f) return FINE_VOLUME_MAX_STEP
            if (db <= -59.5f) return 0
            val stepsDown = ((-db) / FINE_VOLUME_STEP_DB).let { kotlin.math.round(it).toInt() }
            return (FINE_VOLUME_MAX_STEP - stepsDown).coerceIn(1, FINE_VOLUME_MAX_STEP)
        }

        val DEFAULT_PRO_PEQ_FREQS_HZ: FloatArray = floatArrayOf(
            32f, 64f, 125f, 250f, 500f, 1000f, 2000f, 4000f, 8000f, 16000f
        )
        val DEFAULT_PRO_PEQ_BANDS: List<ProParametricBandConfig> =
            DEFAULT_PRO_PEQ_FREQS_HZ.map { f ->
                ProParametricBandConfig(
                    filterType = RustFilterType.PEAKING,
                    slopeOrder = 1,
                    frequencyHz = f,
                    gainDb = 0f,
                    q = 1.0f,
                    channelMode = PeqChannelMode.STEREO
                )
            }
    }
}

/**
 * Binary little-endian codec for the 292-byte Pro DSP Extension V1 payload.
 * Layout MUST match `rust-dsp/src/pro_ext.rs` byte-for-byte.
 */
object ProDspExtensionCodec {
    const val VERSION = 1
    const val BYTE_SIZE = 292
    const val FLAG_PEQ10_ENABLED = 1 shl 0
    const val FLAG_MULTIBAND_ENABLED = 1 shl 1
    const val FLAG_OVERSAMPLE_2X = 1 shl 2
    const val FLAG_FLOAT64_INTERNAL = 1 shl 3
    const val FLAG_SWAP_LR = 1 shl 4
    const val FLAG_INVERT_L = 1 shl 5
    const val FLAG_INVERT_R = 1 shl 6
    const val FLAG_FINE_VOLUME_ENABLED = 1 shl 7

    fun encodeToByteArray(settings: ProDspSettings): ByteArray {
        val bytes = ByteArray(BYTE_SIZE)
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        encodeInto(settings, buf)
        return bytes
    }

    fun encodeInto(settings: ProDspSettings, dest: ByteBuffer): Boolean {
        if (dest.capacity() < BYTE_SIZE) return false
        val safe = settings.normalized()
        val view = if (dest.order() == ByteOrder.LITTLE_ENDIAN) {
            dest
        } else {
            dest.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        }
        var flags = 0
        if (safe.proPeqEnabled) flags = flags or FLAG_PEQ10_ENABLED
        if (safe.multiband.enabled) flags = flags or FLAG_MULTIBAND_ENABLED
        if (safe.oversample2x) flags = flags or FLAG_OVERSAMPLE_2X
        if (safe.float64Internal) flags = flags or FLAG_FLOAT64_INTERNAL
        if (safe.swapLr) flags = flags or FLAG_SWAP_LR
        if (safe.invertL) flags = flags or FLAG_INVERT_L
        if (safe.invertR) flags = flags or FLAG_INVERT_R
        if (safe.fineVolumeEnabled) flags = flags or FLAG_FINE_VOLUME_ENABLED

        view.putInt(0, VERSION)
        view.putInt(4, flags)
        view.putInt(8, safe.crossfeedPreset.code)
        view.putFloat(12, safe.multiband.lowXoverHz)
        view.putFloat(16, safe.multiband.highXoverHz)

        val mbBands = listOf(safe.multiband.bass, safe.multiband.mid, safe.multiband.treble)
        for (i in 0 until 3) {
            val base = 20 + i * 20
            val b = mbBands[i]
            view.putFloat(base, normZero(b.thresholdDb))
            view.putFloat(base + 4, b.ratio)
            view.putFloat(base + 8, b.attackMs)
            view.putFloat(base + 12, b.releaseMs)
            view.putFloat(base + 16, normZero(b.makeupDb))
        }

        for (i in 0 until ProDspSettings.PRO_PARAMETRIC_BAND_COUNT) {
            val base = 80 + i * 20
            val p = safe.parametricBands[i]
            view.putInt(base, p.filterType.code)
            view.putInt(base + 4, p.slopeOrder.coerceIn(1, 4))
            view.putFloat(base + 8, p.frequencyHz)
            view.putFloat(base + 12, normZero(p.gainDb))
            view.putFloat(base + 16, p.q)
        }
        view.putInt(280, safe.msMonitorMode.code)
        view.putFloat(284, normZero(safe.fineVolumeDb))
        // Reserved byte slot 288..291 zeroed
        view.putInt(288, 0)
        return true
    }

    fun decode(bytes: ByteArray): ProDspSettings? {
        if (bytes.size != BYTE_SIZE) return null
        val view = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        if (view.getInt(0) != VERSION) return null
        val flags = view.getInt(4)
        val knownMask = FLAG_PEQ10_ENABLED or
            FLAG_MULTIBAND_ENABLED or
            FLAG_OVERSAMPLE_2X or
            FLAG_FLOAT64_INTERNAL or
            FLAG_SWAP_LR or
            FLAG_INVERT_L or
            FLAG_INVERT_R or
            FLAG_FINE_VOLUME_ENABLED
        if ((flags and knownMask.inv()) != 0) return null
        val preset = CrossfeedPreset.entries.firstOrNull { it.code == view.getInt(8) } ?: return null
        val lowXover = view.getFloat(12)
        val highXover = view.getFloat(16)
        if (!lowXover.isFinite() || !highXover.isFinite() || lowXover < 80f || lowXover > 600f ||
            highXover < 1200f || highXover > 8000f || lowXover >= highXover
        ) return null

        val mbList = MutableList(3) { MultibandBandConfig() }
        for (i in 0 until 3) {
            val base = 20 + i * 20
            val thr = view.getFloat(base)
            val ratio = view.getFloat(base + 4)
            val atk = view.getFloat(base + 8)
            val rel = view.getFloat(base + 12)
            val mk = view.getFloat(base + 16)
            if (!thr.isFinite() || thr !in -36f..0f || !ratio.isFinite() || ratio !in 1f..12f ||
                !atk.isFinite() || atk !in 1f..100f || !rel.isFinite() || rel !in 20f..600f ||
                !mk.isFinite() || mk !in -6f..12f
            ) return null
            mbList[i] = MultibandBandConfig(thr, ratio, atk, rel, mk)
        }

        val peqList = MutableList(ProDspSettings.PRO_PARAMETRIC_BAND_COUNT) {
            ProParametricBandConfig(frequencyHz = ProDspSettings.DEFAULT_PRO_PEQ_FREQS_HZ[it])
        }
        for (i in 0 until ProDspSettings.PRO_PARAMETRIC_BAND_COUNT) {
            val base = 80 + i * 20
            val ft = RustFilterType.fromCode(view.getInt(base)) ?: return null
            val slope = view.getInt(base + 4)
            val freq = view.getFloat(base + 8)
            val gain = view.getFloat(base + 12)
            val q = view.getFloat(base + 16)
            if (slope !in 1..4 || !freq.isFinite() || freq !in 10f..20_000f ||
                !gain.isFinite() || gain !in -18f..18f || !q.isFinite() || q !in 0.1f..18.0f
            ) return null
            peqList[i] = ProParametricBandConfig(ft, slope, freq, gain, q)
        }

        val msMode = MsMonitorMode.entries.firstOrNull { it.code == view.getInt(280) } ?: return null
        val fineVolDb = view.getFloat(284)
        if (!fineVolDb.isFinite() || fineVolDb !in -60f..0f) return null

        return ProDspSettings(
            proPeqEnabled = (flags and FLAG_PEQ10_ENABLED) != 0,
            multiband = MultibandConfig(
                enabled = (flags and FLAG_MULTIBAND_ENABLED) != 0,
                lowXoverHz = lowXover,
                highXoverHz = highXover,
                bass = mbList[0],
                mid = mbList[1],
                treble = mbList[2]
            ),
            oversample2x = (flags and FLAG_OVERSAMPLE_2X) != 0,
            float64Internal = (flags and FLAG_FLOAT64_INTERNAL) != 0,
            crossfeedPreset = preset,
            parametricBands = peqList,
            swapLr = (flags and FLAG_SWAP_LR) != 0,
            invertL = (flags and FLAG_INVERT_L) != 0,
            invertR = (flags and FLAG_INVERT_R) != 0,
            msMonitorMode = msMode,
            fineVolumeEnabled = (flags and FLAG_FINE_VOLUME_ENABLED) != 0,
            fineVolumeStep = ProDspSettings.fineVolumeDbToStep(fineVolDb)
        )
    }

    private fun normZero(v: Float): Float = if (v == 0f) 0f else v
}

/**
 * Binary little-endian codec for the 56-byte Beta.12 Extension V2 payload.
 * Layout MUST match `rust-dsp/src/beta12_ext.rs` byte-for-byte.
 */
object Beta12ExtensionCodec {
    const val VERSION = 1
    const val BYTE_SIZE = 56
    const val FLAG_CONVOLVER_ENABLED = 1 shl 0

    fun encodeToByteArray(settings: ProDspSettings): ByteArray {
        val bytes = ByteArray(BYTE_SIZE)
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        encodeInto(settings, buf)
        return bytes
    }

    fun encodeInto(settings: ProDspSettings, dest: ByteBuffer): Boolean {
        if (dest.capacity() < BYTE_SIZE) return false
        val safe = settings.normalized()
        val view = if (dest.order() == ByteOrder.LITTLE_ENDIAN) {
            dest
        } else {
            dest.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        }
        val flags = if (safe.convolverEnabled) FLAG_CONVOLVER_ENABLED else 0
        view.putInt(0, VERSION)
        view.putInt(4, flags)
        view.putFloat(8, safe.convolverMix)
        view.putFloat(12, if (safe.convolverGainDb == 0f) 0f else safe.convolverGainDb)
        view.putInt(16, safe.warmthMode.code)
        view.putFloat(20, safe.warmthDrive)
        view.putFloat(24, safe.warmthMix)
        view.putInt(28, safe.ditherMode.code)
        for (i in 0 until ProDspSettings.PRO_PARAMETRIC_BAND_COUNT) {
            view.put(32 + i, safe.parametricBands[i].channelMode.code.toByte())
        }
        for (i in 42 until BYTE_SIZE) {
            view.put(i, 0.toByte())
        }
        return true
    }

    fun decode(bytes: ByteArray): ProDspSettings? {
        if (bytes.size != BYTE_SIZE) return null
        val view = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        if (view.getInt(0) != VERSION) return null
        val flags = view.getInt(4)
        if ((flags and FLAG_CONVOLVER_ENABLED.inv()) != 0) return null
        val cMix = view.getFloat(8)
        val cGain = view.getFloat(12)
        val wMode = WarmthMode.entries.firstOrNull { it.code == view.getInt(16) } ?: return null
        val wDrive = view.getFloat(20)
        val wMix = view.getFloat(24)
        val dMode = DitherMode.entries.firstOrNull { it.code == view.getInt(28) } ?: return null
        if (!cMix.isFinite() || cMix !in 0f..1f || !cGain.isFinite() || cGain !in -18f..12f ||
            !wDrive.isFinite() || wDrive !in 0f..1f || !wMix.isFinite() || wMix !in 0f..1f
        ) return null
        val bands = List(ProDspSettings.PRO_PARAMETRIC_BAND_COUNT) { i ->
            val ch = PeqChannelMode.entries.firstOrNull { it.code == (view.get(32 + i).toInt() and 0xFF) }
                ?: return null
            ProParametricBandConfig(
                frequencyHz = ProDspSettings.DEFAULT_PRO_PEQ_FREQS_HZ[i],
                channelMode = ch
            )
        }
        return ProDspSettings(
            parametricBands = bands,
            convolverEnabled = (flags and FLAG_CONVOLVER_ENABLED) != 0,
            convolverMix = cMix,
            convolverGainDb = cGain,
            warmthMode = wMode,
            warmthDrive = wDrive,
            warmthMix = wMix,
            ditherMode = dMode
        )
    }
}

/**
 * SharedPreferences persistence store for [ProDspSettings]. Included in `AppBackupManager`.
 */
object ProDspSettingsStore {
    const val PREFS = "shyntax_pro_dsp"
    private const val KEY_JSON = "pro_dsp_v1"

    fun load(context: Context): ProDspSettings {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_JSON, null) ?: return ProDspSettings()
        return fromJson(raw) ?: ProDspSettings()
    }

    fun save(context: Context, settings: ProDspSettings) {
        val safe = settings.normalized()
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_JSON, toJson(safe))
            .apply()
    }

    fun toJson(settings: ProDspSettings): String {
        val safe = settings.normalized()
        val root = JSONObject()
            .put("proPeqEnabled", safe.proPeqEnabled)
            .put("oversample2x", safe.oversample2x)
            .put("float64Internal", safe.float64Internal)
            .put("crossfeedPreset", safe.crossfeedPreset.code)
            .put("swapLr", safe.swapLr)
            .put("invertL", safe.invertL)
            .put("invertR", safe.invertR)
            .put("msMonitorMode", safe.msMonitorMode.code)
            .put("fineVolumeEnabled", safe.fineVolumeEnabled)
            .put("fineVolumeStep", safe.fineVolumeStep)
            .put("convolverEnabled", safe.convolverEnabled)
            .put("convolverMix", safe.convolverMix.toDouble())
            .put("convolverGainDb", safe.convolverGainDb.toDouble())
            .put("convolverIrName", safe.convolverIrName)
            .put("convolverPresetId", safe.convolverPresetId)
            .put("warmthMode", safe.warmthMode.code)
            .put("warmthDrive", safe.warmthDrive.toDouble())
            .put("warmthMix", safe.warmthMix.toDouble())
            .put("ditherMode", safe.ditherMode.code)
        val mb = JSONObject()
            .put("enabled", safe.multiband.enabled)
            .put("lowXoverHz", safe.multiband.lowXoverHz.toDouble())
            .put("highXoverHz", safe.multiband.highXoverHz.toDouble())
            .put("bands", JSONArray().apply {
                listOf(safe.multiband.bass, safe.multiband.mid, safe.multiband.treble).forEach { b ->
                    put(
                        JSONObject()
                            .put("thresholdDb", b.thresholdDb.toDouble())
                            .put("ratio", b.ratio.toDouble())
                            .put("attackMs", b.attackMs.toDouble())
                            .put("releaseMs", b.releaseMs.toDouble())
                            .put("makeupDb", b.makeupDb.toDouble())
                    )
                }
            })
        root.put("multiband", mb)
        root.put("parametricBands", JSONArray().apply {
            safe.parametricBands.forEach { p ->
                put(
                    JSONObject()
                        .put("type", p.filterType.code)
                        .put("slopeOrder", p.slopeOrder)
                        .put("freqHz", p.frequencyHz.toDouble())
                        .put("gainDb", p.gainDb.toDouble())
                        .put("q", p.q.toDouble())
                        .put("channelMode", p.channelMode.code)
                )
            }
        })
        return root.toString()
    }

    fun fromJson(raw: String): ProDspSettings? = runCatching {
        val root = JSONObject(raw)
        val mbObj = root.optJSONObject("multiband")
        val mbArr = mbObj?.optJSONArray("bands")
        fun parseMbBand(idx: Int, fallback: MultibandBandConfig): MultibandBandConfig {
            val o = mbArr?.optJSONObject(idx) ?: return fallback
            return MultibandBandConfig(
                thresholdDb = o.optDouble("thresholdDb", fallback.thresholdDb.toDouble()).toFloat(),
                ratio = o.optDouble("ratio", fallback.ratio.toDouble()).toFloat(),
                attackMs = o.optDouble("attackMs", fallback.attackMs.toDouble()).toFloat(),
                releaseMs = o.optDouble("releaseMs", fallback.releaseMs.toDouble()).toFloat(),
                makeupDb = o.optDouble("makeupDb", fallback.makeupDb.toDouble()).toFloat()
            ).normalized()
        }
        val mb = if (mbObj != null) {
            MultibandConfig(
                enabled = mbObj.optBoolean("enabled", false),
                lowXoverHz = mbObj.optDouble("lowXoverHz", 250.0).toFloat(),
                highXoverHz = mbObj.optDouble("highXoverHz", 3500.0).toFloat(),
                bass = parseMbBand(0, MultibandConfig.DEFAULT_BASS),
                mid = parseMbBand(1, MultibandConfig.DEFAULT_MID),
                treble = parseMbBand(2, MultibandConfig.DEFAULT_TREBLE)
            ).normalized()
        } else {
            MultibandConfig()
        }
        val peqArr = root.optJSONArray("parametricBands")
        val peqBands = List(ProDspSettings.PRO_PARAMETRIC_BAND_COUNT) { i ->
            val defFreq = ProDspSettings.DEFAULT_PRO_PEQ_FREQS_HZ[i]
            val o = peqArr?.optJSONObject(i)
            if (o != null) {
                ProParametricBandConfig(
                    filterType = RustFilterType.fromCode(o.optInt("type", RustFilterType.PEAKING.code))
                        ?: RustFilterType.PEAKING,
                    slopeOrder = o.optInt("slopeOrder", 1),
                    frequencyHz = o.optDouble("freqHz", defFreq.toDouble()).toFloat(),
                    gainDb = o.optDouble("gainDb", 0.0).toFloat(),
                    q = o.optDouble("q", 1.0).toFloat(),
                    channelMode = PeqChannelMode.fromCode(o.optInt("channelMode", 0))
                ).normalized(defFreq)
            } else {
                ProParametricBandConfig(frequencyHz = defFreq)
            }
        }
        ProDspSettings(
            proPeqEnabled = root.optBoolean("proPeqEnabled", false),
            multiband = mb,
            oversample2x = root.optBoolean("oversample2x", false),
            float64Internal = root.optBoolean("float64Internal", false),
            crossfeedPreset = CrossfeedPreset.fromCode(root.optInt("crossfeedPreset", 0)),
            parametricBands = peqBands,
            swapLr = root.optBoolean("swapLr", false),
            invertL = root.optBoolean("invertL", false),
            invertR = root.optBoolean("invertR", false),
            msMonitorMode = MsMonitorMode.fromCode(root.optInt("msMonitorMode", 0)),
            fineVolumeEnabled = root.optBoolean("fineVolumeEnabled", false),
            fineVolumeStep = root.optInt("fineVolumeStep", ProDspSettings.FINE_VOLUME_MAX_STEP),
            convolverEnabled = root.optBoolean("convolverEnabled", false),
            convolverMix = root.optDouble("convolverMix", 0.70).toFloat(),
            convolverGainDb = root.optDouble("convolverGainDb", 0.0).toFloat(),
            convolverIrName = root.optString("convolverIrName", ""),
            convolverPresetId = root.optString("convolverPresetId", ""),
            warmthMode = WarmthMode.fromCode(root.optInt("warmthMode", 0)),
            warmthDrive = root.optDouble("warmthDrive", 0.35).toFloat(),
            warmthMix = root.optDouble("warmthMix", 0.50).toFloat(),
            ditherMode = DitherMode.fromCode(root.optInt("ditherMode", 0))
        ).normalized()
    }.getOrNull()
}

/**
 * Real-time studio loudness & dynamics readout streamed from Rust DSP (`nativeReadStudioMeter`).
 */
data class StudioMeterSnapshot(
    val truePeakDbtp: Float = -120f,
    val lufsShortTerm: Float = -70f,
    val lufsMomentary: Float = -70f,
    val mbGrBassDb: Float = 0f,
    val mbGrMidDb: Float = 0f,
    val mbGrTrebleDb: Float = 0f,
    val limiterGrDb: Float = 0f,
    val fineVolumeDb: Float = 0f,
    val hasSignal: Boolean = false
) {
    companion object {
        const val FLOAT_COUNT = 8
        val SILENT = StudioMeterSnapshot()

        fun fromFloatArray(values: FloatArray): StudioMeterSnapshot {
            if (values.size < FLOAT_COUNT) return SILENT
            val tp = if (values[0].isFinite()) values[0].coerceIn(-120f, 12f) else -120f
            val lufsS = if (values[1].isFinite()) values[1].coerceIn(-70f, 0f) else -70f
            val lufsM = if (values[2].isFinite()) values[2].coerceIn(-70f, 0f) else -70f
            val grB = if (values[3].isFinite()) values[3].coerceIn(-36f, 0f) else 0f
            val grM = if (values[4].isFinite()) values[4].coerceIn(-36f, 0f) else 0f
            val grT = if (values[5].isFinite()) values[5].coerceIn(-36f, 0f) else 0f
            val lim = if (values[6].isFinite()) values[6].coerceIn(-36f, 0f) else 0f
            val fv = if (values[7].isFinite()) values[7].coerceIn(-60f, 0f) else 0f
            return StudioMeterSnapshot(
                truePeakDbtp = tp,
                lufsShortTerm = lufsS,
                lufsMomentary = lufsM,
                mbGrBassDb = grB,
                mbGrMidDb = grM,
                mbGrTrebleDb = grT,
                limiterGrDb = lim,
                fineVolumeDb = fv,
                hasSignal = tp > -115f || lufsS > -69f
            )
        }
    }
}

/**
 * Lock-free holder for live [StudioMeterSnapshot]. Updated on a throttled cadence (~15 Hz) from
 * [RustDspAudioProcessor] and only posts to Compose when values actually change.
 */
object StudioMeterState {
    private val ref = AtomicReference(StudioMeterSnapshot.SILENT)

    var snapshot by mutableStateOf(StudioMeterSnapshot.SILENT)
        private set

    fun current(): StudioMeterSnapshot = ref.get()

    fun publish(next: StudioMeterSnapshot) {
        val prev = ref.getAndSet(next)
        if (prev == next) return
        val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull()
        if (mainLooper == null || Looper.myLooper() == mainLooper) {
            if (snapshot != next) snapshot = next
        } else {
            Handler(mainLooper).post {
                val latest = ref.get()
                if (snapshot != latest) snapshot = latest
            }
        }
    }

    fun reset() {
        publish(StudioMeterSnapshot.SILENT)
    }
}

/**
 * Lock-free versioned mailbox + Compose state holder for [ProDspSettings].
 * Read directly from the Media3 audio thread with zero locks and zero allocations.
 */
object ProDspController {
    data class VersionedSettings(val version: Long, val settings: ProDspSettings)

    private val ref = AtomicReference(VersionedSettings(1L, ProDspSettings()))

    var state by mutableStateOf(ProDspSettings())
        private set

    fun current(): VersionedSettings = ref.get()

    fun initialize(context: Context) {
        val appCtx = context.applicationContext ?: context
        val loaded = ProDspSettingsStore.load(appCtx)
        publish(loaded)
        ConvolverIrLoader.restoreForSettings(appCtx, loaded)
    }

    fun update(context: Context, next: ProDspSettings) {
        val safe = next.normalized()
        ProDspSettingsStore.save(context.applicationContext ?: context, safe)
        publish(safe)
    }

    internal fun setForTesting(next: ProDspSettings) {
        publish(next.normalized())
    }

    private fun publish(safe: ProDspSettings) {
        while (true) {
            val prev = ref.get()
            val updated = VersionedSettings(prev.version + 1L, safe)
            if (ref.compareAndSet(prev, updated)) break
        }
        val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull()
        if (mainLooper == null || Looper.myLooper() == mainLooper) {
            if (state != safe) state = safe
        } else {
            Handler(mainLooper).post {
                val latest = ref.get().settings
                if (state != latest) state = latest
            }
        }
    }
}

private fun sanitize(value: Float, fallback: Float): Float =
    if (value.isFinite()) value else fallback
