package com.shyntax.audio

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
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
    onRequestNumericEdit: (NumericEditRequest) -> Unit,
    currentPreampDb: Float = 0f,
    onApplyPreampDb: (Float) -> Unit = {}
) {
    val bands = proSettings.parametricBands
    var selectedBand by remember { mutableIntStateOf(0) }
    var showAutoEqTxtDialog by remember { mutableStateOf(false) }
    var autoEqTxtInitialContent by remember { mutableStateOf("") }
    var autoEqTxtStartExport by remember { mutableStateOf(false) }
    val safeBand = selectedBand.coerceIn(0, ProDspSettings.PRO_PARAMETRIC_BAND_COUNT - 1)
    val active = bands[safeBand]

    fun updateBand(index: Int, transform: (ProParametricBandConfig) -> ProParametricBandConfig) {
        val nextList = bands.toMutableList()
        nextList[index] = transform(nextList[index]).normalized(ProDspSettings.DEFAULT_PRO_PEQ_FREQS_HZ[index])
        onUpdateProSettings(proSettings.copy(proPeqEnabled = true, parametricBands = nextList))
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        // Quick EqualizerAPO / AutoEQ / squig.link .txt Import & Export bar
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(10.dp))
                    .background(ShyntaxIce.copy(alpha = 0.14f))
                    .border(1.dp, ShyntaxIce.copy(alpha = 0.45f), RoundedCornerShape(10.dp))
                    .clickable {
                        autoEqTxtInitialContent = ""
                        autoEqTxtStartExport = false
                        showAutoEqTxtDialog = true
                    }
                    .padding(vertical = 7.dp, horizontal = 8.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "Impor AutoEQ .txt",
                    color = ShyntaxIce,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    softWrap = false
                )
            }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(10.dp))
                    .background(shyntaxGlassCardBrush())
                    .border(1.dp, shyntaxGlassBorderBrush(), RoundedCornerShape(10.dp))
                    .clickable {
                        autoEqTxtInitialContent = AutoEqTxtParser.formatToEqualizerApoTxt(currentPreampDb, bands)
                        autoEqTxtStartExport = true
                        showAutoEqTxtDialog = true
                    }
                    .padding(vertical = 7.dp, horizontal = 8.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "Ekspor / Salin .txt",
                    color = ShyntaxText,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    softWrap = false
                )
            }
        }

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

    if (showAutoEqTxtDialog) {
        AutoEqTxtImportExportDialog(
            initialText = autoEqTxtInitialContent,
            isExportMode = autoEqTxtStartExport,
            onApplyImported = { result ->
                onUpdateProSettings(
                    proSettings.copy(
                        proPeqEnabled = true,
                        parametricBands = result.bands
                    )
                )
                result.preampDb?.let(onApplyPreampDb)
                showAutoEqTxtDialog = false
            },
            onDismiss = { showAutoEqTxtDialog = false }
        )
    }
}


/**
 * Interactive AutoEQ / EqualizerAPO / squig.link / REW `.txt` import & export dialog for Pro 10-Band PEQ.
 */
@Composable
internal fun AutoEqTxtImportExportDialog(
    initialText: String,
    isExportMode: Boolean,
    onApplyImported: (AutoEqTxtParser.ParseResult) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    var text by remember(initialText) { mutableStateOf(initialText) }
    var statusHint by remember { mutableStateOf<String?>(null) }

    val openDocLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        runCatching {
            val content = context.contentResolver.openInputStream(uri)?.use { stream ->
                val bytes = stream.readBytes()
                if (bytes.size > 256 * 1024) error("File terlalu besar (>256 KB)")
                bytes.toString(Charsets.UTF_8)
            } ?: error("File tidak dapat dibaca")
            text = content
            statusHint = "File .txt berhasil dimuat."
        }.onFailure { err ->
            statusHint = "Gagal membaca file: ${err.message ?: "tidak diketahui"}"
        }
    }

    val parsed = remember(text) { AutoEqTxtParser.parse(text) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = ShyntaxPanel,
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = if (isExportMode) "Ekspor / Edit AutoEQ .txt" else "Impor AutoEQ / EqualizerAPO .txt",
                    color = ShyntaxText,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = "Kompatibel dengan AutoEQ, squig.link, EqualizerAPO, dan REW (maks. 10 band + Preamp).",
                    color = ShyntaxMuted,
                    fontSize = 11.5.sp
                )
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(9.dp))
                            .background(ShyntaxIce.copy(alpha = 0.14f))
                            .border(1.dp, ShyntaxIce.copy(alpha = 0.45f), RoundedCornerShape(9.dp))
                            .clickable {
                                openDocLauncher.launch(arrayOf("text/plain", "text/*", "*/*"))
                            }
                            .padding(vertical = 7.dp, horizontal = 6.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "Pilih .txt",
                            color = ShyntaxIce,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(9.dp))
                            .background(shyntaxGlassCardBrush())
                            .border(1.dp, shyntaxGlassBorderBrush(), RoundedCornerShape(9.dp))
                            .clickable {
                                val clip = clipboard.getText()?.text
                                if (!clip.isNullOrBlank()) {
                                    text = clip
                                    statusHint = "Teks dari clipboard ditempel."
                                } else {
                                    statusHint = "Clipboard kosong."
                                }
                            }
                            .padding(vertical = 7.dp, horizontal = 6.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "Tempel",
                            color = ShyntaxText,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(9.dp))
                            .background(shyntaxGlassCardBrush())
                            .border(1.dp, shyntaxGlassBorderBrush(), RoundedCornerShape(9.dp))
                            .clickable {
                                if (text.isNotBlank()) {
                                    clipboard.setText(AnnotatedString(text))
                                    statusHint = "Profil .txt disalin ke clipboard."
                                }
                            }
                            .padding(vertical = 7.dp, horizontal = 6.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "Salin",
                            color = ShyntaxText,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }

                OutlinedTextField(
                    value = text,
                    onValueChange = {
                        text = it
                        statusHint = null
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 148.dp, max = 230.dp),
                    textStyle = TextStyle(
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        color = ShyntaxText,
                        lineHeight = 15.sp
                    ),
                    placeholder = {
                        Text(
                            text = "Preamp: -5.4 dB\nFilter 1: ON LSC Fc 85 Hz Gain +4.5 dB Q 0.71\nFilter 2: ON PK Fc 250 Hz Gain -2.1 dB Q 1.40",
                            color = ShyntaxMuted.copy(alpha = 0.75f),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.5.sp
                        )
                    },
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = ShyntaxIce,
                        unfocusedBorderColor = ShyntaxBorder,
                        focusedTextColor = ShyntaxText,
                        unfocusedTextColor = ShyntaxText,
                        focusedContainerColor = ShyntaxPanelRaised,
                        unfocusedContainerColor = ShyntaxPanelRaised,
                        cursorColor = ShyntaxIce
                    ),
                    shape = RoundedCornerShape(12.dp)
                )

                if (parsed != null) {
                    val preampLabel = parsed.preampDb?.let { " • Preamp ${formatProDb(it)} dB" }.orEmpty()
                    val overflowLabel = if (parsed.skippedOverflowCount > 0) {
                        " (+${parsed.skippedOverflowCount} filter dilewati)"
                    } else {
                        ""
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(ShyntaxIce.copy(alpha = 0.14f))
                            .border(1.dp, ShyntaxIce.copy(alpha = 0.4f), RoundedCornerShape(10.dp))
                            .padding(horizontal = 10.dp, vertical = 7.dp)
                    ) {
                        Text(
                            text = "Valid: ${parsed.importedFilterCount} filter terbaca$preampLabel$overflowLabel",
                            color = ShyntaxIce,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                } else if (text.isNotBlank()) {
                    Text(
                        text = "Format belum terbaca. Pastikan berisi baris Preamp atau Filter EqualizerAPO / AutoEQ.",
                        color = ShyntaxWarning,
                        fontSize = 11.sp
                    )
                }

                statusHint?.let { hint ->
                    Text(
                        text = hint,
                        color = ShyntaxMuted,
                        fontSize = 11.sp
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { parsed?.let(onApplyImported) },
                enabled = parsed != null,
                colors = ButtonDefaults.buttonColors(
                    containerColor = ShyntaxIce,
                    contentColor = ShyntaxOnIce
                )
            ) {
                Text("Terapkan 10-Band", fontSize = 12.sp, fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Tutup", color = ShyntaxMuted, fontSize = 12.sp)
            }
        }
    )
}

/**
 * Pure-Kotlin 64-bit Channel & Phase Utility (Swap L↔R, Invert L/R, Mid/Side Solo)
 * and 100-Step Logarithmic Fine Volume for Sensitive IEMs (0.4 dB/step in Double precision,
 * automatically bypassed when Bit-Perfect USB is enabled).
 */
@Composable
internal fun KotlinChannelPhaseAndFineVolumeCard(
    proSettings: ProDspSettings,
    bitPerfectEnabled: Boolean,
    onUpdateProSettings: (ProDspSettings) -> Unit
) {
    val utilityActive = proSettings.swapLr ||
        proSettings.invertL ||
        proSettings.invertR ||
        proSettings.msMonitorMode != MsMonitorMode.NORMAL ||
        (proSettings.fineVolumeEnabled && !bitPerfectEnabled)

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(shyntaxGlassCardBrush(highlighted = utilityActive))
            .border(1.dp, shyntaxGlassBorderBrush(highlighted = utilityActive), RoundedCornerShape(18.dp))
            .padding(14.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            // 1. Channel & Phase Utility (Swap L↔R, Invert L/R, Mid/Side Solo)
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "UTILITAS KANAL & FASE (KOTLIN 64-BIT)",
                    color = ShyntaxIce,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.1.sp
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf(
                        Triple("Tukar L↔R", proSettings.swapLr) {
                            onUpdateProSettings(proSettings.copy(swapLr = !proSettings.swapLr))
                        },
                        Triple("Fase L (Ø)", proSettings.invertL) {
                            onUpdateProSettings(proSettings.copy(invertL = !proSettings.invertL))
                        },
                        Triple("Fase R (Ø)", proSettings.invertR) {
                            onUpdateProSettings(proSettings.copy(invertR = !proSettings.invertR))
                        }
                    ).forEach { (label, active, onClick) ->
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (active) shyntaxIceGlowBrush() else shyntaxGlassCardBrush())
                                .border(1.dp, shyntaxGlassBorderBrush(highlighted = active), RoundedCornerShape(10.dp))
                                .clickable(onClick = onClick)
                                .padding(vertical = 7.dp, horizontal = 4.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = label,
                                color = if (active) ShyntaxOnIce else ShyntaxText,
                                fontSize = 10.5.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                }

                Text(
                    text = "MONITOR MID / SIDE",
                    color = ShyntaxMuted,
                    fontSize = 9.5.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.sp
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    MsMonitorMode.entries.forEach { mode ->
                        val isSel = proSettings.msMonitorMode == mode
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (isSel) shyntaxIceGlowBrush() else shyntaxGlassCardBrush())
                                .border(1.dp, shyntaxGlassBorderBrush(highlighted = isSel), RoundedCornerShape(10.dp))
                                .clickable { onUpdateProSettings(proSettings.copy(msMonitorMode = mode)) }
                                .padding(vertical = 7.dp, horizontal = 4.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = mode.label,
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

            HorizontalDivider(color = ShyntaxBorder.copy(alpha = 0.55f))

            // 2. 100-Step Precision Fine Volume (IEM Sensitive Attenuation in Double precision)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = "Fine Volume IEM (100 Langkah)",
                            color = ShyntaxText,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        if (bitPerfectEnabled) {
                            Text(
                                text = "BYPASS",
                                color = ShyntaxWarning,
                                fontSize = 9.5.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(ShyntaxWarning.copy(alpha = 0.16f))
                                    .padding(horizontal = 5.dp, vertical = 2.dp)
                            )
                        }
                    }
                    Text(
                        text = "Atenuasi logaritmik presisi 64-bit Kotlin (0.4 dB/langkah, pasca-limiter) untuk IEM sensitif.",
                        color = ShyntaxMuted,
                        fontSize = 11.5.sp
                    )
                }
                Switch(
                    checked = proSettings.fineVolumeEnabled && !bitPerfectEnabled,
                    enabled = !bitPerfectEnabled,
                    onCheckedChange = { enabled ->
                        onUpdateProSettings(proSettings.copy(fineVolumeEnabled = enabled))
                    },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = Color.White,
                        checkedTrackColor = ShyntaxIce,
                        uncheckedThumbColor = ShyntaxMuted,
                        uncheckedTrackColor = ShyntaxPanelRaised,
                        uncheckedBorderColor = ShyntaxBorder
                    )
                )
            }

            if (bitPerfectEnabled) {
                Text(
                    text = "Fine Volume otomatis nonaktif saat Bit-Perfect USB menyala agar bitstream tetap utuh.",
                    color = ShyntaxWarning,
                    fontSize = 11.sp
                )
            } else if (proSettings.fineVolumeEnabled) {
                val step = proSettings.fineVolumeStep
                val dbText = if (step == 0) {
                    "MUTE (-60.0 dB)"
                } else {
                    String.format(Locale.US, "%.1f dB", proSettings.fineVolumeDb)
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Langkah $step/100 • $dbText",
                        color = ShyntaxIce,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        StepIconButton(Icons.Default.Remove, "Turunkan fine volume 1 langkah") {
                            onUpdateProSettings(
                                proSettings.copy(fineVolumeStep = (step - 1).coerceAtLeast(0))
                            )
                        }
                        StepIconButton(Icons.Default.Add, "Naikkan fine volume 1 langkah") {
                            onUpdateProSettings(
                                proSettings.copy(
                                    fineVolumeStep = (step + 1).coerceAtMost(ProDspSettings.FINE_VOLUME_MAX_STEP)
                                )
                            )
                        }
                        if (step < ProDspSettings.FINE_VOLUME_MAX_STEP) {
                            Text(
                                text = "0 dB",
                                color = ShyntaxMuted,
                                fontSize = 10.5.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(7.dp))
                                    .background(ShyntaxPanelRaised)
                                    .border(1.dp, ShyntaxBorder, RoundedCornerShape(7.dp))
                                    .clickable {
                                        onUpdateProSettings(
                                            proSettings.copy(fineVolumeStep = ProDspSettings.FINE_VOLUME_MAX_STEP)
                                        )
                                    }
                                    .padding(horizontal = 7.dp, vertical = 4.dp)
                            )
                        }
                    }
                }
                ShyntaxAudioSlider(
                    value = step.toFloat(),
                    onValueChange = { v ->
                        onUpdateProSettings(
                            proSettings.copy(
                                fineVolumeStep = v.roundToInt().coerceIn(0, ProDspSettings.FINE_VOLUME_MAX_STEP)
                            )
                        )
                    },
                    valueRange = 0f..ProDspSettings.FINE_VOLUME_MAX_STEP.toFloat()
                )
            }
        }
    }
}

