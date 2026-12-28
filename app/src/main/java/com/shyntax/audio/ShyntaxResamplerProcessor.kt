package com.shyntax.audio

import android.content.Context
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.ShortBuffer
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.log10
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.setValue

object AudioAnalysisState {
    var peakDb by mutableFloatStateOf(-120f)
        private set
    var rmsDb by mutableFloatStateOf(-120f)
        private set
    var clippingSamples by mutableLongStateOf(0L)
        private set

    fun update(peak: Float, rms: Float, clipped: Long) {
        peakDb = if (peak > 0f) (20f * log10(peak)).coerceAtLeast(-120f) else -120f
        rmsDb = if (rms > 0f) (20f * log10(rms)).coerceAtLeast(-120f) else -120f
        clippingSamples += clipped
    }

    fun reset() {
        peakDb = -120f
        rmsDb = -120f
        clippingSamples = 0L
    }
}

/**
 * PCM16 sample-rate converter for Media3's AudioProcessor chain.
 * Encoded passthrough and unsupported PCM encodings are deliberately left untouched.
 */
@UnstableApi
class ShyntaxResamplerProcessor(context: Context) : BaseAudioProcessor() {
    private val preferences = context.getSharedPreferences("shyntax_output", Context.MODE_PRIVATE)
    private var selectedRate = 0
    private var quality = "Seimbang"

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        val mode = preferences.getString("resampler_mode", "Nonaktif") ?: "Nonaktif"
        selectedRate = preferences.getInt("resampler_rate", 48000)
        quality = preferences.getString("resampler_quality", "Seimbang") ?: "Seimbang"
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) return AudioProcessor.AudioFormat.NOT_SET
        if (mode == "Manual" && selectedRate > 0 && selectedRate != inputAudioFormat.sampleRate) {
            return AudioProcessor.AudioFormat(selectedRate, inputAudioFormat.channelCount, C.ENCODING_PCM_16BIT)
        }
        // "Nonaktif" and "Otomatis" keep the source rate, so stay out of the audio
        // chain entirely instead of passing every buffer through custom code.
        return AudioProcessor.AudioFormat.NOT_SET
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val channels = inputAudioFormat.channelCount
        val inputRate = inputAudioFormat.sampleRate
        val outputRate = outputAudioFormat.sampleRate
        val frameBytes = channels * 2
        val frameCount = inputBuffer.remaining() / frameBytes
        if (frameCount <= 0 || inputRate <= 0 || outputRate <= 0) {
            inputBuffer.position(inputBuffer.limit())
            return
        }

        val analysisSamples = inputBuffer.duplicate().order(ByteOrder.nativeOrder()).asShortBuffer()
        var peak = 0f
        var sumSquares = 0.0
        var clipped = 0L
        val sampleCount = analysisSamples.remaining()
        for (index in 0 until sampleCount) {
            val normalized = analysisSamples.get(index).toFloat() / 32768f
            val magnitude = kotlin.math.abs(normalized)
            if (magnitude > peak) peak = magnitude
            sumSquares += normalized * normalized
            if (magnitude >= 0.999f) clipped++
        }
        AudioAnalysisState.update(peak, kotlin.math.sqrt(sumSquares / sampleCount).toFloat(), clipped)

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
            val next = min(lastFrame, base + 1)
            for (channel in 0 until channels) {
                val value = when (quality) {
                    // Linear interpolation is substantially less CPU-intensive than sinc
                    // while avoiding the sample-and-hold distortion of nearest-neighbour.
                    "Cepat" -> {
                        val current = samples.get(base * channels + channel).toFloat()
                        val following = samples.get(next * channels + channel).toFloat()
                        current + (following - current) * fraction
                    }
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
}
