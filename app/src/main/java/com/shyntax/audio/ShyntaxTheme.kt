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
 * Theme for the whole app: Gelap (the ice blue identity, still the default),
 * Terang, and Auto (follows the phone).
 *
 * Until now there was no theme switch at all. `setContent` built a
 * `darkColorScheme` by hand and every screen painted itself from dark
 * constants, so the phone's light/dark setting changed nothing and there was
 * no stored preference to migrate from. The palette below is what those
 * constants became, and the Material3 [ColorScheme] is built from the same
 * palette, so chips, switches, sliders, menus, buttons and dialogs follow
 * the theme without carrying colours of their own.
 */
internal enum class ShyntaxThemeMode(val storedValue: String) {
    DARK("dark"),
    LIGHT("light"),
    AUTO("auto");

    /** [systemInDarkTheme] only matters for [AUTO]. */
    fun resolvesToDark(systemInDarkTheme: Boolean): Boolean = when (this) {
        DARK -> true
        LIGHT -> false
        AUTO -> systemInDarkTheme
    }
}

/**
 * One complete set of colour tokens. Screens read the `Shyntax*` tokens in
 * [ShyntaxUiComponents] rather than a palette directly; this type exists so
 * the two palettes can't drift apart by missing a token.
 */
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
    /** Veil over blurred artwork, so text stays readable on any cover. */
    val artworkScrim: Color
)

/** The original look, value for value. Gelap must not shift under King's feet. */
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

/**
 * Terang. The ice blue has to go deeper here: 0x62D9FF on white is about
 * 1.6:1, which is decoration, not text. Every text token below clears
 * 4.5:1 against background, panel, panelRaised, selectedFill and bottomBar,
 * and `ShyntaxThemeTest` checks those pairs so a future tweak can't quietly
 * make the labels unreadable again.
 */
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
    // Light veil instead of a dark one: dark text over a blurred cover needs
    // the cover washed out, not dimmed.
    artworkScrim = Color(0xD9E9EFF4)
)

/**
 * The palette the tokens currently resolve to.
 *
 * This is snapshot state rather than a CompositionLocal on purpose. Colours
 * get read from places a CompositionLocal can't reach without rewriting them:
 * the EQ and meter canvases read them inside draw lambdas, and plain helper
 * functions such as the metadata dialog's source tint aren't composable at
 * all. Reading snapshot state during composition still subscribes the caller,
 * so screens recompose when the palette flips, and dialogs in their own
 * windows pick it up for free. The trade-off is that there's one theme for
 * the process, which is true of this app anyway.
 */
internal object ShyntaxThemeState {
    var palette: ShyntaxPalette by mutableStateOf(ShyntaxDarkPalette)
        private set

    fun apply(palette: ShyntaxPalette) {
        this.palette = palette
    }
}

/**
 * Reads and writes the stored theme choice.
 *
 * Nothing stored means Gelap, which is what the app has always shown, so an
 * existing install doesn't change appearance behind King's back. A stored
 * value we don't recognise isn't overwritten either — the app falls back to
 * Gelap for display and leaves the value alone until King picks something in
 * Pengaturan.
 */
internal object ShyntaxThemeSettings {
    const val PREFS = "shyntax_appearance"
    const val KEY_THEME_MODE = "theme_mode"

    /**
     * Keys an older build or a hand-edited backup might carry. No version in
     * this repo ever wrote them; they're read so a boolean dark/light choice,
     * wherever it came from, lands on the equivalent mode instead of being
     * thrown away.
     */
    private val legacyDarkBooleanKeys = listOf("dark_mode", "dark_theme", "is_dark")
    private val legacyThemeStringKeys = listOf("theme", "appearance")

    /**
     * Pure resolution of whatever was stored, kept separate from
     * SharedPreferences so the migration rules can be tested directly.
     *
     * [stored] is the current key's value, [legacyDarkBoolean] a boolean
     * dark/light choice, [legacyThemeString] a loose string such as "Terang".
     */
    fun resolveStoredMode(
        stored: String?,
        legacyDarkBoolean: Boolean?,
        legacyThemeString: String?
    ): ShyntaxThemeMode {
        parseMode(stored)?.let { return it }
        // A current key that holds something unrecognisable doesn't get to
        // resurrect an older key underneath it; the newest choice, even a
        // broken one, is still the newest.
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

/**
 * Applies [mode] to everything underneath, and keeps the app out from under
 * the system bars.
 *
 * Auto reads [isSystemInDarkTheme]. The manifest declares no
 * `configChanges`, so Android doesn't swallow `uiMode`: flipping the phone's
 * theme recreates the activity and this reads the new configuration straight
 * away. Playback lives in the service, so the music carries on; the screen
 * King was on isn't restored, because that navigation state is plain
 * `remember`.
 *
 * Insets belong here rather than on each screen. `targetSdk = 35` makes
 * edge-to-edge mandatory on Android 15 and up, and nothing in the app handled
 * insets, which is why "SHYNTAX AUDIO", the back arrow and the settings gear
 * sat underneath the clock on every screen. The background still paints edge
 * to edge; only the content gets padded clear of the status bar, the cutout
 * and the keyboard.
 *
 * The navigation bar is deliberately left alone. Material3's
 * `NavigationBar` already consumes that inset, so its container reaches the
 * screen edge while its items stay clear of the gesture pill. Padding it here
 * as well would leave a strip of root background under the bar. The keyboard
 * is a different matter: edge-to-edge stops the window resizing for it, so
 * without the IME inset the keyboard would simply cover the playlist name
 * field.
 */
@Composable
internal fun ShyntaxTheme(
    mode: ShyntaxThemeMode,
    content: @Composable (isDark: Boolean) -> Unit
) {
    val isDark = mode.resolvesToDark(isSystemInDarkTheme())
    val palette = if (isDark) ShyntaxDarkPalette else ShyntaxLightPalette
    // Set before the content composes, so the first frame is already the
    // right theme instead of a dark frame that corrects itself. Writing the
    // same palette again is a no-op, so this can't loop.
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
