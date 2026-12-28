package com.shyntax.audio

import android.os.Build
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Three-layer honest audio diagnostics content extracted from the former
 * `HiResAudioDialog` and hosted inside [SoundEngineScreen]'s Diagnostik tab.
 *
 * Mode selection and live PCM bars live on the Mesin tab so nothing is duplicated
 * here, while all three diagnostic layers (Source, Process including analyzer
 * position note, and Output including route evidence tier, AudioTrack, device
 * capabilities, connected devices, and Android API limits) stay complete.
 */
@Composable
fun AudioDiagnosticsContent(
    diagnostics: AudioDiagnosticSnapshot,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier,
    onExportDiagnostics: ((String) -> Unit)? = null
) {
    val clipboard = LocalClipboardManager.current
    var exportFeedback by remember { mutableStateOf("") }
    val source = diagnostics.source
    val process = diagnostics.process
    val dspStatus = process.dspStatus
    val resamplerStatus = dspStatus.resampler
    val output = diagnostics.output
    val route = output.route

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // =====================================================================
        // LAPIS 1: SUMBER (BERKAS)
        // =====================================================================
        DiagnosticsLayerCard(
            title = "1. Sumber (Berkas)",
            modifier = Modifier.testTag(ShyntaxTestTags.DIAGNOSTICS_LAYER_SOURCE)
        ) {
            if (source.isSourceHiRes) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "HI-RES SUMBER",
                        color = ShyntaxIce,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 1.2.sp,
                        modifier = Modifier
                            .background(ShyntaxSelectedFill, RoundedCornerShape(6.dp))
                            .padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                    Text(
                        text = "Berdasarkan rate/bit sumber",
                        color = ShyntaxMuted,
                        fontSize = 12.sp
                    )
                }
            }
            ShyntaxInfoRow("Codec / MIME", source.codecOrMime)
            source.containerLabel?.let { container ->
                ShyntaxInfoRow("Container", container)
            }
            ShyntaxInfoRow("Profil sumber", source.profileLabel)
            ShyntaxInfoRow("Sample rate sumber", source.sampleRateLabel)
            ShyntaxInfoRow("Channel sumber", source.channelLabel)
            ShyntaxInfoRow("Kedalaman bit sumber", source.bitDepthLabel)
            ShyntaxInfoRow("Bitrate sumber", source.bitrateLabel)
            ShyntaxInfoRow("Asal metadata", source.metadataOrigin.label)
            source.trackMetadataSourceLabel?.takeIf { it.isNotBlank() }?.let { metaSource ->
                ShyntaxInfoRow("Sumber tag lagu", metaSource)
            }
            if (source.detailNote.isNotBlank()) {
                Text(source.detailNote, fontSize = 12.sp, color = ShyntaxMuted)
            }
        }

        // =====================================================================
        // LAPIS 2: PROSES (DI DALAM APLIKASI)
        // =====================================================================
        DiagnosticsLayerCard(
            title = "2. Proses (Di Dalam Aplikasi)",
            modifier = Modifier.testTag(ShyntaxTestTags.DIAGNOSTICS_LAYER_PROCESS)
        ) {
            ShyntaxInfoRow("Mode diminta", dspStatus.requestedMode.label)
            ShyntaxInfoRow("Mode aktif aktual", dspStatus.effectiveMode.label)
            ShyntaxInfoRow(
                "Library native",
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
                ShyntaxNoticeBanner(
                    title = "Alasan gagal load library",
                    message = unavailableReason,
                    isWarning = true
                )
            }
            ShyntaxInfoRow("PCM masuk rantai", process.decoderPcmFormatLabel)
            ShyntaxInfoRow("Format DSP", dspStatus.formatLabel)
            ShyntaxInfoRow(
                "Fallback aktif",
                if (dspStatus.fallbackActive) "Ya (ke Legacy)" else "Tidak",
                valueColor = if (dspStatus.fallbackActive) ShyntaxWarning else ShyntaxText
            )
            ShyntaxInfoRow("Efek sesi Android", process.androidSessionEffectsLabel)
            ShyntaxInfoRow("Efek Native aktif", dspStatus.nativeEffectsSummary)
            ShyntaxInfoRow("Limiter", process.limiterEffectiveLabel)
            ShyntaxInfoRow("Tempo / Pitch", process.speedPitchLabel)

            process.bypassStatusNote?.let { bypassNote ->
                ShyntaxNoticeBanner(
                    title = if (process.resamplerActive || process.speedOrPitchModified) {
                        "Bypass parsial"
                    } else {
                        "Catatan Bypass"
                    },
                    message = bypassNote,
                    isWarning = process.resamplerActive || process.speedOrPitchModified
                )
            }

            Text(
                text = dspStatus.statusReason,
                fontSize = 12.sp,
                color = if (dspStatus.fallbackActive) ShyntaxWarning else ShyntaxMuted
            )
            dspStatus.hiResNativeNotice?.let { notice ->
                Text(text = notice, fontSize = 12.sp, color = ShyntaxMuted)
            }

            HorizontalDivider(color = ShyntaxBorder)
            ShyntaxSectionHeader("Resampler Internal")
            ShyntaxInfoRow("Resampler aktif", resamplerStatus.activeEngine.label)
            ShyntaxInfoRow("Rate masuk -> keluar", resamplerStatus.rateTransitionLabel)
            ShyntaxInfoRow("Kualitas aktif", resamplerStatus.qualityLabel)
            ShyntaxInfoRow("Pengaturan resampler", resamplerStatus.requestedSettings.summaryLabel())
            if (resamplerStatus.activeEngine == ActiveResamplerEngine.RUST &&
                resamplerStatus.activeLatencyInputFrames > 0
            ) {
                ShyntaxInfoRow("Latensi filter", "${resamplerStatus.activeLatencyInputFrames} frame input")
            }
            if (resamplerStatus.pendingReconfigure) {
                ShyntaxNoticeBanner(
                    title = "Menunggu konfigurasi ulang (track berikutnya)",
                    message = resamplerStatus.pendingReason
                        ?: "Perubahan pengaturan resampler berlaku pada track atau konfigurasi audio berikutnya.",
                    isWarning = true
                )
            }
            Text(
                text = resamplerStatus.statusReason,
                fontSize = 12.sp,
                color = if (resamplerStatus.fallbackActive) ShyntaxWarning else ShyntaxMuted
            )

            HorizontalDivider(color = ShyntaxBorder)
            ShyntaxSectionHeader("Posisi Analyzer")
            Text(
                text = process.analyzerPositionNote,
                fontSize = 12.sp,
                color = ShyntaxMuted
            )
        }

        // =====================================================================
        // LAPIS 3: OUTPUT (ANDROID & PERANGKAT)
        // =====================================================================
        DiagnosticsLayerCard(
            title = "3. Output (Android & Perangkat)",
            modifier = Modifier.testTag(ShyntaxTestTags.DIAGNOSTICS_LAYER_OUTPUT)
        ) {
            ShyntaxInfoRow("Rute output", route.displayLabel, valueColor = ShyntaxIce)
            ShyntaxInfoRow(
                "Tingkat bukti rute",
                route.evidenceTier.label,
                valueColor = if (route.evidenceTier == RouteEvidenceTier.AMBIGUOUS ||
                    route.evidenceTier == RouteEvidenceTier.UNKNOWN
                ) {
                    ShyntaxWarning
                } else {
                    ShyntaxText
                }
            )
            Text(
                text = route.explanation,
                fontSize = 12.sp,
                color = if (route.evidenceTier == RouteEvidenceTier.AMBIGUOUS ||
                    route.evidenceTier == RouteEvidenceTier.UNKNOWN
                ) {
                    ShyntaxWarning
                } else {
                    ShyntaxMuted
                }
            )

            HorizontalDivider(color = ShyntaxBorder)
            ShyntaxSectionHeader("AudioTrack ke Android")
            ShyntaxInfoRow("Keadaan AudioTrack", output.audioTrack.stateLabel)
            ShyntaxInfoRow("Format diserahkan", output.audioTrack.formatLabel)
            ShyntaxInfoRow("Ukuran buffer", output.audioTrack.bufferLabel)
            ShyntaxInfoRow(
                label = "Underrun AudioTrack",
                value = output.audioTrack.underrunLabel,
                valueColor = if (output.audioTrack.hasObservedUnderruns) ShyntaxWarning else ShyntaxText
            )

            val bitPerfect = if (output.bitPerfect != BitPerfectRuntimeSnapshot.INITIAL) {
                output.bitPerfect
            } else {
                BitPerfectUsbController.runtimeSnapshot
            }
            HorizontalDivider(color = ShyntaxBorder)
            ShyntaxSectionHeader("USB Bit-Perfect (Android 14+)")
            ShyntaxInfoRow(
                label = "Status Bit-Perfect",
                value = bitPerfect.state.label,
                valueColor = when {
                    bitPerfect.isActivelyBitPerfect -> ShyntaxIce
                    bitPerfect.enabled -> ShyntaxWarning
                    else -> ShyntaxMuted
                }
            )
            bitPerfect.formatSummary?.let { fmt ->
                ShyntaxInfoRow("Format terverifikasi", fmt, valueColor = ShyntaxIce)
            }
            Text(
                text = bitPerfect.detailNote,
                fontSize = 12.sp,
                color = if (bitPerfect.enabled && !bitPerfect.isActivelyBitPerfect) ShyntaxWarning else ShyntaxMuted
            )

            output.routedDeviceCapabilities?.let { caps ->
                HorizontalDivider(color = ShyntaxBorder)
                ShyntaxSectionHeader("Kemampuan Perangkat Rute")
                if (caps.usesApi31Profiles) {
                    caps.profileLines.forEachIndexed { idx, line ->
                        ShyntaxInfoRow(if (idx == 0) "Profil API 31+" else "", line)
                    }
                } else {
                    ShyntaxInfoRow("Sample rate perangkat", caps.sampleRatesLabel)
                    ShyntaxInfoRow("Encoding perangkat", caps.encodingsLabel)
                    ShyntaxInfoRow("Kanal perangkat", caps.channelsLabel)
                }
                Text(caps.caveatNote, fontSize = 12.sp, color = ShyntaxMuted)
            }

            HorizontalDivider(color = ShyntaxBorder)
            ShyntaxSectionHeader("Perangkat Output Terhubung")
            if (output.connectedDevices.isEmpty()) {
                Text(
                    "Tidak ada perangkat output yang dilaporkan Android.",
                    fontSize = 12.sp,
                    color = ShyntaxMuted
                )
            } else {
                val routedId = route.device?.id
                output.connectedDevices.forEach { dev ->
                    val name = AudioDeviceNaming.displayName(dev, Build.MODEL)
                    val typeLabel = AudioDeviceNaming.deviceTypeName(dev.type)
                    val isRouted = dev.id == routedId
                    val title = if (isRouted) "● $name" else name
                    val detail = buildString {
                        if (dev.isUsb) append("USB • ")
                        append(typeLabel)
                        append(" • ")
                        append(AudioCapabilityFormatter.formatSampleRates(dev.sampleRates))
                    }
                    Surface(
                        color = if (isRouted) ShyntaxSelectedFill else ShyntaxPanelRaised,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Text(
                                text = title,
                                color = if (isRouted) ShyntaxIce else ShyntaxText,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = detail,
                                color = ShyntaxMuted,
                                fontSize = 12.sp
                            )
                        }
                    }
                }
            }

            HorizontalDivider(color = ShyntaxBorder)
            ShyntaxSectionHeader("Batas API Android")
            Text(
                text = output.unknownOutputFactsNote,
                fontSize = 12.sp,
                color = ShyntaxMuted
            )
        }

        OutlinedButton(
            onClick = {
                AudioEffectsBridge.probeNativeStatus()
                AudioOutputMonitor.refreshOutputNow()
                onRefresh()
            },
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .testTag(ShyntaxTestTags.DIAGNOSTICS_REFRESH_BUTTON)
        ) {
            Icon(
                imageVector = Icons.Default.Refresh,
                contentDescription = null,
                tint = ShyntaxIce,
                modifier = Modifier.size(18.dp)
            )
            Spacer(Modifier.width(8.dp))
            Text("Perbarui Diagnostik", color = ShyntaxIce, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(
                onClick = {
                    val report = diagnostics.toDiagnosticReportText(
                        appVersion = BuildConfig.VERSION_NAME,
                        deviceModel = Build.MODEL ?: ""
                    )
                    clipboard.setText(AnnotatedString(report))
                    exportFeedback = "Laporan diagnostik disalin ke clipboard."
                },
                border = BorderStroke(1.dp, ShyntaxBorder),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = ShyntaxText),
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 44.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.ContentCopy,
                    contentDescription = null,
                    tint = ShyntaxIce,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(Modifier.width(6.dp))
                Text("Salin Laporan", color = ShyntaxText, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            }
            if (onExportDiagnostics != null) {
                OutlinedButton(
                    onClick = {
                        val report = diagnostics.toDiagnosticReportText(
                            appVersion = BuildConfig.VERSION_NAME,
                            deviceModel = Build.MODEL ?: ""
                        )
                        exportFeedback = "Membuka penyimpanan file laporan (.txt)…"
                        onExportDiagnostics(report)
                    },
                    border = BorderStroke(1.dp, ShyntaxIce),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = ShyntaxIce),
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 44.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Download,
                        contentDescription = null,
                        tint = ShyntaxIce,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text("Ekspor .txt", color = ShyntaxIce, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
        if (exportFeedback.isNotBlank()) {
            Text(
                text = exportFeedback,
                color = ShyntaxIce,
                fontSize = 11.sp
            )
        }
    }
}

@Composable
private fun DiagnosticsLayerCard(
    title: String,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    Surface(
        color = ShyntaxPanel,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, ShyntaxBorder),
        modifier = modifier.fillMaxWidth()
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

fun audioDeviceTypeName(type: Int): String = AudioDeviceNaming.deviceTypeName(type)
