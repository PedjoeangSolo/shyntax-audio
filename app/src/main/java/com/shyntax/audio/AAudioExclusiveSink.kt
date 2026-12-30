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
    private var directScratch: ByteBuffer? = null
    private val statsScratch = IntArray(AAudioNativeBackend.STATS_LEN)

    val isAAudioStreamActive: Boolean
        get() = aaudioActive && aaudioHandle != 0L

    override fun configure(inputFormat: Format, specifiedBufferSize: Int, outputChannels: IntArray?) {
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
            return
        }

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

        aaudioHandle = handle
        aaudioActive = true
        outSampleRate = statsScratch[3].takeIf { it > 0 } ?: fmt.sampleRate
        outChannels = statsScratch[4].takeIf { it > 0 } ?: fmt.channelCount
        outEncoding = fmt.encoding
        outBytesPerFrame = outChannels * if (outEncoding == C.ENCODING_PCM_FLOAT) 4 else 2
        activeProcessors = configuredList
        for (proc in activeProcessors) {
            proc.flush()
        }

        publishLiveStats()
        if (isPlaying) {
            backend.start(handle)
        }
    }

    override fun play() {
        isPlaying = true
        if (aaudioActive && aaudioHandle != 0L) {
            val status = runCatching { backend.start(aaudioHandle) }.getOrDefault(-900)
            if (status != AAudioNativeBackend.AAUDIO_OK) {
                fallbackMidStream("AAudio start gagal (kode $status) — beralih mulus ke AudioTrack")
                super.play()
            }
        } else {
            super.play()
        }
    }

    override fun pause() {
        isPlaying = false
        if (aaudioActive && aaudioHandle != 0L) {
            runCatching { backend.pause(aaudioHandle) }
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
        if (startPresentationUs == C.TIME_UNSET) {
            startPresentationUs = presentationTimeUs
            writtenFrames = 0L
        }
        if (!buffer.hasRemaining()) return true

        val processed = processThroughDsp(buffer)
        if (!processed.hasRemaining()) return true

        val ok = writeProcessedBufferToAAudio(processed)
        if (!ok) {
            // Seamless hot fallback to DefaultAudioSink without losing the current playback session
            fallbackMidStream("AAudio terputus/error saat tulis — beralih aman ke AudioTrack")
            return super.handleBuffer(processed, presentationTimeUs, encodedAccessUnitCount)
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
            for (proc in activeProcessors) {
                proc.queueEndOfStream()
                val tail = proc.getOutput()
                if (tail.hasRemaining()) {
                    writeProcessedBufferToAAudio(tail)
                }
            }
        }
    }

    override fun isEnded(): Boolean {
        if (!aaudioActive) return super.isEnded()
        return inputEnded
    }

    override fun hasPendingData(): Boolean {
        if (!aaudioActive) return super.hasPendingData()
        return false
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
        if (aaudioActive && aaudioHandle != 0L) {
            for (proc in activeProcessors) {
                proc.flush()
            }
            runCatching { backend.flush(aaudioHandle) }
        } else {
            super.flush()
        }
    }

    override fun reset() {
        closeAAudioStream()
        super.reset()
    }

    override fun release() {
        closeAAudioStream()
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

    private fun writeProcessedBufferToAAudio(buf: ByteBuffer): Boolean {
        val totalBytes = buf.remaining()
        val frameCount = totalBytes / outBytesPerFrame
        if (frameCount <= 0) {
            buf.position(buf.limit())
            return true
        }
        val alignedBytes = frameCount * outBytesPerFrame
        val needsCopy = !buf.isDirect || volume < 0.9999f
        val targetBuf: ByteBuffer
        val offset: Int
        if (needsCopy) {
            val scratch = ensureDirectScratch(alignedBytes)
            val srcPos = buf.position()
            if (volume >= 0.9999f) {
                val dup = buf.duplicate()
                dup.limit(srcPos + alignedBytes)
                scratch.put(dup)
            } else if (outEncoding == C.ENCODING_PCM_FLOAT) {
                val gain = volume
                val view = buf.duplicate().order(ByteOrder.LITTLE_ENDIAN)
                val samples = alignedBytes / 4
                for (i in 0 until samples) {
                    scratch.putFloat(view.getFloat(srcPos + i * 4) * gain)
                }
            } else {
                val gain = volume
                val view = buf.duplicate().order(ByteOrder.LITTLE_ENDIAN)
                val samples = alignedBytes / 2
                for (i in 0 until samples) {
                    val s = (view.getShort(srcPos + i * 2) * gain).roundToInt().coerceIn(-32768, 32767)
                    scratch.putShort(s.toShort())
                }
            }
            scratch.flip()
            targetBuf = scratch
            offset = 0
        } else {
            targetBuf = buf
            offset = buf.position()
        }

        val handle = aaudioHandle
        var writtenTotal = 0
        var zeroAttempts = 0
        while (writtenTotal < frameCount) {
            val remainingFrames = frameCount - writtenTotal
            val writeOffset = offset + writtenTotal * outBytesPerFrame
            val result = runCatching {
                backend.write(handle, targetBuf, writeOffset, remainingFrames, outBytesPerFrame, WRITE_TIMEOUT_NS)
            }.getOrDefault(-900)
            if (result < 0) {
                return false
            }
            if (result == 0) {
                zeroAttempts++
                if (zeroAttempts >= 8) {
                    return false
                }
                continue
            }
            zeroAttempts = 0
            writtenTotal += result
        }
        buf.position(buf.position() + writtenTotal * outBytesPerFrame)
        writtenFrames += writtenTotal.toLong()
        writeCounter++
        if ((writeCounter and 31) == 0) {
            publishLiveStats()
        }
        return true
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
        AAudioExclusiveController.publish(
            AAudioRuntimeSnapshot(
                requestedEnabled = isExclusiveEnabledProvider(),
                active = false,
                sharingMode = AAudioSharingMode.UNKNOWN,
                statusMessage = reason
            )
        )
        val fmt = configuredInputFormat ?: return
        super.configure(fmt, configuredBufferSize, configuredOutputChannels)
    }

    private fun fallbackMidStream(reason: String) {
        fallbackToDelegate(reason)
        if (isPlaying) {
            super.play()
        }
    }

    private fun closeAAudioStream() {
        val handle = aaudioHandle
        aaudioHandle = 0L
        aaudioActive = false
        activeProcessors = emptyList()
        if (handle != 0L) {
            runCatching { backend.close(handle) }
        }
    }

    private companion object {
        const val WRITE_TIMEOUT_NS = 50_000_000L // 50 ms bounded non-blocking-friendly write wait
    }
}
