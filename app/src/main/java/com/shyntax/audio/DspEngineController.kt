package com.shyntax.audio

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicReference

/**
 * User-selected DSP execution mode persisted in `shyntax_dsp/dsp_mode`.
 *
 * Default is [LEGACY] until `libshyntax_rust_dsp.so` has been verified on a real
 * arm64 Android device: Java/JNI fallback can catch `UnsatisfiedLinkError`,
 * `LinkageError`, and Rust panics, but cannot catch native OS signals (SIGSEGV/SIGILL).
 * Switching to [NATIVE] or [BYPASS] takes effect live on the next audio buffer without
 * restarting the app or interrupting playback.
 */
enum class DspProcessingMode(
    val storageKey: String,
    val label: String
) {
    LEGACY("legacy", "Legacy"),
    NATIVE("native", "Native (Rust)"),
    BYPASS("bypass", "Bypass");

    companion object {
        val DEFAULT: DspProcessingMode = LEGACY

        fun fromStorageKey(raw: String?): DspProcessingMode {
            if (raw.isNullOrBlank()) return DEFAULT
            return entries.firstOrNull { it.storageKey.equals(raw.trim(), ignoreCase = true) }
                ?: DEFAULT
        }
    }
}

/**
 * User-selected resampler mode stored in `shyntax_output/resampler_mode`.
 *
 * Single source of truth resolving AUD-10: both [AudioOutputSettingsDialog] and
 * [ShyntaxResamplerProcessor] read [DEFAULT] (`"Nonaktif"`) so fresh installs
 * show an unambiguous off/bypass state instead of conflicting `"Otomatis"` vs `"Nonaktif"`.
 * `"Otomatis"` remains a valid selectable option that also keeps the source rate (bypass)
 * until automatic DAC-rate matching is added in a later stage.
 */
enum class ResamplerMode(
    val storageKey: String,
    val label: String
) {
    OFF("Nonaktif", "Nonaktif"),
    AUTO("Otomatis", "Otomatis"),
    MANUAL("Manual", "Manual");

    companion object {
        val DEFAULT: ResamplerMode = OFF

        fun fromStorageKey(raw: String?): ResamplerMode {
            if (raw.isNullOrBlank()) return DEFAULT
            return entries.firstOrNull { it.storageKey.equals(raw.trim(), ignoreCase = true) }
                ?: DEFAULT
        }
    }
}

/**
 * Immutable resampler configuration shared by UI, [DspEngineCoordinator], and
 * [ShyntaxResamplerProcessor].
 */
data class ResamplerSettings(
    val mode: ResamplerMode = ResamplerMode.DEFAULT,
    val targetRate: Int = DEFAULT_TARGET_RATE,
    val quality: RustResamplerQuality = RustResamplerQuality.DEFAULT
) {
    fun normalized(): ResamplerSettings {
        val safeRate = if (targetRate in RustDspBridge.MIN_SAMPLE_RATE..RustDspBridge.MAX_SAMPLE_RATE) {
            targetRate
        } else {
            DEFAULT_TARGET_RATE
        }
        return copy(targetRate = safeRate)
    }

    fun summaryLabel(): String = when (mode) {
        ResamplerMode.OFF -> "Nonaktif"
        ResamplerMode.AUTO -> "Otomatis (ikuti sumber)"
        ResamplerMode.MANUAL -> "Manual • $targetRate Hz • ${quality.label}"
    }

    companion object {
        const val DEFAULT_TARGET_RATE: Int = 48_000
        val SUPPORTED_MANUAL_RATES: List<Int> = listOf(44_100, 48_000, 88_200, 96_000, 176_400, 192_000)
        val DEFAULT: ResamplerSettings = ResamplerSettings()
    }
}

/**
 * Single source of truth for reading/writing resampler preferences in `shyntax_output`.
 * Resolves AUD-10 by eliminating duplicate hardcoded defaults between UI and processor.
 */
object ResamplerSettingsStore {
    const val OUTPUT_PREFS = "shyntax_output"
    const val KEY_RESAMPLER_MODE = "resampler_mode"
    const val KEY_RESAMPLER_RATE = "resampler_rate"
    const val KEY_RESAMPLER_QUALITY = "resampler_quality"

    fun load(context: Context): ResamplerSettings {
        val prefs = (context.applicationContext ?: context)
            .getSharedPreferences(OUTPUT_PREFS, Context.MODE_PRIVATE)
        val mode = ResamplerMode.fromStorageKey(
            prefs.getString(KEY_RESAMPLER_MODE, ResamplerMode.DEFAULT.storageKey)
        )
        val rate = prefs.getInt(KEY_RESAMPLER_RATE, ResamplerSettings.DEFAULT_TARGET_RATE)
        val quality = RustResamplerQuality.fromStorageKey(
            prefs.getString(KEY_RESAMPLER_QUALITY, RustResamplerQuality.DEFAULT.storageKey)
        )
        return ResamplerSettings(mode = mode, targetRate = rate, quality = quality).normalized()
    }

    fun save(context: Context, settings: ResamplerSettings) {
        val safe = settings.normalized()
        (context.applicationContext ?: context)
            .getSharedPreferences(OUTPUT_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_RESAMPLER_MODE, safe.mode.storageKey)
            .putInt(KEY_RESAMPLER_RATE, safe.targetRate)
            .putString(KEY_RESAMPLER_QUALITY, safe.quality.storageKey)
            .apply()
    }
}

/**
 * Actual resampler implementation currently handling the configured Media3 audio stream.
 */
enum class ActiveResamplerEngine(val label: String) {
    NONE("Tidak ada (bypass)"),
    RUST("Rust (Polyphase Sinc)"),
    KOTLIN_LEGACY("Kotlin (Legacy PCM16)"),
    KOTLIN_FALLBACK("Kotlin (Fallback PCM16)"),
    KOTLIN_EMERGENCY("Kotlin (Darurat)")
}

/**
 * Honest runtime status of the front-of-chain resampler, including whether newly
 * chosen mode/rate/quality settings are waiting for the next Media3 reconfigure.
 */
data class ResamplerRuntimeStatus(
    val configured: Boolean = false,
    val activeEngine: ActiveResamplerEngine = ActiveResamplerEngine.NONE,
    val inputSampleRate: Int = 0,
    val outputSampleRate: Int = 0,
    val activeQuality: RustResamplerQuality? = null,
    val activePcmEncoding: Int = DspRuntimeStatus.ENCODING_NONE,
    val activeLatencyInputFrames: Int = 0,
    val configuredDspMode: DspProcessingMode = DspProcessingMode.DEFAULT,
    val configuredSettings: ResamplerSettings = ResamplerSettings.DEFAULT,
    val requestedSettings: ResamplerSettings = ResamplerSettings.DEFAULT,
    val fallbackActive: Boolean = false,
    val pendingReconfigure: Boolean = false,
    val pendingReason: String? = null,
    val statusReason: String = "Resampler nonaktif (laju sampel sumber dipertahankan)"
) {
    val rateTransitionLabel: String
        get() = when {
            !configured || inputSampleRate <= 0 -> "Belum ada aliran PCM aktif"
            activeEngine == ActiveResamplerEngine.NONE || inputSampleRate == outputSampleRate ->
                "$inputSampleRate Hz -> $inputSampleRate Hz (bypass)"
            else -> "$inputSampleRate Hz -> $outputSampleRate Hz"
        }

    val qualityLabel: String
        get() = if (activeEngine == ActiveResamplerEngine.NONE) {
            "—"
        } else {
            activeQuality?.label ?: "—"
        }

    companion object {
        val INITIAL = ResamplerRuntimeStatus()
    }
}

/**
 * Pure evaluator determining whether a mid-track change to DSP mode or resampler
 * settings requires Media3 to reconfigure on the next track/format boundary.
 */
object ResamplerPendingEvaluator {
    private const val ENCODING_PCM_16BIT = 2
    private const val ENCODING_PCM_FLOAT = 4

    data class PendingResult(
        val pending: Boolean,
        val reason: String?
    )

    fun evaluate(
        configured: Boolean,
        activeEngine: ActiveResamplerEngine,
        inputSampleRate: Int,
        outputSampleRate: Int,
        activeQuality: RustResamplerQuality?,
        activePcmEncoding: Int,
        requestedDspMode: DspProcessingMode,
        requestedSettings: ResamplerSettings,
        nativeLibraryAvailable: Boolean
    ): PendingResult {
        if (!configured || inputSampleRate <= 0) {
            return PendingResult(false, null)
        }
        val safeSettings = requestedSettings.normalized()
        val wantsResampling = requestedDspMode != DspProcessingMode.BYPASS &&
            safeSettings.mode == ResamplerMode.MANUAL &&
            safeSettings.targetRate != inputSampleRate &&
            safeSettings.targetRate in RustDspBridge.MIN_SAMPLE_RATE..RustDspBridge.MAX_SAMPLE_RATE

        val expectedEngine = when {
            !wantsResampling -> ActiveResamplerEngine.NONE
            requestedDspMode == DspProcessingMode.LEGACY -> {
                if (activePcmEncoding == ENCODING_PCM_16BIT) {
                    ActiveResamplerEngine.KOTLIN_LEGACY
                } else {
                    ActiveResamplerEngine.NONE
                }
            }
            requestedDspMode == DspProcessingMode.NATIVE -> {
                when {
                    nativeLibraryAvailable &&
                        (activePcmEncoding == ENCODING_PCM_16BIT || activePcmEncoding == ENCODING_PCM_FLOAT) ->
                        ActiveResamplerEngine.RUST
                    !nativeLibraryAvailable && activePcmEncoding == ENCODING_PCM_16BIT ->
                        ActiveResamplerEngine.KOTLIN_FALLBACK
                    else -> ActiveResamplerEngine.NONE
                }
            }
            else -> ActiveResamplerEngine.NONE
        }

        val expectedOutputRate = if (expectedEngine == ActiveResamplerEngine.NONE) {
            inputSampleRate
        } else {
            safeSettings.targetRate
        }
        val expectedQuality = if (expectedEngine == ActiveResamplerEngine.NONE) {
            null
        } else {
            safeSettings.quality
        }

        // Emergency fallback is already locked to the promised rate for this stream;
        // only flag pending if the user's desired rate/mode/quality itself differs.
        val engineDiffers = when {
            activeEngine == ActiveResamplerEngine.KOTLIN_EMERGENCY &&
                expectedEngine == ActiveResamplerEngine.RUST -> false
            else -> activeEngine != expectedEngine
        }

        if (!engineDiffers && outputSampleRate == expectedOutputRate && activeQuality == expectedQuality) {
            return PendingResult(false, null)
        }

        val detail = when {
            expectedEngine == ActiveResamplerEngine.NONE && activeEngine != ActiveResamplerEngine.NONE ->
                "Menonaktifkan resampler (${requestedDspMode.label} / ${safeSettings.summaryLabel()}) berlaku pada track atau konfigurasi audio berikutnya"
            expectedOutputRate != outputSampleRate ->
                "Perubahan target rate ke $expectedOutputRate Hz (${safeSettings.quality.label}) berlaku pada track atau konfigurasi audio berikutnya"
            engineDiffers ->
                "Perpindahan resampler ke ${expectedEngine.label} berlaku pada track atau konfigurasi audio berikutnya"
            else ->
                "Perubahan kualitas resampler ke ${safeSettings.quality.label} berlaku pada track atau konfigurasi audio berikutnya"
        }
        return PendingResult(true, detail)
    }
}

/**
 * Actual execution mode currently running after evaluating native library
 * availability, runtime health, and stream PCM format support.
 */
enum class EffectiveDspMode(val label: String) {
    LEGACY("Legacy (Kotlin/Android)"),
    NATIVE("Native (Rust DSP)"),
    BYPASS("Bypass (lewati EQ/DSP/limiter)")
}

/**
 * Pure structural routing decision describing which audio stages are permitted
 * to process audio.
 *
 * Structural invariants enforced across all branches:
 * - [runRustDsp] and [runLegacyLimiter] are NEVER both `true`.
 * - [runRustDsp] and [attachLegacyEq] are NEVER both `true`.
 * - [runRustDsp] and [attachLegacyDsp] are NEVER both `true`.
 * - When [effectiveMode] == [EffectiveDspMode.BYPASS], all four processing flags are `false`.
 */
data class DspRoutingPolicy(
    val effectiveMode: EffectiveDspMode,
    val runRustDsp: Boolean,
    val runLegacyLimiter: Boolean,
    val attachLegacyEq: Boolean,
    val attachLegacyDsp: Boolean,
    val fallbackActive: Boolean,
    val reason: String
) {
    companion object {
        val LEGACY_DEFAULT = DspRoutingPolicy(
            effectiveMode = EffectiveDspMode.LEGACY,
            runRustDsp = false,
            runLegacyLimiter = true,
            attachLegacyEq = true,
            attachLegacyDsp = true,
            fallbackActive = false,
            reason = "Mode Legacy aktif (jalur Kotlin/Android)"
        )
    }
}

/**
 * Pure, side-effect-free decision engine for mode selection, automatic fallback,
 * and structural prevention of double effects.
 */
object DspRoutingDecision {

    fun resolve(
        requestedMode: DspProcessingMode,
        nativeLibraryStatus: NativeLoadStatus?,
        streamConfigured: Boolean,
        formatSupported: Boolean,
        formatDescription: String,
        sessionNativeFailed: Boolean,
        sessionFailureReason: String?
    ): DspRoutingPolicy {
        return when (requestedMode) {
            DspProcessingMode.BYPASS -> DspRoutingPolicy(
                effectiveMode = EffectiveDspMode.BYPASS,
                runRustDsp = false,
                runLegacyLimiter = false,
                attachLegacyEq = false,
                attachLegacyDsp = false,
                fallbackActive = false,
                reason = "Mode Bypass aktif (EQ/DSP/limiter aplikasi dilewati)"
            )

            DspProcessingMode.LEGACY -> DspRoutingPolicy(
                effectiveMode = EffectiveDspMode.LEGACY,
                runRustDsp = false,
                runLegacyLimiter = true,
                attachLegacyEq = true,
                attachLegacyDsp = true,
                fallbackActive = false,
                reason = "Mode Legacy aktif (jalur Kotlin/Android)"
            )

            DspProcessingMode.NATIVE -> {
                when {
                    nativeLibraryStatus == null -> DspRoutingPolicy(
                        effectiveMode = EffectiveDspMode.LEGACY,
                        runRustDsp = false,
                        runLegacyLimiter = true,
                        attachLegacyEq = true,
                        attachLegacyDsp = true,
                        fallbackActive = true,
                        reason = "Fallback ke Legacy: status library native belum tersedia"
                    )

                    nativeLibraryStatus is NativeLoadStatus.Unavailable -> DspRoutingPolicy(
                        effectiveMode = EffectiveDspMode.LEGACY,
                        runRustDsp = false,
                        runLegacyLimiter = true,
                        attachLegacyEq = true,
                        attachLegacyDsp = true,
                        fallbackActive = true,
                        reason = "Fallback ke Legacy: library native gagal dimuat (${nativeLibraryStatus.reason})"
                    )

                    sessionNativeFailed -> DspRoutingPolicy(
                        effectiveMode = EffectiveDspMode.LEGACY,
                        runRustDsp = false,
                        runLegacyLimiter = true,
                        attachLegacyEq = true,
                        attachLegacyDsp = true,
                        fallbackActive = true,
                        reason = "Fallback ke Legacy: ${sessionFailureReason ?: "kegagalan mesin native pada sesi ini"}"
                    )

                    streamConfigured && !formatSupported -> DspRoutingPolicy(
                        effectiveMode = EffectiveDspMode.LEGACY,
                        runRustDsp = false,
                        runLegacyLimiter = true,
                        attachLegacyEq = true,
                        attachLegacyDsp = true,
                        fallbackActive = true,
                        reason = "Fallback ke Legacy: format $formatDescription tidak didukung jalur native (dilewatkan utuh)"
                    )

                    else -> DspRoutingPolicy(
                        effectiveMode = EffectiveDspMode.NATIVE,
                        runRustDsp = true,
                        runLegacyLimiter = false,
                        attachLegacyEq = false,
                        attachLegacyDsp = false,
                        fallbackActive = false,
                        reason = if (streamConfigured) {
                            "Mode Native (Rust DSP) aktif pada $formatDescription"
                        } else {
                            "Mode Native (Rust DSP) siap (menunggu aliran PCM)"
                        }
                    )
                }
            }
        }
    }
}

/**
 * Immutable, versioned parameter snapshot handed from UI/service threads to the
 * Media3 audio thread through [DspParameterMailbox].
 *
 * Uses [AudioEffectSettings] as the single source of truth so EQ/DSP settings
 * can never drift between legacy Android effects and native Rust DSP.
 */
data class DspParameterSnapshot(
    val version: Long,
    val requestedMode: DspProcessingMode,
    val settings: AudioEffectSettings,
    val limiterEnabled: Boolean,
    val rustParams: RustDspParams
)

/**
 * Lock-free parameter mailbox backed by an [AtomicReference] of immutable
 * [DspParameterSnapshot] instances with strictly contiguous monotonic versions.
 *
 * - Writers (UI / controller threads) publish whole atomic snapshots via CAS.
 * - Single reader (audio thread) calls [current] in O(1) without locking or
 *   allocating, and only sends a JNI snapshot when [DspParameterSnapshot.version]
 *   differs from the last applied version.
 */
class DspParameterMailbox(
    initialMode: DspProcessingMode = DspProcessingMode.DEFAULT,
    initialSettings: AudioEffectSettings = AudioEffectSettings(),
    initialLimiterEnabled: Boolean = false
) {
    private val latest = AtomicReference(
        buildSnapshot(
            version = 1L,
            mode = initialMode,
            settings = initialSettings.normalized(),
            limiterEnabled = initialLimiterEnabled
        )
    )

    fun current(): DspParameterSnapshot = latest.get()

    fun updateSettings(settings: AudioEffectSettings): DspParameterSnapshot {
        val safe = settings.normalized()
        return update { prev, nextVersion ->
            buildSnapshot(nextVersion, prev.requestedMode, safe, prev.limiterEnabled)
        }
    }

    fun updateLimiterEnabled(enabled: Boolean): DspParameterSnapshot {
        return update { prev, nextVersion ->
            buildSnapshot(nextVersion, prev.requestedMode, prev.settings, enabled)
        }
    }

    fun updateMode(mode: DspProcessingMode): DspParameterSnapshot {
        return update { prev, nextVersion ->
            buildSnapshot(nextVersion, mode, prev.settings, prev.limiterEnabled)
        }
    }

    fun updateAll(
        mode: DspProcessingMode,
        settings: AudioEffectSettings,
        limiterEnabled: Boolean
    ): DspParameterSnapshot {
        val safe = settings.normalized()
        return update { _, nextVersion ->
            buildSnapshot(nextVersion, mode, safe, limiterEnabled)
        }
    }

    private inline fun update(
        build: (DspParameterSnapshot, Long) -> DspParameterSnapshot
    ): DspParameterSnapshot {
        while (true) {
            val prev = latest.get()
            val next = build(prev, prev.version + 1L)
            if (latest.compareAndSet(prev, next)) {
                return next
            }
        }
    }

    companion object {
        private fun buildSnapshot(
            version: Long,
            mode: DspProcessingMode,
            settings: AudioEffectSettings,
            limiterEnabled: Boolean
        ): DspParameterSnapshot {
            // When EQ is disabled, preamp must not boost audio (matches AudioEffectsController).
            val effectiveSettings = if (settings.eqEnabled) {
                settings
            } else {
                settings.copy(eqPreamp = 0f)
            }
            val rustParams = RustDspParams.fromAudioEffectSettings(
                settings = effectiveSettings,
                limiterEnabled = limiterEnabled,
                enabled = mode == DspProcessingMode.NATIVE
            )
            return DspParameterSnapshot(
                version = version,
                requestedMode = mode,
                settings = settings,
                limiterEnabled = limiterEnabled,
                rustParams = rustParams
            )
        }
    }
}

/**
 * Honest, UI-readable diagnostic status of the DSP pipeline (no logcat required).
 */
data class DspRuntimeStatus(
    val requestedMode: DspProcessingMode = DspProcessingMode.DEFAULT,
    val effectiveMode: EffectiveDspMode = EffectiveDspMode.LEGACY,
    val nativeLibraryStatus: NativeLoadStatus? = null,
    val streamConfigured: Boolean = false,
    val sampleRate: Int = 0,
    val channelCount: Int = 0,
    val pcmEncoding: Int = ENCODING_NONE,
    val formatSupported: Boolean = false,
    val formatLabel: String = "Belum ada aliran PCM aktif",
    val fallbackActive: Boolean = false,
    val statusReason: String = DspRoutingPolicy.LEGACY_DEFAULT.reason,
    val nativeEngineActive: Boolean = false,
    val legacyEqAllowed: Boolean = true,
    val legacyDspAllowed: Boolean = true,
    val legacyLimiterAllowed: Boolean = true,
    val sessionNativeFailed: Boolean = false,
    val sessionFailureReason: String? = null,
    val resampler: ResamplerRuntimeStatus = ResamplerRuntimeStatus.INITIAL
) {
    val nativeLibraryLabel: String
        get() = when (val lib = nativeLibraryStatus) {
            null -> "Belum diperiksa"
            is NativeLoadStatus.Available -> "Ter-load (Tersedia)"
            is NativeLoadStatus.Unavailable -> "Gagal load: ${lib.reason}"
        }

    val nativeEffectsSummary: String
        get() = when (effectiveMode) {
            EffectiveDspMode.NATIVE ->
                "EQ, Preamp, Bass, Treble, Loudness dinamis, Reverb (RT60 maks 6 dtk), Width, Limiter"
            EffectiveDspMode.BYPASS ->
                "Tidak ada (bypass bit-exact)"
            EffectiveDspMode.LEGACY ->
                if (fallbackActive) "Tidak aktif (fallback ke Legacy)"
                else "Tidak aktif (mode Legacy)"
        }

    val hiResNativeNotice: String?
        get() = if (effectiveMode == EffectiveDspMode.NATIVE) {
            "Saat Native aktif: EQ, Preamp, Bass Boost, Treble, Loudness dinamis, Reverb (RT60 efektif 0,2–6,0 dtk, pra-delay 0–300 ms), dan Stereo Width berjalan di Rust sebelum limiter & analyzer. Efek sesi Android legacy dinonaktifkan agar tidak terjadi efek ganda dan supaya limiter bisa menahan puncak di -1 dBFS saat aktif."
        } else {
            null
        }

    val dspPanelStatusNote: String
        get() = when (effectiveMode) {
            EffectiveDspMode.NATIVE ->
                "Mode Native (Rust) aktif: Bass Boost dinamis (gain menyesuaikan headroom bass agar mid tidak tertekan limiter), Treble, Stereo Width, dan Loudness dinamis diproses oleh mesin Rust sebelum limiter (independen dari efek perangkat)."
            EffectiveDspMode.BYPASS ->
                "Mode Bypass aktif: seluruh efek DSP dilewati secara bit-exact."
            EffectiveDspMode.LEGACY ->
                if (fallbackActive) {
                    "Fallback ke Legacy aktif: efek DSP memakai jalur sesi Android (ketersediaan bergantung pada implementasi perangkat)."
                } else {
                    "Mode Legacy: ketersediaan efek bergantung pada implementasi audio perangkat. Jika efek tidak didukung, aplikasi melewatinya dengan aman."
                }
        }

    val reverbPanelStatusNote: String
        get() = when (effectiveMode) {
            EffectiveDspMode.NATIVE ->
                "Geser knob ke atas atau bawah untuk mengubah nilai. Mode Native (Rust) aktif: reverb diproses di mesin Rust sebelum limiter (RT60 efektif 0,2–6,0 dtk demi stabilitas; pra-delay hingga 300 ms)."
            EffectiveDspMode.BYPASS ->
                "Mode Bypass aktif: reverb dilewati secara bit-exact."
            EffectiveDspMode.LEGACY ->
                "Geser knob ke atas atau bawah untuk mengubah nilai. Mode Legacy: reverb memakai efek ruangan bawaan Android; bila perangkat tidak mendukung parameter lengkap, aplikasi memakai preset ruangan terdekat."
        }

    companion object {
        const val ENCODING_NONE: Int = 0
        val INITIAL = DspRuntimeStatus()

        fun formatPcmDescription(
            sampleRate: Int,
            channelCount: Int,
            encodingLabel: String,
            supported: Boolean? = null
        ): String {
            if (sampleRate <= 0 || channelCount <= 0) {
                return "Belum ada aliran PCM aktif"
            }
            val base = "$sampleRate Hz • $channelCount ch • $encodingLabel"
            return when (supported) {
                true -> "$base (didukung native)"
                false -> "$base (tidak didukung native)"
                null -> base
            }
        }
    }
}

/**
 * Process-wide observable state for the DSP pipeline.
 *
 * Audio-thread writes only touch lock-free [AtomicReference] slots; Compose
 * observable [uiStatus] is updated on the main thread (or synchronously in JVM tests)
 * so the real-time audio thread never acquires Compose snapshot locks.
 */
object DspRuntimeState {
    private val statusRef = AtomicReference(DspRuntimeStatus.INITIAL)

    var uiStatus by mutableStateOf(DspRuntimeStatus.INITIAL)
        private set

    fun currentStatus(): DspRuntimeStatus = statusRef.get()

    internal fun publishFromCoordinator(status: DspRuntimeStatus, updateUiNow: Boolean) {
        statusRef.set(status)
        if (updateUiNow) {
            uiStatus = status
        }
    }

    internal fun syncUiFromAtomic() {
        uiStatus = statusRef.get()
    }

    internal fun syncInitialModeIfIdle(
        mode: DspProcessingMode,
        resamplerSettings: ResamplerSettings = ResamplerSettings.DEFAULT
    ) {
        val current = statusRef.get()
        if (current.streamConfigured || current.nativeEngineActive || current.resampler.configured) return
        val safeResampler = resamplerSettings.normalized()
        val libStatus = if (mode == DspProcessingMode.NATIVE) {
            RustDspBridge.status()
        } else {
            current.nativeLibraryStatus
        }
        val policy = DspRoutingDecision.resolve(
            requestedMode = mode,
            nativeLibraryStatus = libStatus,
            streamConfigured = false,
            formatSupported = false,
            formatDescription = DspRuntimeStatus.INITIAL.formatLabel,
            sessionNativeFailed = false,
            sessionFailureReason = null
        )
        val next = current.copy(
            requestedMode = mode,
            effectiveMode = policy.effectiveMode,
            nativeLibraryStatus = libStatus,
            fallbackActive = policy.fallbackActive,
            statusReason = policy.reason,
            legacyEqAllowed = policy.attachLegacyEq,
            legacyDspAllowed = policy.attachLegacyDsp,
            legacyLimiterAllowed = policy.runLegacyLimiter,
            resampler = current.resampler.copy(
                configuredDspMode = mode,
                requestedSettings = safeResampler,
                statusReason = idleResamplerReason(mode, safeResampler)
            )
        )
        statusRef.set(next)
        uiStatus = next
    }

    internal fun publishIdleResamplerSettings(settings: ResamplerSettings) {
        val current = statusRef.get()
        val safe = settings.normalized()
        val pending = ResamplerPendingEvaluator.evaluate(
            configured = current.resampler.configured,
            activeEngine = current.resampler.activeEngine,
            inputSampleRate = current.resampler.inputSampleRate,
            outputSampleRate = current.resampler.outputSampleRate,
            activeQuality = current.resampler.activeQuality,
            activePcmEncoding = current.resampler.activePcmEncoding,
            requestedDspMode = current.requestedMode,
            requestedSettings = safe,
            nativeLibraryAvailable = current.nativeLibraryStatus is NativeLoadStatus.Available
        )
        val nextResampler = current.resampler.copy(
            requestedSettings = safe,
            pendingReconfigure = pending.pending,
            pendingReason = pending.reason,
            statusReason = if (current.resampler.configured) {
                current.resampler.statusReason
            } else {
                idleResamplerReason(current.requestedMode, safe)
            }
        )
        val next = current.copy(resampler = nextResampler)
        statusRef.set(next)
        uiStatus = next
    }

    internal fun idleResamplerReason(
        mode: DspProcessingMode,
        settings: ResamplerSettings
    ): String = when {
        mode == DspProcessingMode.BYPASS -> "Mode Bypass aktif (resampler dilewati)"
        settings.mode == ResamplerMode.OFF -> "Resampler nonaktif (laju sampel sumber dipertahankan)"
        settings.mode == ResamplerMode.AUTO -> "Mode Otomatis mempertahankan laju sampel sumber (bypass)"
        mode == DspProcessingMode.NATIVE -> "Siap resampling Native (Rust): ${settings.summaryLabel()} (menunggu aliran PCM)"
        else -> "Siap resampling Legacy (Kotlin PCM16): ${settings.summaryLabel()} (menunggu aliran PCM)"
    }

    internal fun publishIdleModeSelection(
        mode: DspProcessingMode,
        nativeStatusProvider: () -> NativeLoadStatus = RustDspBridge::status
    ) {
        val current = statusRef.get()
        val libStatus = if (mode == DspProcessingMode.NATIVE) {
            nativeStatusProvider()
        } else {
            current.nativeLibraryStatus
        }
        val policy = DspRoutingDecision.resolve(
            requestedMode = mode,
            nativeLibraryStatus = libStatus,
            streamConfigured = false,
            formatSupported = false,
            formatDescription = DspRuntimeStatus.INITIAL.formatLabel,
            sessionNativeFailed = false,
            sessionFailureReason = null
        )
        val next = current.copy(
            requestedMode = mode,
            effectiveMode = policy.effectiveMode,
            nativeLibraryStatus = libStatus,
            fallbackActive = policy.fallbackActive,
            statusReason = policy.reason,
            nativeEngineActive = false,
            legacyEqAllowed = policy.attachLegacyEq,
            legacyDspAllowed = policy.attachLegacyDsp,
            legacyLimiterAllowed = policy.runLegacyLimiter,
            sessionNativeFailed = false,
            sessionFailureReason = null,
            resampler = current.resampler.copy(
                configuredDspMode = mode,
                statusReason = idleResamplerReason(mode, current.resampler.requestedSettings)
            )
        )
        statusRef.set(next)
        uiStatus = next
    }

    internal fun refreshIdleNativeStatus(
        nativeStatusProvider: () -> NativeLoadStatus = RustDspBridge::status
    ) {
        val current = statusRef.get()
        val libStatus = nativeStatusProvider()
        val policy = DspRoutingDecision.resolve(
            requestedMode = current.requestedMode,
            nativeLibraryStatus = libStatus,
            streamConfigured = current.streamConfigured,
            formatSupported = current.formatSupported,
            formatDescription = current.formatLabel,
            sessionNativeFailed = current.sessionNativeFailed,
            sessionFailureReason = current.sessionFailureReason
        )
        val next = current.copy(
            effectiveMode = policy.effectiveMode,
            nativeLibraryStatus = libStatus,
            fallbackActive = policy.fallbackActive,
            statusReason = policy.reason,
            legacyEqAllowed = policy.attachLegacyEq,
            legacyDspAllowed = policy.attachLegacyDsp,
            legacyLimiterAllowed = policy.runLegacyLimiter
        )
        statusRef.set(next)
        uiStatus = next
    }

    internal fun resetForTests() {
        statusRef.set(DspRuntimeStatus.INITIAL)
        uiStatus = DspRuntimeStatus.INITIAL
    }
}

/**
 * Service-lifetime coordinator connecting [DspParameterMailbox], [AudioEffectsController],
 * [RustDspAudioProcessor], [ShyntaxLimiterProcessor], and [DspRuntimeState].
 *
 * Threading guarantees:
 * - Audio-thread calls ([mailbox], [currentPolicy], [shouldRunLegacyLimiter],
 *   [canRunNative], [onFormatConfigured], [onNativeEngineActiveChanged],
 *   [reportNativeFailureFromAudioThread], [onProcessorReset]) are strictly lock-free
 *   and never acquire [AudioEffectsController]'s monitor or Compose snapshot locks.
 * - Legacy effect sync ([AudioEffectsController.setLegacyEffectsAllowed]) and
 *   Compose UI status publication run on the UI/main thread via [postToMain] when
 *   triggered from the audio thread, and synchronously when triggered from UI calls.
 */
class DspEngineCoordinator internal constructor(
    private val effectsController: AudioEffectsController,
    initialMode: DspProcessingMode = DspProcessingMode.DEFAULT,
    initialSettings: AudioEffectSettings = AudioEffectSettings(),
    initialLimiterEnabled: Boolean = false,
    initialResamplerSettings: ResamplerSettings = ResamplerSettings.DEFAULT,
    private val nativeStatusProvider: () -> NativeLoadStatus = RustDspBridge::status,
    private val publishGlobalState: Boolean = true,
    private val postToMain: (() -> Unit) -> Unit = defaultMainPoster()
) {
    val mailbox = DspParameterMailbox(
        initialMode = initialMode,
        initialSettings = initialSettings,
        initialLimiterEnabled = initialLimiterEnabled
    )

    private data class CoordinatorState(
        val requestedMode: DspProcessingMode,
        val nativeLibraryStatus: NativeLoadStatus?,
        val streamConfigured: Boolean,
        val sampleRate: Int,
        val channelCount: Int,
        val pcmEncoding: Int,
        val formatSupported: Boolean,
        val formatLabel: String,
        val nativeEngineActive: Boolean,
        val sessionNativeFailed: Boolean,
        val permanentLinkageFailed: Boolean,
        val sessionFailureReason: String?,
        val policy: DspRoutingPolicy,
        val requestedResamplerSettings: ResamplerSettings,
        val resampler: ResamplerRuntimeStatus
    )

    private val stateRef: AtomicReference<CoordinatorState>

    init {
        val safeResampler = initialResamplerSettings.normalized()
        // Probe native library immediately only when user already persisted NATIVE mode
        // so fallback to Legacy takes effect before the first buffer arrives.
        val initialLibStatus = if (initialMode == DspProcessingMode.NATIVE) {
            nativeStatusProvider()
        } else {
            null
        }
        val initialFormatLabel = DspRuntimeStatus.INITIAL.formatLabel
        val initialPolicy = DspRoutingDecision.resolve(
            requestedMode = initialMode,
            nativeLibraryStatus = initialLibStatus,
            streamConfigured = false,
            formatSupported = false,
            formatDescription = initialFormatLabel,
            sessionNativeFailed = false,
            sessionFailureReason = null
        )
        val initialResamplerStatus = ResamplerRuntimeStatus(
            configuredDspMode = initialMode,
            requestedSettings = safeResampler,
            statusReason = DspRuntimeState.idleResamplerReason(initialMode, safeResampler)
        )
        val initialState = CoordinatorState(
            requestedMode = initialMode,
            nativeLibraryStatus = initialLibStatus,
            streamConfigured = false,
            sampleRate = 0,
            channelCount = 0,
            pcmEncoding = DspRuntimeStatus.ENCODING_NONE,
            formatSupported = false,
            formatLabel = initialFormatLabel,
            nativeEngineActive = false,
            sessionNativeFailed = false,
            permanentLinkageFailed = false,
            sessionFailureReason = null,
            policy = initialPolicy,
            requestedResamplerSettings = safeResampler,
            resampler = initialResamplerStatus
        )
        stateRef = AtomicReference(initialState)
        effectsController.setLegacyEffectsAllowed(
            eqAllowed = initialPolicy.attachLegacyEq,
            dspAllowed = initialPolicy.attachLegacyDsp
        )
        publishStatus(initialState, fromAudioThread = false)
    }

    fun currentPolicy(): DspRoutingPolicy = stateRef.get().policy

    fun currentStatus(): DspRuntimeStatus = toRuntimeStatus(stateRef.get())

    /** Lock-free O(1) read of the latest requested DSP mode. */
    fun requestedMode(): DspProcessingMode = stateRef.get().requestedMode

    /** Lock-free O(1) read of the latest requested resampler settings. */
    fun requestedResamplerSettings(): ResamplerSettings = stateRef.get().requestedResamplerSettings

    /** Lock-free O(1) check called on audio thread by [ShyntaxLimiterProcessor]. */
    fun shouldRunLegacyLimiter(): Boolean = stateRef.get().policy.runLegacyLimiter

    /** Lock-free O(1) check called on audio thread by [RustDspAudioProcessor]. */
    fun canRunNative(): Boolean = stateRef.get().policy.runRustDsp

    fun updateResamplerSettings(settings: ResamplerSettings) {
        val safe = settings.normalized()
        val next = updateState { prev ->
            val updatedResampler = evaluatePending(
                resampler = prev.resampler.copy(
                    requestedSettings = safe,
                    statusReason = if (prev.resampler.configured) {
                        prev.resampler.statusReason
                    } else {
                        DspRuntimeState.idleResamplerReason(prev.requestedMode, safe)
                    }
                ),
                requestedMode = prev.requestedMode,
                requestedSettings = safe,
                nativeLibStatus = prev.nativeLibraryStatus,
                permanentLinkageFailed = prev.permanentLinkageFailed
            )
            prev.copy(
                requestedResamplerSettings = safe,
                resampler = updatedResampler
            )
        }
        publishStatus(next, fromAudioThread = false)
    }

    /**
     * Probes native library availability before [ShyntaxResamplerProcessor.onConfigure]
     * commits an output sample rate to Media3. Respects permanent linkage failure latch.
     */
    internal fun probeNativeStatusForResampler(): NativeLoadStatus {
        val prev = stateRef.get()
        if (prev.permanentLinkageFailed && prev.nativeLibraryStatus is NativeLoadStatus.Unavailable) {
            return prev.nativeLibraryStatus
        }
        val probed = nativeStatusProvider()
        if (prev.nativeLibraryStatus != probed) {
            val next = updateState { current ->
                if (current.permanentLinkageFailed && current.nativeLibraryStatus is NativeLoadStatus.Unavailable) {
                    current
                } else {
                    val policy = DspRoutingDecision.resolve(
                        requestedMode = current.requestedMode,
                        nativeLibraryStatus = probed,
                        streamConfigured = current.streamConfigured,
                        formatSupported = current.formatSupported,
                        formatDescription = current.formatLabel,
                        sessionNativeFailed = current.sessionNativeFailed,
                        sessionFailureReason = current.sessionFailureReason
                    )
                    current.copy(
                        nativeLibraryStatus = probed,
                        policy = policy
                    )
                }
            }
            publishStatus(next, fromAudioThread = true)
        }
        return probed
    }

    /**
     * Lock-free audio-thread notification from [ShyntaxResamplerProcessor.onConfigure].
     */
    internal fun onResamplerConfigured(
        activeEngine: ActiveResamplerEngine,
        inputSampleRate: Int,
        outputSampleRate: Int,
        activeQuality: RustResamplerQuality?,
        pcmEncoding: Int,
        latencyInputFrames: Int,
        configuredDspMode: DspProcessingMode,
        configuredSettings: ResamplerSettings,
        fallbackActive: Boolean,
        statusReason: String
    ) {
        val next = updateState { prev ->
            val raw = ResamplerRuntimeStatus(
                configured = true,
                activeEngine = activeEngine,
                inputSampleRate = inputSampleRate,
                outputSampleRate = outputSampleRate,
                activeQuality = activeQuality,
                activePcmEncoding = pcmEncoding,
                activeLatencyInputFrames = latencyInputFrames,
                configuredDspMode = configuredDspMode,
                configuredSettings = configuredSettings.normalized(),
                requestedSettings = prev.requestedResamplerSettings,
                fallbackActive = fallbackActive,
                pendingReconfigure = false,
                pendingReason = null,
                statusReason = statusReason
            )
            val evaluated = evaluatePending(
                resampler = raw,
                requestedMode = prev.requestedMode,
                requestedSettings = prev.requestedResamplerSettings,
                nativeLibStatus = prev.nativeLibraryStatus,
                permanentLinkageFailed = prev.permanentLinkageFailed
            )
            prev.copy(resampler = evaluated)
        }
        publishStatus(next, fromAudioThread = true)
    }

    /**
     * Lock-free audio-thread notification when the Rust resampler fails mid-stream
     * after Media3 already locked [outputSampleRate], switching to Kotlin emergency
     * rate conversion so playback speed remains accurate.
     */
    internal fun onResamplerMidStreamFallback(
        reason: String,
        permanentLinkage: Boolean
    ) {
        val cleanReason = reason.ifBlank { "kegagalan resampler native di tengah aliran" }
        val next = updateState { prev ->
            val nextLibStatus = if (permanentLinkage && prev.nativeLibraryStatus !is NativeLoadStatus.Unavailable) {
                NativeLoadStatus.Unavailable(cleanReason)
            } else {
                prev.nativeLibraryStatus
            }
            val nextPermanent = prev.permanentLinkageFailed || permanentLinkage
            val policy = if (permanentLinkage) {
                DspRoutingDecision.resolve(
                    requestedMode = prev.requestedMode,
                    nativeLibraryStatus = nextLibStatus,
                    streamConfigured = prev.streamConfigured,
                    formatSupported = prev.formatSupported,
                    formatDescription = prev.formatLabel,
                    sessionNativeFailed = true,
                    sessionFailureReason = cleanReason
                )
            } else {
                prev.policy
            }
            val updatedResampler = evaluatePending(
                resampler = prev.resampler.copy(
                    activeEngine = ActiveResamplerEngine.KOTLIN_EMERGENCY,
                    activeLatencyInputFrames = 0,
                    fallbackActive = true,
                    statusReason = "Fallback darurat ke Kotlin (rate tetap ${prev.resampler.outputSampleRate} Hz): $cleanReason"
                ),
                requestedMode = prev.requestedMode,
                requestedSettings = prev.requestedResamplerSettings,
                nativeLibStatus = nextLibStatus,
                permanentLinkageFailed = nextPermanent
            )
            prev.copy(
                nativeLibraryStatus = nextLibStatus,
                permanentLinkageFailed = nextPermanent,
                sessionNativeFailed = if (permanentLinkage) true else prev.sessionNativeFailed,
                sessionFailureReason = if (permanentLinkage) cleanReason else prev.sessionFailureReason,
                policy = policy,
                resampler = updatedResampler
            )
        }
        publishStatus(next, fromAudioThread = true)
    }

    /**
     * Lock-free notification from [ShyntaxResamplerProcessor.onReset].
     */
    internal fun onResamplerReset() {
        val next = updateState { prev ->
            prev.copy(
                resampler = ResamplerRuntimeStatus(
                    configured = false,
                    configuredDspMode = prev.requestedMode,
                    requestedSettings = prev.requestedResamplerSettings,
                    statusReason = DspRuntimeState.idleResamplerReason(
                        prev.requestedMode,
                        prev.requestedResamplerSettings
                    )
                )
            )
        }
        publishStatus(next, fromAudioThread = true)
    }

    fun updateSettings(settings: AudioEffectSettings) {
        val safe = settings.normalized()
        mailbox.updateSettings(safe)
        effectsController.updateSettings(safe)
    }

    fun updateLimiterEnabled(enabled: Boolean) {
        mailbox.updateLimiterEnabled(enabled)
    }

    fun setRequestedMode(mode: DspProcessingMode) {
        val probedLibStatus = if (mode == DspProcessingMode.NATIVE) {
            nativeStatusProvider()
        } else {
            null
        }
        val next = updateState { prev ->
            val libStatus = if (prev.permanentLinkageFailed && prev.nativeLibraryStatus is NativeLoadStatus.Unavailable) {
                prev.nativeLibraryStatus
            } else {
                probedLibStatus ?: prev.nativeLibraryStatus
            }
            // Explicitly switching to Native is a real user-driven reason to retry
            // a transient session failure, unless linkage itself permanently failed.
            val clearTransientFailure = mode == DspProcessingMode.NATIVE && !prev.permanentLinkageFailed
            val nextFailed = if (clearTransientFailure) false else prev.sessionNativeFailed
            val nextFailureReason = if (clearTransientFailure) null else prev.sessionFailureReason
            val policy = DspRoutingDecision.resolve(
                requestedMode = mode,
                nativeLibraryStatus = libStatus,
                streamConfigured = prev.streamConfigured,
                formatSupported = prev.formatSupported,
                formatDescription = prev.formatLabel,
                sessionNativeFailed = nextFailed,
                sessionFailureReason = nextFailureReason
            )
            prev.copy(
                requestedMode = mode,
                nativeLibraryStatus = libStatus,
                nativeEngineActive = if (policy.runRustDsp) prev.nativeEngineActive else false,
                sessionNativeFailed = nextFailed,
                sessionFailureReason = nextFailureReason,
                policy = policy,
                resampler = evaluatePending(
                    resampler = prev.resampler.copy(
                        statusReason = if (prev.resampler.configured) {
                            prev.resampler.statusReason
                        } else {
                            DspRuntimeState.idleResamplerReason(mode, prev.requestedResamplerSettings)
                        }
                    ),
                    requestedMode = mode,
                    requestedSettings = prev.requestedResamplerSettings,
                    nativeLibStatus = libStatus,
                    permanentLinkageFailed = prev.permanentLinkageFailed
                )
            )
        }
        mailbox.updateMode(mode)
        effectsController.setLegacyEffectsAllowed(
            eqAllowed = next.policy.attachLegacyEq,
            dspAllowed = next.policy.attachLegacyDsp
        )
        publishStatus(next, fromAudioThread = false)
    }

    fun refreshNativeStatus() {
        val libStatus = nativeStatusProvider()
        val next = updateState { prev ->
            val effectiveLibStatus = if (prev.permanentLinkageFailed && prev.nativeLibraryStatus is NativeLoadStatus.Unavailable) {
                prev.nativeLibraryStatus
            } else {
                libStatus
            }
            val policy = DspRoutingDecision.resolve(
                requestedMode = prev.requestedMode,
                nativeLibraryStatus = effectiveLibStatus,
                streamConfigured = prev.streamConfigured,
                formatSupported = prev.formatSupported,
                formatDescription = prev.formatLabel,
                sessionNativeFailed = prev.sessionNativeFailed,
                sessionFailureReason = prev.sessionFailureReason
            )
            prev.copy(
                nativeLibraryStatus = effectiveLibStatus,
                nativeEngineActive = if (policy.runRustDsp) prev.nativeEngineActive else false,
                policy = policy,
                resampler = evaluatePending(
                    resampler = prev.resampler,
                    requestedMode = prev.requestedMode,
                    requestedSettings = prev.requestedResamplerSettings,
                    nativeLibStatus = effectiveLibStatus,
                    permanentLinkageFailed = prev.permanentLinkageFailed
                )
            )
        }
        effectsController.setLegacyEffectsAllowed(
            eqAllowed = next.policy.attachLegacyEq,
            dspAllowed = next.policy.attachLegacyDsp
        )
        publishStatus(next, fromAudioThread = false)
    }

    /**
     * Called from the Media3 audio thread inside `RustDspAudioProcessor.onConfigure`.
     * Strictly lock-free; defers legacy effect & UI sync via [postToMain].
     */
    internal fun onFormatConfigured(
        sampleRate: Int,
        channelCount: Int,
        encoding: Int,
        encodingLabel: String,
        supported: Boolean
    ) {
        val label = DspRuntimeStatus.formatPcmDescription(
            sampleRate = sampleRate,
            channelCount = channelCount,
            encodingLabel = encodingLabel,
            supported = supported
        )
        val next = updateState { prev ->
            val policy = DspRoutingDecision.resolve(
                requestedMode = prev.requestedMode,
                nativeLibraryStatus = prev.nativeLibraryStatus,
                streamConfigured = true,
                formatSupported = supported,
                formatDescription = label,
                sessionNativeFailed = prev.sessionNativeFailed,
                sessionFailureReason = prev.sessionFailureReason
            )
            prev.copy(
                streamConfigured = true,
                sampleRate = sampleRate,
                channelCount = channelCount,
                pcmEncoding = encoding,
                formatSupported = supported,
                formatLabel = label,
                nativeEngineActive = if (policy.runRustDsp && supported) prev.nativeEngineActive else false,
                policy = policy
            )
        }
        publishStatus(next, fromAudioThread = true)
    }

    /**
     * Called from the Media3 audio thread when a native engine instance becomes
     * active or is torn down. Strictly lock-free.
     */
    internal fun onNativeEngineActiveChanged(active: Boolean) {
        val prev = stateRef.get()
        if (prev.nativeEngineActive == active) return
        val next = updateState { current ->
            current.copy(nativeEngineActive = active && current.policy.runRustDsp)
        }
        publishStatus(next, fromAudioThread = true)
    }

    /**
     * Called from the Media3 audio thread if native engine creation, snapshot
     * application, state reset, or buffer processing fails.
     *
     * Latches the failure for the session (no per-buffer retry), switches the
     * routing policy to Legacy immediately (lock-free) so downstream
     * [ShyntaxLimiterProcessor] takes over on the very same buffer, and schedules
     * [AudioEffectsController] to re-attach legacy EQ/DSP on the main thread.
     */
    internal fun reportNativeFailureFromAudioThread(
        reason: String,
        permanentLinkage: Boolean
    ) {
        val cleanReason = reason.ifBlank { "kegagalan mesin native pada sesi ini" }
        val next = updateState { prev ->
            val nextLibStatus = if (permanentLinkage && prev.nativeLibraryStatus !is NativeLoadStatus.Unavailable) {
                NativeLoadStatus.Unavailable(cleanReason)
            } else {
                prev.nativeLibraryStatus
            }
            val policy = DspRoutingDecision.resolve(
                requestedMode = prev.requestedMode,
                nativeLibraryStatus = nextLibStatus,
                streamConfigured = prev.streamConfigured,
                formatSupported = prev.formatSupported,
                formatDescription = prev.formatLabel,
                sessionNativeFailed = true,
                sessionFailureReason = cleanReason
            )
            prev.copy(
                nativeLibraryStatus = nextLibStatus,
                nativeEngineActive = false,
                sessionNativeFailed = true,
                permanentLinkageFailed = prev.permanentLinkageFailed || permanentLinkage,
                sessionFailureReason = cleanReason,
                policy = policy
            )
        }
        publishStatus(next, fromAudioThread = true)
    }

    /**
     * Called from `RustDspAudioProcessor.onReset`. Clears active stream format
     * state while preserving the user's requested mode and sticky linkage status.
     */
    internal fun onProcessorReset() {
        val next = updateState { prev ->
            val defaultLabel = DspRuntimeStatus.INITIAL.formatLabel
            val policy = DspRoutingDecision.resolve(
                requestedMode = prev.requestedMode,
                nativeLibraryStatus = prev.nativeLibraryStatus,
                streamConfigured = false,
                formatSupported = false,
                formatDescription = defaultLabel,
                sessionNativeFailed = prev.sessionNativeFailed,
                sessionFailureReason = prev.sessionFailureReason
            )
            prev.copy(
                streamConfigured = false,
                sampleRate = 0,
                channelCount = 0,
                pcmEncoding = DspRuntimeStatus.ENCODING_NONE,
                formatSupported = false,
                formatLabel = defaultLabel,
                nativeEngineActive = false,
                policy = policy
            )
        }
        publishStatus(next, fromAudioThread = true)
    }

    private inline fun updateState(transform: (CoordinatorState) -> CoordinatorState): CoordinatorState {
        while (true) {
            val prev = stateRef.get()
            val next = transform(prev)
            if (stateRef.compareAndSet(prev, next)) {
                return next
            }
        }
    }

    private fun publishStatus(state: CoordinatorState, fromAudioThread: Boolean) {
        val runtimeStatus = toRuntimeStatus(state)
        if (!fromAudioThread) {
            if (publishGlobalState) {
                DspRuntimeState.publishFromCoordinator(runtimeStatus, updateUiNow = true)
            }
            return
        }
        if (publishGlobalState) {
            DspRuntimeState.publishFromCoordinator(runtimeStatus, updateUiNow = false)
        }
        postToMain {
            val latest = stateRef.get()
            effectsController.setLegacyEffectsAllowed(
                eqAllowed = latest.policy.attachLegacyEq,
                dspAllowed = latest.policy.attachLegacyDsp
            )
            if (publishGlobalState) {
                DspRuntimeState.syncUiFromAtomic()
            }
        }
    }

    private fun evaluatePending(
        resampler: ResamplerRuntimeStatus,
        requestedMode: DspProcessingMode,
        requestedSettings: ResamplerSettings,
        nativeLibStatus: NativeLoadStatus?,
        permanentLinkageFailed: Boolean
    ): ResamplerRuntimeStatus {
        val nativeAvailable = !permanentLinkageFailed && nativeLibStatus is NativeLoadStatus.Available
        val eval = ResamplerPendingEvaluator.evaluate(
            configured = resampler.configured,
            activeEngine = resampler.activeEngine,
            inputSampleRate = resampler.inputSampleRate,
            outputSampleRate = resampler.outputSampleRate,
            activeQuality = resampler.activeQuality,
            activePcmEncoding = resampler.activePcmEncoding,
            requestedDspMode = requestedMode,
            requestedSettings = requestedSettings,
            nativeLibraryAvailable = nativeAvailable
        )
        return resampler.copy(
            requestedSettings = requestedSettings,
            pendingReconfigure = eval.pending,
            pendingReason = eval.reason
        )
    }

    private fun toRuntimeStatus(state: CoordinatorState): DspRuntimeStatus {
        return DspRuntimeStatus(
            requestedMode = state.requestedMode,
            effectiveMode = state.policy.effectiveMode,
            nativeLibraryStatus = state.nativeLibraryStatus,
            streamConfigured = state.streamConfigured,
            sampleRate = state.sampleRate,
            channelCount = state.channelCount,
            pcmEncoding = state.pcmEncoding,
            formatSupported = state.formatSupported,
            formatLabel = state.formatLabel,
            fallbackActive = state.policy.fallbackActive,
            statusReason = state.policy.reason,
            nativeEngineActive = state.nativeEngineActive,
            legacyEqAllowed = state.policy.attachLegacyEq,
            legacyDspAllowed = state.policy.attachLegacyDsp,
            legacyLimiterAllowed = state.policy.runLegacyLimiter,
            sessionNativeFailed = state.sessionNativeFailed,
            sessionFailureReason = state.sessionFailureReason,
            resampler = state.resampler
        )
    }

    companion object {
        private fun defaultMainPoster(): (() -> Unit) -> Unit {
            val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull()
            if (mainLooper != null) {
                val handler = Handler(mainLooper)
                return { action -> handler.post(action) }
            }
            return { action -> action() }
        }
    }
}

/**
 * Pure, allocation-free PCM16 <-> Float32 conversion helpers.
 *
 * # Conversion Contract (documented & symmetric)
 * - **Scale factor:** `32768.0` (`2^15`), matching [ShyntaxLimiterProcessor],
 *   [ShyntaxAnalyzerProcessor], Android AudioTrack, and FFmpeg asymmetric PCM16
 *   full-scale mapping:
 *   - `-32768` (`Short.MIN_VALUE`) <-> `-1.0f` (exact)
 *   - `0` <-> `0.0f` (exact)
 *   - `+32767` (`Short.MAX_VALUE`) <-> `+32767 / 32768 = +0.999969482421875f` (exact in IEEE 754)
 * - **Rounding (Float32 -> PCM16):** computed in `Double` (`sample.toDouble() * 32768.0`)
 *   using symmetric round-half-away-from-zero (`± 0.5` then truncate toward zero),
 *   avoiding the Float32 ULP rounding cliff at `0.5 - 1 ULP` and avoiding DC bias
 *   on half-LSB ties.
 * - **Clipping & non-finite safety:**
 *   - `NaN -> 0`
 *   - `>= +1.0f` (including `+Infinity`) -> `32767` (`Short.MAX_VALUE`)
 *   - `<= -1.0f` (including `-Infinity`) -> `-32768` (`Short.MIN_VALUE`)
 * - **Round-trip guarantee:** every one of the 65,536 `Short` values (`-32768..32767`)
 *   round-trips bit-exact: `float32ToPcm16(pcm16ToFloat32(s)) == s`.
 */
object PcmFormatConverter {
    const val PCM16_SCALE_FLOAT: Float = 32768.0f
    const val PCM16_SCALE_DOUBLE: Double = 32768.0
    const val PCM16_INV_SCALE_FLOAT: Float = 1.0f / 32768.0f

    @JvmStatic
    fun pcm16ToFloat32(sample: Short): Float = sample.toFloat() * PCM16_INV_SCALE_FLOAT

    @JvmStatic
    fun pcm16IntToFloat32(sample: Int): Float = sample.toFloat() * PCM16_INV_SCALE_FLOAT

    @JvmStatic
    fun float32ToPcm16(sample: Float): Short = float32ToPcm16Int(sample).toShort()

    @JvmStatic
    fun float32ToPcm16Int(sample: Float): Int {
        if (sample.isNaN()) return 0
        if (sample >= 1.0f) return Short.MAX_VALUE.toInt()
        if (sample <= -1.0f) return Short.MIN_VALUE.toInt()
        val scaled = sample.toDouble() * PCM16_SCALE_DOUBLE
        val rounded = if (scaled >= 0.0) {
            (scaled + 0.5).toInt()
        } else {
            (scaled - 0.5).toInt()
        }
        return rounded.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
    }

    /**
     * Decodes [sampleCount] little-endian signed 16-bit PCM samples starting at
     * [srcOffset] in [src] and writes native-order Float32 samples into [dstFloatNative]
     * starting at byte offset 0. Performs zero heap allocations and does not mutate
     * [src] or [dstFloatNative] positions/limits.
     */
    fun pcm16LeBytesToFloat32Native(
        src: ByteBuffer,
        srcOffset: Int,
        dstFloatNative: ByteBuffer,
        sampleCount: Int
    ) {
        var i = 0
        while (i < sampleCount) {
            val byteOffset = srcOffset + (i shl 1)
            val s = (src.get(byteOffset).toInt() and 0xFF) or
                (src.get(byteOffset + 1).toInt() shl 8)
            dstFloatNative.putFloat(i shl 2, s.toFloat() * PCM16_INV_SCALE_FLOAT)
            i++
        }
    }

    /**
     * Reads [sampleCount] native-order Float32 samples from byte offset 0 of
     * [srcFloatNative] and appends little-endian signed 16-bit PCM bytes into [dstPcm16Le]
     * starting at its current position. Performs zero heap allocations.
     */
    fun float32NativeToPcm16LeBytes(
        srcFloatNative: ByteBuffer,
        dstPcm16Le: ByteBuffer,
        sampleCount: Int
    ) {
        var i = 0
        while (i < sampleCount) {
            val sample = srcFloatNative.getFloat(i shl 2)
            val pcm16 = float32ToPcm16Int(sample)
            dstPcm16Le.put((pcm16 and 0xFF).toByte())
            dstPcm16Le.put(((pcm16 ushr 8) and 0xFF).toByte())
            i++
        }
    }

    /**
     * Copies [sampleCount] little-endian Float32 samples starting at [srcOffset] in [src]
     * into byte offset 0 of [dstFloatNative] (which must use [ByteOrder.nativeOrder]).
     * Uses bulk byte copy on little-endian hosts (all Android ABIs) with zero allocations.
     */
    fun float32LeBytesToNative(
        src: ByteBuffer,
        srcOffset: Int,
        dstFloatNative: ByteBuffer,
        sampleCount: Int
    ) {
        val byteCount = sampleCount shl 2
        if (ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN) {
            val savedPos = src.position()
            val savedLimit = src.limit()
            dstFloatNative.clear()
            src.limit(srcOffset + byteCount)
            src.position(srcOffset)
            dstFloatNative.put(src)
            src.limit(savedLimit)
            src.position(savedPos)
            dstFloatNative.clear()
        } else {
            var i = 0
            while (i < sampleCount) {
                val off = srcOffset + (i shl 2)
                val bits = (src.get(off).toInt() and 0xFF) or
                    ((src.get(off + 1).toInt() and 0xFF) shl 8) or
                    ((src.get(off + 2).toInt() and 0xFF) shl 16) or
                    (src.get(off + 3).toInt() shl 24)
                dstFloatNative.putFloat(i shl 2, Float.fromBits(bits))
                i++
            }
        }
    }

    /**
     * Writes [sampleCount] native-order Float32 samples from byte offset 0 of
     * [srcFloatNative] into [dstFloatLe] (little-endian) starting at its current position.
     * Uses bulk byte copy on little-endian hosts with zero allocations.
     */
    fun float32NativeToLeBytes(
        srcFloatNative: ByteBuffer,
        dstFloatLe: ByteBuffer,
        sampleCount: Int
    ) {
        val byteCount = sampleCount shl 2
        if (ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN) {
            srcFloatNative.position(0)
            srcFloatNative.limit(byteCount)
            dstFloatLe.put(srcFloatNative)
            srcFloatNative.clear()
        } else {
            var i = 0
            while (i < sampleCount) {
                val bits = srcFloatNative.getFloat(i shl 2).toRawBits()
                dstFloatLe.put((bits and 0xFF).toByte())
                dstFloatLe.put(((bits ushr 8) and 0xFF).toByte())
                dstFloatLe.put(((bits ushr 16) and 0xFF).toByte())
                dstFloatLe.put(((bits ushr 24) and 0xFF).toByte())
                i++
            }
        }
    }
}
