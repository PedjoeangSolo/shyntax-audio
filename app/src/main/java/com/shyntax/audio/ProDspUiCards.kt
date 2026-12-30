package com.shyntax.audio

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt

private const val PRO_FREQ_MIN = 10f
private const val PRO_FREQ_MAX = 20_000f

private fun proFreqToFrac(freqHz: Float): Float {
    val safe = freqHz.coerceIn(PRO_FREQ_MIN, PRO_FREQ_MAX).toDouble()
    return ((ln(safe) - ln(PRO_FREQ_MIN.toDouble())) / ln((PRO_FREQ_MAX / PRO_FREQ_MIN).toDouble()))
        .toFloat()
        .coerceIn(0f, 1f)
}

private fun proFracToFreq(frac: Float): Float {
    val f = exp(ln(PRO_FREQ_MIN.toDouble()) + frac.coerceIn(0f, 1f) * ln((PRO_FREQ_MAX / PRO_FREQ_MIN).toDouble()))
    return f.toFloat().coerceIn(PRO_FREQ_MIN, PRO_FREQ_MAX)
}

private fun formatProFreqShort(hz: Float): String =
    if (hz >= 1000f) String.format(Locale.US, "%.1fk", hz / 1000f) else "${hz.roundToInt()}"

private fun formatProFreqFull(hz: Float): String =
    if (hz >= 1000f) String.format(Locale.US, "%.2f kHz", hz / 1000f) else "${hz.roundToInt()} Hz"

private fun formatProDb(db: Float): String = String.format(Locale.US, "%+.1f", db)

internal fun proFilterShortLabel(type: RustFilterType): String = when (type) {
    RustFilterType.PEAKING -> "PK"
    RustFilterType.LOW_SHELF -> "LSC"
    RustFilterType.HIGH_SHELF -> "HSC"
    RustFilterType.LOW_PASS -> "LPF"
    RustFilterType.HIGH_PASS -> "HPF"
    RustFilterType.BAND_PASS -> "BPF"
    RustFilterType.NOTCH -> "NOTCH"
    RustFilterType.ALL_PASS -> "APF"
    RustFilterType.BYPASS -> "OFF"
}

internal fun proFilterFullLabel(type: RustFilterType): String = when (type) {
    RustFilterType.PEAKING -> "PEAKING (BELL)"
    RustFilterType.LOW_SHELF -> "LOW SHELF"
    RustFilterType.HIGH_SHELF -> "HIGH SHELF"
    RustFilterType.LOW_PASS -> "LOW PASS (LPF)"
    RustFilterType.HIGH_PASS -> "HIGH PASS (HPF)"
    RustFilterType.BAND_PASS -> "BAND PASS (BPF)"
    RustFilterType.NOTCH -> "NOTCH (REJECT)"
    RustFilterType.ALL_PASS -> "ALL PASS (PHASE)"
    RustFilterType.BYPASS -> "BYPASS (OFF)"
}

/**
 * Mode selector strip at the top of the Parametric EQ tab:
 * switches between legacy 5-band PEQ and Pro 10-band cascaded PEQ (12–48 dB/oct, 9 topologies).
 */
@Composable
internal fun ProParametricModeBar(
    proEnabled: Boolean,
    onTogglePro: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(shyntaxGlassCardBrush())
            .border(1.dp, shyntaxGlassBorderBrush(), RoundedCornerShape(12.dp))
            .padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        listOf(false to "5 Band (Standar)", true to "Pro 10 Band (48 dB/oct)").forEach { (isPro, label) ->
            val selected = proEnabled == isPro
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(9.dp))
                    .background(if (selected) shyntaxIceGlowBrush() else shyntaxGlassCardBrush())
                    .clickable { onTogglePro(isPro) }
                    .padding(vertical = 7.dp, horizontal = 6.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = label,
                    color = if (selected) ShyntaxOnIce else ShyntaxText,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    softWrap = false
                )
            }
        }
    }
}

/**
 * Full 10-band Pro Parametric EQ studio editor:
 * 9 filter topologies (PK/LSC/HSC/LPF/HPF/BPF/NOTCH/APF/OFF),
 * cascade slopes 12/24/36/48 dB/oct, logarithmic 10 Hz – 20 kHz, Q 0.1–18.0, Gain -18..+18 dB.
 */
@Composable
internal fun ProParametric10BandEditor(
    proSettings: ProDspSettings,
    onUpdateProSettings: (ProDspSettings) -> Unit,
    onRequestNumericEdit: (NumericEditRequest) -> Unit
) {
    val bands = proSettings.parametricBands
    var selectedBand by remember { mutableIntStateOf(0) }
    val safeBand = selectedBand.coerceIn(0, ProDspSettings.PRO_PARAMETRIC_BAND_COUNT - 1)
    val active = bands[safeBand]

    fun updateBand(index: Int, transform: (ProParametricBandConfig) -> ProParametricBandConfig) {
        val nextList = bands.toMutableList()
        nextList[index] = transform(nextList[index]).normalized(ProDspSettings.DEFAULT_PRO_PEQ_FREQS_HZ[index])
        onUpdateProSettings(proSettings.copy(proPeqEnabled = true, parametricBands = nextList))
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        // Horizontal 10-band strip
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            bands.forEachIndexed { idx, band ->
                val isSel = idx == safeBand
                val activeMark = band.filterType != RustFilterType.BYPASS &&
                    (!band.filterType.isUnityAtZeroDb || abs(band.gainDb) >= 0.05f)
                Box(
                    modifier = Modifier
                        .widthIn(min = 66.dp)
                        .clip(RoundedCornerShape(13.dp))
                        .background(shyntaxGlassCardBrush(highlighted = isSel))
                        .border(
                            1.dp,
                            shyntaxGlassBorderBrush(highlighted = isSel || activeMark),
                            RoundedCornerShape(13.dp)
                        )
                        .clickable { selectedBand = idx }
                        .padding(vertical = 8.dp, horizontal = 8.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        Text(
                            text = "B${idx + 1} • ${proFilterShortLabel(band.filterType)}",
                            color = if (isSel) ShyntaxIce else ShyntaxMuted,
                            fontSize = 9.5.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            softWrap = false
                        )
                        Text(
                            text = formatProFreqShort(band.frequencyHz),
                            color = ShyntaxText,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            softWrap = false
                        )
                        Text(
                            text = if (band.filterType.isUnityAtZeroDb) {
                                "${formatProDb(band.gainDb)} dB"
                            } else {
                                "${band.slopeDbPerOct} dB/o"
                            },
                            color = if (activeMark) ShyntaxIce else ShyntaxMuted,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
            }
        }

        // Focused band editor card
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(18.dp))
                .background(shyntaxGlassCardBrush())
                .border(1.dp, shyntaxGlassBorderBrush(), RoundedCornerShape(18.dp))
                .padding(14.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 6.dp)) {
                        Text(
                            text = "PRO BAND ${safeBand + 1}/10 • ${proFilterFullLabel(active.filterType)}",
                            color = ShyntaxIce,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 1.1.sp,
                            maxLines = 1
                        )
                        Text(
                            text = "${formatProFreqFull(active.frequencyHz)} • ${active.slopeDbPerOct} dB/oct • Q ${String.format(Locale.US, "%.2f", active.q)}",
                            color = ShyntaxText,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = "Reset",
                            color = ShyntaxIce,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(ShyntaxPanelRaised)
                                .clickable {
                                    updateBand(safeBand) {
                                        ProParametricBandConfig(
                                            frequencyHz = ProDspSettings.DEFAULT_PRO_PEQ_FREQS_HZ[safeBand]
                                        )
                                    }
                                }
                                .padding(horizontal = 8.dp, vertical = 5.dp)
                        )
                        Text(
                            text = "Flat Semua",
                            color = ShyntaxMuted,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(ShyntaxPanelRaised)
                                .clickable {
                                    onUpdateProSettings(
                                        proSettings.copy(parametricBands = ProDspSettings.DEFAULT_PRO_PEQ_BANDS)
                                    )
                                }
                                .padding(horizontal = 8.dp, vertical = 5.dp)
                        )
                    }
                }

                // All 9 Filter Topologies
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        "TIPE FILTER (9 TOPOLOGI)",
                        color = ShyntaxMuted,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 1.sp
                    )
                    val allTypes = listOf(
                        RustFilterType.PEAKING,
                        RustFilterType.LOW_SHELF,
                        RustFilterType.HIGH_SHELF,
                        RustFilterType.LOW_PASS,
                        RustFilterType.HIGH_PASS,
                        RustFilterType.BAND_PASS,
                        RustFilterType.NOTCH,
                        RustFilterType.ALL_PASS,
                        RustFilterType.BYPASS
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        allTypes.forEach { ft ->
                            val isSel = active.filterType == ft
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(9.dp))
                                    .background(if (isSel) shyntaxIceGlowBrush() else shyntaxGlassCardBrush())
                                    .border(1.dp, shyntaxGlassBorderBrush(highlighted = isSel), RoundedCornerShape(9.dp))
                                    .clickable { updateBand(safeBand) { it.copy(filterType = ft) } }
                                    .padding(horizontal = 10.dp, vertical = 6.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = proFilterShortLabel(ft),
                                    color = if (isSel) ShyntaxOnIce else ShyntaxText,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }
                    }
                }

                // Cascade Slope Selector (12 / 24 / 36 / 48 dB/oct)
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        "SLOPE / KEMIRINGAN FILTER",
                        color = ShyntaxMuted,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 1.sp
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        listOf(1 to "12 dB/oct", 2 to "24 dB/oct", 3 to "36 dB/oct", 4 to "48 dB/oct").forEach { (ord, lbl) ->
                            val isSel = active.slopeOrder == ord
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(9.dp))
                                    .background(if (isSel) shyntaxIceGlowBrush() else shyntaxGlassCardBrush())
                                    .border(1.dp, shyntaxGlassBorderBrush(highlighted = isSel), RoundedCornerShape(9.dp))
                                    .clickable { updateBand(safeBand) { it.copy(slopeOrder = ord) } }
                                    .padding(vertical = 6.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = lbl,
                                    color = if (isSel) ShyntaxOnIce else ShyntaxText,
                                    fontSize = 10.5.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }
                    }
                }

                // Logarithmic Frequency (10 Hz - 20 kHz)
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("FREKUENSI (10 Hz – 20 kHz)", color = ShyntaxMuted, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            StepIconButton(Icons.Default.Remove, "Turunkan frekuensi") {
                                updateBand(safeBand) { it.copy(frequencyHz = (it.frequencyHz * 0.94f).coerceIn(PRO_FREQ_MIN, PRO_FREQ_MAX)) }
                            }
                            Text(
                                text = formatProFreqFull(active.frequencyHz),
                                color = ShyntaxIce,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                textAlign = TextAlign.Center,
                                modifier = Modifier
                                    .widthIn(min = 74.dp)
                                    .clip(RoundedCornerShape(7.dp))
                                    .background(ShyntaxPanelRaised)
                                    .border(1.dp, ShyntaxBorder, RoundedCornerShape(7.dp))
                                    .clickable {
                                        onRequestNumericEdit(
                                            NumericEditRequest(
                                                title = "Frekuensi Pro Band ${safeBand + 1}",
                                                subtitle = "Ketik frekuensi 10 s/d 20000 Hz",
                                                unit = "Hz",
                                                initialValue = active.frequencyHz,
                                                minValue = PRO_FREQ_MIN,
                                                maxValue = PRO_FREQ_MAX,
                                                quickDeltas = listOf(-100f, -10f, 10f, 100f),
                                                resetValue = ProDspSettings.DEFAULT_PRO_PEQ_FREQS_HZ[safeBand],
                                                formatPattern = "%.0f",
                                                onApply = { v -> updateBand(safeBand) { it.copy(frequencyHz = v) } }
                                            )
                                        )
                                    }
                                    .padding(horizontal = 6.dp, vertical = 3.dp)
                            )
                            StepIconButton(Icons.Default.Add, "Naikkan frekuensi") {
                                updateBand(safeBand) { it.copy(frequencyHz = (it.frequencyHz * 1.06f).coerceIn(PRO_FREQ_MIN, PRO_FREQ_MAX)) }
                            }
                        }
                    }
                    ShyntaxAudioSlider(
                        value = proFreqToFrac(active.frequencyHz),
                        onValueChange = { frac -> updateBand(safeBand) { it.copy(frequencyHz = proFracToFreq(frac)) } },
                        valueRange = 0f..1f
                    )
                }

                // Gain (-18..+18 dB) for Peaking / Shelving filters
                if (active.filterType.isUnityAtZeroDb && active.filterType != RustFilterType.BYPASS) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("GAIN (-18 .. +18 dB)", color = ShyntaxMuted, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                StepIconButton(Icons.Default.Remove, "Turunkan gain") {
                                    updateBand(safeBand) { it.copy(gainDb = ((it.gainDb - 0.5f) * 2f).roundToInt() / 2f) }
                                }
                                Text(
                                    text = "${formatProDb(active.gainDb)} dB",
                                    color = ShyntaxIce,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold,
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier
                                        .widthIn(min = 66.dp)
                                        .clip(RoundedCornerShape(7.dp))
                                        .background(ShyntaxPanelRaised)
                                        .border(1.dp, ShyntaxBorder, RoundedCornerShape(7.dp))
                                        .clickable {
                                            onRequestNumericEdit(
                                                NumericEditRequest(
                                                    title = "Gain Pro Band ${safeBand + 1}",
                                                    subtitle = "Ketik gain -18.0 s/d +18.0 dB",
                                                    unit = "dB",
                                                    initialValue = active.gainDb,
                                                    minValue = -18f,
                                                    maxValue = 18f,
                                                    quickDeltas = listOf(-3f, -0.5f, 0.5f, 3f),
                                                    resetValue = 0f,
                                                    onApply = { v -> updateBand(safeBand) { it.copy(gainDb = v) } }
                                                )
                                            )
                                        }
                                        .padding(horizontal = 6.dp, vertical = 3.dp)
                                )
                                StepIconButton(Icons.Default.Add, "Naikkan gain") {
                                    updateBand(safeBand) { it.copy(gainDb = ((it.gainDb + 0.5f) * 2f).roundToInt() / 2f) }
                                }
                            }
                        }
                        ShyntaxAudioSlider(
                            value = active.gainDb,
                            onValueChange = { v ->
                                val snapped = (v * 2f).roundToInt() / 2f
                                updateBand(safeBand) { it.copy(gainDb = snapped) }
                            },
                            valueRange = -18f..18f,
                            centerOrigin = true
                        )
                    }
                } else {
                    Text(
                        text = when (active.filterType) {
                            RustFilterType.ALL_PASS -> "All-Pass memutar fasa di frekuensi tengah tanpa mengubah magnitudo (0 dB datar)."
                            RustFilterType.BYPASS -> "Band ini sedang nonaktif (Bypass)."
                            else -> "Filter ${proFilterShortLabel(active.filterType)} mengatur cut/pass lewat Frekuensi, Slope, dan Q."
                        },
                        color = ShyntaxMuted,
                        fontSize = 11.5.sp
                    )
                }

                // Q Factor (0.1 .. 18.0)
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Q FACTOR (0.1 – 18.0)", color = ShyntaxMuted, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            StepIconButton(Icons.Default.Remove, "Turunkan Q") {
                                updateBand(safeBand) { it.copy(q = (it.q - 0.1f).coerceIn(0.1f, 18f)) }
                            }
                            Text(
                                text = String.format(Locale.US, "Q %.2f", active.q),
                                color = ShyntaxIce,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                textAlign = TextAlign.Center,
                                modifier = Modifier
                                    .widthIn(min = 64.dp)
                                    .clip(RoundedCornerShape(7.dp))
                                    .background(ShyntaxPanelRaised)
                                    .border(1.dp, ShyntaxBorder, RoundedCornerShape(7.dp))
                                    .clickable {
                                        onRequestNumericEdit(
                                            NumericEditRequest(
                                                title = "Q Pro Band ${safeBand + 1}",
                                                subtitle = "Ketik lebar pita Q (0.10 s/d 18.0)",
                                                unit = "Q",
                                                initialValue = active.q,
                                                minValue = 0.1f,
                                                maxValue = 18f,
                                                quickDeltas = listOf(-1f, -0.2f, 0.2f, 1f),
                                                resetValue = 1.0f,
                                                formatPattern = "%.2f",
                                                onApply = { v -> updateBand(safeBand) { it.copy(q = v) } }
                                            )
                                        )
                                    }
                                    .padding(horizontal = 6.dp, vertical = 3.dp)
                            )
                            StepIconButton(Icons.Default.Add, "Naikkan Q") {
                                updateBand(safeBand) { it.copy(q = (it.q + 0.1f).coerceIn(0.1f, 18f)) }
                            }
                        }
                    }
                    ShyntaxAudioSlider(
                        value = active.q,
                        onValueChange = { v -> updateBand(safeBand) { it.copy(q = (v * 10f).roundToInt() / 10f) } },
                        valueRange = 0.1f..18f
                    )
                }
            }
        }
    }
}

/**
 * 3-Band Linkwitz-Riley 24 dB/oct Multiband Compressor card for the DSP tab.
 */
@Composable
internal fun MultibandCompressorCard(
    proSettings: ProDspSettings,
    onUpdateProSettings: (ProDspSettings) -> Unit
) {
    val mb = proSettings.multiband
    var activeBandTab by remember { mutableIntStateOf(0) }
    val band = mb.bandAt(activeBandTab)

    fun updateMb(transform: (MultibandConfig) -> MultibandConfig) {
        onUpdateProSettings(proSettings.copy(multiband = transform(mb).normalized()))
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(shyntaxGlassCardBrush(highlighted = mb.enabled))
            .border(1.dp, shyntaxGlassBorderBrush(highlighted = mb.enabled), RoundedCornerShape(18.dp))
            .padding(14.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                    Text(
                        "KOMPRESOR MULTIBAND (3-BAND LR4)",
                        color = ShyntaxIce,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 1.2.sp
                    )
                    Text(
                        "Bass, Mid, dan Treble dikompres terpisah agar bass kencang tidak menekan vokal.",
                        color = ShyntaxMuted,
                        fontSize = 11.5.sp
                    )
                }
                Switch(
                    checked = mb.enabled,
                    onCheckedChange = { enabled -> updateMb { it.copy(enabled = enabled) } },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = Color.White,
                        checkedTrackColor = ShyntaxIce,
                        uncheckedThumbColor = ShyntaxMuted,
                        uncheckedTrackColor = ShyntaxPanelRaised,
                        uncheckedBorderColor = ShyntaxBorder
                    )
                )
            }

            if (mb.enabled) {
                // Quick presets
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    MultibandPreset.entries.forEach { preset ->
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(9.dp))
                                .background(ShyntaxIce.copy(alpha = 0.14f))
                                .border(1.dp, ShyntaxIce.copy(alpha = 0.4f), RoundedCornerShape(9.dp))
                                .clickable { onUpdateProSettings(proSettings.copy(multiband = preset.config)) }
                                .padding(horizontal = 10.dp, vertical = 5.dp)
                        ) {
                            Text(
                                text = preset.label,
                                color = ShyntaxIce,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                }

                // Crossover readout
                Text(
                    text = "Crossover 24 dB/oct: Bass < ${mb.lowXoverHz.roundToInt()} Hz • Mid • Treble > ${String.format(Locale.US, "%.1f kHz", mb.highXoverHz / 1000f)}",
                    color = ShyntaxMuted,
                    fontSize = 11.sp
                )

                // Band selector tabs: Bass / Mid / Treble
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf(0 to "Bass", 1 to "Mid (Vokal)", 2 to "Treble").forEach { (idx, label) ->
                        val isSel = activeBandTab == idx
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (isSel) shyntaxIceGlowBrush() else shyntaxGlassCardBrush())
                                .border(1.dp, shyntaxGlassBorderBrush(highlighted = isSel), RoundedCornerShape(10.dp))
                                .clickable { activeBandTab = idx }
                                .padding(vertical = 7.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = label,
                                color = if (isSel) ShyntaxOnIce else ShyntaxText,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                }

                // Per-band sliders
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("THRESHOLD", color = ShyntaxText, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                    Text(String.format(Locale.US, "%.1f dB", band.thresholdDb), color = ShyntaxIce, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                }
                ShyntaxAudioSlider(
                    value = band.thresholdDb,
                    onValueChange = { v -> updateMb { it.withBandAt(activeBandTab, band.copy(thresholdDb = v.roundToInt().toFloat())) } },
                    valueRange = -36f..0f
                )

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("RATIO", color = ShyntaxText, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                    Text(String.format(Locale.US, "%.1f : 1", band.ratio), color = ShyntaxIce, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                }
                ShyntaxAudioSlider(
                    value = band.ratio,
                    onValueChange = { v -> updateMb { it.withBandAt(activeBandTab, band.copy(ratio = (v * 10f).roundToInt() / 10f)) } },
                    valueRange = 1f..12f
                )

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("MAKEUP GAIN", color = ShyntaxText, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                    Text(String.format(Locale.US, "%+.1f dB", band.makeupDb), color = ShyntaxIce, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                }
                ShyntaxAudioSlider(
                    value = band.makeupDb,
                    onValueChange = { v -> updateMb { it.withBandAt(activeBandTab, band.copy(makeupDb = (v * 2f).roundToInt() / 2f)) } },
                    valueRange = -6f..12f,
                    centerOrigin = true
                )

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("ATTACK / RELEASE", color = ShyntaxText, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                    Text("${band.attackMs.roundToInt()} ms / ${band.releaseMs.roundToInt()} ms", color = ShyntaxIce, fontSize = 11.5.sp, fontWeight = FontWeight.Bold)
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Box(Modifier.weight(1f)) {
                        ShyntaxAudioSlider(
                            value = band.attackMs,
                            onValueChange = { v -> updateMb { it.withBandAt(activeBandTab, band.copy(attackMs = v.roundToInt().toFloat())) } },
                            valueRange = 1f..100f
                        )
                    }
                    Box(Modifier.weight(1f)) {
                        ShyntaxAudioSlider(
                            value = band.releaseMs,
                            onValueChange = { v -> updateMb { it.withBandAt(activeBandTab, band.copy(releaseMs = (v / 10f).roundToInt() * 10f)) } },
                            valueRange = 20f..600f
                        )
                    }
                }
            }
        }
    }
}

/**
 * BS2B Crossfeed preset selector chips (Bauer / Chu Moy / Jan Meier) embedded inside AudiophileDspCard.
 */
@Composable
internal fun CrossfeedPresetRow(
    selected: CrossfeedPreset,
    onSelect: (CrossfeedPreset) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            "PROFIL BS2B HEADPHONE",
            color = ShyntaxMuted,
            fontSize = 9.5.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 1.sp
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            CrossfeedPreset.entries.forEach { preset ->
                val isSel = preset == selected
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(10.dp))
                        .background(if (isSel) shyntaxIceGlowBrush() else shyntaxGlassCardBrush())
                        .border(1.dp, shyntaxGlassBorderBrush(highlighted = isSel), RoundedCornerShape(10.dp))
                        .clickable { onSelect(preset) }
                        .padding(vertical = 6.dp, horizontal = 4.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            text = preset.label,
                            color = if (isSel) ShyntaxOnIce else ShyntaxText,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            softWrap = false
                        )
                        Text(
                            text = preset.detail,
                            color = if (isSel) ShyntaxOnIce.copy(alpha = 0.85f) else ShyntaxMuted,
                            fontSize = 9.sp,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
            }
        }
    }
}

/**
 * Audiophile Engine Precision card: 2x Polyphase Oversampling DSP + Full-Chain Float64 Internal.
 */
@Composable
internal fun ProPrecisionAndOversamplingCard(
    proSettings: ProDspSettings,
    onUpdateProSettings: (ProDspSettings) -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(shyntaxGlassCardBrush(highlighted = proSettings.oversample2x || proSettings.float64Internal))
            .border(
                1.dp,
                shyntaxGlassBorderBrush(highlighted = proSettings.oversample2x || proSettings.float64Internal),
                RoundedCornerShape(18.dp)
            )
            .padding(14.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                "PRESISI MESIN RUST DSP",
                color = ShyntaxIce,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.2.sp
            )

            // 2x Oversampling toggle
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Oversampling DSP 2×", color = ShyntaxText, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        if (proSettings.oversample2x) {
                            Text(
                                "CPU +2×",
                                color = ShyntaxWarning,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(ShyntaxWarning.copy(alpha = 0.16f))
                                    .padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }
                    Text(
                        "Jalankan EQ, multiband & saturasi di 2× rate (47-tap Kaiser FIR) agar treble & saturasi lebih bersih. Otomatis dilewati pada ≥176.4 kHz atau Bit-Perfect USB.",
                        color = ShyntaxMuted,
                        fontSize = 11.5.sp
                    )
                }
                Switch(
                    checked = proSettings.oversample2x,
                    onCheckedChange = { onUpdateProSettings(proSettings.copy(oversample2x = it)) },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = Color.White,
                        checkedTrackColor = ShyntaxIce,
                        uncheckedThumbColor = ShyntaxMuted,
                        uncheckedTrackColor = ShyntaxPanelRaised,
                        uncheckedBorderColor = ShyntaxBorder
                    )
                )
            }

            HorizontalDivider(color = ShyntaxBorder.copy(alpha = 0.55f))

            // Float64 Internal toggle
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Presisi Internal Float64", color = ShyntaxText, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        if (proSettings.float64Internal) {
                            Text(
                                "64-BIT",
                                color = ShyntaxIce,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(ShyntaxIce.copy(alpha = 0.16f))
                                    .padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }
                    Text(
                        "Proses penuh 64-bit IEEE-754 antar seluruh tahap DSP (biquad, multiband, reverb, stereo, limiter). Beda dengar nyaris nol namun presisi numerik maksimal dengan ongkos CPU nyata.",
                        color = ShyntaxMuted,
                        fontSize = 11.5.sp
                    )
                }
                Switch(
                    checked = proSettings.float64Internal,
                    onCheckedChange = { onUpdateProSettings(proSettings.copy(float64Internal = it)) },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = Color.White,
                        checkedTrackColor = ShyntaxIce,
                        uncheckedThumbColor = ShyntaxMuted,
                        uncheckedTrackColor = ShyntaxPanelRaised,
                        uncheckedBorderColor = ShyntaxBorder
                    )
                )
            }
        }
    }
}

/**
 * AAudio Exclusive controls & honest runtime telemetry card for [AudioOutputSettingsDialog].
 */
@Composable
internal fun AAudioExclusiveSettingsSection(
    bitPerfectEnabled: Boolean
) {
    val context = LocalContext.current
    var enabled by remember { mutableStateOf(AAudioExclusiveSettingsStore.isEnabled(context)) }
    val snap = AAudioExclusiveController.runtimeSnapshot
    val apiSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                Text("AAudio Eksklusif (Latensi Rendah)", color = ShyntaxText, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                Text(
                    "Jalur keluaran NDK resmi berlatensi rendah yang dapat melewati mixer sistem bila HAL mendukung. Otomatis fallback aman ke AudioTrack bila ditolak.",
                    color = ShyntaxMuted,
                    fontSize = 11.5.sp
                )
            }
            Switch(
                checked = enabled && apiSupported && !bitPerfectEnabled,
                enabled = apiSupported && !bitPerfectEnabled,
                onCheckedChange = { next ->
                    enabled = next
                    AAudioExclusiveController.setEnabled(context, next)
                }
            )
        }

        if (bitPerfectEnabled) {
            Text(
                "AAudio Eksklusif otomatis nonaktif sementara karena Bit-Perfect USB (Android 14+ AudioTrack) sedang menyala.",
                color = ShyntaxWarning,
                fontSize = 11.5.sp
            )
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(ShyntaxPanelRaised)
                .border(
                    1.dp,
                    if (snap.isExclusiveGranted) ShyntaxIce.copy(alpha = 0.55f) else ShyntaxBorder,
                    RoundedCornerShape(12.dp)
                )
                .padding(10.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = snap.statusMessage,
                    color = if (snap.isExclusiveGranted) ShyntaxIce else ShyntaxText,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold
                )
                if (snap.framesPerBurst > 0) {
                    Text(
                        text = String.format(
                            Locale.US,
                            "Mode: %s • Burst: %d frame (%.1f ms) • Kapasitas: %d • XRun: %d",
                            snap.sharingMode.label,
                            snap.framesPerBurst,
                            snap.estimatedBurstMs,
                            snap.bufferCapacityFrames,
                            snap.xrunCount
                        ),
                        color = ShyntaxMuted,
                        fontSize = 11.sp
                    )
                }
            }
        }

        OutlinedButton(
            onClick = { AAudioExclusiveController.probeDevice() },
            enabled = apiSupported,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Uji Kemampuan AAudio Perangkat", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
        }
    }
}
