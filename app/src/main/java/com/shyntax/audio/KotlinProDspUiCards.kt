package com.shyntax.audio

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.FileOpen
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Save
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt

private fun formatFreqLabel(hz: Float): String = when {
    hz >= 1000f -> String.format(Locale.US, "%.2fk", hz / 1000f).replace(".00k", "k").replace("0k", "k")
    hz >= 100f -> "${hz.roundToInt()}"
    else -> String.format(Locale.US, "%.1f", hz)
}

private fun freqToLogSlider(hz: Float): Float {
    val clamped = hz.coerceIn(10f, 20_000f).toDouble()
    return ((ln(clamped) - ln(10.0)) / (ln(20_000.0) - ln(10.0))).toFloat().coerceIn(0f, 1f)
}

private fun logSliderToFreq(pos: Float): Float {
    val t = pos.coerceIn(0f, 1f).toDouble()
    return exp(ln(10.0) + t * (ln(20_000.0) - ln(10.0))).toFloat().coerceIn(10f, 20_000f)
}

private fun qToLogSlider(q: Float): Float {
    val clamped = q.coerceIn(0.1f, 18.0f).toDouble()
    return ((ln(clamped) - ln(0.1)) / (ln(18.0) - ln(0.1))).toFloat().coerceIn(0f, 1f)
}

private fun logSliderToQ(pos: Float): Float {
    val t = pos.coerceIn(0f, 1f).toDouble()
    return exp(ln(0.1) + t * (ln(18.0) - ln(0.1))).toFloat().coerceIn(0.1f, 18.0f)
}

/**
 * Compact 360dp-safe A/B EQ comparison strip (Slot A / Slot B + Copy A↔B).
 */
@Composable
internal fun EqAbSnapshotBar(
    activeSlot: Int,
    onSelectSlot: (Int) -> Unit,
    onCopyToOtherSlot: () -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(shyntaxGlassCardBrush())
            .border(1.dp, shyntaxGlassBorderBrush(), RoundedCornerShape(12.dp))
            .padding(horizontal = 8.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = "BANDING A/B",
            color = ShyntaxMuted,
            fontSize = 9.5.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 0.8.sp,
            maxLines = 1,
            softWrap = false
        )
        Row(
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            listOf(0 to "Slot A", 1 to "Slot B").forEach { (slot, label) ->
                val selected = activeSlot == slot
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(if (selected) ShyntaxIce.copy(alpha = 0.22f) else ShyntaxPanelRaised)
                        .border(
                            1.dp,
                            if (selected) ShyntaxIce.copy(alpha = 0.75f) else ShyntaxBorder,
                            RoundedCornerShape(8.dp)
                        )
                        .clickable { onSelectSlot(slot) }
                        .padding(horizontal = 9.dp, vertical = 4.dp)
                ) {
                    Text(
                        text = label,
                        color = if (selected) ShyntaxIce else ShyntaxText,
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(ShyntaxPanelRaised)
                    .border(1.dp, ShyntaxBorder, RoundedCornerShape(8.dp))
                    .clickable(onClick = onCopyToOtherSlot)
                    .padding(horizontal = 8.dp, vertical = 4.dp)
            ) {
                Text(
                    text = if (activeSlot == 0) "A→B" else "B→A",
                    color = ShyntaxIce,
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    softWrap = false
                )
            }
        }
    }
}

/**
 * Pure-Kotlin 10-Band Parametric Pro Editor with full RBJ biquad filter types,
 * 12/24/36/48 dB/oct slopes, log frequency & Q controls, and AutoEQ `.txt` import/export.
 */
@Composable
internal fun ProParametric10BandEditor(
    proSettings: KotlinProDspSettings,
    currentPreampDb: Float,
    onUpdateBands: (List<ProParametricBandConfig>) -> Unit,
    onApplyPreampDb: (Float) -> Unit,
    onImportAutoEqFile: () -> Unit,
    onExportAutoEqFile: (String) -> Unit,
    autoEqFileStatus: String,
    onClearAutoEqStatus: () -> Unit
) {
    var selectedBand by remember { mutableIntStateOf(0) }
    var showAutoEqDialog by remember { mutableStateOf(false) }

    val safeIndex = selectedBand.coerceIn(0, KotlinProDspSettings.PRO_PARAMETRIC_BAND_COUNT - 1)
    val bands = proSettings.parametricBands
    val band = bands.getOrElse(safeIndex) { ProParametricBandConfig() }
    val sliderColors = SliderDefaults.colors(
        thumbColor = ShyntaxText,
        activeTrackColor = ShyntaxIce,
        inactiveTrackColor = ShyntaxInactiveTrack
    )

    fun updateCurrentBand(transform: (ProParametricBandConfig) -> ProParametricBandConfig) {
        val next = bands.toMutableList()
        val defFreq = KotlinProDspSettings.DEFAULT_PRO_PEQ_FREQS_HZ[safeIndex]
        next[safeIndex] = transform(band).normalized(defFreq)
        onUpdateBands(next)
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        // Row 1: Action pills (AutoEQ .txt + Reset Flat) — horizontally scrollable for 360dp safety
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(9.dp))
                    .background(ShyntaxIce.copy(alpha = 0.16f))
                    .border(1.dp, ShyntaxIce.copy(alpha = 0.55f), RoundedCornerShape(9.dp))
                    .clickable { showAutoEqDialog = true }
                    .padding(horizontal = 10.dp, vertical = 6.dp)
            ) {
                Text(
                    text = "AutoEQ .txt",
                    color = ShyntaxIce,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    softWrap = false
                )
            }
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(9.dp))
                    .background(ShyntaxPanelRaised)
                    .border(1.dp, ShyntaxBorder, RoundedCornerShape(9.dp))
                    .clickable {
                        onUpdateBands(KotlinProDspSettings.DEFAULT_PRO_PEQ_BANDS)
                    }
                    .padding(horizontal = 10.dp, vertical = 6.dp)
            ) {
                Text(
                    text = "Reset 10-Band",
                    color = ShyntaxMuted,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    softWrap = false
                )
            }
            Text(
                text = "Biquad Kotlin 64-bit",
                color = ShyntaxMuted,
                fontSize = 10.sp,
                maxLines = 1,
                softWrap = false
            )
        }

        if (autoEqFileStatus.isNotBlank()) {
            Surface(
                color = ShyntaxIce.copy(alpha = 0.12f),
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, ShyntaxIce.copy(alpha = 0.45f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = autoEqFileStatus,
                        color = ShyntaxText,
                        fontSize = 11.sp,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = onClearAutoEqStatus, contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)) {
                        Text("OK", color = ShyntaxIce, fontSize = 10.sp)
                    }
                }
            }
        }

        // Band selector strip B1..B10
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            bands.forEachIndexed { idx, item ->
                val isSelected = idx == safeIndex
                val isActive = item.filterType != ProFilterType.BYPASS &&
                    (!item.filterType.isUnityAtZeroDb || abs(item.gainDb) >= 0.05f)
                Column(
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(
                            when {
                                isSelected -> ShyntaxIce.copy(alpha = 0.24f)
                                isActive -> ShyntaxSelectedFill
                                else -> ShyntaxPanelRaised
                            }
                        )
                        .border(
                            1.dp,
                            when {
                                isSelected -> ShyntaxIce
                                isActive -> ShyntaxIce.copy(alpha = 0.45f)
                                else -> ShyntaxBorder
                            },
                            RoundedCornerShape(10.dp)
                        )
                        .clickable { selectedBand = idx }
                        .padding(horizontal = 9.dp, vertical = 6.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = "B${idx + 1} ${item.filterType.shortLabel}",
                        color = if (isSelected || isActive) ShyntaxIce else ShyntaxMuted,
                        fontSize = 9.5.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        softWrap = false
                    )
                    Text(
                        text = "${formatFreqLabel(item.frequencyHz)}Hz",
                        color = ShyntaxText,
                        fontSize = 9.sp,
                        maxLines = 1,
                        softWrap = false
                    )
                    Text(
                        text = if (item.filterType.isUnityAtZeroDb) {
                            String.format(Locale.US, "%+.1f", item.gainDb)
                        } else {
                            "${item.slopeDbPerOct}dB"
                        },
                        color = if (isActive) ShyntaxIce else ShyntaxMuted,
                        fontSize = 8.5.sp,
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }
        }

        // Selected band detail card
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(shyntaxGlassCardBrush())
                .border(1.dp, shyntaxGlassBorderBrush(), RoundedCornerShape(14.dp))
                .padding(10.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Band ${safeIndex + 1} • ${band.filterType.fullLabel}",
                        color = ShyntaxText,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        text = "${formatFreqLabel(band.frequencyHz)} Hz",
                        color = ShyntaxIce,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        softWrap = false
                    )
                }

                // Filter type row
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    ProFilterType.entries.forEach { ft ->
                        val sel = band.filterType == ft
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (sel) ShyntaxIce.copy(alpha = 0.22f) else ShyntaxPanelRaised)
                                .border(1.dp, if (sel) ShyntaxIce else ShyntaxBorder, RoundedCornerShape(8.dp))
                                .clickable {
                                    updateCurrentBand { cur ->
                                        cur.copy(
                                            filterType = ft,
                                            gainDb = if (ft.isUnityAtZeroDb) cur.gainDb else 0f
                                        )
                                    }
                                }
                                .padding(horizontal = 8.dp, vertical = 5.dp)
                        ) {
                            Text(
                                text = ft.shortLabel,
                                color = if (sel) ShyntaxIce else ShyntaxText,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                }

                // Slope order row (12 / 24 / 36 / 48 dB/oct)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Slope", color = ShyntaxMuted, fontSize = 10.5.sp, maxLines = 1, softWrap = false)
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        listOf(1, 2, 3, 4).forEach { order ->
                            val sel = band.slopeOrder == order
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(7.dp))
                                    .background(if (sel) ShyntaxIce.copy(alpha = 0.22f) else ShyntaxPanelRaised)
                                    .border(1.dp, if (sel) ShyntaxIce else ShyntaxBorder, RoundedCornerShape(7.dp))
                                    .clickable { updateCurrentBand { it.copy(slopeOrder = order) } }
                                    .padding(horizontal = 8.dp, vertical = 4.dp)
                            ) {
                                Text(
                                    text = "${order * 12} dB",
                                    color = if (sel) ShyntaxIce else ShyntaxMuted,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }
                    }
                }

                // Frequency (log scale 10 Hz .. 20 kHz)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Frekuensi", color = ShyntaxMuted, fontSize = 10.5.sp)
                    Text("${formatFreqLabel(band.frequencyHz)} Hz", color = ShyntaxIce, fontSize = 10.5.sp, fontWeight = FontWeight.Bold)
                }
                Slider(
                    value = freqToLogSlider(band.frequencyHz),
                    onValueChange = { pos -> updateCurrentBand { it.copy(frequencyHz = logSliderToFreq(pos)) } },
                    valueRange = 0f..1f,
                    colors = sliderColors
                )

                // Gain (-18 .. +18 dB)
                val gainApplicable = band.filterType.isUnityAtZeroDb && band.filterType != ProFilterType.BYPASS
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Gain", color = ShyntaxMuted, fontSize = 10.5.sp)
                    Text(
                        text = if (gainApplicable) String.format(Locale.US, "%+.1f dB", band.gainDb) else "N/A",
                        color = if (gainApplicable) ShyntaxIce else ShyntaxMuted,
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
                Slider(
                    value = band.gainDb.coerceIn(-18f, 18f),
                    onValueChange = { g -> updateCurrentBand { it.copy(gainDb = g) } },
                    valueRange = -18f..18f,
                    enabled = gainApplicable,
                    colors = sliderColors
                )

                // Q factor (log scale 0.1 .. 18.0)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Q Factor", color = ShyntaxMuted, fontSize = 10.5.sp)
                    Text(String.format(Locale.US, "%.2f", band.q), color = ShyntaxIce, fontSize = 10.5.sp, fontWeight = FontWeight.Bold)
                }
                Slider(
                    value = qToLogSlider(band.q),
                    onValueChange = { pos -> updateCurrentBand { it.copy(q = logSliderToQ(pos)) } },
                    valueRange = 0f..1f,
                    enabled = band.filterType != ProFilterType.BYPASS,
                    colors = sliderColors
                )
            }
        }
    }

    if (showAutoEqDialog) {
        AutoEqTxtImportExportDialog(
            currentPreampDb = currentPreampDb,
            currentBands = bands,
            onApplyImported = { parsed ->
                parsed.preampDb?.let(onApplyPreampDb)
                onUpdateBands(parsed.bands)
            },
            onPickTxtFile = {
                showAutoEqDialog = false
                onImportAutoEqFile()
            },
            onSaveTxtFile = { exportedText ->
                showAutoEqDialog = false
                onExportAutoEqFile(exportedText)
            },
            onDismiss = { showAutoEqDialog = false }
        )
    }
}

/**
 * Dialog for importing/exporting standard EqualizerAPO / AutoEQ / squig.link / REW `.txt` files.
 */
@Composable
internal fun AutoEqTxtImportExportDialog(
    currentPreampDb: Float,
    currentBands: List<ProParametricBandConfig>,
    onApplyImported: (AutoEqTxtParser.ParseResult) -> Unit,
    onPickTxtFile: () -> Unit,
    onSaveTxtFile: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val clipboard = LocalClipboardManager.current
    val exportedText = remember(currentPreampDb, currentBands) {
        AutoEqTxtParser.formatToEqualizerApoTxt(currentPreampDb, currentBands)
    }
    var inputText by remember { mutableStateOf(exportedText) }
    var feedback by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = ShyntaxPanel,
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("AUTOEQ / EQUALIZERAPO", color = ShyntaxIce, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.6.sp)
                Text("Impor & Ekspor .txt", color = ShyntaxText, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = "Tempel profil EqualizerAPO / AutoEQ / squig.link / REW atau muat dari file .txt. Maksimal 10 filter diterapkan ke Pro PEQ.",
                    color = ShyntaxMuted,
                    fontSize = 11.sp
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    OutlinedButton(
                        onClick = onPickTxtFile,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                    ) {
                        Icon(Icons.Default.FileOpen, null, modifier = Modifier.size(15.dp), tint = ShyntaxIce)
                        Spacer(Modifier.width(5.dp))
                        Text("Buka .txt", fontSize = 11.sp, color = ShyntaxText, maxLines = 1, softWrap = false)
                    }
                    OutlinedButton(
                        onClick = {
                            clipboard.setText(AnnotatedString(exportedText))
                            feedback = "Profil 10-band disalin ke clipboard."
                        },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                    ) {
                        Icon(Icons.Default.ContentCopy, null, modifier = Modifier.size(15.dp), tint = ShyntaxIce)
                        Spacer(Modifier.width(5.dp))
                        Text("Salin", fontSize = 11.sp, color = ShyntaxText, maxLines = 1, softWrap = false)
                    }
                    OutlinedButton(
                        onClick = { onSaveTxtFile(exportedText) },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                    ) {
                        Icon(Icons.Default.Save, null, modifier = Modifier.size(15.dp), tint = ShyntaxIce)
                        Spacer(Modifier.width(5.dp))
                        Text("Simpan .txt", fontSize = 11.sp, color = ShyntaxText, maxLines = 1, softWrap = false)
                    }
                }
                OutlinedTextField(
                    value = inputText,
                    onValueChange = { inputText = it; feedback = "" },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(175.dp),
                    textStyle = androidx.compose.ui.text.TextStyle(
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.5.sp,
                        color = ShyntaxText
                    ),
                    placeholder = {
                        Text(
                            "Preamp: -4.2 dB\nFilter 1: ON PK Fc 105 Hz Gain -2.4 dB Q 1.41",
                            fontSize = 10.5.sp,
                            color = ShyntaxMuted
                        )
                    },
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = ShyntaxIce,
                        unfocusedBorderColor = ShyntaxBorder,
                        focusedTextColor = ShyntaxText,
                        unfocusedTextColor = ShyntaxText
                    )
                )
                if (feedback.isNotBlank()) {
                    Text(feedback, color = ShyntaxIce, fontSize = 11.sp)
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val parsed = AutoEqTxtParser.parse(inputText)
                    if (parsed == null) {
                        feedback = "Format tidak dikenali atau berkas rusak. Pastikan ada baris Preamp atau Filter."
                    } else {
                        onApplyImported(parsed)
                        onDismiss()
                    }
                },
                colors = ButtonDefaults.buttonColors(containerColor = ShyntaxIce, contentColor = ShyntaxOnIce)
            ) {
                Text("Terapkan", fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Tutup", color = ShyntaxIce)
            }
        }
    )
}

/**
 * 100-Step IEM Fine Volume Card (attenuation-only, default OFF).
 * Step 100 = 0.0 dB, Step 1..99 = -39.6..-0.4 dB (0.4 dB/step), Step 0 = Mute (-60 dB).
 */
@Composable
internal fun IemFineVolumeCard(
    proSettings: KotlinProDspSettings,
    onUpdateProSettings: (KotlinProDspSettings) -> Unit,
    modifier: Modifier = Modifier
) {
    val enabled = proSettings.fineVolumeEnabled
    val step = proSettings.fineVolumeStep.coerceIn(0, KotlinProDspSettings.FINE_VOLUME_MAX_STEP)
    val dbLabel = when (step) {
        0 -> "Mute (-60 dB)"
        KotlinProDspSettings.FINE_VOLUME_MAX_STEP -> "0.0 dB (Unity)"
        else -> String.format(Locale.US, "%.1f dB", proSettings.fineVolumeDb)
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(15.dp))
            .background(shyntaxGlassCardBrush(highlighted = enabled))
            .border(1.dp, shyntaxGlassBorderBrush(highlighted = enabled), RoundedCornerShape(15.dp))
            .padding(12.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                    Text(
                        text = "VOLUME HALUS IEM (100 LANGKAH)",
                        color = if (enabled) ShyntaxIce else ShyntaxText,
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 0.8.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = if (enabled) "Redaman aktif • Langkah $step/100 ($dbLabel)"
                        else "Nonaktif (default) • Hanya redaman, tidak pernah boost",
                        color = ShyntaxMuted,
                        fontSize = 10.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Switch(
                    checked = enabled,
                    onCheckedChange = { next ->
                        onUpdateProSettings(proSettings.copy(fineVolumeEnabled = next))
                    }
                )
            }

            if (enabled) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(34.dp)
                            .clip(RoundedCornerShape(9.dp))
                            .background(ShyntaxPanelRaised)
                            .border(1.dp, ShyntaxBorder, RoundedCornerShape(9.dp))
                            .clickable(enabled = step > 0) {
                                onUpdateProSettings(proSettings.copy(fineVolumeStep = (step - 1).coerceAtLeast(0)))
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(Icons.Default.Remove, "Turunkan 0.4 dB", tint = ShyntaxIce, modifier = Modifier.size(16.dp))
                    }
                    Slider(
                        value = step.toFloat(),
                        onValueChange = { v ->
                            onUpdateProSettings(
                                proSettings.copy(
                                    fineVolumeStep = v.roundToInt().coerceIn(0, KotlinProDspSettings.FINE_VOLUME_MAX_STEP)
                                )
                            )
                        },
                        valueRange = 0f..KotlinProDspSettings.FINE_VOLUME_MAX_STEP.toFloat(),
                        modifier = Modifier.weight(1f),
                        colors = SliderDefaults.colors(
                            thumbColor = ShyntaxText,
                            activeTrackColor = ShyntaxIce,
                            inactiveTrackColor = ShyntaxInactiveTrack
                        )
                    )
                    Box(
                        modifier = Modifier
                            .size(34.dp)
                            .clip(RoundedCornerShape(9.dp))
                            .background(ShyntaxPanelRaised)
                            .border(1.dp, ShyntaxBorder, RoundedCornerShape(9.dp))
                            .clickable(enabled = step < KotlinProDspSettings.FINE_VOLUME_MAX_STEP) {
                                onUpdateProSettings(
                                    proSettings.copy(
                                        fineVolumeStep = (step + 1).coerceAtMost(KotlinProDspSettings.FINE_VOLUME_MAX_STEP)
                                    )
                                )
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(Icons.Default.Add, "Naikkan 0.4 dB", tint = ShyntaxIce, modifier = Modifier.size(16.dp))
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("0,4 dB / langkah • Aman untuk IEM sensitif", color = ShyntaxMuted, fontSize = 9.5.sp)
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(ShyntaxPanelRaised)
                            .border(1.dp, ShyntaxBorder, RoundedCornerShape(8.dp))
                            .clickable {
                                onUpdateProSettings(proSettings.copy(fineVolumeStep = KotlinProDspSettings.FINE_VOLUME_MAX_STEP))
                            }
                            .padding(horizontal = 8.dp, vertical = 4.dp)
                    ) {
                        Text("Reset 0 dB", color = ShyntaxIce, fontSize = 10.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                    }
                }
            }
        }
    }
}
