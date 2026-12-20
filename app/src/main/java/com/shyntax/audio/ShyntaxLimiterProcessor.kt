package com.shyntax.audio

import android.content.Context
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.min

/**
 * Linked-channel PCM16 & Float32 peak limiter (-1 dBFS ceiling, 50 ms release).
 *
 * Accepts [C.ENCODING_PCM_16BIT] and [C.ENCODING_PCM_FLOAT] in [onConfigure]
 * regardless of the current `shyntax_dsp/limiter_enabled` flag so toggling the
 * limiter mid-track takes effect on the next buffer without waiting for Media3
 * to reconfigure the audio chain. When disabled — or when [isLegacyLimiterAllowed]
 * returns `false` (e.g. Native Rust DSP owns peak limiting or Bypass mode is active) —
 * [queueInput] resets gain and performs a bit-exact byte pass-through. Encoded
 * passthrough and other PCM encodings return [AudioProcessor.AudioFormat.NOT_SET].
 *
 * Uses explicit little-endian byte decoding/encoding to match Media3/Android
 * PCM buffers and [ShyntaxAnalyzerProcessor] without per-sample allocations.
 */
@UnstableApi
class ShyntaxLimiterProcessor(
    context: Context,
    private val isLegacyLimiterAllowed: () -> Boolean = { true }
) : BaseAudioProcessor() {
    private val preferences = context.applicationContext.getSharedPreferences("shyntax_dsp", Context.MODE_PRIVATE)
    private var limiterGain = 1f

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.sampleRate <= 0 || inputAudioFormat.channelCount <= 0) {
            return AudioProcessor.AudioFormat.NOT_SET
        }
        return when (inputAudioFormat.encoding) {
            C.ENCODING_PCM_16BIT, C.ENCODING_PCM_FLOAT -> inputAudioFormat
            else -> AudioProcessor.AudioFormat.NOT_SET
        }
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val enabled = isLegacyLimiterAllowed() && preferences.getBoolean("limiter_enabled", false)
        val remaining = inputBuffer.remaining()
        if (!enabled) {
            limiterGain = 1f
            if (remaining <= 0) return
            val output = replaceOutputBuffer(remaining)
            output.put(inputBuffer)
            output.flip()
            return
        }
        if (remaining <= 0) return

        val channels = inputAudioFormat.channelCount.coerceAtLeast(1)
        val sampleRate = inputAudioFormat.sampleRate.coerceAtLeast(8000)
        val release = exp(-1.0 / (sampleRate * RELEASE_SECONDS)).toFloat()

        when (inputAudioFormat.encoding) {
            C.ENCODING_PCM_16BIT -> processPcm16(inputBuffer, remaining, channels, release)
            C.ENCODING_PCM_FLOAT -> processPcmFloat(inputBuffer, remaining, channels, release)
            else -> {
                val output = replaceOutputBuffer(remaining)
                output.put(inputBuffer)
                output.flip()
            }
        }
    }

    private fun processPcm16(
        inputBuffer: ByteBuffer,
        remaining: Int,
        channels: Int,
        release: Float
    ) {
        val start = inputBuffer.position()
        val limit = inputBuffer.limit()
        val sampleCount = remaining / 2
        val processedBytes = sampleCount * 2
        val output = replaceOutputBuffer(remaining).order(ByteOrder.LITTLE_ENDIAN)

        var sampleIndex = 0
        while (sampleIndex < sampleCount) {
            val frameEnd = min(sampleCount, sampleIndex + channels)
            var framePeak = 0f
            var i = sampleIndex
            while (i < frameEnd) {
                val sample = readPcm16Le(inputBuffer, start + (i shl 1))
                val magnitude = abs(sample / 32768f)
                if (magnitude > framePeak) framePeak = magnitude
                i++
            }
            val targetGain = if (framePeak > THRESHOLD) THRESHOLD / framePeak else 1f
            val releasedGain = 1f - (1f - limiterGain) * release
            limiterGain = min(targetGain, releasedGain)

            i = sampleIndex
            while (i < frameEnd) {
                val sample = readPcm16Le(inputBuffer, start + (i shl 1))
                val outSample = if (limiterGain >= 1f) {
                    sample
                } else {
                    (sample.toFloat() * limiterGain).toInt()
                        .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                }
                output.put((outSample and 0xFF).toByte())
                output.put(((outSample ushr 8) and 0xFF).toByte())
                i++
            }
            sampleIndex = frameEnd
        }

        // Preserve any incomplete trailing bytes verbatim rather than dropping data silently.
        var tail = start + processedBytes
        while (tail < limit) {
            output.put(inputBuffer.get(tail))
            tail++
        }
        output.flip()
        inputBuffer.position(limit)
    }

    private fun processPcmFloat(
        inputBuffer: ByteBuffer,
        remaining: Int,
        channels: Int,
        release: Float
    ) {
        val start = inputBuffer.position()
        val limit = inputBuffer.limit()
        val sampleCount = remaining / 4
        val processedBytes = sampleCount * 4
        val output = replaceOutputBuffer(remaining).order(ByteOrder.LITTLE_ENDIAN)

        var sampleIndex = 0
        while (sampleIndex < sampleCount) {
            val frameEnd = min(sampleCount, sampleIndex + channels)
            var framePeak = 0f
            var i = sampleIndex
            while (i < frameEnd) {
                val sample = Float.fromBits(readInt32Le(inputBuffer, start + (i shl 2)))
                if (sample.isFinite()) {
                    val magnitude = abs(sample)
                    if (magnitude > framePeak) framePeak = magnitude
                }
                i++
            }
            val targetGain = if (framePeak > THRESHOLD) {
                val ratio = THRESHOLD / framePeak
                if (ratio.isFinite() && ratio > 0f) ratio else 1f
            } else {
                1f
            }
            val releasedGain = 1f - (1f - limiterGain) * release
            val nextGain = min(targetGain, releasedGain)
            limiterGain = if (nextGain.isFinite()) nextGain.coerceIn(0f, 1f) else 1f

            i = sampleIndex
            while (i < frameEnd) {
                val rawBits = readInt32Le(inputBuffer, start + (i shl 2))
                val sample = Float.fromBits(rawBits)
                val outBits = when {
                    sample.isNaN() -> 0
                    sample.isInfinite() -> if (sample > 0f) THRESHOLD_BITS else NEG_THRESHOLD_BITS
                    limiterGain >= 1f -> rawBits
                    else -> {
                        val scaled = sample * limiterGain
                        if (scaled.isFinite()) {
                            scaled.coerceIn(-THRESHOLD, THRESHOLD).toRawBits()
                        } else {
                            0
                        }
                    }
                }
                output.put((outBits and 0xFF).toByte())
                output.put(((outBits ushr 8) and 0xFF).toByte())
                output.put(((outBits ushr 16) and 0xFF).toByte())
                output.put(((outBits ushr 24) and 0xFF).toByte())
                i++
            }
            sampleIndex = frameEnd
        }

        // Preserve any incomplete trailing bytes verbatim rather than dropping data silently.
        var tail = start + processedBytes
        while (tail < limit) {
            output.put(inputBuffer.get(tail))
            tail++
        }
        output.flip()
        inputBuffer.position(limit)
    }

    override fun onFlush() { limiterGain = 1f }
    override fun onReset() { limiterGain = 1f }

    private companion object {
        const val THRESHOLD = 0.8912509f // -1 dBFS
        const val RELEASE_SECONDS = 0.050
        val THRESHOLD_BITS: Int = THRESHOLD.toRawBits()
        val NEG_THRESHOLD_BITS: Int = (-THRESHOLD).toRawBits()

        fun readPcm16Le(buffer: ByteBuffer, offset: Int): Int {
            return (buffer.get(offset).toInt() and 0xFF) or
                (buffer.get(offset + 1).toInt() shl 8)
        }

        fun readInt32Le(buffer: ByteBuffer, offset: Int): Int {
            return (buffer.get(offset).toInt() and 0xFF) or
                ((buffer.get(offset + 1).toInt() and 0xFF) shl 8) or
                ((buffer.get(offset + 2).toInt() and 0xFF) shl 16) or
                (buffer.get(offset + 3).toInt() shl 24)
        }
    }
}
