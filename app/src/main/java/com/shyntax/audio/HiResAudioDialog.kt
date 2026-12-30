package com.shyntax.audio

import android.media.AudioDeviceInfo
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Save
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale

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
    diagnosticReportText: String = "",
    onExportDiagnosticTxt: ((String) -> Unit)? = null
) {
    val clipboard = LocalClipboardManager.current
    var copyFeedback by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = ShyntaxPanel,
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("SHYNTAX", color = ShyntaxIce, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 2.sp)
                Text("Advanced Audio Analyzer", color = ShyntaxText, fontSize = 19.sp, fontWeight = FontWeight.Bold)
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 520.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                ShyntaxSectionHeader("INFORMASI FILE")
                ShyntaxInfoRow("Codec / MIME", fileInfo.mimeType)
                ShyntaxInfoRow(
                    "Profil sumber",
                    when (fileInfo.mimeType.lowercase()) {
                        "audio/flac", "audio/alac", "audio/wav", "audio/x-wav", "audio/aiff", "audio/x-aiff", "audio/ape", "audio/wavpack" -> "Format lossless"
                        "audio/mpeg", "audio/aac", "audio/mp4", "audio/ogg", "audio/opus" -> "Format terkompresi"
                        else -> "Format belum diklasifikasikan"
                    }
                )
                ShyntaxInfoRow("Sample rate sumber", fileInfo.sampleRate?.let { "$it Hz" } ?: "Tidak dilaporkan decoder")
                ShyntaxInfoRow("Channel", fileInfo.channels?.toString() ?: "Tidak tersedia")
                ShyntaxInfoRow("Bitrate", fileInfo.bitrate?.let { "${it / 1000} kbps" } ?: "Tidak tersedia")
                ShyntaxInfoRow("PCM bit depth", pcmEncodingLabel(fileInfo.pcmEncoding))
                if (fileInfo.detail.isNotBlank()) {
                    Text(fileInfo.detail, style = MaterialTheme.typography.bodySmall, color = ShyntaxMuted)
                }

                HorizontalDivider(color = ShyntaxBorder)
                ShyntaxSectionHeader("PERANGKAT OUTPUT")
                if (outputs.isEmpty()) {
                    Text("Belum ada perangkat output yang terdeteksi.", color = ShyntaxMuted, fontSize = 12.sp)
                } else {
                    outputs.forEach { output ->
                        ShyntaxInfoRow(output.name, if (output.isUsb) "USB • ${output.type}" else output.type)
                    }
                }

                HorizontalDivider(color = ShyntaxBorder)
                ShyntaxSectionHeader("ANALISIS PCM REAL-TIME")
                ShyntaxInfoRow("Peak PCM", String.format(Locale.US, "%.1f dBFS", AudioAnalysisState.peakDb))
                ShyntaxInfoRow("RMS PCM", String.format(Locale.US, "%.1f dBFS", AudioAnalysisState.rmsDb))
                ShyntaxInfoRow("Sampel mendekati clipping", AudioAnalysisState.clippingSamples.toString())

                if (diagnosticReportText.isNotBlank()) {
                    HorizontalDivider(color = ShyntaxBorder)
                    ShyntaxSectionHeader("EKSPOR DIAGNOSTIK")
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = {
                                clipboard.setText(AnnotatedString(diagnosticReportText))
                                copyFeedback = "Laporan diagnostik disalin ke clipboard."
                            },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                        ) {
                            Icon(Icons.Default.ContentCopy, null, tint = ShyntaxIce, modifier = Modifier.size(15.dp))
                            Spacer(Modifier.width(5.dp))
                            Text("Salin Diagnostik", fontSize = 11.sp, color = ShyntaxText, maxLines = 1, softWrap = false)
                        }
                        if (onExportDiagnosticTxt != null) {
                            OutlinedButton(
                                onClick = { onExportDiagnosticTxt(diagnosticReportText) },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                            ) {
                                Icon(Icons.Default.Save, null, tint = ShyntaxIce, modifier = Modifier.size(15.dp))
                                Spacer(Modifier.width(5.dp))
                                Text("Ekspor .txt", fontSize = 11.sp, color = ShyntaxText, maxLines = 1, softWrap = false)
                            }
                        }
                    }
                    if (copyFeedback.isNotBlank()) {
                        Text(copyFeedback, color = ShyntaxIce, fontSize = 11.sp)
                    }
                }

                HorizontalDivider(color = ShyntaxBorder)
                ShyntaxSectionHeader("ANALISIS SUMBER")
                Text(
                    when {
                        fileInfo.sampleRate == null -> "Decoder tidak melaporkan sample rate sumber."
                        fileInfo.sampleRate >= 88200 -> "Sample rate sumber termasuk kategori high sample rate. Ini tidak otomatis menjamin kualitas rekaman atau mastering."
                        else -> "Sumber berada pada sample rate standar. Kualitas akhir tetap bergantung pada rekaman, mastering, codec, dan perangkat."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = ShyntaxMuted
                )
                Text(
                    "Peak dan RMS dihitung dari PCM yang melewati analyzer Kotlin internal. Meter LUFS/True Peak presisi & USB Bit-Perfect khusus tersedia di versi Rust.",
                    style = MaterialTheme.typography.bodySmall,
                    color = ShyntaxMuted
                )
            }
        },
        confirmButton = { TextButton(onClick = onRefresh) { Text("Perbarui", color = ShyntaxIce) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Tutup", color = ShyntaxIce) } },
        shape = RoundedCornerShape(20.dp)
    )
}

fun pcmEncodingLabel(encoding: Int?): String = when (encoding) {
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
