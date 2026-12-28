package com.shyntax.audio

import android.content.Context

/**
 * Canonical Android audio output route buckets for per-device EQ/DSP auto-profiling.
 */
enum class AudioRouteBucket(
    val storageKey: String,
    val label: String
) {
    SPEAKER("speaker", "Speaker"),
    WIRED("wired", "Headphone Kabel"),
    BLUETOOTH("bluetooth", "Bluetooth"),
    USB_DAC("usb_dac", "USB DAC");

    companion object {
        fun fromDeviceType(deviceType: Int?): AudioRouteBucket {
            val t = deviceType ?: return SPEAKER
            return when {
                AudioDeviceTypes.isUsb(t) -> USB_DAC
                AudioDeviceTypes.isBluetoothAny(t) -> BLUETOOTH
                t == AudioDeviceTypes.TYPE_WIRED_HEADPHONES ||
                    t == AudioDeviceTypes.TYPE_WIRED_HEADSET ||
                    t == AudioDeviceTypes.TYPE_LINE_ANALOG ||
                    t == AudioDeviceTypes.TYPE_AUX_LINE ||
                    t == AudioDeviceTypes.TYPE_DOCK_ANALOG -> WIRED
                else -> SPEAKER
            }
        }

        fun fromRoute(route: AudioRouteResolution): AudioRouteBucket =
            fromDeviceType(route.device?.type)
    }
}

data class SavedDeviceProfile(
    val bucket: AudioRouteBucket,
    val settings: AudioEffectSettings,
    val limiterEnabled: Boolean
)

/**
 * Persists per-output-device EQ & DSP profiles (using `shyntax-eq-v2` JSON) and
 * the auto-switch toggle in `shyntax_device_profiles`.
 */
object DeviceAudioProfileStore {
    const val PREFS = "shyntax_device_profiles"
    private const val KEY_AUTO_SWITCH = "auto_switch_enabled"
    private const val PROFILE_PREFIX = "profile_"

    fun isAutoSwitchEnabled(context: Context): Boolean {
        return (context.applicationContext ?: context)
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_AUTO_SWITCH, false)
    }

    fun setAutoSwitchEnabled(context: Context, enabled: Boolean) {
        (context.applicationContext ?: context)
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_AUTO_SWITCH, enabled)
            .apply()
    }

    fun saveProfile(
        context: Context,
        bucket: AudioRouteBucket,
        settings: AudioEffectSettings,
        limiterEnabled: Boolean
    ) {
        val json = EqProfileCodec.exportProfileJson(
            name = "Profil ${bucket.label}",
            settings = settings,
            limiterEnabled = limiterEnabled
        )
        (context.applicationContext ?: context)
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(PROFILE_PREFIX + bucket.storageKey, json)
            .apply()
    }

    fun loadProfile(context: Context, bucket: AudioRouteBucket): SavedDeviceProfile? {
        val raw = (context.applicationContext ?: context)
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(PROFILE_PREFIX + bucket.storageKey, null)
            ?.takeIf { it.isNotBlank() }
            ?: return null
        val parsed = EqProfileCodec.importProfileText(raw, AudioEffectSettings()) ?: return null
        return SavedDeviceProfile(
            bucket = bucket,
            settings = parsed.settings,
            limiterEnabled = parsed.limiterEnabled ?: false
        )
    }

    fun deleteProfile(context: Context, bucket: AudioRouteBucket) {
        (context.applicationContext ?: context)
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .remove(PROFILE_PREFIX + bucket.storageKey)
            .apply()
    }

    fun savedBuckets(context: Context): Set<AudioRouteBucket> {
        val prefs = (context.applicationContext ?: context)
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return AudioRouteBucket.entries.filterTo(LinkedHashSet()) { bucket ->
            !prefs.getString(PROFILE_PREFIX + bucket.storageKey, null).isNullOrBlank()
        }
    }
}
