package com.shyntax.audio

import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicLong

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
 * Internal abstraction over the JNI entry points so [RustDspEngine] lifecycle
 * and validation contracts can be tested on a pure JVM without `.so` binaries.
 */
internal interface RustDspBackend {
    fun create(sampleRate: Int, channels: Int): Long
    fun setEnabled(handle: Long, enabled: Boolean): Int
    fun setGain(handle: Long, gain: Float): Int
    fun process(handle: Long, buffer: ByteBuffer, sampleCount: Int): Int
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
 * Lifetime & threading contract:
 * - Wraps the native pointer handle in an [AtomicLong] and serializes calls per
 *   instance so [close] calls `nativeDestroy` at most once even under repeated
 *   or concurrent calls, and never races with an in-flight [process] call.
 * - Any operation called after [close] returns [RustDspBridge.STATUS_INVALID_HANDLE]
 *   without touching the stale native handle.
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
    private val lock = Any()

    val isClosed: Boolean
        get() = nativeHandle.get() == 0L

    fun setEnabled(enabled: Boolean): Int {
        if (nativeHandle.get() == 0L) return RustDspBridge.STATUS_INVALID_HANDLE
        return synchronized(lock) {
            val handle = nativeHandle.get()
            if (handle == 0L) {
                RustDspBridge.STATUS_INVALID_HANDLE
            } else {
                try {
                    backend.setEnabled(handle, enabled)
                } catch (_: LinkageError) {
                    RustDspBridge.STATUS_NATIVE_UNAVAILABLE
                }
            }
        }
    }

    fun setGain(gain: Float): Int {
        if (nativeHandle.get() == 0L) return RustDspBridge.STATUS_INVALID_HANDLE
        if (!gain.isFinite() || gain < RustDspBridge.MIN_GAIN || gain > RustDspBridge.MAX_GAIN) {
            return RustDspBridge.STATUS_INVALID_GAIN
        }
        return synchronized(lock) {
            val handle = nativeHandle.get()
            if (handle == 0L) {
                RustDspBridge.STATUS_INVALID_HANDLE
            } else {
                try {
                    backend.setGain(handle, gain)
                } catch (_: LinkageError) {
                    RustDspBridge.STATUS_NATIVE_UNAVAILABLE
                }
            }
        }
    }

    /**
     * Processes [sampleCount] interleaved Float32 samples in-place starting at
     * byte offset 0 of [buffer].
     */
    fun process(buffer: ByteBuffer?, sampleCount: Int): Int {
        if (nativeHandle.get() == 0L) return RustDspBridge.STATUS_INVALID_HANDLE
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

        return synchronized(lock) {
            val handle = nativeHandle.get()
            if (handle == 0L) {
                RustDspBridge.STATUS_INVALID_HANDLE
            } else if (sampleCount == 0) {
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
        if (nativeHandle.get() == 0L) return
        synchronized(lock) {
            val handle = nativeHandle.getAndSet(0L)
            if (handle != 0L) {
                try {
                    backend.destroy(handle)
                } catch (_: LinkageError) {
                    // Defensively avoid throwing during close if native linkage is missing.
                }
            }
        }
    }
}

/**
 * JNI bridge for the Stage 2 Rust DSP prototype (`libshyntax_rust_dsp.so`).
 *
 * Not wired into active playback yet: when the native library is absent
 * (non-arm64 devices, JVM unit tests, or stripped builds), [status] reports
 * [NativeLoadStatus.Unavailable] and [createEngine] returns `null` without
 * throwing so the existing Kotlin audio path continues unaffected.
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

    // Parameter bounds — must stay in sync with rust-dsp/src/engine.rs.
    const val MIN_SAMPLE_RATE = 8_000
    const val MAX_SAMPLE_RATE = 384_000
    const val MIN_CHANNELS = 1
    const val MAX_CHANNELS = 8
    const val MIN_GAIN = 0.0f
    const val MAX_GAIN = 4.0f
    internal const val FLOAT_BYTE_SIZE = 4L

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

        override fun process(handle: Long, buffer: ByteBuffer, sampleCount: Int): Int =
            nativeProcess(handle, buffer, sampleCount)

        override fun destroy(handle: Long) =
            nativeDestroy(handle)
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

    private external fun nativeCreate(sampleRate: Int, channels: Int): Long
    private external fun nativeSetEnabled(handle: Long, enabled: Boolean): Int
    private external fun nativeSetGain(handle: Long, gain: Float): Int
    private external fun nativeProcess(handle: Long, buffer: ByteBuffer, sampleCount: Int): Int
    private external fun nativeDestroy(handle: Long)
}
