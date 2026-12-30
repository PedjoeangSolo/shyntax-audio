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
 * Pure-Kotlin front-of-chain sample-rate converter for Media3's AudioProcessor chain.
 *
 * - **Bypass / Bit-Perfect USB mode**: returns [AudioProcessor.AudioFormat.NOT_SET] (bit-exact bypass).
 * - **Manual mode (PCM 16-bit)**: windowed-sinc / nearest-neighbor pure-Kotlin resampler.
 * - **Float32 / Hi-Res streams**: passed through bit-exact at source sample rate without precision downgrade.
 */
@UnstableApi
class ShyntaxResamplerProcessor(
    private val context: Context,
    private val coordinator: DspEngineCoordinator? = null
) : BaseAudioProcessor() {

    private var activeKotlin: Boolean = false
    private var selectedRate: Int = ResamplerSettings.DEFAULT_TARGET_RATE
    private var quality: String = RustResamplerQuality.DEFAULT.storageKey

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        activeKotlin = false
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

        if (requestedDspMode == DspProcessingMode.BYPASS || BitPerfectUsbController.isEnabled) {
            notifyConfigured(
                activeEngine = ActiveResamplerEngine.NONE,
                inputRate = inputRate,
                outputRate = inputRate,
                activeQuality = null,
                encoding = encoding,
                dspMode = requestedDspMode,
                settings = settings,
                reason = "Mode Bypass / Bit-Perfect aktif (resampler dilewati bit-exact)"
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
                dspMode = requestedDspMode,
                settings = settings,
                reason = reason
            )
            return AudioProcessor.AudioFormat.NOT_SET
        }

        if (encoding != C.ENCODING_PCM_16BIT) {
            notifyConfigured(
                activeEngine = ActiveResamplerEngine.NONE,
                inputRate = inputRate,
                outputRate = inputRate,
                activeQuality = null,
                encoding = encoding,
                dspMode = requestedDspMode,
                settings = settings,
                reason = "Resampler Kotlin hanya memproses PCM 16-bit; ${encodingLabel(encoding)} dilewatkan utuh pada $inputRate Hz"
            )
            return AudioProcessor.AudioFormat.NOT_SET
        }

        activeKotlin = true
        notifyConfigured(
            activeEngine = ActiveResamplerEngine.KOTLIN_LEGACY,
            inputRate = inputRate,
            outputRate = selectedRate,
            activeQuality = settings.quality,
            encoding = encoding,
            dspMode = requestedDspMode,
            settings = settings,
            reason = "Resampler Kotlin aktif (PCM 16-bit, $inputRate -> $selectedRate Hz, ${settings.quality.label})"
        )
        return AudioProcessor.AudioFormat(selectedRate, channels, C.ENCODING_PCM_16BIT)
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining <= 0) return

        if (!activeKotlin) {
            val copy = replaceOutputBuffer(remaining)
            copy.put(inputBuffer)
            copy.flip()
            return
        }

        processKotlinPcm16(inputBuffer)
    }

    override fun onReset() {
        activeKotlin = false
        coordinator?.onResamplerReset()
    }

    fun release() {
        activeKotlin = false
    }

    private fun processKotlinPcm16(inputBuffer: ByteBuffer) {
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
            for (channel in 0 until channels) {
                val value = when (quality) {
                    "Cepat" -> samples.get(base * channels + channel).toFloat()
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

    private fun notifyConfigured(
        activeEngine: ActiveResamplerEngine,
        inputRate: Int,
        outputRate: Int,
        activeQuality: RustResamplerQuality?,
        encoding: Int,
        dspMode: DspProcessingMode,
        settings: ResamplerSettings,
        reason: String
    ) {
        coordinator?.onResamplerConfigured(
            activeEngine = activeEngine,
            inputSampleRate = inputRate,
            outputSampleRate = outputRate,
            activeQuality = activeQuality,
            pcmEncoding = encoding,
            latencyInputFrames = 0,
            configuredDspMode = dspMode,
            configuredSettings = settings,
            fallbackActive = false,
            statusReason = reason
        )
    }

    companion object {
        internal fun encodingLabel(encoding: Int): String = when (encoding) {
            C.ENCODING_PCM_16BIT -> "PCM 16-bit"
            C.ENCODING_PCM_24BIT -> "PCM 24-bit"
            C.ENCODING_PCM_32BIT -> "PCM 32-bit"
            C.ENCODING_PCM_FLOAT -> "PCM Float32"
            else -> "PCM ($encoding)"
        }
    }
}
