package com.shyntax.audio

import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

@Composable
fun HiResAudioDialog(
    diagnostics: AudioDiagnosticSnapshot,
    onDismiss: () -> Unit,
    onRefresh: () -> Unit = {},
    onSelectDspMode: (DspProcessingMode) -> Unit = {}
) {
    LaunchedEffect(Unit) {
        AudioEffectsBridge.probeNativeStatus()
        AudioOutputMonitor.refreshOutputNow()
    }

    val source = diagnostics.source
    val process = diagnostics.process
    val dspStatus = process.dspStatus
    val resamplerStatus = dspStatus.resampler
    val output = diagnostics.output
    val route = output.route

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Advanced Audio Analyzer", color = Color(0xFF62D9FF)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 560.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                // =============================================================
                // LAPIS 1: SUMBER (BERKAS)
                // =============================================================
                Text("1. SUMBER (BERKAS)", color = Color(0xFF62D9FF), style = MaterialTheme.typography.labelMedium)
                InfoRow("Codec / MIME", source.codecOrMime)
                source.containerLabel?.let { container ->
                    InfoRow("Container", container)
                }
                InfoRow("Profil sumber", source.profileLabel)
                InfoRow("Sample rate sumber", source.sampleRateLabel)
                InfoRow("Channel sumber", source.channelLabel)
                InfoRow("Kedalaman bit sumber", source.bitDepthLabel)
                InfoRow("Bitrate sumber", source.bitrateLabel)
                InfoRow("Asal metadata", source.metadataOrigin.label)
                if (source.detailNote.isNotBlank()) {
                    Text(source.detailNote, style = MaterialTheme.typography.bodySmall, color = Color.LightGray)
                }

                HorizontalDivider()

                // =============================================================
                // LAPIS 2: PROSES (DI DALAM APLIKASI)
                // =============================================================
                Text("2. PROSES (DI DALAM APLIKASI)", color = Color(0xFF62D9FF), style = MaterialTheme.typography.labelMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    DspProcessingMode.entries.forEach { mode ->
                        FilterChip(
                            selected = dspStatus.requestedMode == mode,
                            onClick = { onSelectDspMode(mode) },
                            label = { Text(mode.label, maxLines = 1) }
                        )
                    }
                }
                InfoRow("Mode diminta", dspStatus.requestedMode.label)
                InfoRow("Mode aktif aktual", dspStatus.effectiveMode.label)
                InfoRow(
                    "Library native",
                    when (dspStatus.nativeLibraryStatus) {
                        null -> "Belum diperiksa"
                        is NativeLoadStatus.Available -> "Ter-load (Tersedia)"
                        is NativeLoadStatus.Unavailable -> "Gagal load"
                    }
                )
                val unavailableReason = (dspStatus.nativeLibraryStatus as? NativeLoadStatus.Unavailable)?.reason
                if (!unavailableReason.isNullOrBlank()) {
                    Text(
                        "Alasan load: $unavailableReason",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFFFFC168)
                    )
                }
                InfoRow("PCM masuk rantai", process.decoderPcmFormatLabel)
                InfoRow("Format DSP", dspStatus.formatLabel)
                InfoRow("Fallback aktif", if (dspStatus.fallbackActive) "Ya (ke Legacy)" else "Tidak")
                InfoRow("Efek sesi Android", process.androidSessionEffectsLabel)
                InfoRow("Efek Native aktif", dspStatus.nativeEffectsSummary)
                InfoRow("Limiter", process.limiterEffectiveLabel)
                InfoRow("Tempo / Pitch", process.speedPitchLabel)
                process.bypassStatusNote?.let { bypassNote ->
                    Text(
                        bypassNote,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (process.resamplerActive || process.speedOrPitchModified) {
                            Color(0xFFFFC168)
                        } else {
                            Color.LightGray
                        }
                    )
                }
                Text(
                    dspStatus.statusReason,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (dspStatus.fallbackActive) Color(0xFFFFC168) else Color.LightGray
                )
                dspStatus.hiResNativeNotice?.let { notice ->
                    Text(notice, style = MaterialTheme.typography.bodySmall, color = Color.LightGray)
                }

                // Resampler subsection inside Process layer
                Text("RESAMPLER INTERNAL", color = Color(0xFF62D9FF), style = MaterialTheme.typography.labelSmall)
                InfoRow("Resampler aktif", resamplerStatus.activeEngine.label)
                InfoRow("Rate masuk -> keluar", resamplerStatus.rateTransitionLabel)
                InfoRow("Kualitas aktif", resamplerStatus.qualityLabel)
                InfoRow("Pengaturan resampler", resamplerStatus.requestedSettings.summaryLabel())
                if (resamplerStatus.activeEngine == ActiveResamplerEngine.RUST &&
                    resamplerStatus.activeLatencyInputFrames > 0
                ) {
                    InfoRow("Latensi filter", "${resamplerStatus.activeLatencyInputFrames} frame input")
                }
                if (resamplerStatus.pendingReconfigure) {
                    InfoRow("Menunggu konfigurasi ulang", "Ya (track berikutnya)")
                    Text(
                        resamplerStatus.pendingReason
                            ?: "Perubahan pengaturan resampler berlaku pada track atau konfigurasi audio berikutnya.",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFFFFC168)
                    )
                }
                Text(
                    resamplerStatus.statusReason,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (resamplerStatus.fallbackActive) Color(0xFFFFC168) else Color.LightGray
                )

                // Analyzer subsection inside Process layer — isolated composable so per-buffer
                // AudioAnalysisState updates only recompose this small section while the dialog is open.
                LiveAnalyzerSection(analyzerPositionNote = process.analyzerPositionNote)

                HorizontalDivider()

                // =============================================================
                // LAPIS 3: OUTPUT (ANDROID & PERANGKAT)
                // =============================================================
                Text("3. OUTPUT (ANDROID & PERANGKAT)", color = Color(0xFF62D9FF), style = MaterialTheme.typography.labelMedium)
                InfoRow("Rute output", route.displayLabel)
                InfoRow("Tingkat bukti rute", route.evidenceTier.label)
                Text(
                    route.explanation,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (route.evidenceTier == RouteEvidenceTier.AMBIGUOUS ||
                        route.evidenceTier == RouteEvidenceTier.UNKNOWN
                    ) {
                        Color(0xFFFFC168)
                    } else {
                        Color.LightGray
                    }
                )

                Text("AUDIOTRACK KE ANDROID", color = Color(0xFF62D9FF), style = MaterialTheme.typography.labelSmall)
                InfoRow("Keadaan AudioTrack", output.audioTrack.stateLabel)
                InfoRow("Format diserahkan", output.audioTrack.formatLabel)
                InfoRow("Ukuran buffer", output.audioTrack.bufferLabel)

                output.routedDeviceCapabilities?.let { caps ->
                    Text("KEMAMPUAN PERANGKAT RUTE", color = Color(0xFF62D9FF), style = MaterialTheme.typography.labelSmall)
                    if (caps.usesApi31Profiles) {
                        caps.profileLines.forEachIndexed { idx, line ->
                            InfoRow(if (idx == 0) "Profil API 31+" else "", line)
                        }
                    } else {
                        InfoRow("Sample rate perangkat", caps.sampleRatesLabel)
                        InfoRow("Encoding perangkat", caps.encodingsLabel)
                        InfoRow("Kanal perangkat", caps.channelsLabel)
                    }
                    Text(caps.caveatNote, style = MaterialTheme.typography.bodySmall, color = Color.LightGray)
                }

                Text("PERANGKAT OUTPUT TERHUBUNG", color = Color(0xFF62D9FF), style = MaterialTheme.typography.labelSmall)
                if (output.connectedDevices.isEmpty()) {
                    Text("Tidak ada perangkat output yang dilaporkan Android.", style = MaterialTheme.typography.bodySmall, color = Color.LightGray)
                } else {
                    val routedId = route.device?.id
                    output.connectedDevices.forEach { dev ->
                        val name = AudioDeviceNaming.displayName(dev, Build.MODEL)
                        val typeLabel = AudioDeviceNaming.deviceTypeName(dev.type)
                        val prefix = if (dev.id == routedId) "● $name" else name
                        val detail = buildString {
                            if (dev.isUsb) append("USB • ")
                            append(typeLabel)
                            append(" • ")
                            append(AudioCapabilityFormatter.formatSampleRates(dev.sampleRates))
                        }
                        InfoRow(prefix, detail)
                    }
                }

                Text("BATAS API ANDROID", color = Color(0xFF62D9FF), style = MaterialTheme.typography.labelSmall)
                Text(
                    output.unknownOutputFactsNote,
                    style = MaterialTheme.typography.bodySmall,
                    color = Color.LightGray
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                AudioEffectsBridge.probeNativeStatus()
                AudioOutputMonitor.refreshOutputNow()
                onRefresh()
            }) { Text("Perbarui") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Tutup") }
        },
        shape = RoundedCornerShape(20.dp)
    )
}

@Composable
private fun LiveAnalyzerSection(analyzerPositionNote: String) {
    val liveAnalysis = AudioAnalysisSnapshot(
        peakDb = AudioAnalysisState.peakDb,
        rmsDb = AudioAnalysisState.rmsDb,
        clippingSamples = AudioAnalysisState.clippingSamples
    )
    Text("ANALYZER PCM REAL-TIME", color = Color(0xFF62D9FF), style = MaterialTheme.typography.labelSmall)
    InfoRow("Peak PCM", String.format("%.1f dBFS", liveAnalysis.peakDb))
    InfoRow("RMS PCM", String.format("%.1f dBFS", liveAnalysis.rmsDb))
    InfoRow("Sampel mendekati clipping", liveAnalysis.clippingSamples.toString())
    Text(analyzerPositionNote, style = MaterialTheme.typography.bodySmall, color = Color.LightGray)
}

@Composable
private fun InfoRow(label: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = label,
            color = Color.LightGray,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.weight(0.42f)
        )
        Text(
            text = value,
            color = Color.White,
            style = MaterialTheme.typography.bodySmall,
            textAlign = TextAlign.End,
            modifier = Modifier.weight(0.58f)
        )
    }
}

fun audioDeviceTypeName(type: Int): String = AudioDeviceNaming.deviceTypeName(type)
