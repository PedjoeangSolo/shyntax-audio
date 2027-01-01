package com.shyntax.audio

import android.content.Context
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt

/**
 * Persistence and runtime configuration for the anti-pop micro fade-in/out ramp
 * (eliminates DC-step click/pop artifacts on USB DACs during play/pause/seek transitions).
 */
object AntiPopRampSettingsStore {
    const val KEY_ANTI_POP_RAMP_MS = "anti_pop_ramp_ms"
    const val DEFAULT_RAMP_MS = 35
    val PRESET_OPTIONS_MS = listOf(0, 25, 35, 60)

    private val cachedRampMs = AtomicInteger(DEFAULT_RAMP_MS)

    fun load(context: Context): Int {
        val ms = (context.applicationContext ?: context)
            .getSharedPreferences(ResamplerSettingsStore.OUTPUT_PREFS, Context.MODE_PRIVATE)
            .getInt(KEY_ANTI_POP_RAMP_MS, DEFAULT_RAMP_MS)
            .coerceIn(0, 100)
        cachedRampMs.set(ms)
        return ms
    }

    fun save(context: Context, rampMs: Int) {
        val safe = rampMs.coerceIn(0, 100)
        cachedRampMs.set(safe)
        (context.applicationContext ?: context)
            .getSharedPreferences(ResamplerSettingsStore.OUTPUT_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_ANTI_POP_RAMP_MS, safe)
            .apply()
    }

    fun currentRampMs(): Int = cachedRampMs.get()
}

/**
 * Pure, allocation-free raised-cosine fade-in/out ramp processor for Media3's audio chain.
 *
 * - Supports both [C.ENCODING_PCM_16BIT] and [C.ENCODING_PCM_FLOAT] (standard & Hi-Res paths).
 * - Automatically bypassed ([AudioProcessor.AudioFormat.NOT_SET]) whenever USB Bit-Perfect mode
 *   is active or `rampMs == 0`, guaranteeing zero bit modification on the Bit-Perfect path.
 * - After the ramp settles (`framesRemaining == 0`), copies PCM buffers bit-for-bit untouched
 *   with zero math overhead.
 */
@UnstableApi
class AntiPopRampProcessor(
    private val rampMsProvider: () -> Int = AntiPopRampSettingsStore::currentRampMs,
    private val bypassProvider: () -> Boolean = { BitPerfectUsbController.isEnabled }
) : BaseAudioProcessor() {

    private var pendingEncoding: Int = C.ENCODING_INVALID
    private var pendingChannels: Int = 0
    private var pendingRampFrames: Int = 0

    private var activeEncoding: Int = C.ENCODING_INVALID
    private var activeChannels: Int = 0
    private var activeRampFrames: Int = 0

    private var fadeInFrameIndex: Int = 0
    private var fadeInActive: Boolean = false

    private val fadeOutRequested = AtomicBoolean(false)
    private var fadeOutFrameIndex: Int = 0
    private var fadeOutActive: Boolean = false

    /** Requests a smooth micro fade-out over the next audio buffers (e.g. right before pause). */
    fun requestFadeOut() {
        if (activeRampFrames > 0) {
            fadeOutRequested.set(true)
        }
    }

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        pendingEncoding = C.ENCODING_INVALID
        pendingChannels = 0
        pendingRampFrames = 0

        if (bypassProvider()) return AudioProcessor.AudioFormat.NOT_SET
        val rampMs = rampMsProvider().coerceIn(0, 100)
        if (rampMs <= 0) return AudioProcessor.AudioFormat.NOT_SET

        val enc = inputAudioFormat.encoding
        if (enc != C.ENCODING_PCM_16BIT && enc != C.ENCODING_PCM_FLOAT) {
            return AudioProcessor.AudioFormat.NOT_SET
        }
        val sr = inputAudioFormat.sampleRate
        val ch = inputAudioFormat.channelCount
        if (sr <= 0 || ch <= 0) return AudioProcessor.AudioFormat.NOT_SET

        val frames = ((sr.toLong() * rampMs) / 1000L).toInt().coerceAtLeast(1)
        pendingEncoding = enc
        pendingChannels = ch
        pendingRampFrames = frames
        return inputAudioFormat
    }

    override fun onFlush() {
        activeEncoding = pendingEncoding
        activeChannels = pendingChannels
        activeRampFrames = pendingRampFrames
        fadeOutRequested.set(false)
        fadeOutActive = false
        fadeOutFrameIndex = 0
        fadeInFrameIndex = 0
        fadeInActive = activeRampFrames > 0 && !bypassProvider()
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining <= 0) return

        if (fadeOutRequested.compareAndSet(true, false) && activeRampFrames > 0 && !bypassProvider()) {
            fadeInActive = false
            fadeOutActive = true
            fadeOutFrameIndex = 0
        }

        val output = replaceOutputBuffer(remaining)
        if ((!fadeInActive && !fadeOutActive) || activeChannels <= 0 || activeRampFrames <= 0 || bypassProvider()) {
            // Settled or bypassed: bit-exact pass-through copy
            output.put(inputBuffer)
            output.flip()
            return
        }

        output.order(inputBuffer.order())
        when (activeEncoding) {
            C.ENCODING_PCM_16BIT -> processPcm16(inputBuffer, output)
            C.ENCODING_PCM_FLOAT -> processFloat32(inputBuffer, output)
            else -> output.put(inputBuffer)
        }
        output.flip()
    }

    private fun nextFrameGain(): Double {
        if (fadeOutActive) {
            val total = activeRampFrames
            if (fadeOutFrameIndex >= total) return 0.0
            val t = fadeOutFrameIndex.toDouble() / total.toDouble()
            fadeOutFrameIndex++
            // Raised-cosine ramp down 1.0 -> 0.0
            return 0.5 * (1.0 + cos(PI * t))
        }
        if (fadeInActive) {
            val total = activeRampFrames
            if (fadeInFrameIndex >= total) {
                fadeInActive = false
                return 1.0
            }
            val t = fadeInFrameIndex.toDouble() / total.toDouble()
            fadeInFrameIndex++
            if (fadeInFrameIndex >= total) {
                fadeInActive = false
            }
            // Raised-cosine ramp up 0.0 -> 1.0
            return 0.5 * (1.0 - cos(PI * t))
        }
        return 1.0
    }

    private fun processPcm16(input: ByteBuffer, output: ByteBuffer) {
        val frameBytes = activeChannels * 2
        val pos = input.position()
        val limit = input.limit()
        var offset = pos
        val order = input.order()
        while (offset + frameBytes <= limit) {
            val gain = nextFrameGain()
            for (c in 0 until activeChannels) {
                val idx = offset + c * 2
                val sample = readShort(input, idx, order)
                val scaled = if (gain == 1.0) {
                    sample
                } else {
                    (sample.toDouble() * gain).roundToInt()
                        .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                        .toShort()
                }
                writeShort(output, scaled, order)
            }
            offset += frameBytes
        }
        while (offset < limit) {
            output.put(input.get(offset++))
        }
        input.position(limit)
    }

    private fun processFloat32(input: ByteBuffer, output: ByteBuffer) {
        val frameBytes = activeChannels * 4
        val pos = input.position()
        val limit = input.limit()
        var offset = pos
        val order = input.order()
        while (offset + frameBytes <= limit) {
            val gain = nextFrameGain()
            for (c in 0 until activeChannels) {
                val idx = offset + c * 4
                val sample = Float.fromBits(readInt(input, idx, order))
                val scaled = if (gain == 1.0 || !sample.isFinite()) {
                    sample
                } else {
                    (sample.toDouble() * gain).toFloat()
                }
                writeInt(output, scaled.toRawBits(), order)
            }
            offset += frameBytes
        }
        while (offset < limit) {
            output.put(input.get(offset++))
        }
        input.position(limit)
    }

    override fun onReset() {
        pendingEncoding = C.ENCODING_INVALID
        pendingChannels = 0
        pendingRampFrames = 0
        activeEncoding = C.ENCODING_INVALID
        activeChannels = 0
        activeRampFrames = 0
        fadeInFrameIndex = 0
        fadeInActive = false
        fadeOutRequested.set(false)
        fadeOutFrameIndex = 0
        fadeOutActive = false
    }

    companion object {
        private fun readShort(buf: ByteBuffer, offset: Int, order: ByteOrder): Short {
            val b0 = buf.get(offset).toInt() and 0xFF
            val b1 = buf.get(offset + 1).toInt() and 0xFF
            val v = if (order == ByteOrder.LITTLE_ENDIAN) (b0 or (b1 shl 8)) else ((b0 shl 8) or b1)
            return v.toShort()
        }

        private fun writeShort(buf: ByteBuffer, value: Short, order: ByteOrder) {
            val v = value.toInt()
            if (order == ByteOrder.LITTLE_ENDIAN) {
                buf.put((v and 0xFF).toByte())
                buf.put(((v shr 8) and 0xFF).toByte())
            } else {
                buf.put(((v shr 8) and 0xFF).toByte())
                buf.put((v and 0xFF).toByte())
            }
        }

        private fun readInt(buf: ByteBuffer, offset: Int, order: ByteOrder): Int {
            val b0 = buf.get(offset).toInt() and 0xFF
            val b1 = buf.get(offset + 1).toInt() and 0xFF
            val b2 = buf.get(offset + 2).toInt() and 0xFF
            val b3 = buf.get(offset + 3).toInt() and 0xFF
            return if (order == ByteOrder.LITTLE_ENDIAN) {
                b0 or (b1 shl 8) or (b2 shl 16) or (b3 shl 24)
            } else {
                (b0 shl 24) or (b1 shl 16) or (b2 shl 8) or b3
            }
        }

        private fun writeInt(buf: ByteBuffer, v: Int, order: ByteOrder) {
            if (order == ByteOrder.LITTLE_ENDIAN) {
                buf.put((v and 0xFF).toByte())
                buf.put(((v shr 8) and 0xFF).toByte())
                buf.put(((v shr 16) and 0xFF).toByte())
                buf.put(((v shr 24) and 0xFF).toByte())
            } else {
                buf.put(((v shr 24) and 0xFF).toByte())
                buf.put(((v shr 16) and 0xFF).toByte())
                buf.put(((v shr 8) and 0xFF).toByte())
                buf.put((v and 0xFF).toByte())
            }
        }
    }
}
