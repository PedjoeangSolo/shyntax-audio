package com.shyntax.audio

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color

/**
 * Theme for the whole app: Gelap (Black Ice Blue identity, default),
 * Terang, and Auto (follows system setting).
 */
internal enum class ShyntaxThemeMode(val storedValue: String) {
    DARK("dark"),
    LIGHT("light"),
    AUTO("auto");

    fun resolvesToDark(systemInDarkTheme: Boolean): Boolean = when (this) {
        DARK -> true
        LIGHT -> false
        AUTO -> systemInDarkTheme
    }
}

internal data class ShyntaxPalette(
    val isDark: Boolean,
    val ice: Color,
    val onIce: Color,
    val background: Color,
    val backgroundTop: Color,
    val panel: Color,
    val panelRaised: Color,
    val selectedFill: Color,
    val border: Color,
    val text: Color,
    val muted: Color,
    val warning: Color,
    val danger: Color,
    val bottomBar: Color,
    val inactiveTrack: Color,
    val meterTrack: Color,
    val playButton: Color,
    val onPlayButton: Color,
    val artworkScrim: Color
)

internal val ShyntaxDarkPalette = ShyntaxPalette(
    isDark = true,
    ice = Color(0xFF62D9FF),
    onIce = Color(0xFF07131E),
    background = Color(0xFF000000),
    backgroundTop = Color(0xFF0B0F14),
    panel = Color(0xFF0A0D11),
    panelRaised = Color(0xFF12181F),
    selectedFill = Color(0xFF123040),
    border = Color(0xFF23303D),
    text = Color(0xFFFFFFFF),
    muted = Color(0xFF93A8BC),
    warning = Color(0xFFFFC168),
    danger = Color(0xFFFF9B9B),
    bottomBar = Color(0xFF05080C),
    inactiveTrack = Color(0xFF3A4652),
    meterTrack = Color(0xFF1A232D),
    playButton = Color(0xFFE5F8FF),
    onPlayButton = Color(0xFF0B141B),
    artworkScrim = Color(0xCC000000)
)

internal val ShyntaxLightPalette = ShyntaxPalette(
    isDark = false,
    ice = Color(0xFF00698F),
    onIce = Color(0xFFFFFFFF),
    background = Color(0xFFE9EFF4),
    backgroundTop = Color(0xFFF6F9FB),
    panel = Color(0xFFFFFFFF),
    panelRaised = Color(0xFFE4ECF2),
    selectedFill = Color(0xFFD3EAF5),
    border = Color(0xFFAFC3D1),
    text = Color(0xFF0B1720),
    muted = Color(0xFF42586A),
    warning = Color(0xFF7A4D00),
    danger = Color(0xFFA61C14),
    bottomBar = Color(0xFFF6F9FB),
    inactiveTrack = Color(0xFFB9CBD8),
    meterTrack = Color(0xFFCBD9E3),
    playButton = Color(0xFF00698F),
    onPlayButton = Color(0xFFFFFFFF),
    artworkScrim = Color(0xD9E9EFF4)
)

internal object ShyntaxThemeState {
    var palette: ShyntaxPalette by mutableStateOf(ShyntaxDarkPalette)
        private set

    fun apply(palette: ShyntaxPalette) {
        this.palette = palette
    }
}

internal object ShyntaxThemeSettings {
    const val PREFS = "shyntax_appearance"
    const val KEY_THEME_MODE = "theme_mode"

    private val legacyDarkBooleanKeys = listOf("dark_mode", "dark_theme", "is_dark")
    private val legacyThemeStringKeys = listOf("theme", "appearance")

    fun resolveStoredMode(
        stored: String?,
        legacyDarkBoolean: Boolean?,
        legacyThemeString: String?
    ): ShyntaxThemeMode {
        parseMode(stored)?.let { return it }
        if (!stored.isNullOrBlank()) return ShyntaxThemeMode.DARK
        legacyDarkBoolean?.let { return if (it) ShyntaxThemeMode.DARK else ShyntaxThemeMode.LIGHT }
        parseMode(legacyThemeString)?.let { return it }
        return ShyntaxThemeMode.DARK
    }

    private fun parseMode(raw: String?): ShyntaxThemeMode? =
        when (raw?.trim()?.lowercase()) {
            "dark", "gelap", "night" -> ShyntaxThemeMode.DARK
            "light", "terang", "day" -> ShyntaxThemeMode.LIGHT
            "auto", "automatic", "otomatis", "sistem", "system" -> ShyntaxThemeMode.AUTO
            else -> null
        }

    fun load(context: Context): ShyntaxThemeMode {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val legacyBoolean = legacyDarkBooleanKeys
            .firstOrNull { prefs.contains(it) }
            ?.let { runCatching { prefs.getBoolean(it, true) }.getOrNull() }
        val legacyString = legacyThemeStringKeys
            .firstOrNull { prefs.contains(it) }
            ?.let { runCatching { prefs.getString(it, null) }.getOrNull() }
        return resolveStoredMode(
            stored = runCatching { prefs.getString(KEY_THEME_MODE, null) }.getOrNull(),
            legacyDarkBoolean = legacyBoolean,
            legacyThemeString = legacyString
        )
    }

    fun save(context: Context, mode: ShyntaxThemeMode) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_THEME_MODE, mode.storedValue)
            .apply()
    }
}

private fun ShyntaxPalette.toColorScheme(): ColorScheme {
    val base = if (isDark) darkColorScheme() else lightColorScheme()
    return base.copy(
        primary = ice,
        onPrimary = onIce,
        primaryContainer = selectedFill,
        onPrimaryContainer = ice,
        secondary = ice,
        onSecondary = onIce,
        secondaryContainer = selectedFill,
        onSecondaryContainer = ice,
        tertiary = ice,
        onTertiary = onIce,
        background = background,
        onBackground = text,
        surface = panel,
        onSurface = text,
        surfaceVariant = panelRaised,
        onSurfaceVariant = muted,
        surfaceTint = panel,
        inverseSurface = text,
        inverseOnSurface = background,
        error = danger,
        onError = onIce,
        outline = border,
        outlineVariant = border,
        scrim = Color.Black.copy(alpha = 0.55f)
    )
}

@Composable
internal fun ShyntaxTheme(
    mode: ShyntaxThemeMode,
    content: @Composable (isDark: Boolean) -> Unit
) {
    val isDark = mode.resolvesToDark(isSystemInDarkTheme())
    val palette = if (isDark) ShyntaxDarkPalette else ShyntaxLightPalette
    ShyntaxThemeState.apply(palette)
    MaterialTheme(colorScheme = palette.toColorScheme()) {
        Box(
            Modifier
                .fillMaxSize()
                .background(palette.background)
        ) {
            Box(
                Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(
                        WindowInsets.safeDrawing
                            .only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)
                            .union(WindowInsets.ime.only(WindowInsetsSides.Bottom))
                    )
            ) {
                content(isDark)
            }
        }
    }
}
