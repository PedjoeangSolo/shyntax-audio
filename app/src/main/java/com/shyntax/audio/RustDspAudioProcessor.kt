package com.shyntax.audio

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicReference

/**
 * Lock-free handoff of an outgoing track's pre-decoded PCM tail (or explicit clear signal)
 * from the playback coordinator to [RustDspAudioProcessor]'s equal-power crossfade blender.
 */
object CrossfadeTailMailbox {
    data class PendingTail(
        val interleavedSamples: FloatArray,
        val sampleRate: Int,
        val channels: Int
    )

    private sealed interface Command {
        data class Start(val tail: PendingTail) : Command
        data object Clear : Command
    }

    private val pending = AtomicReference<Command?>(null)
    @Volatile var activeSampleRate: Int = 48_000
        internal set
    @Volatile var activeChannels: Int = 2
        internal set

    fun armTail(interleavedSamples: FloatArray, sampleRate: Int, channels: Int) {
        if (interleavedSamples.isEmpty() || sampleRate <= 0 || channels <= 0) return
        pending.set(Command.Start(PendingTail(interleavedSamples, sampleRate, channels)))
    }

    fun requestClear() {
        pending.set(Command.Clear)
    }

    internal fun consume(): Pair<Boolean, PendingTail?> {
        return when (val cmd = pending.getAndSet(null)) {
            null -> false to null
            is Command.Clear -> true to null
            is Command.Start -> false to cmd.tail
        }
    }
}

/**
 * Media3 [AudioProcessor] that hosts the Stage 3 Rust DSP engine in the live
 * playback pipeline with automatic fail-safe fallback to the Kotlin/Android
 * legacy path.
 *
 * # Chain Position & Format Contract
 * Placed as:
 * `ShyntaxResamplerProcessor -> RustDspAudioProcessor -> ShyntaxLimiterProcessor -> ShyntaxAnalyzerProcessor`
 *
 * - Accepts [C.ENCODING_PCM_16BIT] and [C.ENCODING_PCM_FLOAT] (8..384 kHz, 1..8 ch)
 *   regardless of the currently selected mode so switching Legacy / Native / Bypass
 *   takes effect on the very next audio buffer without restarting playback.
 * - Rejects other encodings (24-bit/32-bit packed PCM, 8-bit PCM, encoded passthrough)
 *   by returning [AudioProcessor.AudioFormat.NOT_SET] so they pass untouched without
 *   lossy downconversion, while recording the fallback status honestly.
 *
 * # Real-Time Audio Thread Guarantees
 * - Zero locks: reads parameters via [DspParameterMailbox] (`AtomicReference` + version)
 *   and routing policy via [DspEngineCoordinator.canRunNative].
 * - Zero per-buffer heap allocations: reuses a single direct Float32 working buffer
 *   that grows only when a larger input chunk arrives.
 * - Zero per-band JNI calls: sends one full 236-byte V1 snapshot only when the
 *   mailbox version advances.
 * - Bit-exact pass-through in Bypass, Legacy, and Fallback modes (preserving custom
 *   Float32 NaN payloads and `-0.0f`).
 * - Sticky session fallback: any native failure (missing `.so`, missing symbol,
 *   failed engine create, non-zero JNI status, or runtime exception) latches for
 *   the session, immediately falls back to Legacy without per-buffer retries, and
 *   passes the clean original input buffer downstream.
 */
@UnstableApi
class RustDspAudioProcessor internal constructor(
    private val coordinator: DspEngineCoordinator,
    private val engineFactory: (sampleRate: Int, channels: Int) -> RustDspEngine?
) : BaseAudioProcessor() {

    constructor(coordinator: DspEngineCoordinator) : this(
        coordinator = coordinator,
        engineFactory = { sampleRate, channels -> RustDspBridge.createEngine(sampleRate, channels) }
    )

    private var engine: RustDspEngine? = null
    private var lastAppliedVersion: Long = 0L
    private var lastAppliedProVersion: Long = 0L
    private var lastAppliedIrVersion: Long = -1L
    private var wasProcessingNative: Boolean = false
    private var workBuffer: ByteBuffer? = null
    private var workBufferCapacityBytes: Int = 0
    private val studioMeterScratch = FloatArray(StudioMeterSnapshot.FLOAT_COUNT)
    private var lastStudioMeterNs: Long = 0L

    internal var workBufferAllocationCount: Int = 0
        private set

    internal val hasLiveEngine: Boolean
        get() = engine?.let { !it.isClosed } == true

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        val supported = isSupportedFormat(inputAudioFormat)
        if (!supported) {
            closeEngine()
            wasProcessingNative = false
            coordinator.onFormatConfigured(
                sampleRate = inputAudioFormat.sampleRate,
                channelCount = inputAudioFormat.channelCount,
                encoding = inputAudioFormat.encoding,
                encodingLabel = encodingLabel(inputAudioFormat.encoding),
                supported = false
            )
            return AudioProcessor.AudioFormat.NOT_SET
        }

        val existing = engine
        if (existing != null &&
            (existing.sampleRate != inputAudioFormat.sampleRate ||
                existing.channels != inputAudioFormat.channelCount)
        ) {
            closeEngine()
            wasProcessingNative = false
        }

        CrossfadeTailMailbox.activeSampleRate = inputAudioFormat.sampleRate
        CrossfadeTailMailbox.activeChannels = inputAudioFormat.channelCount
        coordinator.onFormatConfigured(
            sampleRate = inputAudioFormat.sampleRate,
            channelCount = inputAudioFormat.channelCount,
            encoding = inputAudioFormat.encoding,
            encodingLabel = encodingLabel(inputAudioFormat.encoding),
            supported = true
        )
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining <= 0) return

        val snapshot = coordinator.mailbox.current()
        if (!coordinator.canRunNative() || snapshot.requestedMode != DspProcessingMode.NATIVE) {
            wasProcessingNative = false
            passThroughBitExact(inputBuffer, remaining)
            return
        }

        val encoding = inputAudioFormat.encoding
        val bytesPerSample = when (encoding) {
            C.ENCODING_PCM_16BIT -> 2
            C.ENCODING_PCM_FLOAT -> 4
            else -> 0
        }
        val channels = inputAudioFormat.channelCount
        val sampleRate = inputAudioFormat.sampleRate
        if (bytesPerSample == 0 || channels <= 0 || sampleRate <= 0) {
            wasProcessingNative = false
            passThroughBitExact(inputBuffer, remaining)
            return
        }

        val frameBytes = channels * bytesPerSample
        val frameCount = remaining / frameBytes
        if (frameCount <= 0) {
            // Fewer bytes than one complete interleaved frame: preserve verbatim.
            passThroughBitExact(inputBuffer, remaining)
            return
        }

        val activeEngine = ensureNativeEngine(sampleRate, channels)
        if (activeEngine == null) {
            wasProcessingNative = false
            passThroughBitExact(inputBuffer, remaining)
            return
        }

        val reenteringNative = !wasProcessingNative && lastAppliedVersion != 0L
        if (snapshot.version != lastAppliedVersion) {
            val applyStatus = safeApplyParams(activeEngine, snapshot.rustParams)
            if (applyStatus != RustDspBridge.STATUS_OK) {
                failNative(
                    reason = "Gagal menerapkan snapshot native (status=$applyStatus)",
                    permanentLinkage = applyStatus == RustDspBridge.STATUS_NATIVE_UNAVAILABLE
                )
                passThroughBitExact(inputBuffer, remaining)
                return
            }
            lastAppliedVersion = snapshot.version
        }

        val proSnap = ProDspController.current()
        if (proSnap.version != lastAppliedProVersion) {
            val proStatus = safeApplyProExtension(activeEngine, proSnap.settings)
            if (proStatus == RustDspBridge.STATUS_OK) {
                lastAppliedProVersion = proSnap.version
            }
        }

        val irSnap = ConvolverIrMailbox.current()
        if (irSnap.version != lastAppliedIrVersion) {
            val ir = irSnap.ir
            if (ir != null) {
                activeEngine.loadConvolverIr(ir.samples, ir.channels, ir.sampleRate)
            } else {
                activeEngine.clearConvolverIr()
            }
            lastAppliedIrVersion = irSnap.version
        }

        val (clearCrossfade, pendingTail) = CrossfadeTailMailbox.consume()
        if (clearCrossfade) {
            activeEngine.clearCrossfadeTail()
        } else if (pendingTail != null && pendingTail.channels == channels) {
            val adapted = if (pendingTail.sampleRate == sampleRate) {
                pendingTail.interleavedSamples
            } else {
                resampleInterleavedLinear(
                    pendingTail.interleavedSamples,
                    pendingTail.channels,
                    pendingTail.sampleRate,
                    sampleRate
                )
            }
            if (adapted.isNotEmpty()) {
                activeEngine.startCrossfadeTail(adapted)
            }
        }

        if (reenteringNative) {
            val resetStatus = safeResetState(activeEngine)
            if (resetStatus != RustDspBridge.STATUS_OK) {
                failNative(
                    reason = "Gagal mereset state native saat masuk ulang (status=$resetStatus)",
                    permanentLinkage = resetStatus == RustDspBridge.STATUS_NATIVE_UNAVAILABLE
                )
                passThroughBitExact(inputBuffer, remaining)
                return
            }
        }
        wasProcessingNative = true

        val sampleCount = frameCount * channels
        val processedBytes = frameCount * frameBytes
        val inputStart = inputBuffer.position()
        val inputLimit = inputBuffer.limit()

        val work = ensureWorkBuffer(sampleCount shl 2)
        if (encoding == C.ENCODING_PCM_16BIT) {
            PcmFormatConverter.pcm16LeBytesToFloat32Native(inputBuffer, inputStart, work, sampleCount)
        } else {
            PcmFormatConverter.float32LeBytesToNative(inputBuffer, inputStart, work, sampleCount)
        }

        val processStatus = safeProcess(activeEngine, work, sampleCount)
        if (processStatus != RustDspBridge.STATUS_OK) {
            failNative(
                reason = "Pemrosesan native gagal (status=$processStatus)",
                permanentLinkage = processStatus == RustDspBridge.STATUS_NATIVE_UNAVAILABLE
            )
            // Original inputBuffer bytes at [inputStart, inputLimit) are intact; pass through verbatim.
            inputBuffer.limit(inputLimit)
            inputBuffer.position(inputStart)
            passThroughBitExact(inputBuffer, remaining)
            return
        }

        val nowNs = System.nanoTime()
        if (nowNs - lastStudioMeterNs >= STUDIO_METER_INTERVAL_NS) {
            lastStudioMeterNs = nowNs
            activeEngine.readStudioMeter(studioMeterScratch)?.let { snap ->
                StudioMeterState.publish(snap)
            }
        }

        val output = replaceOutputBuffer(remaining).order(ByteOrder.LITTLE_ENDIAN)
        if (encoding == C.ENCODING_PCM_16BIT) {
            PcmFormatConverter.float32NativeToPcm16LeBytes(work, output, sampleCount)
        } else {
            PcmFormatConverter.float32NativeToLeBytes(work, output, sampleCount)
        }

        // Preserve any incomplete trailing bytes verbatim rather than dropping data silently.
        var tail = inputStart + processedBytes
        while (tail < inputLimit) {
            output.put(inputBuffer.get(tail))
            tail++
        }
        output.flip()
        inputBuffer.position(inputLimit)
    }

    override fun onFlush() {
        lastStudioMeterNs = 0L
        val currentEngine = engine ?: return
        if (currentEngine.isClosed) return
        val status = safeResetState(currentEngine)
        if (status != RustDspBridge.STATUS_OK) {
            failNative(
                reason = "Reset state native gagal saat flush/seek (status=$status)",
                permanentLinkage = status == RustDspBridge.STATUS_NATIVE_UNAVAILABLE
            )
        }
    }

    override fun onReset() {
        closeEngine()
        wasProcessingNative = false
        workBuffer = null
        workBufferCapacityBytes = 0
        lastStudioMeterNs = 0L
        StudioMeterState.reset()
        coordinator.onProcessorReset()
    }

    /**
     * Explicit idempotent teardown hook for [PlaybackService.onDestroy] as a safety
     * net alongside Media3's [onReset].
     */
    fun release() {
        closeEngine()
        wasProcessingNative = false
    }

    private fun ensureNativeEngine(sampleRate: Int, channels: Int): RustDspEngine? {
        val existing = engine
        if (existing != null && !existing.isClosed &&
            existing.sampleRate == sampleRate && existing.channels == channels
        ) {
            return existing
        }
        closeEngine()
        val created = try {
            engineFactory(sampleRate, channels)
        } catch (e: LinkageError) {
            failNative(
                reason = "Simbol native gagal ditautkan saat create (${e.message ?: e.javaClass.simpleName})",
                permanentLinkage = true
            )
            return null
        } catch (e: RuntimeException) {
            failNative(
                reason = "Pengecualian saat membuat mesin native (${e.message ?: e.javaClass.simpleName})",
                permanentLinkage = false
            )
            return null
        }
        if (created == null) {
            failNative(
                reason = "Gagal membuat handle mesin native ($sampleRate Hz, $channels ch)",
                permanentLinkage = false
            )
            return null
        }
        engine = created
        lastAppliedVersion = 0L
        lastAppliedProVersion = 0L
        lastAppliedIrVersion = -1L
        coordinator.onNativeEngineActiveChanged(true)
        return created
    }

    private fun ensureWorkBuffer(requiredBytes: Int): ByteBuffer {
        val current = workBuffer
        if (current != null && workBufferCapacityBytes >= requiredBytes) {
            current.clear()
            return current
        }
        val allocated = ByteBuffer.allocateDirect(requiredBytes).order(ByteOrder.nativeOrder())
        workBuffer = allocated
        workBufferCapacityBytes = requiredBytes
        workBufferAllocationCount++
        return allocated
    }

    private fun passThroughBitExact(inputBuffer: ByteBuffer, remaining: Int) {
        if (remaining <= 0) return
        val output = replaceOutputBuffer(remaining)
        output.put(inputBuffer)
        output.flip()
    }

    private fun safeApplyParams(target: RustDspEngine, params: RustDspParams): Int {
        return try {
            target.applyParams(params)
        } catch (_: LinkageError) {
            RustDspBridge.STATUS_NATIVE_UNAVAILABLE
        } catch (_: RuntimeException) {
            RustDspBridge.STATUS_INTERNAL_PANIC
        }
    }

    private fun safeApplyProExtension(target: RustDspEngine, settings: ProDspSettings): Int {
        return try {
            target.applyProExtension(settings)
        } catch (_: LinkageError) {
            RustDspBridge.STATUS_NATIVE_UNAVAILABLE
        } catch (_: RuntimeException) {
            RustDspBridge.STATUS_INTERNAL_PANIC
        }
    }

    private fun safeProcess(target: RustDspEngine, buffer: ByteBuffer, sampleCount: Int): Int {
        return try {
            target.process(buffer, sampleCount)
        } catch (_: LinkageError) {
            RustDspBridge.STATUS_NATIVE_UNAVAILABLE
        } catch (_: RuntimeException) {
            RustDspBridge.STATUS_INTERNAL_PANIC
        }
    }

    private fun safeResetState(target: RustDspEngine): Int {
        return try {
            target.resetState()
        } catch (_: LinkageError) {
            RustDspBridge.STATUS_NATIVE_UNAVAILABLE
        } catch (_: RuntimeException) {
            RustDspBridge.STATUS_INTERNAL_PANIC
        }
    }

    private fun failNative(reason: String, permanentLinkage: Boolean) {
        closeEngine()
        wasProcessingNative = false
        coordinator.reportNativeFailureFromAudioThread(
            reason = reason,
            permanentLinkage = permanentLinkage
        )
    }

    private fun closeEngine() {
        val existing = engine
        engine = null
        lastAppliedVersion = 0L
        lastAppliedProVersion = 0L
        lastAppliedIrVersion = -1L
        if (existing != null) {
            runCatching { existing.close() }
            coordinator.onNativeEngineActiveChanged(false)
        }
    }

    companion object {
        private const val STUDIO_METER_INTERVAL_NS = 65_000_000L // ~15 Hz throttled UI studio telemetry

        fun isSupportedFormat(format: AudioProcessor.AudioFormat): Boolean {
            if (format.sampleRate !in RustDspBridge.MIN_SAMPLE_RATE..RustDspBridge.MAX_SAMPLE_RATE) {
                return false
            }
            if (format.channelCount !in RustDspBridge.MIN_CHANNELS..RustDspBridge.MAX_CHANNELS) {
                return false
            }
            return format.encoding == C.ENCODING_PCM_16BIT ||
                format.encoding == C.ENCODING_PCM_FLOAT
        }

        fun encodingLabel(encoding: Int): String = when (encoding) {
            C.ENCODING_PCM_8BIT -> "8-bit PCM"
            C.ENCODING_PCM_16BIT -> "16-bit PCM"
            C.ENCODING_PCM_24BIT -> "24-bit packed PCM"
            C.ENCODING_PCM_24BIT_BIG_ENDIAN -> "24-bit BE PCM"
            C.ENCODING_PCM_32BIT -> "32-bit PCM"
            C.ENCODING_PCM_32BIT_BIG_ENDIAN -> "32-bit BE PCM"
            C.ENCODING_PCM_FLOAT -> "32-bit Float PCM"
            C.ENCODING_AC3 -> "AC-3 passthrough"
            C.ENCODING_E_AC3 -> "E-AC-3 passthrough"
            C.ENCODING_DTS -> "DTS passthrough"
            C.ENCODING_INVALID -> "Tidak valid"
            else -> "Encoding $encoding"
        }

        internal fun resampleInterleavedLinear(
            src: FloatArray,
            channels: Int,
            srcRate: Int,
            dstRate: Int
        ): FloatArray {
            if (src.isEmpty() || channels <= 0 || srcRate <= 0 || dstRate <= 0) return FloatArray(0)
            if (srcRate == dstRate) return src
            val srcFrames = src.size / channels
            if (srcFrames <= 1) return src
            val dstFrames = ((srcFrames.toDouble() * dstRate) / srcRate).toInt().coerceIn(1, 1_152_000)
            val out = FloatArray(dstFrames * channels)
            val step = srcRate.toDouble() / dstRate.toDouble()
            val lastIdx = srcFrames - 1
            for (f in 0 until dstFrames) {
                val pos = f * step
                val i0 = pos.toInt().coerceIn(0, lastIdx)
                val i1 = (i0 + 1).coerceAtMost(lastIdx)
                val frac = (pos - i0).toFloat()
                val inv = 1f - frac
                val base0 = i0 * channels
                val base1 = i1 * channels
                val outBase = f * channels
                for (ch in 0 until channels) {
                    out[outBase + ch] = src[base0 + ch] * inv + src[base1 + ch] * frac
                }
            }
            return out
        }
    }
}
