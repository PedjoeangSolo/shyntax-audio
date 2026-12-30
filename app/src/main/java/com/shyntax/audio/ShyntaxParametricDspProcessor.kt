package com.shyntax.audio

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Pure-Kotlin Media3 [BaseAudioProcessor] running [KotlinBiquadDspEngine]:
 * - **Pro 10-Band Parametric EQ** (all 9 topologies, 12–48 dB/oct slopes, Preamp in 64-bit `Double`)
 * - **Channel & Phase Utility** (Swap L↔R, Invert L/R, Mid/Side Solo)
 *
 * Automatically performs bit-exact pass-through when Bit-Perfect USB or Bypass mode is active,
 * or when both Pro PEQ and Channel/Phase utilities are inactive.
 */
@UnstableApi
class ShyntaxParametricDspProcessor(
    private val coordinator: DspEngineCoordinator? = null,
    private val proSettingsProvider: () -> ProDspController.VersionedSettings = ProDspController::current,
    private val bypassProvider: () -> Boolean = { BitPerfectUsbController.isEnabled }
) : BaseAudioProcessor() {

    private val engine = KotlinBiquadDspEngine()
    private val frameScratch = DoubleArray(KotlinBiquadDspEngine.MAX_CHANNELS)
    private var appliedProVersion: Long = -1L
    private var appliedMailboxVersion: Long = -1L

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.sampleRate <= 0 ||
            inputAudioFormat.channelCount <= 0 ||
            inputAudioFormat.channelCount > KotlinBiquadDspEngine.MAX_CHANNELS
        ) {
            return AudioProcessor.AudioFormat.NOT_SET
        }
        val bytesPerSample = bytesPerSampleFor(inputAudioFormat.encoding)
        if (bytesPerSample == 0) {
            coordinator?.onFormatConfigured(
                sampleRate = inputAudioFormat.sampleRate,
                channelCount = inputAudioFormat.channelCount,
                encoding = inputAudioFormat.encoding,
                encodingLabel = encodingLabelFor(inputAudioFormat.encoding),
                supported = false
            )
            return AudioProcessor.AudioFormat.NOT_SET
        }
        engine.configure(inputAudioFormat.sampleRate, inputAudioFormat.channelCount)
        syncSettings(force = true)
        coordinator?.onFormatConfigured(
            sampleRate = inputAudioFormat.sampleRate,
            channelCount = inputAudioFormat.channelCount,
            encoding = inputAudioFormat.encoding,
            encodingLabel = encodingLabelFor(inputAudioFormat.encoding),
            supported = true
        )
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining <= 0) return

        val bypassed = bypassProvider() || coordinator?.requestedMode() == DspProcessingMode.BYPASS
        if (bypassed) {
            passThrough(inputBuffer, remaining)
            return
        }

        syncSettings(force = false)
        if (!engine.isProcessingActive()) {
            passThrough(inputBuffer, remaining)
            return
        }

        val encoding = inputAudioFormat.encoding
        val channels = inputAudioFormat.channelCount.coerceIn(1, KotlinBiquadDspEngine.MAX_CHANNELS)
        val bytesPerSample = bytesPerSampleFor(encoding)
        val frameBytes = bytesPerSample * channels
        val frameCount = if (frameBytes > 0) remaining / frameBytes else 0
        if (frameCount <= 0) {
            passThrough(inputBuffer, remaining)
            return
        }

        val processedBytes = frameCount * frameBytes
        val output = replaceOutputBuffer(processedBytes).order(ByteOrder.LITTLE_ENDIAN)
        val start = inputBuffer.position()
        var offset = start

        when (encoding) {
            C.ENCODING_PCM_16BIT -> {
                for (f in 0 until frameCount) {
                    for (ch in 0 until channels) {
                        val s = (inputBuffer.get(offset).toInt() and 0xFF) or
                            (inputBuffer.get(offset + 1).toInt() shl 8)
                        frameScratch[ch] = s.toDouble() / 32768.0
                        offset += 2
                    }
                    engine.processFrameInPlace(frameScratch)
                    for (ch in 0 until channels) {
                        val outInt = (frameScratch[ch] * 32768.0).toInt()
                            .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                        output.putShort(outInt.toShort())
                    }
                }
            }
            C.ENCODING_PCM_FLOAT -> {
                for (f in 0 until frameCount) {
                    for (ch in 0 until channels) {
                        val bits = (inputBuffer.get(offset).toInt() and 0xFF) or
                            ((inputBuffer.get(offset + 1).toInt() and 0xFF) shl 8) or
                            ((inputBuffer.get(offset + 2).toInt() and 0xFF) shl 16) or
                            (inputBuffer.get(offset + 3).toInt() shl 24)
                        frameScratch[ch] = Float.fromBits(bits).toDouble()
                        offset += 4
                    }
                    engine.processFrameInPlace(frameScratch)
                    for (ch in 0 until channels) {
                        output.putFloat(frameScratch[ch].toFloat())
                    }
                }
            }
            C.ENCODING_PCM_24BIT -> {
                for (f in 0 until frameCount) {
                    for (ch in 0 until channels) {
                        val s = (inputBuffer.get(offset).toInt() and 0xFF) or
                            ((inputBuffer.get(offset + 1).toInt() and 0xFF) shl 8) or
                            (inputBuffer.get(offset + 2).toInt() shl 16)
                        frameScratch[ch] = s.toDouble() / 8388608.0
                        offset += 3
                    }
                    engine.processFrameInPlace(frameScratch)
                    for (ch in 0 until channels) {
                        val outInt = (frameScratch[ch] * 8388608.0).toInt().coerceIn(-8388608, 8388607)
                        output.put((outInt and 0xFF).toByte())
                        output.put(((outInt shr 8) and 0xFF).toByte())
                        output.put(((outInt shr 16) and 0xFF).toByte())
                    }
                }
            }
            C.ENCODING_PCM_32BIT -> {
                for (f in 0 until frameCount) {
                    for (ch in 0 until channels) {
                        val s = (inputBuffer.get(offset).toInt() and 0xFF) or
                            ((inputBuffer.get(offset + 1).toInt() and 0xFF) shl 8) or
                            ((inputBuffer.get(offset + 2).toInt() and 0xFF) shl 16) or
                            (inputBuffer.get(offset + 3).toInt() shl 24)
                        frameScratch[ch] = s.toDouble() / 2147483648.0
                        offset += 4
                    }
                    engine.processFrameInPlace(frameScratch)
                    for (ch in 0 until channels) {
                        val outLong = (frameScratch[ch] * 2147483648.0).toLong()
                            .coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong())
                        output.putInt(outLong.toInt())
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
        appliedProVersion = -1L
        appliedMailboxVersion = -1L
        coordinator?.onProcessorReset()
    }

    private fun syncSettings(force: Boolean) {
        val proVer = proSettingsProvider()
        val mailboxSnap = coordinator?.mailbox?.current()
        val mbVersion = mailboxSnap?.version ?: 0L
        if (!force && proVer.version == appliedProVersion && mbVersion == appliedMailboxVersion) {
            return
        }
        val eqEnabled = mailboxSnap?.settings?.eqEnabled ?: proVer.settings.proPeqEnabled
        val preampDb = mailboxSnap?.settings?.eqPreamp ?: 0f
        engine.updateSettings(
            eqEnabled = eqEnabled,
            preampDb = preampDb,
            proSettings = proVer.settings
        )
        appliedProVersion = proVer.version
        appliedMailboxVersion = mbVersion
    }

    private fun passThrough(inputBuffer: ByteBuffer, remaining: Int) {
        val output = replaceOutputBuffer(remaining)
        output.put(inputBuffer)
        output.flip()
    }

    private companion object {
        fun bytesPerSampleFor(encoding: Int): Int = when (encoding) {
            C.ENCODING_PCM_16BIT -> 2
            C.ENCODING_PCM_24BIT -> 3
            C.ENCODING_PCM_32BIT, C.ENCODING_PCM_FLOAT -> 4
            else -> 0
        }

        fun encodingLabelFor(encoding: Int): String = when (encoding) {
            C.ENCODING_PCM_16BIT -> "16-bit PCM"
            C.ENCODING_PCM_24BIT -> "24-bit PCM"
            C.ENCODING_PCM_32BIT -> "32-bit PCM"
            C.ENCODING_PCM_FLOAT -> "32-bit Float PCM"
            else -> "PCM ($encoding)"
        }
    }
}

/**
 * Post-limiter pure-Kotlin 100-step IEM Fine Volume processor (`0.4 dB/step`, `f64` smoothed).
 * Strictly attenuation-only (never boosts above 0 dB) and automatically bit-exact bypassed
 * whenever Bit-Perfect USB or DSP Bypass mode is active.
 */
@UnstableApi
class KotlinFineVolumeAudioProcessor(
    private val coordinator: DspEngineCoordinator? = null,
    private val proSettingsProvider: () -> ProDspController.VersionedSettings = ProDspController::current,
    private val bypassProvider: () -> Boolean = { BitPerfectUsbController.isEnabled }
) : BaseAudioProcessor() {

    private val engine = KotlinFineVolumeEngine()
    private var appliedProVersion: Long = -1L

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
        engine.configure(inputAudioFormat.sampleRate)
        syncSettings(force = true)
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining <= 0) return

        val bypassed = bypassProvider() || coordinator?.requestedMode() == DspProcessingMode.BYPASS
        if (bypassed) {
            passThrough(inputBuffer, remaining)
            return
        }

        syncSettings(force = false)
        if (!engine.isActive()) {
            passThrough(inputBuffer, remaining)
            return
        }

        val encoding = inputAudioFormat.encoding
        val channels = inputAudioFormat.channelCount.coerceIn(1, KotlinBiquadDspEngine.MAX_CHANNELS)
        val bytesPerSample = bytesPerSampleFor(encoding)
        val frameBytes = bytesPerSample * channels
        val frameCount = if (frameBytes > 0) remaining / frameBytes else 0
        if (frameCount <= 0) {
            passThrough(inputBuffer, remaining)
            return
        }

        val processedBytes = frameCount * frameBytes
        val output = replaceOutputBuffer(processedBytes).order(ByteOrder.LITTLE_ENDIAN)
        val start = inputBuffer.position()
        var offset = start

        when (encoding) {
            C.ENCODING_PCM_16BIT -> {
                for (f in 0 until frameCount) {
                    val g = engine.nextFrameGain()
                    for (ch in 0 until channels) {
                        val s = (inputBuffer.get(offset).toInt() and 0xFF) or
                            (inputBuffer.get(offset + 1).toInt() shl 8)
                        val outInt = (s.toDouble() * g).toInt()
                            .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                        output.putShort(outInt.toShort())
                        offset += 2
                    }
                }
            }
            C.ENCODING_PCM_FLOAT -> {
                for (f in 0 until frameCount) {
                    val g = engine.nextFrameGain()
                    for (ch in 0 until channels) {
                        val bits = (inputBuffer.get(offset).toInt() and 0xFF) or
                            ((inputBuffer.get(offset + 1).toInt() and 0xFF) shl 8) or
                            ((inputBuffer.get(offset + 2).toInt() and 0xFF) shl 16) or
                            (inputBuffer.get(offset + 3).toInt() shl 24)
                        val sample = Float.fromBits(bits)
                        val safe = if (sample.isFinite()) (sample.toDouble() * g).toFloat() else 0f
                        output.putFloat(safe)
                        offset += 4
                    }
                }
            }
            C.ENCODING_PCM_24BIT -> {
                for (f in 0 until frameCount) {
                    val g = engine.nextFrameGain()
                    for (ch in 0 until channels) {
                        val s = (inputBuffer.get(offset).toInt() and 0xFF) or
                            ((inputBuffer.get(offset + 1).toInt() and 0xFF) shl 8) or
                            (inputBuffer.get(offset + 2).toInt() shl 16)
                        val outInt = (s.toDouble() * g).toInt().coerceIn(-8388608, 8388607)
                        output.put((outInt and 0xFF).toByte())
                        output.put(((outInt shr 8) and 0xFF).toByte())
                        output.put(((outInt shr 16) and 0xFF).toByte())
                        offset += 3
                    }
                }
            }
            C.ENCODING_PCM_32BIT -> {
                for (f in 0 until frameCount) {
                    val g = engine.nextFrameGain()
                    for (ch in 0 until channels) {
                        val s = (inputBuffer.get(offset).toInt() and 0xFF) or
                            ((inputBuffer.get(offset + 1).toInt() and 0xFF) shl 8) or
                            ((inputBuffer.get(offset + 2).toInt() and 0xFF) shl 16) or
                            (inputBuffer.get(offset + 3).toInt() shl 24)
                        val outLong = (s.toDouble() * g).toLong()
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
        appliedProVersion = -1L
    }

    private fun syncSettings(force: Boolean) {
        val proVer = proSettingsProvider()
        if (!force && proVer.version == appliedProVersion) return
        engine.updateSettings(
            fineVolumeEnabled = proVer.settings.fineVolumeEnabled,
            fineVolumeStep = proVer.settings.fineVolumeStep
        )
        appliedProVersion = proVer.version
    }

    private fun passThrough(inputBuffer: ByteBuffer, remaining: Int) {
        val output = replaceOutputBuffer(remaining)
        output.put(inputBuffer)
        output.flip()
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
