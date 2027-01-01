package com.shyntax.audio

import android.content.Context
import android.media.audiofx.BassBoost
import android.media.audiofx.DynamicsProcessing
import android.media.audiofx.Equalizer
import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * Runtime status snapshot for Global Output Mix (Session 0) Equalizer
 * targeting external streaming players such as Spotify and YouTube Music.
 */
data class GlobalEqStatus(
    val enabled: Boolean = false,
    val activeBackend: String = "Nonaktif",
    val pausedForShyntax: Boolean = false,
    val errorDetail: String? = null
)

/**
 * Global Output Mix Equalizer (audio session `0`) for Spotify, YouTube Music,
 * TIDAL, and other streaming apps.
 *
 * Uses Android 9+ `DynamicsProcessing` (matching Shyntax's 10-band EQ + preamp + limiter)
 * with automatic fallback to legacy `Equalizer` + `BassBoost` on session 0.
 * Automatically suspends session-0 processing while Shyntax itself is playing through
 * its internal Rust DSP pipeline so effects are never double-applied.
 */
object GlobalEqController {
    const val PREFS = "shyntax_global_eq"
    private const val KEY_ENABLED = "global_eq_enabled"
    private val TEN_BAND_CUTOFFS_HZ = floatArrayOf(
        45f, 90f, 180f, 350f, 700f, 1400f, 2800f, 5600f, 11200f, 20000f
    )

    private var dynamicsProcessing: DynamicsProcessing? = null
    private var legacyEq: Equalizer? = null
    private var legacyBass: BassBoost? = null

    var status by mutableStateOf(GlobalEqStatus())
        private set

    fun isEnabled(context: Context): Boolean =
        (context.applicationContext ?: context)
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLED, false)

    fun setEnabled(
        context: Context,
        enabled: Boolean,
        settings: AudioEffectSettings,
        limiterEnabled: Boolean,
        shyntaxIsPlaying: Boolean
    ): GlobalEqStatus {
        (context.applicationContext ?: context)
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ENABLED, enabled)
            .apply()
        return sync(context, settings, limiterEnabled, shyntaxIsPlaying)
    }

    /**
     * Synchronizes session-0 global effects with the active Shyntax EQ/DSP settings.
     * Safe to call repeatedly from UI or playback state transitions; never throws.
     */
    @Synchronized
    fun sync(
        context: Context,
        settings: AudioEffectSettings,
        limiterEnabled: Boolean,
        shyntaxIsPlaying: Boolean
    ): GlobalEqStatus {
        val enabled = isEnabled(context)
        if (!enabled) {
            releaseInternal()
            val next = GlobalEqStatus(enabled = false, activeBackend = "Nonaktif")
            status = next
            return next
        }

        val safe = settings.normalized()
        // Never double-process audio while Shyntax's own Rust DSP is actively outputting audio.
        if (shyntaxIsPlaying) {
            runCatching { dynamicsProcessing?.enabled = false }
            runCatching { legacyEq?.enabled = false }
            runCatching { legacyBass?.enabled = false }
            val next = GlobalEqStatus(
                enabled = true,
                activeBackend = "Siaga (dijeda saat Shyntax memutar)",
                pausedForShyntax = true
            )
            status = next
            return next
        }

        // Convert 31-band (or 10-band) curve into 10 canonical band gains cleanly.
        val gains10 = FloatArray(10) { i ->
            val srcIdx = (i * 30 / 9).coerceIn(0, 30)
            if (safe.eqEnabled) safe.eqLevels.getOrElse(srcIdx) { 0f }.coerceIn(-12f, 12f) else 0f
        }
        // Subtle bass/treble tilt mapped cleanly onto low/high bands when DSP tone is used.
        if (safe.bass > 0) {
            val bassDb = (safe.bass.coerceIn(0, 100) / 100f) * 6f
            gains10[0] = (gains10[0] + bassDb).coerceIn(-12f, 12f)
            gains10[1] = (gains10[1] + bassDb * 0.6f).coerceIn(-12f, 12f)
        }
        if (safe.treble != 0) {
            val trebDb = safe.treble.coerceIn(-12, 12) * 0.65f
            gains10[8] = (gains10[8] + trebDb * 0.6f).coerceIn(-12f, 12f)
            gains10[9] = (gains10[9] + trebDb).coerceIn(-12f, 12f)
        }

        // 1. Preferred path: Android 9+ DynamicsProcessing on session 0 (10-band EQ + Preamp + Limiter)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val dpResult = runCatching {
                val dp = dynamicsProcessing ?: createDynamicsProcessing().also { dynamicsProcessing = it }
                dp.setInputGainAllChannelsTo(safe.eqPreamp.coerceIn(-12f, 12f))
                val eq = DynamicsProcessing.Eq(true, true, 10)
                for (i in 0 until 10) {
                    val band = DynamicsProcessing.EqBand(true, TEN_BAND_CUTOFFS_HZ[i], gains10[i])
                    eq.setBand(i, band)
                }
                dp.setPostEqAllChannelsTo(eq)
                val lim = DynamicsProcessing.Limiter(
                    true,
                    limiterEnabled,
                    0,
                    1.0f,
                    50.0f,
                    10.0f,
                    -1.0f,
                    0.0f
                )
                dp.setLimiterAllChannelsTo(lim)
                dp.enabled = true
                GlobalEqStatus(
                    enabled = true,
                    activeBackend = "Aktif • DynamicsProcessing 10-Band (Sesi 0)",
                    pausedForShyntax = false
                )
            }
            if (dpResult.isSuccess) {
                val next = dpResult.getOrThrow()
                status = next
                return next
            }
            runCatching { dynamicsProcessing?.release() }
            dynamicsProcessing = null
        }

        // 2. Fallback path: Legacy Android Equalizer + BassBoost on session 0
        val legacyResult = runCatching {
            val eq = legacyEq ?: Equalizer(0, 0).also { legacyEq = it }
            val numBands = eq.numberOfBands.toInt().coerceAtLeast(1)
            val range = eq.bandLevelRange
            val minMb = range.getOrElse(0) { (-1200).toShort() }.toInt()
            val maxMb = range.getOrElse(1) { 1200.toShort() }.toInt()
            for (b in 0 until numBands) {
                val mappedIdx = ((b * 9) / (numBands - 1).coerceAtLeast(1)).coerceIn(0, 9)
                val targetMb = (gains10[mappedIdx] * 100f).toInt().coerceIn(minMb, maxMb)
                eq.setBandLevel(b.toShort(), targetMb.toShort())
            }
            eq.enabled = true

            runCatching {
                val bass = legacyBass ?: BassBoost(0, 0).also { legacyBass = it }
                if (bass.strengthSupported) {
                    bass.setStrength((safe.bass.coerceIn(0, 100) * 10).toShort())
                    bass.enabled = safe.bass > 0
                }
            }
            GlobalEqStatus(
                enabled = true,
                activeBackend = "Aktif • Equalizer Global ${numBands}-Band (Sesi 0)",
                pausedForShyntax = false
            )
        }
        val next = legacyResult.getOrElse { err ->
            releaseInternal()
            GlobalEqStatus(
                enabled = true,
                activeBackend = "Dibatasi kebijakan audio OEM",
                errorDetail = err.message ?: err.javaClass.simpleName
            )
        }
        status = next
        return next
    }

    @Synchronized
    fun release() {
        releaseInternal()
        status = GlobalEqStatus(enabled = false, activeBackend = "Nonaktif")
    }

    private fun releaseInternal() {
        runCatching {
            dynamicsProcessing?.enabled = false
            dynamicsProcessing?.release()
        }
        dynamicsProcessing = null
        runCatching {
            legacyEq?.enabled = false
            legacyEq?.release()
        }
        legacyEq = null
        runCatching {
            legacyBass?.enabled = false
            legacyBass?.release()
        }
        legacyBass = null
    }

    private fun createDynamicsProcessing(): DynamicsProcessing {
        val cfg = DynamicsProcessing.Config.Builder(
            DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
            2,
            false, 0,
            false, 0,
            true, 10,
            true
        ).build()
        return DynamicsProcessing(0, 0, cfg)
    }
}
