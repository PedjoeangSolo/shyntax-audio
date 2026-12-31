package com.shyntax.audio

import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

private val eqFreqLabels31 = listOf(
    "20", "25", "31", "40", "50", "63", "80", "100", "125", "160",
    "200", "250", "315", "400", "500", "630", "800", "1k", "1.25k", "1.6k",
    "2k", "2.5k", "3.15k", "4k", "5k", "6.3k", "8k", "10k", "12.5k", "16k", "20k"
)
private val eqFreqLabels10 = listOf("31", "62", "125", "250", "500", "1k", "2k", "4k", "8k", "16k")

private val builtInPresets = listOf(
    "Flat", "Bass", "Rock", "Jazz", "Vocal", "Classical", "Pop", "Treble", "Electronic", "Acoustic"
)

private const val PARAM_FREQ_MIN = 40f
private const val PARAM_FREQ_MAX = 16000f

internal data class NumericEditRequest(
    val title: String,
    val subtitle: String,
    val unit: String,
    val initialValue: Float,
    val minValue: Float,
    val maxValue: Float,
    val quickDeltas: List<Float>,
    val resetValue: Float,
    val formatPattern: String = "%.1f",
    val onApply: (Float) -> Unit
)

private fun freqToLogFraction(freqHz: Float): Float {
    val clamped = freqHz.coerceIn(PARAM_FREQ_MIN, PARAM_FREQ_MAX)
    return (ln((clamped / PARAM_FREQ_MIN).toDouble()) / ln((PARAM_FREQ_MAX / PARAM_FREQ_MIN).toDouble()))
        .toFloat()
        .coerceIn(0f, 1f)
}

private fun logFractionToFreq(fraction: Float): Float {
    val f = fraction.coerceIn(0f, 1f).toDouble()
    return (PARAM_FREQ_MIN * (PARAM_FREQ_MAX / PARAM_FREQ_MIN).toDouble().pow(f))
        .toFloat()
        .coerceIn(PARAM_FREQ_MIN, PARAM_FREQ_MAX)
}

private fun formatFreqShort(hz: Float): String {
    return if (hz >= 1000f) {
        val k = hz / 1000f
        if (k >= 10f) String.format(Locale.US, "%.0fk", k)
        else String.format(Locale.US, "%.1fk", k)
    } else {
        "${hz.roundToInt()}Hz"
    }
}

private fun formatFreqFull(hz: Float): String {
    return if (hz >= 1000f) {
        String.format(Locale.US, "%.2f kHz", hz / 1000f)
    } else {
        "${hz.roundToInt()} Hz"
    }
}

private fun snapHalfDb(value: Float): Float {
    val snapped = (value * 2f).roundToInt() / 2f
    return if (abs(snapped) < 0.01f) 0f else snapped.coerceIn(-12f, 12f)
}

private fun formatDbCompact(value: Float): String {
    val rounded = (value * 10f).roundToInt() / 10f
    if (abs(rounded) < 0.05f) return "0.0"
    return String.format(Locale.US, "%+.1f", rounded)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EqualizerScreen(
    levels: List<Float>,
    enabled: Boolean,
    bandCount: Int,
    preamp: Float,
    bassBoost: Int,
    limiterEnabled: Boolean,
    onLimiterChange: (Boolean) -> Unit,
    onDismiss: () -> Unit,
    onEnabledChange: (Boolean) -> Unit,
    onBandCountChange: (Int) -> Unit,
    onBandChange: (Int, Float) -> Unit,
    onPreampChange: (Float) -> Unit,
    onBassBoostChange: (Int) -> Unit,
    onPreset: (String) -> Unit,
    onCustomPresetApply: (List<Float>) -> Unit,
    onParametricApply: (List<Float>, List<Float>, List<Float>) -> Unit,
    initialTab: Int = 0,
    bitPerfectUsbEnabled: Boolean = false,
    speed: Float,
    pitchSemitones: Int,
    onSpeedChange: (Float) -> Unit,
    onPitchChange: (Int) -> Unit,
    onResetPlayback: () -> Unit,
    dspBass: Int,
    dspTreble: Int,
    dspWidth: Int,
    dspLoudness: Int,
    reverb: ReverbSettings,
    onDspChange: (Int, Int, Int, Int) -> Unit,
    onReverbChange: (ReverbSettings) -> Unit,
    eqParametricActive: Boolean = false,
    parametricFrequencies: List<Float> = AudioEffectSettings.DEFAULT_PARAMETRIC_FREQUENCIES,
    parametricGains: List<Float> = AudioEffectSettings.DEFAULT_PARAMETRIC_GAINS,
    parametricQs: List<Float> = AudioEffectSettings.DEFAULT_PARAMETRIC_QS,
    parametricFilterTypes: List<RustFilterType> = AudioEffectSettings.DEFAULT_PARAMETRIC_FILTER_TYPES,
    onParametricApplyWithTypes: ((List<Float>, List<Float>, List<Float>, List<RustFilterType>) -> Unit)? = null,
    onAbSnapshotApply: ((EqAbSnapshot) -> Unit)? = null,
    dspCrossfeed: Int = 0,
    dspBalance: Float = 0f,
    dspMono: Boolean = false,
    dspDitherBits: Int = 0,
    onAudiophileDspChange: (Int, Float, Boolean, Int) -> Unit = { _, _, _, _ -> },
    onApplyImportedProfile: (ImportedEqProfile) -> Unit = {},
    bottomBar: @Composable () -> Unit = {}
) {
    val context = LocalContext.current
    val isDark = ShyntaxThemeState.palette.isDark
    val prefs = remember { context.getSharedPreferences("shyntax_eq_custom_presets", Context.MODE_PRIVATE) }
    var custom by remember {
        mutableStateOf(
            prefs.all.mapNotNull { e ->
                val v = (e.value as? String)?.split(",")?.mapNotNull { it.toFloatOrNull() }
                if (v != null && v.size == 31) e.key to v else null
            }.toMap()
        )
    }
    var customName by remember { mutableStateOf("") }
    var showSavePresetDialog by remember { mutableStateOf(false) }
    var showProfileSyncDialog by remember { mutableStateOf(false) }
    var showAutoEqCatalog by remember { mutableStateOf(false) }
    var autoPreampGuardEnabled by remember { mutableStateOf(EqHeadroomGuard.isEnabled(context)) }
    var menu by remember { mutableStateOf(false) }
    var tab by remember(initialTab) { mutableIntStateOf(initialTab.coerceIn(0, 3)) }
    var selected by remember { mutableStateOf("Flat") }
    var freq by remember(parametricFrequencies) { mutableStateOf(parametricFrequencies) }
    var gain by remember(parametricGains) { mutableStateOf(parametricGains) }
    var q by remember(parametricQs) { mutableStateOf(parametricQs) }
    var filterTypes by remember(parametricFilterTypes) { mutableStateOf(parametricFilterTypes) }
    var activeParamBand by remember { mutableIntStateOf(0) }
    var showCurveInfo by remember { mutableStateOf(false) }
    var numericEdit by remember { mutableStateOf<NumericEditRequest?>(null) }

    // Live A/B EQ comparison slots (Slot A starts with current curve, Slot B starts Flat)
    var activeAbSlot by remember { mutableIntStateOf(0) } // 0 = A, 1 = B
    var slotASnapshot by remember {
        mutableStateOf(
            EqAbSnapshot(
                graphicLevels = levels.toList(),
                preampDb = preamp,
                parametricActive = eqParametricActive,
                parametricFrequencies = parametricFrequencies.toList(),
                parametricGains = parametricGains.toList(),
                parametricQs = parametricQs.toList(),
                parametricFilterTypes = parametricFilterTypes.toList()
            )
        )
    }
    var slotBSnapshot by remember { mutableStateOf(EqAbSnapshot.FLAT) }

    fun captureCurrentAbSnapshot(): EqAbSnapshot = EqAbSnapshot(
        graphicLevels = levels.toList(),
        preampDb = preamp,
        parametricActive = eqParametricActive,
        parametricFrequencies = freq.toList(),
        parametricGains = gain.toList(),
        parametricQs = q.toList(),
        parametricFilterTypes = filterTypes.toList()
    )

    fun switchAbSlot(targetSlot: Int) {
        if (targetSlot == activeAbSlot) return
        val currentSnap = captureCurrentAbSnapshot()
        if (activeAbSlot == 0) slotASnapshot = currentSnap else slotBSnapshot = currentSnap
        activeAbSlot = targetSlot
        val loaded = if (targetSlot == 0) slotASnapshot else slotBSnapshot
        freq = loaded.parametricFrequencies
        gain = loaded.parametricGains
        q = loaded.parametricQs
        filterTypes = loaded.parametricFilterTypes
        if (onAbSnapshotApply != null) {
            onAbSnapshotApply(loaded)
        } else {
            onPreampChange(loaded.preampDb)
            if (loaded.parametricActive) {
                onParametricApplyWithTypes?.invoke(
                    loaded.parametricFrequencies,
                    loaded.parametricGains,
                    loaded.parametricQs,
                    loaded.parametricFilterTypes
                ) ?: onParametricApply(loaded.parametricFrequencies, loaded.parametricGains, loaded.parametricQs)
            } else {
                onCustomPresetApply(loaded.graphicLevels)
            }
        }
    }

    val dspStatus = DspRuntimeState.uiStatus
    val activeStreamRate = dspStatus.sampleRate.takeIf { it > 0 }
    val evalSampleRateHz = activeStreamRate ?: EqResponse.DEFAULT_SAMPLE_RATE_HZ

    // Chart tracks the tab currently being edited: Graphic on tab 0, local Parametric on tab 1,
    // and whichever mode is currently active on Tempo/DSP tabs.
    val displayedCurveMode = when (tab) {
        0 -> if (bandCount == 10) EqCurveMode.GRAPHIC_10 else EqCurveMode.GRAPHIC_31
        1 -> EqCurveMode.PARAMETRIC
        else -> when {
            eqParametricActive -> EqCurveMode.PARAMETRIC
            bandCount == 10 -> EqCurveMode.GRAPHIC_10
            else -> EqCurveMode.GRAPHIC_31
        }
    }
    val parametricHasUnappliedEdits = tab == 1 && (
        !eqParametricActive ||
            !floatListsClose(freq, parametricFrequencies) ||
            !floatListsClose(gain, parametricGains) ||
            !floatListsClose(q, parametricQs) ||
            filterTypes != parametricFilterTypes
        )
    val proDspSettings = ProDspController.state
    LaunchedEffect(context) {
        if (ProDspController.current().version == 1L) {
            ProDspController.initialize(context)
        }
    }
    val curveEqEnabled = if (tab == 1) true else enabled

    val responseCurve = remember(
        displayedCurveMode,
        curveEqEnabled,
        preamp,
        levels,
        freq,
        gain,
        q,
        filterTypes,
        parametricFrequencies,
        parametricGains,
        parametricQs,
        parametricFilterTypes,
        proDspSettings.proPeqEnabled,
        proDspSettings.parametricBands,
        bassBoost,
        dspTreble,
        evalSampleRateHz,
        tab
    ) {
        if (displayedCurveMode == EqCurveMode.PARAMETRIC && proDspSettings.proPeqEnabled) {
            EqResponse.computeProParametricCurve(
                eqEnabled = curveEqEnabled,
                preampDb = preamp,
                bands = proDspSettings.parametricBands,
                bassBoostPercent = bassBoost,
                trebleDb = dspTreble,
                sampleRateHz = evalSampleRateHz
            )
        } else {
            val paramFreqsForCurve = if (tab == 1) freq else parametricFrequencies
            val paramGainsForCurve = if (tab == 1) gain else parametricGains
            val paramQsForCurve = if (tab == 1) q else parametricQs
            val paramTypesForCurve = if (tab == 1) filterTypes else parametricFilterTypes
            EqResponse.computeCurve(
                mode = displayedCurveMode,
                eqEnabled = curveEqEnabled,
                preampDb = preamp,
                graphicLevelsDb = levels,
                parametricFrequenciesHz = paramFreqsForCurve,
                parametricGainsDb = paramGainsForCurve,
                parametricQs = paramQsForCurve,
                bassBoostPercent = bassBoost,
                trebleDb = dspTreble,
                sampleRateHz = evalSampleRateHz,
                parametricFilterTypes = paramTypesForCurve
            )
        }
    }

    val activeGraphicIndices = remember(bandCount) {
        if (bandCount == 31) (0 until 31).toList() else (0 until 10).map { it * 30 / 9 }
    }
    val autoPreampTarget = remember(
        enabled, eqParametricActive, bandCount, levels, freq, gain, q, filterTypes, dspTreble
    ) {
        EqHeadroomGuard.computeSafePreampDb(
            eqEnabled = enabled,
            parametricActive = eqParametricActive,
            bandCount = bandCount,
            graphicLevels = levels,
            parametricFrequencies = freq,
            parametricGains = gain,
            parametricQs = q,
            parametricFilterTypes = filterTypes,
            trebleDb = dspTreble
        )
    }
    val estimatedPeakDb = (-autoPreampTarget) + preamp
    val needsAutoPreamp = enabled && autoPreampTarget < -0.4f && estimatedPeakDb > 0.5f

    LaunchedEffect(autoPreampGuardEnabled, autoPreampTarget) {
        if (autoPreampGuardEnabled && abs(preamp - autoPreampTarget) >= 0.25f) {
            onPreampChange(autoPreampTarget)
        }
    }

    // Numeric value dialog for typing exact dB / Hz / Q values
    numericEdit?.let { req ->
        EqNumericValueDialog(
            request = req,
            onDismiss = { numericEdit = null }
        )
    }

    // Save custom preset dialog triggered by "Simpan" or "Kustom"
    if (showSavePresetDialog) {
        AlertDialog(
            onDismissRequest = { showSavePresetDialog = false },
            containerColor = ShyntaxPanel,
            title = {
                Text("Simpan Preset Equalizer", color = ShyntaxText, fontWeight = FontWeight.Bold)
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        "Beri nama untuk menyimpan kurva EQ saat ini agar bisa dipakai kembali kapan saja.",
                        color = ShyntaxMuted,
                        fontSize = 12.sp
                    )
                    OutlinedTextField(
                        value = customName,
                        onValueChange = { customName = it.take(24) },
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp),
                        placeholder = { Text("Contoh: IEM Bass Hangat", color = ShyntaxMuted, fontSize = 12.sp) },
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedContainerColor = ShyntaxPanelRaised,
                            unfocusedContainerColor = ShyntaxBackground,
                            focusedBorderColor = ShyntaxIce,
                            unfocusedBorderColor = ShyntaxBorder,
                            focusedTextColor = ShyntaxText,
                            unfocusedTextColor = ShyntaxText
                        ),
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (custom.isNotEmpty()) {
                        Text("Preset tersimpan (${custom.size})", color = ShyntaxMuted, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            custom.keys.sorted().forEach { name ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(ShyntaxPanelRaised)
                                        .clickable {
                                            selected = name
                                            onCustomPresetApply(custom[name] ?: List(31) { 0f })
                                            showSavePresetDialog = false
                                        }
                                        .padding(horizontal = 10.dp, vertical = 7.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(name, color = ShyntaxText, fontSize = 12.sp, modifier = Modifier.weight(1f))
                                    IconButton(
                                        onClick = {
                                            prefs.edit().remove(name).apply()
                                            custom = custom - name
                                            if (selected == name) selected = "Custom"
                                        },
                                        modifier = Modifier.size(26.dp)
                                    ) {
                                        Icon(Icons.Default.Delete, "Hapus $name", tint = ShyntaxDanger, modifier = Modifier.size(16.dp))
                                    }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    enabled = customName.isNotBlank(),
                    onClick = {
                        val name = customName.trim()
                        prefs.edit().putString(name, levels.take(31).joinToString(",")).apply()
                        custom = custom + (name to levels.take(31))
                        selected = name
                        customName = ""
                        showSavePresetDialog = false
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = ShyntaxIce, contentColor = ShyntaxOnIce)
                ) {
                    Text("Simpan", fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showSavePresetDialog = false }) {
                    Text("Tutup", color = ShyntaxMuted)
                }
            }
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(shyntaxScreenBackdropBrush())
            .testTag(ShyntaxTestTags.EQUALIZER_SCREEN)
    ) {
        // Black Ice Blue top bar: circular back, centered SHYNTAX AUDIO emblem, circular reset
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(38.dp)
                    .clip(CircleShape)
                    .background(shyntaxGlassCardBrush())
                    .border(1.dp, shyntaxGlassBorderBrush(), CircleShape)
                    .clickable(onClick = onDismiss)
                    .testTag(ShyntaxTestTags.EQUALIZER_BACK),
                contentAlignment = Alignment.Center
            ) {
                Icon(Icons.Default.ArrowBack, contentDescription = "Kembali", tint = ShyntaxText, modifier = Modifier.size(19.dp))
            }
            Row(
                modifier = Modifier.weight(1f),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically
            ) {
                ShyntaxBrandMark(size = 30.dp)
                Spacer(Modifier.width(8.dp))
                Column {
                    Text(
                        text = "SHYNTAX",
                        color = ShyntaxText,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Black,
                        letterSpacing = 1.6.sp,
                        maxLines = 1
                    )
                    Text(
                        text = "A U D I O",
                        color = ShyntaxIce,
                        fontSize = 9.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 2.6.sp,
                        maxLines = 1
                    )
                }
            }
            Box(
                modifier = Modifier
                    .size(38.dp)
                    .clip(CircleShape)
                    .background(shyntaxGlassCardBrush())
                    .border(1.dp, shyntaxGlassBorderBrush(), CircleShape)
                    .clickable {
                        when (tab) {
                            0 -> { selected = "Flat"; onPreset("Flat") }
                            1 -> {
                                freq = AudioEffectSettings.DEFAULT_PARAMETRIC_FREQUENCIES
                                gain = AudioEffectSettings.DEFAULT_PARAMETRIC_GAINS
                                q = AudioEffectSettings.DEFAULT_PARAMETRIC_QS
                            }
                            2 -> onResetPlayback()
                            else -> onDspChange(0, 0, 0, 0)
                        }
                    },
                contentAlignment = Alignment.Center
            ) {
                Icon(Icons.Default.Refresh, contentDescription = "Atur ulang", tint = ShyntaxIce, modifier = Modifier.size(19.dp))
            }
        }

        // Scrollable studio workspace
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 14.dp, vertical = 2.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // Hero row: Bold "Equalizer" + subtitle + "Aktif" toggle switch
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "Equalizer",
                            color = ShyntaxText,
                            fontSize = 23.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1
                        )
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(ShyntaxSelectedFill)
                                .border(1.dp, ShyntaxIce.copy(alpha = 0.4f), RoundedCornerShape(8.dp))
                                .padding(horizontal = 7.dp, vertical = 2.dp)
                        ) {
                            Text(
                                text = when {
                                    tab == 1 && proDspSettings.proPeqEnabled -> "10 Band"
                                    tab == 1 -> "5 Band"
                                    else -> "$bandCount Band"
                                },
                                color = ShyntaxIce,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1
                            )
                        }
                    }
                    Text(
                        text = "Kontrol nada, tempo & efek DSP",
                        color = ShyntaxMuted,
                        fontSize = 11.5.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Spacer(Modifier.width(8.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = if (enabled) "Aktif" else "Mati",
                        color = if (enabled) ShyntaxIce else ShyntaxMuted,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Switch(
                        checked = enabled,
                        onCheckedChange = onEnabledChange,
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

            // Segmented studio mode bar
            EqSegmentedTabs(
                selectedIndex = tab,
                onSelect = { tab = it }
            )

            if (tab == 0 || tab == 1) {
                EqAbCompareStrip(
                    activeSlot = activeAbSlot,
                    onSelectSlot = { switchAbSlot(it) },
                    onCopyToOther = {
                        val snap = captureCurrentAbSnapshot()
                        if (activeAbSlot == 0) {
                            slotASnapshot = snap
                            slotBSnapshot = snap
                        } else {
                            slotBSnapshot = snap
                            slotASnapshot = snap
                        }
                    }
                )
            }

            if (tab == 0) {
                // Row 1: Preset label + 10B/31B band switch + Kustom quick action
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Preset", color = ShyntaxText, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(9.dp))
                                .background(shyntaxGlassCardBrush())
                                .border(1.dp, shyntaxGlassBorderBrush(), RoundedCornerShape(9.dp))
                                .padding(2.dp)
                        ) {
                            Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                                listOf(10, 31).forEach { n ->
                                    val active = bandCount == n
                                    Box(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(7.dp))
                                            .background(if (active) ShyntaxSelectedFill else Color.Transparent)
                                            .clickable { onBandCountChange(n) }
                                            .padding(horizontal = 8.dp, vertical = 3.dp)
                                    ) {
                                        Text(
                                            text = "${n}B",
                                            color = if (active) ShyntaxIce else ShyntaxMuted,
                                            fontSize = 10.5.sp,
                                            fontWeight = FontWeight.Bold,
                                            maxLines = 1,
                                            softWrap = false
                                        )
                                    }
                                }
                            }
                        }
                    }
                    Text(
                        text = if (custom.isEmpty()) "Kustom" else "Kustom (${custom.size})",
                        color = ShyntaxIce,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.clickable {
                            if (custom.isEmpty()) showSavePresetDialog = true else menu = true
                        }
                    )
                }

                // Row 2: Scrollable Audiophile quick tools (Auto-Preamp Guard, Headphone AutoEQ, Sync / Bundle)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(
                                when {
                                    autoPreampGuardEnabled -> ShyntaxIce.copy(alpha = 0.20f)
                                    needsAutoPreamp -> ShyntaxWarning.copy(alpha = 0.14f)
                                    else -> ShyntaxPanelRaised
                                }
                            )
                            .border(
                                1.dp,
                                when {
                                    autoPreampGuardEnabled -> ShyntaxIce.copy(alpha = 0.65f)
                                    needsAutoPreamp -> ShyntaxWarning.copy(alpha = 0.45f)
                                    else -> ShyntaxBorder
                                },
                                RoundedCornerShape(8.dp)
                            )
                            .clickable {
                                val next = !autoPreampGuardEnabled
                                autoPreampGuardEnabled = next
                                EqHeadroomGuard.setEnabled(context, next)
                                if (next) onPreampChange(autoPreampTarget)
                            }
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        val tint = when {
                            autoPreampGuardEnabled -> ShyntaxIce
                            needsAutoPreamp -> ShyntaxWarning
                            else -> ShyntaxMuted
                        }
                        Icon(Icons.Default.Bolt, null, tint = tint, modifier = Modifier.size(12.dp))
                        Text(
                            if (autoPreampGuardEnabled) "Auto-Preamp ON" else "Auto-Preamp",
                            color = tint,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                    Text(
                        text = "Headphone (AutoEQ)",
                        color = ShyntaxIce,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(ShyntaxIce.copy(alpha = 0.14f))
                            .border(1.dp, ShyntaxIce.copy(alpha = 0.45f), RoundedCornerShape(8.dp))
                            .clickable { showAutoEqCatalog = true }
                            .padding(horizontal = 9.dp, vertical = 4.dp)
                    )
                    Text(
                        text = "Sync / Bundel",
                        color = ShyntaxIce,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(ShyntaxIce.copy(alpha = 0.14f))
                            .border(1.dp, ShyntaxIce.copy(alpha = 0.45f), RoundedCornerShape(8.dp))
                            .clickable { showProfileSyncDialog = true }
                            .padding(horizontal = 9.dp, vertical = 4.dp)
                    )
                }

                // Glowing preset pills row (matching Black Ice Blue mockup)
                Box {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        builtInPresets.forEach { name ->
                            val isSel = selected == name
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(
                                        if (isSel) shyntaxIceGlowBrush() else shyntaxGlassCardBrush()
                                    )
                                    .border(
                                        1.dp,
                                        if (isSel) Brush.linearGradient(listOf(Color.White.copy(alpha = 0.55f), ShyntaxIce))
                                        else shyntaxGlassBorderBrush(),
                                        RoundedCornerShape(12.dp)
                                    )
                                    .clickable { selected = name; onPreset(name) }
                                    .padding(horizontal = 14.dp, vertical = 8.dp)
                            ) {
                                Text(
                                    text = name,
                                    color = if (isSel) ShyntaxOnIce else ShyntaxText,
                                    fontSize = 12.sp,
                                    fontWeight = if (isSel) FontWeight.Bold else FontWeight.Medium,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }
                        if (custom.isNotEmpty()) {
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(
                                        if (custom.containsKey(selected)) shyntaxIceGlowBrush() else shyntaxGlassCardBrush()
                                    )
                                    .border(1.dp, shyntaxGlassBorderBrush(highlighted = custom.containsKey(selected)), RoundedCornerShape(12.dp))
                                    .clickable { menu = true }
                                    .padding(horizontal = 12.dp, vertical = 8.dp)
                            ) {
                                Text(
                                    text = "Preset saya ▾",
                                    color = if (custom.containsKey(selected)) ShyntaxOnIce else ShyntaxIce,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1
                                )
                            }
                        }
                    }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        custom.keys.sorted().forEach { name ->
                            DropdownMenuItem(
                                text = {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text(name, modifier = Modifier.weight(1f))
                                        IconButton(
                                            onClick = {
                                                prefs.edit().remove(name).apply()
                                                custom = custom - name
                                                if (selected == name) selected = "Custom"
                                                if (custom.isEmpty()) menu = false
                                            },
                                            modifier = Modifier.size(28.dp)
                                        ) {
                                            Icon(Icons.Default.Delete, "Hapus preset", tint = ShyntaxDanger, modifier = Modifier.size(16.dp))
                                        }
                                    }
                                },
                                onClick = {
                                    menu = false
                                    selected = name
                                    onCustomPresetApply(custom[name] ?: List(31) { 0f })
                                }
                            )
                        }
                        DropdownMenuItem(
                            text = { Text("+ Simpan preset baru…", color = ShyntaxIce, fontWeight = FontWeight.SemiBold) },
                            onClick = { menu = false; showSavePresetDialog = true }
                        )
                    }
                }
            }

            // Glowing Frequency Response Curve Card with tappable Preamp numeric pill
            EqResponseChartCard(
                curve = responseCurve,
                effectiveMode = dspStatus.effectiveMode,
                fallbackActive = dspStatus.fallbackActive,
                hasActiveStreamRate = activeStreamRate != null,
                parametricUnappliedPreview = parametricHasUnappliedEdits,
                preampDb = preamp,
                onPreampPillClick = {
                    numericEdit = NumericEditRequest(
                        title = "Atur Preamp",
                        subtitle = "Penguatan utama sebelum filter EQ (-12.0 s/d +12.0 dB)",
                        unit = "dB",
                        initialValue = preamp,
                        minValue = -12f,
                        maxValue = 12f,
                        quickDeltas = listOf(-2f, -0.5f, 0.5f, 2f),
                        resetValue = 0f,
                        onApply = { onPreampChange(it.coerceIn(-12f, 12f)) }
                    )
                },
                parametricBands = if (tab == 1) freq else emptyList(),
                selectedParamBand = activeParamBand,
                showDetails = showCurveInfo,
                onToggleDetails = { showCurveInfo = !showCurveInfo }
            )

            if (tab == 0) {
                // Glowing Graphic EQ Fader Console with numeric typing on EVERY bar
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(18.dp))
                        .background(shyntaxGlassCardBrush())
                        .border(1.dp, shyntaxGlassBorderBrush(), RoundedCornerShape(18.dp))
                        .padding(vertical = 12.dp)
                        .alpha(if (enabled) 1f else 0.58f)
                ) {
                    Column {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "GRAPHIC EQ • $bandCount BAND",
                                color = ShyntaxText,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 1.1.sp
                            )
                            Text(
                                text = "Ketuk angka = ketik dB • 2× bar = 0",
                                color = ShyntaxIce.copy(alpha = 0.85f),
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1
                            )
                        }
                        Spacer(Modifier.height(8.dp))
                        BoxWithConstraints(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 6.dp)
                        ) {
                            val faderWidth = if (bandCount == 10) {
                                ((maxWidth - 18.dp) / 10).coerceAtLeast(36.dp)
                            } else {
                                44.dp
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                activeGraphicIndices.forEachIndexed { i, source ->
                                    val bandLabel = if (bandCount == 31) eqFreqLabels31[i] else eqFreqLabels10[i]
                                    val bandValue = levels.getOrElse(source) { 0f }
                                    VerticalEqFader(
                                        value = bandValue,
                                        label = bandLabel,
                                        width = faderWidth,
                                        numberTestTag = "eq_band_number_$i",
                                        onValueChange = { next ->
                                            selected = "Custom"
                                            onBandChange(source, next)
                                        },
                                        onEditNumberClick = {
                                            numericEdit = NumericEditRequest(
                                                title = "Atur Band $bandLabel Hz",
                                                subtitle = "Ketik angka gain presisi (-12.0 s/d +12.0 dB)",
                                                unit = "dB",
                                                initialValue = bandValue,
                                                minValue = -12f,
                                                maxValue = 12f,
                                                quickDeltas = listOf(-2f, -0.5f, 0.5f, 2f),
                                                resetValue = 0f,
                                                onApply = { typed ->
                                                    selected = "Custom"
                                                    onBandChange(source, typed.coerceIn(-12f, 12f))
                                                }
                                            )
                                        }
                                    )
                                }
                            }
                        }
                    }
                }

                // Bottom action pair matching mockup #3: "Atur Ulang" + glowing "✓ Simpan"
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(shyntaxGlassCardBrush())
                            .border(1.dp, shyntaxGlassBorderBrush(), RoundedCornerShape(14.dp))
                            .clickable {
                                selected = "Flat"
                                onPreset("Flat")
                                onPreampChange(0f)
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(Icons.Default.Refresh, null, tint = ShyntaxText, modifier = Modifier.size(18.dp))
                            Text("Atur Ulang", color = ShyntaxText, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(shyntaxIceGlowBrush())
                            .border(
                                1.dp,
                                Brush.linearGradient(listOf(Color.White.copy(alpha = 0.5f), ShyntaxIce)),
                                RoundedCornerShape(14.dp)
                            )
                            .clickable { showSavePresetDialog = true },
                        contentAlignment = Alignment.Center
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(Icons.Default.Check, null, tint = ShyntaxOnIce, modifier = Modifier.size(18.dp))
                            Text("Simpan", color = ShyntaxOnIce, fontSize = 13.5.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }

                // Preamp, Bass Boost & Limiter Studio Card
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(18.dp))
                        .background(shyntaxGlassCardBrush())
                        .border(1.dp, shyntaxGlassBorderBrush(), RoundedCornerShape(18.dp))
                        .padding(14.dp)
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("PREAMP", color = ShyntaxText, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.1.sp)
                            Text(
                                text = String.format(Locale.US, "%+.1f dB", preamp),
                                color = if (estimatedPeakDb > 0.5f && enabled) ShyntaxWarning else ShyntaxIce,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(7.dp))
                                    .background(ShyntaxPanelRaised)
                                    .border(1.dp, ShyntaxBorder, RoundedCornerShape(7.dp))
                                    .clickable {
                                        numericEdit = NumericEditRequest(
                                            title = "Atur Preamp",
                                            subtitle = "Ketik angka gain preamp (-12.0 s/d +12.0 dB)",
                                            unit = "dB",
                                            initialValue = preamp,
                                            minValue = -12f,
                                            maxValue = 12f,
                                            quickDeltas = listOf(-2f, -0.5f, 0.5f, 2f),
                                            resetValue = 0f,
                                            onApply = { onPreampChange(it.coerceIn(-12f, 12f)) }
                                        )
                                    }
                                    .padding(horizontal = 8.dp, vertical = 3.dp)
                            )
                        }
                        ShyntaxAudioSlider(
                            value = preamp,
                            onValueChange = { onPreampChange(snapHalfDb(it)) },
                            valueRange = -12f..12f,
                            centerOrigin = true
                        )
                        if (needsAutoPreamp) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(ShyntaxWarning.copy(alpha = 0.12f))
                                    .border(1.dp, ShyntaxWarning.copy(alpha = 0.35f), RoundedCornerShape(10.dp))
                                    .clickable { onPreampChange(snapHalfDb(autoPreampTarget)) }
                                    .padding(horizontal = 10.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = String.format(
                                        Locale.US,
                                        "Puncak +%.1f dB — ketuk untuk Auto-Preamp %.1f dB",
                                        estimatedPeakDb,
                                        snapHalfDb(autoPreampTarget)
                                    ),
                                    color = ShyntaxWarning,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Medium
                                )
                            }
                        }

                        HorizontalDivider(color = ShyntaxBorder.copy(alpha = 0.55f))

                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("BASS BOOST", color = ShyntaxText, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.1.sp)
                            Text("$bassBoost%", color = ShyntaxIce, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        }
                        ShyntaxAudioSlider(
                            value = bassBoost.toFloat(),
                            onValueChange = { onBassBoostChange(it.roundToInt()) },
                            valueRange = 0f..100f
                        )

                        HorizontalDivider(color = ShyntaxBorder.copy(alpha = 0.55f))

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                                Text("LIMITER", color = ShyntaxText, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.1.sp)
                                Text(
                                    if (limiterEnabled) "Proteksi puncak -1 dBFS aktif" else "Proteksi puncak nonaktif",
                                    color = ShyntaxMuted,
                                    fontSize = 12.sp
                                )
                            }
                            Switch(checked = limiterEnabled, onCheckedChange = onLimiterChange)
                        }
                    }
                }
            } else if (tab == 1) {
                if (proDspSettings.proPeqEnabled) {
                    ProParametricModeBar(
                        proEnabled = true,
                        onTogglePro = { enablePro ->
                            ProDspController.update(context, proDspSettings.copy(proPeqEnabled = enablePro))
                        }
                    )
                    ProParametric10BandEditor(
                        proSettings = proDspSettings,
                        onUpdateProSettings = { next ->
                            ProDspController.update(context, next)
                            if (!eqParametricActive) {
                                if (onParametricApplyWithTypes != null) {
                                    onParametricApplyWithTypes(freq, gain, q, filterTypes)
                                } else {
                                    onParametricApply(freq, gain, q)
                                }
                            }
                            if (!enabled) onEnabledChange(true)
                        },
                        onRequestNumericEdit = { numericEdit = it },
                        currentPreampDb = preamp,
                        onApplyPreampDb = { onPreampChange(it.coerceIn(-12f, 12f)) }
                    )
                } else {
                val safeBand = activeParamBand.coerceIn(0, (freq.size - 1).coerceAtLeast(0))

                // 5-band interactive selector strip
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    freq.indices.forEach { i ->
                        val isSel = i == safeBand
                        val g = gain[i]
                        val hasGain = abs(g) >= 0.05f
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(13.dp))
                                .background(shyntaxGlassCardBrush(highlighted = isSel))
                                .border(
                                    1.dp,
                                    shyntaxGlassBorderBrush(highlighted = isSel || hasGain),
                                    RoundedCornerShape(13.dp)
                                )
                                .clickable { activeParamBand = i }
                                .padding(vertical = 8.dp, horizontal = 4.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                Text(
                                    text = "B${i + 1} • ${peqFilterShortLabel(filterTypes.getOrElse(i) { RustFilterType.PEAKING })}",
                                    color = if (isSel) ShyntaxIce else ShyntaxMuted,
                                    fontSize = 9.5.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    softWrap = false
                                )
                                Text(
                                    text = formatFreqShort(freq[i]),
                                    color = ShyntaxText,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    softWrap = false
                                )
                                Text(
                                    text = "${formatDbCompact(g)} dB",
                                    color = if (hasGain) ShyntaxIce else ShyntaxMuted,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }
                    }
                }

                // Focused active band editor with LOGARITHMIC frequency control + numeric typing
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(18.dp))
                        .background(shyntaxGlassCardBrush())
                        .border(1.dp, shyntaxGlassBorderBrush(), RoundedCornerShape(18.dp))
                        .padding(14.dp)
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        val activeType = filterTypes.getOrElse(safeBand) { RustFilterType.PEAKING }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column {
                                Text(
                                    text = "BAND ${safeBand + 1} • ${peqFilterFullLabel(activeType)}",
                                    color = ShyntaxIce,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    letterSpacing = 1.2.sp
                                )
                                Text(
                                    text = "${formatFreqFull(freq[safeBand])}  •  ${formatDbCompact(gain[safeBand])} dB  •  Q ${String.format(Locale.US, "%.1f", q[safeBand])}",
                                    color = ShyntaxText,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                            Text(
                                text = "Reset Band",
                                color = ShyntaxIce,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(ShyntaxPanelRaised)
                                    .clickable {
                                        val defFreq = AudioEffectSettings.DEFAULT_PARAMETRIC_FREQUENCIES.getOrElse(safeBand) { 1000f }
                                        val defQ = AudioEffectSettings.DEFAULT_PARAMETRIC_QS.getOrElse(safeBand) { 1.4f }
                                        freq = freq.toMutableList().also { it[safeBand] = defFreq }
                                        gain = gain.toMutableList().also { it[safeBand] = 0f }
                                        q = q.toMutableList().also { it[safeBand] = defQ }
                                        filterTypes = filterTypes.toMutableList().also { it[safeBand] = RustFilterType.PEAKING }
                                    }
                                    .padding(horizontal = 8.dp, vertical = 5.dp)
                            )
                        }

                        // Filter topology selector (PK / LSC / HSC / LPF / HPF) + Pro 10-Band toggle pill
                        ParametricFilterTypeRow(
                            selected = activeType,
                            onSelect = { nextType ->
                                filterTypes = filterTypes.toMutableList().also { it[safeBand] = nextType }
                            },
                            onEnablePro10Band = {
                                ProDspController.update(context, proDspSettings.copy(proPeqEnabled = true))
                                if (onParametricApplyWithTypes != null) {
                                    onParametricApplyWithTypes(freq, gain, q, filterTypes)
                                } else {
                                    onParametricApply(freq, gain, q)
                                }
                                onEnabledChange(true)
                            }
                        )

                        // Logarithmic Frequency slider + tappable numeric pill
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("FREKUENSI (LOG)", color = ShyntaxMuted, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                    StepIconButton(Icons.Default.Remove, "Turunkan frekuensi") {
                                        val next = (freq[safeBand] * 0.94f).coerceIn(PARAM_FREQ_MIN, PARAM_FREQ_MAX)
                                        freq = freq.toMutableList().also { it[safeBand] = next }
                                    }
                                    Text(
                                        text = formatFreqFull(freq[safeBand]),
                                        color = ShyntaxIce,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Bold,
                                        textAlign = TextAlign.Center,
                                        modifier = Modifier
                                            .widthIn(min = 72.dp)
                                            .clip(RoundedCornerShape(7.dp))
                                            .background(ShyntaxPanelRaised)
                                            .border(1.dp, ShyntaxBorder, RoundedCornerShape(7.dp))
                                            .clickable {
                                                numericEdit = NumericEditRequest(
                                                    title = "Frekuensi Band ${safeBand + 1}",
                                                    subtitle = "Ketik frekuensi dalam Hz (40 s/d 16000 Hz)",
                                                    unit = "Hz",
                                                    initialValue = freq[safeBand],
                                                    minValue = PARAM_FREQ_MIN,
                                                    maxValue = PARAM_FREQ_MAX,
                                                    quickDeltas = listOf(-100f, -10f, 10f, 100f),
                                                    resetValue = AudioEffectSettings.DEFAULT_PARAMETRIC_FREQUENCIES.getOrElse(safeBand) { 1000f },
                                                    formatPattern = "%.0f",
                                                    onApply = { v -> freq = freq.toMutableList().also { it[safeBand] = v } }
                                                )
                                            }
                                            .padding(horizontal = 6.dp, vertical = 3.dp)
                                    )
                                    StepIconButton(Icons.Default.Add, "Naikkan frekuensi") {
                                        val next = (freq[safeBand] * 1.06f).coerceIn(PARAM_FREQ_MIN, PARAM_FREQ_MAX)
                                        freq = freq.toMutableList().also { it[safeBand] = next }
                                    }
                                }
                            }
                            ShyntaxAudioSlider(
                                value = freqToLogFraction(freq[safeBand]),
                                onValueChange = { frac ->
                                    val nextHz = logFractionToFreq(frac)
                                    freq = freq.toMutableList().also { it[safeBand] = nextHz }
                                },
                                valueRange = 0f..1f
                            )
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text("40 Hz", color = ShyntaxMuted, fontSize = 10.sp)
                                Text("250 Hz", color = ShyntaxMuted, fontSize = 10.sp)
                                Text("1.6 kHz", color = ShyntaxMuted, fontSize = 10.sp)
                                Text("16 kHz", color = ShyntaxMuted, fontSize = 10.sp)
                            }
                        }

                        // Gain slider + tappable numeric pill
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("GAIN", color = ShyntaxMuted, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                    StepIconButton(Icons.Default.Remove, "Turunkan gain") {
                                        val next = snapHalfDb(gain[safeBand] - 0.5f)
                                        gain = gain.toMutableList().also { it[safeBand] = next }
                                    }
                                    Text(
                                        text = "${formatDbCompact(gain[safeBand])} dB",
                                        color = ShyntaxIce,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Bold,
                                        textAlign = TextAlign.Center,
                                        modifier = Modifier
                                            .widthIn(min = 72.dp)
                                            .clip(RoundedCornerShape(7.dp))
                                            .background(ShyntaxPanelRaised)
                                            .border(1.dp, ShyntaxBorder, RoundedCornerShape(7.dp))
                                            .clickable {
                                                numericEdit = NumericEditRequest(
                                                    title = "Gain Band ${safeBand + 1}",
                                                    subtitle = "Ketik gain dalam dB (-12.0 s/d +12.0 dB)",
                                                    unit = "dB",
                                                    initialValue = gain[safeBand],
                                                    minValue = -12f,
                                                    maxValue = 12f,
                                                    quickDeltas = listOf(-2f, -0.5f, 0.5f, 2f),
                                                    resetValue = 0f,
                                                    onApply = { v -> gain = gain.toMutableList().also { it[safeBand] = v } }
                                                )
                                            }
                                            .padding(horizontal = 6.dp, vertical = 3.dp)
                                    )
                                    StepIconButton(Icons.Default.Add, "Naikkan gain") {
                                        val next = snapHalfDb(gain[safeBand] + 0.5f)
                                        gain = gain.toMutableList().also { it[safeBand] = next }
                                    }
                                }
                            }
                            ShyntaxAudioSlider(
                                value = gain[safeBand],
                                onValueChange = { v ->
                                    gain = gain.toMutableList().also { it[safeBand] = snapHalfDb(v) }
                                },
                                valueRange = -12f..12f,
                                centerOrigin = true
                            )
                        }

                        // Q factor slider + tappable numeric pill
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            val qVal = q[safeBand]
                            val qDesc = when {
                                qVal < 0.85f -> "Lebar"
                                qVal <= 2.0f -> "Sedang"
                                else -> "Sempit"
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("LEBAR PITA (Q)", color = ShyntaxMuted, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
                                Text(
                                    text = "$qDesc • Q ${String.format(Locale.US, "%.1f", qVal)}",
                                    color = ShyntaxIce,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(7.dp))
                                        .background(ShyntaxPanelRaised)
                                        .border(1.dp, ShyntaxBorder, RoundedCornerShape(7.dp))
                                        .clickable {
                                            numericEdit = NumericEditRequest(
                                                title = "Lebar Pita Q • Band ${safeBand + 1}",
                                                subtitle = "Ketik nilai Q (0.3 lebar s/d 4.0 sempit)",
                                                unit = "Q",
                                                initialValue = qVal,
                                                minValue = 0.3f,
                                                maxValue = 4.0f,
                                                quickDeltas = listOf(-0.5f, -0.1f, 0.1f, 0.5f),
                                                resetValue = AudioEffectSettings.DEFAULT_PARAMETRIC_QS.getOrElse(safeBand) { 1.4f },
                                                onApply = { v -> q = q.toMutableList().also { it[safeBand] = v } }
                                            )
                                        }
                                        .padding(horizontal = 8.dp, vertical = 3.dp)
                                )
                            }
                            ShyntaxAudioSlider(
                                value = qVal,
                                onValueChange = { v ->
                                    val snappedQ = (v * 10f).roundToInt() / 10f
                                    q = q.toMutableList().also { it[safeBand] = snappedQ.coerceIn(0.3f, 4f) }
                                },
                                valueRange = 0.3f..4f
                            )
                        }
                    }
                }

                // Apply & Reset row
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .height(48.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(shyntaxGlassCardBrush())
                            .border(1.dp, shyntaxGlassBorderBrush(), RoundedCornerShape(14.dp))
                            .clickable {
                                freq = AudioEffectSettings.DEFAULT_PARAMETRIC_FREQUENCIES
                                gain = AudioEffectSettings.DEFAULT_PARAMETRIC_GAINS
                                q = AudioEffectSettings.DEFAULT_PARAMETRIC_QS
                                filterTypes = AudioEffectSettings.DEFAULT_PARAMETRIC_FILTER_TYPES
                            }
                            .padding(horizontal = 16.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text("Reset", color = ShyntaxText, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                    }
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(shyntaxIceGlowBrush())
                            .clickable {
                                if (onParametricApplyWithTypes != null) {
                                    onParametricApplyWithTypes(freq, gain, q, filterTypes)
                                } else {
                                    onParametricApply(freq, gain, q)
                                }
                                onEnabledChange(true)
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Icon(Icons.Default.Check, null, tint = ShyntaxOnIce, modifier = Modifier.size(16.dp))
                            Text(
                                text = if (parametricHasUnappliedEdits) "TERAPKAN PARAMETRIC EQ" else "PARAMETRIC EQ AKTIF",
                                color = ShyntaxOnIce,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
                }
            } else if (tab == 2 && bitPerfectUsbEnabled) {
                ShyntaxNoticeBanner(
                    title = "Tempo 1× • Pitch 0",
                    message = "Matikan Bit-Perfect USB di Mesin Suara untuk memulihkan dan mengubah tempo serta pitch.",
                    isWarning = false
                )
            } else if (tab == 2) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(18.dp))
                        .background(shyntaxGlassCardBrush())
                        .border(1.dp, shyntaxGlassBorderBrush(), RoundedCornerShape(18.dp))
                        .padding(14.dp)
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text("TEMPO / KECEPATAN", color = ShyntaxText, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.1.sp)
                            Text(String.format(Locale.US, "%.2f×", speed), color = ShyntaxIce, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                        }
                        ShyntaxAudioSlider(
                            value = speed,
                            onValueChange = { onSpeedChange(((it * 20f).roundToInt() / 20f).coerceIn(0.5f, 2f)) },
                            valueRange = 0.5f..2f
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            listOf(0.75f, 0.85f, 1.0f, 1.15f, 1.25f, 1.5f).forEach { presetSpeed ->
                                val isSel = abs(speed - presetSpeed) < 0.02f
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(999.dp))
                                        .background(if (isSel) shyntaxIceGlowBrush() else shyntaxGlassCardBrush())
                                        .border(1.dp, shyntaxGlassBorderBrush(highlighted = isSel), RoundedCornerShape(999.dp))
                                        .clickable { onSpeedChange(presetSpeed) }
                                        .padding(horizontal = 11.dp, vertical = 6.dp)
                                ) {
                                    Text(
                                        text = String.format(Locale.US, "%.2g×", presetSpeed),
                                        color = if (isSel) ShyntaxOnIce else ShyntaxText,
                                        fontSize = 11.sp,
                                        fontWeight = if (isSel) FontWeight.Bold else FontWeight.Medium
                                    )
                                }
                            }
                        }

                        HorizontalDivider(color = ShyntaxBorder.copy(alpha = 0.55f))

                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text("PITCH", color = ShyntaxText, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.1.sp)
                            Text(
                                text = "${if (pitchSemitones > 0) "+" else ""}$pitchSemitones semitone",
                                color = ShyntaxIce,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                        ShyntaxAudioSlider(
                            value = pitchSemitones.toFloat(),
                            onValueChange = { onPitchChange(it.roundToInt().coerceIn(-12, 12)) },
                            valueRange = -12f..12f,
                            centerOrigin = true
                        )
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf(-2, -1, 0, 1, 2).forEach { semi ->
                                val isSel = pitchSemitones == semi
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(RoundedCornerShape(999.dp))
                                        .background(if (isSel) shyntaxIceGlowBrush() else shyntaxGlassCardBrush())
                                        .border(1.dp, shyntaxGlassBorderBrush(highlighted = isSel), RoundedCornerShape(999.dp))
                                        .clickable { onPitchChange(semi) }
                                        .padding(vertical = 6.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = if (semi > 0) "+$semi" else "$semi",
                                        color = if (isSel) ShyntaxOnIce else ShyntaxText,
                                        fontSize = 11.5.sp,
                                        fontWeight = if (isSel) FontWeight.Bold else FontWeight.Medium
                                    )
                                }
                            }
                        }

                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(44.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(shyntaxGlassCardBrush())
                                .border(1.dp, shyntaxGlassBorderBrush(), RoundedCornerShape(12.dp))
                                .clickable(onClick = onResetPlayback),
                            contentAlignment = Alignment.Center
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Icon(Icons.Default.Refresh, null, tint = ShyntaxIce, modifier = Modifier.size(16.dp))
                                Text("RESET TEMPO & PITCH", color = ShyntaxIce, fontSize = 11.5.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                        Text(
                            text = "Tempo dan pitch diproses oleh Media3. Kualitas time-stretch bergantung pada codec dan perangkat.",
                            color = ShyntaxMuted,
                            fontSize = 11.5.sp
                        )
                    }
                }
            } else {
                var dspB by remember(dspBass) { mutableFloatStateOf(dspBass.toFloat()) }
                var dspT by remember(dspTreble) { mutableFloatStateOf(dspTreble.toFloat()) }
                var dspW by remember(dspWidth) { mutableFloatStateOf(dspWidth.toFloat()) }
                var dspL by remember(dspLoudness) { mutableFloatStateOf(dspLoudness.toFloat()) }

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(18.dp))
                        .background(shyntaxGlassCardBrush())
                        .border(1.dp, shyntaxGlassBorderBrush(), RoundedCornerShape(18.dp))
                        .padding(14.dp)
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("BASS BOOST", color = ShyntaxText, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.1.sp)
                            Text("${dspB.roundToInt()}%", color = ShyntaxIce, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        }
                        ShyntaxAudioSlider(value = dspB, onValueChange = { dspB = it }, valueRange = 0f..100f)

                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("TREBLE", color = ShyntaxText, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.1.sp)
                            Text(String.format(Locale.US, "%+d dB", dspT.roundToInt()), color = ShyntaxIce, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        }
                        ShyntaxAudioSlider(value = dspT, onValueChange = { dspT = it }, valueRange = -12f..12f, centerOrigin = true)

                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("STEREO WIDTH", color = ShyntaxText, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.1.sp)
                            Text("${dspW.roundToInt()}%", color = ShyntaxIce, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        }
                        ShyntaxAudioSlider(value = dspW, onValueChange = { dspW = it }, valueRange = 0f..100f)

                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("LOUDNESS ENHANCER", color = ShyntaxText, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.1.sp)
                            Text("${dspL.roundToInt()} mB", color = ShyntaxIce, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        }
                        ShyntaxAudioSlider(
                            value = dspL,
                            onValueChange = { dspL = ((it / 50f).roundToInt() * 50f).coerceIn(0f, 1000f) },
                            valueRange = 0f..1000f
                        )

                        Text(dspStatus.dspPanelStatusNote, color = ShyntaxMuted, fontSize = 11.5.sp)

                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Box(
                                modifier = Modifier
                                    .height(48.dp)
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(shyntaxGlassCardBrush())
                                    .border(1.dp, shyntaxGlassBorderBrush(), RoundedCornerShape(14.dp))
                                    .clickable {
                                        dspB = 0f; dspT = 0f; dspW = 0f; dspL = 0f
                                        onDspChange(0, 0, 0, 0)
                                    }
                                    .padding(horizontal = 16.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text("Reset", color = ShyntaxText, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                            }
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(shyntaxIceGlowBrush())
                                    .clickable { onDspChange(dspB.roundToInt(), dspT.roundToInt(), dspW.roundToInt(), dspL.roundToInt()) },
                                contentAlignment = Alignment.Center
                            ) {
                                Text("TERAPKAN DSP", color = ShyntaxOnIce, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }
                MultibandCompressorCard(
                    proSettings = proDspSettings,
                    onUpdateProSettings = { next -> ProDspController.update(context, next) }
                )
                ConvolverFirCard(
                    proSettings = proDspSettings,
                    onUpdateProSettings = { next -> ProDspController.update(context, next) }
                )
                HarmonicWarmthAndDitherCard(
                    proSettings = proDspSettings,
                    onUpdateProSettings = { next -> ProDspController.update(context, next) }
                )
                AudiophileDspCard(
                    crossfeed = dspCrossfeed,
                    crossfeedPreset = proDspSettings.crossfeedPreset,
                    balance = dspBalance,
                    mono = dspMono,
                    ditherBits = dspDitherBits,
                    onCrossfeedPresetChange = { preset ->
                        ProDspController.update(context, proDspSettings.copy(crossfeedPreset = preset))
                    },
                    onApply = onAudiophileDspChange
                )
                ProPrecisionAndOversamplingCard(
                    proSettings = proDspSettings,
                    onUpdateProSettings = { next -> ProDspController.update(context, next) }
                )
                StudioMeterPhaseAndFineVolumeCard(
                    proSettings = proDspSettings,
                    bitPerfectEnabled = bitPerfectUsbEnabled || BitPerfectUsbController.isEnabled,
                    onUpdateProSettings = { next -> ProDspController.update(context, next) }
                )
                ReverbPanel(reverb = reverb, onReverbChange = onReverbChange)
            }

            Spacer(Modifier.height(8.dp))
        }

        // Full-width edge-to-edge bottom navigation + mini-player dock
        bottomBar()
    }

    if (showProfileSyncDialog) {
        val currentSnapshot = AudioEffectSettings(
            bass = dspBass,
            treble = dspTreble,
            width = dspWidth,
            loudness = dspLoudness,
            crossfeed = dspCrossfeed,
            balance = dspBalance,
            mono = dspMono,
            ditherBits = dspDitherBits,
            reverb = reverb,
            eqEnabled = enabled,
            eqBandCount = bandCount,
            eqPreamp = preamp,
            eqLevels = levels,
            eqParametricActive = eqParametricActive,
            parametricFrequencies = parametricFrequencies,
            parametricGains = parametricGains,
            parametricQs = parametricQs,
            parametricFilterTypes = parametricFilterTypes
        )
        EqProfileSyncDialog(
            profileName = selected,
            currentSettings = currentSnapshot,
            limiterEnabled = limiterEnabled,
            customPresets = custom,
            onApplyProfile = { imported ->
                selected = imported.name
                onApplyImportedProfile(imported)
                showProfileSyncDialog = false
            },
            onImportBundlePresets = { importedList ->
                val editor = prefs.edit()
                val updated = custom.toMutableMap()
                importedList.forEach { item ->
                    val safeLevels = item.settings.eqLevels.take(31)
                    if (safeLevels.size == 31) {
                        editor.putString(item.name, safeLevels.joinToString(","))
                        updated[item.name] = safeLevels
                    }
                }
                editor.apply()
                custom = updated
                importedList.firstOrNull()?.let { first ->
                    selected = first.name
                    onApplyImportedProfile(first)
                }
                showProfileSyncDialog = false
            },
            onDismiss = { showProfileSyncDialog = false }
        )
    }

    if (showAutoEqCatalog) {
        val currentBase = AudioEffectSettings(
            bass = dspBass,
            treble = dspTreble,
            width = dspWidth,
            loudness = dspLoudness,
            crossfeed = dspCrossfeed,
            balance = dspBalance,
            mono = dspMono,
            ditherBits = dspDitherBits,
            reverb = reverb,
            eqEnabled = enabled,
            eqBandCount = bandCount,
            eqPreamp = preamp,
            eqLevels = levels,
            eqParametricActive = eqParametricActive,
            parametricFrequencies = parametricFrequencies,
            parametricGains = parametricGains,
            parametricQs = parametricQs,
            parametricFilterTypes = parametricFilterTypes
        )
        AutoEqCatalogDialog(
            onSelectProfile = { profile ->
                val imported = profile.toImportedProfile(currentBase)
                selected = imported.name
                freq = imported.settings.parametricFrequencies
                gain = imported.settings.parametricGains
                q = imported.settings.parametricQs
                filterTypes = imported.settings.parametricFilterTypes
                onApplyImportedProfile(imported)
                showAutoEqCatalog = false
            },
            onDismiss = { showAutoEqCatalog = false }
        )
    }
}

data class EqAbSnapshot(
    val graphicLevels: List<Float>,
    val preampDb: Float,
    val parametricActive: Boolean,
    val parametricFrequencies: List<Float>,
    val parametricGains: List<Float>,
    val parametricQs: List<Float>,
    val parametricFilterTypes: List<RustFilterType>
) {
    companion object {
        val FLAT = EqAbSnapshot(
            graphicLevels = AudioEffectSettings.DEFAULT_EQ_LEVELS,
            preampDb = 0f,
            parametricActive = false,
            parametricFrequencies = AudioEffectSettings.DEFAULT_PARAMETRIC_FREQUENCIES,
            parametricGains = AudioEffectSettings.DEFAULT_PARAMETRIC_GAINS,
            parametricQs = AudioEffectSettings.DEFAULT_PARAMETRIC_QS,
            parametricFilterTypes = AudioEffectSettings.DEFAULT_PARAMETRIC_FILTER_TYPES
        )
    }
}

private fun peqFilterShortLabel(type: RustFilterType): String = proFilterShortLabel(type)

private fun peqFilterFullLabel(type: RustFilterType): String = proFilterFullLabel(type)

@Composable
private fun EqAbCompareStrip(
    activeSlot: Int,
    onSelectSlot: (Int) -> Unit,
    onCopyToOther: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(shyntaxGlassCardBrush())
            .border(1.dp, shyntaxGlassBorderBrush(), RoundedCornerShape(12.dp))
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = "BANDING A/B",
            color = ShyntaxMuted,
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 1.1.sp
        )
        Row(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            listOf(0 to "Slot A", 1 to "Slot B").forEach { (slot, label) ->
                val selected = activeSlot == slot
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(if (selected) shyntaxIceGlowBrush() else shyntaxGlassCardBrush())
                        .border(1.dp, shyntaxGlassBorderBrush(highlighted = selected), RoundedCornerShape(8.dp))
                        .clickable { onSelectSlot(slot) }
                        .padding(horizontal = 10.dp, vertical = 4.dp)
                ) {
                    Text(
                        text = label,
                        color = if (selected) ShyntaxOnIce else ShyntaxText,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
            Text(
                text = if (activeSlot == 0) "Salin→B" else "Salin→A",
                color = ShyntaxIce,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(ShyntaxIce.copy(alpha = 0.14f))
                    .clickable(onClick = onCopyToOther)
                    .padding(horizontal = 8.dp, vertical = 4.dp)
            )
        }
    }
}

@Composable
private fun ParametricFilterTypeRow(
    selected: RustFilterType,
    onSelect: (RustFilterType) -> Unit,
    onEnablePro10Band: (() -> Unit)? = null
) {
    val options = listOf(
        RustFilterType.PEAKING to "PK",
        RustFilterType.LOW_SHELF to "LSC",
        RustFilterType.HIGH_SHELF to "HSC",
        RustFilterType.LOW_PASS to "LPF",
        RustFilterType.HIGH_PASS to "HPF"
    )
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "TIPE FILTER",
                color = ShyntaxMuted,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.sp
            )
            if (onEnablePro10Band != null) {
                Text(
                    text = "Pro 10-Band (48 dB/oct) ▸",
                    color = ShyntaxIce,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier
                        .clip(RoundedCornerShape(7.dp))
                        .background(ShyntaxIce.copy(alpha = 0.14f))
                        .border(1.dp, ShyntaxIce.copy(alpha = 0.45f), RoundedCornerShape(7.dp))
                        .clickable(onClick = onEnablePro10Band)
                        .padding(horizontal = 7.dp, vertical = 2.dp)
                )
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            options.forEach { (type, label) ->
                val isSel = selected == type
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(9.dp))
                        .background(if (isSel) shyntaxIceGlowBrush() else shyntaxGlassCardBrush())
                        .border(1.dp, shyntaxGlassBorderBrush(highlighted = isSel), RoundedCornerShape(9.dp))
                        .clickable { onSelect(type) }
                        .padding(vertical = 6.dp),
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
    }
}

@Composable
private fun AudiophileDspCard(
    crossfeed: Int,
    crossfeedPreset: CrossfeedPreset,
    balance: Float,
    mono: Boolean,
    ditherBits: Int,
    onCrossfeedPresetChange: (CrossfeedPreset) -> Unit,
    onApply: (Int, Float, Boolean, Int) -> Unit
) {
    var cf by remember(crossfeed) { mutableFloatStateOf(crossfeed.toFloat()) }
    var bal by remember(balance) { mutableFloatStateOf(balance) }
    var isMono by remember(mono) { mutableStateOf(mono) }
    var dither by remember(ditherBits) { mutableIntStateOf(ditherBits) }

    val balanceLabel = when {
        abs(bal) < 0.02f -> "Tengah (0%)"
        bal < 0f -> String.format(Locale.US, "Kiri %d%%", (-bal * 100f).roundToInt())
        else -> String.format(Locale.US, "Kanan %d%%", (bal * 100f).roundToInt())
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(shyntaxGlassCardBrush())
            .border(1.dp, shyntaxGlassBorderBrush(), RoundedCornerShape(18.dp))
            .padding(14.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                "AUDIOPHILE STEREO & DITHER (RUST DSP)",
                color = ShyntaxIce,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.2.sp
            )

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("BS2B CROSSFEED", color = ShyntaxText, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.1.sp)
                Text("${cf.roundToInt()}%", color = ShyntaxIce, fontSize = 12.sp, fontWeight = FontWeight.Bold)
            }
            ShyntaxAudioSlider(
                value = cf,
                onValueChange = {
                    cf = it
                    onApply(cf.roundToInt(), bal, isMono, dither)
                },
                valueRange = 0f..100f
            )
            CrossfeedPresetRow(
                selected = crossfeedPreset,
                onSelect = onCrossfeedPresetChange
            )

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("BALANCE (L / R)", color = ShyntaxText, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.1.sp)
                Text(balanceLabel, color = ShyntaxIce, fontSize = 12.sp, fontWeight = FontWeight.Bold)
            }
            ShyntaxAudioSlider(
                value = bal,
                onValueChange = {
                    bal = if (abs(it) < 0.03f) 0f else it
                    onApply(cf.roundToInt(), bal, isMono, dither)
                },
                valueRange = -1f..1f,
                centerOrigin = true
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text("MONO DOWNMIX", color = ShyntaxText, fontSize = 10.5.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
                    Text("Gabung L+R menjadi mono bersih", color = ShyntaxMuted, fontSize = 11.sp)
                }
                Switch(
                    checked = isMono,
                    onCheckedChange = {
                        isMono = it
                        onApply(cf.roundToInt(), bal, isMono, dither)
                    }
                )
            }

            Text("TPDF DITHER OUTPUT", color = ShyntaxText, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.1.sp)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(0 to "Off", 16 to "16-bit", 24 to "24-bit").forEach { (bits, label) ->
                    val active = dither == bits
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (active) shyntaxIceGlowBrush() else shyntaxGlassCardBrush())
                            .border(1.dp, shyntaxGlassBorderBrush(highlighted = active), RoundedCornerShape(10.dp))
                            .clickable {
                                dither = bits
                                onApply(cf.roundToInt(), bal, isMono, dither)
                            }
                            .padding(vertical = 8.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            label,
                            color = if (active) ShyntaxOnIce else ShyntaxText,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun EqProfileSyncDialog(
    profileName: String,
    currentSettings: AudioEffectSettings,
    limiterEnabled: Boolean,
    customPresets: Map<String, List<Float>> = emptyMap(),
    onApplyProfile: (ImportedEqProfile) -> Unit,
    onImportBundlePresets: (List<ImportedEqProfile>) -> Unit = { list -> list.firstOrNull()?.let(onApplyProfile) },
    onDismiss: () -> Unit
) {
    val clipboard = LocalClipboardManager.current
    var text by remember { mutableStateOf(EqProfileCodec.exportProfileJson(profileName, currentSettings, limiterEnabled)) }
    var statusMsg by remember { mutableStateOf("Kompatibel penuh dengan SHYNTAX AUDIO Windows (JSON shyntax-eq-v2, bundel .shyntax-preset, & AutoEQ).") }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = ShyntaxBackground,
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("SHYNTAX SYNC", color = ShyntaxIce, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.6.sp)
                Text("Profil EQ, Bundel & AutoEQ", color = ShyntaxText, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            }
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(
                        onClick = {
                            val json = EqProfileCodec.exportProfileJson(profileName, currentSettings, limiterEnabled)
                            text = json
                            clipboard.setText(AnnotatedString(json))
                            statusMsg = "JSON shyntax-eq-v2 disalin (siap tempel di Windows)."
                        },
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp)
                    ) { Text("Salin JSON", fontSize = 10.5.sp) }
                    OutlinedButton(
                        onClick = {
                            val bundleList = buildList {
                                add(profileName.ifBlank { "Aktif" } to currentSettings)
                                customPresets.forEach { (k, vals) ->
                                    if (k != profileName) {
                                        add(k to currentSettings.copy(eqEnabled = true, eqParametricActive = false, eqBandCount = 31, eqLevels = vals))
                                    }
                                }
                            }
                            val bundle = EqProfileCodec.exportPresetBundleJson(bundleList, limiterEnabled)
                            text = bundle
                            clipboard.setText(AnnotatedString(bundle))
                            statusMsg = "Bundel .shyntax-preset (${bundleList.size} profil, SHA-256) disalin."
                        },
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp)
                    ) { Text("Salin Bundel", fontSize = 10.5.sp) }
                    OutlinedButton(
                        onClick = {
                            val geq = EqProfileCodec.exportGraphicEq(currentSettings.eqLevels)
                            text = geq
                            clipboard.setText(AnnotatedString(geq))
                            statusMsg = "AutoEQ GraphicEQ disalin ke clipboard."
                        },
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp)
                    ) { Text("AutoEQ", fontSize = 10.5.sp) }
                }
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    modifier = Modifier.fillMaxWidth().height(170.dp),
                    label = { Text("Tempel JSON / Bundel .shyntax-preset / AutoEQ", fontSize = 11.sp) },
                    textStyle = LocalTextStyle.current.copy(fontSize = 11.5.sp, color = ShyntaxText)
                )
                Text(statusMsg, color = ShyntaxIce, fontSize = 11.sp)
            }
        },
        confirmButton = {
            Button(onClick = {
                val bundle = EqProfileCodec.importPresetBundleJson(text, currentSettings)
                if (bundle.size > 1) {
                    onImportBundlePresets(bundle)
                } else if (bundle.size == 1) {
                    onApplyProfile(bundle.first())
                } else {
                    statusMsg = "Format tidak dikenali atau checksum SHA-256 bundel tidak valid."
                }
            }) {
                Text("Impor & Terapkan")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Tutup", color = ShyntaxIce)
            }
        }
    )
}

@Composable
private fun EqNumericValueDialog(
    request: NumericEditRequest,
    onDismiss: () -> Unit
) {
    var text by remember(request) {
        mutableStateOf(String.format(Locale.US, request.formatPattern, request.initialValue))
    }
    var errorMsg by remember(request) { mutableStateOf("") }

    fun parseTyped(): Float? = text.trim().replace(',', '.').toFloatOrNull()

    fun commit() {
        val parsed = parseTyped()
        if (parsed == null) {
            errorMsg = "Masukkan angka valid (${String.format(Locale.US, request.formatPattern, request.minValue)} s/d ${String.format(Locale.US, request.formatPattern, request.maxValue)})"
            return
        }
        request.onApply(parsed.coerceIn(request.minValue, request.maxValue))
        onDismiss()
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = ShyntaxPanel,
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(request.title, color = ShyntaxText, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                Text(request.subtitle, color = ShyntaxMuted, fontSize = 11.5.sp)
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = text,
                    onValueChange = { next ->
                        if (next.length <= 8) {
                            text = next
                            errorMsg = ""
                        }
                    },
                    singleLine = true,
                    suffix = { Text(request.unit, color = ShyntaxIce, fontWeight = FontWeight.Bold) },
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Decimal,
                        imeAction = ImeAction.Done
                    ),
                    keyboardActions = KeyboardActions(onDone = { commit() }),
                    shape = RoundedCornerShape(12.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedContainerColor = ShyntaxPanelRaised,
                        unfocusedContainerColor = ShyntaxBackground,
                        focusedBorderColor = ShyntaxIce,
                        unfocusedBorderColor = ShyntaxBorder,
                        focusedTextColor = ShyntaxText,
                        unfocusedTextColor = ShyntaxText
                    ),
                    modifier = Modifier.fillMaxWidth()
                )
                if (errorMsg.isNotBlank()) {
                    Text(errorMsg, color = ShyntaxDanger, fontSize = 11.sp)
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    request.quickDeltas.forEach { delta ->
                        val label = if (delta > 0f) {
                            if (abs(delta - delta.roundToInt()) < 0.01f) "+${delta.roundToInt()}" else String.format(Locale.US, "+%.1f", delta)
                        } else {
                            if (abs(delta - delta.roundToInt()) < 0.01f) "${delta.roundToInt()}" else String.format(Locale.US, "%.1f", delta)
                        }
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(9.dp))
                                .background(ShyntaxPanelRaised)
                                .border(1.dp, ShyntaxBorder, RoundedCornerShape(9.dp))
                                .clickable {
                                    val base = parseTyped() ?: request.initialValue
                                    val next = (base + delta).coerceIn(request.minValue, request.maxValue)
                                    text = String.format(Locale.US, request.formatPattern, next)
                                    errorMsg = ""
                                }
                                .padding(vertical = 7.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(label, color = ShyntaxText, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(9.dp))
                            .background(ShyntaxSelectedFill)
                            .border(1.dp, ShyntaxIce.copy(alpha = 0.45f), RoundedCornerShape(9.dp))
                            .clickable {
                                text = String.format(Locale.US, request.formatPattern, request.resetValue)
                                errorMsg = ""
                            }
                            .padding(vertical = 7.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text("Reset", color = ShyntaxIce, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { commit() },
                colors = ButtonDefaults.buttonColors(containerColor = ShyntaxIce, contentColor = ShyntaxOnIce)
            ) {
                Text("Terapkan", fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Batal", color = ShyntaxMuted)
            }
        }
    )
}

@Composable
private fun EqSegmentedTabs(
    selectedIndex: Int,
    onSelect: (Int) -> Unit
) {
    val items = listOf(
        "Grafis" to 0.88f,
        "Parametrik" to 1.15f,
        "Tempo/Pitch" to 1.25f,
        "DSP" to 0.72f
    )
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(shyntaxGlassCardBrush())
            .border(1.dp, shyntaxGlassBorderBrush(), RoundedCornerShape(14.dp))
            .padding(4.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            items.forEachIndexed { idx, (label, weight) ->
                val isSelected = selectedIndex == idx
                Box(
                    modifier = Modifier
                        .weight(weight)
                        .clip(RoundedCornerShape(10.dp))
                        .background(
                            if (isSelected) shyntaxGlassCardBrush(highlighted = true)
                            else Brush.linearGradient(listOf(Color.Transparent, Color.Transparent))
                        )
                        .then(
                            if (isSelected) Modifier.border(1.dp, shyntaxGlassBorderBrush(highlighted = true), RoundedCornerShape(10.dp))
                            else Modifier
                        )
                        .clickable { onSelect(idx) }
                        .padding(vertical = 8.dp, horizontal = 4.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = label,
                        color = if (isSelected) ShyntaxIce else ShyntaxMuted,
                        fontSize = 11.5.sp,
                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.SemiBold,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ShyntaxAudioSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    valueRange: ClosedFloatingPointRange<Float>,
    modifier: Modifier = Modifier,
    centerOrigin: Boolean = false
) {
    val isDark = ShyntaxThemeState.palette.isDark
    val span = (valueRange.endInclusive - valueRange.start).coerceAtLeast(1e-4f)
    Slider(
        value = value.coerceIn(valueRange.start, valueRange.endInclusive),
        onValueChange = onValueChange,
        valueRange = valueRange,
        modifier = modifier
            .fillMaxWidth()
            .height(28.dp),
        thumb = {
            Box(contentAlignment = Alignment.Center) {
                if (isDark) {
                    Box(
                        modifier = Modifier
                            .size(22.dp)
                            .background(ShyntaxIce.copy(alpha = 0.25f), CircleShape)
                    )
                }
                Box(
                    modifier = Modifier
                        .size(15.dp)
                        .background(if (isDark) Color(0xFFE6FAFF) else ShyntaxText, CircleShape)
                        .border(2.dp, ShyntaxIce, CircleShape)
                )
            }
        },
        track = { sliderState ->
            val fraction = ((sliderState.value - valueRange.start) / span).coerceIn(0f, 1f)
            Canvas(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(14.dp)
            ) {
                val trackH = 4.dp.toPx()
                val cy = size.height / 2f
                drawLine(
                    color = ShyntaxInactiveTrack,
                    start = Offset(0f, cy),
                    end = Offset(size.width, cy),
                    strokeWidth = trackH,
                    cap = StrokeCap.Round
                )
                if (centerOrigin) {
                    val zeroFrac = ((0f - valueRange.start) / span).coerceIn(0f, 1f)
                    val zeroX = size.width * zeroFrac
                    val valX = size.width * fraction
                    drawLine(
                        color = ShyntaxText.copy(alpha = 0.35f),
                        start = Offset(zeroX, cy - 5.dp.toPx()),
                        end = Offset(zeroX, cy + 5.dp.toPx()),
                        strokeWidth = 1.2.dp.toPx(),
                        cap = StrokeCap.Round
                    )
                    if (isDark) {
                        drawLine(
                            color = ShyntaxIce.copy(alpha = 0.28f),
                            start = Offset(zeroX, cy),
                            end = Offset(valX, cy),
                            strokeWidth = trackH * 2.2f,
                            cap = StrokeCap.Round
                        )
                    }
                    drawLine(
                        color = ShyntaxIce,
                        start = Offset(zeroX, cy),
                        end = Offset(valX, cy),
                        strokeWidth = trackH,
                        cap = StrokeCap.Round
                    )
                } else {
                    val endX = size.width * fraction
                    if (isDark && endX > 1f) {
                        drawLine(
                            color = ShyntaxIce.copy(alpha = 0.28f),
                            start = Offset(0f, cy),
                            end = Offset(endX, cy),
                            strokeWidth = trackH * 2.2f,
                            cap = StrokeCap.Round
                        )
                    }
                    drawLine(
                        color = ShyntaxIce,
                        start = Offset(0f, cy),
                        end = Offset(endX, cy),
                        strokeWidth = trackH,
                        cap = StrokeCap.Round
                    )
                }
            }
        }
    )
}

@Composable
internal fun StepIconButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    contentDescription: String,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .size(28.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(ShyntaxPanelRaised)
            .border(1.dp, ShyntaxBorder, RoundedCornerShape(8.dp))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Icon(icon, contentDescription = contentDescription, tint = ShyntaxText, modifier = Modifier.size(16.dp))
    }
}

@Composable
private fun EqResponseChartCard(
    curve: EqResponseCurve,
    effectiveMode: EffectiveDspMode,
    fallbackActive: Boolean,
    hasActiveStreamRate: Boolean,
    parametricUnappliedPreview: Boolean,
    preampDb: Float,
    onPreampPillClick: () -> Unit,
    parametricBands: List<Float>,
    selectedParamBand: Int,
    showDetails: Boolean,
    onToggleDetails: () -> Unit
) {
    val isDark = ShyntaxThemeState.palette.isDark
    val isBypass = effectiveMode == EffectiveDspMode.BYPASS
    val isNative = effectiveMode == EffectiveDspMode.NATIVE
    val scale = curve.scaleHalfRangeDb
    val rateLabel = AudioCapabilityFormatter.formatRateHz(curve.sampleRateHz) +
        if (hasActiveStreamRate) " aktif" else " asumsi"

    val modeBadgeText = when {
        isBypass -> "BYPASS"
        isNative -> "NATIVE RUST"
        fallbackActive -> "FALLBACK"
        else -> "LEGACY"
    }
    val modeBadgeColor = when {
        isNative -> ShyntaxIce
        isBypass -> ShyntaxMuted
        else -> ShyntaxWarning
    }

    var showRtaOverlay by remember { mutableStateOf(false) }
    var rtaBins by remember { mutableStateOf(FloatArray(48)) }

    LaunchedEffect(showRtaOverlay) {
        if (!showRtaOverlay) {
            if (rtaBins.any { it > 0.001f }) rtaBins = FloatArray(48)
            return@LaunchedEffect
        }
        val pcmScratch = FloatArray(PcmVisualizerFeed.FFT_SIZE)
        val rawBins = FloatArray(48)
        var smoothed = FloatArray(48)
        var lastWritten = -1L
        var idleTicks = 0
        while (true) {
            val written = PcmVisualizerFeed.totalWritten()
            if (written > 0L && written != lastWritten) {
                lastWritten = written
                idleTicks = 0
                PcmVisualizerFeed.snapshotInto(pcmScratch, PcmVisualizerFeed.FFT_SIZE)
                PcmVisualizerMath.computeLogRtaCurve(
                    samples = pcmScratch,
                    sampleRateHz = PcmVisualizerFeed.sampleRateHz,
                    points = 48,
                    out = rawBins
                )
                val next = FloatArray(48)
                for (i in 0 until 48) {
                    val target = rawBins[i]
                    val prev = smoothed[i]
                    next[i] = if (target >= prev) {
                        prev * 0.35f + target * 0.65f
                    } else {
                        (prev * 0.80f + target * 0.20f).coerceAtLeast(0f)
                    }
                }
                smoothed = next
                rtaBins = next
            } else if (idleTicks < 24 && smoothed.any { it > 0.004f }) {
                idleTicks++
                val next = FloatArray(48) { i ->
                    val v = smoothed[i] * 0.78f
                    if (v < 0.004f) 0f else v
                }
                smoothed = next
                rtaBins = next
            }
            delay(50L)
        }
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(shyntaxGlassCardBrush())
            .border(1.dp, shyntaxGlassBorderBrush(), RoundedCornerShape(18.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 4.dp)) {
                    Text(
                        text = "Kurva Frekuensi",
                        color = ShyntaxText,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "20Hz–20kHz • $modeBadgeText",
                        color = modeBadgeColor,
                        fontSize = 9.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    // Compact RTA spectrum overlay toggle pill (zero extra vertical height)
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(shyntaxGlassCardBrush(highlighted = showRtaOverlay))
                            .border(1.dp, shyntaxGlassBorderBrush(highlighted = showRtaOverlay), RoundedCornerShape(10.dp))
                            .clickable { showRtaOverlay = !showRtaOverlay }
                            .padding(horizontal = 6.dp, vertical = 5.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "RTA",
                            color = if (showRtaOverlay) ShyntaxIce else ShyntaxMuted,
                            fontSize = 9.5.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                    // Tappable Preamp numeric pill right inside Kurva Frekuensi header (like mockup #3)
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(shyntaxGlassCardBrush(highlighted = abs(preampDb) >= 0.1f))
                            .border(1.dp, shyntaxGlassBorderBrush(highlighted = abs(preampDb) >= 0.1f), RoundedCornerShape(10.dp))
                            .clickable(onClick = onPreampPillClick)
                            .padding(horizontal = 6.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Icon(Icons.Default.GraphicEq, null, tint = ShyntaxIce, modifier = Modifier.size(12.dp))
                        Text(
                            text = "Preamp ${formatDbCompact(preampDb)} dB",
                            color = ShyntaxIce,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                    Icon(
                        imageVector = Icons.Default.Info,
                        contentDescription = "Info kurva respons",
                        tint = if (showDetails) ShyntaxIce else ShyntaxMuted,
                        modifier = Modifier
                            .size(18.dp)
                            .clip(CircleShape)
                            .clickable(onClick = onToggleDetails)
                    )
                }
            }

            // Glowing log-frequency response canvas
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(114.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(
                    modifier = Modifier
                        .width(30.dp)
                        .fillMaxHeight(),
                    verticalArrangement = Arrangement.SpaceBetween,
                    horizontalAlignment = Alignment.End
                ) {
                    Text("+$scale", color = ShyntaxMuted, fontSize = 9.5.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                    Text("0", color = ShyntaxText, fontSize = 9.5.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                    Text("-$scale", color = ShyntaxMuted, fontSize = 9.5.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                }
                Spacer(Modifier.width(6.dp))
                Canvas(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                ) {
                    val padY = 8.dp.toPx()
                    val plotHeight = (size.height - padY * 2f).coerceAtLeast(1f)
                    val zeroY = padY + plotHeight / 2f
                    val gridDash = PathEffect.dashPathEffect(floatArrayOf(4f, 6f), 0f)

                    // Horizontal dashed grid lines
                    for (i in 0..4) {
                        val y = padY + plotHeight * i / 4f
                        val isZero = i == 2
                        drawLine(
                            color = if (isZero) ShyntaxIce.copy(alpha = 0.22f) else ShyntaxText.copy(alpha = 0.08f),
                            start = Offset(0f, y),
                            end = Offset(size.width, y),
                            strokeWidth = if (isZero) 1.dp.toPx() else 0.8.dp.toPx(),
                            pathEffect = if (isZero) null else gridDash
                        )
                    }

                    // Vertical log-frequency grid lines (63, 250, 1k, 4k, 16k Hz)
                    listOf(63.0, 250.0, 1_000.0, 4_000.0, 16_000.0).forEach { freqMark ->
                        val x = size.width * EqResponse.logPositionFor(freqMark)
                        drawLine(
                            color = ShyntaxText.copy(alpha = 0.07f),
                            start = Offset(x, padY),
                            end = Offset(x, size.height - padY),
                            strokeWidth = 0.8.dp.toPx(),
                            pathEffect = gridDash
                        )
                    }

                    // Real-Time Analyzer (RTA) log-frequency spectrum overlay behind the EQ curve
                    if (showRtaOverlay && rtaBins.size >= 2) {
                        val baseY = size.height - padY
                        val rtaFill = Path()
                        val rtaLine = Path()
                        val count = rtaBins.size
                        rtaFill.moveTo(0f, baseY)
                        for (i in 0 until count) {
                            val x = size.width * (i.toFloat() / (count - 1).toFloat())
                            val mag = rtaBins[i].coerceIn(0f, 1f)
                            val y = baseY - mag * plotHeight
                            if (i == 0) {
                                rtaLine.moveTo(x, y)
                            } else {
                                rtaLine.lineTo(x, y)
                            }
                            rtaFill.lineTo(x, y)
                        }
                        rtaFill.lineTo(size.width, baseY)
                        rtaFill.close()
                        val rtaTint = if (isDark) Color(0xFF4CE0B3) else Color(0xFF0E9F77)
                        drawPath(
                            path = rtaFill,
                            brush = Brush.verticalGradient(
                                colors = listOf(
                                    rtaTint.copy(alpha = if (isDark) 0.34f else 0.24f),
                                    rtaTint.copy(alpha = if (isDark) 0.12f else 0.08f),
                                    Color.Transparent
                                ),
                                startY = padY,
                                endY = baseY
                            )
                        )
                        drawPath(
                            path = rtaLine,
                            color = rtaTint.copy(alpha = if (isDark) 0.62f else 0.48f),
                            style = Stroke(width = 1.25.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                        )
                    }

                    if (isBypass) {
                        drawLine(
                            color = ShyntaxMuted,
                            start = Offset(0f, zeroY),
                            end = Offset(size.width, zeroY),
                            strokeWidth = 2.dp.toPx(),
                            cap = StrokeCap.Round
                        )
                    } else if (curve.points.isNotEmpty()) {
                        val path = Path()
                        val fillPath = Path()
                        val halfRange = scale.toFloat().coerceAtLeast(12f)
                        var peakX = 0f
                        var peakY = zeroY
                        var maxAbsDb = -1.0

                        curve.points.forEachIndexed { idx, pt ->
                            val x = size.width * pt.logPosition
                            val normalized = (pt.magnitudeDb.toFloat() / halfRange).coerceIn(-1f, 1f)
                            val y = zeroY - normalized * (plotHeight / 2f)
                            if (abs(pt.magnitudeDb) > maxAbsDb) {
                                maxAbsDb = abs(pt.magnitudeDb)
                                peakX = x
                                peakY = y
                            }
                            if (idx == 0) {
                                path.moveTo(x, y)
                                fillPath.moveTo(x, size.height - padY)
                                fillPath.lineTo(x, y)
                            } else {
                                path.lineTo(x, y)
                                fillPath.lineTo(x, y)
                            }
                        }
                        val lastX = size.width * curve.points.last().logPosition
                        fillPath.lineTo(lastX, size.height - padY)
                        fillPath.close()

                        // Luminous vertical ice gradient under the curve
                        drawPath(
                            path = fillPath,
                            brush = Brush.verticalGradient(
                                colors = listOf(
                                    ShyntaxIce.copy(alpha = if (isDark) 0.30f else 0.18f),
                                    ShyntaxIce.copy(alpha = if (isDark) 0.08f else 0.04f),
                                    Color.Transparent
                                ),
                                startY = padY,
                                endY = size.height - padY
                            )
                        )

                        // Outer soft neon glow + core crisp stroke
                        val dashEffect = if (isNative) null else PathEffect.dashPathEffect(floatArrayOf(12f, 7f), 0f)
                        if (isDark) {
                            drawPath(
                                path = path,
                                color = ShyntaxIce.copy(alpha = 0.24f),
                                style = Stroke(width = 7.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round, pathEffect = dashEffect)
                            )
                        }
                        drawPath(
                            path = path,
                            color = if (isDark) Color(0xFFBDF2FF) else ShyntaxIce,
                            style = Stroke(width = 2.4.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round, pathEffect = dashEffect)
                        )

                        // Highlight peak glow dot when curve has shaping
                        if (parametricBands.isEmpty() && maxAbsDb > 0.3) {
                            drawCircle(ShyntaxIce.copy(alpha = 0.28f), radius = 8.dp.toPx(), center = Offset(peakX, peakY))
                            drawCircle(Color.White, radius = 3.2.dp.toPx(), center = Offset(peakX, peakY))
                        }

                        // Parametric band handle markers
                        if (parametricBands.isNotEmpty()) {
                            parametricBands.forEachIndexed { idx, bandHz ->
                                val targetPos = EqResponse.logPositionFor(bandHz.toDouble())
                                val nearest = curve.points.minByOrNull { abs(it.logPosition - targetPos) }
                                if (nearest != null) {
                                    val mx = size.width * targetPos
                                    val normalized = (nearest.magnitudeDb.toFloat() / halfRange).coerceIn(-1f, 1f)
                                    val my = zeroY - normalized * (plotHeight / 2f)
                                    val isSel = idx == selectedParamBand
                                    if (isSel) {
                                        drawCircle(ShyntaxIce.copy(alpha = 0.32f), radius = 10.dp.toPx(), center = Offset(mx, my))
                                    }
                                    drawCircle(
                                        color = if (isSel) Color.White else ShyntaxPanelRaised,
                                        radius = if (isSel) 5.dp.toPx() else 3.8.dp.toPx(),
                                        center = Offset(mx, my)
                                    )
                                    drawCircle(
                                        color = ShyntaxIce,
                                        radius = if (isSel) 3.dp.toPx() else 2.4.dp.toPx(),
                                        center = Offset(mx, my)
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Log frequency ticks
            Row(modifier = Modifier.fillMaxWidth()) {
                Spacer(Modifier.width(36.dp))
                Row(
                    modifier = Modifier.weight(1f),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    listOf("20", "62", "250", "1k", "4k", "16k Hz").forEach { tick ->
                        Text(
                            text = tick,
                            color = ShyntaxMuted,
                            fontSize = 9.5.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
            }

            if (parametricUnappliedPreview) {
                Text(
                    text = "Pratinjau lokal — ketuk Terapkan untuk mengaktifkan di mesin audio.",
                    color = ShyntaxWarning,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            if (showDetails) {
                val detailCaption = when {
                    isBypass -> "Mode Bypass aktif — EQ dan kontrol nada dilewati ($rateLabel)."
                    isNative -> "Respons dihitung langsung dari koefisien biquad RBJ Native (Rust) pada $rateLabel."
                    else -> "Pada mode Legacy ($rateLabel), kurva putus-putus menampilkan model Native; EQ sesi Android menghasilkan respons berbeda."
                }
                Text(
                    text = "$detailCaption Mencakup preamp, EQ aktif, bass shelf 100 Hz, dan treble shelf 6,3 kHz (tidak mencakup loudness, reverb, width, dan limiter).",
                    color = ShyntaxMuted,
                    fontSize = 11.sp
                )
            }
        }
    }
}

private fun floatListsClose(a: List<Float>, b: List<Float>): Boolean {
    if (a.size != b.size) return false
    for (i in a.indices) {
        if (abs(a[i] - b[i]) > 1e-3f) return false
    }
    return true
}

@Composable
private fun VerticalEqFader(
    value: Float,
    label: String,
    width: Dp = 44.dp,
    numberTestTag: String = "",
    onValueChange: (Float) -> Unit,
    onEditNumberClick: () -> Unit
) {
    val isDark = ShyntaxThemeState.palette.isDark
    val v = value.coerceIn(-12f, 12f)
    val latestOnChange by rememberUpdatedState(onValueChange)
    val isNonZero = abs(v) >= 0.05f

    Column(
        modifier = Modifier.width(width),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        // Tappable numeric value pill: tap to type exact dB number!
        Box(
            modifier = Modifier
                .then(if (numberTestTag.isNotEmpty()) Modifier.testTag(numberTestTag) else Modifier)
                .clip(RoundedCornerShape(6.dp))
                .background(
                    if (isNonZero) ShyntaxSelectedFill
                    else if (isDark) Color(0xFF0E1B2C) else ShyntaxPanelRaised
                )
                .border(
                    0.8.dp,
                    if (isNonZero) ShyntaxIce.copy(alpha = 0.55f) else ShyntaxBorder.copy(alpha = 0.7f),
                    RoundedCornerShape(6.dp)
                )
                .clickable(onClick = onEditNumberClick)
                .padding(horizontal = 3.dp, vertical = 2.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = formatDbCompact(v),
                color = if (isNonZero) ShyntaxIce else ShyntaxMuted,
                fontSize = 9.5.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                softWrap = false
            )
        }

        // Luminous vertical fader track + glowing ice dot
        Canvas(
            modifier = Modifier
                .width((width - 2.dp).coerceAtLeast(32.dp))
                .height(148.dp)
                .pointerInput(label) {
                    detectTapGestures(
                        onTap = { p ->
                            val pad = 8.dp.toPx()
                            val usable = (size.height - pad * 2f).coerceAtLeast(1f)
                            val raw = 12f - ((p.y - pad) / usable) * 24f
                            latestOnChange(snapHalfDb(raw))
                        },
                        onDoubleTap = {
                            latestOnChange(0f)
                        }
                    )
                }
                .pointerInput(label) {
                    detectDragGestures { c, _ ->
                        val pad = 8.dp.toPx()
                        val usable = (size.height - pad * 2f).coerceAtLeast(1f)
                        val raw = 12f - ((c.position.y - pad) / usable) * 24f
                        latestOnChange(snapHalfDb(raw))
                    }
                }
        ) {
            val x = size.width / 2f
            val top = 8.dp.toPx()
            val bottom = size.height - 8.dp.toPx()
            val zero = (top + bottom) / 2f
            val thumb = top + ((12f - v) / 24f) * (bottom - top)

            // Center 0 dB hairline tick
            drawLine(
                color = ShyntaxText.copy(alpha = 0.25f),
                start = Offset(x - 7.dp.toPx(), zero),
                end = Offset(x + 7.dp.toPx(), zero),
                strokeWidth = 1.dp.toPx(),
                cap = StrokeCap.Round
            )

            // Inactive background rail
            drawLine(
                color = ShyntaxInactiveTrack,
                start = Offset(x, top),
                end = Offset(x, bottom),
                strokeWidth = 4.dp.toPx(),
                cap = StrokeCap.Round
            )

            // Soft glowing vertical column fill from bottom to thumb (Black Ice Blue style)
            drawLine(
                brush = Brush.verticalGradient(
                    colors = listOf(
                        ShyntaxIce.copy(alpha = if (isNonZero) 0.78f else 0.30f),
                        ShyntaxIce.copy(alpha = if (isNonZero) 0.25f else 0.08f)
                    ),
                    startY = thumb,
                    endY = bottom
                ),
                start = Offset(x, thumb),
                end = Offset(x, bottom),
                strokeWidth = 4.5.dp.toPx(),
                cap = StrokeCap.Round
            )

            // Glowing radial halo + crisp ice-blue thumb dot
            if (isDark) {
                drawCircle(
                    color = ShyntaxIce.copy(alpha = if (isNonZero) 0.34f else 0.16f),
                    radius = 11.dp.toPx(),
                    center = Offset(x, thumb)
                )
            }
            drawCircle(
                color = if (isDark) Color(0xFFD6F7FF) else ShyntaxText,
                radius = 6.8.dp.toPx(),
                center = Offset(x, thumb)
            )
            drawCircle(
                color = if (isNonZero) ShyntaxIce else ShyntaxIce.copy(alpha = 0.65f),
                radius = 4.2.dp.toPx(),
                center = Offset(x, thumb)
            )
        }

        Text(
            text = label,
            color = if (isNonZero) ShyntaxText else ShyntaxMuted,
            fontSize = 9.5.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            softWrap = false
        )
    }
}

@Composable
private fun ReverbKnob(
    label: String,
    value: Float,
    knobSize: Dp,
    modifier: Modifier = Modifier,
    showCaption: Boolean = true,
    defaultValue: Float = 0.35f,
    onValueChange: (Float) -> Unit
) {
    val current by rememberUpdatedState(value)
    val latestOnChange by rememberUpdatedState(onValueChange)
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        Canvas(
            modifier = Modifier
                .size(knobSize)
                .pointerInput(label) {
                    detectTapGestures(
                        onDoubleTap = { latestOnChange(defaultValue) }
                    )
                }
                .pointerInput(label) {
                    detectDragGestures { _, drag ->
                        latestOnChange((current - drag.y / 160f).coerceIn(0f, 1f))
                    }
                }
        ) {
            val cx = size.width / 2f
            val cy = size.height / 2f
            val arcStroke = 3.5.dp.toPx()
            val arcRadius = size.minDimension / 2f - arcStroke
            val arcTopLeft = Offset(cx - arcRadius, cy - arcRadius)
            val arcSize = Size(arcRadius * 2f, arcRadius * 2f)

            drawArc(
                color = ShyntaxInactiveTrack,
                startAngle = 135f,
                sweepAngle = 270f,
                useCenter = false,
                topLeft = arcTopLeft,
                size = arcSize,
                style = Stroke(width = arcStroke, cap = StrokeCap.Round)
            )
            if (current > 0.005f) {
                drawArc(
                    color = ShyntaxIce,
                    startAngle = 135f,
                    sweepAngle = 270f * current.coerceIn(0f, 1f),
                    useCenter = false,
                    topLeft = arcTopLeft,
                    size = arcSize,
                    style = Stroke(width = arcStroke, cap = StrokeCap.Round)
                )
            }

            val innerR = (arcRadius - 5.dp.toPx()).coerceAtLeast(8.dp.toPx())
            drawCircle(ShyntaxPanelRaised, radius = innerR, center = Offset(cx, cy))
            drawCircle(ShyntaxBorder, radius = innerR, center = Offset(cx, cy), style = Stroke(width = 1.dp.toPx()))

            val theta = Math.toRadians((135f + current * 270f).toDouble())
            val inner = (innerR - 9.dp.toPx()).coerceAtLeast(2.dp.toPx())
            val outer = (innerR - 3.dp.toPx()).coerceAtLeast(inner)
            drawLine(
                color = ShyntaxText,
                start = Offset(cx + inner * cos(theta).toFloat(), cy + inner * sin(theta).toFloat()),
                end = Offset(cx + outer * cos(theta).toFloat(), cy + outer * sin(theta).toFloat()),
                strokeWidth = 3.dp.toPx(),
                cap = StrokeCap.Round
            )
        }
        if (showCaption) {
            Text(
                text = label,
                color = ShyntaxText,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = String.format(Locale("id", "ID"), "%.2f", value),
                color = ShyntaxIce,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold
            )
        }
    }
}

@Composable
private fun ReverbPanel(reverb: ReverbSettings, onReverbChange: (ReverbSettings) -> Unit) {
    var rv by remember(reverb) { mutableStateOf(reverb) }
    var activePresetName by remember { mutableStateOf("") }
    fun update(next: ReverbSettings) {
        rv = next
        onReverbChange(next)
    }
    val presets = remember {
        listOf(
            "Kamar Mandi" to ReverbSettings(enabled = true, damp = 0.30f, filter = 0.20f, decay = 0.35f, preDelay = 0.05f, preDelayMix = 0.40f, size = 0.25f, mix = 0.50f),
            "Ruangan Kecil" to ReverbSettings(enabled = true, damp = 0.45f, filter = 0.30f, decay = 0.45f, preDelay = 0.08f, preDelayMix = 0.35f, size = 0.35f, mix = 0.45f),
            "Aula" to ReverbSettings(enabled = true, damp = 0.50f, filter = 0.35f, decay = 0.70f, preDelay = 0.15f, preDelayMix = 0.30f, size = 0.70f, mix = 0.50f),
            "Gereja" to ReverbSettings(enabled = true, damp = 0.55f, filter = 0.40f, decay = 0.90f, preDelay = 0.25f, preDelayMix = 0.35f, size = 0.95f, mix = 0.55f),
            "Plate" to ReverbSettings(enabled = true, damp = 0.70f, filter = 0.50f, decay = 0.60f, preDelay = 0.02f, preDelayMix = 0.20f, size = 0.60f, mix = 0.50f)
        )
    }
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
                Column(modifier = Modifier.weight(1f)) {
                    ShyntaxSectionHeader("Reverb")
                    Text(
                        text = if (rv.enabled) "Reverb aktif • ketuk 2× knob untuk reset" else "Reverb nonaktif",
                        color = if (rv.enabled) ShyntaxIce else ShyntaxMuted,
                        fontSize = 11.5.sp
                    )
                }
                Switch(
                    checked = rv.enabled,
                    onCheckedChange = { update(rv.copy(enabled = it)) }
                )
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                presets.forEach { (name, preset) ->
                    val isSel = rv.enabled && activePresetName == name
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(if (isSel) shyntaxIceGlowBrush() else shyntaxGlassCardBrush())
                            .border(1.dp, shyntaxGlassBorderBrush(highlighted = isSel), RoundedCornerShape(999.dp))
                            .clickable {
                                activePresetName = name
                                update(preset)
                            }
                            .padding(horizontal = 11.dp, vertical = 6.dp)
                    ) {
                        Text(
                            text = name,
                            color = if (isSel) ShyntaxOnIce else ShyntaxText,
                            fontSize = 11.sp,
                            fontWeight = if (isSel) FontWeight.Bold else FontWeight.Medium,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
            }

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                ReverbKnob("Damp", rv.damp, 66.dp, Modifier.weight(1f), defaultValue = 0.5f) {
                    activePresetName = ""; update(rv.copy(damp = it))
                }
                ReverbKnob("Filter", rv.filter, 66.dp, Modifier.weight(1f), defaultValue = 0.35f) {
                    activePresetName = ""; update(rv.copy(filter = it))
                }
                ReverbKnob("Pudar", rv.decay, 66.dp, Modifier.weight(1f), defaultValue = 0.5f) {
                    activePresetName = ""; update(rv.copy(decay = it))
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                ReverbKnob("Pra-Delay", rv.preDelay, 66.dp, Modifier.weight(1f), defaultValue = 0.1f) {
                    activePresetName = ""; update(rv.copy(preDelay = it))
                }
                ReverbKnob("Mix P-Dly", rv.preDelayMix, 66.dp, Modifier.weight(1f), defaultValue = 0.3f) {
                    activePresetName = ""; update(rv.copy(preDelayMix = it))
                }
                ReverbKnob("Ukuran", rv.size, 66.dp, Modifier.weight(1f), defaultValue = 0.5f) {
                    activePresetName = ""; update(rv.copy(size = it))
                }
            }

            HorizontalDivider(color = ShyntaxBorder.copy(alpha = 0.55f))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Wet / Dry Mix", color = ShyntaxText, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                    Text(
                        text = "${(rv.mix * 100f).roundToInt()}% (${String.format(Locale("id", "ID"), "%.2f", rv.mix)})",
                        color = ShyntaxIce,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(Modifier.height(6.dp))
                    OutlinedButton(
                        onClick = { onReverbChange(rv) },
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, ShyntaxBorder),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
                    ) {
                        Text("Simpan Reverb", fontSize = 11.5.sp, color = ShyntaxText, fontWeight = FontWeight.SemiBold)
                    }
                }
                ReverbKnob("", rv.mix, 84.dp, showCaption = false, defaultValue = 0.45f) {
                    activePresetName = ""; update(rv.copy(mix = it))
                }
            }
            Text(DspRuntimeState.uiStatus.reverbPanelStatusNote, color = ShyntaxMuted, fontSize = 11.5.sp)
        }
    }
}
