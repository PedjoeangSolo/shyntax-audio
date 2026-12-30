package com.shyntax.audio

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

/**
 * AAudio sharing mode codes matching Android NDK `AAudio.h` and `rust-dsp/src/aaudio.rs`.
 */
enum class AAudioSharingMode(val code: Int, val label: String) {
    EXCLUSIVE(0, "Eksklusif (Direct)"),
    SHARED(1, "Shared (Mixer Sistem)"),
    UNKNOWN(-1, "AudioTrack Fallback");

    companion object {
        fun fromCode(code: Int): AAudioSharingMode = entries.firstOrNull { it.code == code } ?: UNKNOWN
    }
}

/**
 * Honest runtime telemetry for AAudio output, displayed in Output Settings & Audio Diagnostics.
 */
data class AAudioRuntimeSnapshot(
    val requestedEnabled: Boolean = false,
    val active: Boolean = false,
    val sharingMode: AAudioSharingMode = AAudioSharingMode.UNKNOWN,
    val performanceMode: Int = 0,
    val sampleRateHz: Int = 0,
    val channelCount: Int = 0,
    val encodingLabel: String = "—",
    val framesPerBurst: Int = 0,
    val bufferCapacityFrames: Int = 0,
    val xrunCount: Int = 0,
    val statusMessage: String = "Nonaktif (menggunakan Android AudioTrack)"
) {
    val isExclusiveGranted: Boolean
        get() = active && sharingMode == AAudioSharingMode.EXCLUSIVE

    val estimatedBurstMs: Float
        get() = if (sampleRateHz > 0 && framesPerBurst > 0) {
            framesPerBurst * 1000f / sampleRateHz
        } else {
            0f
        }

    companion object {
        val INITIAL = AAudioRuntimeSnapshot()
    }
}

/**
 * Persistence store for AAudio Exclusive toggle. Included in `AppBackupManager`.
 */
object AAudioExclusiveSettingsStore {
    const val PREFS = "shyntax_aaudio"
    private const val KEY_ENABLED = "exclusive_enabled"

    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, false)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ENABLED, enabled)
            .apply()
    }
}

/**
 * Mockable native AAudio backend abstraction (backed by `RustDspBridge` JNI `dlopen("libaaudio.so")`).
 */
interface AAudioNativeBackend {
    fun probe(sampleRate: Int, channels: Int, outStats: IntArray): Int
    fun open(sampleRate: Int, channels: Int, format: Int, requestExclusive: Boolean, outStats: IntArray): Long
    fun start(handle: Long): Int
    fun pause(handle: Long): Int
    fun flush(handle: Long): Int
    fun write(handle: Long, buffer: ByteBuffer, byteOffset: Int, numFrames: Int, bytesPerFrame: Int, timeoutNs: Long): Int
    fun getStats(handle: Long, outStats: IntArray): Int
    fun close(handle: Long)

    companion object {
        const val AAUDIO_OK = 0
        const val AAUDIO_FORMAT_PCM_I16 = 1
        const val AAUDIO_FORMAT_PCM_FLOAT = 2
        const val AAUDIO_PERFORMANCE_MODE_LOW_LATENCY = 12
        const val STATS_LEN = 10
    }
}

internal object AAudioJniBackend : AAudioNativeBackend {
    override fun probe(sampleRate: Int, channels: Int, outStats: IntArray): Int =
        RustDspBridge.aaudioProbe(sampleRate, channels, outStats)

    override fun open(
        sampleRate: Int,
        channels: Int,
        format: Int,
        requestExclusive: Boolean,
        outStats: IntArray
    ): Long = RustDspBridge.aaudioOpen(sampleRate, channels, format, requestExclusive, outStats)

    override fun start(handle: Long): Int = RustDspBridge.aaudioStart(handle)
    override fun pause(handle: Long): Int = RustDspBridge.aaudioPause(handle)
    override fun flush(handle: Long): Int = RustDspBridge.aaudioFlush(handle)
    override fun write(
        handle: Long,
        buffer: ByteBuffer,
        byteOffset: Int,
        numFrames: Int,
        bytesPerFrame: Int,
        timeoutNs: Long
    ): Int = RustDspBridge.aaudioWrite(handle, buffer, byteOffset, numFrames, bytesPerFrame, timeoutNs)

    override fun getStats(handle: Long, outStats: IntArray): Int =
        RustDspBridge.aaudioGetStats(handle, outStats)

    override fun close(handle: Long) = RustDspBridge.aaudioClose(handle)
}

/**
 * Global controller & honest live telemetry holder for AAudio Exclusive output.
 */
object AAudioExclusiveController {
    @Volatile
    private var enabledFlag: Boolean = false

    private val snapshotRef = AtomicReference(AAudioRuntimeSnapshot.INITIAL)

    var runtimeSnapshot by mutableStateOf(AAudioRuntimeSnapshot.INITIAL)
        private set

    val isEnabled: Boolean
        get() = enabledFlag

    fun currentSnapshot(): AAudioRuntimeSnapshot = snapshotRef.get()

    fun initialize(context: Context) {
        val app = context.applicationContext ?: context
        enabledFlag = AAudioExclusiveSettingsStore.isEnabled(app) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
        publish(
            if (enabledFlag) {
                AAudioRuntimeSnapshot(
                    requestedEnabled = true,
                    active = false,
                    statusMessage = "Siap — akan diaktifkan pada trek berikutnya"
                )
            } else {
                AAudioRuntimeSnapshot.INITIAL
            }
        )
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        val app = context.applicationContext ?: context
        val supportedApi = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
        enabledFlag = enabled && supportedApi
        AAudioExclusiveSettingsStore.setEnabled(app, enabledFlag)
        publish(
            when {
                !enabled -> AAudioRuntimeSnapshot.INITIAL
                !supportedApi -> AAudioRuntimeSnapshot(
                    requestedEnabled = false,
                    active = false,
                    statusMessage = "Memerlukan Android 8.0 (API 26+) — menggunakan AudioTrack"
                )
                BitPerfectUsbController.isEnabled -> AAudioRuntimeSnapshot(
                    requestedEnabled = true,
                    active = false,
                    statusMessage = "Ditangguhkan sementara karena Bit-Perfect USB aktif"
                )
                else -> AAudioRuntimeSnapshot(
                    requestedEnabled = true,
                    active = false,
                    statusMessage = "Diaktifkan — berlaku pada mulai/rekalkulasi pemutaran berikutnya"
                )
            }
        )
    }

    internal fun setEnabledForTesting(enabled: Boolean) {
        enabledFlag = enabled
    }

    /**
     * Runs a quick non-disruptive capability probe via `libaaudio.so` and returns an honest report.
     */
    fun probeDevice(
        sampleRate: Int = 48_000,
        channels: Int = 2,
        backend: AAudioNativeBackend = AAudioJniBackend
    ): AAudioRuntimeSnapshot {
        val stats = IntArray(AAudioNativeBackend.STATS_LEN)
        val result = runCatching { backend.probe(sampleRate, channels, stats) }.getOrDefault(-900)
        val snapshot = if (result == AAudioNativeBackend.AAUDIO_OK) {
            val mode = AAudioSharingMode.fromCode(stats[1])
            val perf = stats[2]
            val sr = stats[3]
            val ch = stats[4]
            val burst = stats[6]
            val cap = stats[7]
            val msg = if (mode == AAudioSharingMode.EXCLUSIVE) {
                "Didukung: AAudio Eksklusif (${sr / 1000} kHz • burst $burst frame)"
            } else {
                "AAudio tersedia dalam mode Shared oleh HAL perangkat (burst $burst frame)"
            }
            AAudioRuntimeSnapshot(
                requestedEnabled = enabledFlag,
                active = false,
                sharingMode = mode,
                performanceMode = perf,
                sampleRateHz = sr,
                channelCount = ch,
                encodingLabel = if (stats[5] == AAudioNativeBackend.AAUDIO_FORMAT_PCM_FLOAT) "PCM Float32" else "PCM 16-bit",
                framesPerBurst = burst,
                bufferCapacityFrames = cap,
                xrunCount = stats[8],
                statusMessage = msg
            )
        } else {
            AAudioRuntimeSnapshot(
                requestedEnabled = enabledFlag,
                active = false,
                sharingMode = AAudioSharingMode.UNKNOWN,
                statusMessage = "AAudio tidak tersedia di perangkat/environment ini (kode $result) — aman fallback ke AudioTrack"
            )
        }
        publish(snapshot)
        return snapshot
    }

    internal fun publish(next: AAudioRuntimeSnapshot) {
        snapshotRef.set(next)
        val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull()
        if (mainLooper == null || Looper.myLooper() == mainLooper) {
            if (runtimeSnapshot != next) runtimeSnapshot = next
        } else {
            Handler(mainLooper).post {
                val latest = snapshotRef.get()
                if (runtimeSnapshot != latest) runtimeSnapshot = latest
            }
        }
    }
}

/**
 * Media3 [ForwardingAudioSink] wrapper that routes PCM 16-bit / Float32 playback through
 * Android NDK **AAudio Exclusive** (`libaaudio.so` via JNI `dlopen`) when requested, while
 * preserving the full Shyntax DSP processor chain (Resampler -> Rust Pro DSP -> Limiter ->
 * Analyzer -> Anti-Pop) and falling back cleanly to the wrapped [DefaultAudioSink] on any
 * unsupported format, Bit-Perfect USB mode, non-unity speed/pitch, or runtime disconnect.
 */
@UnstableApi
class ShyntaxAAudioExclusiveSink(
    private val delegateSink: AudioSink,
    private val dspProcessors: List<AudioProcessor>,
    private val backend: AAudioNativeBackend = AAudioJniBackend,
    private val isExclusiveEnabledProvider: () -> Boolean = { AAudioExclusiveController.isEnabled },
    private val isBitPerfectUsbProvider: () -> Boolean = { BitPerfectUsbController.isEnabled }
) : ForwardingAudioSink(delegateSink) {

    private var aaudioHandle: Long = 0L
    private var aaudioActive: Boolean = false
    private var aaudioStarted: Boolean = false
    private var isPlaying: Boolean = false
    private var volume: Float = 1.0f
    private var playbackParameters: PlaybackParameters = PlaybackParameters.DEFAULT
    private var inputEnded: Boolean = false

    private var configuredInputFormat: Format? = null
    private var configuredBufferSize: Int = 0
    private var configuredOutputChannels: IntArray? = null

    private var outSampleRate: Int = 48_000
    private var outChannels: Int = 2
    private var outEncoding: Int = C.ENCODING_PCM_FLOAT
    private var outBytesPerFrame: Int = 8
    private var activeProcessors: List<AudioProcessor> = emptyList()

    private var startPresentationUs: Long = C.TIME_UNSET
    private var writtenFrames: Long = 0L
    private var writeCounter: Int = 0
    private var consecutiveZeroWrites: Int = 0
    private var directScratch: ByteBuffer? = null
    private var pendingOutput: ByteBuffer? = null
    private val statsScratch = IntArray(AAudioNativeBackend.STATS_LEN)

    private data class WriteOutcome(
        val writtenFrames: Int,
        val errorCode: Int
    )

    val isAAudioStreamActive: Boolean
        get() = aaudioActive && aaudioHandle != 0L

    override fun configure(inputFormat: Format, specifiedBufferSize: Int, outputChannels: IntArray?) {
        val wasAAudioActive = aaudioActive || aaudioHandle != 0L
        closeAAudioStream()
        configuredInputFormat = inputFormat
        configuredBufferSize = specifiedBufferSize
        configuredOutputChannels = outputChannels
        inputEnded = false
        startPresentationUs = C.TIME_UNSET
        writtenFrames = 0L
        writeCounter = 0

        val wantsAAudio = isExclusiveEnabledProvider()
        val bitPerfectActive = isBitPerfectUsbProvider()
        val unityPlayback = playbackParameters.speed == 1f && playbackParameters.pitch == 1f
        val supportedPcm = inputFormat.pcmEncoding == C.ENCODING_PCM_FLOAT ||
            inputFormat.pcmEncoding == C.ENCODING_PCM_16BIT

        if (!wantsAAudio || bitPerfectActive || !unityPlayback || !supportedPcm ||
            inputFormat.sampleRate !in 8_000..384_000 || inputFormat.channelCount !in 1..8
        ) {
            if (wasAAudioActive) {
                resetSharedProcessors()
                super.reset()
            }
            if (wantsAAudio) {
                val reason = when {
                    bitPerfectActive -> "Ditangguhkan: Bit-Perfect USB sedang aktif (AudioTrack)"
                    !unityPlayback -> "Fallback AudioTrack: Tempo/Pitch aktif"
                    !supportedPcm -> "Fallback AudioTrack: format PCM tidak didukung AAudio langsung"
                    else -> "Fallback AudioTrack: konfigurasi stream di luar batas AAudio"
                }
                AAudioExclusiveController.publish(
                    AAudioRuntimeSnapshot(requestedEnabled = true, active = false, statusMessage = reason)
                )
            }
            super.configure(inputFormat, specifiedBufferSize, outputChannels)
            if (wasAAudioActive && isPlaying) {
                super.play()
            }
            return
        }

        // Reset shared processors before configuring them for AAudio so no stale DefaultAudioSink state remains.
        resetSharedProcessors()

        // Configure Shyntax DSP processors (Resampler -> Rust Pro DSP -> Limiter -> Analyzer -> AntiPop)
        val configuredList = ArrayList<AudioProcessor>(dspProcessors.size)
        var fmt = AudioProcessor.AudioFormat(
            inputFormat.sampleRate,
            inputFormat.channelCount,
            inputFormat.pcmEncoding
        )
        var pipelineOk = true
        for (proc in dspProcessors) {
            try {
                val next = proc.configure(fmt)
                if (next != AudioProcessor.AudioFormat.NOT_SET && proc.isActive()) {
                    configuredList.add(proc)
                    fmt = next
                }
            } catch (_: Exception) {
                pipelineOk = false
                break
            }
        }
        val aaudioFormat = when (fmt.encoding) {
            C.ENCODING_PCM_FLOAT -> AAudioNativeBackend.AAUDIO_FORMAT_PCM_FLOAT
            C.ENCODING_PCM_16BIT -> AAudioNativeBackend.AAUDIO_FORMAT_PCM_I16
            else -> 0
        }

        if (!pipelineOk || aaudioFormat == 0) {
            fallbackToDelegate("Fallback AudioTrack: pipeline DSP tidak cocok dengan format AAudio")
            return
        }

        val handle = runCatching {
            backend.open(fmt.sampleRate, fmt.channelCount, aaudioFormat, true, statsScratch)
        }.getOrDefault(0L)

        if (handle == 0L) {
            fallbackToDelegate("Fallback AudioTrack: perangkat menolak pembukaan stream AAudio (kode ${statsScratch[0]})")
            return
        }

        // Verify the HAL granted the exact sample rate, channel count, and PCM format we are about to write.
        // AAudio treats builder sample rate / format as hints and may silently alter them on some HALs.
        val grantedRate = statsScratch[3]
        val grantedCh = statsScratch[4]
        val grantedFmt = statsScratch[5]
        val rateMismatch = grantedRate > 0 && grantedRate != fmt.sampleRate
        val chMismatch = grantedCh > 0 && grantedCh != fmt.channelCount
        val fmtMismatch = grantedFmt > 0 && grantedFmt != aaudioFormat
        if (rateMismatch || chMismatch || fmtMismatch) {
            runCatching { backend.close(handle) }
            val grantedFmtLabel = when (grantedFmt) {
                AAudioNativeBackend.AAUDIO_FORMAT_PCM_FLOAT -> "Float32"
                AAudioNativeBackend.AAUDIO_FORMAT_PCM_I16 -> "PCM16"
                else -> "fmt=$grantedFmt"
            }
            fallbackToDelegate(
                "Fallback AudioTrack: HAL AAudio mengembalikan ${grantedRate} Hz ${grantedCh}ch $grantedFmtLabel " +
                    "(sumber ${fmt.sampleRate} Hz ${fmt.channelCount}ch)"
            )
            return
        }

        aaudioHandle = handle
        aaudioActive = true
        aaudioStarted = false
        outSampleRate = fmt.sampleRate
        outChannels = fmt.channelCount
        outEncoding = fmt.encoding
        outBytesPerFrame = outChannels * if (outEncoding == C.ENCODING_PCM_FLOAT) 4 else 2
        activeProcessors = configuredList
        for (proc in activeProcessors) {
            proc.flush()
        }

        publishLiveStats()
        if (isPlaying) {
            val startStatus = runCatching { backend.start(handle) }.getOrDefault(-900)
            if (startStatus == AAudioNativeBackend.AAUDIO_OK) {
                aaudioStarted = true
            } else {
                fallbackMidStream("AAudio start gagal (kode $startStatus) — beralih aman ke AudioTrack")
            }
        }
    }

    override fun play() {
        isPlaying = true
        if (aaudioActive && aaudioHandle != 0L) {
            if (!aaudioStarted) {
                val status = runCatching { backend.start(aaudioHandle) }.getOrDefault(-900)
                if (status == AAudioNativeBackend.AAUDIO_OK) {
                    aaudioStarted = true
                } else {
                    fallbackMidStream("AAudio start gagal (kode $status) — beralih aman ke AudioTrack")
                }
            }
        } else {
            super.play()
        }
    }

    override fun pause() {
        isPlaying = false
        if (aaudioActive && aaudioHandle != 0L) {
            if (aaudioStarted) {
                runCatching { backend.pause(aaudioHandle) }
                aaudioStarted = false
            }
        } else {
            super.pause()
        }
    }

    override fun handleDiscontinuity() {
        startPresentationUs = C.TIME_UNSET
        writtenFrames = 0L
        if (!aaudioActive) super.handleDiscontinuity()
    }

    override fun handleBuffer(
        buffer: ByteBuffer,
        presentationTimeUs: Long,
        encodedAccessUnitCount: Int
    ): Boolean {
        if (!aaudioActive || aaudioHandle == 0L) {
            return super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
        }
        // Do not consume caller buffers or write to an OPEN/PAUSED AAudio stream before play().
        if (!isPlaying) {
            return false
        }
        if (!aaudioStarted) {
            val status = runCatching { backend.start(aaudioHandle) }.getOrDefault(-900)
            if (status != AAudioNativeBackend.AAUDIO_OK) {
                fallbackMidStream("AAudio start gagal (kode $status) — beralih aman ke AudioTrack")
                return super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
            }
            aaudioStarted = true
        }
        if (startPresentationUs == C.TIME_UNSET) {
            startPresentationUs = presentationTimeUs
            writtenFrames = 0L
        }

        // First drain any pending tail left over from a prior partial AAudio write.
        val pending = pendingOutput
        if (pending != null && pending.hasRemaining()) {
            val outcome = writeBufferChunkToAAudio(pending, applyVolume = false, allowQuickRetry = true)
            if (outcome.errorCode < 0) {
                fallbackMidStream("AAudio terputus/error saat tulis (kode ${outcome.errorCode}) — beralih aman ke AudioTrack")
                return super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
            }
            if (pending.hasRemaining()) {
                if (outcome.writtenFrames == 0) {
                    consecutiveZeroWrites++
                    if (consecutiveZeroWrites >= MAX_ZERO_WRITE_CALLS) {
                        fallbackMidStream("AAudio tidak menerima data audio (timeout) — beralih aman ke AudioTrack")
                        return super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
                    }
                } else {
                    consecutiveZeroWrites = 0
                }
                return false
            }
            pendingOutput = null
            consecutiveZeroWrites = 0
        }

        if (!buffer.hasRemaining()) return true

        // Save caller buffer bounds so we can hand the exact untouched buffer to DefaultAudioSink
        // if AAudio rejects the very first write of this chunk (zero double-DSP, zero buffer aliasing).
        val savedPos = buffer.position()
        val savedLimit = buffer.limit()
        val processed = processThroughDsp(buffer)
        if (!processed.hasRemaining()) return true

        val isInitialStreamWrite = writtenFrames == 0L
        val outcome = writeBufferChunkToAAudio(
            buf = processed,
            applyVolume = true,
            allowQuickRetry = true,
            maxZeroRetries = if (isInitialStreamWrite) INITIAL_ZERO_RETRIES else NORMAL_ZERO_RETRIES
        )

        if (outcome.errorCode < 0) {
            if (outcome.writtenFrames == 0) {
                buffer.limit(savedLimit)
                buffer.position(savedPos)
                fallbackMidStream("AAudio gagal menulis (kode ${outcome.errorCode}) — beralih aman ke AudioTrack")
                return super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
            }
            // Part of this chunk already reached AAudio; drop only the torn tail and switch cleanly
            // to DefaultAudioSink for the next Media3 buffer without re-feeding DSP output.
            fallbackMidStream("AAudio terputus saat tulis (kode ${outcome.errorCode}) — beralih aman ke AudioTrack")
            return true
        }

        if (outcome.writtenFrames == 0 && processed.hasRemaining()) {
            consecutiveZeroWrites++
            if (isInitialStreamWrite || consecutiveZeroWrites >= MAX_ZERO_WRITE_CALLS) {
                buffer.limit(savedLimit)
                buffer.position(savedPos)
                fallbackMidStream("AAudio tidak menerima data audio (timeout) — beralih aman ke AudioTrack")
                return super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
            }
            stashPendingOutput(processed, applyVolume = true)
            return true
        }

        consecutiveZeroWrites = 0
        if (processed.hasRemaining()) {
            stashPendingOutput(processed, applyVolume = true)
        }
        return true
    }

    override fun playToEndOfStream() {
        if (!aaudioActive || aaudioHandle == 0L) {
            super.playToEndOfStream()
            return
        }
        if (!inputEnded) {
            inputEnded = true
            val pending = pendingOutput
            if (pending != null && pending.hasRemaining() && aaudioStarted) {
                writeBufferChunkToAAudio(pending, applyVolume = false, allowQuickRetry = true)
                pendingOutput = null
            }
            for (proc in activeProcessors) {
                proc.queueEndOfStream()
                val tail = proc.getOutput()
                if (tail.hasRemaining() && aaudioStarted) {
                    writeBufferChunkToAAudio(tail, applyVolume = true, allowQuickRetry = true)
                }
            }
        }
    }

    override fun isEnded(): Boolean {
        if (!aaudioActive) return super.isEnded()
        return inputEnded && (pendingOutput?.hasRemaining() != true)
    }

    override fun hasPendingData(): Boolean {
        if (!aaudioActive) return super.hasPendingData()
        return (pendingOutput?.hasRemaining() == true) || (writtenFrames > 0L && !inputEnded)
    }

    override fun getCurrentPositionUs(sourceEnded: Boolean): Long {
        if (!aaudioActive || aaudioHandle == 0L) {
            return super.getCurrentPositionUs(sourceEnded)
        }
        if (startPresentationUs == C.TIME_UNSET || outSampleRate <= 0) {
            return AudioSink.CURRENT_POSITION_NOT_SET
        }
        val elapsedUs = (writtenFrames * 1_000_000L) / outSampleRate.toLong()
        return startPresentationUs + elapsedUs
    }

    override fun setPlaybackParameters(playbackParameters: PlaybackParameters) {
        this.playbackParameters = playbackParameters
        super.setPlaybackParameters(playbackParameters)
    }

    override fun getPlaybackParameters(): PlaybackParameters =
        if (aaudioActive) playbackParameters else super.getPlaybackParameters()

    override fun setVolume(volume: Float) {
        this.volume = volume.coerceIn(0f, 1f)
        super.setVolume(this.volume)
    }

    override fun flush() {
        startPresentationUs = C.TIME_UNSET
        writtenFrames = 0L
        inputEnded = false
        pendingOutput = null
        consecutiveZeroWrites = 0
        if (aaudioActive && aaudioHandle != 0L) {
            for (proc in activeProcessors) {
                proc.flush()
            }
            if (aaudioStarted) {
                runCatching { backend.pause(aaudioHandle) }
                aaudioStarted = false
            }
            runCatching { backend.flush(aaudioHandle) }
        } else {
            super.flush()
        }
    }

    override fun reset() {
        val wasAAudioActive = aaudioActive || aaudioHandle != 0L
        closeAAudioStream()
        if (wasAAudioActive) {
            resetSharedProcessors()
        }
        isPlaying = false
        super.reset()
    }

    override fun release() {
        val wasAAudioActive = aaudioActive || aaudioHandle != 0L
        closeAAudioStream()
        if (wasAAudioActive) {
            resetSharedProcessors()
        }
        isPlaying = false
        super.release()
    }

    private fun processThroughDsp(input: ByteBuffer): ByteBuffer {
        var current = input
        for (proc in activeProcessors) {
            if (!proc.isActive()) continue
            proc.queueInput(current)
            current = proc.getOutput()
            if (!current.hasRemaining()) break
        }
        return current
    }

    private fun writeBufferChunkToAAudio(
        buf: ByteBuffer,
        applyVolume: Boolean,
        allowQuickRetry: Boolean,
        maxZeroRetries: Int = NORMAL_ZERO_RETRIES
    ): WriteOutcome {
        val totalBytes = buf.remaining()
        val frameCount = totalBytes / outBytesPerFrame
        if (frameCount <= 0) {
            buf.position(buf.limit())
            return WriteOutcome(0, AAudioNativeBackend.AAUDIO_OK)
        }
        val alignedBytes = frameCount * outBytesPerFrame
        val scaleGain = applyVolume && volume < 0.9999f
        val needsCopy = !buf.isDirect || scaleGain
        val targetBuf: ByteBuffer
        val offset: Int
        if (needsCopy) {
            val scratch = ensureDirectScratch(alignedBytes)
            copyPcmWithOptionalGain(buf, alignedBytes, scaleGain, scratch)
            targetBuf = scratch
            offset = 0
        } else {
            targetBuf = buf
            offset = buf.position()
        }

        val handle = aaudioHandle
        var writtenTotal = 0
        var zeroAttempts = 0
        val maxZeros = if (allowQuickRetry) maxZeroRetries else 1
        while (writtenTotal < frameCount) {
            val remainingFrames = frameCount - writtenTotal
            val writeOffset = offset + writtenTotal * outBytesPerFrame
            val result = runCatching {
                backend.write(handle, targetBuf, writeOffset, remainingFrames, outBytesPerFrame, WRITE_TIMEOUT_NS)
            }.getOrDefault(-900)
            if (result < 0) {
                if (writtenTotal > 0) {
                    buf.position(buf.position() + writtenTotal * outBytesPerFrame)
                    writtenFrames += writtenTotal.toLong()
                }
                return WriteOutcome(writtenTotal, result)
            }
            if (result == 0) {
                zeroAttempts++
                if (zeroAttempts >= maxZeros) {
                    break
                }
                continue
            }
            zeroAttempts = 0
            writtenTotal += result
        }
        if (writtenTotal > 0) {
            buf.position(buf.position() + writtenTotal * outBytesPerFrame)
            writtenFrames += writtenTotal.toLong()
            writeCounter++
            if ((writeCounter and 31) == 0) {
                publishLiveStats()
            }
        }
        return WriteOutcome(writtenTotal, AAudioNativeBackend.AAUDIO_OK)
    }

    private fun stashPendingOutput(src: ByteBuffer, applyVolume: Boolean) {
        val totalBytes = src.remaining()
        val frameCount = totalBytes / outBytesPerFrame
        if (frameCount <= 0) {
            src.position(src.limit())
            pendingOutput = null
            return
        }
        val alignedBytes = frameCount * outBytesPerFrame
        val existing = pendingOutput
        val dst = if (existing != null && existing.capacity() >= alignedBytes) {
            existing.clear()
            existing
        } else {
            ByteBuffer.allocateDirect(alignedBytes).order(ByteOrder.nativeOrder()).also {
                pendingOutput = it
            }
        }
        copyPcmWithOptionalGain(src, alignedBytes, applyVolume && volume < 0.9999f, dst)
        src.position(src.position() + alignedBytes)
    }

    private fun copyPcmWithOptionalGain(
        src: ByteBuffer,
        alignedBytes: Int,
        scaleGain: Boolean,
        dst: ByteBuffer
    ) {
        val srcPos = src.position()
        if (!scaleGain) {
            val dup = src.duplicate()
            dup.limit(srcPos + alignedBytes)
            dst.put(dup)
        } else if (outEncoding == C.ENCODING_PCM_FLOAT) {
            val gain = volume
            val view = src.duplicate().order(ByteOrder.LITTLE_ENDIAN)
            val samples = alignedBytes / 4
            for (i in 0 until samples) {
                dst.putFloat(view.getFloat(srcPos + i * 4) * gain)
            }
        } else {
            val gain = volume
            val view = src.duplicate().order(ByteOrder.LITTLE_ENDIAN)
            val samples = alignedBytes / 2
            for (i in 0 until samples) {
                val s = (view.getShort(srcPos + i * 2) * gain).roundToInt().coerceIn(-32768, 32767)
                dst.putShort(s.toShort())
            }
        }
        dst.flip()
    }

    private fun ensureDirectScratch(requiredBytes: Int): ByteBuffer {
        val existing = directScratch
        if (existing != null && existing.capacity() >= requiredBytes) {
            existing.clear()
            return existing
        }
        val alloc = ByteBuffer.allocateDirect(requiredBytes).order(ByteOrder.nativeOrder())
        directScratch = alloc
        return alloc
    }

    private fun publishLiveStats() {
        val handle = aaudioHandle
        if (handle == 0L) return
        val status = runCatching { backend.getStats(handle, statsScratch) }.getOrDefault(-900)
        if (status != AAudioNativeBackend.AAUDIO_OK) return
        val mode = AAudioSharingMode.fromCode(statsScratch[1])
        val perf = statsScratch[2]
        val sr = statsScratch[3]
        val ch = statsScratch[4]
        val enc = if (statsScratch[5] == AAudioNativeBackend.AAUDIO_FORMAT_PCM_FLOAT) "PCM Float32" else "PCM 16-bit"
        val burst = statsScratch[6]
        val cap = statsScratch[7]
        val xruns = statsScratch[8]
        val msg = if (mode == AAudioSharingMode.EXCLUSIVE) {
            "Aktif: AAudio Eksklusif (${sr / 1000} kHz • $enc • burst $burst frame • XRun $xruns)"
        } else {
            "Aktif: AAudio Shared HAL (${sr / 1000} kHz • $enc • burst $burst frame • XRun $xruns)"
        }
        AAudioExclusiveController.publish(
            AAudioRuntimeSnapshot(
                requestedEnabled = true,
                active = true,
                sharingMode = mode,
                performanceMode = perf,
                sampleRateHz = sr,
                channelCount = ch,
                encodingLabel = enc,
                framesPerBurst = burst,
                bufferCapacityFrames = cap,
                xrunCount = xruns,
                statusMessage = msg
            )
        )
    }

    private fun fallbackToDelegate(reason: String) {
        closeAAudioStream()
        resetSharedProcessors()
        AAudioExclusiveController.publish(
            AAudioRuntimeSnapshot(
                requestedEnabled = isExclusiveEnabledProvider(),
                active = false,
                sharingMode = AAudioSharingMode.UNKNOWN,
                statusMessage = reason
            )
        )
        val fmt = configuredInputFormat ?: return
        super.reset()
        super.configure(fmt, configuredBufferSize, configuredOutputChannels)
        if (isPlaying) {
            super.play()
        }
    }

    private fun fallbackMidStream(reason: String) {
        fallbackToDelegate(reason)
    }

    private fun resetSharedProcessors() {
        for (proc in dspProcessors) {
            runCatching { proc.reset() }
        }
    }

    private fun closeAAudioStream() {
        val handle = aaudioHandle
        aaudioHandle = 0L
        aaudioActive = false
        aaudioStarted = false
        pendingOutput = null
        consecutiveZeroWrites = 0
        activeProcessors = emptyList()
        if (handle != 0L) {
            runCatching { backend.close(handle) }
        }
    }

    private companion object {
        const val WRITE_TIMEOUT_NS = 15_000_000L // 15 ms bounded wait keeps playback looper responsive
        const val INITIAL_ZERO_RETRIES = 4       // ~60 ms to detect wedged/headless HAL on first write
        const val NORMAL_ZERO_RETRIES = 2        // ~30 ms per call before stashing pending tail
        const val MAX_ZERO_WRITE_CALLS = 6       // ~90+ ms consecutive zero writes -> safe AudioTrack fallback
    }
}
