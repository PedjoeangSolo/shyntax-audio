package com.shyntax.audio

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.filled.Waves
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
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

val VisualizerModes = listOf(
    "Waveform", "Spectrum", "Circular", "Oscilloscope", "Particles"
)

/** Deterministic 0..1 pseudo-random per (particle, salt) so particles keep stable identities. */
private fun particleHash(index: Int, salt: Int): Float {
    val x = sin(index * 127.1 + salt * 311.7) * 43758.5453
    return (x - floor(x)).toFloat()
}

/**
 * Latar visualizer layar Putar (Pure-Kotlin Canvas dari PCM internal analyzer).
 * Hanya dikomposisikan saat mode tampilan bukan Mati, jadi mode Mati benar-benar
 * menghentikan render tanpa izin mikrofon.
 */
@Composable
fun VisualizerBackground(
    mode: String,
    waveform: FloatArray,
    fft: FloatArray,
    fps: Int,
    quality: Int,
    modifier: Modifier = Modifier
) {
    val safeMode = if (mode in VisualizerModes) mode else "Spectrum"
    VisualizerCanvas(safeMode, waveform, fft, fps, quality, modifier)
}

/**
 * Satu tombol ringkas 3 fungsi visualizer di header layar Putar:
 * sekali ketuk berganti Mati -> Background -> Fullscreen -> Mati,
 * ikon + label kecil menunjukkan mode aktif, tekan lama membuka
 * pengaturan mode visual, FPS, dan resolusi bin.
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
                contentDescription = "Visualizer: ${displayMode.label}. Ketuk untuk ganti mode, tekan lama untuk pengaturan visualizer",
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
 * Pengaturan visualizer Pure-Kotlin PCM internal: mode tampilan (Mati/Latar/Fullscreen),
 * 5 mode visual, FPS, dan resolusi BINS.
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
    onDismiss: () -> Unit
) {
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
                        "di belakang UI pemutar. Fullscreen: background, lalu UI hilang " +
                        "sesudah 2 detik tanpa sentuhan; sentuh layar untuk memunculkannya, " +
                        "Back kembali ke Background.",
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
    modifier: Modifier = Modifier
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

    Canvas(modifier.background(VisualBg)) {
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
