package com.shyntax.audio

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToLong

/**
 * Pure lossless PCM packing utilities used by [BitPerfectOutputFormatProcessor] so
 * Android 14+ USB DACs advertising `MIXER_BEHAVIOR_BIT_PERFECT` with `PCM_32BIT` or
 * `PCM_24BIT_PACKED` receive exact bit-aligned integer PCM without truncation.
 *
 * Inverse float scale (`0x7FFFFFFF = 2147483647.0`) matches Media3's `ToFloatPcmAudioProcessor`
 * (`1.0 / 0x7FFFFFFF`), so all 2^24 24-bit integer values round-trip bit-for-bit identically.
 */
object BitPerfectPcmPacker {
    private const val MEDIA3_FLOAT_SCALE_32 = 2147483647.0 // 0x7FFFFFFF
    private const val MEDIA3_FLOAT_SCALE_24 = MEDIA3_FLOAT_SCALE_32 / 256.0
    private const val MIN_24_BIT = -8_388_608
    private const val MAX_24_BIT = 8_388_607

    /** Zero-pads little-endian 16-bit signed PCM into MSB-aligned 32-bit little-endian PCM. */
    fun packPcm16ToPcm32Le(input: ByteBuffer, output: ByteBuffer) {
        val pos = input.position()
        val limit = input.limit()
        var i = pos
        while (i + 1 < limit) {
            val b0 = input.get(i)
            val b1 = input.get(i + 1)
            output.put(0)
            output.put(0)
            output.put(b0)
            output.put(b1)
            i += 2
        }
        input.position(i)
    }

    /** Zero-pads little-endian 16-bit signed PCM into MSB-aligned 24-bit packed little-endian PCM. */
    fun packPcm16ToPcm24Le(input: ByteBuffer, output: ByteBuffer) {
        val pos = input.position()
        val limit = input.limit()
        var i = pos
        while (i + 1 < limit) {
            val b0 = input.get(i)
            val b1 = input.get(i + 1)
            output.put(0)
            output.put(b0)
            output.put(b1)
            i += 2
        }
        input.position(i)
    }

    /** Zero-pads little-endian 24-bit packed signed PCM into MSB-aligned 32-bit little-endian PCM. */
    fun packPcm24ToPcm32Le(input: ByteBuffer, output: ByteBuffer) {
        val pos = input.position()
        val limit = input.limit()
        var i = pos
        while (i + 2 < limit) {
            val b0 = input.get(i)
            val b1 = input.get(i + 1)
            val b2 = input.get(i + 2)
            output.put(0)
            output.put(b0)
            output.put(b1)
            output.put(b2)
            i += 3
        }
        input.position(i)
    }

    /**
     * Converts native-endian Float32 samples from Media3's `ToFloatPcmAudioProcessor`
     * back to exact 24-bit packed little-endian signed integer PCM.
     */
    fun packFloat32ToPcm24Le(input: ByteBuffer, output: ByteBuffer) {
        val order = input.order()
        val pos = input.position()
        val limit = input.limit()
        var i = pos
        while (i + 3 < limit) {
            val bits = readIntWithOrder(input, i, order)
            val sample = Float.fromBits(bits)
            val s24 = if (sample.isFinite()) {
                (sample.toDouble() * MEDIA3_FLOAT_SCALE_24).roundToLong()
                    .coerceIn(MIN_24_BIT.toLong(), MAX_24_BIT.toLong())
                    .toInt()
            } else {
                0
            }
            output.put((s24 and 0xFF).toByte())
            output.put(((s24 shr 8) and 0xFF).toByte())
            output.put(((s24 shr 16) and 0xFF).toByte())
            i += 4
        }
        input.position(i)
    }

    /**
     * Converts native-endian Float32 samples to 32-bit little-endian signed integer PCM.
     * When [exact24BitIn32] is true (24-bit FLAC/WAV/ALAC sources), recovers the exact 24-bit
     * sample and places zeros in the 8 LSBs (`s24 << 8`) for zero quantization noise.
     */
    fun packFloat32ToPcm32Le(input: ByteBuffer, output: ByteBuffer, exact24BitIn32: Boolean = true) {
        val order = input.order()
        val pos = input.position()
        val limit = input.limit()
        var i = pos
        while (i + 3 < limit) {
            val bits = readIntWithOrder(input, i, order)
            val sample = Float.fromBits(bits)
            val s32 = if (!sample.isFinite()) {
                0
            } else if (exact24BitIn32) {
                val s24 = (sample.toDouble() * MEDIA3_FLOAT_SCALE_24).roundToLong()
                    .coerceIn(MIN_24_BIT.toLong(), MAX_24_BIT.toLong())
                    .toInt()
                s24 shl 8
            } else {
                (sample.toDouble() * MEDIA3_FLOAT_SCALE_32).roundToLong()
                    .coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong())
                    .toInt()
            }
            output.put((s32 and 0xFF).toByte())
            output.put(((s32 shr 8) and 0xFF).toByte())
            output.put(((s32 shr 16) and 0xFF).toByte())
            output.put(((s32 shr 24) and 0xFF).toByte())
            i += 4
        }
        input.position(i)
    }

    private fun readIntWithOrder(buf: ByteBuffer, offset: Int, order: ByteOrder): Int {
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
}

/**
 * Tail Media3 [AudioProcessor] that converts PCM encoding losslessly ONLY when Android 14+
 * USB Bit-Perfect mode is enabled and the connected USB DAC advertises `MIXER_BEHAVIOR_BIT_PERFECT`
 * for an integer encoding (`PCM_32BIT` or `PCM_24BIT_PACKED`) different from Media3's internal
 * encoding (`PCM_FLOAT`, `PCM_24BIT`, or `PCM_16BIT`).
 *
 * Completely inactive (`NOT_SET`, zero CPU overhead) whenever Bit-Perfect mode is off, unsupported,
 * or already matches the DAC's exact bit-perfect encoding.
 */
@UnstableApi
class BitPerfectOutputFormatProcessor(
    private val targetEncodingResolver: (inputEncoding: Int, sampleRateHz: Int, channelCount: Int) -> Int? =
        BitPerfectUsbController::resolveTargetBitPerfectEncoding,
    private val sourceBitDepthProvider: () -> Int? = { AudioOutputMonitor.loadedPlayerTrack?.sourceBitDepth }
) : BaseAudioProcessor() {

    private var pendingSourceEncoding: Int = C.ENCODING_INVALID
    private var pendingTargetEncoding: Int = C.ENCODING_INVALID
    private var pendingExact24BitIn32: Boolean = true

    private var activeSourceEncoding: Int = C.ENCODING_INVALID
    private var activeTargetEncoding: Int = C.ENCODING_INVALID
    private var useExact24BitIn32: Boolean = true

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        pendingSourceEncoding = C.ENCODING_INVALID
        pendingTargetEncoding = C.ENCODING_INVALID
        pendingExact24BitIn32 = true

        val inEnc = inputAudioFormat.encoding
        if (inputAudioFormat.sampleRate <= 0 || inputAudioFormat.channelCount <= 0) {
            return AudioProcessor.AudioFormat.NOT_SET
        }
        if (inEnc != C.ENCODING_PCM_16BIT && inEnc != C.ENCODING_PCM_24BIT && inEnc != C.ENCODING_PCM_FLOAT) {
            return AudioProcessor.AudioFormat.NOT_SET
        }

        val rawTarget = targetEncodingResolver(inEnc, inputAudioFormat.sampleRate, inputAudioFormat.channelCount)
            ?: return AudioProcessor.AudioFormat.NOT_SET
        val targetEnc = BitPerfectEncodingBridge.androidToMedia3PcmEncoding(rawTarget)
        if (targetEnc == C.ENCODING_INVALID || targetEnc == inEnc) {
            return AudioProcessor.AudioFormat.NOT_SET
        }
        val supportedConversion = when (inEnc) {
            C.ENCODING_PCM_16BIT -> targetEnc == C.ENCODING_PCM_24BIT || targetEnc == C.ENCODING_PCM_32BIT
            C.ENCODING_PCM_24BIT -> targetEnc == C.ENCODING_PCM_32BIT
            C.ENCODING_PCM_FLOAT -> targetEnc == C.ENCODING_PCM_24BIT || targetEnc == C.ENCODING_PCM_32BIT
            else -> false
        }
        if (!supportedConversion) {
            return AudioProcessor.AudioFormat.NOT_SET
        }

        pendingSourceEncoding = inEnc
        pendingTargetEncoding = targetEnc
        val depth = sourceBitDepthProvider()
        pendingExact24BitIn32 = depth == null || depth <= 24
        return AudioProcessor.AudioFormat(
            inputAudioFormat.sampleRate,
            inputAudioFormat.channelCount,
            targetEnc
        )
    }

    override fun onFlush() {
        activeSourceEncoding = pendingSourceEncoding
        activeTargetEncoding = pendingTargetEncoding
        useExact24BitIn32 = pendingExact24BitIn32
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining <= 0) return

        val outBytes = when {
            activeSourceEncoding == C.ENCODING_PCM_16BIT && activeTargetEncoding == C.ENCODING_PCM_32BIT ->
                (remaining / 2) * 4
            activeSourceEncoding == C.ENCODING_PCM_16BIT && activeTargetEncoding == C.ENCODING_PCM_24BIT ->
                (remaining / 2) * 3
            activeSourceEncoding == C.ENCODING_PCM_24BIT && activeTargetEncoding == C.ENCODING_PCM_32BIT ->
                (remaining / 3) * 4
            activeSourceEncoding == C.ENCODING_PCM_FLOAT && activeTargetEncoding == C.ENCODING_PCM_24BIT ->
                (remaining / 4) * 3
            activeSourceEncoding == C.ENCODING_PCM_FLOAT && activeTargetEncoding == C.ENCODING_PCM_32BIT ->
                remaining
            else -> return
        }
        if (outBytes <= 0) return

        val output = replaceOutputBuffer(outBytes)
        output.order(ByteOrder.LITTLE_ENDIAN)
        when {
            activeSourceEncoding == C.ENCODING_PCM_16BIT && activeTargetEncoding == C.ENCODING_PCM_32BIT ->
                BitPerfectPcmPacker.packPcm16ToPcm32Le(inputBuffer, output)
            activeSourceEncoding == C.ENCODING_PCM_16BIT && activeTargetEncoding == C.ENCODING_PCM_24BIT ->
                BitPerfectPcmPacker.packPcm16ToPcm24Le(inputBuffer, output)
            activeSourceEncoding == C.ENCODING_PCM_24BIT && activeTargetEncoding == C.ENCODING_PCM_32BIT ->
                BitPerfectPcmPacker.packPcm24ToPcm32Le(inputBuffer, output)
            activeSourceEncoding == C.ENCODING_PCM_FLOAT && activeTargetEncoding == C.ENCODING_PCM_24BIT ->
                BitPerfectPcmPacker.packFloat32ToPcm24Le(inputBuffer, output)
            activeSourceEncoding == C.ENCODING_PCM_FLOAT && activeTargetEncoding == C.ENCODING_PCM_32BIT ->
                BitPerfectPcmPacker.packFloat32ToPcm32Le(inputBuffer, output, exact24BitIn32 = useExact24BitIn32)
        }
        output.flip()
    }

    override fun onReset() {
        pendingSourceEncoding = C.ENCODING_INVALID
        pendingTargetEncoding = C.ENCODING_INVALID
        pendingExact24BitIn32 = true
        activeSourceEncoding = C.ENCODING_INVALID
        activeTargetEncoding = C.ENCODING_INVALID
        useExact24BitIn32 = true
    }
}
