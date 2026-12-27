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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
    "Flat", "Bass", "Treble", "Vocal", "Rock", "Jazz", "Pop", "Classical", "Electronic", "Acoustic"
)

private const val PARAM_FREQ_MIN = 40f
private const val PARAM_FREQ_MAX = 16000f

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
    val snapped = snapHalfDb(value)
    if (snapped == 0f) return "0"
    val isWhole = abs(snapped - snapped.roundToInt()) < 0.01f
    return if (isWhole) {
        String.format(Locale.US, "%+d", snapped.roundToInt())
    } else {
        String.format(Locale.US, "%+.1f", snapped)
    }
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
    bottomBar: @Composable () -> Unit = {}
) {
    val context = LocalContext.current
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
    var menu by remember { mutableStateOf(false) }
    var tab by remember(initialTab) { mutableIntStateOf(initialTab.coerceIn(0, 3)) }
    var selected by remember { mutableStateOf("Custom") }
    var freq by remember(parametricFrequencies) { mutableStateOf(parametricFrequencies) }
    var gain by remember(parametricGains) { mutableStateOf(parametricGains) }
    var q by remember(parametricQs) { mutableStateOf(parametricQs) }
    var activeParamBand by remember { mutableIntStateOf(0) }
    var showCurveInfo by remember { mutableStateOf(false) }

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
            !floatListsClose(q, parametricQs)
        )
    val curveEqEnabled = if (tab == 1) true else enabled

    val responseCurve = remember(
        displayedCurveMode,
        curveEqEnabled,
        preamp,
        levels,
        freq,
        gain,
        q,
        parametricFrequencies,
        parametricGains,
        parametricQs,
        bassBoost,
        dspTreble,
        evalSampleRateHz,
        tab
    ) {
        val paramFreqsForCurve = if (tab == 1) freq else parametricFrequencies
        val paramGainsForCurve = if (tab == 1) gain else parametricGains
        val paramQsForCurve = if (tab == 1) q else parametricQs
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
            sampleRateHz = evalSampleRateHz
        )
    }

    val activeGraphicIndices = remember(bandCount) {
        if (bandCount == 31) (0 until 31).toList() else (0 until 10).map { it * 30 / 9 }
    }
    val maxGraphicBoost = remember(levels, activeGraphicIndices) {
        activeGraphicIndices.maxOfOrNull { idx -> levels.getOrElse(idx) { 0f } }?.coerceAtLeast(0f) ?: 0f
    }
    val estimatedPeakDb = (if (enabled) maxGraphicBoost else 0f) + preamp
    val autoPreampTarget = (-maxGraphicBoost).coerceIn(-12f, 0f)
    val needsAutoPreamp = enabled && maxGraphicBoost > 0.5f && estimatedPeakDb > 0.5f

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(listOf(ShyntaxBackgroundTop, ShyntaxBackground, ShyntaxBackground))
            )
            .testTag(ShyntaxTestTags.EQUALIZER_SCREEN)
    ) {
        // Full-screen studio top bar (sticky, never scrolls away)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 6.dp, end = 14.dp, top = 8.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(
                onClick = onDismiss,
                modifier = Modifier
                    .size(44.dp)
                    .testTag(ShyntaxTestTags.EQUALIZER_BACK)
            ) {
                Icon(
                    imageVector = Icons.Default.ArrowBack,
                    contentDescription = "Kembali",
                    tint = ShyntaxText
                )
            }
            Spacer(Modifier.width(2.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "SHYNTAX AUDIO",
                    color = ShyntaxIce,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.6.sp,
                    maxLines = 1,
                    softWrap = false
                )
                Text(
                    text = "Equalizer",
                    color = ShyntaxText,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "Kontrol nada, tempo & efek DSP",
                    color = ShyntaxMuted,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Spacer(Modifier.width(8.dp))
            // Direct master EQ power pill right in the header
            Surface(
                onClick = { onEnabledChange(!enabled) },
                color = if (enabled) ShyntaxSelectedFill else ShyntaxPanelRaised,
                shape = RoundedCornerShape(999.dp),
                border = BorderStroke(
                    1.dp,
                    if (enabled) ShyntaxIce.copy(alpha = 0.55f) else ShyntaxBorder
                )
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .background(
                                if (enabled) ShyntaxIce else ShyntaxMuted.copy(alpha = 0.55f),
                                CircleShape
                            )
                    )
                    Text(
                        text = if (enabled) "AKTIF" else "MATI",
                        color = if (enabled) ShyntaxIce else ShyntaxMuted,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 0.8.sp,
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }
        }

        // Main scrollable studio workspace filling all available height
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 14.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // Compact live RBJ frequency response curve with area fill & parametric band markers
            EqResponseChartCard(
                curve = responseCurve,
                effectiveMode = dspStatus.effectiveMode,
                fallbackActive = dspStatus.fallbackActive,
                hasActiveStreamRate = activeStreamRate != null,
                parametricUnappliedPreview = parametricHasUnappliedEdits,
                eqEnabled = enabled,
                eqModeSummary = if (eqParametricActive) "Parametrik 5-band" else "Grafis $bandCount-band",
                parametricBands = if (tab == 1) freq else emptyList(),
                selectedParamBand = activeParamBand,
                showDetails = showCurveInfo,
                onToggleDetails = { showCurveInfo = !showCurveInfo }
            )

            // Segmented studio tab bar (fits cleanly on 360dp and 411dp without wrapping)
            EqSegmentedTabs(
                selectedIndex = tab,
                onSelect = { tab = it }
            )

            if (tab == 0) {
                // Quick mode & action toolbar: 10/31-band toggle + Auto-Preamp + Reset Flat
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Surface(
                        color = ShyntaxPanel,
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, ShyntaxBorder)
                    ) {
                        Row(modifier = Modifier.padding(3.dp), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                            listOf(10, 31).forEach { n ->
                                val active = bandCount == n
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(if (active) ShyntaxSelectedFill else Color.Transparent)
                                        .clickable { onBandCountChange(n) }
                                        .padding(horizontal = 10.dp, vertical = 6.dp)
                                ) {
                                    Text(
                                        text = "$n-band",
                                        color = if (active) ShyntaxIce else ShyntaxMuted,
                                        fontSize = 11.5.sp,
                                        fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                }
                            }
                        }
                    }

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (needsAutoPreamp) {
                            Surface(
                                onClick = { onPreampChange(snapHalfDb(autoPreampTarget)) },
                                color = ShyntaxWarning.copy(alpha = 0.14f),
                                shape = RoundedCornerShape(10.dp),
                                border = BorderStroke(1.dp, ShyntaxWarning.copy(alpha = 0.45f))
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Icon(Icons.Default.Bolt, null, tint = ShyntaxWarning, modifier = Modifier.size(14.dp))
                                    Text(
                                        text = "Auto-Preamp",
                                        color = ShyntaxWarning,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                }
                            }
                        }
                        Surface(
                            onClick = { selected = "Flat"; onPreset("Flat") },
                            color = ShyntaxPanelRaised,
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(1.dp, ShyntaxBorder)
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Icon(Icons.Default.Refresh, null, tint = ShyntaxIce, modifier = Modifier.size(14.dp))
                                Text(
                                    text = "Flat",
                                    color = ShyntaxText,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }
                    }
                }

                // Preset pill strip
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    builtInPresets.forEach { name ->
                        val isSel = selected == name
                        Surface(
                            onClick = { selected = name; onPreset(name) },
                            color = if (isSel) ShyntaxSelectedFill else ShyntaxPanel,
                            shape = RoundedCornerShape(999.dp),
                            border = BorderStroke(
                                1.dp,
                                if (isSel) ShyntaxIce.copy(alpha = 0.55f) else ShyntaxBorder
                            )
                        ) {
                            Text(
                                text = name,
                                color = if (isSel) ShyntaxIce else ShyntaxText,
                                fontSize = 11.5.sp,
                                fontWeight = if (isSel) FontWeight.Bold else FontWeight.Medium,
                                maxLines = 1,
                                softWrap = false,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                            )
                        }
                    }
                    if (custom.isNotEmpty()) {
                        Box {
                            Surface(
                                onClick = { menu = true },
                                color = if (custom.containsKey(selected)) ShyntaxSelectedFill else ShyntaxPanelRaised,
                                shape = RoundedCornerShape(999.dp),
                                border = BorderStroke(
                                    1.dp,
                                    if (custom.containsKey(selected)) ShyntaxIce.copy(alpha = 0.55f) else ShyntaxBorder
                                )
                            ) {
                                Text(
                                    text = "Preset saya (${custom.size}) ▾",
                                    color = ShyntaxIce,
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    softWrap = false,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                                )
                            }
                            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                                custom.keys.sorted().forEach { name ->
                                    DropdownMenuItem(
                                        text = {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.SpaceBetween,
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
                                                    Icon(
                                                        Icons.Default.Delete,
                                                        contentDescription = "Hapus preset",
                                                        tint = ShyntaxDanger,
                                                        modifier = Modifier.size(16.dp)
                                                    )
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
                            }
                        }
                    }
                }

                // Studio Graphic Equalizer fader console — immediately visible above the fold!
                Surface(
                    color = ShyntaxPanel,
                    shape = RoundedCornerShape(16.dp),
                    border = BorderStroke(1.dp, ShyntaxBorder),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier
                            .padding(vertical = 12.dp)
                            .alpha(if (enabled) 1f else 0.58f)
                    ) {
                        Row(
                            modifier = Modifier
                                .padding(horizontal = 12.dp)
                                .fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "GRAPHIC EQUALIZER • $bandCount BAND",
                                color = ShyntaxText,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 1.1.sp,
                                maxLines = 1
                            )
                            Text(
                                text = "Ketuk 2× fader = 0 dB",
                                color = ShyntaxMuted,
                                fontSize = 10.sp,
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
                                ((maxWidth - 18.dp) / 10).coerceAtLeast(35.dp)
                            } else {
                                42.dp
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                activeGraphicIndices.forEachIndexed { i, source ->
                                    VerticalEqFader(
                                        value = levels.getOrElse(source) { 0f },
                                        label = if (bandCount == 31) eqFreqLabels31[i] else eqFreqLabels10[i],
                                        width = faderWidth,
                                        onValueChange = { next ->
                                            selected = "Custom"
                                            onBandChange(source, next)
                                        }
                                    )
                                }
                            }
                        }
                        if (bandCount == 31) {
                            Text(
                                text = "Geser kiri/kanan untuk menjangkau 20 Hz – 20 kHz",
                                color = ShyntaxMuted,
                                fontSize = 11.sp,
                                modifier = Modifier
                                    .align(Alignment.CenterHorizontally)
                                    .padding(top = 6.dp, start = 10.dp, end = 10.dp),
                                textAlign = TextAlign.Center
                            )
                        }
                    }
                }

                // Preamp, Headroom, Bass Boost & Limiter Studio Card
                Surface(
                    color = ShyntaxPanel,
                    shape = RoundedCornerShape(16.dp),
                    border = BorderStroke(1.dp, ShyntaxBorder),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    text = "PREAMP",
                                    color = ShyntaxText,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    letterSpacing = 1.1.sp
                                )
                                if (abs(preamp) >= 0.1f) {
                                    Text(
                                        text = "0 dB",
                                        color = ShyntaxMuted,
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(6.dp))
                                            .background(ShyntaxPanelRaised)
                                            .clickable { onPreampChange(0f) }
                                            .padding(horizontal = 6.dp, vertical = 2.dp)
                                    )
                                }
                            }
                            Text(
                                text = String.format(Locale.US, "%+.1f dB", preamp),
                                color = if (estimatedPeakDb > 0.5f && enabled) ShyntaxWarning else ShyntaxIce,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold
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
                                    .background(ShyntaxWarning.copy(alpha = 0.1f))
                                    .border(1.dp, ShyntaxWarning.copy(alpha = 0.3f), RoundedCornerShape(10.dp))
                                    .clickable { onPreampChange(snapHalfDb(autoPreampTarget)) }
                                    .padding(horizontal = 10.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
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
                                    fontWeight = FontWeight.Medium,
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }

                        HorizontalDivider(color = ShyntaxBorder.copy(alpha = 0.6f))

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "BASS BOOST",
                                color = ShyntaxText,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 1.1.sp
                            )
                            Text(
                                text = "$bassBoost%",
                                color = ShyntaxIce,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                        ShyntaxAudioSlider(
                            value = bassBoost.toFloat(),
                            onValueChange = { onBassBoostChange(it.roundToInt()) },
                            valueRange = 0f..100f
                        )

                        HorizontalDivider(color = ShyntaxBorder.copy(alpha = 0.6f))

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(end = 8.dp)
                            ) {
                                Text(
                                    text = "LIMITER",
                                    color = ShyntaxText,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    letterSpacing = 1.1.sp
                                )
                                Text(
                                    text = if (limiterEnabled) "Proteksi puncak -1 dBFS aktif" else "Proteksi puncak nonaktif",
                                    color = ShyntaxMuted,
                                    fontSize = 12.sp
                                )
                            }
                            Switch(checked = limiterEnabled, onCheckedChange = onLimiterChange)
                        }
                    }
                }

                // Custom preset manager card
                Surface(
                    color = ShyntaxPanel,
                    shape = RoundedCornerShape(16.dp),
                    border = BorderStroke(1.dp, ShyntaxBorder),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "SIMPAN PRESET KUSTOM",
                            color = ShyntaxText,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 1.1.sp
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedTextField(
                                value = customName,
                                onValueChange = { customName = it.take(22) },
                                modifier = Modifier.weight(1f),
                                singleLine = true,
                                shape = RoundedCornerShape(12.dp),
                                placeholder = { Text("Nama preset baru…", color = ShyntaxMuted, fontSize = 12.sp) },
                                colors = OutlinedTextFieldDefaults.colors(
                                    focusedContainerColor = ShyntaxPanelRaised,
                                    unfocusedContainerColor = ShyntaxBackground,
                                    focusedBorderColor = ShyntaxIce,
                                    unfocusedBorderColor = ShyntaxBorder,
                                    focusedTextColor = ShyntaxText,
                                    unfocusedTextColor = ShyntaxText
                                )
                            )
                            Button(
                                enabled = customName.isNotBlank(),
                                onClick = {
                                    val name = customName.trim()
                                    prefs.edit().putString(name, levels.take(31).joinToString(",")).apply()
                                    custom = custom + (name to levels.take(31))
                                    selected = name
                                    customName = ""
                                },
                                shape = RoundedCornerShape(12.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = ShyntaxIce,
                                    contentColor = ShyntaxOnIce
                                ),
                                modifier = Modifier.heightIn(min = 48.dp)
                            ) {
                                Text("Simpan", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                        if (custom.isNotEmpty()) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                custom.keys.sorted().forEach { name ->
                                    val isSel = selected == name
                                    Surface(
                                        color = if (isSel) ShyntaxSelectedFill else ShyntaxPanelRaised,
                                        shape = RoundedCornerShape(999.dp),
                                        border = BorderStroke(
                                            1.dp,
                                            if (isSel) ShyntaxIce.copy(alpha = 0.5f) else ShyntaxBorder
                                        )
                                    ) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            modifier = Modifier.padding(start = 10.dp, end = 4.dp, top = 4.dp, bottom = 4.dp)
                                        ) {
                                            Text(
                                                text = name,
                                                color = if (isSel) ShyntaxIce else ShyntaxText,
                                                fontSize = 11.5.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                modifier = Modifier.clickable {
                                                    selected = name
                                                    onCustomPresetApply(custom[name] ?: List(31) { 0f })
                                                }
                                            )
                                            Spacer(Modifier.width(4.dp))
                                            Icon(
                                                Icons.Default.Close,
                                                contentDescription = "Hapus $name",
                                                tint = ShyntaxMuted,
                                                modifier = Modifier
                                                    .size(16.dp)
                                                    .clip(CircleShape)
                                                    .clickable {
                                                        prefs.edit().remove(name).apply()
                                                        custom = custom - name
                                                        if (selected == name) selected = "Custom"
                                                    }
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            } else if (tab == 1) {
                val safeBand = activeParamBand.coerceIn(0, (freq.size - 1).coerceAtLeast(0))

                // 5-band interactive selector strip right beneath the curve
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    freq.indices.forEach { i ->
                        val isSel = i == safeBand
                        val g = snapHalfDb(gain[i])
                        val hasGain = abs(g) >= 0.1f
                        Surface(
                            onClick = { activeParamBand = i },
                            color = if (isSel) ShyntaxSelectedFill else ShyntaxPanel,
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(
                                1.dp,
                                when {
                                    isSel -> ShyntaxIce
                                    hasGain -> ShyntaxIce.copy(alpha = 0.35f)
                                    else -> ShyntaxBorder
                                }
                            ),
                            modifier = Modifier.weight(1f)
                        ) {
                            Column(
                                modifier = Modifier.padding(vertical = 8.dp, horizontal = 4.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                Text(
                                    text = "B${i + 1}",
                                    color = if (isSel) ShyntaxIce else ShyntaxMuted,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1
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

                // Focused active band editor with LOGARITHMIC frequency control + fine steppers
                Surface(
                    color = ShyntaxPanel,
                    shape = RoundedCornerShape(16.dp),
                    border = BorderStroke(1.dp, ShyntaxBorder),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column {
                                Text(
                                    text = "BAND ${safeBand + 1} • PEAKING FILTER",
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
                                    }
                                    .padding(horizontal = 8.dp, vertical = 5.dp)
                            )
                        }

                        // Logarithmic Frequency slider + fine steppers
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
                                        modifier = Modifier.widthIn(min = 66.dp)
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

                        // Gain slider with center origin + 0 dB reset
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Text("GAIN", color = ShyntaxMuted, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
                                    if (abs(gain[safeBand]) >= 0.1f) {
                                        Text(
                                            text = "0 dB",
                                            color = ShyntaxMuted,
                                            fontSize = 10.sp,
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(6.dp))
                                                .background(ShyntaxPanelRaised)
                                                .clickable {
                                                    gain = gain.toMutableList().also { it[safeBand] = 0f }
                                                }
                                                .padding(horizontal = 6.dp, vertical = 2.dp)
                                        )
                                    }
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                    StepIconButton(Icons.Default.Remove, "Turunkan gain") {
                                        val next = snapHalfDb(gain[safeBand] - 0.5f)
                                        gain = gain.toMutableList().also { it[safeBand] = next }
                                    }
                                    Text(
                                        text = String.format(Locale.US, "%+.1f dB", snapHalfDb(gain[safeBand])),
                                        color = ShyntaxIce,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Bold,
                                        textAlign = TextAlign.Center,
                                        modifier = Modifier.widthIn(min = 66.dp)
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

                        // Q factor slider with bandwidth descriptor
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
                                    fontWeight = FontWeight.Bold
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

                // Apply & Reset All row
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = {
                            freq = AudioEffectSettings.DEFAULT_PARAMETRIC_FREQUENCIES
                            gain = AudioEffectSettings.DEFAULT_PARAMETRIC_GAINS
                            q = AudioEffectSettings.DEFAULT_PARAMETRIC_QS
                        },
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, ShyntaxBorder),
                        modifier = Modifier.heightIn(min = 48.dp)
                    ) {
                        Text("Reset", color = ShyntaxText, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    }
                    Button(
                        onClick = { onParametricApply(freq, gain, q); onEnabledChange(true) },
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = ShyntaxIce,
                            contentColor = ShyntaxOnIce
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                    ) {
                        Icon(Icons.Default.Check, null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = if (parametricHasUnappliedEdits) "TERAPKAN PARAMETRIC EQ" else "PARAMETRIC EQ AKTIF",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            } else if (tab == 2) {
                Surface(
                    color = ShyntaxPanel,
                    shape = RoundedCornerShape(16.dp),
                    border = BorderStroke(1.dp, ShyntaxBorder),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("TEMPO / KECEPATAN", color = ShyntaxText, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.1.sp)
                            Text(String.format(Locale.US, "%.2f×", speed), color = ShyntaxIce, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                        }
                        ShyntaxAudioSlider(
                            value = speed,
                            onValueChange = { onSpeedChange(((it * 20f).roundToInt() / 20f).coerceIn(0.5f, 2f)) },
                            valueRange = 0.5f..2f
                        )
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            listOf(0.75f, 0.85f, 1.0f, 1.15f, 1.25f, 1.5f).forEach { presetSpeed ->
                                val isSel = abs(speed - presetSpeed) < 0.02f
                                Surface(
                                    onClick = { onSpeedChange(presetSpeed) },
                                    color = if (isSel) ShyntaxSelectedFill else ShyntaxPanelRaised,
                                    shape = RoundedCornerShape(999.dp),
                                    border = BorderStroke(1.dp, if (isSel) ShyntaxIce.copy(alpha = 0.55f) else ShyntaxBorder)
                                ) {
                                    Text(
                                        text = String.format(Locale.US, "%.2g×", presetSpeed),
                                        color = if (isSel) ShyntaxIce else ShyntaxText,
                                        fontSize = 11.sp,
                                        fontWeight = if (isSel) FontWeight.Bold else FontWeight.Medium,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                                    )
                                }
                            }
                        }

                        HorizontalDivider(color = ShyntaxBorder.copy(alpha = 0.6f))

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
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
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            listOf(-2, -1, 0, 1, 2).forEach { semi ->
                                val isSel = pitchSemitones == semi
                                Surface(
                                    onClick = { onPitchChange(semi) },
                                    color = if (isSel) ShyntaxSelectedFill else ShyntaxPanelRaised,
                                    shape = RoundedCornerShape(999.dp),
                                    border = BorderStroke(1.dp, if (isSel) ShyntaxIce.copy(alpha = 0.55f) else ShyntaxBorder),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text(
                                        text = if (semi > 0) "+$semi" else "$semi",
                                        color = if (isSel) ShyntaxIce else ShyntaxText,
                                        fontSize = 11.5.sp,
                                        fontWeight = if (isSel) FontWeight.Bold else FontWeight.Medium,
                                        textAlign = TextAlign.Center,
                                        modifier = Modifier.padding(vertical = 6.dp)
                                    )
                                }
                            }
                        }

                        OutlinedButton(
                            onClick = onResetPlayback,
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, ShyntaxBorder),
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 44.dp)
                        ) {
                            Icon(Icons.Default.Refresh, null, tint = ShyntaxIce, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("RESET TEMPO & PITCH", color = ShyntaxIce, fontSize = 11.5.sp, fontWeight = FontWeight.Bold)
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

                Surface(
                    color = ShyntaxPanel,
                    shape = RoundedCornerShape(16.dp),
                    border = BorderStroke(1.dp, ShyntaxBorder),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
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

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedButton(
                                onClick = {
                                    dspB = 0f; dspT = 0f; dspW = 0f; dspL = 0f
                                    onDspChange(0, 0, 0, 0)
                                },
                                shape = RoundedCornerShape(12.dp),
                                border = BorderStroke(1.dp, ShyntaxBorder),
                                modifier = Modifier.heightIn(min = 48.dp)
                            ) {
                                Text("Reset", color = ShyntaxText, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            }
                            Button(
                                onClick = { onDspChange(dspB.roundToInt(), dspT.roundToInt(), dspW.roundToInt(), dspL.roundToInt()) },
                                shape = RoundedCornerShape(12.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = ShyntaxIce,
                                    contentColor = ShyntaxOnIce
                                ),
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                            ) {
                                Text("TERAPKAN DSP", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }
                ReverbPanel(reverb = reverb, onReverbChange = onReverbChange)
            }

            Spacer(Modifier.height(8.dp))
        }

        // Full-width edge-to-edge bottom navigation + mini-player dock
        bottomBar()
    }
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
    Surface(
        color = ShyntaxPanel,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, ShyntaxBorder),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            items.forEachIndexed { idx, (label, weight) ->
                val isSelected = selectedIndex == idx
                Box(
                    modifier = Modifier
                        .weight(weight)
                        .clip(RoundedCornerShape(10.dp))
                        .background(if (isSelected) ShyntaxSelectedFill else Color.Transparent)
                        .then(
                            if (isSelected) Modifier.border(1.dp, ShyntaxIce.copy(alpha = 0.38f), RoundedCornerShape(10.dp))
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
private fun ShyntaxAudioSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    valueRange: ClosedFloatingPointRange<Float>,
    modifier: Modifier = Modifier,
    centerOrigin: Boolean = false
) {
    val span = (valueRange.endInclusive - valueRange.start).coerceAtLeast(1e-4f)
    Slider(
        value = value.coerceIn(valueRange.start, valueRange.endInclusive),
        onValueChange = onValueChange,
        valueRange = valueRange,
        modifier = modifier
            .fillMaxWidth()
            .height(28.dp),
        thumb = {
            Box(
                modifier = Modifier
                    .size(16.dp)
                    .background(ShyntaxText, CircleShape)
                    .border(2.dp, ShyntaxIce, CircleShape)
            )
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
                    drawLine(
                        color = ShyntaxIce,
                        start = Offset(zeroX, cy),
                        end = Offset(valX, cy),
                        strokeWidth = trackH,
                        cap = StrokeCap.Round
                    )
                } else {
                    drawLine(
                        color = ShyntaxIce,
                        start = Offset(0f, cy),
                        end = Offset(size.width * fraction, cy),
                        strokeWidth = trackH,
                        cap = StrokeCap.Round
                    )
                }
            }
        }
    )
}

@Composable
private fun StepIconButton(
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
    eqEnabled: Boolean,
    eqModeSummary: String,
    parametricBands: List<Float>,
    selectedParamBand: Int,
    showDetails: Boolean,
    onToggleDetails: () -> Unit
) {
    val isBypass = effectiveMode == EffectiveDspMode.BYPASS
    val isNative = effectiveMode == EffectiveDspMode.NATIVE
    val scale = curve.scaleHalfRangeDb
    val rateLabel = AudioCapabilityFormatter.formatRateHz(curve.sampleRateHz) +
        if (hasActiveStreamRate) " aktif" else " asumsi"

    val modeBadgeText = when {
        isBypass -> "BYPASS"
        isNative -> "NATIVE RUST"
        fallbackActive -> "FALLBACK LEGACY"
        else -> "MODE LEGACY"
    }
    val modeBadgeColor = when {
        isNative -> ShyntaxIce
        isBypass -> ShyntaxMuted
        else -> ShyntaxWarning
    }

    Surface(
        color = ShyntaxPanel,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, ShyntaxBorder),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "RESPONS FREKUENSI • ${if (eqEnabled) eqModeSummary else "Bypass Band"}",
                    color = ShyntaxMuted,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.8.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Spacer(Modifier.width(6.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = modeBadgeText,
                        color = modeBadgeColor,
                        fontSize = 9.5.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier
                            .background(ShyntaxPanelRaised, RoundedCornerShape(6.dp))
                            .border(1.dp, modeBadgeColor.copy(alpha = 0.28f), RoundedCornerShape(6.dp))
                            .padding(horizontal = 6.dp, vertical = 2.dp)
                    )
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

            // Chart body: left dB labels + log-frequency canvas with soft gradient fill
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(106.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(
                    modifier = Modifier
                        .width(32.dp)
                        .fillMaxHeight(),
                    verticalArrangement = Arrangement.SpaceBetween,
                    horizontalAlignment = Alignment.End
                ) {
                    Text("+$scale", color = ShyntaxMuted, fontSize = 9.5.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                    Text("0 dB", color = ShyntaxText, fontSize = 9.5.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                    Text("-$scale", color = ShyntaxMuted, fontSize = 9.5.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                }
                Spacer(Modifier.width(6.dp))
                Canvas(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                ) {
                    val padY = 6.dp.toPx()
                    val plotHeight = (size.height - padY * 2f).coerceAtLeast(1f)
                    val zeroY = padY + plotHeight / 2f

                    // Horizontal grid lines (+scale, +scale/2, 0, -scale/2, -scale)
                    for (i in 0..4) {
                        val y = padY + plotHeight * i / 4f
                        val isZero = i == 2
                        drawLine(
                            color = if (isZero) ShyntaxText.copy(alpha = 0.28f) else ShyntaxText.copy(alpha = 0.08f),
                            start = Offset(0f, y),
                            end = Offset(size.width, y),
                            strokeWidth = if (isZero) 1.2.dp.toPx() else 1.dp.toPx()
                        )
                    }

                    // Vertical log-frequency grid lines at 63 Hz, 200 Hz, 1 kHz, 2 kHz, 8 kHz
                    listOf(63.0, 200.0, 1_000.0, 2_000.0, 8_000.0).forEach { freqMark ->
                        val x = size.width * EqResponse.logPositionFor(freqMark)
                        drawLine(
                            color = ShyntaxText.copy(alpha = 0.07f),
                            start = Offset(x, padY),
                            end = Offset(x, size.height - padY),
                            strokeWidth = 1.dp.toPx()
                        )
                    }

                    if (isBypass) {
                        drawLine(
                            color = ShyntaxMuted,
                            start = Offset(0f, zeroY),
                            end = Offset(size.width, zeroY),
                            strokeWidth = 2.2.dp.toPx(),
                            cap = StrokeCap.Round
                        )
                    } else if (curve.points.isNotEmpty()) {
                        val path = Path()
                        val fillPath = Path()
                        val halfRange = scale.toFloat().coerceAtLeast(12f)
                        curve.points.forEachIndexed { idx, pt ->
                            val x = size.width * pt.logPosition
                            val normalized = (pt.magnitudeDb.toFloat() / halfRange).coerceIn(-1f, 1f)
                            val y = zeroY - normalized * (plotHeight / 2f)
                            if (idx == 0) {
                                path.moveTo(x, y)
                                fillPath.moveTo(x, zeroY)
                                fillPath.lineTo(x, y)
                            } else {
                                path.lineTo(x, y)
                                fillPath.lineTo(x, y)
                            }
                        }
                        val lastX = size.width * curve.points.last().logPosition
                        fillPath.lineTo(lastX, zeroY)
                        fillPath.close()

                        drawPath(
                            path = fillPath,
                            color = ShyntaxIce.copy(alpha = if (isNative) 0.16f else 0.10f)
                        )

                        val stroke = if (isNative) {
                            Stroke(
                                width = 2.4.dp.toPx(),
                                cap = StrokeCap.Round,
                                join = StrokeJoin.Round
                            )
                        } else {
                            Stroke(
                                width = 2.dp.toPx(),
                                cap = StrokeCap.Round,
                                join = StrokeJoin.Round,
                                pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 8f), 0f)
                            )
                        }
                        drawPath(
                            path = path,
                            color = if (isNative) ShyntaxIce else ShyntaxIce.copy(alpha = 0.72f),
                            style = stroke
                        )

                        // Parametric band handle markers along the curve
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
                                        drawCircle(
                                            color = ShyntaxIce.copy(alpha = 0.28f),
                                            radius = 9.dp.toPx(),
                                            center = Offset(mx, my)
                                        )
                                    }
                                    drawCircle(
                                        color = if (isSel) ShyntaxText else ShyntaxPanelRaised,
                                        radius = if (isSel) 5.dp.toPx() else 3.8.dp.toPx(),
                                        center = Offset(mx, my)
                                    )
                                    drawCircle(
                                        color = ShyntaxIce,
                                        radius = if (isSel) 3.dp.toPx() else 2.2.dp.toPx(),
                                        center = Offset(mx, my)
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Log frequency axis aligned to the canvas area
            Row(modifier = Modifier.fillMaxWidth()) {
                Spacer(Modifier.width(38.dp))
                Row(
                    modifier = Modifier.weight(1f),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    listOf("20", "200", "2k", "20k Hz").forEach { tick ->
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

            // Compact 1-line summary by default; tap info icon to reveal full technical scope
            val compactCaption = when {
                isBypass -> "Mode Bypass • EQ tidak diproses ($rateLabel)"
                isNative -> "Model biquad RBJ Native • $rateLabel • ±$scale dB"
                fallbackActive -> "Fallback Legacy • kurva putus-putus model Native ($rateLabel)"
                else -> "Mode Legacy • kurva putus-putus model Native ($rateLabel)"
            }
            Text(
                text = compactCaption,
                color = if (isNative || isBypass) ShyntaxMuted else ShyntaxWarning,
                fontSize = 11.sp,
                maxLines = if (showDetails) 3 else 1,
                overflow = TextOverflow.Ellipsis
            )

            if (showDetails) {
                val detailCaption = when {
                    isBypass -> "Mode Bypass aktif — EQ dan kontrol nada dilewati."
                    isNative -> "Respons dihitung langsung dari koefisien biquad RBJ Native (Rust) pada $rateLabel."
                    else -> "Pada mode Legacy, EQ perangkat Android (umumnya 5 band) menghasilkan respons berbeda dari kurva model Native."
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
    width: Dp = 42.dp,
    onValueChange: (Float) -> Unit
) {
    val v = value.coerceIn(-12f, 12f)
    val latestOnChange by rememberUpdatedState(onValueChange)
    val isNonZero = abs(snapHalfDb(v)) >= 0.1f

    Column(
        modifier = Modifier.width(width),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        Text(
            text = formatDbCompact(v),
            color = if (isNonZero) ShyntaxIce else ShyntaxMuted,
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            softWrap = false
        )
        Canvas(
            modifier = Modifier
                .width((width - 2.dp).coerceAtLeast(32.dp))
                .height(152.dp)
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

            // Subtle scale ticks (+12, +6, 0, -6, -12)
            for (step in 0..4) {
                val ty = top + (bottom - top) * step / 4f
                val isCenter = step == 2
                val halfTick = if (isCenter) 9.dp.toPx() else 5.dp.toPx()
                drawLine(
                    color = if (isCenter) ShyntaxText.copy(alpha = 0.34f) else ShyntaxText.copy(alpha = 0.10f),
                    start = Offset(x - halfTick, ty),
                    end = Offset(x + halfTick, ty),
                    strokeWidth = if (isCenter) 1.2.dp.toPx() else 1.dp.toPx(),
                    cap = StrokeCap.Round
                )
            }

            // Rail background
            drawLine(
                color = ShyntaxInactiveTrack,
                start = Offset(x, top),
                end = Offset(x, bottom),
                strokeWidth = 4.5.dp.toPx(),
                cap = StrokeCap.Round
            )

            // Active boost/cut bar from 0 dB center
            if (isNonZero) {
                drawLine(
                    color = if (v > 0f) ShyntaxIce else ShyntaxIce.copy(alpha = 0.65f),
                    start = Offset(x, zero),
                    end = Offset(x, thumb),
                    strokeWidth = 4.5.dp.toPx(),
                    cap = StrokeCap.Round
                )
            }

            // Studio dual-ring thumb
            if (isNonZero) {
                drawCircle(
                    color = ShyntaxIce.copy(alpha = 0.22f),
                    radius = 10.dp.toPx(),
                    center = Offset(x, thumb)
                )
            }
            drawCircle(ShyntaxText, 7.2.dp.toPx(), Offset(x, thumb))
            drawCircle(if (isNonZero) ShyntaxIce else ShyntaxMuted, 4.dp.toPx(), Offset(x, thumb))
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

            // 270° background arc + glowing active arc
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

            // Inner dial cap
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
    Surface(
        color = ShyntaxPanel,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, ShyntaxBorder),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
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

            // 1-tap horizontal Reverb preset pills
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                presets.forEach { (name, preset) ->
                    val isSel = rv.enabled && activePresetName == name
                    Surface(
                        onClick = {
                            activePresetName = name
                            update(preset)
                        },
                        color = if (isSel) ShyntaxSelectedFill else ShyntaxPanelRaised,
                        shape = RoundedCornerShape(999.dp),
                        border = BorderStroke(1.dp, if (isSel) ShyntaxIce.copy(alpha = 0.55f) else ShyntaxBorder)
                    ) {
                        Text(
                            text = name,
                            color = if (isSel) ShyntaxIce else ShyntaxText,
                            fontSize = 11.sp,
                            fontWeight = if (isSel) FontWeight.Bold else FontWeight.Medium,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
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

            HorizontalDivider(color = ShyntaxBorder.copy(alpha = 0.6f))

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
