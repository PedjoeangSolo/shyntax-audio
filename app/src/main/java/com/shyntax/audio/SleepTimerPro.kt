package com.shyntax.audio

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale
import kotlin.math.PI
import kotlin.math.cos

enum class SleepTimerMode {
    OFF,
    COUNTDOWN,
    END_OF_TRACK
}

data class SleepTimerState(
    val mode: SleepTimerMode = SleepTimerMode.OFF,
    val endTimeMs: Long = 0L,
    val fadeOutSeconds: Int = DEFAULT_FADE_OUT_SECONDS
) {
    val isActive: Boolean get() = mode != SleepTimerMode.OFF

    companion object {
        const val DEFAULT_FADE_OUT_SECONDS = 10
        val PRESET_MINUTES = listOf(15, 30, 45, 60)
        val FADE_OUT_OPTIONS = listOf(0, 10, 20)
        val OFF = SleepTimerState()
    }
}

/**
 * Pure JVM sleep timer math supporting quick presets, "End of Current Track",
 * and smooth raised-cosine volume fade-out during the final N seconds.
 */
object SleepTimerLogic {
    fun remainingMs(state: SleepTimerState, nowMs: Long): Long {
        if (state.mode != SleepTimerMode.COUNTDOWN) return 0L
        return (state.endTimeMs - nowMs).coerceAtLeast(0L)
    }

    fun isExpired(state: SleepTimerState, nowMs: Long): Boolean {
        return state.mode == SleepTimerMode.COUNTDOWN && state.endTimeMs > 0L && nowMs >= state.endTimeMs
    }

    /**
     * Returns `[0f, 1f]` raised-cosine fade-out multiplier during the final `fadeOutSeconds`
     * of a countdown timer. Returns `1f` when `OFF`, `END_OF_TRACK`, or outside the fade window.
     */
    fun fadeOutVolumeMultiplier(state: SleepTimerState, nowMs: Long): Float {
        if (state.mode != SleepTimerMode.COUNTDOWN || state.fadeOutSeconds <= 0) return 1f
        val rem = remainingMs(state, nowMs)
        val fadeWindowMs = state.fadeOutSeconds * 1000L
        if (rem >= fadeWindowMs) return 1f
        if (rem <= 0L) return 0f
        val frac = rem.toDouble() / fadeWindowMs.toDouble() // 1.0 -> 0.0
        return (0.5 * (1.0 - cos(PI * frac))).toFloat().coerceIn(0f, 1f)
    }

    fun formatRemaining(remainingMs: Long): String {
        val totalSec = (remainingMs.coerceAtLeast(0L) + 999L) / 1000L
        val mins = totalSec / 60L
        val secs = totalSec % 60L
        return String.format(Locale.US, "%02d:%02d", mins, secs)
    }
}

@Composable
fun SleepTimerProDialog(
    state: SleepTimerState,
    nowMs: Long,
    onSetState: (SleepTimerState) -> Unit,
    onDismiss: () -> Unit
) {
    var fadeSec by remember(state.fadeOutSeconds) { mutableIntStateOf(state.fadeOutSeconds) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = ShyntaxPanel,
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("TIMER TIDUR PRO", color = ShyntaxIce, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 2.sp)
                Text("Hentikan Otomatis", color = ShyntaxText, fontSize = 19.sp, fontWeight = FontWeight.Bold)
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                val statusText = when (state.mode) {
                    SleepTimerMode.OFF -> "Pilih durasi atau akhir lagu ini. Pemutaran akan melandai halus sebelum dijeda."
                    SleepTimerMode.END_OF_TRACK -> "Aktif: Pemutaran akan berhenti tepat saat lagu ini selesai."
                    SleepTimerMode.COUNTDOWN -> {
                        val rem = SleepTimerLogic.remainingMs(state, nowMs)
                        "Aktif: Sisa ${SleepTimerLogic.formatRemaining(rem)} (fade-out ${state.fadeOutSeconds} dtk)."
                    }
                }
                Text(statusText, color = if (state.isActive) ShyntaxIce else ShyntaxMuted, fontSize = 12.5.sp)

                ShyntaxSectionHeader("Preset Cepat")
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    SleepTimerState.PRESET_MINUTES.forEach { minutes ->
                        FilterChip(
                            selected = false,
                            onClick = {
                                onSetState(
                                    SleepTimerState(
                                        mode = SleepTimerMode.COUNTDOWN,
                                        endTimeMs = System.currentTimeMillis() + minutes * 60_000L,
                                        fadeOutSeconds = fadeSec
                                    )
                                )
                                onDismiss()
                            },
                            label = { Text("$minutes mnt", fontSize = 12.sp) }
                        )
                    }
                }
                FilterChip(
                    selected = state.mode == SleepTimerMode.END_OF_TRACK,
                    onClick = {
                        onSetState(
                            SleepTimerState(
                                mode = SleepTimerMode.END_OF_TRACK,
                                endTimeMs = 0L,
                                fadeOutSeconds = 0
                            )
                        )
                        onDismiss()
                    },
                    label = { Text("Akhir lagu ini", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold) }
                )

                HorizontalDivider(color = ShyntaxBorder)
                ShyntaxSectionHeader("Fade-Out Halus Sebelum Berhenti")
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    SleepTimerState.FADE_OUT_OPTIONS.forEach { sec ->
                        FilterChip(
                            selected = fadeSec == sec,
                            onClick = {
                                fadeSec = sec
                                if (state.mode == SleepTimerMode.COUNTDOWN) {
                                    onSetState(state.copy(fadeOutSeconds = sec))
                                }
                            },
                            label = { Text(if (sec == 0) "Langsung" else "$sec detik", fontSize = 12.sp) }
                        )
                    }
                }

                if (state.isActive) {
                    TextButton(
                        onClick = {
                            onSetState(SleepTimerState.OFF)
                            onDismiss()
                        }
                    ) {
                        Text("Batalkan Timer", color = ShyntaxWarning, fontWeight = FontWeight.Bold)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Tutup", color = ShyntaxIce) }
        }
    )
}
