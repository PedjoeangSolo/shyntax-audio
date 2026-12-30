package com.shyntax.audio

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Real-time Media3 [BaseAudioProcessor] running [KotlinBiquadDspEngine] on PCM streams:
 * - 10-band Pro Parametric EQ (RBJ biquads, 12..48 dB/oct slopes, Double precision DF-II transposed)
 * - 100-step IEM fine volume (attenuation only, default off, click-free smooth ramp)
 *
 * Stays configured for supported PCM formats so live UI changes take effect immediately
 * without restarting playback, and performs bit-exact pass-through whenever both Pro PEQ
 * and IEM fine volume are inactive.
 */
@UnstableApi
class ShyntaxParametricDspProcessor(
    private val settingsProvider: () -> KotlinProDspController.VersionedSettings = KotlinProDspController::current
) : BaseAudioProcessor() {

    private val engine = KotlinBiquadDspEngine()
    private var appliedVersion: Long = -1L

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.sampleRate <= 0 ||
            inputAudioFormat.channelCount <= 0 ||
            inputAudioFormat.channelCount > KotlinBiquadDspEngine.MAX_CHANNELS
        ) {
            return AudioProcessor.AudioFormat.NOT_SET
        }
        if (bytesPerSampleFor(inputAudioFormat.encoding) == 0) {
            return AudioProcessor.AudioFormat.NOT_SET
        }
        engine.configure(inputAudioFormat.sampleRate, inputAudioFormat.channelCount)
        val versioned = settingsProvider()
        engine.updateSettings(versioned.settings)
        appliedVersion = versioned.version
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining <= 0) return

        val versioned = settingsProvider()
        if (versioned.version != appliedVersion) {
            engine.updateSettings(versioned.settings)
            appliedVersion = versioned.version
        }

        if (!engine.isProcessingActive()) {
            val output = replaceOutputBuffer(remaining)
            output.put(inputBuffer)
            output.flip()
            return
        }

        val encoding = inputAudioFormat.encoding
        val channels = inputAudioFormat.channelCount.coerceIn(1, KotlinBiquadDspEngine.MAX_CHANNELS)
        val bytesPerSample = bytesPerSampleFor(encoding)
        val frameBytes = bytesPerSample * channels
        val frameCount = if (frameBytes > 0) remaining / frameBytes else 0
        if (frameCount <= 0) {
            val output = replaceOutputBuffer(remaining)
            output.put(inputBuffer)
            output.flip()
            return
        }

        val processedBytes = frameCount * frameBytes
        val output = replaceOutputBuffer(processedBytes).order(ByteOrder.LITTLE_ENDIAN)
        val start = inputBuffer.position()

        when (encoding) {
            C.ENCODING_PCM_16BIT -> {
                var offset = start
                for (f in 0 until frameCount) {
                    val att = engine.nextFrameAttenuationGain()
                    for (ch in 0 until channels) {
                        val s = (inputBuffer.get(offset).toInt() and 0xFF) or
                            (inputBuffer.get(offset + 1).toInt() shl 8)
                        val processed = engine.processSample(s.toDouble() / 32768.0, ch, att)
                        val outInt = (processed * 32768.0).toInt()
                            .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                        output.putShort(outInt.toShort())
                        offset += 2
                    }
                }
            }
            C.ENCODING_PCM_FLOAT -> {
                var offset = start
                for (f in 0 until frameCount) {
                    val att = engine.nextFrameAttenuationGain()
                    for (ch in 0 until channels) {
                        val bits = (inputBuffer.get(offset).toInt() and 0xFF) or
                            ((inputBuffer.get(offset + 1).toInt() and 0xFF) shl 8) or
                            ((inputBuffer.get(offset + 2).toInt() and 0xFF) shl 16) or
                            (inputBuffer.get(offset + 3).toInt() shl 24)
                        val sample = Float.fromBits(bits)
                        val processed = engine.processSample(sample.toDouble(), ch, att)
                        output.putFloat(processed.toFloat())
                        offset += 4
                    }
                }
            }
            C.ENCODING_PCM_24BIT -> {
                var offset = start
                for (f in 0 until frameCount) {
                    val att = engine.nextFrameAttenuationGain()
                    for (ch in 0 until channels) {
                        val s = (inputBuffer.get(offset).toInt() and 0xFF) or
                            ((inputBuffer.get(offset + 1).toInt() and 0xFF) shl 8) or
                            (inputBuffer.get(offset + 2).toInt() shl 16)
                        val processed = engine.processSample(s.toDouble() / 8388608.0, ch, att)
                        val outInt = (processed * 8388608.0).toInt().coerceIn(-8388608, 8388607)
                        output.put((outInt and 0xFF).toByte())
                        output.put(((outInt shr 8) and 0xFF).toByte())
                        output.put(((outInt shr 16) and 0xFF).toByte())
                        offset += 3
                    }
                }
            }
            C.ENCODING_PCM_32BIT -> {
                var offset = start
                for (f in 0 until frameCount) {
                    val att = engine.nextFrameAttenuationGain()
                    for (ch in 0 until channels) {
                        val s = (inputBuffer.get(offset).toInt() and 0xFF) or
                            ((inputBuffer.get(offset + 1).toInt() and 0xFF) shl 8) or
                            ((inputBuffer.get(offset + 2).toInt() and 0xFF) shl 16) or
                            (inputBuffer.get(offset + 3).toInt() shl 24)
                        val processed = engine.processSample(s.toDouble() / 2147483648.0, ch, att)
                        val outLong = (processed * 2147483648.0).toLong()
                            .coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong())
                        output.putInt(outLong.toInt())
                        offset += 4
                    }
                }
            }
        }

        inputBuffer.position(start + processedBytes)
        output.flip()
    }

    override fun onFlush() {
        engine.reset()
    }

    override fun onReset() {
        engine.reset()
        appliedVersion = -1L
    }

    private companion object {
        fun bytesPerSampleFor(encoding: Int): Int = when (encoding) {
            C.ENCODING_PCM_16BIT -> 2
            C.ENCODING_PCM_24BIT -> 3
            C.ENCODING_PCM_32BIT, C.ENCODING_PCM_FLOAT -> 4
            else -> 0
        }
    }
}
