package com.shyntax.audio

import android.content.Context
import android.os.Build
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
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
    bitPerfectEnabled: Boolean,
    onBitPerfectToggle: (Boolean) -> Unit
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
    var antiPopRampMs by remember { mutableIntStateOf(AntiPopRampSettingsStore.load(context)) }
    var replayGainConfig by remember { mutableStateOf(ReplayGainSettingsStore.load(context)) }
    var resamplerSettings by remember(bitPerfectEnabled) { mutableStateOf(ResamplerSettingsStore.load(context)) }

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
        AntiPopRampSettingsStore.save(context, antiPopRampMs)
        ReplayGainSettingsStore.save(context, replayGainConfig)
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
                BitPerfectUsbControls(bitPerfectEnabled, onBitPerfectToggle)

                HorizontalDivider(color = ShyntaxBorder)
                ShyntaxSectionHeader("AAudio Eksklusif (NDK Latensi Rendah)")
                AAudioExclusiveSettingsSection(bitPerfectEnabled = bitPerfectEnabled)

                HorizontalDivider(color = ShyntaxBorder)
                ShyntaxSectionHeader("Resampler PCM")
                if (bitPerfectEnabled) {
                    Text("Resampler nonaktif selama mode USB menyala.", color = ShyntaxMuted, fontSize = 12.sp)
                } else ResamplerControlsSection(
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
                ShyntaxSectionHeader("Anti-Pop USB DAC (Micro Fade)")
                Text(
                    "Ramp raised-cosine halus saat mulai/seek/jeda untuk mencegah bunyi klik/pop pada USB DAC. Otomatis dilewati penuh saat Mode Bit-Perfect USB aktif.",
                    color = ShyntaxMuted,
                    fontSize = 12.sp
                )
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    AntiPopRampSettingsStore.PRESET_OPTIONS_MS.forEach { ms ->
                        FilterChip(
                            selected = antiPopRampMs == ms,
                            onClick = { antiPopRampMs = ms; savePreferencesOnly() },
                            label = { Text(if (ms == 0) "Mati" else "$ms ms", fontSize = 12.sp, maxLines = 1, softWrap = false) }
                        )
                    }
                }

                HorizontalDivider(color = ShyntaxBorder)
                ShyntaxSectionHeader("ReplayGain Pro (Track / Album)")
                Text(
                    "Membaca tag REPLAYGAIN / R128 (FLAC, Ogg/Opus, MP3 ID3v2, M4A/ALAC) dengan pelindung clipping dari tag peak.",
                    color = ShyntaxMuted,
                    fontSize = 12.sp
                )
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    ReplayGainMode.entries.forEach { mode ->
                        FilterChip(
                            selected = replayGainConfig.mode == mode,
                            onClick = {
                                replayGainConfig = replayGainConfig.copy(mode = mode)
                                savePreferencesOnly()
                            },
                            label = { Text(mode.label, fontSize = 12.sp, maxLines = 1, softWrap = false) }
                        )
                    }
                }
                if (replayGainConfig.mode != ReplayGainMode.OFF) {
                    Text(
                        "Preamp Lagu Bertag: ${String.format(java.util.Locale.US, "%+.1f dB", replayGainConfig.preampWithTagDb)}",
                        color = ShyntaxText, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold
                    )
                    Slider(
                        value = replayGainConfig.preampWithTagDb,
                        onValueChange = { replayGainConfig = replayGainConfig.copy(preampWithTagDb = (it * 2f).toInt() / 2f) },
                        onValueChangeFinished = { savePreferencesOnly() },
                        valueRange = -12f..12f,
                        steps = 47
                    )
                    Text(
                        "Preamp Tanpa Tag: ${String.format(java.util.Locale.US, "%+.1f dB", replayGainConfig.preampWithoutTagDb)}",
                        color = ShyntaxText, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold
                    )
                    Slider(
                        value = replayGainConfig.preampWithoutTagDb,
                        onValueChange = { replayGainConfig = replayGainConfig.copy(preampWithoutTagDb = (it * 2f).toInt() / 2f) },
                        onValueChangeFinished = { savePreferencesOnly() },
                        valueRange = -12f..6f,
                        steps = 35
                    )
                    SettingSwitch(
                        "Cegah Clipping (Peak Guard)",
                        "Batasi penguatan otomatis berdasarkan tag peak agar transien tidak memotong puncak sinyal.",
                        replayGainConfig.preventClipping
                    ) {
                        replayGainConfig = replayGainConfig.copy(preventClipping = it)
                        savePreferencesOnly()
                    }
                }

                HorizontalDivider(color = ShyntaxBorder)
                ShyntaxSectionHeader("Pemutaran")
                SettingSwitch("Tanpa DVC", "Preferensi untuk menghindari kontrol volume langsung. Perubahan jalur DVC belum diterapkan oleh mesin pemutar.", dvc) { dvc = it; savePreferencesOnly() }
                SettingSwitch("Pengurangan Gain Headroom", "Preferensi headroom; aktifkan Auto-Preamp Guard di layar Equalizer untuk penyesuaian preamp EQ otomatis.", headroom) { headroom = it; savePreferencesOnly() }
                SettingSwitch("Tanpa EQ / Nada", "Simpan preferensi untuk menonaktifkan EQ. Gunakan kontrol Equalizer saat ini untuk mengubah efek yang aktif.", noEq) { noEq = it; savePreferencesOnly() }
                SettingSwitch("Pemutaran Tanpa Jeda", "Media3 menjaga transisi gapless bawaan; ramp anti-pop menjaga transisi start/seek tetap halus.", gapless) { gapless = it; savePreferencesOnly() }

                HorizontalDivider(color = ShyntaxBorder)
                ShyntaxSectionHeader("Catatan Kompatibilitas")
                Text(
                    "Driver aktif adalah Android AudioTrack. Resampler manual dan ramp anti-pop berjalan melalui AudioProcessor Media3 (otomatis dilewati penuh saat Bit-Perfect USB aktif). Hi-Res aktual tetap bergantung pada format sumber, Android, perangkat, dan DAC.",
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

/** Both settings screens use the same confirmation and the same activity-owned state. */
@Composable
internal fun BitPerfectUsbControls(enabled: Boolean, onToggle: (Boolean) -> Unit) {
    val supported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
    val snapshot = BitPerfectUsbController.runtimeSnapshot
    var confirming by remember(enabled) { mutableStateOf(false) }

    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text("Bit-Perfect USB", color = ShyntaxText, fontWeight = FontWeight.SemiBold)
            Text(
                if (supported) snapshot.state.label else "Memerlukan Android 14 atau lebih baru",
                color = if (snapshot.isActivelyBitPerfect) ShyntaxIce else ShyntaxMuted,
                fontSize = 12.sp
            )
        }
        Switch(
            modifier = Modifier.testTag(ShyntaxTestTags.BIT_PERFECT_SWITCH)
                .semantics { contentDescription = "Bit-Perfect USB" },
            checked = enabled,
            enabled = supported || enabled,
            onCheckedChange = { next -> if (next) confirming = true else onToggle(false) }
        )
    }
    if (supported) {
        Text(snapshot.detailNote, color = ShyntaxMuted, fontSize = 12.sp)
        if (enabled) {
            snapshot.formatSummary?.let { ShyntaxInfoRow("Format terverifikasi", it, valueColor = ShyntaxIce) }
            val context = LocalContext.current
            val saved = remember(context) { PlaybackSettings.load(context, bitPerfect = false) }
            ShyntaxNoticeBanner(
                title = "Saat mode USB dimatikan",
                message = "${saved.dspMode.label} • Resampler ${saved.resampler.summaryLabel()} • Tempo ${saved.speed}× • Pitch ${saved.pitch}",
                isWarning = false
            )
        }
    }

    if (confirming) {
        AlertDialog(
            onDismissRequest = { confirming = false },
            containerColor = ShyntaxPanel,
            title = { Text("Turunkan volume DAC dulu", color = ShyntaxWarning) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        "Saat Bit-Perfect aktif, suara bisa keluar dengan volume penuh. Lepas headphone dan turunkan volume fisik DAC sebelum memutar musik.",
                        color = ShyntaxText
                    )
                    Text(
                        "Pemutaran akan dijeda. DSP dan resampler dinonaktifkan sementara, tempo menjadi 1× dan pitch 0. Pengaturan lama kembali saat mode ini dimatikan.",
                        color = ShyntaxMuted
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { confirming = false }) { Text("Batal", color = ShyntaxText) }
            },
            confirmButton = {
                TextButton(onClick = { confirming = false; onToggle(true) }) {
                    Text("Jeda dan aktifkan", color = ShyntaxIce)
                }
            }
        )
    }
}
