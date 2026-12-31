package com.shyntax.audio

import android.content.Context
import kotlin.math.pow

/** Pengaturan fitur pemutaran & visualisasi. */
data class ShyntaxFeatureSettings(
    val crossfadeSeconds: Int = 0,
    val replayGainEnabled: Boolean = false,
    val controlTransparency: Float = 0.48f,
    val presetDurationSeconds: Int = 0,
    val backgroundBlurDp: Int = 42,
    val backgroundIntensity: Float = 0.36f,
    val backgroundSaturation: Float = 1f,
    val headsetPause: Boolean = true,
    val headsetResume: Boolean = false,
    val crashEmailEnabled: Boolean = false,
    val gaplessPlayback: Boolean = true
) {
    fun sanitized() = copy(
        crossfadeSeconds = crossfadeSeconds.coerceIn(0, 12),
        controlTransparency = controlTransparency.coerceIn(0f, 0.9f),
        presetDurationSeconds = presetDurationSeconds.coerceIn(0, 600),
        backgroundBlurDp = backgroundBlurDp.coerceIn(0, 80),
        backgroundIntensity = backgroundIntensity.coerceIn(0f, 1f),
        backgroundSaturation = backgroundSaturation.coerceIn(0f, 2f)
    )
}

object ShyntaxFeatureSettingsStore {
    const val PREFS = "shyntax_feature_settings"

    fun load(context: Context): ShyntaxFeatureSettings {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return ShyntaxFeatureSettings(
            crossfadeSeconds = p.getInt("crossfade_seconds", 0),
            replayGainEnabled = p.getBoolean("replay_gain", false),
            controlTransparency = p.getFloat("control_transparency", 0.48f),
            presetDurationSeconds = p.getInt("preset_duration_seconds", 0),
            backgroundBlurDp = p.getInt("background_blur_dp", 42),
            backgroundIntensity = p.getFloat("background_intensity", 0.36f),
            backgroundSaturation = p.getFloat("background_saturation", 1f),
            headsetPause = p.getBoolean("headset_pause", true),
            headsetResume = p.getBoolean("headset_resume", false),
            crashEmailEnabled = p.getBoolean("crash_email", false),
            gaplessPlayback = p.getBoolean("gapless_playback", true)
        ).sanitized()
    }

    fun save(context: Context, settings: ShyntaxFeatureSettings) {
        val s = settings.sanitized()
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putInt("crossfade_seconds", s.crossfadeSeconds)
            .putBoolean("replay_gain", s.replayGainEnabled)
            .putFloat("control_transparency", s.controlTransparency)
            .putInt("preset_duration_seconds", s.presetDurationSeconds)
            .putInt("background_blur_dp", s.backgroundBlurDp)
            .putFloat("background_intensity", s.backgroundIntensity)
            .putFloat("background_saturation", s.backgroundSaturation)
            .putBoolean("headset_pause", s.headsetPause)
            .putBoolean("headset_resume", s.headsetResume)
            .putBoolean("crash_email", s.crashEmailEnabled)
            .putBoolean("gapless_playback", s.gaplessPlayback)
            .apply()
    }
}

/** Logika murni fitur baru, dites di JVM. */
object ShyntaxFeatureLogic {
    /**
     * Volume pudarsilang satu pemutar fallback ketika ekor audio tumpang-tindih
     * Rust belum tersedia (memudar masuk di awal lagu dan memudar keluar di akhir).
     */
    fun crossfadeVolume(positionMs: Long, durationMs: Long, crossfadeSeconds: Int): Float {
        if (crossfadeSeconds <= 0 || durationMs <= 0L) return 1f
        val fadeMs = crossfadeSeconds * 1000L
        val fadeIn = if (positionMs < fadeMs) positionMs.toFloat() / fadeMs else 1f
        val remaining = durationMs - positionMs
        val fadeOut = if (remaining in 0 until fadeMs) remaining.toFloat() / fadeMs else 1f
        return minOf(fadeIn, fadeOut).coerceIn(0f, 1f)
    }

    /** Baca REPLAYGAIN_TRACK_GAIN dari teks tag mentah, mis. "-7.50 dB". */
    fun replayGainDbFromTagText(text: String): Double? {
        val match = Regex(
            """REPLAYGAIN_TRACK_GAIN[^0-9+\-]{0,8}([+-]?\d+(?:\.\d+)?)\s*dB""",
            RegexOption.IGNORE_CASE
        ).find(text) ?: return null
        return match.groupValues[1].toDoubleOrNull()?.coerceIn(-24.0, 12.0)
    }

    /** Gain dB -> pengali volume 0..1 (gain positif dibatasi 1, tidak clip). */
    fun replayGainVolume(gainDb: Double?): Float {
        if (gainDb == null) return 1f
        return 10.0.pow(gainDb.coerceIn(-24.0, 0.0) / 20.0).toFloat().coerceIn(0f, 1f)
    }

    fun presetShouldAdvance(elapsedMs: Long, presetDurationSeconds: Int): Boolean =
        presetDurationSeconds > 0 && elapsedMs >= presetDurationSeconds * 1000L

    /** Ekspor pengaturan fitur ke JSON datar (tanpa dependensi Android). */
    fun exportSettingsJson(s: ShyntaxFeatureSettings): String {
        val v = s.sanitized()
        return "{" +
            "\"crossfadeSeconds\":${v.crossfadeSeconds}," +
            "\"replayGainEnabled\":${v.replayGainEnabled}," +
            "\"controlTransparency\":${v.controlTransparency}," +
            "\"presetDurationSeconds\":${v.presetDurationSeconds}," +
            "\"backgroundBlurDp\":${v.backgroundBlurDp}," +
            "\"backgroundIntensity\":${v.backgroundIntensity}," +
            "\"backgroundSaturation\":${v.backgroundSaturation}," +
            "\"headsetPause\":${v.headsetPause}," +
            "\"headsetResume\":${v.headsetResume}," +
            "\"crashEmailEnabled\":${v.crashEmailEnabled}," +
            "\"gaplessPlayback\":${v.gaplessPlayback}}"
    }

    fun importSettingsJson(json: String): ShyntaxFeatureSettings? {
        fun intField(name: String): Int? =
            Regex(""""$name"\s*:\s*(-?\d+)""").find(json)?.groupValues?.get(1)?.toIntOrNull()
        fun floatField(name: String): Float? =
            Regex(""""$name"\s*:\s*(-?\d+(?:\.\d+)?)""").find(json)?.groupValues?.get(1)?.toFloatOrNull()
        fun boolField(name: String): Boolean? =
            Regex(""""$name"\s*:\s*(true|false)""").find(json)?.groupValues?.get(1)?.toBooleanStrictOrNull()
        val defaults = ShyntaxFeatureSettings()
        val parsed = ShyntaxFeatureSettings(
            crossfadeSeconds = intField("crossfadeSeconds") ?: return null,
            replayGainEnabled = boolField("replayGainEnabled") ?: defaults.replayGainEnabled,
            controlTransparency = floatField("controlTransparency") ?: defaults.controlTransparency,
            presetDurationSeconds = intField("presetDurationSeconds") ?: defaults.presetDurationSeconds,
            backgroundBlurDp = intField("backgroundBlurDp") ?: defaults.backgroundBlurDp,
            backgroundIntensity = floatField("backgroundIntensity") ?: defaults.backgroundIntensity,
            backgroundSaturation = floatField("backgroundSaturation") ?: defaults.backgroundSaturation,
            headsetPause = boolField("headsetPause") ?: defaults.headsetPause,
            headsetResume = boolField("headsetResume") ?: defaults.headsetResume,
            crashEmailEnabled = boolField("crashEmailEnabled") ?: defaults.crashEmailEnabled,
            gaplessPlayback = boolField("gaplessPlayback") ?: defaults.gaplessPlayback
        )
        return parsed.sanitized()
    }
}
