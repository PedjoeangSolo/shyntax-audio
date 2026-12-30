package com.shyntax.audio

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.util.concurrent.atomic.AtomicReference

/**
 * SharedPreferences persistence for pure-Kotlin Pro DSP settings
 * (10-band Parametric Pro PEQ + IEM 100-step fine attenuation).
 */
object KotlinProDspStore {
    const val PREFS = "shyntax_kotlin_pro_dsp"
    private const val KEY_PAYLOAD = "payload_v1"

    fun load(context: Context): KotlinProDspSettings {
        val prefs = (context.applicationContext ?: context)
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val raw = runCatching { prefs.getString(KEY_PAYLOAD, null) }.getOrNull()
        return KotlinProDspSettings.deserialize(raw) ?: KotlinProDspSettings()
    }

    fun save(context: Context, settings: KotlinProDspSettings) {
        val safe = settings.normalized()
        (context.applicationContext ?: context)
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_PAYLOAD, safe.serialize())
            .apply()
    }
}

/**
 * Lock-free versioned mailbox + Compose state holder for [KotlinProDspSettings].
 * Read directly from the Media3 audio thread with zero locks and zero allocations.
 */
object KotlinProDspController {
    data class VersionedSettings(val version: Long, val settings: KotlinProDspSettings)

    private val ref = AtomicReference(VersionedSettings(1L, KotlinProDspSettings()))

    var state by mutableStateOf(KotlinProDspSettings())
        private set

    fun current(): VersionedSettings = ref.get()

    fun initialize(context: Context) {
        val loaded = KotlinProDspStore.load(context.applicationContext ?: context)
        publish(loaded)
    }

    fun update(context: Context, next: KotlinProDspSettings) {
        val safe = next.normalized()
        KotlinProDspStore.save(context.applicationContext ?: context, safe)
        publish(safe)
    }

    internal fun setForTesting(next: KotlinProDspSettings) {
        publish(next.normalized())
    }

    private fun publish(safe: KotlinProDspSettings) {
        while (true) {
            val prev = ref.get()
            val updated = VersionedSettings(prev.version + 1L, safe)
            if (ref.compareAndSet(prev, updated)) break
        }
        val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull()
        if (mainLooper == null || Looper.myLooper() == mainLooper) {
            if (state != safe) state = safe
        } else {
            Handler(mainLooper).post {
                val latest = ref.get().settings
                if (state != latest) state = latest
            }
        }
    }
}
