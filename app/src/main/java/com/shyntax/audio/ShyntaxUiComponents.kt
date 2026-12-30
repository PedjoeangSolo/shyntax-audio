package com.shyntax.audio

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Shared visual tokens and small UI building blocks reused across Now Playing,
 * Library, Sound Engine, Equalizer, and Output Settings.
 *
 * The tokens resolve through [ShyntaxThemeState] instead of holding dark
 * constants, so Gelap, Terang and Auto reach every screen and dialog from one
 * place. Screens should paint with these rather than `Color.White` or a hex
 * literal: a literal that reads well on black is exactly what turns invisible
 * in Terang. The exceptions are colours that sit on something the theme
 * doesn't own, such as a white icon on a coloured category circle.
 */
internal val ShyntaxIce: Color get() = ShyntaxThemeState.palette.ice
internal val ShyntaxOnIce: Color get() = ShyntaxThemeState.palette.onIce
internal val ShyntaxBackground: Color get() = ShyntaxThemeState.palette.background
internal val ShyntaxBackgroundTop: Color get() = ShyntaxThemeState.palette.backgroundTop
internal val ShyntaxPanel: Color get() = ShyntaxThemeState.palette.panel
internal val ShyntaxPanelRaised: Color get() = ShyntaxThemeState.palette.panelRaised
internal val ShyntaxSelectedFill: Color get() = ShyntaxThemeState.palette.selectedFill
internal val ShyntaxBorder: Color get() = ShyntaxThemeState.palette.border
internal val ShyntaxText: Color get() = ShyntaxThemeState.palette.text
internal val ShyntaxMuted: Color get() = ShyntaxThemeState.palette.muted
internal val ShyntaxWarning: Color get() = ShyntaxThemeState.palette.warning
internal val ShyntaxDanger: Color get() = ShyntaxThemeState.palette.danger
internal val ShyntaxBottomBar: Color get() = ShyntaxThemeState.palette.bottomBar
internal val ShyntaxInactiveTrack: Color get() = ShyntaxThemeState.palette.inactiveTrack
internal val ShyntaxMeterTrack: Color get() = ShyntaxThemeState.palette.meterTrack
internal val ShyntaxPlayButton: Color get() = ShyntaxThemeState.palette.playButton
internal val ShyntaxOnPlayButton: Color get() = ShyntaxThemeState.palette.onPlayButton
internal val ShyntaxArtworkScrim: Color get() = ShyntaxThemeState.palette.artworkScrim

/**
 * Stable Compose test tags shared across production UI and unit/instrumented tests.
 */
internal object ShyntaxTestTags {
    const val BIT_PERFECT_SWITCH = "bit_perfect_switch"
    const val NOW_PLAYING_SCREEN = "now_playing_screen"
    const val NOW_PLAYING_STATUS_CARD = "now_playing_status_card"
    const val LIBRARY_SCREEN = "library_screen"
    const val BOTTOM_NAV_PLAYER = "bottom_nav_player"
    const val BOTTOM_NAV_LIBRARY = "bottom_nav_library"
    const val BOTTOM_NAV_LYRICS = "bottom_nav_lyrics"
    const val BOTTOM_NAV_AUDIO = "bottom_nav_audio"
    const val EQUALIZER_SCREEN = "equalizer_screen"
    const val EQUALIZER_BACK = "equalizer_back"
    const val SOUND_ENGINE_SCREEN = "sound_engine_screen"
    const val SOUND_ENGINE_BACK = "sound_engine_back"
    const val SOUND_ENGINE_TAB_ENGINE = "sound_engine_tab_engine"
    const val SOUND_ENGINE_TAB_DIAGNOSTICS = "sound_engine_tab_diagnostics"
    const val SOUND_ENGINE_PANEL_ENGINE = "sound_engine_panel_engine"
    const val SOUND_ENGINE_PANEL_DIAGNOSTICS = "sound_engine_panel_diagnostics"
    const val SOUND_ENGINE_MODE_LEGACY = "sound_engine_mode_legacy"
    const val SOUND_ENGINE_MODE_NATIVE = "sound_engine_mode_native"
    const val SOUND_ENGINE_MODE_BYPASS = "sound_engine_mode_bypass"
    const val DIAGNOSTICS_LAYER_SOURCE = "diagnostics_layer_source"
    const val DIAGNOSTICS_LAYER_PROCESS = "diagnostics_layer_process"
    const val DIAGNOSTICS_LAYER_OUTPUT = "diagnostics_layer_output"
    const val DIAGNOSTICS_REFRESH_BUTTON = "diagnostics_refresh_button"
    const val SETTINGS_BUTTON = "settings_button"
    const val THEME_OPTION_DARK = "theme_option_dark"
    const val THEME_OPTION_LIGHT = "theme_option_light"
    const val THEME_OPTION_AUTO = "theme_option_auto"
}

@Composable
internal fun ShyntaxSectionHeader(
    title: String,
    modifier: Modifier = Modifier
) {
    Text(
        text = title.uppercase(),
        color = ShyntaxIce,
        fontSize = 10.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = 1.5.sp,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier
    )
}

/**
 * Label-value row that adapts cleanly to long values (Bluetooth names, sample rate lists,
 * API 31 profiles) by stacking vertically instead of crushing text into narrow columns.
 */
@Composable
internal fun ShyntaxInfoRow(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    valueColor: Color = ShyntaxText
) {
    if (label.isBlank()) {
        Text(
            text = value,
            color = valueColor,
            fontSize = 12.sp,
            modifier = modifier
                .fillMaxWidth()
                .padding(vertical = 2.dp)
        )
        return
    }
    val stackVertically = value.length > 28 || label.length > 24
    if (stackVertically) {
        Column(
            modifier = modifier
                .fillMaxWidth()
                .padding(vertical = 3.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = label,
                color = ShyntaxMuted,
                fontSize = 12.sp
            )
            Text(
                text = value,
                color = valueColor,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium
            )
        }
    } else {
        Row(
            modifier = modifier
                .fillMaxWidth()
                .padding(vertical = 3.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.Top
        ) {
            Text(
                text = label,
                color = ShyntaxMuted,
                fontSize = 12.sp,
                modifier = Modifier.weight(0.45f)
            )
            Text(
                text = value,
                color = valueColor,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                textAlign = TextAlign.End,
                modifier = Modifier.weight(0.55f)
            )
        }
    }
}

/**
 * Full-width shortcut/navigation row used in both Settings and Sound Engine.
 */
@Composable
internal fun ShyntaxActionRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        color = ShyntaxPanelRaised,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, ShyntaxBorder),
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 54.dp)
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = ShyntaxIce,
                modifier = Modifier.size(22.dp)
            )
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    color = ShyntaxText,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = subtitle,
                    color = ShyntaxMuted,
                    fontSize = 12.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Spacer(Modifier.width(6.dp))
            Icon(
                imageVector = Icons.Default.ChevronRight,
                contentDescription = null,
                tint = ShyntaxMuted,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}

/**
 * Labeled action chip with icon + readable single-line label and Material3 48dp touch target.
 */
@Composable
internal fun ShyntaxActionChip(
    label: String,
    icon: ImageVector,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    selected: Boolean = false
) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        modifier = modifier,
        leadingIcon = {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(16.dp)
            )
        },
        label = {
            Text(
                text = label,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                softWrap = false
            )
        },
        colors = FilterChipDefaults.filterChipColors(
            containerColor = ShyntaxPanelRaised,
            labelColor = ShyntaxText,
            iconColor = ShyntaxIce,
            selectedContainerColor = ShyntaxSelectedFill,
            selectedLabelColor = ShyntaxIce,
            selectedLeadingIconColor = ShyntaxIce
        )
    )
}

/**
 * Compact status or warning callout banner for fallback, bypass notes, and pending reconfigure.
 */
@Composable
internal fun ShyntaxNoticeBanner(
    message: String,
    isWarning: Boolean,
    modifier: Modifier = Modifier,
    title: String? = null
) {
    val accent = if (isWarning) ShyntaxWarning else ShyntaxIce
    val fill = accent.copy(alpha = if (isWarning) 0.14f else 0.10f)
    Surface(
        color = fill,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, accent.copy(alpha = 0.45f)),
        modifier = modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(
                imageVector = if (isWarning) Icons.Default.Warning else Icons.Default.Info,
                contentDescription = null,
                tint = accent,
                modifier = Modifier
                    .padding(top = 1.dp)
                    .size(18.dp)
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                if (!title.isNullOrBlank()) {
                    Text(
                        text = title,
                        color = accent,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
                Text(
                    text = message,
                    color = ShyntaxText,
                    fontSize = 12.sp
                )
            }
        }
    }
}

/**
 * Black Ice Blue ambient screen backdrop: deep midnight-ice gradient in Dark mode,
 * crisp frosted light surface in Light mode so Terang luminance invariants remain intact.
 */
internal fun shyntaxScreenBackdropBrush(): Brush {
    return if (ShyntaxThemeState.palette.isDark) {
        Brush.verticalGradient(
            colorStops = arrayOf(
                0.0f to Color(0xFF071628),
                0.28f to Color(0xFF040C18),
                0.70f to Color(0xFF020710),
                1.0f to Color(0xFF010409)
            )
        )
    } else {
        Brush.verticalGradient(listOf(ShyntaxBackgroundTop, ShyntaxBackground, ShyntaxBackground))
    }
}

internal fun shyntaxGlassCardBrush(highlighted: Boolean = false): Brush {
    return if (ShyntaxThemeState.palette.isDark) {
        if (highlighted) {
            Brush.linearGradient(
                listOf(
                    Color(0xFF163759).copy(alpha = 0.92f),
                    Color(0xFF0B1F38).copy(alpha = 0.95f),
                    Color(0xFF102A46).copy(alpha = 0.92f)
                )
            )
        } else {
            Brush.verticalGradient(
                listOf(
                    Color(0xFF0E1D31).copy(alpha = 0.88f),
                    Color(0xFF08111F).copy(alpha = 0.94f)
                )
            )
        }
    } else {
        if (highlighted) {
            Brush.verticalGradient(listOf(ShyntaxSelectedFill, ShyntaxPanel))
        } else {
            Brush.verticalGradient(listOf(ShyntaxPanel, ShyntaxPanel))
        }
    }
}

internal fun shyntaxGlassBorderBrush(highlighted: Boolean = false): Brush {
    val accent = ShyntaxIce
    return if (ShyntaxThemeState.palette.isDark) {
        if (highlighted) {
            Brush.linearGradient(
                listOf(
                    accent.copy(alpha = 0.85f),
                    accent.copy(alpha = 0.35f),
                    accent.copy(alpha = 0.65f)
                )
            )
        } else {
            Brush.verticalGradient(
                listOf(
                    accent.copy(alpha = 0.28f),
                    Color(0xFF28486A).copy(alpha = 0.22f),
                    accent.copy(alpha = 0.10f)
                )
            )
        }
    } else {
        if (highlighted) {
            Brush.linearGradient(listOf(accent.copy(alpha = 0.75f), accent.copy(alpha = 0.45f)))
        } else {
            Brush.verticalGradient(listOf(ShyntaxBorder, ShyntaxBorder))
        }
    }
}

internal fun shyntaxIceGlowBrush(): Brush {
    return if (ShyntaxThemeState.palette.isDark) {
        Brush.linearGradient(
            listOf(
                Color(0xFFA8ECFF),
                Color(0xFF62D9FF),
                Color(0xFF39A3DE)
            )
        )
    } else {
        Brush.linearGradient(listOf(ShyntaxIce, ShyntaxIce))
    }
}

internal fun shyntaxIceCircleBrush(): Brush {
    return if (ShyntaxThemeState.palette.isDark) {
        Brush.radialGradient(
            listOf(
                Color(0xFFC2F3FF),
                Color(0xFF6CD9FF),
                Color(0xFF3A9CD8)
            )
        )
    } else {
        Brush.radialGradient(listOf(ShyntaxIce, ShyntaxIce))
    }
}

/**
 * Geometric SHYNTAX "S" emblem drawn cleanly on Canvas so it scales crisply at any DPI.
 */
@Composable
internal fun ShyntaxBrandMark(
    size: Dp = 36.dp,
    modifier: Modifier = Modifier
) {
    val isDark = ShyntaxThemeState.palette.isDark
    val ice = ShyntaxIce
    Box(
        modifier = modifier
            .size(size)
            .clip(RoundedCornerShape(size * 0.28f))
            .background(
                if (isDark) Brush.radialGradient(listOf(Color(0xFF17446B), Color(0xFF091627)))
                else Brush.linearGradient(listOf(ShyntaxSelectedFill, ShyntaxPanelRaised))
            )
            .border(1.dp, shyntaxGlassBorderBrush(highlighted = true), RoundedCornerShape(size * 0.28f)),
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.size(size * 0.66f)) {
            val w = this.size.width
            val h = this.size.height
            val sPath = Path().apply {
                moveTo(w * 0.80f, h * 0.16f)
                lineTo(w * 0.34f, h * 0.16f)
                lineTo(w * 0.18f, h * 0.42f)
                lineTo(w * 0.66f, h * 0.48f)
                lineTo(w * 0.82f, h * 0.62f)
                lineTo(w * 0.66f, h * 0.84f)
                lineTo(w * 0.20f, h * 0.84f)
            }
            if (isDark) {
                drawPath(
                    path = sPath,
                    color = ice.copy(alpha = 0.35f),
                    style = Stroke(width = w * 0.26f, cap = StrokeCap.Round, join = StrokeJoin.Miter)
                )
            }
            drawPath(
                path = sPath,
                brush = Brush.linearGradient(
                    listOf(
                        if (isDark) Color(0xFFE6FAFF) else ice,
                        ice,
                        if (isDark) Color(0xFF43AEE6) else ice
                    )
                ),
                style = Stroke(width = w * 0.15f, cap = StrokeCap.Round, join = StrokeJoin.Round)
            )
        }
    }
}

/**
 * Compact static 4-bar ice-blue equalizer glyph indicating the currently playing track.
 */
@Composable
internal fun ShyntaxMiniEqBars(
    modifier: Modifier = Modifier,
    color: Color = ShyntaxIce
) {
    Canvas(modifier = modifier.size(width = 18.dp, height = 16.dp)) {
        val heights = floatArrayOf(0.45f, 0.92f, 0.65f, 1.0f)
        val gap = 2.dp.toPx()
        val barW = ((size.width - gap * (heights.size - 1)) / heights.size).coerceAtLeast(2f)
        heights.forEachIndexed { idx, frac ->
            val bh = size.height * frac
            val x = idx * (barW + gap)
            drawRoundRect(
                color = color,
                topLeft = Offset(x, size.height - bh),
                size = Size(barW, bh),
                cornerRadius = CornerRadius(barW / 2f, barW / 2f)
            )
        }
    }
}

