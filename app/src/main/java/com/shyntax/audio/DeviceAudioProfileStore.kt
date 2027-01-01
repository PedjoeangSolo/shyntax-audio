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
    val limiterEnabled: Boolean,
    val modelDisplayName: String? = null
)

data class SavedModelProfileEntry(
    val modelKey: String,
    val displayName: String,
    val bucket: AudioRouteBucket
)

/**
 * Persists per-output-device EQ & DSP profiles (using `shyntax-eq-v2` JSON) — both
 * per route category (`Speaker`, `Headphone Kabel`, `Bluetooth`, `USB DAC`) AND
 * per exact hardware device model name (e.g. "FiiO KA13", "Sony WH-1000XM5") — in
 * `shyntax_device_profiles`.
 */
object DeviceAudioProfileStore {
    const val PREFS = "shyntax_device_profiles"
    private const val KEY_AUTO_SWITCH = "auto_switch_enabled"
    private const val PROFILE_PREFIX = "profile_"
    private const val MODEL_PROFILE_PREFIX = "model_profile_"
    private const val MODEL_META_PREFIX = "model_meta_"
    private const val KEY_MODEL_INDEX = "saved_model_keys"

    fun normalizeModelKey(bucket: AudioRouteBucket, productName: String?): String? {
        val raw = productName?.trim().orEmpty()
        if (raw.length < 2) return null
        val slug = raw.lowercase()
            .replace(Regex("[^a-z0-9]+"), "_")
            .trim('_')
            .take(48)
        if (slug.isBlank()) return null
        return "${bucket.storageKey}__$slug"
    }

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

    fun saveModelProfile(
        context: Context,
        bucket: AudioRouteBucket,
        deviceName: String,
        settings: AudioEffectSettings,
        limiterEnabled: Boolean
    ): String? {
        val modelKey = normalizeModelKey(bucket, deviceName) ?: return null
        val cleanName = deviceName.trim().take(64)
        val json = EqProfileCodec.exportProfileJson(
            name = "Model $cleanName",
            settings = settings,
            limiterEnabled = limiterEnabled
        )
        val prefs = (context.applicationContext ?: context)
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val keys = prefs.getStringSet(KEY_MODEL_INDEX, emptySet()).orEmpty().toMutableSet()
        keys.add(modelKey)
        prefs.edit()
            .putString(MODEL_PROFILE_PREFIX + modelKey, json)
            .putString(MODEL_META_PREFIX + modelKey, "${bucket.storageKey}|$cleanName")
            .putStringSet(KEY_MODEL_INDEX, keys)
            .apply()
        return modelKey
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

    fun loadModelProfile(context: Context, bucket: AudioRouteBucket, deviceName: String?): SavedDeviceProfile? {
        val modelKey = normalizeModelKey(bucket, deviceName) ?: return null
        return loadModelProfileByKey(context, modelKey)
    }

    fun loadModelProfileByKey(context: Context, modelKey: String): SavedDeviceProfile? {
        val prefs = (context.applicationContext ?: context)
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val raw = prefs.getString(MODEL_PROFILE_PREFIX + modelKey, null)
            ?.takeIf { it.isNotBlank() } ?: return null
        val meta = prefs.getString(MODEL_META_PREFIX + modelKey, null).orEmpty()
        val bucketKey = meta.substringBefore('|', "")
        val displayName = meta.substringAfter('|', modelKey).ifBlank { modelKey }
        val bucket = AudioRouteBucket.entries.firstOrNull { it.storageKey == bucketKey } ?: AudioRouteBucket.USB_DAC
        val parsed = EqProfileCodec.importProfileText(raw, AudioEffectSettings()) ?: return null
        return SavedDeviceProfile(
            bucket = bucket,
            settings = parsed.settings,
            limiterEnabled = parsed.limiterEnabled ?: false,
            modelDisplayName = displayName
        )
    }

    /**
     * Resolves the best matching saved profile for an output route:
     * 1. Exact hardware device model profile (e.g. `FiiO KA13` or `Sony WH-1000XM5`).
     * 2. Fallback to the generic route category profile (`USB DAC`, `Bluetooth`, `Wired`, `Speaker`).
     */
    fun loadBestProfile(
        context: Context,
        bucket: AudioRouteBucket,
        deviceName: String?
    ): SavedDeviceProfile? {
        loadModelProfile(context, bucket, deviceName)?.let { return it }
        return loadProfile(context, bucket)
    }

    fun deleteProfile(context: Context, bucket: AudioRouteBucket) {
        (context.applicationContext ?: context)
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .remove(PROFILE_PREFIX + bucket.storageKey)
            .apply()
    }

    fun deleteModelProfile(context: Context, modelKey: String) {
        val prefs = (context.applicationContext ?: context)
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val keys = prefs.getStringSet(KEY_MODEL_INDEX, emptySet()).orEmpty().toMutableSet()
        keys.remove(modelKey)
        prefs.edit()
            .remove(MODEL_PROFILE_PREFIX + modelKey)
            .remove(MODEL_META_PREFIX + modelKey)
            .putStringSet(KEY_MODEL_INDEX, keys)
            .apply()
    }

    fun savedBuckets(context: Context): Set<AudioRouteBucket> {
        val prefs = (context.applicationContext ?: context)
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return AudioRouteBucket.entries.filterTo(LinkedHashSet()) { bucket ->
            !prefs.getString(PROFILE_PREFIX + bucket.storageKey, null).isNullOrBlank()
        }
    }

    fun savedModelProfiles(context: Context): List<SavedModelProfileEntry> {
        val prefs = (context.applicationContext ?: context)
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val keys = prefs.getStringSet(KEY_MODEL_INDEX, emptySet()).orEmpty()
        return keys.mapNotNull { key ->
            val raw = prefs.getString(MODEL_PROFILE_PREFIX + key, null)
            if (raw.isNullOrBlank()) return@mapNotNull null
            val meta = prefs.getString(MODEL_META_PREFIX + key, null).orEmpty()
            val bucketKey = meta.substringBefore('|', "")
            val displayName = meta.substringAfter('|', key).ifBlank { key }
            val bucket = AudioRouteBucket.entries.firstOrNull { it.storageKey == bucketKey } ?: AudioRouteBucket.USB_DAC
            SavedModelProfileEntry(key, displayName, bucket)
        }.sortedBy { it.displayName.lowercase() }
    }
}
