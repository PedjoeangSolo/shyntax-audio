package com.shyntax.audio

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
 * Actual execution mode currently running after evaluating native library
 * availability, runtime health, and stream PCM format support.
 */
enum class EffectiveDspMode(val label: String) {
    LEGACY("Legacy (Kotlin/Android)"),
    NATIVE("Native (Rust DSP)"),
    BYPASS("Bypass (Direct)")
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
                reason = "Mode Bypass aktif (semua EQ/DSP/limiter dilewati bit-exact)"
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
    val sessionFailureReason: String? = null
) {
    val nativeLibraryLabel: String
        get() = when (val lib = nativeLibraryStatus) {
            null -> "Belum diperiksa"
            is NativeLoadStatus.Available -> "Ter-load (Tersedia)"
            is NativeLoadStatus.Unavailable -> "Gagal load: ${lib.reason}"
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

    internal fun syncInitialModeIfIdle(mode: DspProcessingMode) {
        val current = statusRef.get()
        if (current.streamConfigured || current.nativeEngineActive) return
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
            legacyLimiterAllowed = policy.runLegacyLimiter
        )
        statusRef.set(next)
        uiStatus = next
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
            sessionFailureReason = null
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
        val policy: DspRoutingPolicy
    )

    private val stateRef: AtomicReference<CoordinatorState>

    init {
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
            policy = initialPolicy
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

    /** Lock-free O(1) check called on audio thread by [ShyntaxLimiterProcessor]. */
    fun shouldRunLegacyLimiter(): Boolean = stateRef.get().policy.runLegacyLimiter

    /** Lock-free O(1) check called on audio thread by [RustDspAudioProcessor]. */
    fun canRunNative(): Boolean = stateRef.get().policy.runRustDsp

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
                policy = policy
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
                policy = policy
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
            sessionFailureReason = state.sessionFailureReason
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
