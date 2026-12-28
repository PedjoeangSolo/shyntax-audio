package com.shyntax.audio

import android.content.Context
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val sampleRates = listOf("Otomatis", "44.1 kHz", "48 kHz", "88.2 kHz", "96 kHz", "176.4 kHz", "192 kHz", "352.8 kHz", "384 kHz")
private val sampleFormats = listOf("Otomatis", "16 bit", "24 bit", "32 bit", "Float32")
private val resamplerRates = ResamplerSettings.SUPPORTED_MANUAL_RATES

/**
 * Single persistence + dispatch path for resampler settings shared by both
 * [SoundEngineScreen] and [AudioOutputSettingsDialog] so preferences never drift.
 */
fun saveAndDispatchResamplerSettings(context: Context, settings: ResamplerSettings) {
    val safe = settings.normalized()
    ResamplerSettingsStore.save(context, safe)
    AudioEffectsBridge.dispatchResamplerSettings(safe)
}

/**
 * Reusable resampler control block (mode, target rate when Manual, quality)
 * shared between [SoundEngineScreen] and [AudioOutputSettingsDialog].
 */
@Composable
fun ResamplerControlsSection(
    settings: ResamplerSettings,
    onSettingsChange: (ResamplerSettings) -> Unit,
    modifier: Modifier = Modifier,
    showTechnicalFootnote: Boolean = true
) {
    val safe = settings.normalized()
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            "Mode Nonaktif (default) dan Otomatis mempertahankan laju sampel sumber tanpa resampling. Mode Manual mengubah laju sampel sebelum EQ/DSP dan AudioTrack.",
            color = ShyntaxMuted,
            fontSize = 12.sp
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            ResamplerMode.entries.forEach { mode ->
                FilterChip(
                    selected = safe.mode == mode,
                    onClick = { onSettingsChange(safe.copy(mode = mode)) },
                    label = { Text(mode.label, fontSize = 12.sp, maxLines = 1, softWrap = false) }
                )
            }
        }
        if (safe.mode == ResamplerMode.MANUAL) {
            Text("Target sample rate", color = ShyntaxText, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            resamplerRates.chunked(3).forEach { row ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    row.forEach { rate ->
                        FilterChip(
                            selected = safe.targetRate == rate,
                            onClick = { onSettingsChange(safe.copy(targetRate = rate)) },
                            label = {
                                Text(
                                    AudioCapabilityFormatter.formatRateHz(rate),
                                    fontSize = 12.sp,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        )
                    }
                }
            }
            Text("Kualitas interpolasi", color = ShyntaxText, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                RustResamplerQuality.entries.forEach { quality ->
                    FilterChip(
                        selected = safe.quality == quality,
                        onClick = { onSettingsChange(safe.copy(quality = quality)) },
                        label = { Text(quality.label, fontSize = 12.sp, maxLines = 1, softWrap = false) }
                    )
                }
            }
        }
        if (showTechnicalFootnote) {
            Text(
                "Mode Native (Rust): polyphase windowed-sinc stateful untuk PCM 16-bit & Float32 (fallback aman ke Kotlin untuk PCM 16-bit jika library native tidak tersedia; Float32 tetap di rate sumber). Mode Legacy: resampler Kotlin PCM 16-bit. Perubahan berlaku pada track atau konfigurasi audio berikutnya.",
                color = ShyntaxMuted,
                fontSize = 12.sp
            )
        }
    }
}

@Composable
fun AudioOutputSettingsDialog(
    onDismiss: () -> Unit,
    onBitPerfectToggle: ((Boolean) -> Unit)? = null
) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences(ResamplerSettingsStore.OUTPUT_PREFS, Context.MODE_PRIVATE) }
    var sampleRate by remember { mutableStateOf(prefs.getString("sample_rate", "Otomatis") ?: "Otomatis") }
    var sampleFormat by remember { mutableStateOf(prefs.getString("sample_format", "Otomatis") ?: "Otomatis") }
    var buffer by remember { mutableFloatStateOf(prefs.getInt("buffer", 500).toFloat()) }
    var reconfigure by remember { mutableFloatStateOf(prefs.getInt("reconfigure", 1000).toFloat()) }
    var lyricDelay by remember { mutableFloatStateOf(prefs.getInt("lyric_delay", 0).toFloat()) }
    var dvc by remember { mutableStateOf(prefs.getBoolean("dvc", false)) }
    var headroom by remember { mutableStateOf(prefs.getBoolean("headroom", false)) }
    var noEq by remember { mutableStateOf(prefs.getBoolean("no_eq", false)) }
    var gapless by remember { mutableStateOf(prefs.getBoolean("gapless", false)) }
    var resamplerSettings by remember { mutableStateOf(ResamplerSettingsStore.load(context)) }
    var bitPerfectEnabled by remember { mutableStateOf(BitPerfectSettingsStore.isEnabled(context)) }
    val bitPerfectSnapshot = BitPerfectUsbController.runtimeSnapshot

    fun savePreferencesOnly() {
        prefs.edit()
            .putString("sample_rate", sampleRate)
            .putString("sample_format", sampleFormat)
            .putInt("buffer", buffer.toInt())
            .putInt("reconfigure", reconfigure.toInt())
            .putInt("lyric_delay", lyricDelay.toInt())
            .putBoolean("dvc", dvc)
            .putBoolean("headroom", headroom)
            .putBoolean("no_eq", noEq)
            .putBoolean("gapless", gapless)
            .apply()
    }

    fun updateResampler(next: ResamplerSettings) {
        val normalized = next.normalized()
        resamplerSettings = normalized
        saveAndDispatchResamplerSettings(context, normalized)
    }

    AlertDialog(
        onDismissRequest = { savePreferencesOnly(); onDismiss() },
        containerColor = ShyntaxPanel,
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("SHYNTAX", color = ShyntaxIce, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 2.sp)
                Text("Pengaturan Output Audio", color = ShyntaxText, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                Text("Driver, bit-perfect USB & resampler", color = ShyntaxMuted, fontSize = 12.sp)
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 560.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                ShyntaxSectionHeader("Driver Output")
                Text("Android AudioTrack / Media3", color = ShyntaxIce, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                Text(
                    "Driver yang aktif saat ini adalah AudioTrack melalui Media3. Pada Android 14+ (API 34+) dengan USB DAC yang mendukung, mode Bit-Perfect USB menggunakan API resmi MIXER_BEHAVIOR_BIT_PERFECT.",
                    color = ShyntaxMuted,
                    fontSize = 12.sp
                )

                HorizontalDivider(color = ShyntaxBorder)
                ShyntaxSectionHeader("Mode Bit-Perfect USB (Android 14+)")
                SettingSwitch(
                    title = "USB DAC Bit-Perfect (API 34+)",
                    description = "Melewati mixer AudioFlinger, EQ/DSP, resampler, ReplayGain, dan tempo/pitch saat USB DAC mendukung MIXER_BEHAVIOR_BIT_PERFECT.",
                    checked = bitPerfectEnabled
                ) { next ->
                    bitPerfectEnabled = next
                    if (onBitPerfectToggle != null) {
                        onBitPerfectToggle(next)
                    } else {
                        BitPerfectUsbController.setEnabled(context, next)
                    }
                    if (next) {
                        resamplerSettings = resamplerSettings.copy(mode = ResamplerMode.OFF)
                    }
                }
                ShyntaxNoticeBanner(
                    title = bitPerfectSnapshot.state.label,
                    message = buildString {
                        append(bitPerfectSnapshot.detailNote)
                        if (bitPerfectEnabled && !bitPerfectSnapshot.isActivelyBitPerfect) {
                            append(" Catatan volume: saat Bit-Perfect aktif, kontrol volume software dilewati — gunakan kontrol volume fisik USB DAC.")
                        }
                    },
                    isWarning = bitPerfectEnabled && !bitPerfectSnapshot.isActivelyBitPerfect
                )

                HorizontalDivider(color = ShyntaxBorder)
                ShyntaxSectionHeader("Resampler PCM")
                ResamplerControlsSection(
                    settings = resamplerSettings,
                    onSettingsChange = ::updateResampler,
                    showTechnicalFootnote = true
                )

                HorizontalDivider(color = ShyntaxBorder)
                ShyntaxSectionHeader("Nilai Sampel")
                Text("Preferensi laju sampel (tidak memaksa DAC)", color = ShyntaxMuted, fontSize = 12.sp)
                sampleRates.chunked(3).forEach { row ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        row.forEach { option ->
                            FilterChip(
                                selected = sampleRate == option,
                                onClick = { sampleRate = option; savePreferencesOnly() },
                                label = { Text(option, fontSize = 12.sp, maxLines = 1, softWrap = false) }
                            )
                        }
                    }
                }

                HorizontalDivider(color = ShyntaxBorder)
                ShyntaxSectionHeader("Format Sampel")
                sampleFormats.chunked(3).forEach { row ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        row.forEach { option ->
                            FilterChip(
                                selected = sampleFormat == option,
                                onClick = { sampleFormat = option; savePreferencesOnly() },
                                label = { Text(option, fontSize = 12.sp, maxLines = 1, softWrap = false) }
                            )
                        }
                    }
                }
                Text("Format keluaran aktual tetap mengikuti decoder, Android, dan perangkat audio.", color = ShyntaxMuted, fontSize = 12.sp)

                HorizontalDivider(color = ShyntaxBorder)
                ShyntaxSectionHeader("Buffer & Penundaan")
                Text("Ukuran Buffer: ${buffer.toInt()} ms", color = ShyntaxText, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                Slider(value = buffer, onValueChange = { buffer = it }, onValueChangeFinished = { savePreferencesOnly() }, valueRange = 100f..1000f, steps = 17)
                Text("Penundaan Rekonfigurasi: ${reconfigure.toInt()} ms", color = ShyntaxText, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                Slider(value = reconfigure, onValueChange = { reconfigure = it }, onValueChangeFinished = { savePreferencesOnly() }, valueRange = 0f..3000f, steps = 29)
                Text("Delay Visualisasi / Lirik: ${lyricDelay.toInt()} ms", color = ShyntaxText, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                Slider(value = lyricDelay, onValueChange = { lyricDelay = it }, onValueChangeFinished = { savePreferencesOnly() }, valueRange = -1000f..1000f, steps = 39)

                HorizontalDivider(color = ShyntaxBorder)
                ShyntaxSectionHeader("Pemutaran")
                SettingSwitch("Tanpa DVC", "Preferensi untuk menghindari kontrol volume langsung. Perubahan jalur DVC belum diterapkan oleh mesin pemutar.", dvc) { dvc = it; savePreferencesOnly() }
                SettingSwitch("Pengurangan Gain Headroom", "Preferensi headroom; pemrosesan gain otomatis belum dihubungkan.", headroom) { headroom = it; savePreferencesOnly() }
                SettingSwitch("Tanpa EQ / Nada", "Simpan preferensi untuk menonaktifkan EQ. Gunakan kontrol Equalizer saat ini untuk mengubah efek yang aktif.", noEq) { noEq = it; savePreferencesOnly() }
                SettingSwitch("Pemutaran Tanpa Jeda", "Preferensi gapless; transisi tanpa jeda khusus belum diaktifkan.", gapless) { gapless = it; savePreferencesOnly() }

                HorizontalDivider(color = ShyntaxBorder)
                ShyntaxSectionHeader("Catatan Kompatibilitas")
                Text(
                    "Driver aktif adalah Android AudioTrack. Resampler manual berjalan melalui AudioProcessor Media3 (PCM 16-bit & Float32 pada mode Native Rust; PCM 16-bit pada mode Legacy Kotlin). Pemilihan format sampel, ukuran buffer, DVC, dan gapless di bagian lain masih berupa preferensi dan belum mengubah jalur output. Hi-Res aktual tetap bergantung pada format sumber, Android, perangkat, dan DAC.",
                    color = ShyntaxMuted,
                    fontSize = 12.sp
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { savePreferencesOnly(); onDismiss() }) { Text("Selesai", color = ShyntaxIce) }
        }
    )
}

@Composable
private fun SettingSwitch(
    title: String,
    description: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = title,
                color = ShyntaxText,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .weight(1f)
                    .padding(end = 8.dp)
            )
            Switch(checked = checked, onCheckedChange = onCheckedChange)
        }
        Text(description, fontSize = 12.sp, color = ShyntaxMuted)
    }
}
