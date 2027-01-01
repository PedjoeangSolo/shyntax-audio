package com.shyntax.audio

import android.content.Context
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.ShortBuffer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Front-of-chain sample-rate converter for Media3's AudioProcessor chain.
 *
 * Placed FIRST in `PlaybackService`:
 * `ShyntaxResamplerProcessor -> RustDspAudioProcessor -> ShyntaxLimiterProcessor -> ShyntaxAnalyzerProcessor`
 * so Rust EQ biquad coefficients and limiter release constants are always computed
 * at the post-resampling target sample rate and analyzer measures the final output.
 *
 * # Mode & Format Behavior
 * - **Legacy mode** (and the 1-arg constructor): preserves exact legacy behavior —
 *   PCM 16-bit only, Manual mode only, using the original Kotlin resampler. Float32
 *   and other formats return [AudioProcessor.AudioFormat.NOT_SET].
 * - **Bypass mode**: returns [AudioProcessor.AudioFormat.NOT_SET] (bit-exact bypass).
 * - **Native mode**:
 *   - Supports both [C.ENCODING_PCM_16BIT] and [C.ENCODING_PCM_FLOAT] (`8..384 kHz`,
 *     `1..8 ch`) using the stateful Rust polyphase Kaiser-windowed-sinc resampler.
 *   - Probes native availability AND instantiates the Rust resampler in [onConfigure]
 *     BEFORE promising a target sample rate to Media3.
 *   - If native is unavailable at [onConfigure]: PCM16 falls back to the Legacy Kotlin
 *     resampler at the target rate, while Float32 returns `NOT_SET` (stays at source
 *     rate with zero precision downgrade and zero rate lie).
 *   - If Rust fails mid-stream AFTER Media3 already locked the output sample rate:
 *     switches immediately (zero per-buffer retry) to an internal stateful Kotlin
 *     emergency rate converter supporting both PCM16 and Float32 so playback speed
 *     and pitch stay accurate on the failing buffer and all subsequent buffers.
 *   - Encoded passthrough and packed 24/32-bit/8-bit PCM always return `NOT_SET`.
 * - **Real-time guarantees (Native path):** zero locks, zero per-buffer allocations
 *   (reuses direct Float32 input/output working buffers), exact EOS tail flushing in
 *   [onQueueEndOfStream], and clean state reset in [onFlush].
 */
@UnstableApi
class ShyntaxResamplerProcessor internal constructor(
    private val context: Context,
    private val coordinator: DspEngineCoordinator?,
    private val resamplerFactory: (
        inputRate: Int,
        outputRate: Int,
        channels: Int,
        quality: RustResamplerQuality
    ) -> RustResamplerEngine?
) : BaseAudioProcessor() {

    constructor(context: Context, coordinator: DspEngineCoordinator) : this(
        context = context,
        coordinator = coordinator,
        resamplerFactory = { inRate, outRate, channels, quality ->
            RustDspBridge.createResampler(inRate, outRate, channels, quality)
        }
    )

    constructor(context: Context) : this(
        context = context,
        coordinator = null,
        resamplerFactory = { _, _, _, _ -> null }
    )

    private enum class InternalActiveMode {
        NONE,
        KOTLIN_LEGACY,
        RUST,
        KOTLIN_EMERGENCY
    }

    private var activeMode: InternalActiveMode = InternalActiveMode.NONE
    private var selectedRate: Int = ResamplerSettings.DEFAULT_TARGET_RATE
    private var quality: String = RustResamplerQuality.DEFAULT.storageKey
    private var rustEngine: RustResamplerEngine? = null
    private var rustInputBuffer: ByteBuffer? = null
    private var rustInputCapacityBytes: Int = 0
    private var rustOutputBuffer: ByteBuffer? = null
    private var rustOutputCapacityBytes: Int = 0
    private var emergencyResampler: KotlinEmergencyResampler? = null

    internal var workBufferAllocationCount: Int = 0
        private set

    internal val hasLiveRustEngine: Boolean
        get() = rustEngine?.let { !it.isClosed } == true

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        closeRustEngine()
        emergencyResampler = null
        activeMode = InternalActiveMode.NONE

        val settings = coordinator?.requestedResamplerSettings() ?: ResamplerSettingsStore.load(context)
        val requestedDspMode = coordinator?.requestedMode() ?: DspProcessingMode.LEGACY
        selectedRate = settings.targetRate
        quality = settings.quality.storageKey

        val inputRate = inputAudioFormat.sampleRate
        val channels = inputAudioFormat.channelCount
        val encoding = inputAudioFormat.encoding

        if (inputRate <= 0 || channels <= 0) {
            return AudioProcessor.AudioFormat.NOT_SET
        }

        if (requestedDspMode == DspProcessingMode.BYPASS) {
            notifyConfigured(
                activeEngine = ActiveResamplerEngine.NONE,
                inputRate = inputRate,
                outputRate = inputRate,
                activeQuality = null,
                encoding = encoding,
                latencyInputFrames = 0,
                dspMode = requestedDspMode,
                settings = settings,
                fallbackActive = false,
                reason = "Mode Bypass aktif (resampler dilewati bit-exact)"
            )
            return AudioProcessor.AudioFormat.NOT_SET
        }

        if (settings.mode != ResamplerMode.MANUAL || selectedRate <= 0 || selectedRate == inputRate) {
            val reason = when {
                settings.mode == ResamplerMode.OFF ->
                    "Resampler nonaktif (laju sampel sumber $inputRate Hz dipertahankan)"
                settings.mode == ResamplerMode.AUTO ->
                    "Mode Otomatis mempertahankan laju sampel sumber ($inputRate Hz, bypass)"
                else ->
                    "Laju sampel sumber sudah sama dengan target ($inputRate Hz, bypass bit-exact)"
            }
            notifyConfigured(
                activeEngine = ActiveResamplerEngine.NONE,
                inputRate = inputRate,
                outputRate = inputRate,
                activeQuality = null,
                encoding = encoding,
                latencyInputFrames = 0,
                dspMode = requestedDspMode,
                settings = settings,
                fallbackActive = false,
                reason = reason
            )
            return AudioProcessor.AudioFormat.NOT_SET
        }

        // Legacy mode: preserve exact legacy behavior (PCM16 only, Kotlin resampler).
        if (requestedDspMode == DspProcessingMode.LEGACY) {
            if (encoding != C.ENCODING_PCM_16BIT) {
                notifyConfigured(
                    activeEngine = ActiveResamplerEngine.NONE,
                    inputRate = inputRate,
                    outputRate = inputRate,
                    activeQuality = null,
                    encoding = encoding,
                    latencyInputFrames = 0,
                    dspMode = requestedDspMode,
                    settings = settings,
                    fallbackActive = false,
                    reason = "Mode Legacy hanya me-resample PCM 16-bit; ${RustDspAudioProcessor.encodingLabel(encoding)} dilewatkan utuh pada $inputRate Hz"
                )
                return AudioProcessor.AudioFormat.NOT_SET
            }
            activeMode = InternalActiveMode.KOTLIN_LEGACY
            notifyConfigured(
                activeEngine = ActiveResamplerEngine.KOTLIN_LEGACY,
                inputRate = inputRate,
                outputRate = selectedRate,
                activeQuality = settings.quality,
                encoding = encoding,
                latencyInputFrames = 0,
                dspMode = requestedDspMode,
                settings = settings,
                fallbackActive = false,
                reason = "Resampler Kotlin Legacy aktif (PCM 16-bit, $inputRate -> $selectedRate Hz)"
            )
            return AudioProcessor.AudioFormat(selectedRate, channels, C.ENCODING_PCM_16BIT)
        }

        // Native mode: supports both PCM_16BIT and PCM_FLOAT within Rust bounds.
        val supportedEncoding = encoding == C.ENCODING_PCM_16BIT || encoding == C.ENCODING_PCM_FLOAT
        val supportedBounds = inputRate in RustDspBridge.MIN_SAMPLE_RATE..RustDspBridge.MAX_SAMPLE_RATE &&
            selectedRate in RustDspBridge.MIN_SAMPLE_RATE..RustDspBridge.MAX_SAMPLE_RATE &&
            channels in RustDspBridge.MIN_CHANNELS..RustDspBridge.MAX_CHANNELS
        if (!supportedEncoding || !supportedBounds) {
            notifyConfigured(
                activeEngine = ActiveResamplerEngine.NONE,
                inputRate = inputRate,
                outputRate = inputRate,
                activeQuality = null,
                encoding = encoding,
                latencyInputFrames = 0,
                dspMode = requestedDspMode,
                settings = settings,
                fallbackActive = false,
                reason = "Format ${RustDspAudioProcessor.encodingLabel(encoding)} ($inputRate Hz, $channels ch) tidak didukung resampler; dilewatkan utuh"
            )
            return AudioProcessor.AudioFormat.NOT_SET
        }

        // Probe native availability and instantiate the Rust resampler BEFORE committing
        // outputAudioFormat to Media3 so a missing .so never causes a lied sample rate.
        val libStatus = coordinator?.probeNativeStatusForResampler() ?: RustDspBridge.status()
        var failureReason: String? = null
        if (libStatus is NativeLoadStatus.Available) {
            val created = try {
                resamplerFactory(inputRate, selectedRate, channels, settings.quality)
            } catch (e: LinkageError) {
                val msg = "Simbol resampler native gagal ditautkan (${e.message ?: e.javaClass.simpleName})"
                failureReason = msg
                coordinator?.reportNativeFailureFromAudioThread(msg, permanentLinkage = true)
                null
            } catch (e: RuntimeException) {
                failureReason = "Pengecualian saat membuat resampler native (${e.message ?: e.javaClass.simpleName})"
                null
            }
            if (created != null) {
                val latency = safeLatencyInputFrames(created)
                if (latency >= 0) {
                    rustEngine = created
                    activeMode = InternalActiveMode.RUST
                    notifyConfigured(
                        activeEngine = ActiveResamplerEngine.RUST,
                        inputRate = inputRate,
                        outputRate = selectedRate,
                        activeQuality = settings.quality,
                        encoding = encoding,
                        latencyInputFrames = latency,
                        dspMode = requestedDspMode,
                        settings = settings,
                        fallbackActive = false,
                        reason = "Resampler Rust aktif (polyphase Kaiser windowed-sinc, ${RustDspAudioProcessor.encodingLabel(encoding)}, latensi $latency frame input)"
                    )
                    return AudioProcessor.AudioFormat(selectedRate, channels, encoding)
                } else {
                    runCatching { created.close() }
                    val msg = "Inisialisasi resampler native gagal (status=$latency)"
                    failureReason = msg
                    if (latency == RustDspBridge.STATUS_NATIVE_UNAVAILABLE) {
                        coordinator?.reportNativeFailureFromAudioThread(msg, permanentLinkage = true)
                    }
                }
            } else if (failureReason == null) {
                failureReason = "Gagal membuat handle resampler native ($inputRate -> $selectedRate Hz, $channels ch)"
            }
        } else if (libStatus is NativeLoadStatus.Unavailable) {
            failureReason = "library native tidak tersedia (${libStatus.reason})"
        }

        val detail = failureReason ?: "resampler native tidak tersedia"
        // Fallback at onConfigure():
        // - PCM16 falls back cleanly to the Legacy Kotlin resampler at selectedRate (rate is true!).
        // - Float32 returns NOT_SET so Media3 keeps the true source rate with full Float32 precision.
        return if (encoding == C.ENCODING_PCM_16BIT) {
            activeMode = InternalActiveMode.KOTLIN_LEGACY
            notifyConfigured(
                activeEngine = ActiveResamplerEngine.KOTLIN_FALLBACK,
                inputRate = inputRate,
                outputRate = selectedRate,
                activeQuality = settings.quality,
                encoding = encoding,
                latencyInputFrames = 0,
                dspMode = requestedDspMode,
                settings = settings,
                fallbackActive = true,
                reason = "Fallback ke resampler Kotlin PCM16 ($inputRate -> $selectedRate Hz): $detail"
            )
            AudioProcessor.AudioFormat(selectedRate, channels, C.ENCODING_PCM_16BIT)
        } else {
            activeMode = InternalActiveMode.NONE
            notifyConfigured(
                activeEngine = ActiveResamplerEngine.NONE,
                inputRate = inputRate,
                outputRate = inputRate,
                activeQuality = null,
                encoding = encoding,
                latencyInputFrames = 0,
                dspMode = requestedDspMode,
                settings = settings,
                fallbackActive = true,
                reason = "Fallback ke Legacy (Float32 dilewatkan utuh pada $inputRate Hz tanpa penurunan bit): $detail"
            )
            AudioProcessor.AudioFormat.NOT_SET
        }
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining <= 0) return

        when (activeMode) {
            InternalActiveMode.KOTLIN_LEGACY -> processLegacyPcm16(inputBuffer)
            InternalActiveMode.RUST -> processRust(inputBuffer)
            InternalActiveMode.KOTLIN_EMERGENCY -> processEmergency(inputBuffer)
            InternalActiveMode.NONE -> {
                val copy = replaceOutputBuffer(remaining)
                copy.put(inputBuffer)
                copy.flip()
            }
        }
    }

    override fun onQueueEndOfStream() {
        when (activeMode) {
            InternalActiveMode.RUST -> drainRustEndOfStream()
            InternalActiveMode.KOTLIN_EMERGENCY -> drainEmergencyEndOfStream()
            InternalActiveMode.KOTLIN_LEGACY, InternalActiveMode.NONE -> Unit
        }
    }

    override fun onFlush() {
        emergencyResampler?.reset()
        val current = rustEngine ?: return
        if (current.isClosed) return
        val status = safeReset(current)
        if (status != RustDspBridge.STATUS_OK) {
            switchToEmergencyFallback(
                reason = "Reset resampler native gagal saat flush/seek (status=$status)",
                permanentLinkage = status == RustDspBridge.STATUS_NATIVE_UNAVAILABLE
            )
        }
    }

    override fun onReset() {
        closeRustEngine()
        emergencyResampler = null
        activeMode = InternalActiveMode.NONE
        rustInputBuffer = null
        rustInputCapacityBytes = 0
        rustOutputBuffer = null
        rustOutputCapacityBytes = 0
        coordinator?.onResamplerReset()
    }

    /** Explicit idempotent teardown hook called from [PlaybackService.onDestroy]. */
    fun release() {
        closeRustEngine()
        emergencyResampler = null
        activeMode = InternalActiveMode.NONE
    }

    // =========================================================================
    // Native Rust Stateful Resampler Path (PCM16 & Float32, zero alloc/lock)
    // =========================================================================

    private fun processRust(inputBuffer: ByteBuffer) {
        val encoding = inputAudioFormat.encoding
        val bytesPerSample = when (encoding) {
            C.ENCODING_PCM_16BIT -> 2
            C.ENCODING_PCM_FLOAT -> 4
            else -> 0
        }
        val channels = inputAudioFormat.channelCount
        val inputRate = inputAudioFormat.sampleRate
        val outputRate = outputAudioFormat.sampleRate
        if (bytesPerSample == 0 || channels <= 0 || inputRate <= 0 || outputRate <= 0) {
            inputBuffer.position(inputBuffer.limit())
            return
        }

        val frameBytes = channels * bytesPerSample
        val remaining = inputBuffer.remaining()
        val frameCount = remaining / frameBytes
        if (frameCount <= 0) {
            inputBuffer.position(inputBuffer.limit())
            return
        }

        val engine = rustEngine
        if (engine == null || engine.isClosed) {
            switchToEmergencyFallback(
                reason = "Handle resampler native tidak aktif saat pemrosesan",
                permanentLinkage = false
            )
            processEmergency(inputBuffer)
            return
        }

        val inputStart = inputBuffer.position()
        val inputLimit = inputBuffer.limit()
        val sampleCount = frameCount * channels
        val inWork = ensureRustInputBuffer(sampleCount shl 2)

        if (encoding == C.ENCODING_PCM_16BIT) {
            PcmFormatConverter.pcm16LeBytesToFloat32Native(inputBuffer, inputStart, inWork, sampleCount)
        } else {
            PcmFormatConverter.float32LeBytesToNative(inputBuffer, inputStart, inWork, sampleCount)
        }

        val expectedOutFrames = safeMaxOutputFrames(engine, frameCount)
        if (expectedOutFrames < 0) {
            switchToEmergencyFallback(
                reason = "Query ukuran keluaran resampler native gagal (status=$expectedOutFrames)",
                permanentLinkage = expectedOutFrames == RustDspBridge.STATUS_NATIVE_UNAVAILABLE
            )
            inputBuffer.limit(inputLimit)
            inputBuffer.position(inputStart)
            processEmergency(inputBuffer)
            return
        }

        // Size the reusable work buffer for the theoretical steady-state output of a
        // chunk this large, not just this call's expected frames. Early chunks emit
        // fewer frames while the FIR history fills; sizing to those would force a
        // reallocation once the stream reaches steady state.
        val steadyStateFrames =
            ((frameCount.toLong() * outputRate + inputRate - 1) / inputRate).toInt() + 2
        val outWork = if (expectedOutFrames > 0) {
            ensureRustOutputBuffer(maxOf(expectedOutFrames, steadyStateFrames) * channels * 4)
        } else {
            null
        }

        val writtenFrames = safeProcess(engine, inWork, frameCount, outWork, expectedOutFrames)
        if (writtenFrames < 0) {
            switchToEmergencyFallback(
                reason = "Pemrosesan resampler native gagal (status=$writtenFrames)",
                permanentLinkage = writtenFrames == RustDspBridge.STATUS_NATIVE_UNAVAILABLE
            )
            // Original inputBuffer bytes at [inputStart, inputLimit) are intact; resample at
            // the promised outputRate using the Kotlin emergency converter (never lie about rate).
            inputBuffer.limit(inputLimit)
            inputBuffer.position(inputStart)
            processEmergency(inputBuffer)
            return
        }

        if (writtenFrames > 0 && outWork != null) {
            val outSampleCount = writtenFrames * channels
            val output = replaceOutputBuffer(writtenFrames * frameBytes).order(ByteOrder.LITTLE_ENDIAN)
            if (encoding == C.ENCODING_PCM_16BIT) {
                PcmFormatConverter.float32NativeToPcm16LeBytes(outWork, output, outSampleCount)
            } else {
                PcmFormatConverter.float32NativeToLeBytes(outWork, output, outSampleCount)
            }
            output.flip()
        }

        inputBuffer.position(inputLimit)
    }

    private fun drainRustEndOfStream() {
        val engine = rustEngine ?: return
        if (engine.isClosed) return

        val encoding = inputAudioFormat.encoding
        val bytesPerSample = when (encoding) {
            C.ENCODING_PCM_16BIT -> 2
            C.ENCODING_PCM_FLOAT -> 4
            else -> return
        }
        val channels = inputAudioFormat.channelCount
        if (channels <= 0) return

        val drainFrames = safeDrainOutputFrames(engine)
        if (drainFrames < 0) {
            switchToEmergencyFallback(
                reason = "Query EOS drain resampler native gagal (status=$drainFrames)",
                permanentLinkage = drainFrames == RustDspBridge.STATUS_NATIVE_UNAVAILABLE
            )
            return
        }
        if (drainFrames == 0) return

        val outWork = ensureRustOutputBuffer(drainFrames * channels * 4)
        val writtenFrames = safeDrain(engine, outWork, drainFrames)
        if (writtenFrames < 0) {
            switchToEmergencyFallback(
                reason = "EOS drain resampler native gagal (status=$writtenFrames)",
                permanentLinkage = writtenFrames == RustDspBridge.STATUS_NATIVE_UNAVAILABLE
            )
            return
        }
        if (writtenFrames > 0) {
            val frameBytes = channels * bytesPerSample
            val outSampleCount = writtenFrames * channels
            val output = replaceOutputBuffer(writtenFrames * frameBytes).order(ByteOrder.LITTLE_ENDIAN)
            if (encoding == C.ENCODING_PCM_16BIT) {
                PcmFormatConverter.float32NativeToPcm16LeBytes(outWork, output, outSampleCount)
            } else {
                PcmFormatConverter.float32NativeToLeBytes(outWork, output, outSampleCount)
            }
            output.flip()
        }
    }

    // =========================================================================
    // Mid-Stream Emergency Kotlin Rate Converter (PCM16 & Float32, rate-true)
    // =========================================================================

    private fun switchToEmergencyFallback(reason: String, permanentLinkage: Boolean) {
        closeRustEngine()
        activeMode = InternalActiveMode.KOTLIN_EMERGENCY
        val inRate = inputAudioFormat.sampleRate
        val outRate = outputAudioFormat.sampleRate
        val channels = inputAudioFormat.channelCount
        if (inRate > 0 && outRate > 0 && channels > 0) {
            emergencyResampler = KotlinEmergencyResampler(inRate, outRate, channels)
        }
        coordinator?.onResamplerMidStreamFallback(
            reason = reason,
            permanentLinkage = permanentLinkage
        )
    }

    private fun processEmergency(inputBuffer: ByteBuffer) {
        val encoding = inputAudioFormat.encoding
        val bytesPerSample = when (encoding) {
            C.ENCODING_PCM_16BIT -> 2
            C.ENCODING_PCM_FLOAT -> 4
            else -> 0
        }
        val channels = inputAudioFormat.channelCount
        val frameBytes = channels * bytesPerSample
        val remaining = inputBuffer.remaining()
        val frameCount = if (frameBytes > 0) remaining / frameBytes else 0
        if (frameCount <= 0) {
            inputBuffer.position(inputBuffer.limit())
            return
        }

        val fallback = emergencyResampler ?: KotlinEmergencyResampler(
            inputAudioFormat.sampleRate,
            outputAudioFormat.sampleRate,
            channels
        ).also { emergencyResampler = it }

        val outFrames = fallback.expectedOutputFrames(frameCount)
        if (outFrames > 0) {
            val output = replaceOutputBuffer(outFrames * frameBytes).order(ByteOrder.LITTLE_ENDIAN)
            fallback.process(inputBuffer, inputBuffer.position(), frameCount, encoding, output)
            output.flip()
        } else {
            fallback.advanceWithoutOutput(inputBuffer, inputBuffer.position(), frameCount, encoding)
        }
        inputBuffer.position(inputBuffer.limit())
    }

    private fun drainEmergencyEndOfStream() {
        val fallback = emergencyResampler ?: return
        val encoding = inputAudioFormat.encoding
        val bytesPerSample = when (encoding) {
            C.ENCODING_PCM_16BIT -> 2
            C.ENCODING_PCM_FLOAT -> 4
            else -> return
        }
        val channels = inputAudioFormat.channelCount
        val drainFrames = fallback.drainOutputFrames()
        if (drainFrames <= 0 || channels <= 0) return
        val output = replaceOutputBuffer(drainFrames * channels * bytesPerSample).order(ByteOrder.LITTLE_ENDIAN)
        fallback.drain(encoding, output)
        output.flip()
    }

    // =========================================================================
    // Legacy Kotlin PCM16 Resampler Path (preserved verbatim for Legacy mode)
    // =========================================================================

    private fun processLegacyPcm16(inputBuffer: ByteBuffer) {
        val channels = inputAudioFormat.channelCount
        val inputRate = inputAudioFormat.sampleRate
        val outputRate = outputAudioFormat.sampleRate
        val frameBytes = channels * 2
        val frameCount = inputBuffer.remaining() / frameBytes
        if (frameCount <= 0 || inputRate <= 0 || outputRate <= 0) {
            inputBuffer.position(inputBuffer.limit())
            return
        }

        if (outputRate == inputRate || frameCount < 2) {
            val copy = replaceOutputBuffer(inputBuffer.remaining())
            copy.put(inputBuffer)
            copy.flip()
            return
        }

        val outputFrames = (((frameCount - 1).toLong() * outputRate) / inputRate).toInt() + 1
        val output = replaceOutputBuffer(outputFrames * frameBytes).order(ByteOrder.nativeOrder())
        val samples = inputBuffer.duplicate().order(ByteOrder.nativeOrder()).asShortBuffer()
        val lastFrame = frameCount - 1

        for (outFrame in 0 until outputFrames) {
            val sourcePosition = outFrame.toDouble() * inputRate / outputRate
            val base = floor(sourcePosition).toInt().coerceIn(0, lastFrame)
            val fraction = (sourcePosition - base).toFloat()
            val previous = max(0, base - 1)
            val next = min(lastFrame, base + 1)
            val nextNext = min(lastFrame, base + 2)
            for (channel in 0 until channels) {
                fun sample(frame: Int): Float = samples.get(frame * channels + channel).toFloat()
                val a = sample(previous)
                val b = sample(base)
                val c = sample(next)
                val d = sample(nextNext)
                val value = when (quality) {
                    "Cepat" -> b
                    "Tinggi" -> sincInterpolate(
                        samples, frameCount, channels, channel, sourcePosition,
                        min(1.0, outputRate.toDouble() / inputRate.toDouble()) * 0.94, 12
                    )
                    else -> sincInterpolate(
                        samples, frameCount, channels, channel, sourcePosition,
                        min(1.0, outputRate.toDouble() / inputRate.toDouble()) * 0.94, 4
                    )
                }
                output.putShort(value.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort())
            }
        }
        output.flip()
        inputBuffer.position(inputBuffer.limit())
    }

    private fun sincInterpolate(
        samples: ShortBuffer,
        frameCount: Int,
        channels: Int,
        channel: Int,
        position: Double,
        cutoff: Double,
        radius: Int
    ): Float {
        val center = floor(position).toInt()
        val firstFrame = center - radius + 1
        var weighted = 0.0
        var weightTotal = 0.0
        for (tap in 0 until radius * 2) {
            val frame = firstFrame + tap
            val distance = position - frame
            if (abs(distance) >= radius) continue
            val x = 2.0 * cutoff * distance
            val sinc = if (abs(x) < 1e-9) 1.0 else sin(PI * x) / (PI * x)
            val window = 0.5 + 0.5 * cos(PI * distance / radius)
            val weight = 2.0 * cutoff * sinc * window
            val safeFrame = frame.coerceIn(0, frameCount - 1)
            weighted += samples.get(safeFrame * channels + channel) * weight
            weightTotal += weight
        }
        return if (abs(weightTotal) > 1e-9) (weighted / weightTotal).toFloat()
            else samples.get(center.coerceIn(0, frameCount - 1) * channels + channel).toFloat()
    }

    // =========================================================================
    // Buffer Reuse, Safe JNI Wrappers & Coordinator Notification
    // =========================================================================

    private fun ensureRustInputBuffer(requiredBytes: Int): ByteBuffer {
        val current = rustInputBuffer
        if (current != null && rustInputCapacityBytes >= requiredBytes) {
            current.clear()
            return current
        }
        val allocated = ByteBuffer.allocateDirect(requiredBytes).order(ByteOrder.nativeOrder())
        rustInputBuffer = allocated
        rustInputCapacityBytes = requiredBytes
        workBufferAllocationCount++
        return allocated
    }

    private fun ensureRustOutputBuffer(requiredBytes: Int): ByteBuffer {
        val current = rustOutputBuffer
        if (current != null && rustOutputCapacityBytes >= requiredBytes) {
            current.clear()
            return current
        }
        val allocated = ByteBuffer.allocateDirect(requiredBytes).order(ByteOrder.nativeOrder())
        rustOutputBuffer = allocated
        rustOutputCapacityBytes = requiredBytes
        workBufferAllocationCount++
        return allocated
    }

    private fun safeLatencyInputFrames(target: RustResamplerEngine): Int = try {
        target.latencyInputFrames()
    } catch (_: LinkageError) {
        RustDspBridge.STATUS_NATIVE_UNAVAILABLE
    } catch (_: RuntimeException) {
        RustDspBridge.STATUS_INTERNAL_PANIC
    }

    private fun safeMaxOutputFrames(target: RustResamplerEngine, inputFrames: Int): Int = try {
        target.maxOutputFrames(inputFrames)
    } catch (_: LinkageError) {
        RustDspBridge.STATUS_NATIVE_UNAVAILABLE
    } catch (_: RuntimeException) {
        RustDspBridge.STATUS_INTERNAL_PANIC
    }

    private fun safeDrainOutputFrames(target: RustResamplerEngine): Int = try {
        target.drainOutputFrames()
    } catch (_: LinkageError) {
        RustDspBridge.STATUS_NATIVE_UNAVAILABLE
    } catch (_: RuntimeException) {
        RustDspBridge.STATUS_INTERNAL_PANIC
    }

    private fun safeProcess(
        target: RustResamplerEngine,
        inputBuffer: ByteBuffer,
        inputFrames: Int,
        outputBuffer: ByteBuffer?,
        maxOutputFrames: Int
    ): Int = try {
        target.process(inputBuffer, inputFrames, outputBuffer, maxOutputFrames)
    } catch (_: LinkageError) {
        RustDspBridge.STATUS_NATIVE_UNAVAILABLE
    } catch (_: RuntimeException) {
        RustDspBridge.STATUS_INTERNAL_PANIC
    }

    private fun safeDrain(
        target: RustResamplerEngine,
        outputBuffer: ByteBuffer,
        maxOutputFrames: Int
    ): Int = try {
        target.drain(outputBuffer, maxOutputFrames)
    } catch (_: LinkageError) {
        RustDspBridge.STATUS_NATIVE_UNAVAILABLE
    } catch (_: RuntimeException) {
        RustDspBridge.STATUS_INTERNAL_PANIC
    }

    private fun safeReset(target: RustResamplerEngine): Int = try {
        target.reset()
    } catch (_: LinkageError) {
        RustDspBridge.STATUS_NATIVE_UNAVAILABLE
    } catch (_: RuntimeException) {
        RustDspBridge.STATUS_INTERNAL_PANIC
    }

    private fun closeRustEngine() {
        val existing = rustEngine
        rustEngine = null
        if (existing != null) {
            runCatching { existing.close() }
        }
    }

    private fun notifyConfigured(
        activeEngine: ActiveResamplerEngine,
        inputRate: Int,
        outputRate: Int,
        activeQuality: RustResamplerQuality?,
        encoding: Int,
        latencyInputFrames: Int,
        dspMode: DspProcessingMode,
        settings: ResamplerSettings,
        fallbackActive: Boolean,
        reason: String
    ) {
        coordinator?.onResamplerConfigured(
            activeEngine = activeEngine,
            inputSampleRate = inputRate,
            outputSampleRate = outputRate,
            activeQuality = activeQuality,
            pcmEncoding = encoding,
            latencyInputFrames = latencyInputFrames,
            configuredDspMode = dspMode,
            configuredSettings = settings,
            fallbackActive = fallbackActive,
            statusReason = reason
        )
    }
}

/**
 * Stateful, allocation-free emergency Kotlin rate converter supporting both
 * [C.ENCODING_PCM_16BIT] and [C.ENCODING_PCM_FLOAT] with exact rational phase tracking.
 *
 * Used ONLY when the Rust resampler fails mid-stream AFTER Media3 already locked the
 * downstream output sample rate, guaranteeing playback never continues at the wrong speed.
 */
@UnstableApi
internal class KotlinEmergencyResampler(
    inputRate: Int,
    outputRate: Int,
    private val channels: Int
) {
    private val p: Long
    private val q: Long
    private val prevFrame = FloatArray(channels.coerceAtLeast(1))
    private var hasPrev: Boolean = false
    private var cursor: Int = 0
    private var phaseNum: Long = 0L

    init {
        val g = gcd(inputRate.coerceAtLeast(1), outputRate.coerceAtLeast(1))
        p = (outputRate.coerceAtLeast(1) / g).toLong()
        q = (inputRate.coerceAtLeast(1) / g).toLong()
    }

    fun reset() {
        prevFrame.fill(0f)
        hasPrev = false
        cursor = 0
        phaseNum = 0L
    }

    fun expectedOutputFrames(inputFrames: Int): Int {
        if (inputFrames <= 0) return 0
        val startNum = cursor.toLong() * p + phaseNum
        val limitNum = (inputFrames - 1).toLong() * p
        if (startNum > limitNum) return 0
        return ((limitNum - startNum) / q + 1L).toInt()
    }

    fun drainOutputFrames(): Int {
        if (!hasPrev) return 0
        // If cursor == -1 with phaseNum > 0, emit the final frame(s) anchored at prevFrame.
        if (cursor != -1 || phaseNum <= 0L) return 0
        val remainingNum = p - phaseNum
        return ((remainingNum - 1L) / q + 1L).toInt()
    }

    fun advanceWithoutOutput(
        src: ByteBuffer,
        srcOffset: Int,
        inputFrames: Int,
        encoding: Int
    ) {
        if (inputFrames <= 0) return
        saveLastFrame(src, srcOffset, inputFrames - 1, encoding)
        cursor -= inputFrames
    }

    fun process(
        src: ByteBuffer,
        srcOffset: Int,
        inputFrames: Int,
        encoding: Int,
        dstLe: ByteBuffer
    ) {
        if (inputFrames <= 0) return
        val lastIdx = inputFrames - 1

        while (cursor < lastIdx || (cursor == lastIdx && phaseNum == 0L)) {
            val mu = phaseNum.toFloat() / p.toFloat()
            val cIdx = cursor
            var ch = 0
            while (ch < channels) {
                val left = if (cIdx < 0) {
                    if (hasPrev) prevFrame[ch] else readSample(src, srcOffset, 0, ch, encoding)
                } else {
                    readSample(src, srcOffset, cIdx, ch, encoding)
                }
                val sample = if (phaseNum == 0L) {
                    left
                } else {
                    val right = readSample(src, srcOffset, cIdx + 1, ch, encoding)
                    left + (right - left) * mu
                }
                writeSample(dstLe, sample, encoding)
                ch++
            }
            val nextNum = phaseNum + q
            cursor += (nextNum / p).toInt()
            phaseNum = nextNum % p
        }

        saveLastFrame(src, srcOffset, lastIdx, encoding)
        cursor -= inputFrames
    }

    fun drain(encoding: Int, dstLe: ByteBuffer) {
        val count = drainOutputFrames()
        if (count <= 0) return
        var i = 0
        while (i < count) {
            var ch = 0
            while (ch < channels) {
                writeSample(dstLe, prevFrame[ch], encoding)
                ch++
            }
            val nextNum = phaseNum + q
            cursor += (nextNum / p).toInt()
            phaseNum = nextNum % p
            i++
        }
    }

    private fun saveLastFrame(src: ByteBuffer, srcOffset: Int, frameIdx: Int, encoding: Int) {
        var ch = 0
        while (ch < channels) {
            prevFrame[ch] = readSample(src, srcOffset, frameIdx, ch, encoding)
            ch++
        }
        hasPrev = true
    }

    private fun readSample(
        src: ByteBuffer,
        srcOffset: Int,
        frameIdx: Int,
        channel: Int,
        encoding: Int
    ): Float {
        val sampleIndex = frameIdx * channels + channel
        return if (encoding == C.ENCODING_PCM_16BIT) {
            val off = srcOffset + (sampleIndex shl 1)
            val s = (src.get(off).toInt() and 0xFF) or (src.get(off + 1).toInt() shl 8)
            s.toFloat() * PcmFormatConverter.PCM16_INV_SCALE_FLOAT
        } else {
            val off = srcOffset + (sampleIndex shl 2)
            val bits = (src.get(off).toInt() and 0xFF) or
                ((src.get(off + 1).toInt() and 0xFF) shl 8) or
                ((src.get(off + 2).toInt() and 0xFF) shl 16) or
                ((src.get(off + 3).toInt() and 0xFF) shl 24)
            val f = Float.fromBits(bits)
            when {
                f.isNaN() -> 0f
                f.isInfinite() -> if (f > 0f) 1f else -1f
                else -> f
            }
        }
    }

    private fun writeSample(dstLe: ByteBuffer, value: Float, encoding: Int) {
        if (encoding == C.ENCODING_PCM_16BIT) {
            val pcm16 = PcmFormatConverter.float32ToPcm16Int(value)
            dstLe.put((pcm16 and 0xFF).toByte())
            dstLe.put(((pcm16 ushr 8) and 0xFF).toByte())
        } else {
            val safe = if (value.isFinite()) value else 0f
            val bits = safe.toRawBits()
            dstLe.put((bits and 0xFF).toByte())
            dstLe.put(((bits ushr 8) and 0xFF).toByte())
            dstLe.put(((bits ushr 16) and 0xFF).toByte())
            dstLe.put(((bits ushr 24) and 0xFF).toByte())
        }
    }

    private companion object {
        fun gcd(a: Int, b: Int): Int {
            var x = a
            var y = b
            while (y != 0) {
                val t = x % y
                x = y
                y = t
            }
            return x.coerceAtLeast(1)
        }
    }
}
