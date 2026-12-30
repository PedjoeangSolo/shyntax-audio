package com.shyntax.audio

import android.content.Context
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

private val eqFreq = listOf(
    "20", "25", "31", "40", "50", "63", "80", "100", "125", "160",
    "200", "250", "315", "400", "500", "630", "800", "1k", "1.25k", "1.6k",
    "2k", "2.5k", "3.15k", "4k", "5k", "6.3k", "8k", "10k", "12.5k", "16k", "20k"
)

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
    proDspSettings: KotlinProDspSettings = KotlinProDspController.state,
    onProDspChange: (KotlinProDspSettings) -> Unit = {},
    onImportAutoEqFile: () -> Unit = {},
    onExportAutoEqFile: (String) -> Unit = {},
    autoEqFileStatus: String = "",
    onClearAutoEqStatus: () -> Unit = {}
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
    var tab by remember { mutableIntStateOf(initialTab) }
    var selected by remember { mutableStateOf("Custom") }
    var freq by remember { mutableStateOf(listOf(60f, 250f, 1000f, 4000f, 12000f)) }
    var gain by remember { mutableStateOf(List(5) { 0f }) }
    var q by remember { mutableStateOf(List(5) { 1f }) }

    // Live A/B EQ comparison slots (Slot A initialized to current curve, Slot B starts Flat)
    var activeAbSlot by remember { mutableIntStateOf(0) }
    var slotASnapshot by remember {
        mutableStateOf(
            EqAbSnapshot(
                graphicLevels = levels.take(31),
                preampDb = preamp,
                proPeqEnabled = proDspSettings.proPeqEnabled,
                proBands = proDspSettings.parametricBands
            ).normalized()
        )
    }
    var slotBSnapshot by remember { mutableStateOf(EqAbSnapshot.FLAT) }

    fun currentSnapshot(): EqAbSnapshot = EqAbSnapshot(
        graphicLevels = levels.take(31),
        preampDb = preamp,
        proPeqEnabled = proDspSettings.proPeqEnabled,
        proBands = proDspSettings.parametricBands
    ).normalized()

    fun applySnapshot(snap: EqAbSnapshot) {
        val safe = snap.normalized()
        onPreampChange(safe.preampDb)
        onProDspChange(
            proDspSettings.copy(
                proPeqEnabled = safe.proPeqEnabled,
                preampDb = safe.preampDb,
                parametricBands = safe.proBands
            )
        )
        if (!safe.proPeqEnabled) {
            onCustomPresetApply(safe.graphicLevels)
        }
    }

    val curve = remember(
        enabled, tab, bandCount, levels, preamp, dspBass, dspTreble,
        proDspSettings.proPeqEnabled, proDspSettings.parametricBands, freq, gain, q
    ) {
        when {
            proDspSettings.proPeqEnabled -> EqResponse.computeProParametricCurve(
                eqEnabled = enabled,
                bands = proDspSettings.parametricBands,
                preampDb = preamp,
                bassBoostPercent = dspBass,
                trebleDb = dspTreble,
                sampleRateHz = PcmVisualizerFeed.sampleRateHz
            )
            tab == 1 -> EqResponse.computeParametric5Curve(
                eqEnabled = enabled,
                frequenciesHz = freq,
                gainsDb = gain,
                qs = q,
                preampDb = preamp,
                bassBoostPercent = dspBass,
                trebleDb = dspTreble,
                sampleRateHz = PcmVisualizerFeed.sampleRateHz
            )
            else -> EqResponse.computeGraphicCurve(
                eqEnabled = enabled,
                bandCount = bandCount,
                levels31 = levels,
                preampDb = preamp,
                bassBoostPercent = dspBass,
                trebleDb = dspTreble,
                sampleRateHz = PcmVisualizerFeed.sampleRateHz
            )
        }
    }
    val modeBadgeText = when {
        !enabled -> "Bypass"
        proDspSettings.proPeqEnabled -> "Pro 10-Band"
        tab == 1 -> "Parametrik 5B"
        else -> "Grafis ${bandCount}B"
    }

    val sliderColors = SliderDefaults.colors(
        thumbColor = ShyntaxText,
        activeTrackColor = ShyntaxIce,
        inactiveTrackColor = ShyntaxInactiveTrack
    )

    AlertDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
        modifier = Modifier
            .fillMaxWidth(0.95f)
            .widthIn(max = 520.dp),
        containerColor = ShyntaxBackground,
        shape = RoundedCornerShape(20.dp),
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text(
                        "SHYNTAX",
                        color = ShyntaxIce,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 2.sp,
                        maxLines = 1
                    )
                    Text(
                        "Equalizer & DSP",
                        color = ShyntaxText,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        "Kontrol suara presisi • Kotlin DSP",
                        color = ShyntaxMuted,
                        fontSize = 10.5.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Switch(checked = enabled, onCheckedChange = onEnabledChange)
            }
        },
        text = {
            Column(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = 620.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(9.dp)
            ) {
                // Frequency Response Curve Card with RTA Overlay & Preamp pill
                EqResponseChartCard(
                    curve = curve,
                    isBypass = !enabled,
                    modeBadgeText = modeBadgeText,
                    preampDb = preamp,
                    onPreampReset = { onPreampChange(0f) }
                )

                // Live A/B EQ Snapshot comparison strip
                EqAbSnapshotBar(
                    activeSlot = activeAbSlot,
                    onSelectSlot = { targetSlot ->
                        if (targetSlot != activeAbSlot) {
                            val cur = currentSnapshot()
                            if (activeAbSlot == 0) slotASnapshot = cur else slotBSnapshot = cur
                            activeAbSlot = targetSlot
                            applySnapshot(if (targetSlot == 0) slotASnapshot else slotBSnapshot)
                        }
                    },
                    onCopyToOtherSlot = {
                        val cur = currentSnapshot()
                        if (activeAbSlot == 0) {
                            slotASnapshot = cur
                            slotBSnapshot = cur
                        } else {
                            slotBSnapshot = cur
                            slotASnapshot = cur
                        }
                    }
                )

                // Compact 4-tab bar safe on 360dp screens
                TabRow(
                    selectedTabIndex = tab,
                    containerColor = ShyntaxPanel,
                    contentColor = ShyntaxIce,
                    modifier = Modifier.clip(RoundedCornerShape(12.dp))
                ) {
                    listOf("Graphic", "Param", "Tempo", "DSP").forEachIndexed { idx, label ->
                        Tab(
                            selected = tab == idx,
                            onClick = { tab = idx },
                            text = {
                                Text(
                                    text = label,
                                    fontSize = 11.sp,
                                    fontWeight = if (tab == idx) FontWeight.Bold else FontWeight.Medium,
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        )
                    }
                }

                if (tab == 0) {
                    // Row 1: Band count & Reset (360dp safe)
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            listOf(10, 31).forEach { n ->
                                val active = bandCount == n && !proDspSettings.proPeqEnabled
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(if (active) ShyntaxIce.copy(alpha = 0.22f) else ShyntaxPanelRaised)
                                        .border(1.dp, if (active) ShyntaxIce else ShyntaxBorder, RoundedCornerShape(8.dp))
                                        .clickable {
                                            if (proDspSettings.proPeqEnabled) {
                                                onProDspChange(proDspSettings.copy(proPeqEnabled = false))
                                            }
                                            onBandCountChange(n)
                                        }
                                        .padding(horizontal = 9.dp, vertical = 5.dp)
                                ) {
                                    Text(
                                        "${n}B",
                                        color = if (active) ShyntaxIce else ShyntaxMuted,
                                        fontSize = 10.5.sp,
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                }
                            }
                        }
                        TextButton(
                            onClick = {
                                selected = "Flat"
                                if (proDspSettings.proPeqEnabled) {
                                    onProDspChange(proDspSettings.copy(proPeqEnabled = false))
                                }
                                onPreset("Flat")
                            },
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                        ) {
                            Text("RESET FLAT", color = ShyntaxIce, fontSize = 10.sp, maxLines = 1, softWrap = false)
                        }
                    }

                    if (proDspSettings.proPeqEnabled) {
                        ShyntaxNoticeBanner(
                            message = "Mode Parametrik Pro 10-Band sedang aktif. Menggeser fader grafis akan beralih ke Graphic EQ.",
                            isWarning = false
                        )
                    }

                    // Preamp / Limiter / Bass Boost glass card
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(15.dp))
                            .background(shyntaxGlassCardBrush())
                            .border(1.dp, shyntaxGlassBorderBrush(), RoundedCornerShape(15.dp))
                            .padding(horizontal = 10.dp, vertical = 8.dp)
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text("PREAMP", color = ShyntaxText, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                                Text(String.format(Locale.US, "%+.1f dB", preamp), color = ShyntaxIce, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                            }
                            Slider(value = preamp, onValueChange = onPreampChange, valueRange = -12f..12f, colors = sliderColors)
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text("LIMITER", color = ShyntaxText, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                                    Text(
                                        if (limiterEnabled) "Proteksi puncak aktif (-1 dBFS)" else "Proteksi puncak nonaktif",
                                        color = ShyntaxMuted,
                                        fontSize = 9.5.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                Switch(checked = limiterEnabled, onCheckedChange = onLimiterChange)
                            }
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text("BASS BOOST", color = ShyntaxText, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                                Text("$bassBoost%", color = ShyntaxIce, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                            }
                            Slider(
                                value = bassBoost.toFloat(),
                                onValueChange = { onBassBoostChange(it.roundToInt()) },
                                valueRange = 0f..100f,
                                colors = sliderColors
                            )
                        }
                    }

                    // Presets strip (horizontally scrollable, 360dp safe)
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        listOf("Flat", "Bass", "Treble", "Vocal", "Rock", "Jazz", "Pop", "Classical").forEach { name ->
                            FilterChip(
                                selected = selected == name,
                                onClick = {
                                    selected = name
                                    if (proDspSettings.proPeqEnabled) {
                                        onProDspChange(proDspSettings.copy(proPeqEnabled = false))
                                    }
                                    onPreset(name)
                                },
                                label = { Text(name, fontSize = 10.5.sp, maxLines = 1, softWrap = false) }
                            )
                        }
                        if (custom.isNotEmpty()) {
                            Box {
                                FilterChip(
                                    selected = false,
                                    onClick = { menu = true },
                                    label = { Text("Kustom ▾", fontSize = 10.5.sp, maxLines = 1, softWrap = false) }
                                )
                                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                                    custom.keys.sorted().forEach { name ->
                                        DropdownMenuItem(
                                            text = { Text(name) },
                                            onClick = {
                                                menu = false
                                                selected = name
                                                if (proDspSettings.proPeqEnabled) {
                                                    onProDspChange(proDspSettings.copy(proPeqEnabled = false))
                                                }
                                                onCustomPresetApply(custom[name] ?: List(31) { 0f })
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // Graphic EQ Faders glass card
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(15.dp))
                            .background(shyntaxGlassCardBrush())
                            .border(1.dp, shyntaxGlassBorderBrush(), RoundedCornerShape(15.dp))
                            .padding(vertical = 8.dp)
                    ) {
                        Column {
                            Row(
                                Modifier
                                    .padding(horizontal = 10.dp)
                                    .fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text("GRAPHIC EQUALIZER", color = ShyntaxText, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                                Text(if (bandCount == 31) "31 BAND" else "10 BAND", color = ShyntaxIce, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                            }
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState())
                                    .padding(top = 7.dp, start = 4.dp, end = 4.dp),
                                horizontalArrangement = Arrangement.spacedBy(5.dp)
                            ) {
                                val ix = if (bandCount == 31) (0 until 31).toList() else (0 until 10).map { it * 30 / 9 }
                                val tenLabels = listOf("31", "62", "125", "250", "500", "1k", "2k", "4k", "8k", "16k")
                                ix.forEachIndexed { i, source ->
                                    VerticalEqFader(
                                        value = levels.getOrElse(source) { 0f },
                                        label = if (bandCount == 31) eqFreq[i] else tenLabels[i]
                                    ) {
                                        selected = "Custom"
                                        if (proDspSettings.proPeqEnabled) {
                                            onProDspChange(proDspSettings.copy(proPeqEnabled = false))
                                        }
                                        onBandChange(source, it)
                                    }
                                }
                            }
                            Text(
                                "Geser horizontal untuk melihat semua frekuensi",
                                color = ShyntaxMuted,
                                fontSize = 9.sp,
                                modifier = Modifier
                                    .align(Alignment.CenterHorizontally)
                                    .padding(top = 3.dp)
                            )
                        }
                    }

                    // Save custom preset row
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedTextField(
                            value = customName,
                            onValueChange = { customName = it.take(22) },
                            modifier = Modifier.weight(1f),
                            singleLine = true,
                            placeholder = { Text("Nama preset", fontSize = 11.sp) }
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
                            contentPadding = PaddingValues(horizontal = 10.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = ShyntaxIce, contentColor = ShyntaxOnIce)
                        ) {
                            Text("Simpan", fontSize = 10.5.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                        }
                    }
                } else if (tab == 1) {
                    // Parametric Header with Pro 10-Band pill (zero-overflow 360dp)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = if (proDspSettings.proPeqEnabled) "Parametrik Pro 10-Band" else "Parametrik 5-Band",
                            color = ShyntaxText,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f).padding(end = 6.dp)
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            val isPro = proDspSettings.proPeqEnabled
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(if (isPro) ShyntaxIce.copy(alpha = 0.22f) else ShyntaxPanelRaised)
                                    .border(1.dp, if (isPro) ShyntaxIce else ShyntaxBorder, RoundedCornerShape(8.dp))
                                    .clickable {
                                        onProDspChange(proDspSettings.copy(proPeqEnabled = true, eqEnabled = true))
                                        if (!enabled) onEnabledChange(true)
                                    }
                                    .padding(horizontal = 9.dp, vertical = 5.dp)
                            ) {
                                Text(
                                    "Pro 10B",
                                    color = if (isPro) ShyntaxIce else ShyntaxMuted,
                                    fontSize = 10.5.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(if (!isPro) ShyntaxIce.copy(alpha = 0.22f) else ShyntaxPanelRaised)
                                    .border(1.dp, if (!isPro) ShyntaxIce else ShyntaxBorder, RoundedCornerShape(8.dp))
                                    .clickable {
                                        onProDspChange(proDspSettings.copy(proPeqEnabled = false))
                                    }
                                    .padding(horizontal = 9.dp, vertical = 5.dp)
                            ) {
                                Text(
                                    "5B",
                                    color = if (!isPro) ShyntaxIce else ShyntaxMuted,
                                    fontSize = 10.5.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }
                    }

                    if (proDspSettings.proPeqEnabled) {
                        ProParametric10BandEditor(
                            proSettings = proDspSettings,
                            currentPreampDb = preamp,
                            onUpdateBands = { updatedBands ->
                                onProDspChange(
                                    proDspSettings.copy(
                                        eqEnabled = true,
                                        proPeqEnabled = true,
                                        parametricBands = updatedBands
                                    )
                                )
                                if (!enabled) onEnabledChange(true)
                            },
                            onApplyPreampDb = { nextPreamp ->
                                onPreampChange(nextPreamp.coerceIn(-12f, 12f))
                            },
                            onImportAutoEqFile = onImportAutoEqFile,
                            onExportAutoEqFile = onExportAutoEqFile,
                            autoEqFileStatus = autoEqFileStatus,
                            onClearAutoEqStatus = onClearAutoEqStatus
                        )
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                            freq.forEachIndexed { i, f ->
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(13.dp))
                                        .background(shyntaxGlassCardBrush())
                                        .border(1.dp, shyntaxGlassBorderBrush(), RoundedCornerShape(13.dp))
                                        .padding(9.dp)
                                ) {
                                    Column {
                                        Text("Band ${i + 1} • ${f.roundToInt()} Hz", color = ShyntaxText, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                        Slider(
                                            value = f,
                                            onValueChange = { v -> freq = freq.toMutableList().also { it[i] = v } },
                                            valueRange = 40f..16000f,
                                            colors = sliderColors
                                        )
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Text("Gain", color = ShyntaxMuted, fontSize = 10.sp)
                                            Slider(
                                                value = gain[i],
                                                onValueChange = { v -> gain = gain.toMutableList().also { it[i] = v } },
                                                valueRange = -12f..12f,
                                                modifier = Modifier.weight(1f),
                                                colors = sliderColors
                                            )
                                            Text("${gain[i].roundToInt()} dB", color = ShyntaxIce, fontSize = 10.sp)
                                        }
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Text("Q", color = ShyntaxMuted, fontSize = 10.sp)
                                            Slider(
                                                value = q[i],
                                                onValueChange = { v -> q = q.toMutableList().also { it[i] = v } },
                                                valueRange = 0.3f..4f,
                                                modifier = Modifier.weight(1f),
                                                colors = sliderColors
                                            )
                                            Text(String.format(Locale.US, "%.1f", q[i]), color = ShyntaxIce, fontSize = 10.sp)
                                        }
                                    }
                                }
                            }
                            Button(
                                onClick = { onParametricApply(freq, gain, q); onEnabledChange(true) },
                                modifier = Modifier.fillMaxWidth(),
                                colors = ButtonDefaults.buttonColors(containerColor = ShyntaxIce, contentColor = ShyntaxOnIce)
                            ) {
                                Text("TERAPKAN PARAMETRIK 5-BAND", fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                } else if (tab == 2) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(15.dp))
                            .background(shyntaxGlassCardBrush())
                            .border(1.dp, shyntaxGlassBorderBrush(), RoundedCornerShape(15.dp))
                            .padding(12.dp)
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text("TEMPO / KECEPATAN", color = ShyntaxText, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                                Text(String.format(Locale.US, "%.2f×", speed), color = ShyntaxIce, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                            }
                            Slider(value = speed, onValueChange = onSpeedChange, valueRange = 0.5f..2f, colors = sliderColors)
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text("50%", color = ShyntaxMuted, fontSize = 9.sp)
                                Text("100%", color = ShyntaxMuted, fontSize = 9.sp)
                                Text("200%", color = ShyntaxMuted, fontSize = 9.sp)
                            }
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text("PITCH", color = ShyntaxText, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                                Text((if (pitchSemitones > 0) "+" else "") + "$pitchSemitones semitone", color = ShyntaxIce, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                            }
                            Slider(value = pitchSemitones.toFloat(), onValueChange = { onPitchChange(it.toInt()) }, valueRange = -12f..12f, steps = 23, colors = sliderColors)
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text("-12", color = ShyntaxMuted, fontSize = 9.sp)
                                Text("0", color = ShyntaxMuted, fontSize = 9.sp)
                                Text("+12", color = ShyntaxMuted, fontSize = 9.sp)
                            }
                            TextButton(onClick = onResetPlayback, contentPadding = PaddingValues(0.dp)) {
                                Text("RESET TEMPO & PITCH", color = ShyntaxIce, fontSize = 10.sp)
                            }
                            Text(
                                "Tempo dan pitch diproses oleh Media3. Kualitas time-stretch bergantung pada codec dan perangkat.",
                                color = ShyntaxMuted,
                                fontSize = 9.5.sp
                            )
                        }
                    }
                } else {
                    // DSP Tab: IEM 100-Step Fine Volume + Android Session DSP + Reverb + Honest Rust note
                    IemFineVolumeCard(
                        proSettings = proDspSettings,
                        onUpdateProSettings = onProDspChange
                    )

                    var dspB by remember(dspBass) { mutableFloatStateOf(dspBass.toFloat()) }
                    var dspT by remember(dspTreble) { mutableFloatStateOf(dspTreble.toFloat()) }
                    var dspW by remember(dspWidth) { mutableFloatStateOf(dspWidth.toFloat()) }
                    var dspL by remember(dspLoudness) { mutableFloatStateOf(dspLoudness.toFloat()) }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(15.dp))
                            .background(shyntaxGlassCardBrush())
                            .border(1.dp, shyntaxGlassBorderBrush(), RoundedCornerShape(15.dp))
                            .padding(12.dp)
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text("BASS BOOST", color = ShyntaxText, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                                Text("${dspB.toInt()}%", color = ShyntaxIce, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                            }
                            Slider(value = dspB, onValueChange = { dspB = it }, valueRange = 0f..100f, colors = sliderColors)
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text("TREBLE", color = ShyntaxText, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                                Text("${dspT.toInt()} dB", color = ShyntaxIce, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                            }
                            Slider(value = dspT, onValueChange = { dspT = it }, valueRange = -12f..12f, colors = sliderColors)
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text("STEREO WIDTH / VIRTUALIZER", color = ShyntaxText, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                                Text("${dspW.toInt()}%", color = ShyntaxIce, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                            }
                            Slider(value = dspW, onValueChange = { dspW = it }, valueRange = 0f..100f, colors = sliderColors)
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text("LOUDNESS ENHANCER", color = ShyntaxText, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                                Text("${dspL.toInt()} mB", color = ShyntaxIce, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                            }
                            Slider(value = dspL, onValueChange = { dspL = it }, valueRange = 0f..1000f, steps = 19, colors = sliderColors)
                            Text(
                                "Ketersediaan efek sesi Android bergantung pada implementasi audio perangkat. Jika efek tidak didukung, aplikasi melewatinya dengan aman.",
                                color = ShyntaxMuted,
                                fontSize = 9.5.sp
                            )
                            Button(
                                onClick = { onDspChange(dspB.toInt(), dspT.toInt(), dspW.toInt(), dspL.toInt()) },
                                modifier = Modifier.fillMaxWidth(),
                                colors = ButtonDefaults.buttonColors(containerColor = ShyntaxIce, contentColor = ShyntaxOnIce)
                            ) {
                                Text("TERAPKAN DSP", fontWeight = FontWeight.Bold)
                            }
                        }
                    }

                    ReverbPanel(reverb = reverb, onReverbChange = onReverbChange)

                    ShyntaxNoticeBanner(
                        title = "Khusus Versi Rust DSP",
                        message = "Multiband Compressor & GR meter, meter LUFS/True Peak presisi, Phase/M-S, USB Bit-Perfect, AAudio Exclusive, dan Milkdrop khusus tersedia di edisi Shyntax Audio 2.0 Rust.",
                        isWarning = false
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("SELESAI", color = ShyntaxIce, fontWeight = FontWeight.Bold)
            }
        }
    )
}

@Composable
private fun EqResponseChartCard(
    curve: EqResponseCurve,
    isBypass: Boolean,
    modeBadgeText: String,
    preampDb: Float,
    onPreampReset: () -> Unit
) {
    val isDark = ShyntaxThemeState.palette.isDark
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
            .clip(RoundedCornerShape(15.dp))
            .background(shyntaxGlassCardBrush())
            .border(1.dp, shyntaxGlassBorderBrush(), RoundedCornerShape(15.dp))
            .padding(10.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 6.dp)) {
                    Text(
                        text = "Kurva Frekuensi",
                        color = ShyntaxText,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "20 Hz — 20 kHz • $modeBadgeText",
                        color = ShyntaxMuted,
                        fontSize = 9.5.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(9.dp))
                            .background(if (showRtaOverlay) ShyntaxIce.copy(alpha = 0.22f) else ShyntaxPanelRaised)
                            .border(1.dp, if (showRtaOverlay) ShyntaxIce else ShyntaxBorder, RoundedCornerShape(9.dp))
                            .clickable { showRtaOverlay = !showRtaOverlay }
                            .padding(horizontal = 7.dp, vertical = 4.dp),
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
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(9.dp))
                            .background(shyntaxGlassCardBrush(highlighted = abs(preampDb) >= 0.1f))
                            .border(1.dp, shyntaxGlassBorderBrush(highlighted = abs(preampDb) >= 0.1f), RoundedCornerShape(9.dp))
                            .clickable(onClick = onPreampReset)
                            .padding(horizontal = 7.dp, vertical = 4.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = String.format(Locale.US, "%+.1f dB", preampDb),
                            color = if (abs(preampDb) >= 0.1f) ShyntaxIce else ShyntaxMuted,
                            fontSize = 9.5.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
            }

            Canvas(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(82.dp)
            ) {
                val padY = 6.dp.toPx()
                val plotHeight = (size.height - padY * 2f).coerceAtLeast(1f)
                val midY = padY + plotHeight / 2f
                val gridColor = if (isDark) Color.White.copy(alpha = 0.08f) else ShyntaxBorder.copy(alpha = 0.55f)

                for (i in 0..4) {
                    val y = padY + plotHeight * i / 4f
                    drawLine(gridColor, Offset(0f, y), Offset(size.width, y), 1.dp.toPx())
                }
                // Vertical log-frequency guides at 100 Hz, 1 kHz, 10 kHz
                for (hz in listOf(100.0, 1000.0, 10_000.0)) {
                    val x = size.width * EqResponse.logPositionFor(hz)
                    drawLine(gridColor, Offset(x, padY), Offset(x, size.height - padY), 1.dp.toPx())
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
                        if (i == 0) rtaLine.moveTo(x, y) else rtaLine.lineTo(x, y)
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
                        color = rtaTint.copy(alpha = if (isDark) 0.65f else 0.50f),
                        style = Stroke(width = 1.25.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                    )
                }

                if (isBypass || curve.points.isEmpty()) {
                    drawLine(
                        color = ShyntaxMuted,
                        start = Offset(0f, midY),
                        end = Offset(size.width, midY),
                        strokeWidth = 2.dp.toPx(),
                        cap = StrokeCap.Round
                    )
                } else {
                    val halfRange = curve.scaleHalfRangeDb.toFloat().coerceAtLeast(12f)
                    val curvePath = Path()
                    val fillPath = Path()
                    curve.points.forEachIndexed { idx, pt ->
                        val x = size.width * pt.logPosition
                        val clamped = pt.magnitudeDb.toFloat().coerceIn(-halfRange, halfRange)
                        val y = midY - (clamped / halfRange) * (plotHeight / 2f)
                        if (idx == 0) {
                            curvePath.moveTo(x, y)
                            fillPath.moveTo(x, midY)
                            fillPath.lineTo(x, y)
                        } else {
                            curvePath.lineTo(x, y)
                            fillPath.lineTo(x, y)
                        }
                    }
                    fillPath.lineTo(size.width, midY)
                    fillPath.close()
                    drawPath(
                        path = fillPath,
                        brush = Brush.verticalGradient(
                            colors = listOf(
                                ShyntaxIce.copy(alpha = if (isDark) 0.26f else 0.18f),
                                ShyntaxIce.copy(alpha = 0.03f)
                            ),
                            startY = padY,
                            endY = size.height - padY
                        )
                    )
                    drawPath(
                        path = curvePath,
                        color = ShyntaxIce,
                        style = Stroke(width = 2.4.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                    )
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                listOf("20", "100", "1k", "10k", "20k").forEach { lbl ->
                    Text(lbl, color = ShyntaxMuted, fontSize = 8.5.sp, maxLines = 1, softWrap = false)
                }
            }
        }
    }
}

@Composable
private fun VerticalEqFader(value: Float, label: String, onValueChange: (Float) -> Unit) {
    val v = value.coerceIn(-12f, 12f)
    Column(
        Modifier.width(36.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        Text(v.roundToInt().toString(), color = ShyntaxIce, fontSize = 9.sp, fontWeight = FontWeight.Bold)
        Canvas(
            Modifier
                .width(32.dp)
                .height(126.dp)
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
            val top = 5.dp.toPx()
            val bottom = size.height - 5.dp.toPx()
            val zero = (top + bottom) / 2f
            val thumb = top + ((12f - v) / 24f) * (bottom - top)
            drawLine(ShyntaxInactiveTrack, Offset(x, top), Offset(x, bottom), 4.dp.toPx(), cap = StrokeCap.Round)
            drawLine(ShyntaxIce.copy(alpha = 0.75f), Offset(x, zero), Offset(x, thumb), 4.dp.toPx(), cap = StrokeCap.Round)
            drawLine(ShyntaxText.copy(alpha = 0.35f), Offset(x - 7.dp.toPx(), zero), Offset(x + 7.dp.toPx(), zero), 1.dp.toPx())
            drawCircle(ShyntaxText, 7.dp.toPx(), Offset(x, thumb))
            drawCircle(ShyntaxIce, 4.dp.toPx(), Offset(x, thumb))
        }
        Text(label, color = ShyntaxMuted, fontSize = 8.sp, maxLines = 1, softWrap = false)
    }
}

@Composable
private fun ReverbKnob(
    label: String,
    value: Float,
    knobSize: androidx.compose.ui.unit.Dp,
    showCaption: Boolean = true,
    onValueChange: (Float) -> Unit
) {
    val current by rememberUpdatedState(value)
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Canvas(
            Modifier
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
            drawCircle(ShyntaxBorder, radius = r, center = Offset(cx, cy), style = Stroke(width = 1.5.dp.toPx()))
            val theta = Math.toRadians((135f + current * 270f).toDouble())
            val inner = r - 9.dp.toPx()
            val outer = r - 3.dp.toPx()
            drawLine(
                ShyntaxIce,
                Offset(cx + inner * kotlin.math.cos(theta).toFloat(), cy + inner * kotlin.math.sin(theta).toFloat()),
                Offset(cx + outer * kotlin.math.cos(theta).toFloat(), cy + outer * kotlin.math.sin(theta).toFloat()),
                strokeWidth = 3.2.dp.toPx(),
                cap = StrokeCap.Round
            )
        }
        if (showCaption) {
            Text(label, color = ShyntaxText, fontSize = 11.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(String.format(Locale("id", "ID"), "%.2f", value), color = ShyntaxMuted, fontSize = 10.sp)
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
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(15.dp))
            .background(shyntaxGlassCardBrush())
            .border(1.dp, shyntaxGlassBorderBrush(), RoundedCornerShape(15.dp))
            .padding(10.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                ReverbKnob("Damp", rv.damp, 72.dp) { update(rv.copy(damp = it)) }
                ReverbKnob("Filter", rv.filter, 72.dp) { update(rv.copy(filter = it)) }
                ReverbKnob("Pudar", rv.decay, 72.dp) { update(rv.copy(decay = it)) }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                ReverbKnob("Pra-Delay", rv.preDelay, 72.dp) { update(rv.copy(preDelay = it)) }
                ReverbKnob("Mix Delay", rv.preDelayMix, 72.dp) { update(rv.copy(preDelayMix = it)) }
                ReverbKnob("Ukuran", rv.size, 72.dp) { update(rv.copy(size = it)) }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Button(
                    onClick = { update(rv.copy(enabled = !rv.enabled)) },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (rv.enabled) ShyntaxIce else ShyntaxPanelRaised,
                        contentColor = if (rv.enabled) ShyntaxOnIce else ShyntaxText
                    ),
                    contentPadding = PaddingValues(horizontal = 8.dp),
                    modifier = Modifier.weight(1f)
                ) { Text("Reverb", fontSize = 10.5.sp, maxLines = 1, softWrap = false) }
                Box(Modifier.weight(1f)) {
                    OutlinedButton(
                        onClick = { presetMenu = true },
                        contentPadding = PaddingValues(horizontal = 8.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("Preset", fontSize = 10.5.sp, color = ShyntaxText, maxLines = 1, softWrap = false) }
                    DropdownMenu(expanded = presetMenu, onDismissRequest = { presetMenu = false }) {
                        presets.forEach { (name, preset) ->
                            DropdownMenuItem(text = { Text(name) }, onClick = { presetMenu = false; update(preset) })
                        }
                    }
                }
                OutlinedButton(
                    onClick = { onReverbChange(rv) },
                    contentPadding = PaddingValues(horizontal = 8.dp),
                    modifier = Modifier.weight(1f)
                ) { Text("Simpan", fontSize = 10.5.sp, color = ShyntaxText, maxLines = 1, softWrap = false) }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Column {
                    Text("Mix", color = ShyntaxText, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                    Text(String.format(Locale("id", "ID"), "%.2f", rv.mix), color = ShyntaxMuted, fontSize = 11.sp)
                }
                ReverbKnob("", rv.mix, 108.dp, showCaption = false) { update(rv.copy(mix = it)) }
            }
            Text(
                "Geser knob ke atas/bawah untuk mengubah nilai. Reverb memakai efek ruangan bawaan Android; bila perangkat tidak mendukung parameter lengkap, aplikasi memakai preset terdekat.",
                color = ShyntaxMuted,
                fontSize = 9.5.sp
            )
        }
    }
}
