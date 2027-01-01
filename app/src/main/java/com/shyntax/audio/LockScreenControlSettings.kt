package com.shyntax.audio

import android.content.Context
import android.view.KeyEvent

/**
 * Lock-screen appearance and hardware volume-key track control settings.
 */
data class LockScreenControlSettings(
    val showArtworkOnLockScreen: Boolean = true,
    val showOverLockScreen: Boolean = false,
    val volumeLongPressSkip: Boolean = false,
    val keepScreenOnNowPlaying: Boolean = false
)

object LockScreenControlStore {
    const val PREFS = "shyntax_lockscreen_controls"
    private const val KEY_ARTWORK = "show_artwork"
    private const val KEY_OVER_LOCK = "show_over_lock"
    private const val KEY_VOL_SKIP = "volume_long_press_skip"
    private const val KEY_KEEP_SCREEN_ON = "keep_screen_on"

    fun load(context: Context): LockScreenControlSettings {
        val p = (context.applicationContext ?: context).getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return LockScreenControlSettings(
            showArtworkOnLockScreen = p.getBoolean(KEY_ARTWORK, true),
            showOverLockScreen = p.getBoolean(KEY_OVER_LOCK, false),
            volumeLongPressSkip = p.getBoolean(KEY_VOL_SKIP, false),
            keepScreenOnNowPlaying = p.getBoolean(KEY_KEEP_SCREEN_ON, false)
        )
    }

    fun save(context: Context, settings: LockScreenControlSettings) {
        (context.applicationContext ?: context).getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_ARTWORK, settings.showArtworkOnLockScreen)
            .putBoolean(KEY_OVER_LOCK, settings.showOverLockScreen)
            .putBoolean(KEY_VOL_SKIP, settings.volumeLongPressSkip)
            .putBoolean(KEY_KEEP_SCREEN_ON, settings.keepScreenOnNowPlaying)
            .apply()
    }
}

enum class VolumeKeySkipAction { NONE, NEXT, PREVIOUS }

/**
 * Pure-JVM hardware volume-key long-press detector:
 * - Press & release < 400 ms -> passes through cleanly to normal Android volume control.
 * - Hold >= 400 ms -> consumes the key press and emits [VolumeKeySkipAction.NEXT] (Vol+)
 *   or [VolumeKeySkipAction.PREVIOUS] (Vol-) exactly once per hold.
 */
class VolumeLongPressTracker(
    private val longPressThresholdMs: Long = 400L,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    private var activeKeyCode: Int = -1
    private var downTimeMs: Long = 0L
    private var triggered: Boolean = false

    fun onKeyDown(keyCode: Int, repeatCount: Int): VolumeKeySkipAction {
        if (keyCode != KeyEvent.KEYCODE_VOLUME_UP && keyCode != KeyEvent.KEYCODE_VOLUME_DOWN) {
            return VolumeKeySkipAction.NONE
        }
        val now = clockMs()
        if (repeatCount == 0 || activeKeyCode != keyCode) {
            activeKeyCode = keyCode
            downTimeMs = now
            triggered = false
            return VolumeKeySkipAction.NONE
        }
        if (!triggered && (now - downTimeMs) >= longPressThresholdMs) {
            triggered = true
            return if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
                VolumeKeySkipAction.NEXT
            } else {
                VolumeKeySkipAction.PREVIOUS
            }
        }
        return VolumeKeySkipAction.NONE
    }

    /**
     * Returns `true` if the preceding hold already triggered a skip (caller should consume ACTION_UP),
     * or `false` if this was a short press (caller should let Android adjust volume normally).
     */
    fun onKeyUp(keyCode: Int): Boolean {
        if (keyCode != activeKeyCode) return false
        val wasTriggered = triggered
        activeKeyCode = -1
        downTimeMs = 0L
        triggered = false
        return wasTriggered
    }

    fun isHoldingHandledKey(keyCode: Int): Boolean = activeKeyCode == keyCode && triggered

    fun reset() {
        activeKeyCode = -1
        downTimeMs = 0L
        triggered = false
    }
}
