package com.shyntax.audio

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.filled.Waves
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlinx.coroutines.delay

// The canvas stays black with the bright ice blue in every theme: it's a
// spectrum display, and a pale one would wash the bars out.
private val VisualIce = Color(0xFF62D9FF)
private val VisualBg = Color(0xFF000000)

const val VISUALIZER_MODE_MILKDROP = "Milkdrop"
const val VISUALIZER_MODE_AVEE = "Avee"

val VisualizerModes = listOf(
    "Waveform", "Spectrum", "Circular", "Oscilloscope", "Particles",
    VISUALIZER_MODE_AVEE, VISUALIZER_MODE_MILKDROP
)

/**
 * Matematika murni mode Avee (gaya visualizer Avee Player, Apache 2.0;
 * elemennya ditulis ulang untuk canvas Compose Shyntax, bukan fork).
 * Terpisah dari gambar supaya bisa dites di JVM.
 */
object AveeVisualizerMath {
    /** Indeks bin cermin: paruh kiri dan kanan cincin simetris. */
    fun mirroredBin(index: Int, segmentCount: Int, binCount: Int): Int {
        if (segmentCount <= 0 || binCount <= 0) return 0
        val half = (segmentCount + 1) / 2
        val mirrored = if (index < half) index else segmentCount - 1 - index
        return (mirrored.toLong() * binCount / half).toInt().coerceIn(0, binCount - 1)
    }

    /** Berapa segmen menyala untuk nilai 0..1 (minimal 1 supaya cincin tetap terbaca). */
    fun litSegments(value: Float, totalSegments: Int): Int {
        if (totalSegments <= 0) return 0
        val v = if (value.isFinite()) value.coerceIn(0f, 1f) else 0f
        return (1 + (v * (totalSegments - 1)).toInt()).coerceIn(1, totalSegments)
    }

    /** Warna segmen memanas dari biru es ke putih mengikuti ketinggiannya. */
    fun segmentHeat(step: Int, totalSegments: Int): Float =
        if (totalSegments <= 1) 0f else (step.toFloat() / (totalSegments - 1)).coerceIn(0f, 1f)
}

/** Deterministic 0..1 pseudo-random per (particle, salt) so particles keep stable identities. */
private fun particleHash(index: Int, salt: Int): Float {
    val x = sin(index * 127.1 + salt * 311.7) * 43758.5453
    return (x - floor(x)).toFloat()
}

/**
 * Latar visualizer layar Putar (menggantikan panel terpisah beta.3):
 * mode Milkdrop dirender projectM lewat GLSurfaceView, mode lama tetap
 * canvas Compose. Hanya dikomposisikan saat mode tampilan bukan Mati,
 * jadi mode Mati benar-benar menghentikan render.
 */
@Composable
fun VisualizerBackground(
    mode: String,
    waveform: FloatArray,
    fft: FloatArray,
    fps: Int,
    quality: Int,
    milkdropPreset: MilkdropPreset?,
    onMilkdropPresetResult: (MilkdropPreset, Boolean) -> Unit,
    onMilkdropUnavailable: () -> Unit,
    modifier: Modifier = Modifier,
    beatSensitivity: Float = 1.0f,
    artwork: Bitmap? = null
) {
    if (mode == VISUALIZER_MODE_MILKDROP) {
        MilkdropSurface(
            preset = milkdropPreset,
            fps = fps,
            beatSensitivity = beatSensitivity,
            onPresetResult = onMilkdropPresetResult,
            onUnavailable = onMilkdropUnavailable,
            modifier = modifier
        )
    } else {
        VisualizerCanvas(mode, waveform, fft, fps, quality, modifier, artwork)
    }
}

@Composable
private fun MilkdropSurface(
    preset: MilkdropPreset?,
    fps: Int,
    beatSensitivity: Float = 1.0f,
    onPresetResult: (MilkdropPreset, Boolean) -> Unit,
    onUnavailable: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val view = remember { MilkdropView(context) }
    val resultCallback = rememberUpdatedState(onPresetResult)
    val unavailableCallback = rememberUpdatedState(onUnavailable)
    val lifecycleOwner = LocalLifecycleOwner.current

    DisposableEffect(view, lifecycleOwner) {
        view.onPresetLoadResult = { loaded, success -> resultCallback.value(loaded, success) }
        view.onEngineUnavailable = { unavailableCallback.value() }
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> view.onResume()
                Lifecycle.Event.ON_PAUSE -> view.onPause()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        view.onResume()
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            view.onPause()
        }
    }
    LaunchedEffect(view, fps) { view.setFps(fps) }
    LaunchedEffect(view, beatSensitivity) { view.setBeatSensitivity(beatSensitivity) }
    LaunchedEffect(view, preset?.id) {
        preset?.let { view.loadPreset(it) }
    }
    AndroidView(factory = { view }, modifier = modifier.background(VisualBg))
}

/**
 * Satu tombol ringkas 3 fungsi visualizer di header layar Putar
 * (keputusan King beta.5, menggantikan panel besar beta.4):
 * sekali ketuk berganti Mati -> Background -> Fullscreen -> Mati,
 * ikon + label kecil menunjukkan mode aktif, tekan lama membuka
 * pengaturan preset/FPS/impor.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun VisualizerModeButton(
    displayMode: VisualizerDisplayMode,
    onCycleMode: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier
) {
    val (icon, shortLabel) = when (displayMode) {
        VisualizerDisplayMode.Off -> Icons.Default.VisibilityOff to "Mati"
        VisualizerDisplayMode.Background -> Icons.Default.Waves to "Latar"
        VisualizerDisplayMode.BackgroundFullscreen -> Icons.Default.Fullscreen to "Full"
    }
    Surface(
        color = ShyntaxPanel.copy(alpha = 0.82f),
        shape = RoundedCornerShape(999.dp),
        modifier = modifier.combinedClickable(
            onClick = onCycleMode,
            onLongClick = onOpenSettings
        )
    ) {
        Row(
            Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Icon(
                icon,
                contentDescription = "Visualizer: ${displayMode.label}. Ketuk untuk ganti mode, tekan lama untuk pengaturan preset",
                tint = if (displayMode == VisualizerDisplayMode.Off) ShyntaxMuted else ShyntaxIce,
                modifier = Modifier.size(18.dp)
            )
            Text(
                shortLabel,
                color = if (displayMode == VisualizerDisplayMode.Off) ShyntaxMuted else ShyntaxIce,
                style = MaterialTheme.typography.labelSmall,
                maxLines = 1
            )
        }
    }
}

/**
 * Pengaturan visualizer: mode tampilan, mode visual (termasuk Milkdrop),
 * FPS, kualitas, sensitivitas beat, favorit, pencarian & kunci preset Milkdrop.
 */
@Composable
fun VisualizerSettingsDialog(
    displayMode: VisualizerDisplayMode,
    onDisplayMode: (VisualizerDisplayMode) -> Unit,
    mode: String,
    fps: Int,
    quality: Int,
    status: String,
    onMode: (String) -> Unit,
    onFps: (Int) -> Unit,
    onQuality: (Int) -> Unit,
    presets: List<MilkdropPreset>,
    failedPresetIds: Set<String> = emptySet(),
    selectedPreset: MilkdropPreset?,
    presetMessage: String,
    onSelectPreset: (MilkdropPreset) -> Unit,
    onPreviousPreset: () -> Unit,
    onNextPreset: () -> Unit,
    onRandomPreset: () -> Unit,
    onImportPreset: () -> Unit,
    onDeletePreset: (MilkdropPreset) -> Unit,
    onDismiss: () -> Unit,
    favoritePresetIds: Set<String> = emptySet(),
    onToggleFavoritePreset: (MilkdropPreset) -> Unit = {},
    presetLocked: Boolean = false,
    onTogglePresetLock: () -> Unit = {},
    beatSensitivity: Float = 1.0f,
    onBeatSensitivityChange: (Float) -> Unit = {}
) {
    var showPresetList by remember { mutableStateOf(false) }
    var showLicense by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = ShyntaxPanel,
        title = { Text("Visualizer", color = ShyntaxText) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(status, color = ShyntaxMuted, style = MaterialTheme.typography.bodySmall)
                Text("Tampilan di layar Putar", color = ShyntaxText, style = MaterialTheme.typography.labelLarge)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    VisualizerDisplayMode.entries.forEach { display ->
                        FilterChip(
                            selected = displayMode == display,
                            onClick = { onDisplayMode(display) },
                            label = { Text(display.label) }
                        )
                    }
                }
                Text(
                    "Mati: pemutar biasa, visualizer berhenti total. Background: visualizer " +
                        "di belakang UI pemutar. Fullscreen: UI hilang otomatis; geser kiri/kanan " +
                        "untuk ganti preset Milkdrop, ketuk untuk munculkan kontrol.",
                    color = ShyntaxMuted,
                    style = MaterialTheme.typography.bodySmall
                )
                Text("Mode visual", color = ShyntaxText, style = MaterialTheme.typography.labelLarge)
                Row(
                    Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    VisualizerModes.forEach {
                        FilterChip(selected = mode == it, onClick = { onMode(it) }, label = { Text(it) })
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("${fps} FPS", color = ShyntaxText, style = MaterialTheme.typography.labelMedium)
                    listOf(15, 30, 60).forEach { value ->
                        FilterChip(selected = fps == value, onClick = { onFps(value) }, label = { Text("$value") })
                    }
                }
                if (mode != VISUALIZER_MODE_MILKDROP) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("${quality} BINS", color = ShyntaxText, style = MaterialTheme.typography.labelMedium)
                        Slider(
                            value = quality.toFloat(),
                            onValueChange = { onQuality((it.toInt() / 32 * 32).coerceIn(32, 128)) },
                            valueRange = 32f..128f, steps = 2,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
                run {
                    HorizontalDivider(color = ShyntaxBorder)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Preset Milkdrop", color = ShyntaxText, style = MaterialTheme.typography.labelLarge)
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                            if (selectedPreset != null) {
                                val isFav = selectedPreset.id in favoritePresetIds
                                IconButton(
                                    onClick = { onToggleFavoritePreset(selectedPreset) },
                                    modifier = Modifier.size(34.dp)
                                ) {
                                    Icon(
                                        if (isFav) Icons.Default.Star else Icons.Default.StarBorder,
                                        contentDescription = if (isFav) "Hapus dari favorit preset" else "Favoritkan preset",
                                        tint = if (isFav) ShyntaxIce else ShyntaxMuted
                                    )
                                }
                            }
                            IconButton(
                                onClick = onTogglePresetLock,
                                modifier = Modifier.size(34.dp)
                            ) {
                                Icon(
                                    if (presetLocked) Icons.Default.Lock else Icons.Default.LockOpen,
                                    contentDescription = if (presetLocked) "Buka kunci preset" else "Kunci preset aktif",
                                    tint = if (presetLocked) ShyntaxIce else ShyntaxMuted
                                )
                            }
                        }
                    }
                    Text(
                        "${presets.count { !it.isUser }} bawaan" +
                            (if (presets.any { it.isUser }) " + ${presets.count { it.isUser }} saya" else "") +
                            (if (favoritePresetIds.isNotEmpty()) " • ${favoritePresetIds.size} favorit" else "") +
                            (if (presetLocked) " • Terkunci" else ""),
                        color = ShyntaxMuted,
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        selectedPreset?.let {
                            "${it.displayName}  •  ${if (it.isUser) "Saya" else it.category}"
                        } ?: "Belum ada preset",
                        color = ShyntaxIce,
                        style = MaterialTheme.typography.bodySmall
                    )
                    // Beat sensitivity slider (0.5x – 2.5x)
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            "Sensitivitas Beat: ${String.format(java.util.Locale.US, "%.2f×", beatSensitivity)}",
                            color = ShyntaxText,
                            style = MaterialTheme.typography.labelMedium
                        )
                        Slider(
                            value = beatSensitivity,
                            onValueChange = { onBeatSensitivityChange(it.coerceIn(0.5f, 2.5f)) },
                            valueRange = 0.5f..2.5f
                        )
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        IconButton(onClick = onPreviousPreset) {
                            Icon(Icons.Default.SkipPrevious, contentDescription = "Preset sebelumnya", tint = ShyntaxIce)
                        }
                        IconButton(onClick = onRandomPreset) {
                            Icon(Icons.Default.Shuffle, contentDescription = "Preset acak", tint = ShyntaxIce)
                        }
                        IconButton(onClick = onNextPreset) {
                            Icon(Icons.Default.SkipNext, contentDescription = "Preset berikutnya", tint = ShyntaxIce)
                        }
                        TextButton(onClick = { showPresetList = true }) {
                            Icon(Icons.Default.List, contentDescription = null, tint = ShyntaxIce)
                            Spacer(Modifier.width(4.dp))
                            Text("Cari & Pilih", color = ShyntaxIce)
                        }
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        TextButton(onClick = onImportPreset) {
                            Icon(Icons.Default.Add, contentDescription = null, tint = ShyntaxIce)
                            Spacer(Modifier.width(4.dp))
                            Text("Tambah preset saya (.milk/.zip)", color = ShyntaxIce)
                        }
                        if (selectedPreset?.isUser == true) {
                            TextButton(onClick = { onDeletePreset(selectedPreset) }) {
                                Icon(Icons.Default.Delete, contentDescription = null, tint = ShyntaxDanger)
                                Spacer(Modifier.width(4.dp))
                                Text("Hapus preset ini", color = ShyntaxDanger)
                            }
                        }
                    }
                    if (presetMessage.isNotBlank()) {
                        Text(presetMessage, color = ShyntaxMuted, style = MaterialTheme.typography.bodySmall)
                    }
                    TextButton(onClick = { showLicense = true }) {
                        Text("Lisensi projectM, preset & Avee", color = ShyntaxIce)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Tutup", color = ShyntaxIce) }
        }
    )
    if (showPresetList) {
        MilkdropPresetListDialog(
            presets = presets,
            failedPresetIds = failedPresetIds,
            selectedId = selectedPreset?.id,
            favoriteIds = favoritePresetIds,
            onToggleFavorite = onToggleFavoritePreset,
            onSelect = {
                onSelectPreset(it)
                showPresetList = false
            },
            onDelete = onDeletePreset,
            onDismiss = { showPresetList = false }
        )
    }
    if (showLicense) {
        MilkdropLicenseDialog(onDismiss = { showLicense = false })
    }
}

@Composable
private fun MilkdropPresetListDialog(
    presets: List<MilkdropPreset>,
    failedPresetIds: Set<String> = emptySet(),
    selectedId: String?,
    favoriteIds: Set<String> = emptySet(),
    onToggleFavorite: (MilkdropPreset) -> Unit = {},
    onSelect: (MilkdropPreset) -> Unit,
    onDelete: (MilkdropPreset) -> Unit,
    onDismiss: () -> Unit
) {
    var searchQuery by remember { mutableStateOf("") }
    var favoritesOnly by remember { mutableStateOf(false) }
    val filtered = remember(presets, searchQuery, favoritesOnly, favoriteIds) {
        MilkdropPresetStore.filterPresets(presets, searchQuery, favoritesOnly, favoriteIds)
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = ShyntaxPanel,
        title = { Text("Pilih preset Milkdrop", color = ShyntaxText) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    singleLine = true,
                    placeholder = { Text("Cari preset atau kategori…", color = ShyntaxMuted) },
                    leadingIcon = { Icon(Icons.Default.Search, contentDescription = null, tint = ShyntaxIce) },
                    modifier = Modifier.fillMaxWidth()
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(
                        selected = !favoritesOnly,
                        onClick = { favoritesOnly = false },
                        label = { Text("Semua (${presets.size})") }
                    )
                    FilterChip(
                        selected = favoritesOnly,
                        onClick = { favoritesOnly = true },
                        label = { Text("Favorit (${presets.count { it.id in favoriteIds }})") }
                    )
                }
                if (filtered.isEmpty()) {
                    Text(
                        if (favoritesOnly) "Belum ada preset favorit. Ketuk bintang untuk menandai." else "Tidak ada preset yang cocok.",
                        color = ShyntaxMuted
                    )
                } else {
                    LazyColumn(Modifier.heightIn(max = 360.dp)) {
                        items(filtered, key = { it.id }) { preset ->
                            val isFav = preset.id in favoriteIds
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clickable { onSelect(preset) }
                                    .padding(vertical = 7.dp, horizontal = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        preset.displayName,
                                        color = if (preset.id == selectedId) ShyntaxIce else ShyntaxText,
                                        style = MaterialTheme.typography.bodyMedium
                                    )
                                    Text(
                                        (if (preset.isUser) "Saya" else preset.category) +
                                            if (preset.id in failedPresetIds) {
                                                "  •  gagal dimuat di perangkat ini (tetap bisa dicoba lagi)"
                                            } else {
                                                ""
                                            },
                                        color = if (preset.id in failedPresetIds) {
                                            ShyntaxDanger
                                        } else {
                                            ShyntaxMuted
                                        },
                                        style = MaterialTheme.typography.labelSmall
                                    )
                                }
                                IconButton(onClick = { onToggleFavorite(preset) }) {
                                    Icon(
                                        if (isFav) Icons.Default.Star else Icons.Default.StarBorder,
                                        contentDescription = if (isFav) "Hapus favorit ${preset.displayName}" else "Favoritkan ${preset.displayName}",
                                        tint = if (isFav) ShyntaxIce else ShyntaxMuted
                                    )
                                }
                                if (preset.isUser) {
                                    IconButton(onClick = { onDelete(preset) }) {
                                        Icon(
                                            Icons.Default.Delete,
                                            contentDescription = "Hapus preset ${preset.displayName}",
                                            tint = ShyntaxDanger
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Tutup", color = ShyntaxIce) }
        }
    )
}

/** Atribusi + lisensi projectM (LGPL-2.1) dan preset cream-of-the-crop. */
@Composable
private fun MilkdropLicenseDialog(onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = ShyntaxPanel,
        title = { Text("Lisensi visualizer", color = ShyntaxText) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    "Mesin visualisasi Milkdrop adalah projectM 4.1.8 " +
                        "(projectM-visualizer/projectm), dilisensikan di bawah GNU Lesser " +
                        "General Public License versi 2.1 (LGPL-2.1). Library-nya dibundel " +
                        "sebagai berkas terpisah libprojectM-4.so yang bisa diganti dengan " +
                        "build projectM lain yang kompatibel; kode sumbernya tersedia di " +
                        "github.com/projectM-visualizer/projectm. Teks lisensi lengkap ada " +
                        "di docs/THIRD_PARTY.md pada repositori Shyntax Audio.",
                    color = ShyntaxMuted,
                    style = MaterialTheme.typography.bodySmall
                )
                Text(
                    "Preset bawaan adalah subset dari \"Cream of the Crop\" " +
                        "(projectM-visualizer/presets-cream-of-the-crop, dikurasi ISOSCELES); " +
                        "nama berkas preset dipertahankan apa adanya untuk atribusi penulisnya. " +
                        "LICENSE.md dari paket itu disertakan apa adanya di aplikasi " +
                        "(assets/milkdrop/LICENSE.md) dan berbunyi:",
                    color = ShyntaxMuted,
                    style = MaterialTheme.typography.bodySmall
                )
                Text(
                    "\"Milkdrop presets were, in almost all cases, not released under any " +
                        "specific license. Theoretically, each preset author holds the full " +
                        "copyright on any released presets. Since the presets were freely " +
                        "released and have been used in so many packages and applications in " +
                        "the past two decades, it is safe to assume them to be in the public " +
                        "domain.\n\nIf any preset author doesn't want their own creation in " +
                        "this repository, please contact the projectM team and we will remove " +
                        "the preset(s) from future releases.\"",
                    color = ShyntaxMuted,
                    style = MaterialTheme.typography.bodySmall
                )
                Text(
                    "Mode Avee adalah port gaya visualizer Avee Player " +
                        "(AveeOpenPlayer, dilisensikan Apache License 2.0): segment spectrum " +
                        "melingkar/lurus, partikel, dan sampul album buram ditulis ulang " +
                        "untuk Shyntax dan diberi makan PCM internal, tanpa izin mikrofon. " +
                        "Tidak ada kode Avee, iklan, atau pustaka binernya yang disertakan. " +
                        "Atribusi dan ringkasan lisensi ada di docs/THIRD_PARTY.md.",
                    color = ShyntaxMuted,
                    style = MaterialTheme.typography.bodySmall
                )
                Text(
                    "Penulis preset yang keberatan presetnya disertakan dapat menghubungi " +
                        "tim projectM untuk penghapusan dari rilis berikutnya, atau membuka " +
                        "issue di repositori Shyntax Audio agar preset itu dicabut dari " +
                        "aplikasi ini.",
                    color = ShyntaxMuted,
                    style = MaterialTheme.typography.bodySmall
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Tutup", color = ShyntaxIce) }
        }
    )
}

@Composable
private fun VisualizerCanvas(
    mode: String,
    waveform: FloatArray,
    fft: FloatArray,
    fps: Int,
    quality: Int,
    modifier: Modifier = Modifier,
    artwork: Bitmap? = null
) {
    val fftState = rememberUpdatedState(fft)
    val waveformState = rememberUpdatedState(waveform)
    val smoothed = remember(quality) { FloatArray(quality) }
    val peaks = remember(quality) { FloatArray(quality) }
    var beatPulse by remember { mutableFloatStateOf(0f) }
    var energyAverage by remember { mutableFloatStateOf(0f) }
    var phase by remember { mutableFloatStateOf(0f) }
    var frameVersion by remember { mutableIntStateOf(0) }

    // Cache deterministic particle parameters once; only their animated position changes.
    val particleBase = remember {
        Array(7) { FloatArray(90) }.also { data ->
            for (i in 0 until 90) {
                for (salt in 1..6) data[salt][i] = particleHash(i, salt)
                data[0][i] = if (particleHash(i, 2) > 0.5f) 1f else -1f
            }
        }
    }

    // Animation work and redraws follow the selected FPS instead of the display refresh rate.
    LaunchedEffect(fps, quality) {
        var lastFrameAt = 0L
        while (true) {
            val now = android.os.SystemClock.elapsedRealtime()
            val deltaMs = if (lastFrameAt == 0L) 1000f / fps
                else (now - lastFrameAt).toFloat().coerceIn(1f, 250f)
            lastFrameAt = now
            val frames = deltaMs / 16.7f
            phase += 0.004f * frames

            val target = fftState.value
            val bassBins = min(6, quality)
            var bass = 0f
            for (i in 0 until bassBins) {
                if (i < target.size) bass += target[i].coerceIn(0f, 1f)
            }
            if (bassBins > 0) bass /= bassBins
            val averageK = 1f - 0.96f.pow(frames)
            energyAverage = if (energyAverage <= 0f) bass
                else energyAverage + (bass - energyAverage) * averageK
            if (bass > 0.12f && bass > energyAverage * 1.28f) beatPulse = 1f
            beatPulse *= 0.90f.pow(frames)
            val attackK = 1f - 0.45f.pow(frames)
            val decayK = 1f - 0.90f.pow(frames)
            for (i in 0 until quality) {
                val t = if (i < target.size) target[i].coerceIn(0f, 1f) else 0f
                val current = smoothed[i]
                val next = if (t > current) current + (t - current) * attackK
                    else current + (t - current) * decayK
                smoothed[i] = next
                peaks[i] = maxOf(next, peaks[i] - 0.0035f * frames)
            }
            frameVersion++
            delay((1000L / fps).coerceAtLeast(1L))
        }
    }

    // Sampul buram mode Avee: perkecil ekstrem lalu regangkan kembali.
    // Bekerja di semua API (Modifier.blur baru ada di API 31) dan murah.
    val blurredArtwork = remember(artwork, mode) {
        if (mode == VISUALIZER_MODE_AVEE && artwork != null && artwork.width > 0 && artwork.height > 0) {
            runCatching {
                Bitmap.createScaledBitmap(artwork, 24, 24, true).asImageBitmap()
            }.getOrNull()
        } else {
            null
        }
    }
    Box(modifier.background(VisualBg)) {
        if (blurredArtwork != null) {
            Image(
                blurredArtwork, null,
                Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
                alpha = 0.55f
            )
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.45f)))
        }
    Canvas(Modifier.fillMaxSize()) {
        // Read once per scheduled frame to invalidate the drawing layer without per-bin Compose state.
        frameVersion
        val w = size.width
        val h = size.height
        val values = smoothed
        when (mode) {
            "Waveform", "Oscilloscope" -> {
                val samples = waveformState.value
                val sampleCount = min(samples.size, quality * 4)
                val mid = h / 2f
                drawLine(Color(0xFF27465A), Offset(0f, mid), Offset(w, mid), 1f)
                if (sampleCount > 1) {
                    val stepX = w / (sampleCount - 1).toFloat()
                    var previousX = 0f
                    var previousY = mid - samples[0] * h * 0.42f
                    for (i in 1 until sampleCount) {
                        val x = i * stepX
                        val y = mid - samples[i] * h * 0.42f
                        drawLine(VisualIce, Offset(previousX, previousY), Offset(x, y),
                            if (mode == "Oscilloscope") 2.5f else 1.8f, cap = StrokeCap.Round)
                        previousX = x
                        previousY = y
                    }
                }
            }
            "Circular" -> {
                val cx = w / 2f
                val cy = h / 2f
                val radius = min(w, h) * (0.22f + beatPulse * 0.025f)
                drawCircle(VisualIce.copy(alpha = 0.16f + beatPulse * 0.30f), radius * 0.62f, Offset(cx, cy))
                drawCircle(Color(0xFF25465B), radius, Offset(cx, cy), style = Stroke(2f))
                for (i in 0 until quality) {
                    val angle = (i.toFloat() / quality) * (2.0 * PI) - PI / 2.0
                    val value = values[i]
                    val outer = radius + value * min(w, h) * 0.24f
                    drawLine(VisualIce,
                        Offset(cx + cos(angle).toFloat() * radius, cy + sin(angle).toFloat() * radius),
                        Offset(cx + cos(angle).toFloat() * outer, cy + sin(angle).toFloat() * outer),
                        strokeWidth = 2.4f, cap = StrokeCap.Round)
                }
            }
            "Particles" -> {
                val cx = w / 2f
                val cy = h / 2f
                val maxRadius = min(w, h) * 0.5f
                for (i in 0 until 90) {
                    val direction = particleBase[0][i]
                    val angle = particleBase[1][i] * (2.0 * PI).toFloat() +
                        direction * phase * (0.4f + particleBase[3][i] * 0.9f)
                    val binIndex = (particleBase[4][i] * quality).toInt().coerceIn(0, quality - 1)
                    val energy = values[binIndex]
                    val radius = maxRadius * (0.10f + particleBase[5][i] * 0.55f + energy * 0.22f + beatPulse * 0.10f)
                    val x = cx + cos(angle) * radius
                    val y = cy + sin(angle) * radius
                    val particleSize = 1.5f + particleBase[6][i] * 3f + energy * 5f + beatPulse * 2.5f
                    val alpha = (0.25f + energy * 0.55f + beatPulse * 0.20f).coerceIn(0f, 1f)
                    drawCircle(VisualIce.copy(alpha = alpha), particleSize, Offset(x, y))
                }
            }
            VISUALIZER_MODE_AVEE -> {
                // Port gaya Avee: cincin segment spectrum simetris, bar
                // segment lurus di bawah, partikel melayang, sampul buram
                // di belakang (digambar Box di luar canvas ini).
                val cx = w / 2f
                val cy = h * 0.44f
                val minSide = min(w, h)
                val baseRadius = minSide * (0.24f + beatPulse * 0.018f)
                val segmentCount = quality.coerceIn(48, 96)
                val radialSteps = 12
                val stepLength = minSide * 0.016f
                val stepGap = minSide * 0.006f
                drawCircle(
                    VisualIce.copy(alpha = 0.10f + beatPulse * 0.22f),
                    baseRadius * 0.86f, Offset(cx, cy)
                )
                drawCircle(Color(0xFF2A5A73), baseRadius * 0.86f, Offset(cx, cy), style = Stroke(2f))
                for (i in 0 until segmentCount) {
                    val bin = AveeVisualizerMath.mirroredBin(i, segmentCount, quality)
                    val value = values[bin]
                    val lit = AveeVisualizerMath.litSegments(value, radialSteps)
                    val angle = (i.toFloat() / segmentCount) * (2.0 * PI) - PI / 2.0
                    val dirX = cos(angle).toFloat()
                    val dirY = sin(angle).toFloat()
                    for (step in 0 until lit) {
                        val heat = AveeVisualizerMath.segmentHeat(step, radialSteps)
                        val r0 = baseRadius + step * (stepLength + stepGap)
                        val r1 = r0 + stepLength
                        val color = Color(
                            red = 0.38f + heat * 0.62f,
                            green = 0.85f + heat * 0.15f,
                            blue = 1f,
                            alpha = 0.35f + heat * 0.65f
                        )
                        drawLine(
                            color,
                            Offset(cx + dirX * r0, cy + dirY * r0),
                            Offset(cx + dirX * r1, cy + dirY * r1),
                            strokeWidth = (minSide * 0.008f).coerceAtLeast(2f),
                            cap = StrokeCap.Round
                        )
                    }
                }
                // Partikel Avee: titik kecil melayang mengikuti energi bin.
                for (i in 0 until 70) {
                    val direction = particleBase[0][i]
                    val angle = particleBase[1][i] * (2.0 * PI).toFloat() +
                        direction * phase * (0.25f + particleBase[3][i] * 0.6f)
                    val binIndex = (particleBase[4][i] * quality).toInt().coerceIn(0, quality - 1)
                    val energy = values[binIndex]
                    val radius = minSide * (0.30f + particleBase[5][i] * 0.34f + energy * 0.10f + beatPulse * 0.05f)
                    val x = cx + cos(angle) * radius
                    val y = cy + sin(angle) * radius * 0.92f
                    val particleSize = 1.2f + particleBase[6][i] * 2.4f + energy * 3.5f
                    val alpha = (0.18f + energy * 0.55f + beatPulse * 0.18f).coerceIn(0f, 1f)
                    drawCircle(Color.White.copy(alpha = alpha), particleSize, Offset(x, y))
                }
                // Bar segment lurus di dasar layar, ciri khas Avee.
                val columns = 32
                val columnGap = w * 0.006f
                val columnWidth = (w * 0.88f - columnGap * (columns - 1)) / columns
                val startX = w * 0.06f
                val baseY = h * 0.96f
                val linearSteps = 10
                val linearStepH = h * 0.011f
                val linearGap = h * 0.004f
                for (column in 0 until columns) {
                    val bin = (column.toLong() * quality / columns).toInt().coerceIn(0, quality - 1)
                    val lit = AveeVisualizerMath.litSegments(values[bin], linearSteps)
                    for (step in 0 until lit) {
                        val heat = AveeVisualizerMath.segmentHeat(step, linearSteps)
                        val y = baseY - (step + 1) * linearStepH - step * linearGap
                        drawRoundRect(
                            Color(
                                red = 0.38f + heat * 0.62f,
                                green = 0.85f + heat * 0.15f,
                                blue = 1f,
                                alpha = 0.30f + heat * 0.70f
                            ),
                            Offset(startX + column * (columnWidth + columnGap), y),
                            Size(columnWidth.coerceAtLeast(1f), linearStepH),
                            cornerRadius = androidx.compose.ui.geometry.CornerRadius(2f, 2f)
                        )
                    }
                }
            }
            else -> {
                val gap = 3f
                val barWidth = (w - gap * quality) / quality
                for (i in 0 until quality) {
                    val value = values[i]
                    val barHeight = (value * h * 0.88f).coerceAtLeast(2f)
                    drawRoundRect(VisualIce, Offset(i * (barWidth + gap), h - barHeight),
                        Size(barWidth.coerceAtLeast(1f), barHeight),
                        cornerRadius = androidx.compose.ui.geometry.CornerRadius(4f, 4f))
                    val peak = peaks[i]
                    if (peak > value + 0.02f) {
                        val peakHeight = (peak * h * 0.88f).coerceAtLeast(2f)
                        drawRect(VisualIce.copy(alpha = 0.85f),
                            Offset(i * (barWidth + gap), h - peakHeight - 4f),
                            Size(barWidth.coerceAtLeast(1f), 3f))
                    }
                }
            }
        }
    }
    }
}
