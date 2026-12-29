package com.shyntax.audio

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

data class LyricLine(val timeMs: Long?, val text: String)

fun parseLrcOffsetMs(raw: String): Long {
    val match = Regex("""\[offset:\s*([+-]?\d+)\s*]""", RegexOption.IGNORE_CASE).find(raw)
        ?: return 0L
    return (match.groupValues[1].toLongOrNull() ?: 0L).coerceIn(-60_000L, 60_000L)
}

/**
 * Writes or replaces `[offset:<ms>]` inside an LRC document while leaving every timed lyric line intact.
 */
fun applyLrcOffset(raw: String, offsetMs: Long): String {
    val clamped = offsetMs.coerceIn(-60_000L, 60_000L)
    val offsetTagRegex = Regex("""(?im)^\[offset:\s*[+-]?\d+\s*]\r?\n?""")
    val stripped = offsetTagRegex.replace(raw, "")
    return if (clamped == 0L) {
        stripped
    } else {
        "[offset:$clamped]\n$stripped"
    }
}

fun parseLyrics(raw: String): List<LyricLine> {
    val timestamp = Regex("""\[(\d{1,2}):(\d{2})(?:[.:](\d{1,3}))?]""")
    val metadataTag = Regex("""^\[[a-zA-Z]+:.*]$""")
    val result = mutableListOf<LyricLine>()
    raw.lineSequence().forEach { line ->
        val trimmed = line.trim()
        if (metadataTag.matches(trimmed) && !timestamp.containsMatchIn(trimmed)) {
            return@forEach
        }
        val matches = timestamp.findAll(line).toList()
        val text = timestamp.replace(line, "").trim()
        if (matches.isEmpty()) {
            if (text.isNotBlank()) result.add(LyricLine(null, text))
        } else {
            matches.forEach { match ->
                val minutes = match.groupValues[1].toLongOrNull() ?: 0L
                val seconds = match.groupValues[2].toLongOrNull() ?: 0L
                val fractionRaw = match.groupValues[3]
                val millis = when (fractionRaw.length) {
                    1 -> (fractionRaw.toLongOrNull() ?: 0L) * 100L
                    2 -> (fractionRaw.toLongOrNull() ?: 0L) * 10L
                    3 -> fractionRaw.toLongOrNull() ?: 0L
                    else -> 0L
                }
                result.add(LyricLine((minutes * 60L + seconds) * 1000L + millis, text))
            }
        }
    }
    return result.sortedWith(compareBy<LyricLine> { it.timeMs ?: Long.MAX_VALUE })
}

/**
 * Tint sampled from the artwork (Spotify-style backdrop); falls back to ice
 * blue. Gelap deepens the cover colour so white lines sit on it, Terang washes
 * it out towards the background instead, because dark lines over a deep tint
 * wouldn't be readable at all.
 */
private fun artworkTint(bitmap: Bitmap?, isDark: Boolean): Color {
    val fallback = if (isDark) Color(0xFF0E2A38) else Color(0xFFD3EAF5)
    if (bitmap == null) return fallback
    return try {
        val small = Bitmap.createScaledBitmap(bitmap, 12, 12, true)
        var r = 0L
        var g = 0L
        var b = 0L
        var n = 0
        for (x in 0 until small.width) {
            for (y in 0 until small.height) {
                val p = small.getPixel(x, y)
                r += android.graphics.Color.red(p)
                g += android.graphics.Color.green(p)
                b += android.graphics.Color.blue(p)
                n++
            }
        }
        if (n == 0) return fallback
        val cover = Color(
            red = r.toFloat() / n / 255f,
            green = g.toFloat() / n / 255f,
            blue = b.toFloat() / n / 255f
        )
        if (isDark) {
            Color(cover.red * 0.5f, cover.green * 0.5f, cover.blue * 0.5f)
        } else {
            // 80% of the way to the light background: the cover still tints
            // the screen, but the darkest possible cover lands near #BABFC3,
            // which keeps the sung line near 9.8:1.
            androidx.compose.ui.graphics.lerp(cover, ShyntaxLightPalette.background, 0.80f)
        }
    } catch (e: Exception) {
        fallback
    }
}

/**
 * Full-screen Spotify-style lyrics: large bold lines over an artwork-tinted
 * backdrop, the line being sung at full strength, the rest dimmed, auto-scrolling
 * with playback. Tapping a timestamped line seeks to it. Includes fine sync
 * offset controls (-0.5s / -0.1s / +0.1s / +0.5s / Reset) and Save Offset to LRC.
 */
@Composable
fun LyricsDialog(
    lyrics: String,
    positionMs: Long,
    artwork: Bitmap?,
    onImportLyrics: () -> Unit,
    onSeek: (Long) -> Unit,
    onlineStatus: String,
    onFetchOnline: () -> Unit,
    onDismiss: () -> Unit,
    trackTitle: String = "",
    trackArtist: String = "",
    onSaveLyricsOffset: ((String) -> Unit)? = null
) {
    val lines = remember(lyrics) { parseLyrics(lyrics) }
    val synced = lines.any { it.timeMs != null }
    val savedOffsetMs = remember(lyrics) { parseLrcOffsetMs(lyrics) }
    var offsetMs by remember(lyrics) { mutableLongStateOf(savedOffsetMs) }
    var offsetSavedNotice by remember(lyrics) { mutableStateOf("") }
    val effectivePosMs = (positionMs + offsetMs).coerceAtLeast(0L)
    val activeIndex = if (synced) lines.indexOfLast { it.timeMs != null && it.timeMs <= effectivePosMs } else -1
    val isDark = ShyntaxThemeState.palette.isDark
    val tint = remember(artwork, isDark) { artworkTint(artwork, isDark) }
    // Dimmed lines need more opacity in Terang: dark text at 42% over a pale
    // tint is much weaker than white at 42% over black.
    val dimAlpha = if (isDark) 0.42f else 0.60f
    val listState = rememberLazyListState()
    LaunchedEffect(activeIndex) {
        if (activeIndex >= 0) {
            val offset = listState.layoutInfo.viewportSize.height / 3
            listState.animateScrollToItem(activeIndex, -offset)
        }
    }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(tint, ShyntaxBackground)))) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f).padding(start = 12.dp)) {
                    Text(
                        trackTitle.ifBlank { "Lirik" },
                        color = ShyntaxText,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1
                    )
                    if (trackArtist.isNotBlank()) {
                        Text(trackArtist, color = ShyntaxMuted, fontSize = 12.sp, maxLines = 1)
                    }
                }
                IconButton(onClick = onDismiss) { Icon(Icons.Default.Close, "Tutup", tint = ShyntaxText) }
            }
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(onClick = onFetchOnline, modifier = Modifier.weight(1f)) { Text("Cari Lirik Online") }
                OutlinedButton(onClick = onImportLyrics, modifier = Modifier.weight(1f)) { Text("Impor dari File") }
            }
            if (synced) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedButton(
                        onClick = { offsetMs = (offsetMs - 500L).coerceAtLeast(-30_000L); offsetSavedNotice = "" },
                        contentPadding = PaddingValues(horizontal = 7.dp, vertical = 2.dp)
                    ) { Text("-0.5s", fontSize = 11.sp) }
                    OutlinedButton(
                        onClick = { offsetMs = (offsetMs - 100L).coerceAtLeast(-30_000L); offsetSavedNotice = "" },
                        contentPadding = PaddingValues(horizontal = 7.dp, vertical = 2.dp)
                    ) { Text("-0.1s", fontSize = 11.sp) }
                    Text(
                        String.format(java.util.Locale.US, "%+.1fs", offsetMs / 1000.0),
                        color = if (offsetMs != 0L) ShyntaxIce else ShyntaxText,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 4.dp)
                    )
                    OutlinedButton(
                        onClick = { offsetMs = (offsetMs + 100L).coerceAtMost(30_000L); offsetSavedNotice = "" },
                        contentPadding = PaddingValues(horizontal = 7.dp, vertical = 2.dp)
                    ) { Text("+0.1s", fontSize = 11.sp) }
                    OutlinedButton(
                        onClick = { offsetMs = (offsetMs + 500L).coerceAtMost(30_000L); offsetSavedNotice = "" },
                        contentPadding = PaddingValues(horizontal = 7.dp, vertical = 2.dp)
                    ) { Text("+0.5s", fontSize = 11.sp) }
                    if (offsetMs != savedOffsetMs && onSaveLyricsOffset != null) {
                        TextButton(
                            onClick = {
                                onSaveLyricsOffset(applyLrcOffset(lyrics, offsetMs))
                                offsetSavedNotice = "Offset LRC disimpan (${String.format(java.util.Locale.US, "%+.1fs", offsetMs / 1000.0)})."
                            },
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp)
                        ) { Text("Simpan", color = ShyntaxIce, fontSize = 11.5.sp, fontWeight = FontWeight.Bold) }
                    } else if (offsetMs != 0L) {
                        TextButton(
                            onClick = { offsetMs = 0L; offsetSavedNotice = "" },
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp)
                        ) { Text("Reset", color = ShyntaxIce, fontSize = 11.5.sp) }
                    }
                }
            }
            val bannerText = offsetSavedNotice.ifBlank { onlineStatus }
            if (bannerText.isNotBlank()) {
                Text(
                    bannerText,
                    color = ShyntaxIce, fontSize = 12.sp, textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)
                )
            }
            if (lyrics.isBlank()) {
                Box(Modifier.weight(1f).fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                    Text(
                        "Belum ada lirik untuk lagu ini.\nKetuk Cari Lirik Online untuk mengambil lirik dari internet, atau Impor dari File untuk memilih file .lrc / .txt.",
                        color = ShyntaxText.copy(alpha = .75f), fontSize = 16.sp, lineHeight = 24.sp,
                        textAlign = TextAlign.Center
                    )
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    contentPadding = PaddingValues(horizontal = 28.dp, vertical = 20.dp)
                ) {
                    itemsIndexed(lines) { index, line ->
                        val timeMs = line.timeMs
                        Text(
                            line.text,
                            color = when {
                                !synced -> ShyntaxText.copy(alpha = .9f)
                                index == activeIndex -> ShyntaxText
                                else -> ShyntaxText.copy(alpha = dimAlpha)
                            },
                            fontSize = 24.sp, lineHeight = 33.sp, fontWeight = FontWeight.Bold,
                            modifier = Modifier.fillMaxWidth()
                                .then(if (timeMs != null) Modifier.clickable { onSeek((timeMs - offsetMs).coerceAtLeast(0L)) } else Modifier)
                                .padding(vertical = 9.dp)
                        )
                    }
                }
            }
            if (synced) {
                Text(
                    "Ketuk baris lirik untuk melompat ke bagian itu",
                    color = ShyntaxText.copy(alpha = dimAlpha + 0.08f), fontSize = 11.sp,
                    modifier = Modifier.fillMaxWidth().padding(bottom = 14.dp),
                    textAlign = TextAlign.Center
                )
            }
        }
    }
}
