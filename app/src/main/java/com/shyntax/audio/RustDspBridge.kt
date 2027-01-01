package com.shyntax.audio

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.log10

/**
 * Result of lazily attempting to load `libshyntax_rust_dsp.so`.
 */
sealed class NativeLoadStatus {
    /** Native library loaded successfully and JNI entry points are ready. */
    data object Available : NativeLoadStatus()

    /** Native library could not be loaded; callers must fall back to the Kotlin path. */
    data class Unavailable(val reason: String) : NativeLoadStatus()
}

/**
 * Equalizer mode wire codes — must stay in sync with `EqMode` in `rust-dsp/src/params.rs`.
 */
enum class RustEqMode(val code: Int) {
    GRAPHIC_31(0),
    GRAPHIC_10(1),
    PARAMETRIC(2)
}

/**
 * Biquad filter topology wire codes — must stay in sync with `FilterType` in `rust-dsp/src/biquad.rs`.
 */
enum class RustFilterType(val code: Int) {
    BYPASS(0),
    PEAKING(1),
    LOW_SHELF(2),
    HIGH_SHELF(3),
    LOW_PASS(4),
    HIGH_PASS(5),
    BAND_PASS(6),
    NOTCH(7),
    ALL_PASS(8);

    val isUnityAtZeroDb: Boolean
        get() = this == BYPASS || this == PEAKING || this == LOW_SHELF || this == HIGH_SHELF

    companion object {
        fun fromCode(code: Int): RustFilterType? = entries.firstOrNull { it.code == code }
    }
}

/**
 * Resampler quality tier wire codes — must stay in sync with `ResamplerQuality`
 * in `rust-dsp/src/resampler.rs` and the UI labels in `AudioOutputSettingsDialog.kt`.
 */
enum class RustResamplerQuality(
    val code: Int,
    val storageKey: String,
    val label: String
) {
    FAST(0, "Cepat", "Cepat"),
    BALANCED(1, "Seimbang", "Seimbang"),
    HIGH(2, "Tinggi", "Tinggi");

    companion object {
        val DEFAULT: RustResamplerQuality = BALANCED

        fun fromStorageKey(raw: String?): RustResamplerQuality {
            if (raw.isNullOrBlank()) return DEFAULT
            return entries.firstOrNull { it.storageKey.equals(raw.trim(), ignoreCase = true) }
                ?: DEFAULT
        }
    }
}

/**
 * Configuration of a single parametric EQ band in [RustDspParams].
 */
data class RustParametricBand(
    val filterType: RustFilterType = RustFilterType.PEAKING,
    val frequencyHz: Float,
    val gainDb: Float = 0f,
    val q: Float = 1f
)

/**
 * Complete atomic parameter snapshot sent to the Rust DSP engine over JNI (Snapshot V2).
 *
 * Includes EQ, Preamp, Bass Boost, Treble, Dynamic Loudness, Stereo Reverb,
 * Stereo Width/Balance, and Peak Limiter — all processed in Rust strictly
 * before the Peak Limiter and Post-DSP Meter.
 */
data class RustDspParams(
    val enabled: Boolean = true,
    val eqEnabled: Boolean = false,
    val eqMode: RustEqMode = RustEqMode.GRAPHIC_31,
    val preampDb: Float = 0f,
    val stereoWidth: Float = 0f,
    val stereoBalance: Float = 0f,
    val limiterEnabled: Boolean = false,
    val limiterCeiling: Float = RustDspBridge.DEFAULT_LIMITER_CEILING,
    val limiterReleaseMs: Float = RustDspBridge.DEFAULT_LIMITER_RELEASE_MS,
    val graphicGainsDb: List<Float> = DEFAULT_GRAPHIC_GAINS,
    val parametricBands: List<RustParametricBand> = DEFAULT_PARAMETRIC_BANDS,
    val bassBoost: Float = 0f,
    val trebleDb: Float = 0f,
    val loudnessMb: Float = 0f,
    val reverb: ReverbSettings = ReverbSettings(),
    val crossfeedPct: Float = 0f,
    val mono: Boolean = false,
    val ditherBits: Int = 0
) {
    companion object {
        val GRAPHIC_31_FREQUENCIES_HZ: FloatArray = floatArrayOf(
            20f, 25f, 31.5f, 40f, 50f, 63f, 80f, 100f, 125f, 160f,
            200f, 250f, 315f, 400f, 500f, 630f, 800f, 1000f, 1250f, 1600f,
            2000f, 2500f, 3150f, 4000f, 5000f, 6300f, 8000f, 10000f, 12500f, 16000f,
            20000f
        )

        val GRAPHIC_10_FREQUENCIES_HZ: FloatArray = floatArrayOf(
            31f, 62f, 125f, 250f, 500f, 1000f, 2000f, 4000f, 8000f, 16000f
        )

        val DEFAULT_GRAPHIC_GAINS: List<Float> = List(RustDspBridge.GRAPHIC_31_BAND_COUNT) { 0f }

        val DEFAULT_PARAMETRIC_BANDS: List<RustParametricBand> =
            AudioEffectSettings.DEFAULT_PARAMETRIC_FREQUENCIES.map { freq ->
                RustParametricBand(
                    filterType = RustFilterType.PEAKING,
                    frequencyHz = freq,
                    gainDb = 0f,
                    q = 1f
                )
            }

        /**
         * Maps the live UI [AudioEffectSettings] plus the independent limiter toggle
         * into a validated [RustDspParams] snapshot.
         *
         * Preserves the exact 10-band index mapping from `NativeEqEngine.applyGraphic`:
         * `values[(i * 30 / 9).coerceIn(0, 30)]` for `i in 0 until 10`.
         */
        fun fromAudioEffectSettings(
            settings: AudioEffectSettings,
            limiterEnabled: Boolean = false,
            enabled: Boolean = true,
            balance: Float = settings.balance
        ): RustDspParams {
            val safe = settings.normalized()
            val eqMode = when {
                safe.eqParametricActive -> RustEqMode.PARAMETRIC
                safe.eqBandCount == RustDspBridge.GRAPHIC_10_BAND_COUNT -> RustEqMode.GRAPHIC_10
                else -> RustEqMode.GRAPHIC_31
            }
            val graphicGains = if (eqMode == RustEqMode.GRAPHIC_10) {
                List(RustDspBridge.GRAPHIC_31_BAND_COUNT) { index ->
                    if (index < RustDspBridge.GRAPHIC_10_BAND_COUNT) {
                        val sourceIndex = (index * 30 / 9).coerceIn(0, 30)
                        safe.eqLevels.getOrElse(sourceIndex) { 0f }
                    } else {
                        0f
                    }
                }
            } else {
                List(RustDspBridge.GRAPHIC_31_BAND_COUNT) { index ->
                    safe.eqLevels.getOrElse(index) { 0f }
                }
            }
            val parametricBands = List(RustDspBridge.PARAMETRIC_BAND_COUNT) { index ->
                RustParametricBand(
                    filterType = safe.parametricFilterTypes[index],
                    frequencyHz = safe.parametricFrequencies[index],
                    gainDb = safe.parametricGains[index],
                    q = safe.parametricQs[index]
                )
            }
            val safeBalance = if (balance.isFinite()) {
                balance.coerceIn(RustDspBridge.MIN_STEREO_BALANCE, RustDspBridge.MAX_STEREO_BALANCE)
            } else {
                0f
            }
            return RustDspParams(
                enabled = enabled,
                eqEnabled = safe.eqEnabled,
                eqMode = eqMode,
                preampDb = safe.eqPreamp,
                stereoWidth = safe.width.coerceIn(0, 100) / 100f,
                stereoBalance = safeBalance,
                limiterEnabled = limiterEnabled,
                limiterCeiling = RustDspBridge.DEFAULT_LIMITER_CEILING,
                limiterReleaseMs = RustDspBridge.DEFAULT_LIMITER_RELEASE_MS,
                graphicGainsDb = graphicGains,
                parametricBands = parametricBands,
                bassBoost = safe.bass.coerceIn(0, 100) / 100f,
                trebleDb = safe.treble.coerceIn(-12, 12).toFloat(),
                loudnessMb = safe.loudness.coerceIn(0, 1000).toFloat(),
                reverb = safe.reverb,
                crossfeedPct = safe.crossfeed.toFloat(),
                mono = safe.mono,
                ditherBits = safe.ditherBits
            )
        }
    }
}

/**
 * Post-DSP meter readout decoded from the 40-byte V1 little-endian native meter payload.
 */
data class RustDspMeterSnapshot(
    val version: Int,
    val peakLinear: Float,
    val rmsLinear: Float,
    val peakDbfs: Float,
    val rmsDbfs: Float,
    val limiterMinGain: Float,
    val clippingSamples: Long,
    val sampleCount: Long
) {
    /** Maximum limiter attenuation observed since reset in dB (`0f` when unattenuated, negative when limiting). */
    val limiterGainReductionDb: Float
        get() = if (limiterMinGain.isFinite() && limiterMinGain > 0f && limiterMinGain < 1f) {
            20f * log10(limiterMinGain)
        } else {
            0f
        }
}

/**
 * Versioned little-endian binary codec for V2 parameter snapshots (276 bytes)
 * and V1 post-DSP meter readouts (40 bytes).
 *
 * Binary layout must match `rust-dsp/src/params.rs` and `rust-dsp/src/meter.rs`
 * byte-for-byte.
 */
object RustDspSnapshotCodec {

    fun isValid(params: RustDspParams): Boolean {
        if (!inRange(params.preampDb, RustDspBridge.MIN_GAIN_DB, RustDspBridge.MAX_GAIN_DB)) return false
        if (!inRange(params.stereoWidth, RustDspBridge.MIN_STEREO_WIDTH, RustDspBridge.MAX_STEREO_WIDTH)) return false
        if (!inRange(params.stereoBalance, RustDspBridge.MIN_STEREO_BALANCE, RustDspBridge.MAX_STEREO_BALANCE)) return false
        if (!inRange(params.limiterCeiling, RustDspBridge.MIN_LIMITER_CEILING, RustDspBridge.MAX_LIMITER_CEILING)) return false
        if (!inRange(params.limiterReleaseMs, RustDspBridge.MIN_LIMITER_RELEASE_MS, RustDspBridge.MAX_LIMITER_RELEASE_MS)) return false
        if (params.graphicGainsDb.size != RustDspBridge.GRAPHIC_31_BAND_COUNT) return false
        for (gain in params.graphicGainsDb) {
            if (!inRange(gain, RustDspBridge.MIN_GAIN_DB, RustDspBridge.MAX_GAIN_DB)) return false
        }
        if (params.parametricBands.size != RustDspBridge.PARAMETRIC_BAND_COUNT) return false
        for (band in params.parametricBands) {
            if (!inRange(band.frequencyHz, RustDspBridge.MIN_PARAM_FREQ_HZ, RustDspBridge.MAX_PARAM_FREQ_HZ)) return false
            if (!inRange(band.gainDb, RustDspBridge.MIN_GAIN_DB, RustDspBridge.MAX_GAIN_DB)) return false
            if (!inRange(band.q, RustDspBridge.MIN_PARAM_Q, RustDspBridge.MAX_PARAM_Q)) return false
        }
        if (!inRange(params.bassBoost, RustDspBridge.MIN_BASS_BOOST, RustDspBridge.MAX_BASS_BOOST)) return false
        if (!inRange(params.trebleDb, RustDspBridge.MIN_TREBLE_DB, RustDspBridge.MAX_TREBLE_DB)) return false
        if (!inRange(params.loudnessMb, RustDspBridge.MIN_LOUDNESS_MB, RustDspBridge.MAX_LOUDNESS_MB)) return false
        val rv = params.reverb
        if (!inRange(rv.damp, RustDspBridge.MIN_REVERB_KNOB, RustDspBridge.MAX_REVERB_KNOB)) return false
        if (!inRange(rv.filter, RustDspBridge.MIN_REVERB_KNOB, RustDspBridge.MAX_REVERB_KNOB)) return false
        if (!inRange(rv.decay, RustDspBridge.MIN_REVERB_KNOB, RustDspBridge.MAX_REVERB_KNOB)) return false
        if (!inRange(rv.preDelay, RustDspBridge.MIN_REVERB_KNOB, RustDspBridge.MAX_REVERB_KNOB)) return false
        if (!inRange(rv.preDelayMix, RustDspBridge.MIN_REVERB_KNOB, RustDspBridge.MAX_REVERB_KNOB)) return false
        if (!inRange(rv.size, RustDspBridge.MIN_REVERB_KNOB, RustDspBridge.MAX_REVERB_KNOB)) return false
        if (!inRange(rv.mix, RustDspBridge.MIN_REVERB_KNOB, RustDspBridge.MAX_REVERB_KNOB)) return false
        return true
    }

    /**
     * Validates and encodes [params] into a fresh 276-byte little-endian array,
     * or returns `null` if any field is non-finite or out of range.
     */
    fun encodeToByteArray(params: RustDspParams): ByteArray? {
        if (!isValid(params)) return null
        val bytes = ByteArray(RustDspBridge.SNAPSHOT_V2_BYTE_SIZE)
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        return if (encodeInto(params, buffer)) bytes else null
    }

    /**
     * Validates and encodes [params] into bytes `0..275` of [dest] in little-endian order.
     * Returns `false` without mutating [dest] if validation fails or capacity is too small.
     */
    fun encodeInto(params: RustDspParams, dest: ByteBuffer): Boolean {
        if (!isValid(params) || dest.capacity() < RustDspBridge.SNAPSHOT_V2_BYTE_SIZE) {
            return false
        }
        val view = if (dest.order() == ByteOrder.LITTLE_ENDIAN) {
            dest
        } else {
            dest.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        }
        var flags = 0
        if (params.enabled) flags = flags or RustDspBridge.FLAG_ENABLED
        if (params.eqEnabled) flags = flags or RustDspBridge.FLAG_EQ_ENABLED
        if (params.limiterEnabled) flags = flags or RustDspBridge.FLAG_LIMITER_ENABLED
        if (params.reverb.enabled) flags = flags or RustDspBridge.FLAG_REVERB_ENABLED

        view.putInt(0, RustDspBridge.SNAPSHOT_VERSION)
        view.putInt(4, flags)
        view.putInt(8, params.eqMode.code)
        view.putFloat(12, normalizeZero(params.preampDb))
        view.putFloat(16, normalizeZero(params.stereoWidth))
        view.putFloat(20, normalizeZero(params.stereoBalance))
        view.putFloat(24, params.limiterCeiling)
        view.putFloat(28, params.limiterReleaseMs)

        for (i in 0 until RustDspBridge.GRAPHIC_31_BAND_COUNT) {
            view.putFloat(32 + i * 4, normalizeZero(params.graphicGainsDb[i]))
        }
        for (i in 0 until RustDspBridge.PARAMETRIC_BAND_COUNT) {
            val band = params.parametricBands[i]
            val base = 156 + i * 16
            val v2Code = if (band.filterType.code <= 5) band.filterType.code else RustFilterType.PEAKING.code
            view.putInt(base, v2Code)
            view.putFloat(base + 4, band.frequencyHz)
            view.putFloat(base + 8, normalizeZero(band.gainDb))
            view.putFloat(base + 12, band.q)
        }

        view.putFloat(236, normalizeZero(params.bassBoost))
        view.putFloat(240, normalizeZero(params.trebleDb))
        view.putFloat(244, normalizeZero(params.loudnessMb))
        view.putFloat(248, normalizeZero(params.reverb.damp))
        view.putFloat(252, normalizeZero(params.reverb.filter))
        view.putFloat(256, normalizeZero(params.reverb.decay))
        view.putFloat(260, normalizeZero(params.reverb.preDelay))
        view.putFloat(264, normalizeZero(params.reverb.preDelayMix))
        view.putFloat(268, normalizeZero(params.reverb.size))
        view.putFloat(272, normalizeZero(params.reverb.mix))
        return true
    }

    /**
     * Decodes a 40-byte V1 little-endian meter snapshot starting at offset 0 of [buffer].
     * Returns `null` if the buffer is too small or the version does not match [RustDspBridge.METER_VERSION].
     */
    fun decodeMeter(buffer: ByteBuffer): RustDspMeterSnapshot? {
        if (buffer.capacity() < RustDspBridge.METER_V1_BYTE_SIZE) return null
        val view = if (buffer.order() == ByteOrder.LITTLE_ENDIAN) {
            buffer
        } else {
            buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        }
        val version = view.getInt(0)
        if (version != RustDspBridge.METER_VERSION) return null
        return RustDspMeterSnapshot(
            version = version,
            peakLinear = view.getFloat(4),
            rmsLinear = view.getFloat(8),
            peakDbfs = view.getFloat(12),
            rmsDbfs = view.getFloat(16),
            limiterMinGain = view.getFloat(20),
            clippingSamples = view.getLong(24),
            sampleCount = view.getLong(32)
        )
    }

    fun decodeMeter(bytes: ByteArray): RustDspMeterSnapshot? {
        if (bytes.size < RustDspBridge.METER_V1_BYTE_SIZE) return null
        return decodeMeter(ByteBuffer.wrap(bytes))
    }

    private fun inRange(value: Float, min: Float, max: Float): Boolean =
        value.isFinite() && value >= min && value <= max

    private fun normalizeZero(value: Float): Float = if (value == 0f) 0f else value
}

/**
 * Internal abstraction over the JNI entry points so [RustDspEngine] lifecycle
 * and validation contracts can be tested on a pure JVM without `.so` binaries.
 */
internal interface RustDspBackend {
    fun create(sampleRate: Int, channels: Int): Long
    fun setEnabled(handle: Long, enabled: Boolean): Int
    fun setGain(handle: Long, gain: Float): Int
    fun setAudiophileOptions(handle: Long, crossfeedPct: Float, mono: Boolean, ditherBits: Int): Int =
        RustDspBridge.STATUS_OK
    fun applyProExtension(handle: Long, payload: ByteBuffer, byteLength: Int): Int =
        RustDspBridge.STATUS_OK
    fun applyBeta12Extension(handle: Long, payload: ByteBuffer, byteLength: Int): Int =
        RustDspBridge.STATUS_OK
    fun loadConvolverIr(handle: Long, irSamples: FloatArray, irChannels: Int, irSampleRate: Int): Int =
        RustDspBridge.STATUS_OK
    fun clearConvolverIr(handle: Long): Int = RustDspBridge.STATUS_OK
    fun startCrossfadeTail(handle: Long, interleavedTail: FloatArray): Int = RustDspBridge.STATUS_OK
    fun clearCrossfadeTail(handle: Long): Int = RustDspBridge.STATUS_OK
    fun applySnapshot(handle: Long, snapshot: ByteBuffer, byteLength: Int): Int
    fun readMeter(handle: Long, outBuffer: ByteBuffer, byteLength: Int): Int
    fun readStudioMeter(handle: Long, outValues: FloatArray): Int =
        RustDspBridge.STATUS_NATIVE_UNAVAILABLE
    fun resetMeter(handle: Long): Int
    fun resetState(handle: Long): Int
    fun process(handle: Long, buffer: ByteBuffer, sampleCount: Int): Int
    fun destroy(handle: Long)
}

/**
 * Internal abstraction over the resampler JNI entry points so [RustResamplerEngine]
 * and [ShyntaxResamplerProcessor] fallback/lifecycle contracts can be tested
 * deterministically on a pure JVM without `.so` binaries.
 */
internal interface RustResamplerBackend {
    fun create(inputRate: Int, outputRate: Int, channels: Int, qualityCode: Int): Long
    fun latencyInputFrames(handle: Long): Int
    fun maxOutputFrames(handle: Long, inputFrames: Int): Int
    fun drainOutputFrames(handle: Long): Int
    fun reset(handle: Long): Int
    fun process(
        handle: Long,
        inputBuffer: ByteBuffer,
        inputFrames: Int,
        outputBuffer: ByteBuffer,
        maxOutputFrames: Int
    ): Int
    fun drain(
        handle: Long,
        outputBuffer: ByteBuffer,
        maxOutputFrames: Int
    ): Int
    fun destroy(handle: Long)
}

/**
 * Thread-safe, one-shot lazy native library loader that converts linkage and
 * security failures into an honest [NativeLoadStatus.Unavailable] value.
 */
internal class NativeLibraryLoader(
    private val loadAction: () -> Unit
) {
    private val loadResult: NativeLoadStatus by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        try {
            loadAction()
            NativeLoadStatus.Available
        } catch (e: UnsatisfiedLinkError) {
            NativeLoadStatus.Unavailable(formatReason("UnsatisfiedLinkError", e.message))
        } catch (e: LinkageError) {
            val kind = e.javaClass.simpleName.ifEmpty { "LinkageError" }
            NativeLoadStatus.Unavailable(formatReason(kind, e.message))
        } catch (e: SecurityException) {
            NativeLoadStatus.Unavailable(formatReason("SecurityException", e.message))
        }
    }

    fun status(): NativeLoadStatus = loadResult

    fun isAvailable(): Boolean = loadResult is NativeLoadStatus.Available

    private fun formatReason(kind: String, message: String?): String {
        val detail = message?.trim().orEmpty()
        return if (detail.isEmpty()) kind else "$kind: $detail"
    }
}

/**
 * Safe Kotlin wrapper around a native Rust DSP engine handle.
 *
 * Lifetime & lock-free threading contract (Stage 4):
 * - Replaces Stage 3's `synchronized(lock)` with a lock-free atomic handle-pinning
 *   state ([callState]: bit 31 = closed flag, bits 0..30 = in-flight call count)
 *   plus [AtomicLong] ownership of the raw pointer.
 * - The Media3 audio thread owns all mutating DSP calls ([applyParams], [process],
 *   [resetState], [readMeter], [resetMeter]) while UI/controller threads publish
 *   updates solely through [DspParameterMailbox] (`AtomicReference` + version).
 *   Therefore the audio thread never blocks on any mutex or waits on UI threads.
 * - [close] may be called concurrently or repeatedly from any thread: it sets the
 *   closed bit atomically and destroys the native handle exactly once, deferring
 *   `nativeDestroy` until any in-flight call exits so use-after-free is impossible.
 * - Any operation called after [close] returns [RustDspBridge.STATUS_INVALID_HANDLE]
 *   (or `null` for [readMeter]) without touching the stale native handle.
 * - [process] operates on interleaved Float32 samples in native byte order
 *   starting at byte offset 0 of a direct [ByteBuffer] (matching JNI
 *   `GetDirectBufferAddress`). Pass `buffer.slice()` if processing from a
 *   non-zero position.
 */
class RustDspEngine internal constructor(
    handle: Long,
    val sampleRate: Int,
    val channels: Int,
    private val backend: RustDspBackend
) : AutoCloseable {

    private val nativeHandle = AtomicLong(handle)
    private val callState = AtomicInteger(if (handle == 0L) CLOSED_BIT else 0)
    private val snapshotBuffer: ByteBuffer =
        ByteBuffer.allocateDirect(RustDspBridge.SNAPSHOT_V2_BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN)
    private val proExtBuffer: ByteBuffer =
        ByteBuffer.allocateDirect(ProDspExtensionCodec.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN)
    private val beta12ExtBuffer: ByteBuffer =
        ByteBuffer.allocateDirect(Beta12ExtensionCodec.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN)
    private val meterBuffer: ByteBuffer =
        ByteBuffer.allocateDirect(RustDspBridge.METER_V1_BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN)

    val isClosed: Boolean
        get() = (callState.get() and CLOSED_BIT) != 0 || nativeHandle.get() == 0L

    fun setEnabled(enabled: Boolean): Int {
        return withPinnedHandle(RustDspBridge.STATUS_INVALID_HANDLE) { handle ->
            try {
                backend.setEnabled(handle, enabled)
            } catch (_: LinkageError) {
                RustDspBridge.STATUS_NATIVE_UNAVAILABLE
            }
        }
    }

    fun setGain(gain: Float): Int {
        if (isClosed) return RustDspBridge.STATUS_INVALID_HANDLE
        if (!gain.isFinite() || gain < RustDspBridge.MIN_GAIN || gain > RustDspBridge.MAX_GAIN) {
            return RustDspBridge.STATUS_INVALID_GAIN
        }
        return withPinnedHandle(RustDspBridge.STATUS_INVALID_HANDLE) { handle ->
            try {
                backend.setGain(handle, gain)
            } catch (_: LinkageError) {
                RustDspBridge.STATUS_NATIVE_UNAVAILABLE
            }
        }
    }

    /**
     * Validates, encodes into the reusable direct snapshot buffer (zero allocation),
     * and atomically applies a full [RustDspParams] snapshot.
     */
    fun applyParams(params: RustDspParams): Int {
        if (isClosed) return RustDspBridge.STATUS_INVALID_HANDLE
        if (!RustDspSnapshotCodec.isValid(params)) return RustDspBridge.STATUS_INVALID_SNAPSHOT
        return withPinnedHandle(RustDspBridge.STATUS_INVALID_HANDLE) { handle ->
            if (!RustDspSnapshotCodec.encodeInto(params, snapshotBuffer)) {
                RustDspBridge.STATUS_INVALID_SNAPSHOT
            } else {
                try {
                    val snapStatus = backend.applySnapshot(handle, snapshotBuffer, RustDspBridge.SNAPSHOT_V2_BYTE_SIZE)
                    if (snapStatus == RustDspBridge.STATUS_OK) {
                        backend.setAudiophileOptions(handle, params.crossfeedPct, params.mono, params.ditherBits)
                    } else {
                        snapStatus
                    }
                } catch (_: LinkageError) {
                    RustDspBridge.STATUS_NATIVE_UNAVAILABLE
                }
            }
        }
    }

    /**
     * Encodes and atomically applies both the 292-byte Pro DSP Extension V1 sideband
     * and the 56-byte Beta.12 Extension V2 sideband (Convolver FIR, Dual-Mono/Mid-Side PEQ,
     * Tube/Tape Harmonic Warmth, F-Weighted Dither).
     */
    fun applyProExtension(settings: ProDspSettings): Int {
        if (isClosed) return RustDspBridge.STATUS_INVALID_HANDLE
        return withPinnedHandle(RustDspBridge.STATUS_INVALID_HANDLE) { handle ->
            if (!ProDspExtensionCodec.encodeInto(settings, proExtBuffer)) {
                RustDspBridge.STATUS_INVALID_SNAPSHOT
            } else {
                try {
                    val statusV1 = backend.applyProExtension(handle, proExtBuffer, ProDspExtensionCodec.BYTE_SIZE)
                    if (statusV1 != RustDspBridge.STATUS_OK) {
                        statusV1
                    } else if (!Beta12ExtensionCodec.encodeInto(settings, beta12ExtBuffer)) {
                        RustDspBridge.STATUS_INVALID_SNAPSHOT
                    } else {
                        backend.applyBeta12Extension(handle, beta12ExtBuffer, Beta12ExtensionCodec.BYTE_SIZE)
                    }
                } catch (_: LinkageError) {
                    RustDspBridge.STATUS_NATIVE_UNAVAILABLE
                }
            }
        }
    }

    fun loadConvolverIr(samples: FloatArray, irChannels: Int, irSampleRate: Int): Int {
        if (isClosed) return RustDspBridge.STATUS_INVALID_HANDLE
        if (samples.isEmpty() || irChannels !in 1..2 || irSampleRate !in 8_000..384_000) {
            return RustDspBridge.STATUS_INVALID_SNAPSHOT
        }
        return withPinnedHandle(RustDspBridge.STATUS_INVALID_HANDLE) { handle ->
            try {
                backend.loadConvolverIr(handle, samples, irChannels, irSampleRate)
            } catch (_: LinkageError) {
                RustDspBridge.STATUS_NATIVE_UNAVAILABLE
            }
        }
    }

    fun clearConvolverIr(): Int {
        if (isClosed) return RustDspBridge.STATUS_INVALID_HANDLE
        return withPinnedHandle(RustDspBridge.STATUS_INVALID_HANDLE) { handle ->
            try {
                backend.clearConvolverIr(handle)
            } catch (_: LinkageError) {
                RustDspBridge.STATUS_NATIVE_UNAVAILABLE
            }
        }
    }

    fun startCrossfadeTail(interleavedTail: FloatArray): Int {
        if (isClosed) return RustDspBridge.STATUS_INVALID_HANDLE
        if (interleavedTail.isEmpty()) return RustDspBridge.STATUS_INVALID_SNAPSHOT
        return withPinnedHandle(RustDspBridge.STATUS_INVALID_HANDLE) { handle ->
            try {
                backend.startCrossfadeTail(handle, interleavedTail)
            } catch (_: LinkageError) {
                RustDspBridge.STATUS_NATIVE_UNAVAILABLE
            }
        }
    }

    fun clearCrossfadeTail(): Int {
        if (isClosed) return RustDspBridge.STATUS_INVALID_HANDLE
        return withPinnedHandle(RustDspBridge.STATUS_INVALID_HANDLE) { handle ->
            try {
                backend.clearCrossfadeTail(handle)
            } catch (_: LinkageError) {
                RustDspBridge.STATUS_NATIVE_UNAVAILABLE
            }
        }
    }

    /**
     * Applies a raw pre-encoded direct [ByteBuffer] snapshot (V2, 276 bytes).
     */
    fun applySnapshot(buffer: ByteBuffer?, byteLength: Int): Int {
        if (isClosed) return RustDspBridge.STATUS_INVALID_HANDLE
        if (buffer == null) return RustDspBridge.STATUS_NULL_BUFFER
        if (!buffer.isDirect) return RustDspBridge.STATUS_NOT_DIRECT_BUFFER
        if (byteLength != RustDspBridge.SNAPSHOT_V2_BYTE_SIZE) {
            return RustDspBridge.STATUS_INVALID_SNAPSHOT
        }
        if (buffer.capacity() < byteLength) return RustDspBridge.STATUS_BUFFER_TOO_SMALL
        return withPinnedHandle(RustDspBridge.STATUS_INVALID_HANDLE) { handle ->
            try {
                backend.applySnapshot(handle, buffer, byteLength)
            } catch (_: LinkageError) {
                RustDspBridge.STATUS_NATIVE_UNAVAILABLE
            }
        }
    }

    /**
     * Reads the current post-DSP meter snapshot, or returns `null` if the engine
     * is closed, native linkage is unavailable, or decoding fails.
     */
    fun readMeter(): RustDspMeterSnapshot? {
        return withPinnedHandle(null) { handle ->
            val status = try {
                backend.readMeter(handle, meterBuffer, RustDspBridge.METER_V1_BYTE_SIZE)
            } catch (_: LinkageError) {
                RustDspBridge.STATUS_NATIVE_UNAVAILABLE
            }
            if (status == RustDspBridge.STATUS_OK) {
                RustDspSnapshotCodec.decodeMeter(meterBuffer)
            } else {
                null
            }
        }
    }

    /**
     * Reads live studio telemetry (True Peak dBTP, LUFS-S, LUFS-M, Multiband GR x3, Limiter GR,
     * Fine Volume dB) into caller-provided [scratch] (`size >= 8`) without allocating on hot paths.
     */
    fun readStudioMeter(scratch: FloatArray): StudioMeterSnapshot? {
        if (scratch.size < StudioMeterSnapshot.FLOAT_COUNT) return null
        return withPinnedHandle(null) { handle ->
            val status = try {
                backend.readStudioMeter(handle, scratch)
            } catch (_: LinkageError) {
                RustDspBridge.STATUS_NATIVE_UNAVAILABLE
            }
            if (status == RustDspBridge.STATUS_OK) {
                StudioMeterSnapshot.fromFloatArray(scratch)
            } else {
                null
            }
        }
    }

    /**
     * Resets post-DSP meter accumulators (peak, RMS, clipping count, limiter min gain).
     */
    fun resetMeter(): Int {
        return withPinnedHandle(RustDspBridge.STATUS_INVALID_HANDLE) { handle ->
            try {
                backend.resetMeter(handle)
            } catch (_: LinkageError) {
                RustDspBridge.STATUS_NATIVE_UNAVAILABLE
            }
        }
    }

    /**
     * Clears filter delay lines, resets limiter/meter, and snaps smoothers to targets.
     */
    fun resetState(): Int {
        return withPinnedHandle(RustDspBridge.STATUS_INVALID_HANDLE) { handle ->
            try {
                backend.resetState(handle)
            } catch (_: LinkageError) {
                RustDspBridge.STATUS_NATIVE_UNAVAILABLE
            }
        }
    }

    /**
     * Processes [sampleCount] interleaved Float32 samples in-place starting at
     * byte offset 0 of [buffer]. Lock-free and allocation-free.
     */
    fun process(buffer: ByteBuffer?, sampleCount: Int): Int {
        if (isClosed) return RustDspBridge.STATUS_INVALID_HANDLE
        if (sampleCount < 0) return RustDspBridge.STATUS_INVALID_SAMPLE_COUNT
        if (buffer == null) return RustDspBridge.STATUS_NULL_BUFFER
        if (!buffer.isDirect) return RustDspBridge.STATUS_NOT_DIRECT_BUFFER

        val requiredBytes = sampleCount.toLong() * RustDspBridge.FLOAT_BYTE_SIZE
        if (requiredBytes > buffer.capacity().toLong()) {
            return RustDspBridge.STATUS_BUFFER_TOO_SMALL
        }
        if (sampleCount > 0 && sampleCount % channels != 0) {
            return RustDspBridge.STATUS_UNALIGNED_FRAME_COUNT
        }

        return withPinnedHandle(RustDspBridge.STATUS_INVALID_HANDLE) { handle ->
            if (sampleCount == 0) {
                RustDspBridge.STATUS_OK
            } else {
                try {
                    backend.process(handle, buffer, sampleCount)
                } catch (_: LinkageError) {
                    RustDspBridge.STATUS_NATIVE_UNAVAILABLE
                }
            }
        }
    }

    override fun close() {
        while (true) {
            val state = callState.get()
            if ((state and CLOSED_BIT) != 0) {
                if (state == CLOSED_BIT) {
                    destroyHandleOnce()
                }
                return
            }
            val next = state or CLOSED_BIT
            if (callState.compareAndSet(state, next)) {
                if (next == CLOSED_BIT) {
                    destroyHandleOnce()
                }
                return
            }
        }
    }

    private inline fun <T> withPinnedHandle(closedResult: T, block: (Long) -> T): T {
        while (true) {
            val state = callState.get()
            if ((state and CLOSED_BIT) != 0) {
                return closedResult
            }
            val next = state + 1
            if ((next and CLOSED_BIT) != 0) {
                return closedResult
            }
            if (callState.compareAndSet(state, next)) {
                break
            }
        }
        try {
            val handle = nativeHandle.get()
            if (handle == 0L) return closedResult
            return block(handle)
        } finally {
            val after = callState.decrementAndGet()
            if (after == CLOSED_BIT) {
                destroyHandleOnce()
            }
        }
    }

    private fun destroyHandleOnce() {
        val handle = nativeHandle.getAndSet(0L)
        if (handle != 0L) {
            try {
                backend.destroy(handle)
            } catch (_: LinkageError) {
                // Defensively avoid throwing during close if native linkage is missing.
            }
        }
    }

    private companion object {
        const val CLOSED_BIT = Int.MIN_VALUE
    }
}

/**
 * Safe, lock-free Kotlin wrapper around a native stateful Rust polyphase resampler handle.
 *
 * Uses the same atomic handle-pinning contract as [RustDspEngine]:
 * - Zero locks on the Media3 audio thread.
 * - Zero heap allocations in [process], [drain], [reset], [maxOutputFrames], or [drainOutputFrames].
 * - Idempotent thread-safe [close] that defers `nativeResamplerDestroy` until any
 *   in-flight native call completes.
 */
class RustResamplerEngine internal constructor(
    handle: Long,
    val inputRate: Int,
    val outputRate: Int,
    val channels: Int,
    val quality: RustResamplerQuality,
    private val backend: RustResamplerBackend
) : AutoCloseable {

    private val nativeHandle = AtomicLong(handle)
    private val callState = AtomicInteger(if (handle == 0L) CLOSED_BIT else 0)

    val isClosed: Boolean
        get() = (callState.get() and CLOSED_BIT) != 0 || nativeHandle.get() == 0L

    /** Algorithmic lookahead latency in input frames (`>= 0`), or negative status code. */
    fun latencyInputFrames(): Int {
        return withPinnedHandle(RustDspBridge.STATUS_INVALID_HANDLE) { handle ->
            try {
                backend.latencyInputFrames(handle)
            } catch (_: LinkageError) {
                RustDspBridge.STATUS_NATIVE_UNAVAILABLE
            }
        }
    }

    /** Exact number of output frames [process] will write for [inputFrames], or `< 0` on error. */
    fun maxOutputFrames(inputFrames: Int): Int {
        if (isClosed) return RustDspBridge.STATUS_INVALID_HANDLE
        if (inputFrames < 0) return RustDspBridge.STATUS_INVALID_SAMPLE_COUNT
        if (inputFrames == 0) return 0
        return withPinnedHandle(RustDspBridge.STATUS_INVALID_HANDLE) { handle ->
            try {
                backend.maxOutputFrames(handle, inputFrames)
            } catch (_: LinkageError) {
                RustDspBridge.STATUS_NATIVE_UNAVAILABLE
            }
        }
    }

    /** Exact number of remaining output frames [drain] will write at EOS, or `< 0` on error. */
    fun drainOutputFrames(): Int {
        return withPinnedHandle(RustDspBridge.STATUS_INVALID_HANDLE) { handle ->
            try {
                backend.drainOutputFrames(handle)
            } catch (_: LinkageError) {
                RustDspBridge.STATUS_NATIVE_UNAVAILABLE
            }
        }
    }

    /** Clears FIR history and resets rational phase accumulator cleanly for flush/seek. */
    fun reset(): Int {
        return withPinnedHandle(RustDspBridge.STATUS_INVALID_HANDLE) { handle ->
            try {
                backend.reset(handle)
            } catch (_: LinkageError) {
                RustDspBridge.STATUS_NATIVE_UNAVAILABLE
            }
        }
    }

    /**
     * Resamples [inputFrames] interleaved native-order Float32 frames from offset 0 of
     * [inputBuffer] into offset 0 of [outputBuffer].
     *
     * Returns `>= 0` (number of output frames written) or `< 0` (status error code).
     */
    fun process(
        inputBuffer: ByteBuffer?,
        inputFrames: Int,
        outputBuffer: ByteBuffer?,
        maxOutputFrames: Int
    ): Int {
        if (isClosed) return RustDspBridge.STATUS_INVALID_HANDLE
        if (inputFrames < 0 || maxOutputFrames < 0) return RustDspBridge.STATUS_INVALID_SAMPLE_COUNT
        if (inputFrames == 0) return 0
        if (inputBuffer == null) return RustDspBridge.STATUS_NULL_BUFFER
        if (!inputBuffer.isDirect) return RustDspBridge.STATUS_NOT_DIRECT_BUFFER

        val frameBytes = channels.toLong() * RustDspBridge.FLOAT_BYTE_SIZE
        val requiredInBytes = inputFrames.toLong() * frameBytes
        if (requiredInBytes > inputBuffer.capacity().toLong()) {
            return RustDspBridge.STATUS_BUFFER_TOO_SMALL
        }
        val effectiveOutBuf = if (maxOutputFrames == 0) {
            outputBuffer ?: EMPTY_DIRECT_BUFFER
        } else {
            if (outputBuffer == null) return RustDspBridge.STATUS_NULL_BUFFER
            if (!outputBuffer.isDirect) return RustDspBridge.STATUS_NOT_DIRECT_BUFFER
            val requiredOutBytes = maxOutputFrames.toLong() * frameBytes
            if (requiredOutBytes > outputBuffer.capacity().toLong()) {
                return RustDspBridge.STATUS_BUFFER_TOO_SMALL
            }
            outputBuffer
        }

        return withPinnedHandle(RustDspBridge.STATUS_INVALID_HANDLE) { handle ->
            try {
                backend.process(handle, inputBuffer, inputFrames, effectiveOutBuf, maxOutputFrames)
            } catch (_: LinkageError) {
                RustDspBridge.STATUS_NATIVE_UNAVAILABLE
            }
        }
    }

    /**
     * Flushes the EOS lookahead tail into offset 0 of [outputBuffer].
     * Returns `>= 0` (output frames written) or `< 0` (status error code).
     */
    fun drain(outputBuffer: ByteBuffer?, maxOutputFrames: Int): Int {
        if (isClosed) return RustDspBridge.STATUS_INVALID_HANDLE
        if (maxOutputFrames < 0) return RustDspBridge.STATUS_INVALID_SAMPLE_COUNT
        val frameBytes = channels.toLong() * RustDspBridge.FLOAT_BYTE_SIZE
        val effectiveOutBuf = if (maxOutputFrames == 0) {
            outputBuffer ?: EMPTY_DIRECT_BUFFER
        } else {
            if (outputBuffer == null) return RustDspBridge.STATUS_NULL_BUFFER
            if (!outputBuffer.isDirect) return RustDspBridge.STATUS_NOT_DIRECT_BUFFER
            val requiredOutBytes = maxOutputFrames.toLong() * frameBytes
            if (requiredOutBytes > outputBuffer.capacity().toLong()) {
                return RustDspBridge.STATUS_BUFFER_TOO_SMALL
            }
            outputBuffer
        }

        return withPinnedHandle(RustDspBridge.STATUS_INVALID_HANDLE) { handle ->
            try {
                backend.drain(handle, effectiveOutBuf, maxOutputFrames)
            } catch (_: LinkageError) {
                RustDspBridge.STATUS_NATIVE_UNAVAILABLE
            }
        }
    }

    override fun close() {
        while (true) {
            val state = callState.get()
            if ((state and CLOSED_BIT) != 0) {
                if (state == CLOSED_BIT) {
                    destroyHandleOnce()
                }
                return
            }
            val next = state or CLOSED_BIT
            if (callState.compareAndSet(state, next)) {
                if (next == CLOSED_BIT) {
                    destroyHandleOnce()
                }
                return
            }
        }
    }

    private inline fun <T> withPinnedHandle(closedResult: T, block: (Long) -> T): T {
        while (true) {
            val state = callState.get()
            if ((state and CLOSED_BIT) != 0) {
                return closedResult
            }
            val next = state + 1
            if ((next and CLOSED_BIT) != 0) {
                return closedResult
            }
            if (callState.compareAndSet(state, next)) {
                break
            }
        }
        try {
            val handle = nativeHandle.get()
            if (handle == 0L) return closedResult
            return block(handle)
        } finally {
            val after = callState.decrementAndGet()
            if (after == CLOSED_BIT) {
                destroyHandleOnce()
            }
        }
    }

    private fun destroyHandleOnce() {
        val handle = nativeHandle.getAndSet(0L)
        if (handle != 0L) {
            try {
                backend.destroy(handle)
            } catch (_: LinkageError) {
                // Defensively avoid throwing during close if native linkage is missing.
            }
        }
    }

    private companion object {
        const val CLOSED_BIT = Int.MIN_VALUE
        val EMPTY_DIRECT_BUFFER: ByteBuffer = ByteBuffer.allocateDirect(0)
    }
}

/**
 * JNI bridge for the Shyntax Audio 2.0 Rust DSP engine (`libshyntax_rust_dsp.so`).
 *
 * Wired into active Media3 playback via [RustDspAudioProcessor] and [DspEngineCoordinator]
 * (Stage 4): when the native library is absent (non-arm64 devices, JVM unit tests,
 * or stripped builds), [status] reports [NativeLoadStatus.Unavailable] and
 * [createEngine] returns `null` without throwing or touching any `external` method
 * so the existing Kotlin/Android audio path takes over automatically.
 */
object RustDspBridge {

    const val LIBRARY_NAME = "shyntax_rust_dsp"

    // Status codes — must stay in sync with rust-dsp/src/engine.rs.
    const val STATUS_OK = 0
    const val STATUS_INVALID_HANDLE = -1
    const val STATUS_INVALID_CONFIG = -2
    const val STATUS_INVALID_GAIN = -3
    const val STATUS_NULL_BUFFER = -4
    const val STATUS_NOT_DIRECT_BUFFER = -5
    const val STATUS_INVALID_SAMPLE_COUNT = -6
    const val STATUS_BUFFER_TOO_SMALL = -7
    const val STATUS_UNALIGNED_FRAME_COUNT = -8
    const val STATUS_NATIVE_UNAVAILABLE = -9
    const val STATUS_INTERNAL_PANIC = -10
    const val STATUS_INVALID_SNAPSHOT = -11

    // Engine bounds — must stay in sync with rust-dsp/src/engine.rs & params.rs.
    const val MIN_SAMPLE_RATE = 8_000
    const val MAX_SAMPLE_RATE = 384_000
    const val MIN_CHANNELS = 1
    const val MAX_CHANNELS = 8
    const val MIN_GAIN = 0.0f
    const val MAX_GAIN = 4.0f
    internal const val FLOAT_BYTE_SIZE = 4L

    // Snapshot & meter wire contract — must stay in sync with rust-dsp/src/params.rs & meter.rs.
    const val SNAPSHOT_VERSION = 2
    const val SNAPSHOT_V2_BYTE_SIZE = 276
    const val SNAPSHOT_V1_BYTE_SIZE = 236
    const val METER_VERSION = 1
    const val METER_V1_BYTE_SIZE = 40
    const val FLAG_ENABLED = 1 shl 0
    const val FLAG_EQ_ENABLED = 1 shl 1
    const val FLAG_LIMITER_ENABLED = 1 shl 2
    const val FLAG_REVERB_ENABLED = 1 shl 3

    const val GRAPHIC_31_BAND_COUNT = 31
    const val GRAPHIC_10_BAND_COUNT = 10
    const val PARAMETRIC_BAND_COUNT = 5

    const val MIN_GAIN_DB = -12.0f
    const val MAX_GAIN_DB = 12.0f
    const val MIN_PARAM_FREQ_HZ = 20.0f
    const val MAX_PARAM_FREQ_HZ = 20_000.0f
    const val MIN_PARAM_Q = 0.3f
    const val MAX_PARAM_Q = 4.0f
    const val MIN_STEREO_WIDTH = 0.0f
    const val MAX_STEREO_WIDTH = 1.0f
    const val MIN_STEREO_BALANCE = -1.0f
    const val MAX_STEREO_BALANCE = 1.0f
    const val MIN_BASS_BOOST = 0.0f
    const val MAX_BASS_BOOST = 1.0f
    const val MIN_TREBLE_DB = -12.0f
    const val MAX_TREBLE_DB = 12.0f
    const val MIN_LOUDNESS_MB = 0.0f
    const val MAX_LOUDNESS_MB = 1_000.0f
    const val MIN_REVERB_KNOB = 0.0f
    const val MAX_REVERB_KNOB = 1.0f
    const val DEFAULT_LIMITER_CEILING = 0.8912509f
    const val MIN_LIMITER_CEILING = 0.1f
    const val MAX_LIMITER_CEILING = 1.0f
    const val DEFAULT_LIMITER_RELEASE_MS = 50.0f
    const val MIN_LIMITER_RELEASE_MS = 5.0f
    const val MAX_LIMITER_RELEASE_MS = 500.0f

    private val loader = NativeLibraryLoader {
        System.loadLibrary(LIBRARY_NAME)
    }

    private val jniBackend: RustDspBackend = object : RustDspBackend {
        override fun create(sampleRate: Int, channels: Int): Long =
            nativeCreate(sampleRate, channels)

        override fun setEnabled(handle: Long, enabled: Boolean): Int =
            nativeSetEnabled(handle, enabled)

        override fun setGain(handle: Long, gain: Float): Int =
            nativeSetGain(handle, gain)

        override fun setAudiophileOptions(
            handle: Long,
            crossfeedPct: Float,
            mono: Boolean,
            ditherBits: Int
        ): Int = nativeSetAudiophileOptions(handle, crossfeedPct, mono, ditherBits)

        override fun applyProExtension(handle: Long, payload: ByteBuffer, byteLength: Int): Int =
            nativeApplyProExtension(handle, payload, byteLength)

        override fun applyBeta12Extension(handle: Long, payload: ByteBuffer, byteLength: Int): Int =
            nativeApplyBeta12Extension(handle, payload, byteLength)

        override fun loadConvolverIr(handle: Long, irSamples: FloatArray, irChannels: Int, irSampleRate: Int): Int =
            nativeLoadConvolverIr(handle, irSamples, irChannels, irSampleRate)

        override fun clearConvolverIr(handle: Long): Int =
            nativeClearConvolverIr(handle)

        override fun startCrossfadeTail(handle: Long, interleavedTail: FloatArray): Int =
            nativeStartCrossfadeTail(handle, interleavedTail)

        override fun clearCrossfadeTail(handle: Long): Int =
            nativeClearCrossfadeTail(handle)

        override fun applySnapshot(handle: Long, snapshot: ByteBuffer, byteLength: Int): Int =
            nativeApplySnapshot(handle, snapshot, byteLength)

        override fun readMeter(handle: Long, outBuffer: ByteBuffer, byteLength: Int): Int =
            nativeReadMeter(handle, outBuffer, byteLength)

        override fun readStudioMeter(handle: Long, outValues: FloatArray): Int =
            nativeReadStudioMeter(handle, outValues)

        override fun resetMeter(handle: Long): Int =
            nativeResetMeter(handle)

        override fun resetState(handle: Long): Int =
            nativeResetState(handle)

        override fun process(handle: Long, buffer: ByteBuffer, sampleCount: Int): Int =
            nativeProcess(handle, buffer, sampleCount)

        override fun destroy(handle: Long) =
            nativeDestroy(handle)
    }

    private val resamplerJniBackend: RustResamplerBackend = object : RustResamplerBackend {
        override fun create(
            inputRate: Int,
            outputRate: Int,
            channels: Int,
            qualityCode: Int
        ): Long = nativeResamplerCreate(inputRate, outputRate, channels, qualityCode)

        override fun latencyInputFrames(handle: Long): Int =
            nativeResamplerLatencyInputFrames(handle)

        override fun maxOutputFrames(handle: Long, inputFrames: Int): Int =
            nativeResamplerMaxOutputFrames(handle, inputFrames)

        override fun drainOutputFrames(handle: Long): Int =
            nativeResamplerDrainOutputFrames(handle)

        override fun reset(handle: Long): Int =
            nativeResamplerReset(handle)

        override fun process(
            handle: Long,
            inputBuffer: ByteBuffer,
            inputFrames: Int,
            outputBuffer: ByteBuffer,
            maxOutputFrames: Int
        ): Int = nativeResamplerProcess(handle, inputBuffer, inputFrames, outputBuffer, maxOutputFrames)

        override fun drain(
            handle: Long,
            outputBuffer: ByteBuffer,
            maxOutputFrames: Int
        ): Int = nativeResamplerDrain(handle, outputBuffer, maxOutputFrames)

        override fun destroy(handle: Long) =
            nativeResamplerDestroy(handle)
    }

    /**
     * Lazily loads `libshyntax_rust_dsp.so` once and returns its honest availability status.
     * Never throws; repeated calls return the cached result.
     */
    fun status(): NativeLoadStatus = loader.status()

    /**
     * Convenience check for whether the native library loaded cleanly.
     */
    fun isAvailable(): Boolean = loader.isAvailable()

    /**
     * Creates a native [RustDspEngine], or returns `null` if the native library
     * is unavailable or the parameters are rejected. Never throws.
     */
    fun createEngine(sampleRate: Int, channels: Int): RustDspEngine? {
        return createEngineWith(loader, jniBackend, sampleRate, channels)
    }

    internal fun createEngineWith(
        nativeLoader: NativeLibraryLoader,
        backend: RustDspBackend,
        sampleRate: Int,
        channels: Int
    ): RustDspEngine? {
        if (!nativeLoader.isAvailable()) {
            return null
        }
        if (sampleRate !in MIN_SAMPLE_RATE..MAX_SAMPLE_RATE || channels !in MIN_CHANNELS..MAX_CHANNELS) {
            return null
        }
        val handle = try {
            backend.create(sampleRate, channels)
        } catch (_: LinkageError) {
            0L
        } catch (_: RuntimeException) {
            0L
        }
        if (handle == 0L) {
            return null
        }
        return RustDspEngine(
            handle = handle,
            sampleRate = sampleRate,
            channels = channels,
            backend = backend
        )
    }

    /**
     * Creates a native [RustResamplerEngine], or returns `null` if the native library
     * is unavailable or parameters are out of range. Never throws.
     */
    fun createResampler(
        inputRate: Int,
        outputRate: Int,
        channels: Int,
        quality: RustResamplerQuality
    ): RustResamplerEngine? {
        return createResamplerWith(loader, resamplerJniBackend, inputRate, outputRate, channels, quality)
    }

    internal fun createResamplerWith(
        nativeLoader: NativeLibraryLoader,
        backend: RustResamplerBackend,
        inputRate: Int,
        outputRate: Int,
        channels: Int,
        quality: RustResamplerQuality
    ): RustResamplerEngine? {
        if (!nativeLoader.isAvailable()) {
            return null
        }
        if (inputRate !in MIN_SAMPLE_RATE..MAX_SAMPLE_RATE ||
            outputRate !in MIN_SAMPLE_RATE..MAX_SAMPLE_RATE ||
            channels !in MIN_CHANNELS..MAX_CHANNELS
        ) {
            return null
        }
        val handle = try {
            backend.create(inputRate, outputRate, channels, quality.code)
        } catch (_: LinkageError) {
            0L
        } catch (_: RuntimeException) {
            0L
        }
        if (handle == 0L) {
            return null
        }
        return RustResamplerEngine(
            handle = handle,
            inputRate = inputRate,
            outputRate = outputRate,
            channels = channels,
            quality = quality,
            backend = backend
        )
    }

    // Safe AAudio Exclusive wrappers (never throw on host JVM or devices without libaaudio.so)
    fun aaudioProbe(sampleRate: Int, channels: Int, outStats: IntArray): Int {
        if (!loader.isAvailable()) return STATUS_NATIVE_UNAVAILABLE
        return try {
            nativeAAudioProbe(sampleRate, channels, outStats)
        } catch (_: LinkageError) {
            STATUS_NATIVE_UNAVAILABLE
        }
    }

    fun aaudioOpen(
        sampleRate: Int,
        channels: Int,
        format: Int,
        requestExclusive: Boolean,
        outStats: IntArray
    ): Long {
        if (!loader.isAvailable()) return 0L
        return try {
            nativeAAudioOpen(sampleRate, channels, format, requestExclusive, outStats)
        } catch (_: LinkageError) {
            0L
        }
    }

    fun aaudioStart(handle: Long): Int {
        if (!loader.isAvailable() || handle == 0L) return STATUS_NATIVE_UNAVAILABLE
        return try { nativeAAudioStart(handle) } catch (_: LinkageError) { STATUS_NATIVE_UNAVAILABLE }
    }

    fun aaudioPause(handle: Long): Int {
        if (!loader.isAvailable() || handle == 0L) return STATUS_NATIVE_UNAVAILABLE
        return try { nativeAAudioPause(handle) } catch (_: LinkageError) { STATUS_NATIVE_UNAVAILABLE }
    }

    fun aaudioFlush(handle: Long): Int {
        if (!loader.isAvailable() || handle == 0L) return STATUS_NATIVE_UNAVAILABLE
        return try { nativeAAudioFlush(handle) } catch (_: LinkageError) { STATUS_NATIVE_UNAVAILABLE }
    }

    fun aaudioWrite(
        handle: Long,
        buffer: ByteBuffer,
        byteOffset: Int,
        numFrames: Int,
        bytesPerFrame: Int,
        timeoutNs: Long
    ): Int {
        if (!loader.isAvailable() || handle == 0L) return STATUS_NATIVE_UNAVAILABLE
        return try {
            nativeAAudioWrite(handle, buffer, byteOffset, numFrames, bytesPerFrame, timeoutNs)
        } catch (_: LinkageError) {
            STATUS_NATIVE_UNAVAILABLE
        }
    }

    fun aaudioGetStats(handle: Long, outStats: IntArray): Int {
        if (!loader.isAvailable() || handle == 0L) return STATUS_NATIVE_UNAVAILABLE
        return try { nativeAAudioGetStats(handle, outStats) } catch (_: LinkageError) { STATUS_NATIVE_UNAVAILABLE }
    }

    fun aaudioClose(handle: Long) {
        if (!loader.isAvailable() || handle == 0L) return
        try { nativeAAudioClose(handle) } catch (_: LinkageError) {}
    }

    // Safe DSD 1-bit FIR Decimator wrappers (never throw on host JVM)
    fun dsdCreate(channels: Int, decimationFactor: Int, lsbFirst: Boolean): Long {
        if (!loader.isAvailable()) return 0L
        return try { nativeDsdCreate(channels, decimationFactor, lsbFirst) } catch (_: LinkageError) { 0L }
    }

    fun dsdDecodePlanar(handle: Long, planarBytes: ByteArray, bytesPerChannel: Int, outPcm: FloatArray): Int {
        if (!loader.isAvailable() || handle == 0L) return STATUS_NATIVE_UNAVAILABLE
        return try { nativeDsdDecodePlanar(handle, planarBytes, bytesPerChannel, outPcm) } catch (_: LinkageError) { STATUS_NATIVE_UNAVAILABLE }
    }

    fun dsdDecodeInterleaved(handle: Long, interleavedBytes: ByteArray, byteLength: Int, outPcm: FloatArray): Int {
        if (!loader.isAvailable() || handle == 0L) return STATUS_NATIVE_UNAVAILABLE
        return try { nativeDsdDecodeInterleaved(handle, interleavedBytes, byteLength, outPcm) } catch (_: LinkageError) { STATUS_NATIVE_UNAVAILABLE }
    }

    fun dsdReset(handle: Long): Int {
        if (!loader.isAvailable() || handle == 0L) return STATUS_NATIVE_UNAVAILABLE
        return try { nativeDsdReset(handle) } catch (_: LinkageError) { STATUS_NATIVE_UNAVAILABLE }
    }

    fun dsdDestroy(handle: Long) {
        if (!loader.isAvailable() || handle == 0L) return
        try { nativeDsdDestroy(handle) } catch (_: LinkageError) {}
    }

    // Safe Offline EBU R128 / ReplayGain 2.0 Analyzer wrappers
    fun r128Create(sampleRate: Int, channels: Int): Long {
        if (!loader.isAvailable()) return 0L
        return try { nativeR128Create(sampleRate, channels) } catch (_: LinkageError) { 0L }
    }

    fun r128Feed(handle: Long, interleavedSamples: FloatArray, sampleCount: Int): Int {
        if (!loader.isAvailable() || handle == 0L) return STATUS_NATIVE_UNAVAILABLE
        return try { nativeR128Feed(handle, interleavedSamples, sampleCount) } catch (_: LinkageError) { STATUS_NATIVE_UNAVAILABLE }
    }

    fun r128Finish(handle: Long, outValues: FloatArray): Int {
        if (!loader.isAvailable() || handle == 0L) return STATUS_NATIVE_UNAVAILABLE
        return try { nativeR128Finish(handle, outValues) } catch (_: LinkageError) { STATUS_NATIVE_UNAVAILABLE }
    }

    fun r128Destroy(handle: Long) {
        if (!loader.isAvailable() || handle == 0L) return
        try { nativeR128Destroy(handle) } catch (_: LinkageError) {}
    }

    private external fun nativeCreate(sampleRate: Int, channels: Int): Long
    private external fun nativeSetEnabled(handle: Long, enabled: Boolean): Int
    private external fun nativeSetGain(handle: Long, gain: Float): Int
    private external fun nativeSetAudiophileOptions(
        handle: Long,
        crossfeedPct: Float,
        mono: Boolean,
        ditherBits: Int
    ): Int
    private external fun nativeApplyProExtension(handle: Long, payload: ByteBuffer, byteLength: Int): Int
    private external fun nativeApplyBeta12Extension(handle: Long, payload: ByteBuffer, byteLength: Int): Int
    private external fun nativeLoadConvolverIr(
        handle: Long,
        irSamples: FloatArray,
        irChannels: Int,
        irSampleRate: Int
    ): Int
    private external fun nativeClearConvolverIr(handle: Long): Int
    private external fun nativeStartCrossfadeTail(handle: Long, interleavedTail: FloatArray): Int
    private external fun nativeClearCrossfadeTail(handle: Long): Int
    private external fun nativeApplySnapshot(handle: Long, snapshot: ByteBuffer, byteLength: Int): Int
    private external fun nativeReadMeter(handle: Long, outBuffer: ByteBuffer, byteLength: Int): Int
    private external fun nativeReadStudioMeter(handle: Long, outValues: FloatArray): Int
    private external fun nativeResetMeter(handle: Long): Int
    private external fun nativeResetState(handle: Long): Int
    private external fun nativeProcess(handle: Long, buffer: ByteBuffer, sampleCount: Int): Int
    private external fun nativeDestroy(handle: Long)

    private external fun nativeDsdCreate(channels: Int, decimationFactor: Int, lsbFirst: Boolean): Long
    private external fun nativeDsdDecodePlanar(
        handle: Long,
        planarBytes: ByteArray,
        bytesPerChannel: Int,
        outPcm: FloatArray
    ): Int
    private external fun nativeDsdDecodeInterleaved(
        handle: Long,
        interleavedBytes: ByteArray,
        byteLength: Int,
        outPcm: FloatArray
    ): Int
    private external fun nativeDsdReset(handle: Long): Int
    private external fun nativeDsdDestroy(handle: Long)

    private external fun nativeR128Create(sampleRate: Int, channels: Int): Long
    private external fun nativeR128Feed(handle: Long, interleavedSamples: FloatArray, sampleCount: Int): Int
    private external fun nativeR128Finish(handle: Long, outValues: FloatArray): Int
    private external fun nativeR128Destroy(handle: Long)

    private external fun nativeAAudioProbe(sampleRate: Int, channels: Int, outStats: IntArray): Int
    private external fun nativeAAudioOpen(
        sampleRate: Int,
        channels: Int,
        format: Int,
        requestExclusive: Boolean,
        outStats: IntArray
    ): Long
    private external fun nativeAAudioStart(handle: Long): Int
    private external fun nativeAAudioPause(handle: Long): Int
    private external fun nativeAAudioFlush(handle: Long): Int
    private external fun nativeAAudioWrite(
        handle: Long,
        buffer: ByteBuffer,
        byteOffset: Int,
        numFrames: Int,
        bytesPerFrame: Int,
        timeoutNs: Long
    ): Int
    private external fun nativeAAudioGetStats(handle: Long, outStats: IntArray): Int
    private external fun nativeAAudioClose(handle: Long)

    private external fun nativeResamplerCreate(
        inputRate: Int,
        outputRate: Int,
        channels: Int,
        quality: Int
    ): Long
    private external fun nativeResamplerLatencyInputFrames(handle: Long): Int
    private external fun nativeResamplerMaxOutputFrames(handle: Long, inputFrames: Int): Int
    private external fun nativeResamplerDrainOutputFrames(handle: Long): Int
    private external fun nativeResamplerReset(handle: Long): Int
    private external fun nativeResamplerProcess(
        handle: Long,
        inputBuffer: ByteBuffer,
        inputFrames: Int,
        outputBuffer: ByteBuffer,
        maxOutputFrames: Int
    ): Int
    private external fun nativeResamplerDrain(
        handle: Long,
        outputBuffer: ByteBuffer,
        maxOutputFrames: Int
    ): Int
    private external fun nativeResamplerDestroy(handle: Long)
}
