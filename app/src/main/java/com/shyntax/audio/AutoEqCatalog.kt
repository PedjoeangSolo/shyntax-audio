package com.shyntax.audio

import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Headphones
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale
import kotlin.math.ceil

/**
 * Analytical EQ/PEQ headroom guard: inspects the exact biquad magnitude curve (20 Hz..20 kHz)
 * for active Graphic (31/10-band) or Parametric (5-band) filters and computes the negative preamp
 * offset needed so EQ peaks never exceed 0 dB and trigger unnecessary limiter pumping on vocals/mids.
 *
 * Bass Boost is intentionally excluded because Rust DSP beta.9 applies dynamic low-band ceiling
 * protection automatically.
 */
object EqHeadroomGuard {
    private const val PREF_KEY_AUTO_PREAMP = "auto_preamp_enabled"

    fun isEnabled(context: Context): Boolean =
        (context.applicationContext ?: context)
            .getSharedPreferences(AudioEffectSettingsStore.EQ_PREFS, Context.MODE_PRIVATE)
            .getBoolean(PREF_KEY_AUTO_PREAMP, false)

    fun setEnabled(context: Context, enabled: Boolean) {
        (context.applicationContext ?: context)
            .getSharedPreferences(AudioEffectSettingsStore.EQ_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(PREF_KEY_AUTO_PREAMP, enabled)
            .apply()
    }

    /**
     * Computes recommended preamp in dB (`-12.0..0.0`, snapped down to 0.5 dB steps)
     * from the analytical RBJ biquad transfer function.
     */
    fun computeSafePreampDb(
        eqEnabled: Boolean,
        parametricActive: Boolean,
        bandCount: Int,
        graphicLevels: List<Float>,
        parametricFrequencies: List<Float> = AudioEffectSettings.DEFAULT_PARAMETRIC_FREQUENCIES,
        parametricGains: List<Float> = AudioEffectSettings.DEFAULT_PARAMETRIC_GAINS,
        parametricQs: List<Float> = AudioEffectSettings.DEFAULT_PARAMETRIC_QS,
        parametricFilterTypes: List<RustFilterType> = AudioEffectSettings.DEFAULT_PARAMETRIC_FILTER_TYPES,
        trebleDb: Int = 0
    ): Float {
        if (!eqEnabled && trebleDb <= 0) return 0f
        val mode = when {
            parametricActive -> EqCurveMode.PARAMETRIC
            bandCount == 10 -> EqCurveMode.GRAPHIC_10
            else -> EqCurveMode.GRAPHIC_31
        }
        val curve = EqResponse.computeCurve(
            mode = mode,
            eqEnabled = eqEnabled,
            preampDb = 0f,
            graphicLevelsDb = graphicLevels,
            parametricFrequenciesHz = parametricFrequencies,
            parametricGainsDb = parametricGains,
            parametricQs = parametricQs,
            bassBoostPercent = 0,
            trebleDb = trebleDb.coerceAtLeast(0),
            pointCount = 96,
            parametricFilterTypes = parametricFilterTypes
        )
        val peakBoost = curve.maxDb
        if (!peakBoost.isFinite() || peakBoost <= 0.15) return 0f
        val halfSteps = ceil(peakBoost * 2.0) / 2.0
        return (-halfSteps).toFloat().coerceIn(-12f, 0f)
    }

    fun applyToSettings(settings: AudioEffectSettings, enabled: Boolean): AudioEffectSettings {
        if (!enabled) return settings
        val safe = settings.normalized()
        val preamp = computeSafePreampDb(
            eqEnabled = safe.eqEnabled,
            parametricActive = safe.eqParametricActive,
            bandCount = safe.eqBandCount,
            graphicLevels = safe.eqLevels,
            parametricFrequencies = safe.parametricFrequencies,
            parametricGains = safe.parametricGains,
            parametricQs = safe.parametricQs,
            parametricFilterTypes = safe.parametricFilterTypes,
            trebleDb = safe.treble
        )
        return safe.copy(eqPreamp = preamp)
    }
}

enum class HeadphoneEqCategory(val label: String) {
    IEM("IEM"),
    OVER_EAR("Over-Ear"),
    TWS_BT("TWS / BT")
}

data class HeadphonePeqBand(
    val freqHz: Float,
    val gainDb: Float,
    val q: Float,
    val type: RustFilterType = RustFilterType.PEAKING
)

data class HeadphoneAutoEqProfile(
    val id: String,
    val brand: String,
    val model: String,
    val category: HeadphoneEqCategory,
    val targetLabel: String,
    val notes: String,
    val bands: List<HeadphonePeqBand>
) {
    val displayName: String get() = "$brand $model"

    fun toImportedProfile(base: AudioEffectSettings): ImportedEqProfile {
        val freqs = MutableList(AudioEffectSettings.PARAMETRIC_BAND_COUNT) {
            AudioEffectSettings.DEFAULT_PARAMETRIC_FREQUENCIES[it]
        }
        val gains = MutableList(AudioEffectSettings.PARAMETRIC_BAND_COUNT) { 0f }
        val qs = MutableList(AudioEffectSettings.PARAMETRIC_BAND_COUNT) { 1f }
        val types = MutableList(AudioEffectSettings.PARAMETRIC_BAND_COUNT) { RustFilterType.PEAKING }

        bands.take(AudioEffectSettings.PARAMETRIC_BAND_COUNT).forEachIndexed { idx, band ->
            freqs[idx] = band.freqHz.coerceIn(20f, 20000f)
            gains[idx] = band.gainDb.coerceIn(-12f, 12f)
            qs[idx] = band.q.coerceIn(0.3f, 4f)
            types[idx] = band.type
        }
        val autoPreamp = EqHeadroomGuard.computeSafePreampDb(
            eqEnabled = true,
            parametricActive = true,
            bandCount = base.eqBandCount,
            graphicLevels = base.eqLevels,
            parametricFrequencies = freqs,
            parametricGains = gains,
            parametricQs = qs,
            parametricFilterTypes = types
        )
        return ImportedEqProfile(
            name = displayName,
            formatLabel = "AutoEQ • $targetLabel",
            settings = base.copy(
                eqEnabled = true,
                eqParametricActive = true,
                eqPreamp = autoPreamp,
                parametricFrequencies = freqs,
                parametricGains = gains,
                parametricQs = qs,
                parametricFilterTypes = types
            ).normalized()
        )
    }
}

/**
 * Curated offline AutoEQ-style 5-band Parametric EQ catalog for 32 popular IEMs,
 * audiophile over-ear headphones, and TWS/Bluetooth sets.
 */
object AutoEqCatalog {
    val profiles: List<HeadphoneAutoEqProfile> = listOf(
        // --- IEM (16) ---
        HeadphoneAutoEqProfile(
            id = "moondrop_chu2", brand = "Moondrop", model = "Chu II",
            category = HeadphoneEqCategory.IEM, targetLabel = "Harman IE 2019",
            notes = "Jinakkan sedikit mid-bass & puncak 4.5 kHz, tambah kilau udara.",
            bands = listOf(
                HeadphonePeqBand(85f, 1.5f, 0.7f, RustFilterType.LOW_SHELF),
                HeadphonePeqBand(220f, -1.6f, 1.1f),
                HeadphonePeqBand(1900f, 1.4f, 1.4f),
                HeadphonePeqBand(4600f, -2.4f, 2.2f),
                HeadphonePeqBand(11500f, 1.8f, 0.8f, RustFilterType.HIGH_SHELF)
            )
        ),
        HeadphoneAutoEqProfile(
            id = "moondrop_aria", brand = "Moondrop", model = "Aria / Aria 2",
            category = HeadphoneEqCategory.IEM, targetLabel = "Harman IE 2019",
            notes = "Rapikan mid-bass hangat & angkat detail vokal atas.",
            bands = listOf(
                HeadphonePeqBand(65f, 1.2f, 0.7f, RustFilterType.LOW_SHELF),
                HeadphonePeqBand(240f, -1.8f, 1.0f),
                HeadphonePeqBand(2600f, 1.6f, 1.6f),
                HeadphonePeqBand(5800f, -2.0f, 2.5f),
                HeadphonePeqBand(12000f, 2.2f, 0.7f, RustFilterType.HIGH_SHELF)
            )
        ),
        HeadphoneAutoEqProfile(
            id = "moondrop_blessing3", brand = "Moondrop", model = "Blessing 3",
            category = HeadphoneEqCategory.IEM, targetLabel = "IEF + Bass Shelf",
            notes = "Tambah bobot sub-bass & sedikit kehangatan vokal bawah.",
            bands = listOf(
                HeadphonePeqBand(95f, 3.2f, 0.7f, RustFilterType.LOW_SHELF),
                HeadphonePeqBand(320f, 1.0f, 1.1f),
                HeadphonePeqBand(2900f, -1.4f, 1.8f),
                HeadphonePeqBand(6200f, -1.6f, 2.6f),
                HeadphonePeqBand(13000f, 1.0f, 0.8f, RustFilterType.HIGH_SHELF)
            )
        ),
        HeadphoneAutoEqProfile(
            id = "7hz_zero", brand = "7Hz", model = "Salnotes Zero",
            category = HeadphoneEqCategory.IEM, targetLabel = "Harman IE 2019",
            notes = "Tambah sub-bass yang tipis & haluskan treble 6 kHz.",
            bands = listOf(
                HeadphonePeqBand(105f, 3.5f, 0.7f, RustFilterType.LOW_SHELF),
                HeadphonePeqBand(380f, 0.8f, 1.2f),
                HeadphonePeqBand(2400f, -1.2f, 1.8f),
                HeadphonePeqBand(6300f, -2.2f, 2.5f),
                HeadphonePeqBand(11500f, 1.4f, 0.9f, RustFilterType.HIGH_SHELF)
            )
        ),
        HeadphoneAutoEqProfile(
            id = "7hz_zero2", brand = "7Hz x Crinacle", model = "Zero:2",
            category = HeadphoneEqCategory.IEM, targetLabel = "IEF Neutral",
            notes = "Koreksi mid-bass ringan & tambahkan kejernihan 3–12 kHz.",
            bands = listOf(
                HeadphonePeqBand(180f, -1.8f, 0.9f),
                HeadphonePeqBand(750f, 0.8f, 1.2f),
                HeadphonePeqBand(2800f, 1.5f, 1.7f),
                HeadphonePeqBand(6500f, -1.2f, 2.4f),
                HeadphonePeqBand(12500f, 2.0f, 0.8f, RustFilterType.HIGH_SHELF)
            )
        ),
        HeadphoneAutoEqProfile(
            id = "tangzu_waner", brand = "Tangzu", model = "Wan'er S.G",
            category = HeadphoneEqCategory.IEM, targetLabel = "Harman IE 2019",
            notes = "Bersihkan mid-bass & beri ekstensi udara treble lebih lega.",
            bands = listOf(
                HeadphonePeqBand(75f, 1.4f, 0.7f, RustFilterType.LOW_SHELF),
                HeadphonePeqBand(230f, -2.2f, 1.0f),
                HeadphonePeqBand(1800f, -1.0f, 1.5f),
                HeadphonePeqBand(4200f, 1.8f, 1.8f),
                HeadphonePeqBand(11000f, 2.4f, 0.8f, RustFilterType.HIGH_SHELF)
            )
        ),
        HeadphoneAutoEqProfile(
            id = "truthear_hexa", brand = "Truthear", model = "Hexa",
            category = HeadphoneEqCategory.IEM, targetLabel = "Harman IE 2019",
            notes = "Isi sub-bass lebih dalam & lembutkan sedikit 8 kHz.",
            bands = listOf(
                HeadphonePeqBand(100f, 2.8f, 0.7f, RustFilterType.LOW_SHELF),
                HeadphonePeqBand(260f, 0.8f, 1.2f),
                HeadphonePeqBand(3100f, 1.0f, 1.6f),
                HeadphonePeqBand(7800f, -1.8f, 2.8f),
                HeadphonePeqBand(13500f, 1.2f, 0.9f, RustFilterType.HIGH_SHELF)
            )
        ),
        HeadphoneAutoEqProfile(
            id = "truthear_zero_red", brand = "Truthear x Crinacle", model = "ZERO:RED",
            category = HeadphoneEqCategory.IEM, targetLabel = "Harman IE 2019",
            notes = "Sedikit punch sub-bass & angkat presence 4 kHz untuk vokal tegas.",
            bands = listOf(
                HeadphonePeqBand(90f, 2.0f, 0.7f, RustFilterType.LOW_SHELF),
                HeadphonePeqBand(220f, -1.0f, 1.2f),
                HeadphonePeqBand(3800f, 1.6f, 1.8f),
                HeadphonePeqBand(6800f, -1.4f, 2.6f),
                HeadphonePeqBand(12500f, 1.6f, 0.8f, RustFilterType.HIGH_SHELF)
            )
        ),
        HeadphoneAutoEqProfile(
            id = "kz_zsn_prox", brand = "KZ", model = "ZSN Pro X",
            category = HeadphoneEqCategory.IEM, targetLabel = "Harman IE 2019",
            notes = "Redam sibilance tajam 2.5–8 kHz & rapikan bass V-shape.",
            bands = listOf(
                HeadphonePeqBand(160f, -3.2f, 0.9f),
                HeadphonePeqBand(900f, 1.8f, 1.1f),
                HeadphonePeqBand(2700f, -3.5f, 1.8f),
                HeadphonePeqBand(5200f, -4.5f, 2.2f),
                HeadphonePeqBand(8500f, -3.2f, 2.5f)
            )
        ),
        HeadphoneAutoEqProfile(
            id = "kz_castor_bass", brand = "KZ", model = "Castor (Bass Ed.)",
            category = HeadphoneEqCategory.IEM, targetLabel = "Harman Balanced",
            notes = "Kontrol bloat mid-bass agar vokal lebih maju & jernih.",
            bands = listOf(
                HeadphonePeqBand(150f, -3.4f, 0.8f),
                HeadphonePeqBand(420f, 1.2f, 1.2f),
                HeadphonePeqBand(2400f, 1.8f, 1.5f),
                HeadphonePeqBand(5400f, -2.6f, 2.4f),
                HeadphonePeqBand(11500f, 1.5f, 0.8f, RustFilterType.HIGH_SHELF)
            )
        ),
        HeadphoneAutoEqProfile(
            id = "kiwi_cadenza", brand = "Kiwi Ears", model = "Cadenza",
            category = HeadphoneEqCategory.IEM, targetLabel = "Harman IE 2019",
            notes = "Kencangkan mid-bass hangat & tambah kilau treble atas.",
            bands = listOf(
                HeadphonePeqBand(70f, 1.0f, 0.7f, RustFilterType.LOW_SHELF),
                HeadphonePeqBand(210f, -1.8f, 1.0f),
                HeadphonePeqBand(3100f, 1.3f, 1.7f),
                HeadphonePeqBand(6000f, -1.5f, 2.4f),
                HeadphonePeqBand(12000f, 2.0f, 0.8f, RustFilterType.HIGH_SHELF)
            )
        ),
        HeadphoneAutoEqProfile(
            id = "simgot_ew200", brand = "Simgot", model = "EW200",
            category = HeadphoneEqCategory.IEM, targetLabel = "Harman Smooth",
            notes = "Lembutkan energi 3–5 kHz yang terang agar nyaman sesi panjang.",
            bands = listOf(
                HeadphonePeqBand(95f, 1.5f, 0.7f, RustFilterType.LOW_SHELF),
                HeadphonePeqBand(250f, -1.0f, 1.1f),
                HeadphonePeqBand(3100f, -2.2f, 1.8f),
                HeadphonePeqBand(5200f, -2.4f, 2.4f),
                HeadphonePeqBand(11500f, -1.2f, 0.9f, RustFilterType.HIGH_SHELF)
            )
        ),
        HeadphoneAutoEqProfile(
            id = "simgot_ea500lm", brand = "Simgot", model = "EA500 LM",
            category = HeadphoneEqCategory.IEM, targetLabel = "Harman Smooth",
            notes = "Seimbangkan upper-mid tajam tanpa menghilangkan dinamika bass.",
            bands = listOf(
                HeadphonePeqBand(180f, -1.4f, 1.0f),
                HeadphonePeqBand(1200f, 0.8f, 1.2f),
                HeadphonePeqBand(3300f, -2.0f, 1.7f),
                HeadphonePeqBand(6400f, -2.6f, 2.6f),
                HeadphonePeqBand(12000f, -1.0f, 0.9f, RustFilterType.HIGH_SHELF)
            )
        ),
        HeadphoneAutoEqProfile(
            id = "letshuoer_s12pro", brand = "Letshuoer", model = "S12 Pro (Planar)",
            category = HeadphoneEqCategory.IEM, targetLabel = "Harman Planar",
            notes = "Jinakkan treble planar 7–8 kHz & rapikan mid-bass.",
            bands = listOf(
                HeadphonePeqBand(180f, -2.0f, 0.9f),
                HeadphonePeqBand(1100f, 1.2f, 1.1f),
                HeadphonePeqBand(3200f, -1.2f, 1.8f),
                HeadphonePeqBand(7400f, -3.8f, 2.6f),
                HeadphonePeqBand(12500f, -1.6f, 0.9f, RustFilterType.HIGH_SHELF)
            )
        ),
        HeadphoneAutoEqProfile(
            id = "tinhifi_t2", brand = "TinHiFi", model = "T2",
            category = HeadphoneEqCategory.IEM, targetLabel = "Harman IE 2019",
            notes = "Angkat sub-bass yang roll-off & haluskan upper-mid.",
            bands = listOf(
                HeadphonePeqBand(105f, 4.8f, 0.7f, RustFilterType.LOW_SHELF),
                HeadphonePeqBand(300f, -1.2f, 1.1f),
                HeadphonePeqBand(2400f, -2.0f, 1.6f),
                HeadphonePeqBand(5000f, -2.6f, 2.2f),
                HeadphonePeqBand(11000f, -1.4f, 0.9f, RustFilterType.HIGH_SHELF)
            )
        ),
        HeadphoneAutoEqProfile(
            id = "shure_se215", brand = "Shure", model = "SE215",
            category = HeadphoneEqCategory.IEM, targetLabel = "Harman IE 2019",
            notes = "Buka kejernihan vokal atas & treble yang gelap pada SE215.",
            bands = listOf(
                HeadphonePeqBand(160f, -3.5f, 0.8f),
                HeadphonePeqBand(1200f, -1.2f, 1.3f),
                HeadphonePeqBand(3200f, 3.6f, 1.5f),
                HeadphonePeqBand(6500f, 2.4f, 1.8f),
                HeadphonePeqBand(11000f, 4.0f, 0.7f, RustFilterType.HIGH_SHELF)
            )
        ),

        // --- Over-Ear Headphones (10) ---
        HeadphoneAutoEqProfile(
            id = "senn_hd600", brand = "Sennheiser", model = "HD 600",
            category = HeadphoneEqCategory.OVER_EAR, targetLabel = "Oratory1990 Harman",
            notes = "Kompensasi roll-off sub-bass open-back & lembutkan 3.3 kHz.",
            bands = listOf(
                HeadphonePeqBand(95f, 5.2f, 0.7f, RustFilterType.LOW_SHELF),
                HeadphonePeqBand(210f, -1.8f, 1.0f),
                HeadphonePeqBand(3300f, -2.2f, 2.0f),
                HeadphonePeqBand(5600f, 1.4f, 2.2f),
                HeadphonePeqBand(11000f, 1.8f, 0.8f, RustFilterType.HIGH_SHELF)
            )
        ),
        HeadphoneAutoEqProfile(
            id = "senn_hd650", brand = "Sennheiser", model = "HD 650 / HD 6XX",
            category = HeadphoneEqCategory.OVER_EAR, targetLabel = "Oratory1990 Harman",
            notes = "Angkat sub-bass, bersihkan mid-bass, & buka 'veil' treble atas.",
            bands = listOf(
                HeadphonePeqBand(95f, 5.0f, 0.7f, RustFilterType.LOW_SHELF),
                HeadphonePeqBand(220f, -2.6f, 0.9f),
                HeadphonePeqBand(3100f, -1.2f, 1.8f),
                HeadphonePeqBand(6200f, 2.2f, 2.0f),
                HeadphonePeqBand(11500f, 2.6f, 0.7f, RustFilterType.HIGH_SHELF)
            )
        ),
        HeadphoneAutoEqProfile(
            id = "senn_hd560s", brand = "Sennheiser", model = "HD 560S",
            category = HeadphoneEqCategory.OVER_EAR, targetLabel = "Harman OE 2018",
            notes = "Isi sub-bass & redam sedikit puncak analitis 4.5 kHz.",
            bands = listOf(
                HeadphonePeqBand(90f, 3.8f, 0.7f, RustFilterType.LOW_SHELF),
                HeadphonePeqBand(190f, -1.0f, 1.1f),
                HeadphonePeqBand(1500f, 1.0f, 1.3f),
                HeadphonePeqBand(4500f, -2.8f, 2.4f),
                HeadphonePeqBand(8500f, -1.2f, 2.2f)
            )
        ),
        HeadphoneAutoEqProfile(
            id = "ath_m50x", brand = "Audio-Technica", model = "ATH-M50x",
            category = HeadphoneEqCategory.OVER_EAR, targetLabel = "Harman OE 2018",
            notes = "Kontrol dentuman 140 Hz & buka mid bawah yang cekung.",
            bands = listOf(
                HeadphonePeqBand(145f, -3.4f, 0.9f),
                HeadphonePeqBand(380f, 2.4f, 1.2f),
                HeadphonePeqBand(2100f, -1.8f, 1.8f),
                HeadphonePeqBand(4600f, -2.4f, 2.5f),
                HeadphonePeqBand(9500f, -2.2f, 2.4f)
            )
        ),
        HeadphoneAutoEqProfile(
            id = "beyer_dt770", brand = "Beyerdynamic", model = "DT 770 Pro (80Ω)",
            category = HeadphoneEqCategory.OVER_EAR, targetLabel = "Harman OE 2018",
            notes = "Isi cekungan 220 Hz & jinakkan puncak treble tajam 8.5 kHz.",
            bands = listOf(
                HeadphonePeqBand(75f, 1.8f, 0.7f, RustFilterType.LOW_SHELF),
                HeadphonePeqBand(220f, 3.0f, 1.4f),
                HeadphonePeqBand(3800f, 2.2f, 1.8f),
                HeadphonePeqBand(6000f, -2.8f, 2.6f),
                HeadphonePeqBand(8600f, -5.2f, 3.0f)
            )
        ),
        HeadphoneAutoEqProfile(
            id = "beyer_dt990", brand = "Beyerdynamic", model = "DT 990 Pro",
            category = HeadphoneEqCategory.OVER_EAR, targetLabel = "Harman OE 2018",
            notes = "Rapikan mid-bass & redam puncak sibilance khas 8.4 kHz.",
            bands = listOf(
                HeadphonePeqBand(60f, 3.2f, 0.7f, RustFilterType.LOW_SHELF),
                HeadphonePeqBand(180f, -3.0f, 0.9f),
                HeadphonePeqBand(2200f, 1.8f, 1.5f),
                HeadphonePeqBand(6200f, -3.4f, 2.5f),
                HeadphonePeqBand(8400f, -6.2f, 2.8f)
            )
        ),
        HeadphoneAutoEqProfile(
            id = "philips_shp9500", brand = "Philips", model = "SHP9500",
            category = HeadphoneEqCategory.OVER_EAR, targetLabel = "Harman OE 2018",
            notes = "Angkat sub-bass open-back & haluskan butiran 5.8 kHz.",
            bands = listOf(
                HeadphonePeqBand(105f, 5.5f, 0.7f, RustFilterType.LOW_SHELF),
                HeadphonePeqBand(260f, -1.2f, 1.0f),
                HeadphonePeqBand(1800f, 1.2f, 1.4f),
                HeadphonePeqBand(5800f, -3.6f, 2.4f),
                HeadphonePeqBand(9200f, -2.4f, 2.5f)
            )
        ),
        HeadphoneAutoEqProfile(
            id = "hifiman_sundara", brand = "HiFiMAN", model = "Sundara (2020)",
            category = HeadphoneEqCategory.OVER_EAR, targetLabel = "Oratory1990 Harman",
            notes = "Tambah sub-bass planar & isi sedikit cekungan 2 kHz.",
            bands = listOf(
                HeadphonePeqBand(100f, 4.8f, 0.7f, RustFilterType.LOW_SHELF),
                HeadphonePeqBand(240f, -1.0f, 1.1f),
                HeadphonePeqBand(2050f, 2.6f, 1.8f),
                HeadphonePeqBand(5800f, -2.0f, 2.6f),
                HeadphonePeqBand(9000f, -2.2f, 2.5f)
            )
        ),
        HeadphoneAutoEqProfile(
            id = "akg_k371", brand = "AKG", model = "K371",
            category = HeadphoneEqCategory.OVER_EAR, targetLabel = "Harman OE 2018",
            notes = "Koreksi mikro: rapikan 130 Hz & isi sedikit kehadiran 4 kHz.",
            bands = listOf(
                HeadphonePeqBand(130f, -1.4f, 1.2f),
                HeadphonePeqBand(550f, 0.8f, 1.2f),
                HeadphonePeqBand(2400f, -1.2f, 1.8f),
                HeadphonePeqBand(4200f, 2.2f, 2.0f),
                HeadphonePeqBand(10500f, 1.4f, 0.9f, RustFilterType.HIGH_SHELF)
            )
        ),
        HeadphoneAutoEqProfile(
            id = "koss_portapro", brand = "Koss", model = "Porta Pro",
            category = HeadphoneEqCategory.OVER_EAR, targetLabel = "Harman OE 2018",
            notes = "Kurangi ketebalan mid-bass & buka detail vokal/treble.",
            bands = listOf(
                HeadphonePeqBand(55f, 3.0f, 0.7f, RustFilterType.LOW_SHELF),
                HeadphonePeqBand(165f, -4.6f, 0.8f),
                HeadphonePeqBand(2800f, 2.6f, 1.5f),
                HeadphonePeqBand(5800f, 2.2f, 2.0f),
                HeadphonePeqBand(11000f, 3.2f, 0.8f, RustFilterType.HIGH_SHELF)
            )
        ),

        // --- TWS / Bluetooth (6) ---
        HeadphoneAutoEqProfile(
            id = "sony_wh1000xm4", brand = "Sony", model = "WH-1000XM4",
            category = HeadphoneEqCategory.TWS_BT, targetLabel = "Harman OE 2018",
            notes = "Hilangkan mid-bass boomy & kembalikan kejernihan vokal/simbal.",
            bands = listOf(
                HeadphonePeqBand(145f, -5.2f, 0.7f),
                HeadphonePeqBand(520f, 1.8f, 1.2f),
                HeadphonePeqBand(2600f, 3.2f, 1.5f),
                HeadphonePeqBand(5200f, 2.4f, 2.0f),
                HeadphonePeqBand(11000f, 3.0f, 0.8f, RustFilterType.HIGH_SHELF)
            )
        ),
        HeadphoneAutoEqProfile(
            id = "sony_wh1000xm5", brand = "Sony", model = "WH-1000XM5",
            category = HeadphoneEqCategory.TWS_BT, targetLabel = "Harman OE 2018",
            notes = "Rapikan mid-bass tebal & buka upper-mid 2.5–6 kHz.",
            bands = listOf(
                HeadphonePeqBand(155f, -4.2f, 0.8f),
                HeadphonePeqBand(450f, 1.4f, 1.2f),
                HeadphonePeqBand(2800f, 3.0f, 1.6f),
                HeadphonePeqBand(6200f, 1.8f, 2.0f),
                HeadphonePeqBand(11500f, 2.4f, 0.8f, RustFilterType.HIGH_SHELF)
            )
        ),
        HeadphoneAutoEqProfile(
            id = "sony_wf1000xm5", brand = "Sony", model = "WF-1000XM5",
            category = HeadphoneEqCategory.TWS_BT, targetLabel = "Harman IE 2019",
            notes = "Kurangi kehangatan berlebih & angkat detail treble atas.",
            bands = listOf(
                HeadphonePeqBand(180f, -2.8f, 0.9f),
                HeadphonePeqBand(1200f, 1.0f, 1.2f),
                HeadphonePeqBand(3200f, 2.4f, 1.7f),
                HeadphonePeqBand(6400f, 1.6f, 2.0f),
                HeadphonePeqBand(12000f, 2.6f, 0.8f, RustFilterType.HIGH_SHELF)
            )
        ),
        HeadphoneAutoEqProfile(
            id = "apple_airpods_pro2", brand = "Apple", model = "AirPods Pro 2",
            category = HeadphoneEqCategory.TWS_BT, targetLabel = "Harman IE 2019",
            notes = "Tweak ringan: kencangkan mid-bass & tambah udara treble.",
            bands = listOf(
                HeadphonePeqBand(70f, 1.0f, 0.7f, RustFilterType.LOW_SHELF),
                HeadphonePeqBand(210f, -1.5f, 1.1f),
                HeadphonePeqBand(2600f, 1.4f, 1.6f),
                HeadphonePeqBand(5800f, -1.2f, 2.4f),
                HeadphonePeqBand(12000f, 2.0f, 0.8f, RustFilterType.HIGH_SHELF)
            )
        ),
        HeadphoneAutoEqProfile(
            id = "samsung_buds2pro", brand = "Samsung", model = "Galaxy Buds2 Pro",
            category = HeadphoneEqCategory.TWS_BT, targetLabel = "Harman Smooth",
            notes = "Lembutkan sedikit puncak 4–7 kHz agar lebih natural.",
            bands = listOf(
                HeadphonePeqBand(95f, 1.0f, 0.7f, RustFilterType.LOW_SHELF),
                HeadphonePeqBand(260f, -1.0f, 1.2f),
                HeadphonePeqBand(4200f, -1.8f, 2.0f),
                HeadphonePeqBand(6800f, -2.4f, 2.5f),
                HeadphonePeqBand(12500f, -1.0f, 0.9f, RustFilterType.HIGH_SHELF)
            )
        ),
        HeadphoneAutoEqProfile(
            id = "soundcore_q30", brand = "Anker Soundcore", model = "Life Q30",
            category = HeadphoneEqCategory.TWS_BT, targetLabel = "Harman OE 2018",
            notes = "Pangkas bloat bass 120 Hz & angkat kejernihan vokal.",
            bands = listOf(
                HeadphonePeqBand(125f, -6.0f, 0.7f),
                HeadphonePeqBand(480f, 2.0f, 1.1f),
                HeadphonePeqBand(2400f, 3.2f, 1.5f),
                HeadphonePeqBand(5500f, 1.8f, 2.0f),
                HeadphonePeqBand(11000f, 2.2f, 0.8f, RustFilterType.HIGH_SHELF)
            )
        )
    )

    fun search(query: String, category: HeadphoneEqCategory? = null): List<HeadphoneAutoEqProfile> {
        val q = query.trim().lowercase(Locale.US)
        return profiles.filter { profile ->
            val catOk = category == null || profile.category == category
            val textOk = q.isEmpty() ||
                profile.displayName.lowercase(Locale.US).contains(q) ||
                profile.targetLabel.lowercase(Locale.US).contains(q) ||
                profile.notes.lowercase(Locale.US).contains(q)
            catOk && textOk
        }
    }
}

@Composable
fun AutoEqCatalogDialog(
    onSelectProfile: (HeadphoneAutoEqProfile) -> Unit,
    onDismiss: () -> Unit
) {
    var query by remember { mutableStateOf("") }
    var selectedCategory by remember { mutableStateOf<HeadphoneEqCategory?>(null) }
    val filtered = remember(query, selectedCategory) {
        AutoEqCatalog.search(query, selectedCategory)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = ShyntaxPanel,
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    "AUTOEQ OFFLINE",
                    color = ShyntaxIce,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 2.sp
                )
                Text(
                    "Katalog Headphone & IEM",
                    color = ShyntaxText,
                    fontSize = 19.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    "${AutoEqCatalog.profiles.size} profil 5-band PEQ terukur siap pakai 1 ketuk",
                    color = ShyntaxMuted,
                    fontSize = 12.sp
                )
            }
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().heightIn(max = 460.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = { Text("Cari IEM / Headphone (mis. Chu, HD600, XM5)...", fontSize = 12.sp) },
                    leadingIcon = { Icon(Icons.Default.Search, contentDescription = null, tint = ShyntaxIce) },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = ShyntaxIce,
                        unfocusedBorderColor = ShyntaxBorder,
                        focusedTextColor = ShyntaxText,
                        unfocusedTextColor = ShyntaxText,
                        cursorColor = ShyntaxIce
                    ),
                    modifier = Modifier.fillMaxWidth()
                )
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    val allCats: List<Pair<HeadphoneEqCategory?, String>> =
                        listOf(null to "Semua") + HeadphoneEqCategory.entries.map { it to it.label }
                    allCats.forEach { (cat, label) ->
                        val isSel = selectedCategory == cat
                        Surface(
                            color = if (isSel) ShyntaxIce.copy(alpha = 0.18f) else ShyntaxPanelRaised,
                            shape = RoundedCornerShape(9.dp),
                            border = BorderStroke(
                                1.dp,
                                if (isSel) ShyntaxIce.copy(alpha = 0.7f) else ShyntaxBorder
                            ),
                            modifier = Modifier.clickable {
                                selectedCategory = if (cat != null && selectedCategory == cat) null else cat
                            }
                        ) {
                            Text(
                                text = label,
                                color = if (isSel) ShyntaxIce else ShyntaxText,
                                fontSize = 10.5.sp,
                                fontWeight = if (isSel) FontWeight.Bold else FontWeight.Medium,
                                maxLines = 1,
                                softWrap = false,
                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp)
                            )
                        }
                    }
                }
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    items(filtered, key = { it.id }) { profile ->
                        Surface(
                            color = ShyntaxPanelRaised,
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, ShyntaxBorder),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onSelectProfile(profile) }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Headphones,
                                    contentDescription = null,
                                    tint = ShyntaxIce
                                )
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        text = profile.displayName,
                                        color = ShyntaxText,
                                        fontSize = 13.5.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = "${profile.category.label} • ${profile.targetLabel}",
                                        color = ShyntaxIce,
                                        fontSize = 11.sp
                                    )
                                    Text(
                                        text = profile.notes,
                                        color = ShyntaxMuted,
                                        fontSize = 11.sp,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Tutup", color = ShyntaxIce) }
        }
    )
}
