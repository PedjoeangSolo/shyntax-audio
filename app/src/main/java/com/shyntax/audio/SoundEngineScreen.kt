package com.shyntax.audio

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Headphones
import androidx.compose.material.icons.filled.Speaker
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material.icons.filled.Waves
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale

private const val METER_FLOOR_DBFS = -60f
private const val METER_CEILING_DBFS = 0f
private const val METER_LIMITER_MARK_DBFS = -1f

/**
 * Full-screen Sound Engine hub rendered inside [MainActivity] (not a Dialog) so
 * Equalizer, Output Settings, and Visualizer dialogs still open cleanly on top,
 * Back returns to the originating screen, and Robolectric captures it directly.
 *
 * All status values come strictly from [AudioDiagnosticSnapshot] (single source
 * of truth). Live PCM metering reads [AudioAnalysisState] exclusively inside the
 * isolated [LivePcmMeterSection] composable so per-buffer updates never recompose
 * the rest of the screen.
 */
@Composable
fun SoundEngineScreen(
    diagnostics: AudioDiagnosticSnapshot,
    selectedTab: Int,
    onSelectTab: (Int) -> Unit,
    onBack: () -> Unit,
    onSelectDspMode: (DspProcessingMode) -> Unit,
    onLimiterChange: (Boolean) -> Unit,
    onRefreshDiagnostics: () -> Unit,
    onOpenEqualizer: () -> Unit,
    onOpenDspEffects: () -> Unit,
    onOpenTempoPitch: () -> Unit,
    onOpenVisualizer: () -> Unit,
    onOpenAudioOutputSettings: () -> Unit,
    bottomBar: @Composable () -> Unit,
    deviceAutoProfileEnabled: Boolean = false,
    savedDeviceBuckets: Set<AudioRouteBucket> = emptySet(),
    onToggleDeviceAutoProfile: (Boolean) -> Unit = {},
    onSaveDeviceProfile: (AudioRouteBucket) -> Unit = {},
    onApplyDeviceProfile: (AudioRouteBucket) -> Unit = {},
    onDeleteDeviceProfile: (AudioRouteBucket) -> Unit = {},
    activeDeviceModelName: String? = null,
    savedModelProfiles: List<SavedModelProfileEntry> = emptyList(),
    onSaveModelProfile: (AudioRouteBucket, String) -> Unit = { _, _ -> },
    onApplyModelProfile: (String) -> Unit = {},
    onDeleteModelProfile: (String) -> Unit = {},
    onExportDiagnostics: ((String) -> Unit)? = null,
    bitPerfectUsbEnabled: Boolean = false,
    onToggleBitPerfectUsb: ((Boolean) -> Unit)? = null
) {
    // No LaunchedEffect refresh here on purpose: probing the native
    // library, refreshing the output route, and re-probing source metadata
    // all write Compose state, and doing that from inside the composition
    // that reads it left Robolectric intermittently unable to reach idle
    // (CI 50643221706 and friends). AudioHome.openSoundEngine() runs the
    // same refresh in the click handler, before this screen composes.

    val safeTab = selectedTab.coerceIn(0, 1)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(ShyntaxBackground)
            .testTag(ShyntaxTestTags.SOUND_ENGINE_SCREEN)
    ) {
        // Top app bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(
                onClick = onBack,
                modifier = Modifier
                    .size(48.dp)
                    .testTag(ShyntaxTestTags.SOUND_ENGINE_BACK)
            ) {
                Icon(
                    imageVector = Icons.Default.ArrowBack,
                    contentDescription = "Kembali",
                    tint = ShyntaxText
                )
            }
            Spacer(Modifier.width(4.dp))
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
                    text = "Mesin Suara",
                    color = ShyntaxText,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        // Static tab bar instead of Material3 TabRow. The TabRow indicator
        // animation never reached idle under Robolectric on some runs
        // (60 s AppNotIdleException, CI 50641770385 and 50643221706), and a
        // two-tab switch does not need an animated indicator to read clearly.
        Row(modifier = Modifier.fillMaxWidth()) {
            listOf(
                Triple("Mesin", 0, ShyntaxTestTags.SOUND_ENGINE_TAB_ENGINE),
                Triple("Diagnostik", 1, ShyntaxTestTags.SOUND_ENGINE_TAB_DIAGNOSTICS)
            ).forEach { (label, index, tag) ->
                val selected = safeTab == index
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .clickable { onSelectTab(index) }
                        .testTag(tag),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Bottom
                ) {
                    Text(
                        text = label,
                        color = if (selected) ShyntaxIce else ShyntaxMuted,
                        fontSize = 13.sp,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.SemiBold,
                        maxLines = 1,
                        modifier = Modifier.padding(vertical = 12.dp)
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(2.dp)
                            .background(if (selected) ShyntaxIce else ShyntaxBorder)
                    )
                }
            }
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (safeTab == 0) {
                SoundEngineControlsTab(
                    diagnostics = diagnostics,
                    onSelectDspMode = onSelectDspMode,
                    onLimiterChange = onLimiterChange,
                    onOpenEqualizer = onOpenEqualizer,
                    onOpenDspEffects = onOpenDspEffects,
                    onOpenTempoPitch = onOpenTempoPitch,
                    onOpenVisualizer = onOpenVisualizer,
                    onOpenAudioOutputSettings = onOpenAudioOutputSettings,
                    deviceAutoProfileEnabled = deviceAutoProfileEnabled,
                    savedDeviceBuckets = savedDeviceBuckets,
                    onToggleDeviceAutoProfile = onToggleDeviceAutoProfile,
                    onSaveDeviceProfile = onSaveDeviceProfile,
                    onApplyDeviceProfile = onApplyDeviceProfile,
                    onDeleteDeviceProfile = onDeleteDeviceProfile,
                    activeDeviceModelName = activeDeviceModelName,
                    savedModelProfiles = savedModelProfiles,
                    onSaveModelProfile = onSaveModelProfile,
                    onApplyModelProfile = onApplyModelProfile,
                    onDeleteModelProfile = onDeleteModelProfile,
                    bitPerfectUsbEnabled = bitPerfectUsbEnabled,
                    onToggleBitPerfectUsb = onToggleBitPerfectUsb
                )
            } else {
                AudioDiagnosticsContent(
                    diagnostics = diagnostics,
                    onRefresh = onRefreshDiagnostics,
                    modifier = Modifier.testTag(ShyntaxTestTags.SOUND_ENGINE_PANEL_DIAGNOSTICS),
                    onExportDiagnostics = onExportDiagnostics
                )
            }
        }

        bottomBar()
    }
}

@Composable
private fun SoundEngineControlsTab(
    diagnostics: AudioDiagnosticSnapshot,
    onSelectDspMode: (DspProcessingMode) -> Unit,
    onLimiterChange: (Boolean) -> Unit,
    onOpenEqualizer: () -> Unit,
    onOpenDspEffects: () -> Unit,
    onOpenTempoPitch: () -> Unit,
    onOpenVisualizer: () -> Unit,
    onOpenAudioOutputSettings: () -> Unit,
    deviceAutoProfileEnabled: Boolean = false,
    savedDeviceBuckets: Set<AudioRouteBucket> = emptySet(),
    onToggleDeviceAutoProfile: (Boolean) -> Unit = {},
    onSaveDeviceProfile: (AudioRouteBucket) -> Unit = {},
    onApplyDeviceProfile: (AudioRouteBucket) -> Unit = {},
    onDeleteDeviceProfile: (AudioRouteBucket) -> Unit = {},
    activeDeviceModelName: String? = null,
    savedModelProfiles: List<SavedModelProfileEntry> = emptyList(),
    onSaveModelProfile: (AudioRouteBucket, String) -> Unit = { _, _ -> },
    onApplyModelProfile: (String) -> Unit = {},
    onDeleteModelProfile: (String) -> Unit = {},
    bitPerfectUsbEnabled: Boolean = false,
    onToggleBitPerfectUsb: ((Boolean) -> Unit)? = null
) {
    val context = LocalContext.current
    val process = diagnostics.process
    val dspStatus = process.dspStatus
    val resamplerStatus = dspStatus.resampler

    var localResampler by remember(resamplerStatus.requestedSettings, bitPerfectUsbEnabled) {
        mutableStateOf(
            if (resamplerStatus.requestedSettings != ResamplerSettings.DEFAULT ||
                resamplerStatus.configured
            ) {
                resamplerStatus.requestedSettings
            } else {
                ResamplerSettingsStore.load(context)
            }
        )
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .testTag(ShyntaxTestTags.SOUND_ENGINE_PANEL_ENGINE),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // 1. Mode Pemrosesan (3 large clear cards)
        if (bitPerfectUsbEnabled) {
            ShyntaxNoticeBanner(
                title = "Bypass untuk Bit-Perfect USB",
                message = "Matikan mode USB untuk memulihkan DSP, resampler, tempo dan pitch.",
                isWarning = false
            )
        } else SoundEngineCard(title = "Mode Pemrosesan") {
            DspModeCardOption(
                title = "Legacy",
                description = "EQ & efek sesi bawaan Android dengan limiter dan resampler Kotlin PCM 16-bit.",
                selected = dspStatus.requestedMode == DspProcessingMode.LEGACY,
                tag = ShyntaxTestTags.SOUND_ENGINE_MODE_LEGACY,
                onClick = { onSelectDspMode(DspProcessingMode.LEGACY) }
            )
            DspModeCardOption(
                title = "Native (Rust)",
                description = "EQ biquad RBJ, efek DSP, limiter -1 dBFS, dan resampler polyphase sinc di dalam aplikasi (PCM 16-bit & Float32).",
                selected = dspStatus.requestedMode == DspProcessingMode.NATIVE,
                tag = ShyntaxTestTags.SOUND_ENGINE_MODE_NATIVE,
                onClick = { onSelectDspMode(DspProcessingMode.NATIVE) }
            )
            DspModeCardOption(
                title = "Bypass",
                description = "Lewati EQ, efek DSP, dan limiter aplikasi. Resampler atau tempo/pitch yang masih aktif tetap dicatat di Keadaan Sekarang, dan sinyal tetap lewat decoder serta mixer Android.",
                selected = dspStatus.requestedMode == DspProcessingMode.BYPASS,
                tag = ShyntaxTestTags.SOUND_ENGINE_MODE_BYPASS,
                onClick = { onSelectDspMode(DspProcessingMode.BYPASS) }
            )
        }

        // 2. Keadaan Sekarang
        SoundEngineCard(title = "Keadaan Sekarang") {
            if (dspStatus.fallbackActive) {
                ShyntaxNoticeBanner(
                    title = "Fallback ke Legacy aktif",
                    message = dspStatus.statusReason,
                    isWarning = true
                )
            }
            process.bypassStatusNote?.let { bypassNote ->
                val isPartial = process.resamplerActive || process.speedOrPitchModified
                ShyntaxNoticeBanner(
                    title = if (isPartial) "Bypass parsial" else "Bypass aktif",
                    message = bypassNote,
                    isWarning = isPartial
                )
            }
            ShyntaxInfoRow("Mode efektif", dspStatus.effectiveMode.label, valueColor = ShyntaxIce)
            // Compare modes, not labels: "Legacy" vs "Legacy (Kotlin/Android)"
            // is the same mode and must not look like a mismatch.
            val requestedMatchesEffective = when (dspStatus.requestedMode) {
                DspProcessingMode.LEGACY -> dspStatus.effectiveMode == EffectiveDspMode.LEGACY
                DspProcessingMode.NATIVE -> dspStatus.effectiveMode == EffectiveDspMode.NATIVE
                DspProcessingMode.BYPASS -> dspStatus.effectiveMode == EffectiveDspMode.BYPASS
            }
            if (!requestedMatchesEffective) {
                ShyntaxInfoRow("Mode diminta", dspStatus.requestedMode.label)
            }
            ShyntaxInfoRow(
                "Library Rust",
                when (dspStatus.nativeLibraryStatus) {
                    null -> "Belum diperiksa"
                    is NativeLoadStatus.Available -> "Ter-load (Tersedia)"
                    is NativeLoadStatus.Unavailable -> "Gagal load"
                },
                valueColor = when (dspStatus.nativeLibraryStatus) {
                    is NativeLoadStatus.Available -> ShyntaxIce
                    is NativeLoadStatus.Unavailable -> ShyntaxWarning
                    null -> ShyntaxText
                }
            )
            val unavailableReason = (dspStatus.nativeLibraryStatus as? NativeLoadStatus.Unavailable)?.reason
            if (!unavailableReason.isNullOrBlank()) {
                Text(
                    text = "Alasan: $unavailableReason",
                    color = ShyntaxWarning,
                    fontSize = 12.sp,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis
                )
            }
            ShyntaxInfoRow("Format PCM", dspStatus.formatLabel)
            ShyntaxInfoRow("Efek Native", dspStatus.nativeEffectsSummary)
            ShyntaxInfoRow("Efek sesi Android", process.androidSessionEffectsLabel)
            ShyntaxInfoRow("Tempo / Pitch", process.speedPitchLabel)
            if (!dspStatus.fallbackActive) {
                Text(text = dspStatus.statusReason, color = ShyntaxMuted, fontSize = 12.sp)
            }
        }

        // 3. Limiter
        SoundEngineCard(title = "Limiter Puncak") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .padding(end = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(
                        text = "Limiter -1 dBFS",
                        color = ShyntaxText,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = process.limiterEffectiveLabel,
                        color = if (process.limiterEnabled &&
                            dspStatus.effectiveMode != EffectiveDspMode.BYPASS
                        ) {
                            ShyntaxIce
                        } else {
                            ShyntaxMuted
                        },
                        fontSize = 12.sp
                    )
                }
                Switch(
                    checked = process.limiterEnabled,
                    onCheckedChange = onLimiterChange
                )
            }
        }

        // 4. Resampler (status + shared controls)
        SoundEngineCard(title = "Resampler Internal") {
            ShyntaxInfoRow("Resampler aktif", resamplerStatus.activeEngine.label)
            ShyntaxInfoRow("Rate masuk -> keluar", resamplerStatus.rateTransitionLabel)
            if (resamplerStatus.activeEngine != ActiveResamplerEngine.NONE) {
                ShyntaxInfoRow("Kualitas aktif", resamplerStatus.qualityLabel)
            }
            if (resamplerStatus.pendingReconfigure) {
                ShyntaxNoticeBanner(
                    title = "Menunggu konfigurasi ulang",
                    message = resamplerStatus.pendingReason
                        ?: "Perubahan resampler berlaku pada track atau konfigurasi audio berikutnya.",
                    isWarning = true
                )
            }
            HorizontalDivider(color = ShyntaxBorder)
            if (!bitPerfectUsbEnabled) ResamplerControlsSection(
                settings = localResampler,
                onSettingsChange = { next ->
                    val safe = next.normalized()
                    localResampler = safe
                    saveAndDispatchResamplerSettings(context, safe)
                },
                showTechnicalFootnote = false
            )
            Text(
                text = resamplerStatus.statusReason,
                color = if (resamplerStatus.fallbackActive) ShyntaxWarning else ShyntaxMuted,
                fontSize = 12.sp
            )
        }

        // 5. Live PCM Analyzer (isolated scope reading AudioAnalysisState)
        SoundEngineCard(title = "Analyzer PCM Hidup") {
            LivePcmMeterSection(analyzerPositionNote = process.analyzerPositionNote)
        }

        // 5b. Auto-Profil Per Perangkat Output
        DeviceAutoProfileCard(
            activeBucket = AudioRouteBucket.fromRoute(diagnostics.output.route),
            routeDisplayLabel = diagnostics.output.route.displayLabel,
            activeDeviceModelName = activeDeviceModelName
                ?: diagnostics.output.route.device?.productName?.takeIf { it.isNotBlank() },
            autoSwitchEnabled = deviceAutoProfileEnabled,
            savedBuckets = savedDeviceBuckets,
            savedModelProfiles = savedModelProfiles,
            onToggleAutoSwitch = onToggleDeviceAutoProfile,
            onSaveProfile = onSaveDeviceProfile,
            onApplyProfile = onApplyDeviceProfile,
            onDeleteProfile = onDeleteDeviceProfile,
            onSaveModelProfile = onSaveModelProfile,
            onApplyModelProfile = onApplyModelProfile,
            onDeleteModelProfile = onDeleteModelProfile
        )

        // 5c. Mode Bit-Perfect USB (Android 14+ API 34+)
        if (onToggleBitPerfectUsb != null) {
            SoundEngineCard(title = "USB DAC • Android 14+") {
                BitPerfectUsbControls(bitPerfectUsbEnabled, onToggleBitPerfectUsb)
            }
        }

        // 6. Shortcuts
        SoundEngineCard(title = "Kontrol & Pengaturan") {
            ShyntaxActionRow(
                icon = Icons.Default.Tune,
                title = "Equalizer",
                subtitle = "EQ grafis 10/31 band, parametrik & kurva respons",
                onClick = onOpenEqualizer
            )
            ShyntaxActionRow(
                icon = Icons.Default.GraphicEq,
                title = "Efek DSP & Reverb",
                subtitle = "Bass boost, treble, stereo width, loudness & reverb",
                onClick = onOpenDspEffects
            )
            ShyntaxActionRow(
                icon = Icons.Default.Speed,
                title = "Tempo & Pitch",
                subtitle = "Kecepatan pemutaran & pergeseran nada Media3",
                onClick = onOpenTempoPitch
            )
            ShyntaxActionRow(
                icon = Icons.Default.Waves,
                title = "Visualizer",
                subtitle = "Waveform, spektrum, sirkular & partikel",
                onClick = onOpenVisualizer
            )
            ShyntaxActionRow(
                icon = Icons.Default.Headphones,
                title = "Pengaturan Output Audio",
                subtitle = "Driver, preferensi format, buffer & kompatibilitas",
                onClick = onOpenAudioOutputSettings
            )
        }
    }
}

@Composable
private fun DspModeCardOption(
    title: String,
    description: String,
    selected: Boolean,
    tag: String,
    onClick: () -> Unit
) {
    Surface(
        color = if (selected) ShyntaxSelectedFill else ShyntaxPanelRaised,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(
            width = if (selected) 1.5.dp else 1.dp,
            color = if (selected) ShyntaxIce else ShyntaxBorder
        ),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 60.dp)
            .clickable(onClick = onClick)
            .testTag(tag)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Non-color-only selection badge (checked circle vs hollow ring)
            Box(
                modifier = Modifier
                    .size(22.dp)
                    .background(
                        color = if (selected) ShyntaxIce else Color.Transparent,
                        shape = CircleShape
                    )
                    .border(
                        width = 1.5.dp,
                        color = if (selected) ShyntaxIce else ShyntaxMuted,
                        shape = CircleShape
                    ),
                contentAlignment = Alignment.Center
            ) {
                if (selected) {
                    Icon(
                        imageVector = Icons.Default.Check,
                        contentDescription = null,
                        tint = ShyntaxOnIce,
                        modifier = Modifier.size(14.dp)
                    )
                }
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = title,
                        color = if (selected) ShyntaxIce else ShyntaxText,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    if (selected) {
                        Text(
                            text = "DIPILIH",
                            color = ShyntaxOnIce,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 0.8.sp,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier
                                .background(ShyntaxIce, RoundedCornerShape(6.dp))
                                .padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                }
                Text(
                    text = description,
                    color = if (selected) ShyntaxText else ShyntaxMuted,
                    fontSize = 12.sp
                )
            }
        }
    }
}

/**
 * Isolated sub-composable reading [AudioAnalysisState] so per-buffer meter updates
 * recompose ONLY this meter block and never the surrounding [SoundEngineScreen].
 */
@Composable
private fun LivePcmMeterSection(analyzerPositionNote: String) {
    val peakDb = AudioAnalysisState.peakDb
    val rmsDb = AudioAnalysisState.rmsDb
    val clippingSamples = AudioAnalysisState.clippingSamples

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        PcmLevelBarRow(
            label = "Peak",
            dbValue = peakDb,
            isPeak = true
        )
        PcmLevelBarRow(
            label = "RMS",
            dbValue = rmsDb,
            isPeak = false
        )
        // dBFS scale ticks matching -60..0 dBFS
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            listOf("-60", "-48", "-36", "-24", "-12", "0 dB").forEach { tick ->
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
        ShyntaxInfoRow(
            label = "Mendekati clipping",
            value = clippingSamples.toString(),
            valueColor = if (clippingSamples > 0L) ShyntaxWarning else ShyntaxText
        )
        Text(
            text = analyzerPositionNote,
            color = ShyntaxMuted,
            fontSize = 12.sp
        )
    }
}

@Composable
private fun PcmLevelBarRow(
    label: String,
    dbValue: Float,
    isPeak: Boolean
) {
    val isQuiet = !dbValue.isFinite() || dbValue <= METER_FLOOR_DBFS
    val fraction = if (isQuiet) {
        0f
    } else {
        ((dbValue - METER_FLOOR_DBFS) / (METER_CEILING_DBFS - METER_FLOOR_DBFS)).coerceIn(0f, 1f)
    }
    val valueText = if (isQuiet) {
        "diam"
    } else {
        String.format(Locale.US, "%.1f dBFS", dbValue.coerceIn(METER_FLOOR_DBFS, METER_CEILING_DBFS))
    }
    val fillColor = when {
        isQuiet -> ShyntaxBorder
        isPeak && dbValue >= METER_LIMITER_MARK_DBFS -> ShyntaxDanger
        isPeak && dbValue >= -3f -> ShyntaxWarning
        isPeak -> ShyntaxIce
        else -> ShyntaxIce
    }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = label,
                color = ShyntaxText,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = valueText,
                color = if (isQuiet) ShyntaxMuted else fillColor,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold
            )
        }
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(10.dp)
        ) {
            val radius = CornerRadius(size.height / 2f, size.height / 2f)
            drawRoundRect(
                color = ShyntaxMeterTrack,
                topLeft = Offset.Zero,
                size = size,
                cornerRadius = radius
            )
            if (fraction > 0f) {
                drawRoundRect(
                    color = fillColor,
                    topLeft = Offset.Zero,
                    size = Size(size.width * fraction, size.height),
                    cornerRadius = radius
                )
            }
            // -1 dBFS limiter ceiling reference mark
            val ceilingFrac = ((METER_LIMITER_MARK_DBFS - METER_FLOOR_DBFS) /
                (METER_CEILING_DBFS - METER_FLOOR_DBFS)).coerceIn(0f, 1f)
            val markX = size.width * ceilingFrac
            drawLine(
                color = ShyntaxWarning.copy(alpha = 0.85f),
                start = Offset(markX, 0f),
                end = Offset(markX, size.height),
                strokeWidth = 1.5.dp.toPx()
            )
        }
    }
}

@Composable
private fun SoundEngineCard(
    title: String,
    content: @Composable () -> Unit
) {
    Surface(
        color = ShyntaxPanel,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, ShyntaxBorder),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            ShyntaxSectionHeader(title)
            content()
        }
    }
}

@Composable
private fun DeviceAutoProfileCard(
    activeBucket: AudioRouteBucket,
    routeDisplayLabel: String,
    activeDeviceModelName: String?,
    autoSwitchEnabled: Boolean,
    savedBuckets: Set<AudioRouteBucket>,
    savedModelProfiles: List<SavedModelProfileEntry>,
    onToggleAutoSwitch: (Boolean) -> Unit,
    onSaveProfile: (AudioRouteBucket) -> Unit,
    onApplyProfile: (AudioRouteBucket) -> Unit,
    onDeleteProfile: (AudioRouteBucket) -> Unit,
    onSaveModelProfile: (AudioRouteBucket, String) -> Unit,
    onApplyModelProfile: (String) -> Unit,
    onDeleteModelProfile: (String) -> Unit
) {
    var statusMessage by remember { mutableStateOf("") }
    val normalizedActiveModel = activeDeviceModelName?.trim()?.takeIf { it.length >= 2 }
    val activeModelKey = normalizedActiveModel?.let {
        DeviceAudioProfileStore.normalizeModelKey(activeBucket, it)
    }

    SoundEngineCard(title = "Auto-Profil Perangkat Output") {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(end = 12.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = "Ganti profil EQ/DSP otomatis",
                    color = ShyntaxText,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = "Rute aktif: ${activeBucket.label} ($routeDisplayLabel)",
                    color = ShyntaxIce,
                    fontSize = 12.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Switch(
                checked = autoSwitchEnabled,
                onCheckedChange = onToggleAutoSwitch
            )
        }

        if (normalizedActiveModel != null) {
            OutlinedButton(
                onClick = {
                    onSaveModelProfile(activeBucket, normalizedActiveModel)
                    statusMessage = "Profil khusus model \"$normalizedActiveModel\" disimpan."
                },
                border = BorderStroke(1.dp, ShyntaxIce),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = ShyntaxIce),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 44.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.Check,
                    contentDescription = null,
                    tint = ShyntaxIce,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = "Simpan Khusus Model ($normalizedActiveModel)",
                    color = ShyntaxIce,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        OutlinedButton(
            onClick = {
                onSaveProfile(activeBucket)
                statusMessage = "Profil EQ & DSP saat ini disimpan untuk ${activeBucket.label}."
            },
            border = BorderStroke(1.dp, if (normalizedActiveModel != null) ShyntaxBorder else ShyntaxIce),
            colors = ButtonDefaults.outlinedButtonColors(
                contentColor = if (normalizedActiveModel != null) ShyntaxText else ShyntaxIce
            ),
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 44.dp)
        ) {
            Icon(
                imageVector = Icons.Default.Check,
                contentDescription = null,
                tint = if (normalizedActiveModel != null) ShyntaxText else ShyntaxIce,
                modifier = Modifier.size(16.dp)
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = "Simpan Profil Kategori (${activeBucket.label})",
                color = if (normalizedActiveModel != null) ShyntaxText else ShyntaxIce,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }

        if (savedModelProfiles.isNotEmpty()) {
            HorizontalDivider(color = ShyntaxBorder)
            Text(
                text = "Profil Per-Model USB DAC / Bluetooth (prioritas utama)",
                color = ShyntaxMuted,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold
            )
            savedModelProfiles.forEach { entry ->
                val isCurrentModel = activeModelKey != null && entry.modelKey == activeModelKey
                val icon = when (entry.bucket) {
                    AudioRouteBucket.SPEAKER -> Icons.Default.Speaker
                    AudioRouteBucket.WIRED -> Icons.Default.Headphones
                    AudioRouteBucket.BLUETOOTH -> Icons.Default.Bluetooth
                    AudioRouteBucket.USB_DAC -> Icons.Default.Usb
                }
                Surface(
                    color = if (isCurrentModel) ShyntaxSelectedFill else ShyntaxPanelRaised,
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, if (isCurrentModel) ShyntaxIce else ShyntaxBorder),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = icon,
                            contentDescription = null,
                            tint = ShyntaxIce,
                            modifier = Modifier.size(18.dp)
                        )
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(1.dp)
                        ) {
                            Text(
                                text = if (isCurrentModel) "${entry.displayName} • Aktif" else entry.displayName,
                                color = if (isCurrentModel) ShyntaxIce else ShyntaxText,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = "${entry.bucket.label} • Profil model eksak",
                                color = ShyntaxMuted,
                                fontSize = 11.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Text(
                            text = "Terapkan",
                            color = ShyntaxIce,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(ShyntaxIce.copy(alpha = 0.14f))
                                .clickable {
                                    onApplyModelProfile(entry.modelKey)
                                    statusMessage = "Profil model \"${entry.displayName}\" diterapkan."
                                }
                                .padding(horizontal = 9.dp, vertical = 5.dp)
                        )
                        IconButton(
                            onClick = {
                                onDeleteModelProfile(entry.modelKey)
                                statusMessage = "Profil model \"${entry.displayName}\" dihapus."
                            },
                            modifier = Modifier.size(32.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Delete,
                                contentDescription = "Hapus profil model ${entry.displayName}",
                                tint = ShyntaxMuted,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }
            }
        }

        HorizontalDivider(color = ShyntaxBorder)

        AudioRouteBucket.entries.forEach { bucket ->
            val isSaved = bucket in savedBuckets
            val isActive = bucket == activeBucket
            val icon = when (bucket) {
                AudioRouteBucket.SPEAKER -> Icons.Default.Speaker
                AudioRouteBucket.WIRED -> Icons.Default.Headphones
                AudioRouteBucket.BLUETOOTH -> Icons.Default.Bluetooth
                AudioRouteBucket.USB_DAC -> Icons.Default.Usb
            }
            Surface(
                color = if (isActive) ShyntaxSelectedFill else ShyntaxPanelRaised,
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, if (isActive) ShyntaxIce else ShyntaxBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = if (isActive || isSaved) ShyntaxIce else ShyntaxMuted,
                        modifier = Modifier.size(18.dp)
                    )
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(1.dp)
                    ) {
                        Text(
                            text = if (isActive) "${bucket.label} • Aktif" else bucket.label,
                            color = if (isActive) ShyntaxIce else ShyntaxText,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = if (isSaved) "Profil tersimpan" else "Belum ada profil",
                            color = if (isSaved) ShyntaxIce.copy(alpha = 0.85f) else ShyntaxMuted,
                            fontSize = 11.sp
                        )
                    }
                    if (isSaved) {
                        Text(
                            text = "Terapkan",
                            color = ShyntaxIce,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(ShyntaxIce.copy(alpha = 0.14f))
                                .clickable {
                                    onApplyProfile(bucket)
                                    statusMessage = "Profil ${bucket.label} diterapkan."
                                }
                                .padding(horizontal = 9.dp, vertical = 5.dp)
                        )
                        IconButton(
                            onClick = {
                                onDeleteProfile(bucket)
                                statusMessage = "Profil ${bucket.label} dihapus."
                            },
                            modifier = Modifier.size(32.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Delete,
                                contentDescription = "Hapus profil ${bucket.label}",
                                tint = ShyntaxMuted,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    } else {
                        Text(
                            text = "Simpan",
                            color = ShyntaxText,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(ShyntaxPanel)
                                .border(1.dp, ShyntaxBorder, RoundedCornerShape(8.dp))
                                .clickable {
                                    onSaveProfile(bucket)
                                    statusMessage = "Profil EQ & DSP disimpan untuk ${bucket.label}."
                                }
                                .padding(horizontal = 9.dp, vertical = 5.dp)
                        )
                    }
                }
            }
        }

        if (statusMessage.isNotBlank()) {
            Text(
                text = statusMessage,
                color = ShyntaxIce,
                fontSize = 11.sp
            )
        }
    }
}
