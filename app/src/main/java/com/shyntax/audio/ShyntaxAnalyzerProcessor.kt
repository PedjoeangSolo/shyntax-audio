package com.shyntax.audio

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sqrt

object AudioAnalysisState {
    var peakDb by mutableFloatStateOf(-120f)
        private set
    var rmsDb by mutableFloatStateOf(-120f)
        private set
    var clippingSamples by mutableLongStateOf(0L)
        private set

    @Synchronized
    fun update(peak: Float, rms: Float, clipped: Long) {
        peakDb = if (peak > 0f && peak.isFinite()) (20f * log10(peak)).coerceAtLeast(-120f) else -120f
        rmsDb = if (rms > 0f && rms.isFinite()) (20f * log10(rms)).coerceAtLeast(-120f) else -120f
        clippingSamples += clipped.coerceAtLeast(0L)
    }

    @Synchronized
    fun reset() {
        peakDb = -120f
        rmsDb = -120f
        clippingSamples = 0L
    }
}

/**
 * Pass-through PCM peak/RMS/clipping meter for Media3's AudioProcessor chain.
 * Runs independently of [ShyntaxResamplerProcessor] so metering stays active when
 * resampling is bypassed or when Media3 routes 24/32-bit audio as Float32 PCM.
 * Encoded passthrough and unsupported encodings are left untouched (NOT_SET).
 */
@UnstableApi
class ShyntaxAnalyzerProcessor(
    private val onAnalysis: (peak: Float, rms: Float, clipped: Long) -> Unit = AudioAnalysisState::update
) : BaseAudioProcessor() {

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.sampleRate <= 0 || inputAudioFormat.channelCount <= 0) {
            return AudioProcessor.AudioFormat.NOT_SET
        }
        PcmVisualizerFeed.sampleRateHz = inputAudioFormat.sampleRate
        return if (bytesPerSampleFor(inputAudioFormat.encoding) > 0) inputAudioFormat
        else AudioProcessor.AudioFormat.NOT_SET
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining <= 0) return

        val encoding = inputAudioFormat.encoding
        val bytesPerSample = bytesPerSampleFor(encoding)
        val sampleCount = if (bytesPerSample > 0) remaining / bytesPerSample else 0

        if (sampleCount > 0) {
            val start = inputBuffer.position()
            val end = start + sampleCount * bytesPerSample
            analyze(inputBuffer, start, end, encoding, sampleCount, inputAudioFormat.channelCount.coerceAtLeast(1))
        }

        // Bit-exact pass-through: replaceOutputBuffer reuses BaseAudioProcessor's direct buffer.
        val output = replaceOutputBuffer(remaining)
        output.put(inputBuffer)
        output.flip()
    }

    private fun analyze(
        buffer: ByteBuffer,
        start: Int,
        end: Int,
        encoding: Int,
        sampleCount: Int,
        channelCount: Int
    ) {
        var peak = 0f
        var sumSquares = 0.0
        var clipped = 0L
        var validSamples = sampleCount
        frameSum = 0f
        frameChannel = 0

        when (encoding) {
            C.ENCODING_PCM_16BIT -> {
                var offset = start
                while (offset < end) {
                    val sample = (buffer.get(offset).toInt() and 0xFF) or
                        (buffer.get(offset + 1).toInt() shl 8)
                    val normalized = sample / 32768f
                    feedFrame(normalized, channelCount)
                    val magnitude = abs(normalized)
                    if (magnitude > peak) peak = magnitude
                    sumSquares += normalized.toDouble() * normalized.toDouble()
                    if (magnitude >= CLIPPING_THRESHOLD) clipped++
                    offset += 2
                }
            }
            C.ENCODING_PCM_FLOAT -> {
                validSamples = 0
                var offset = start
                while (offset < end) {
                    val bits = (buffer.get(offset).toInt() and 0xFF) or
                        ((buffer.get(offset + 1).toInt() and 0xFF) shl 8) or
                        ((buffer.get(offset + 2).toInt() and 0xFF) shl 16) or
                        (buffer.get(offset + 3).toInt() shl 24)
                    val sample = Float.fromBits(bits)
                    if (sample.isFinite()) {
                        feedFrame(sample, channelCount)
                        val magnitude = abs(sample)
                        if (magnitude > peak) peak = magnitude
                        sumSquares += sample.toDouble() * sample.toDouble()
                        if (magnitude >= CLIPPING_THRESHOLD) clipped++
                        validSamples++
                    } else if (sample.isInfinite()) {
                        clipped++
                    }
                    offset += 4
                }
            }
            C.ENCODING_PCM_24BIT -> {
                var offset = start
                while (offset < end) {
                    val sample = (buffer.get(offset).toInt() and 0xFF) or
                        ((buffer.get(offset + 1).toInt() and 0xFF) shl 8) or
                        (buffer.get(offset + 2).toInt() shl 16)
                    val normalized = sample / 8388608f
                    feedFrame(normalized, channelCount)
                    val magnitude = abs(normalized)
                    if (magnitude > peak) peak = magnitude
                    sumSquares += normalized.toDouble() * normalized.toDouble()
                    if (magnitude >= CLIPPING_THRESHOLD) clipped++
                    offset += 3
                }
            }
            C.ENCODING_PCM_32BIT -> {
                var offset = start
                while (offset < end) {
                    val sample = (buffer.get(offset).toInt() and 0xFF) or
                        ((buffer.get(offset + 1).toInt() and 0xFF) shl 8) or
                        ((buffer.get(offset + 2).toInt() and 0xFF) shl 16) or
                        (buffer.get(offset + 3).toInt() shl 24)
                    val normalized = sample.toDouble() / 2147483648.0
                    feedFrame(normalized.toFloat(), channelCount)
                    val magnitude = abs(normalized).toFloat()
                    if (magnitude > peak) peak = magnitude
                    sumSquares += normalized * normalized
                    if (magnitude >= CLIPPING_THRESHOLD) clipped++
                    offset += 4
                }
            }
            C.ENCODING_PCM_8BIT -> {
                var offset = start
                while (offset < end) {
                    val sample = (buffer.get(offset).toInt() and 0xFF) - 128
                    val normalized = sample / 128f
                    feedFrame(normalized, channelCount)
                    val magnitude = abs(normalized)
                    if (magnitude > peak) peak = magnitude
                    sumSquares += normalized.toDouble() * normalized.toDouble()
                    if (magnitude >= CLIPPING_THRESHOLD) clipped++
                    offset += 1
                }
            }
            else -> return
        }

        val rms = if (validSamples > 0) sqrt(sumSquares / validSamples).toFloat() else 0f
        onAnalysis(peak, rms, clipped)
    }

    // State feed visualizer; field, bukan closure, supaya jalur audio
    // tidak mengalokasikan apa pun per buffer.
    private var frameSum = 0f
    private var frameChannel = 0

    private fun feedFrame(normalized: Float, channelCount: Int) {
        frameSum += normalized
        frameChannel++
        if (frameChannel >= channelCount) {
            PcmVisualizerFeed.writeMono(frameSum / channelCount)
            frameSum = 0f
            frameChannel = 0
        }
    }

    private companion object {
        const val CLIPPING_THRESHOLD = 0.999f

        fun bytesPerSampleFor(encoding: Int): Int = when (encoding) {
            C.ENCODING_PCM_8BIT -> 1
            C.ENCODING_PCM_16BIT -> 2
            C.ENCODING_PCM_24BIT -> 3
            C.ENCODING_PCM_32BIT, C.ENCODING_PCM_FLOAT -> 4
            else -> 0
        }
    }
}
