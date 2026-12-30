package com.shyntax.audio

import android.content.Context
import kotlin.math.abs

/**
 * Immutable snapshot of all session-level EQ and DSP settings owned and applied
 * by [PlaybackService]. Limiter toggle (`shyntax_dsp/limiter_enabled`) is owned
 * separately by [ShyntaxLimiterProcessor] in Media3's AudioProcessor chain.
 */
data class AudioEffectSettings(
    val bass: Int = 0,
    val treble: Int = 0,
    val width: Int = 0,
    val loudness: Int = 0,
    val crossfeed: Int = 0,
    val balance: Float = 0f,
    val mono: Boolean = false,
    val ditherBits: Int = 0,
    val reverb: ReverbSettings = ReverbSettings(),
    val eqEnabled: Boolean = false,
    val eqBandCount: Int = DEFAULT_EQ_BAND_COUNT,
    val eqPreamp: Float = 0f,
    val eqLevels: List<Float> = DEFAULT_EQ_LEVELS,
    val eqParametricActive: Boolean = false,
    val parametricFrequencies: List<Float> = DEFAULT_PARAMETRIC_FREQUENCIES,
    val parametricGains: List<Float> = DEFAULT_PARAMETRIC_GAINS,
    val parametricQs: List<Float> = DEFAULT_PARAMETRIC_QS,
    val parametricFilterTypes: List<RustFilterType> = DEFAULT_PARAMETRIC_FILTER_TYPES
) {
    fun hasActiveDsp(): Boolean {
        return bass > 0 || width > 0 || loudness > 0 || crossfeed > 0 ||
            abs(balance) >= FLAT_EPSILON || mono || ditherBits != 0 || reverb.enabled
    }

    fun hasNonFlatEq(): Boolean {
        if (abs(eqPreamp) >= FLAT_EPSILON || treble != 0) return true
        if (eqParametricActive) {
            for (i in 0 until PARAMETRIC_BAND_COUNT) {
                val type = parametricFilterTypes.getOrElse(i) { RustFilterType.PEAKING }
                if (type == RustFilterType.LOW_PASS || type == RustFilterType.HIGH_PASS) return true
                val g = parametricGains.getOrElse(i) { 0f }
                if (type != RustFilterType.BYPASS && g.isFinite() && abs(g) >= FLAT_EPSILON) return true
            }
            return false
        }
        return if (eqBandCount == 31) {
            eqLevels.take(31).any { it.isFinite() && abs(it) >= FLAT_EPSILON }
        } else {
            (0 until 10).any { i ->
                val value = eqLevels.getOrElse((i * 30 / 9).coerceIn(0, 30)) { 0f }
                value.isFinite() && abs(value) >= FLAT_EPSILON
            }
        }
    }

    fun normalized(): AudioEffectSettings {
        val safeBandCount = if (eqBandCount == 10) 10 else DEFAULT_EQ_BAND_COUNT
        val safeLevels = List(31) { index ->
            eqLevels.getOrElse(index) { 0f }.sanitizeIn(-12f, 12f, 0f)
        }
        val safeFreqs = List(PARAMETRIC_BAND_COUNT) { index ->
            parametricFrequencies.getOrElse(index) { DEFAULT_PARAMETRIC_FREQUENCIES[index] }
                .sanitizeIn(20f, 20000f, DEFAULT_PARAMETRIC_FREQUENCIES[index])
        }
        val safeGains = List(PARAMETRIC_BAND_COUNT) { index ->
            parametricGains.getOrElse(index) { 0f }.sanitizeIn(-12f, 12f, 0f)
        }
        val safeQs = List(PARAMETRIC_BAND_COUNT) { index ->
            parametricQs.getOrElse(index) { 1f }.sanitizeIn(0.3f, 4f, 1f)
        }
        val safeFilterTypes = List(PARAMETRIC_BAND_COUNT) { index ->
            parametricFilterTypes.getOrElse(index) { RustFilterType.PEAKING }
        }
        val safeDither = if (ditherBits == 16 || ditherBits == 24) ditherBits else 0
        return copy(
            bass = bass.coerceIn(0, 100),
            treble = treble.coerceIn(-12, 12),
            width = width.coerceIn(0, 100),
            loudness = loudness.coerceIn(0, 1000),
            crossfeed = crossfeed.coerceIn(0, 100),
            balance = balance.sanitizeIn(-1f, 1f, 0f),
            mono = mono,
            ditherBits = safeDither,
            reverb = ReverbSettings(
                enabled = reverb.enabled,
                damp = reverb.damp.sanitizeIn(0f, 1f, 0f),
                filter = reverb.filter.sanitizeIn(0f, 1f, 0f),
                decay = reverb.decay.sanitizeIn(0f, 1f, 0f),
                preDelay = reverb.preDelay.sanitizeIn(0f, 1f, 0f),
                preDelayMix = reverb.preDelayMix.sanitizeIn(0f, 1f, 0f),
                size = reverb.size.sanitizeIn(0f, 1f, 0f),
                mix = reverb.mix.sanitizeIn(0f, 1f, 0f)
            ),
            eqBandCount = safeBandCount,
            eqPreamp = eqPreamp.sanitizeIn(-12f, 12f, 0f),
            eqLevels = safeLevels,
            parametricFrequencies = safeFreqs,
            parametricGains = safeGains,
            parametricQs = safeQs,
            parametricFilterTypes = safeFilterTypes
        )
    }

    companion object {
        const val DEFAULT_EQ_BAND_COUNT = 31
        const val PARAMETRIC_BAND_COUNT = 5
        private const val FLAT_EPSILON = 0.01f

        val DEFAULT_EQ_LEVELS: List<Float> = List(31) { 0f }
        val DEFAULT_PARAMETRIC_FREQUENCIES: List<Float> = listOf(60f, 250f, 1000f, 4000f, 12000f)
        val DEFAULT_PARAMETRIC_GAINS: List<Float> = List(PARAMETRIC_BAND_COUNT) { 0f }
        val DEFAULT_PARAMETRIC_QS: List<Float> = List(PARAMETRIC_BAND_COUNT) { 1f }
        val DEFAULT_PARAMETRIC_FILTER_TYPES: List<RustFilterType> =
            List(PARAMETRIC_BAND_COUNT) { RustFilterType.PEAKING }

        private fun Float.sanitizeIn(min: Float, max: Float, fallback: Float): Float {
            return if (isFinite()) coerceIn(min, max) else fallback
        }
    }
}

/**
 * Persists and loads [AudioEffectSettings] using the existing `shyntax_dsp` and
 * `shyntax_eq` SharedPreferences files so both [PlaybackService] (even without an
 * Activity) and [MainActivity] share a single source of truth.
 */
object AudioEffectSettingsStore {
    const val DSP_PREFS = "shyntax_dsp"
    const val EQ_PREFS = "shyntax_eq"
    const val AUDIO_PREFS = "shyntax_audio"
    const val KEY_AUDIO_SESSION_ID = "audio_session_id"
    const val KEY_LIMITER_ENABLED = "limiter_enabled"
    const val KEY_DSP_MODE = "dsp_mode"

    private const val KEY_BASS = "bass"
    private const val KEY_TREBLE = "treble"
    private const val KEY_WIDTH = "width"
    private const val KEY_LOUDNESS = "loudness"
    private const val KEY_CROSSFEED = "crossfeed"
    private const val KEY_BALANCE = "balance"
    private const val KEY_MONO = "mono"
    private const val KEY_DITHER_BITS = "dither_bits"
    private const val KEY_REVERB_ON = "reverb_on"
    private const val KEY_REVERB_DAMP = "reverb_damp"
    private const val KEY_REVERB_FILTER = "reverb_filter"
    private const val KEY_REVERB_DECAY = "reverb_decay"
    private const val KEY_REVERB_PREDELAY = "reverb_predelay"
    private const val KEY_REVERB_PREDELAY_MIX = "reverb_predelay_mix"
    private const val KEY_REVERB_SIZE = "reverb_size"
    private const val KEY_REVERB_MIX = "reverb_mix"

    private const val KEY_EQ_ENABLED = "enabled"
    private const val KEY_EQ_BAND_COUNT = "band_count"
    private const val KEY_EQ_PREAMP = "preamp"
    private const val KEY_EQ_LEVELS = "levels"
    private const val KEY_EQ_PARAMETRIC_ACTIVE = "parametric_active"
    private const val KEY_EQ_PARAMETRIC_FREQS = "parametric_frequencies"
    private const val KEY_EQ_PARAMETRIC_GAINS = "parametric_gains"
    private const val KEY_EQ_PARAMETRIC_QS = "parametric_qs"
    private const val KEY_EQ_PARAMETRIC_FILTER_TYPES = "parametric_filter_types"

    fun load(context: Context): AudioEffectSettings {
        val appContext = context.applicationContext ?: context
        val dspPrefs = appContext.getSharedPreferences(DSP_PREFS, Context.MODE_PRIVATE)
        val eqPrefs = appContext.getSharedPreferences(EQ_PREFS, Context.MODE_PRIVATE)

        val reverb = ReverbSettings(
            enabled = dspPrefs.getBoolean(KEY_REVERB_ON, false),
            damp = dspPrefs.getFloat(KEY_REVERB_DAMP, 0f),
            filter = dspPrefs.getFloat(KEY_REVERB_FILTER, 0f),
            decay = dspPrefs.getFloat(KEY_REVERB_DECAY, 0f),
            preDelay = dspPrefs.getFloat(KEY_REVERB_PREDELAY, 0f),
            preDelayMix = dspPrefs.getFloat(KEY_REVERB_PREDELAY_MIX, 0f),
            size = dspPrefs.getFloat(KEY_REVERB_SIZE, 0f),
            mix = dspPrefs.getFloat(KEY_REVERB_MIX, 0f)
        )

        val savedBandCount = eqPrefs.getInt(KEY_EQ_BAND_COUNT, AudioEffectSettings.DEFAULT_EQ_BAND_COUNT)
        val savedLevels = parseFloatCsv(eqPrefs.getString(KEY_EQ_LEVELS, null), 31)
            ?: AudioEffectSettings.DEFAULT_EQ_LEVELS
        val savedParamFreqs = parseFloatCsv(
            eqPrefs.getString(KEY_EQ_PARAMETRIC_FREQS, null),
            AudioEffectSettings.PARAMETRIC_BAND_COUNT
        ) ?: AudioEffectSettings.DEFAULT_PARAMETRIC_FREQUENCIES
        val savedParamGains = parseFloatCsv(
            eqPrefs.getString(KEY_EQ_PARAMETRIC_GAINS, null),
            AudioEffectSettings.PARAMETRIC_BAND_COUNT
        ) ?: AudioEffectSettings.DEFAULT_PARAMETRIC_GAINS
        val savedParamQs = parseFloatCsv(
            eqPrefs.getString(KEY_EQ_PARAMETRIC_QS, null),
            AudioEffectSettings.PARAMETRIC_BAND_COUNT
        ) ?: AudioEffectSettings.DEFAULT_PARAMETRIC_QS
        val savedParamFilterTypes = eqPrefs.getString(KEY_EQ_PARAMETRIC_FILTER_TYPES, null)
            ?.split(",")
            ?.mapNotNull { token ->
                val code = token.trim().toIntOrNull() ?: return@mapNotNull null
                RustFilterType.entries.firstOrNull { it.code == code }
            }
            ?.takeIf { it.size == AudioEffectSettings.PARAMETRIC_BAND_COUNT }
            ?: AudioEffectSettings.DEFAULT_PARAMETRIC_FILTER_TYPES

        return AudioEffectSettings(
            bass = dspPrefs.getInt(KEY_BASS, 0),
            treble = dspPrefs.getInt(KEY_TREBLE, 0),
            width = dspPrefs.getInt(KEY_WIDTH, 0),
            loudness = dspPrefs.getInt(KEY_LOUDNESS, 0),
            crossfeed = dspPrefs.getInt(KEY_CROSSFEED, 0),
            balance = dspPrefs.getFloat(KEY_BALANCE, 0f),
            mono = dspPrefs.getBoolean(KEY_MONO, false),
            ditherBits = dspPrefs.getInt(KEY_DITHER_BITS, 0),
            reverb = reverb,
            eqEnabled = eqPrefs.getBoolean(KEY_EQ_ENABLED, false),
            eqBandCount = savedBandCount,
            eqPreamp = eqPrefs.getFloat(KEY_EQ_PREAMP, 0f),
            eqLevels = savedLevels,
            eqParametricActive = eqPrefs.getBoolean(KEY_EQ_PARAMETRIC_ACTIVE, false),
            parametricFrequencies = savedParamFreqs,
            parametricGains = savedParamGains,
            parametricQs = savedParamQs,
            parametricFilterTypes = savedParamFilterTypes
        ).normalized()
    }

    fun saveDsp(context: Context, settings: AudioEffectSettings) {
        val safe = settings.normalized()
        (context.applicationContext ?: context).getSharedPreferences(DSP_PREFS, Context.MODE_PRIVATE).edit()
            .putInt(KEY_BASS, safe.bass)
            .putInt(KEY_TREBLE, safe.treble)
            .putInt(KEY_WIDTH, safe.width)
            .putInt(KEY_LOUDNESS, safe.loudness)
            .putInt(KEY_CROSSFEED, safe.crossfeed)
            .putFloat(KEY_BALANCE, safe.balance)
            .putBoolean(KEY_MONO, safe.mono)
            .putInt(KEY_DITHER_BITS, safe.ditherBits)
            .putBoolean(KEY_REVERB_ON, safe.reverb.enabled)
            .putFloat(KEY_REVERB_DAMP, safe.reverb.damp)
            .putFloat(KEY_REVERB_FILTER, safe.reverb.filter)
            .putFloat(KEY_REVERB_DECAY, safe.reverb.decay)
            .putFloat(KEY_REVERB_PREDELAY, safe.reverb.preDelay)
            .putFloat(KEY_REVERB_PREDELAY_MIX, safe.reverb.preDelayMix)
            .putFloat(KEY_REVERB_SIZE, safe.reverb.size)
            .putFloat(KEY_REVERB_MIX, safe.reverb.mix)
            .apply()
    }

    fun saveEq(context: Context, settings: AudioEffectSettings) {
        val safe = settings.normalized()
        (context.applicationContext ?: context).getSharedPreferences(EQ_PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_EQ_ENABLED, safe.eqEnabled)
            .putInt(KEY_EQ_BAND_COUNT, safe.eqBandCount)
            .putFloat(KEY_EQ_PREAMP, safe.eqPreamp)
            .putString(KEY_EQ_LEVELS, safe.eqLevels.joinToString(","))
            .putBoolean(KEY_EQ_PARAMETRIC_ACTIVE, safe.eqParametricActive)
            .putString(KEY_EQ_PARAMETRIC_FREQS, safe.parametricFrequencies.joinToString(","))
            .putString(KEY_EQ_PARAMETRIC_GAINS, safe.parametricGains.joinToString(","))
            .putString(KEY_EQ_PARAMETRIC_QS, safe.parametricQs.joinToString(","))
            .putString(
                KEY_EQ_PARAMETRIC_FILTER_TYPES,
                safe.parametricFilterTypes.joinToString(",") { it.code.toString() }
            )
            .apply()
    }

    fun save(context: Context, settings: AudioEffectSettings) {
        saveDsp(context, settings)
        saveEq(context, settings)
    }

    fun loadLimiterEnabled(context: Context): Boolean {
        return (context.applicationContext ?: context)
            .getSharedPreferences(DSP_PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_LIMITER_ENABLED, false)
    }

    fun saveLimiterEnabled(context: Context, enabled: Boolean) {
        (context.applicationContext ?: context)
            .getSharedPreferences(DSP_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_LIMITER_ENABLED, enabled)
            .apply()
    }

    fun loadDspMode(context: Context): DspProcessingMode {
        val raw = (context.applicationContext ?: context)
            .getSharedPreferences(DSP_PREFS, Context.MODE_PRIVATE)
            .getString(KEY_DSP_MODE, null)
        return DspProcessingMode.fromStorageKey(raw)
    }

    fun saveDspMode(context: Context, mode: DspProcessingMode) {
        (context.applicationContext ?: context)
            .getSharedPreferences(DSP_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_DSP_MODE, mode.storageKey)
            .apply()
    }

    fun writeAudioSessionId(context: Context, sessionId: Int) {
        val safeSessionId = if (sessionId > 0) sessionId else 0
        (context.applicationContext ?: context).getSharedPreferences(AUDIO_PREFS, Context.MODE_PRIVATE).edit()
            .putInt(KEY_AUDIO_SESSION_ID, safeSessionId)
            .apply()
    }

    fun clearAudioSessionId(context: Context) {
        (context.applicationContext ?: context).getSharedPreferences(AUDIO_PREFS, Context.MODE_PRIVATE).edit()
            .putInt(KEY_AUDIO_SESSION_ID, 0)
            .apply()
    }

    private fun parseFloatCsv(raw: String?, expectedSize: Int): List<Float>? {
        if (raw.isNullOrBlank()) return null
        val parsed = raw.split(",").mapNotNull { it.trim().toFloatOrNull() }
        return if (parsed.size == expectedSize) parsed else null
    }
}

/** Minimal handle over [NativeEqEngine] so ownership logic is unit-testable without Android audiofx. */
internal interface EqEffectHandle {
    fun setPreamp(gainDb: Float)
    fun applyGraphic(values: List<Float>, bandCount: Int)
    fun applyParametric(frequencies: List<Float>, gains: List<Float>, qs: List<Float>)
    fun applyTreble(gainDb: Int)
    fun setEnabled(enabled: Boolean)
    fun release()
}

/** Minimal handle over [NativeDspEngine] so ownership logic is unit-testable without Android audiofx. */
internal interface DspEffectHandle {
    fun apply(bassPercent: Int, widthPercent: Int, loudnessMb: Int)
    fun applyReverb(settings: ReverbSettings)
    fun release()
}

private class NativeEqEffectHandle(private val engine: NativeEqEngine) : EqEffectHandle {
    override fun setPreamp(gainDb: Float) = engine.setPreamp(gainDb)
    override fun applyGraphic(values: List<Float>, bandCount: Int) = engine.applyGraphic(values, bandCount)
    override fun applyParametric(frequencies: List<Float>, gains: List<Float>, qs: List<Float>) =
        engine.applyParametric(frequencies, gains, qs)
    override fun applyTreble(gainDb: Int) = engine.applyTreble(gainDb)
    override fun setEnabled(enabled: Boolean) = engine.setEnabled(enabled)
    override fun release() = engine.release()
}

private class NativeDspEffectHandle(private val engine: NativeDspEngine) : DspEffectHandle {
    override fun apply(bassPercent: Int, widthPercent: Int, loudnessMb: Int) =
        engine.apply(bassPercent, widthPercent, loudnessMb)
    override fun applyReverb(settings: ReverbSettings) = engine.applyReverb(settings)
    override fun release() = engine.release()
}

/**
 * Service-lifetime owner of Android session EQ and DSP effects.
 *
 * Guarantees:
 * - Plain path: engines are only attached while active/non-flat and released fully when off/zero/flat.
 * - Single attach per session: repeated settings sync on the same session reuses the live engine.
 * - Clean session transitions: changing session releases the old engine exactly once before attaching.
 * - Fail-closed without permanent lockout: effect creation/apply errors release cleanly and leave
 *   user settings intact so a subsequent sync or session change can retry.
 * - Idempotent release: [release] tears down attached engines at most once and blocks later attaches.
 */
class AudioEffectsController internal constructor(
    initialSettings: AudioEffectSettings = AudioEffectSettings(),
    private val eqFactory: (Int) -> EqEffectHandle,
    private val dspFactory: (Int) -> DspEffectHandle
) {
    constructor(initialSettings: AudioEffectSettings = AudioEffectSettings()) : this(
        initialSettings = initialSettings,
        eqFactory = { sessionId -> NativeEqEffectHandle(NativeEqEngine(sessionId)) },
        dspFactory = { sessionId -> NativeDspEffectHandle(NativeDspEngine(sessionId)) }
    )

    private var settings: AudioEffectSettings = initialSettings.normalized()
    private var currentSessionId: Int = 0
    private var eqHandle: EqEffectHandle? = null
    private var attachedEqSessionId: Int = 0
    private var dspHandle: DspEffectHandle? = null
    private var attachedDspSessionId: Int = 0
    private var legacyEqAllowed: Boolean = true
    private var legacyDspAllowed: Boolean = true
    private var released: Boolean = false

    val isEqAttached: Boolean
        @Synchronized get() = eqHandle != null

    val isDspAttached: Boolean
        @Synchronized get() = dspHandle != null

    val activeSessionId: Int
        @Synchronized get() = currentSessionId

    val isLegacyEqAllowed: Boolean
        @Synchronized get() = legacyEqAllowed

    val isLegacyDspAllowed: Boolean
        @Synchronized get() = legacyDspAllowed

    @Synchronized
    fun setLegacyEffectsAllowed(eqAllowed: Boolean, dspAllowed: Boolean) {
        if (released) return
        if (legacyEqAllowed == eqAllowed && legacyDspAllowed == dspAllowed) return
        legacyEqAllowed = eqAllowed
        legacyDspAllowed = dspAllowed
        syncLocked()
    }

    @Synchronized
    fun updateSession(sessionId: Int) {
        if (released) return
        val normalized = if (sessionId > 0) sessionId else 0
        if (normalized == currentSessionId &&
            (!shouldAttachEqLocked() || eqHandle != null) &&
            (!shouldAttachDspLocked() || dspHandle != null)
        ) {
            return
        }
        currentSessionId = normalized
        syncLocked()
    }

    @Synchronized
    fun updateSettings(newSettings: AudioEffectSettings) {
        if (released) return
        settings = newSettings.normalized()
        syncLocked()
    }

    @Synchronized
    fun resync() {
        if (released) return
        syncLocked()
    }

    @Synchronized
    fun release() {
        if (released) return
        released = true
        releaseEqLocked()
        releaseDspLocked()
        currentSessionId = 0
    }

    private fun shouldAttachDspLocked(): Boolean =
        legacyDspAllowed && currentSessionId > 0 && settings.hasActiveDsp()

    private fun shouldAttachEqLocked(): Boolean =
        legacyEqAllowed &&
            currentSessionId > 0 &&
            settings.eqEnabled &&
            !ProDspController.current().settings.proPeqEnabled &&
            settings.hasNonFlatEq()

    private fun syncLocked() {
        if (shouldAttachDspLocked()) {
            runCatching {
                if (dspHandle == null || attachedDspSessionId != currentSessionId) {
                    releaseDspLocked()
                    dspHandle = dspFactory(currentSessionId)
                    attachedDspSessionId = currentSessionId
                }
                dspHandle?.let { engine ->
                    engine.apply(settings.bass, settings.width, settings.loudness)
                    engine.applyReverb(settings.reverb)
                }
            }.onFailure {
                releaseDspLocked()
            }
        } else {
            releaseDspLocked()
        }

        if (shouldAttachEqLocked()) {
            runCatching {
                if (eqHandle == null || attachedEqSessionId != currentSessionId) {
                    releaseEqLocked()
                    eqHandle = eqFactory(currentSessionId)
                    attachedEqSessionId = currentSessionId
                }
                eqHandle?.let { engine ->
                    engine.setPreamp(settings.eqPreamp)
                    if (settings.eqParametricActive) {
                        engine.applyParametric(
                            settings.parametricFrequencies,
                            settings.parametricGains,
                            settings.parametricQs
                        )
                    } else {
                        engine.applyGraphic(settings.eqLevels, settings.eqBandCount)
                    }
                    engine.applyTreble(settings.treble)
                    engine.setEnabled(true)
                }
            }.onFailure {
                // Fail-closed: release the broken handle, but do not permanently flip
                // settings.eqEnabled to false so a later sync or session change can retry.
                releaseEqLocked()
            }
        } else {
            releaseEqLocked()
        }
    }

    private fun releaseEqLocked() {
        val handle = eqHandle
        eqHandle = null
        attachedEqSessionId = 0
        if (handle != null) {
            runCatching { handle.release() }
        }
    }

    private fun releaseDspLocked() {
        val handle = dspHandle
        dspHandle = null
        attachedDspSessionId = 0
        if (handle != null) {
            runCatching { handle.release() }
        }
    }
}

/**
 * In-process bridge connecting UI edits in [MainActivity] directly to the live
 * [DspEngineCoordinator] and [AudioEffectsController] owned by [PlaybackService].
 */
object AudioEffectsBridge {
    private val lock = Any()
    private var activeController: AudioEffectsController? = null
    private var activeCoordinator: DspEngineCoordinator? = null

    fun attachController(controller: AudioEffectsController) {
        synchronized(lock) {
            activeController = controller
        }
    }

    fun detachController(controller: AudioEffectsController) {
        synchronized(lock) {
            if (activeController === controller) {
                activeController = null
            }
        }
    }

    fun attachCoordinator(coordinator: DspEngineCoordinator) {
        synchronized(lock) {
            activeCoordinator = coordinator
        }
    }

    fun detachCoordinator(coordinator: DspEngineCoordinator) {
        synchronized(lock) {
            if (activeCoordinator === coordinator) {
                activeCoordinator = null
            }
        }
    }

    fun dispatchSettings(settings: AudioEffectSettings) {
        val (coordinator, controller) = synchronized(lock) { activeCoordinator to activeController }
        if (coordinator != null) {
            coordinator.updateSettings(settings)
        } else {
            controller?.updateSettings(settings)
        }
    }

    fun dispatchLimiterEnabled(enabled: Boolean) {
        val coordinator = synchronized(lock) { activeCoordinator }
        coordinator?.updateLimiterEnabled(enabled)
    }

    fun dispatchDspMode(mode: DspProcessingMode) {
        val coordinator = synchronized(lock) { activeCoordinator }
        if (coordinator != null) {
            coordinator.setRequestedMode(mode)
        } else {
            DspRuntimeState.publishIdleModeSelection(mode)
        }
    }

    fun dispatchResamplerSettings(settings: ResamplerSettings) {
        val coordinator = synchronized(lock) { activeCoordinator }
        if (coordinator != null) {
            coordinator.updateResamplerSettings(settings)
        } else {
            DspRuntimeState.publishIdleResamplerSettings(settings)
        }
    }

    fun probeNativeStatus() {
        val coordinator = synchronized(lock) { activeCoordinator }
        if (coordinator != null) {
            coordinator.refreshNativeStatus()
        } else {
            DspRuntimeState.refreshIdleNativeStatus()
        }
    }

    fun syncProPeqState() {
        val controller = synchronized(lock) { activeController }
        controller?.resync()
    }
}
