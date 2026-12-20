package com.shyntax.audio

import android.media.AudioDeviceInfo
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
import androidx.compose.ui.unit.dp

data class AudioFileInfo(
    val mimeType: String = "Belum tersedia",
    val sampleRate: Int? = null,
    val channels: Int? = null,
    val bitrate: Int? = null,
    val pcmEncoding: Int? = null,
    val detail: String = ""
)

data class AudioOutputInfo(
    val name: String,
    val type: String,
    val isUsb: Boolean
)

@Composable
fun HiResAudioDialog(
    fileInfo: AudioFileInfo,
    outputs: List<AudioOutputInfo>,
    onRefresh: () -> Unit,
    onDismiss: () -> Unit,
    dspStatus: DspRuntimeStatus = DspRuntimeState.uiStatus,
    onSelectDspMode: (DspProcessingMode) -> Unit = {}
) {
    LaunchedEffect(Unit) {
        AudioEffectsBridge.probeNativeStatus()
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Advanced Audio Analyzer", color = Color(0xFF62D9FF)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 560.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(9.dp)
            ) {
                Text("STATUS DSP NATIVE (RUST)", color = Color(0xFF62D9FF), style = MaterialTheme.typography.labelMedium)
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
                InfoRow("Format PCM", dspStatus.formatLabel)
                InfoRow("Fallback aktif", if (dspStatus.fallbackActive) "Ya (ke Legacy)" else "Tidak")
                InfoRow(
                    "Efek sesi Android",
                    when {
                        dspStatus.legacyEqAllowed && dspStatus.legacyDspAllowed -> "Diizinkan (Legacy)"
                        dspStatus.effectiveMode == EffectiveDspMode.NATIVE -> "Nonaktif (digantikan Rust)"
                        else -> "Nonaktif (Bypass)"
                    }
                )
                Text(
                    dspStatus.statusReason,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (dspStatus.fallbackActive) Color(0xFFFFC168) else Color.LightGray
                )
                if (dspStatus.effectiveMode == EffectiveDspMode.NATIVE) {
                    Text(
                        "Saat Native aktif: EQ, Preamp, Stereo Width, dan Limiter dijalankan oleh Rust. Efek sesi Android legacy (Bass Boost, Treble, Loudness, Reverb) dinonaktifkan sementara agar tidak terjadi efek ganda atau lonjakan puncak sesudah limiter.",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color.LightGray
                    )
                }
                HorizontalDivider()
                val resamplerStatus = dspStatus.resampler
                Text("STATUS RESAMPLER", color = Color(0xFF62D9FF), style = MaterialTheme.typography.labelMedium)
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
                HorizontalDivider()
                Text("INFORMASI FILE", color = Color(0xFF62D9FF), style = MaterialTheme.typography.labelMedium)
                InfoRow("Codec / MIME", fileInfo.mimeType)
                InfoRow("Profil sumber", when (fileInfo.mimeType.lowercase()) {
                    "audio/flac", "audio/alac", "audio/wav", "audio/x-wav", "audio/ape", "audio/wavpack" -> "Format lossless"
                    "audio/mpeg", "audio/aac", "audio/mp4", "audio/ogg", "audio/opus" -> "Format terkompresi"
                    else -> "Format belum diklasifikasikan"
                })
                InfoRow("Sample rate sumber", fileInfo.sampleRate?.let { "${it} Hz" } ?: "Tidak dilaporkan decoder")
                InfoRow("Channel", fileInfo.channels?.toString() ?: "Tidak tersedia")
                InfoRow("Bitrate", fileInfo.bitrate?.let { "${it / 1000} kbps" } ?: "Tidak tersedia")
                InfoRow("PCM bit depth", pcmLabel(fileInfo.pcmEncoding))
                if (fileInfo.detail.isNotBlank()) Text(fileInfo.detail, style = MaterialTheme.typography.bodySmall, color = Color.LightGray)
                HorizontalDivider()
                Text("PERANGKAT OUTPUT", color = Color(0xFF62D9FF), style = MaterialTheme.typography.labelMedium)
                if (outputs.isEmpty()) {
                    Text("Belum ada perangkat output yang terdeteksi.", color = Color.LightGray)
                } else {
                    outputs.forEach { output ->
                        InfoRow(output.name, if (output.isUsb) "USB • ${output.type}" else output.type)
                    }
                }
                HorizontalDivider()
                Text("ANALISIS PCM REAL-TIME", color = Color(0xFF62D9FF), style = MaterialTheme.typography.labelMedium)
                InfoRow("Peak PCM", String.format("%.1f dBFS", AudioAnalysisState.peakDb))
                InfoRow("RMS PCM", String.format("%.1f dBFS", AudioAnalysisState.rmsDb))
                InfoRow("Sampel mendekati clipping", AudioAnalysisState.clippingSamples.toString())
                Text("ANALISIS SUMBER", color = Color(0xFF62D9FF), style = MaterialTheme.typography.labelMedium)
                Text(
                    when {
                        fileInfo.sampleRate == null -> "Decoder tidak melaporkan sample rate sumber."
                        fileInfo.sampleRate >= 88200 -> "Sample rate sumber termasuk kategori high sample rate. Ini tidak otomatis menjamin kualitas rekaman atau mastering."
                        else -> "Sumber berada pada sample rate standar. Kualitas akhir tetap bergantung pada rekaman, mastering, codec, dan perangkat."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = Color.LightGray
                )
                Text(
                    "Peak, RMS, dan clipping dihitung dari PCM (8/16/24/32-bit & Float32) setelah processor internal sebelum AudioTrack dan efek sesi Android. Sample rate keluaran aktual dan bit-perfect DAC tetap belum diverifikasi.",
                    style = MaterialTheme.typography.bodySmall,
                    color = Color.LightGray
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                AudioEffectsBridge.probeNativeStatus()
                onRefresh()
            }) { Text("Perbarui") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Tutup") } },
        shape = RoundedCornerShape(20.dp)
    )
}

@Composable
private fun InfoRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 1.dp), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, color = Color.LightGray, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
        Text(value, color = Color.White, style = MaterialTheme.typography.bodySmall)
    }
}

private fun pcmLabel(encoding: Int?): String = when (encoding) {
    2 -> "16-bit PCM"
    4 -> "32-bit Float PCM"
    21 -> "24-bit packed PCM"
    22 -> "32-bit PCM"
    null -> "Tidak dilaporkan decoder"
    else -> "Encoding PCM $encoding"
}

fun audioDeviceTypeName(type: Int): String = when (type) {
    AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "Speaker internal"
    AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "Earpiece"
    AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "Headphone kabel"
    AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Headset kabel"
    AudioDeviceInfo.TYPE_USB_DEVICE -> "USB Audio"
    AudioDeviceInfo.TYPE_USB_HEADSET -> "USB Headset / DAC"
    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "Bluetooth A2DP"
    AudioDeviceInfo.TYPE_BLE_HEADSET -> "Bluetooth LE"
    AudioDeviceInfo.TYPE_BLE_SPEAKER -> "Bluetooth LE Speaker"
    AudioDeviceInfo.TYPE_HDMI -> "HDMI"
    AudioDeviceInfo.TYPE_LINE_ANALOG -> "Line out analog"
    AudioDeviceInfo.TYPE_LINE_DIGITAL -> "Line out digital"
    else -> "Output audio lain ($type)"
}
