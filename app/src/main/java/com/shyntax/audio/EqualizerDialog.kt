package com.shyntax.audio

import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

private val eqFreqLabels31 = listOf(
    "20", "25", "31", "40", "50", "63", "80", "100", "125", "160",
    "200", "250", "315", "400", "500", "630", "800", "1k", "1.25k", "1.6k",
    "2k", "2.5k", "3.15k", "4k", "5k", "6.3k", "8k", "10k", "12.5k", "16k", "20k"
)
private val eqFreqLabels10 = listOf("31", "62", "125", "250", "500", "1k", "2k", "4k", "8k", "16k")

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun EqualizerDialog(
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
    bottomBar: @androidx.compose.runtime.Composable () -> Unit = {}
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
    var tab by remember { mutableIntStateOf(initialTab.coerceIn(0, 3)) }
    var selected by remember { mutableStateOf("Custom") }
    var freq by remember(parametricFrequencies) { mutableStateOf(parametricFrequencies) }
    var gain by remember(parametricGains) { mutableStateOf(parametricGains) }
    var q by remember(parametricQs) { mutableStateOf(parametricQs) }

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

    androidx.compose.material3.ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = ShyntaxBackground
    ) {
        Column(Modifier.padding(horizontal = 16.dp)) {
            run {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    "SHYNTAX",
                    color = ShyntaxIce,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 2.sp
                )
                Text(
                    "Equalizer",
                    color = ShyntaxText,
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    "Kontrol nada, tempo & efek DSP",
                    color = ShyntaxMuted,
                    fontSize = 12.sp
                )
            }
            }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 520.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                // Master EQ toggle
                Surface(
                    color = ShyntaxPanel,
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, ShyntaxBorder),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .padding(end = 8.dp)
                        ) {
                            Text(
                                text = if (enabled) "EQUALIZER AKTIF" else "EQUALIZER NONAKTIF",
                                color = if (enabled) ShyntaxIce else ShyntaxMuted,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 1.2.sp
                            )
                            Text(
                                text = if (enabled) {
                                    if (eqParametricActive) "Mode parametrik 5-band aktif"
                                    else "Mode grafis $bandCount-band aktif"
                                } else {
                                    "Band EQ dilewati (preamp & shelf tetap tampil di kurva Native)"
                                },
                                color = ShyntaxText,
                                fontSize = 12.sp
                            )
                        }
                        Switch(checked = enabled, onCheckedChange = onEnabledChange)
                    }
                }

                // Computed Native (Rust) RBJ frequency response chart
                EqResponseChartCard(
                    curve = responseCurve,
                    effectiveMode = dspStatus.effectiveMode,
                    fallbackActive = dspStatus.fallbackActive,
                    hasActiveStreamRate = activeStreamRate != null,
                    parametricUnappliedPreview = parametricHasUnappliedEdits
                )

                // Scrollable 4-tab bar so labels never wrap awkwardly on 360 dp phones
                ScrollableTabRow(
                    selectedTabIndex = tab,
                    containerColor = ShyntaxBackground,
                    contentColor = ShyntaxIce,
                    edgePadding = 0.dp
                ) {
                    listOf("Grafis", "Parametrik", "Tempo/Pitch", "DSP").forEachIndexed { idx, label ->
                        Tab(
                            selected = tab == idx,
                            onClick = { tab = idx },
                            text = {
                                Text(
                                    text = label,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        )
                    }
                }

                if (tab == 0) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        ShyntaxSectionHeader("Jumlah Band")
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf(10, 31).forEach { n ->
                                FilterChip(
                                    selected = bandCount == n,
                                    onClick = { onBandCountChange(n) },
                                    label = { Text("$n-band", fontSize = 12.sp, maxLines = 1) }
                                )
                            }
                        }
                    }

                    Surface(
                        color = ShyntaxPanel,
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.dp, ShyntaxBorder),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text("PREAMP", color = ShyntaxText, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.1.sp)
                                Text(String.format(Locale.US, "%+.1f dB", preamp), color = ShyntaxIce, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            }
                            Slider(value = preamp, onValueChange = onPreampChange, valueRange = -12f..12f)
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
                                    Text("LIMITER", color = ShyntaxText, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.1.sp)
                                    Text(
                                        if (limiterEnabled) "Proteksi puncak -1 dBFS aktif" else "Proteksi puncak nonaktif",
                                        color = ShyntaxMuted,
                                        fontSize = 12.sp
                                    )
                                }
                                Switch(checked = limiterEnabled, onCheckedChange = onLimiterChange)
                            }
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text("BASS BOOST", color = ShyntaxText, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.1.sp)
                                Text("$bassBoost%", color = ShyntaxIce, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            }
                            Slider(
                                value = bassBoost.toFloat(),
                                onValueChange = { onBassBoostChange(it.roundToInt()) },
                                valueRange = 0f..100f
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        ShyntaxSectionHeader("Preset")
                        TextButton(
                            onClick = { selected = "Flat"; onPreset("Flat") },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                        ) {
                            Text("RESET FLAT", color = ShyntaxIce, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                        }
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        listOf("Flat", "Bass", "Treble", "Vocal", "Rock", "Jazz", "Pop", "Classical").forEach { name ->
                            FilterChip(
                                selected = selected == name,
                                onClick = { selected = name; onPreset(name) },
                                label = { Text(name, fontSize = 12.sp, maxLines = 1) }
                            )
                        }
                        if (custom.isNotEmpty()) {
                            Box {
                                FilterChip(
                                    selected = false,
                                    onClick = { menu = true },
                                    label = { Text("Preset saya ▾", fontSize = 12.sp, maxLines = 1) }
                                )
                                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                                    custom.keys.sorted().forEach { name ->
                                        DropdownMenuItem(
                                            text = { Text(name) },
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

                    Surface(
                        color = ShyntaxPanel,
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.dp, ShyntaxBorder),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(vertical = 10.dp)) {
                            Row(
                                modifier = Modifier
                                    .padding(horizontal = 12.dp)
                                    .fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text("GRAPHIC EQUALIZER", color = ShyntaxText, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.1.sp)
                                Text(if (bandCount == 31) "31 BAND" else "10 BAND", color = ShyntaxIce, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState())
                                    .padding(top = 8.dp, start = 6.dp, end = 6.dp),
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                val indices = if (bandCount == 31) (0 until 31).toList() else (0 until 10).map { it * 30 / 9 }
                                indices.forEachIndexed { i, source ->
                                    VerticalEqFader(
                                        value = levels.getOrElse(source) { 0f },
                                        label = if (bandCount == 31) eqFreqLabels31[i] else eqFreqLabels10[i]
                                    ) {
                                        selected = "Custom"
                                        onBandChange(source, it)
                                    }
                                }
                            }
                            Text(
                                "Geser horizontal untuk melihat semua frekuensi",
                                color = ShyntaxMuted,
                                fontSize = 12.sp,
                                modifier = Modifier
                                    .align(Alignment.CenterHorizontally)
                                    .padding(top = 6.dp, start = 8.dp, end = 8.dp),
                                textAlign = TextAlign.Center
                            )
                        }
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedTextField(
                            value = customName,
                            onValueChange = { customName = it.take(22) },
                            modifier = Modifier.weight(1f),
                            singleLine = true,
                            placeholder = { Text("Nama preset", color = ShyntaxMuted, fontSize = 12.sp) }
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
                            modifier = Modifier.heightIn(min = 48.dp)
                        ) {
                            Text("Simpan", fontSize = 12.sp)
                        }
                    }
                } else if (tab == 1) {
                    Text(
                        "Parametrik 5-band • frekuensi, gain, dan Q",
                        color = ShyntaxMuted,
                        fontSize = 12.sp
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        freq.forEachIndexed { i, f ->
                            Surface(
                                color = ShyntaxPanel,
                                shape = RoundedCornerShape(13.dp),
                                border = BorderStroke(1.dp, ShyntaxBorder),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(
                                    modifier = Modifier.padding(10.dp),
                                    verticalArrangement = Arrangement.spacedBy(2.dp)
                                ) {
                                    Text(
                                        "Band ${i + 1} • ${f.roundToInt()} Hz",
                                        color = ShyntaxText,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                    Slider(
                                        value = f,
                                        onValueChange = { v -> freq = freq.toMutableList().also { it[i] = v } },
                                        valueRange = 40f..16000f
                                    )
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text("Gain", color = ShyntaxMuted, fontSize = 12.sp, modifier = Modifier.width(36.dp))
                                        Slider(
                                            value = gain[i],
                                            onValueChange = { v -> gain = gain.toMutableList().also { it[i] = v } },
                                            valueRange = -12f..12f,
                                            modifier = Modifier.weight(1f)
                                        )
                                        Text(
                                            "${gain[i].roundToInt()} dB",
                                            color = ShyntaxIce,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            textAlign = TextAlign.End,
                                            modifier = Modifier.width(46.dp)
                                        )
                                    }
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text("Q", color = ShyntaxMuted, fontSize = 12.sp, modifier = Modifier.width(36.dp))
                                        Slider(
                                            value = q[i],
                                            onValueChange = { v -> q = q.toMutableList().also { it[i] = v } },
                                            valueRange = 0.3f..4f,
                                            modifier = Modifier.weight(1f)
                                        )
                                        Text(
                                            String.format(Locale.US, "%.1f", q[i]),
                                            color = ShyntaxIce,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            textAlign = TextAlign.End,
                                            modifier = Modifier.width(46.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                    Button(
                        onClick = { onParametricApply(freq, gain, q); onEnabledChange(true) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                    ) {
                        Text("TERAPKAN PARAMETRIC EQ", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                } else if (tab == 2) {
                    Surface(
                        color = ShyntaxPanel,
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.dp, ShyntaxBorder),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text("TEMPO / KECEPATAN", color = ShyntaxText, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.1.sp)
                                Text(String.format(Locale.US, "%.2f×", speed), color = ShyntaxIce, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            }
                            Slider(value = speed, onValueChange = onSpeedChange, valueRange = 0.5f..2f)
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text("50%", color = ShyntaxMuted, fontSize = 11.sp)
                                Text("100%", color = ShyntaxMuted, fontSize = 11.sp)
                                Text("200%", color = ShyntaxMuted, fontSize = 11.sp)
                            }
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text("PITCH", color = ShyntaxText, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.1.sp)
                                Text(
                                    "${if (pitchSemitones > 0) "+" else ""}$pitchSemitones semitone",
                                    color = ShyntaxIce,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                            Slider(
                                value = pitchSemitones.toFloat(),
                                onValueChange = { onPitchChange(it.toInt()) },
                                valueRange = -12f..12f,
                                steps = 23
                            )
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text("-12", color = ShyntaxMuted, fontSize = 11.sp)
                                Text("0", color = ShyntaxMuted, fontSize = 11.sp)
                                Text("+12", color = ShyntaxMuted, fontSize = 11.sp)
                            }
                            TextButton(
                                onClick = onResetPlayback,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                            ) {
                                Text("RESET TEMPO & PITCH", color = ShyntaxIce, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                            }
                            Text(
                                "Tempo dan pitch diproses oleh Media3. Kualitas time-stretch bergantung pada codec dan perangkat.",
                                color = ShyntaxMuted,
                                fontSize = 12.sp
                            )
                        }
                    }
                } else {
                    var dspB by remember(dspBass) { mutableFloatStateOf(dspBass.toFloat()) }
                    var dspT by remember(dspTreble) { mutableFloatStateOf(dspTreble.toFloat()) }
                    var dspW by remember(dspWidth) { mutableFloatStateOf(dspWidth.toFloat()) }
                    var dspL by remember(dspLoudness) { mutableFloatStateOf(dspLoudness.toFloat()) }
                    val dspSliderColors = SliderDefaults.colors(
                        thumbColor = ShyntaxText,
                        activeTrackColor = ShyntaxIce,
                        inactiveTrackColor = ShyntaxInactiveTrack
                    )
                    Surface(
                        color = ShyntaxPanel,
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.dp, ShyntaxBorder),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text("BASS BOOST", color = ShyntaxText, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.1.sp)
                                Text("${dspB.toInt()}%", color = ShyntaxIce, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            }
                            Slider(value = dspB, onValueChange = { dspB = it }, valueRange = 0f..100f, colors = dspSliderColors)
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text("TREBLE", color = ShyntaxText, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.1.sp)
                                Text("${dspT.toInt()} dB", color = ShyntaxIce, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            }
                            Slider(value = dspT, onValueChange = { dspT = it }, valueRange = -12f..12f, colors = dspSliderColors)
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text("STEREO WIDTH", color = ShyntaxText, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.1.sp)
                                Text("${dspW.toInt()}%", color = ShyntaxIce, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            }
                            Slider(value = dspW, onValueChange = { dspW = it }, valueRange = 0f..100f, colors = dspSliderColors)
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text("LOUDNESS ENHANCER", color = ShyntaxText, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.1.sp)
                                Text("${dspL.toInt()} mB", color = ShyntaxIce, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            }
                            Slider(value = dspL, onValueChange = { dspL = it }, valueRange = 0f..1000f, steps = 19, colors = dspSliderColors)
                            Text(dspStatus.dspPanelStatusNote, color = ShyntaxMuted, fontSize = 12.sp)
                            Spacer(Modifier.height(4.dp))
                            Button(
                                onClick = { onDspChange(dspB.toInt(), dspT.toInt(), dspW.toInt(), dspL.toInt()) },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                            ) {
                                Text("TERAPKAN DSP", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                    ReverbPanel(reverb = reverb, onReverbChange = onReverbChange)
                }
            }
            TextButton(onClick = onDismiss) {
                Text("SELESAI", color = ShyntaxIce, fontWeight = FontWeight.Bold)
            }
            bottomBar()
        }
    }
}

@Composable
private fun EqResponseChartCard(
    curve: EqResponseCurve,
    effectiveMode: EffectiveDspMode,
    fallbackActive: Boolean,
    hasActiveStreamRate: Boolean,
    parametricUnappliedPreview: Boolean
) {
    val isBypass = effectiveMode == EffectiveDspMode.BYPASS
    val isNative = effectiveMode == EffectiveDspMode.NATIVE
    val scale = curve.scaleHalfRangeDb
    val rateLabel = AudioCapabilityFormatter.formatRateHz(curve.sampleRateHz) +
        if (hasActiveStreamRate) ", aliran aktif" else ", asumsi"

    val modeBadgeText = when {
        isBypass -> "BYPASS • TIDAK AKTIF"
        isNative -> "NATIVE (RUST)"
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
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, ShyntaxBorder),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "RESPONS NADA (MODEL RUST)",
                    color = ShyntaxMuted,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = modeBadgeText,
                    color = modeBadgeColor,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier
                        .background(ShyntaxPanelRaised, RoundedCornerShape(6.dp))
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                )
            }

            // Chart body: left dB labels + log-frequency canvas
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(108.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(
                    modifier = Modifier
                        .width(34.dp)
                        .fillMaxHeight(),
                    verticalArrangement = Arrangement.SpaceBetween,
                    horizontalAlignment = Alignment.End
                ) {
                    Text("+$scale", color = ShyntaxMuted, fontSize = 10.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                    Text("0 dB", color = ShyntaxText, fontSize = 10.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                    Text("-$scale", color = ShyntaxMuted, fontSize = 10.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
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

                    // Vertical log-frequency grid lines at 200 Hz and 2 kHz (exact thirds of 20 Hz..20 kHz)
                    listOf(200.0, 2_000.0).forEach { freqMark ->
                        val x = size.width * EqResponse.logPositionFor(freqMark)
                        drawLine(
                            color = ShyntaxText.copy(alpha = 0.08f),
                            start = Offset(x, padY),
                            end = Offset(x, size.height - padY),
                            strokeWidth = 1.dp.toPx()
                        )
                    }

                    if (isBypass) {
                        // Bypass: flat 0 dB active response line
                        drawLine(
                            color = ShyntaxMuted,
                            start = Offset(0f, zeroY),
                            end = Offset(size.width, zeroY),
                            strokeWidth = 2.2.dp.toPx(),
                            cap = StrokeCap.Round
                        )
                    } else if (curve.points.isNotEmpty()) {
                        val path = Path()
                        val halfRange = scale.toFloat().coerceAtLeast(12f)
                        curve.points.forEachIndexed { idx, pt ->
                            val x = size.width * pt.logPosition
                            val normalized = (pt.magnitudeDb.toFloat() / halfRange).coerceIn(-1f, 1f)
                            val y = zeroY - normalized * (plotHeight / 2f)
                            if (idx == 0) path.moveTo(x, y) else path.lineTo(x, y)
                        }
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
                            color = if (isNative) ShyntaxIce else ShyntaxIce.copy(alpha = 0.58f),
                            style = stroke
                        )
                    }
                }
            }

            // Log frequency axis aligned to the canvas area
            Row(modifier = Modifier.fillMaxWidth()) {
                Spacer(Modifier.width(40.dp))
                Row(
                    modifier = Modifier.weight(1f),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    listOf("20", "200", "2k", "20k Hz").forEach { tick ->
                        Text(
                            text = tick,
                            color = ShyntaxMuted,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
            }

            if (parametricUnappliedPreview) {
                Text(
                    text = "Pratinjau parametrik lokal — ketuk Terapkan untuk mengaktifkan.",
                    color = ShyntaxWarning,
                    fontSize = 12.sp
                )
            }

            val modeCaption = when {
                isBypass ->
                    "Mode Bypass aktif — EQ dan kontrol nada tidak diproses ($rateLabel)."
                isNative ->
                    "Perhitungan biquad RBJ Native pada $rateLabel (skala ±$scale dB)."
                fallbackActive ->
                    "Fallback ke Legacy aktif — kurva putus-putus adalah model Native ($rateLabel); EQ sesi Android menghasilkan respons berbeda."
                else ->
                    "Mode Legacy aktif — kurva putus-putus adalah model Native ($rateLabel); EQ perangkat Android (umumnya 5 band) menghasilkan respons berbeda."
            }
            Text(
                text = modeCaption,
                color = if (isNative || isBypass) ShyntaxMuted else ShyntaxWarning,
                fontSize = 12.sp
            )
            Text(
                text = "Mencakup preamp, EQ aktif, bass shelf 100 Hz, dan treble shelf 6,3 kHz. Tidak mencakup loudness, reverb, width, dan limiter.",
                color = ShyntaxMuted,
                fontSize = 12.sp
            )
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
    onValueChange: (Float) -> Unit
) {
    val v = value.coerceIn(-12f, 12f)
    Column(
        modifier = Modifier.width(42.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        Text(
            text = v.roundToInt().toString(),
            color = ShyntaxIce,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            softWrap = false
        )
        Canvas(
            modifier = Modifier
                .width(36.dp)
                .height(132.dp)
                .pointerInput(Unit) {
                    detectTapGestures { p ->
                        onValueChange((12f - p.y / size.height * 24f).coerceIn(-12f, 12f))
                    }
                }
                .pointerInput(Unit) {
                    detectDragGestures { c, _ ->
                        onValueChange((12f - c.position.y / size.height * 24f).coerceIn(-12f, 12f))
                    }
                }
        ) {
            val x = size.width / 2f
            val top = 6.dp.toPx()
            val bottom = size.height - 6.dp.toPx()
            val zero = (top + bottom) / 2f
            val thumb = top + ((12f - v) / 24f) * (bottom - top)
            drawLine(ShyntaxInactiveTrack, Offset(x, top), Offset(x, bottom), 4.dp.toPx(), cap = StrokeCap.Round)
            drawLine(ShyntaxIce.copy(alpha = 0.75f), Offset(x, zero), Offset(x, thumb), 4.dp.toPx(), cap = StrokeCap.Round)
            drawLine(ShyntaxText.copy(alpha = 0.35f), Offset(x - 8.dp.toPx(), zero), Offset(x + 8.dp.toPx(), zero), 1.dp.toPx())
            drawCircle(ShyntaxText, 7.dp.toPx(), Offset(x, thumb))
            drawCircle(ShyntaxIce, 4.dp.toPx(), Offset(x, thumb))
        }
        Text(
            text = label,
            color = ShyntaxMuted,
            fontSize = 10.sp,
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
    onValueChange: (Float) -> Unit
) {
    val current by rememberUpdatedState(value)
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        Canvas(
            modifier = Modifier
                .size(knobSize)
                .pointerInput(label) {
                    detectDragGestures { _, drag ->
                        onValueChange((current - drag.y / 160f).coerceIn(0f, 1f))
                    }
                }
        ) {
            val cx = size.width / 2f
            val cy = size.height / 2f
            val r = size.minDimension / 2f - 1.5.dp.toPx()
            drawCircle(ShyntaxPanelRaised, radius = r, center = Offset(cx, cy))
            drawCircle(ShyntaxInactiveTrack, radius = r, center = Offset(cx, cy), style = Stroke(width = 1.5.dp.toPx()))
            val theta = Math.toRadians((135f + current * 270f).toDouble())
            val inner = r - 10.dp.toPx()
            val outer = r - 3.dp.toPx()
            drawLine(
                color = ShyntaxText,
                start = Offset(cx + inner * cos(theta).toFloat(), cy + inner * sin(theta).toFloat()),
                end = Offset(cx + outer * cos(theta).toFloat(), cy + outer * sin(theta).toFloat()),
                strokeWidth = 3.5.dp.toPx(),
                cap = StrokeCap.Round
            )
        }
        if (showCaption) {
            Text(
                text = label,
                color = ShyntaxText,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = String.format(Locale("id", "ID"), "%.2f", value),
                color = ShyntaxMuted,
                fontSize = 12.sp
            )
        }
    }
}

@Composable
private fun ReverbPanel(reverb: ReverbSettings, onReverbChange: (ReverbSettings) -> Unit) {
    var rv by remember(reverb) { mutableStateOf(reverb) }
    fun update(next: ReverbSettings) {
        rv = next
        onReverbChange(next)
    }
    var presetMenu by remember { mutableStateOf(false) }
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
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, ShyntaxBorder),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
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
                        text = if (rv.enabled) "Reverb aktif" else "Reverb nonaktif",
                        color = if (rv.enabled) ShyntaxIce else ShyntaxMuted,
                        fontSize = 12.sp
                    )
                }
                Switch(
                    checked = rv.enabled,
                    onCheckedChange = { update(rv.copy(enabled = it)) }
                )
            }
            // 64 dp knobs in weighted columns fit comfortably inside 280 dp dialogs (360 dp phones)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                ReverbKnob("Damp", rv.damp, 64.dp, Modifier.weight(1f)) { update(rv.copy(damp = it)) }
                ReverbKnob("Filter", rv.filter, 64.dp, Modifier.weight(1f)) { update(rv.copy(filter = it)) }
                ReverbKnob("Pudar", rv.decay, 64.dp, Modifier.weight(1f)) { update(rv.copy(decay = it)) }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                ReverbKnob("Pra-Delay", rv.preDelay, 64.dp, Modifier.weight(1f)) { update(rv.copy(preDelay = it)) }
                ReverbKnob("Mix P-Dly", rv.preDelayMix, 64.dp, Modifier.weight(1f)) { update(rv.copy(preDelayMix = it)) }
                ReverbKnob("Ukuran", rv.size, 64.dp, Modifier.weight(1f)) { update(rv.copy(size = it)) }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(Modifier.weight(1f)) {
                    OutlinedButton(
                        onClick = { presetMenu = true },
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                    ) {
                        Text("Preset", fontSize = 12.sp, color = ShyntaxText, maxLines = 1)
                    }
                    DropdownMenu(expanded = presetMenu, onDismissRequest = { presetMenu = false }) {
                        presets.forEach { (name, preset) ->
                            DropdownMenuItem(
                                text = { Text(name) },
                                onClick = { presetMenu = false; update(preset) }
                            )
                        }
                    }
                }
                OutlinedButton(
                    onClick = { onReverbChange(rv) },
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                ) {
                    Text("Simpan", fontSize = 12.sp, color = ShyntaxText, maxLines = 1)
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text("Mix", color = ShyntaxText, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                    Text(
                        String.format(Locale("id", "ID"), "%.2f", rv.mix),
                        color = ShyntaxMuted,
                        fontSize = 12.sp
                    )
                }
                ReverbKnob("", rv.mix, 92.dp, showCaption = false) { update(rv.copy(mix = it)) }
            }
            Text(DspRuntimeState.uiStatus.reverbPanelStatusNote, color = ShyntaxMuted, fontSize = 12.sp)
        }
    }
}
