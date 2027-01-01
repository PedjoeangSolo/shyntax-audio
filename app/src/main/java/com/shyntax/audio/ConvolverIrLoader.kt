package com.shyntax.audio

import android.content.Context
import android.net.Uri
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Decoded interleaved Float32 impulse response ready for Rust `StereoConvolver`.
 */
data class DecodedImpulseResponse(
    val name: String,
    val presetId: String,
    val samples: FloatArray,
    val channels: Int,
    val sampleRate: Int
) {
    val frameCount: Int get() = if (channels > 0) samples.size / channels else 0
    val durationMs: Int get() = if (sampleRate > 0) ((frameCount * 1000L) / sampleRate).toInt() else 0
}

/**
 * Built-in deterministic studio / headphone impulse response presets so users can
 * audition the partitioned FFT FIR convolver immediately before importing custom `.wav` IRs.
 */
enum class BuiltInConvolverPreset(
    val id: String,
    val label: String,
    val detail: String
) {
    STUDIO_ROOM("studio_room", "Ruang Studio", "Refleksi awal presisi • 320 ms"),
    NEARFIELD("nearfield", "Monitor Nearfield", "Crosstalk speaker 30° • 140 ms"),
    ANALOG_CONSOLE("analog_console", "Konsol Analog", "Minimum-phase hangat • 24 ms"),
    CONCERT_HALL("concert_hall", "Aula Konser", "Ruang stereo lebar • 950 ms");

    companion object {
        fun fromId(id: String?): BuiltInConvolverPreset? =
            entries.firstOrNull { it.id == id }
    }
}

/**
 * Pure-JVM RIFF WAV impulse response parser (PCM 16 / 24 / 32-bit int & IEEE Float32,
 * mono or stereo) + built-in studio IR synthesizer + persistent custom IR storage.
 */
object ConvolverIrLoader {
    const val MAX_WAV_BYTES = 16 * 1024 * 1024 // 16 MB safety guard
    const val MAX_IR_FRAMES = 131_072 // Matches rust-dsp/src/convolver.rs MAX_IR_FRAMES
    private const val CUSTOM_IR_DIR = "convolver"
    private const val CUSTOM_IR_FILE = "active_ir.wav"

    fun customIrFile(context: Context): File =
        File(File(context.filesDir, CUSTOM_IR_DIR), CUSTOM_IR_FILE)

    /**
     * Parses raw RIFF/WAVE bytes into an interleaved Float32 [DecodedImpulseResponse].
     * Supports uncompressed PCM (`formatTag = 1`: 16/24/32-bit), IEEE float (`formatTag = 3`: 32-bit),
     * and `WAVE_FORMAT_EXTENSIBLE` (`formatTag = 0xFFFE`) with PCM or IEEE float subformat GUIDs.
     */
    fun parseWavBytes(bytes: ByteArray, displayName: String, presetId: String = "custom"): DecodedImpulseResponse? {
        if (bytes.size < 44 || bytes.size > MAX_WAV_BYTES) return null
        if (bytes[0].toInt() != 'R'.code || bytes[1].toInt() != 'I'.code ||
            bytes[2].toInt() != 'F'.code || bytes[3].toInt() != 'F'.code ||
            bytes[8].toInt() != 'W'.code || bytes[9].toInt() != 'A'.code ||
            bytes[10].toInt() != 'V'.code || bytes[11].toInt() != 'E'.code
        ) {
            return null
        }

        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var offset = 12
        var formatTag = -1
        var channels = 0
        var sampleRate = 0
        var bitsPerSample = 0
        var dataOffset = -1
        var dataSize = 0

        while (offset + 8 <= bytes.size) {
            val chunkId = String(bytes, offset, 4, Charsets.US_ASCII)
            val chunkSize = bb.getInt(offset + 4).toLong() and 0xFFFF_FFFFL
            val payloadStart = offset + 8
            if (payloadStart > bytes.size) break
            val available = (bytes.size - payloadStart).toLong()
            val safeSize = minOf(chunkSize, available).toInt()

            when (chunkId) {
                "fmt " -> {
                    if (safeSize >= 16) {
                        formatTag = bb.getShort(payloadStart).toInt() and 0xFFFF
                        channels = bb.getShort(payloadStart + 2).toInt() and 0xFFFF
                        sampleRate = bb.getInt(payloadStart + 4)
                        bitsPerSample = bb.getShort(payloadStart + 14).toInt() and 0xFFFF
                        if (formatTag == 0xFFFE && safeSize >= 40) {
                            // SubFormat GUID first 2 bytes carry 1 (PCM) or 3 (IEEE Float)
                            formatTag = bb.getShort(payloadStart + 24).toInt() and 0xFFFF
                        }
                    }
                }
                "data" -> {
                    dataOffset = payloadStart
                    dataSize = safeSize
                    break
                }
            }

            val padded = chunkSize + (chunkSize and 1L)
            if (padded < 0L || payloadStart + padded > bytes.size.toLong()) break
            offset = (payloadStart + padded).toInt()
        }

        if (dataOffset < 0 || dataSize <= 0) return null
        if (channels !in 1..2 || sampleRate !in 8_000..384_000) return null
        if (formatTag != 1 && formatTag != 3) return null
        if (formatTag == 3 && bitsPerSample != 32) return null
        if (formatTag == 1 && bitsPerSample !in setOf(16, 24, 32)) return null

        val bytesPerSample = bitsPerSample / 8
        val frameBytes = bytesPerSample * channels
        if (frameBytes <= 0) return null
        val frames = minOf(dataSize / frameBytes, MAX_IR_FRAMES)
        if (frames <= 0) return null

        val out = FloatArray(frames * channels)
        var pos = dataOffset
        var peak = 0f
        for (i in out.indices) {
            val v = when {
                formatTag == 3 -> {
                    val f = bb.getFloat(pos)
                    if (f.isFinite()) f else 0f
                }
                bitsPerSample == 16 -> bb.getShort(pos).toFloat() / 32_768f
                bitsPerSample == 24 -> {
                    val b0 = bytes[pos].toInt() and 0xFF
                    val b1 = bytes[pos + 1].toInt() and 0xFF
                    val b2 = bytes[pos + 2].toInt() // sign-extended MSB
                    val sample24 = (b2 shl 16) or (b1 shl 8) or b0
                    sample24.toFloat() / 8_388_608f
                }
                else -> bb.getInt(pos).toFloat() / 2_147_483_648f
            }
            out[i] = v
            val a = kotlin.math.abs(v)
            if (a > peak) peak = a
            pos += bytesPerSample
        }

        // Prevent extreme clipping if an unnormalized IR has peak > 2.0
        if (peak > 2.0f) {
            val scale = 1.0f / peak
            for (i in out.indices) out[i] *= scale
        }

        return DecodedImpulseResponse(
            name = displayName.ifBlank { "Custom IR" },
            presetId = presetId,
            samples = out,
            channels = channels,
            sampleRate = sampleRate
        )
    }

    /**
     * Synthesizes a clean, stereo, unit-energy studio impulse response for a built-in preset.
     */
    fun generateBuiltInPreset(preset: BuiltInConvolverPreset, sampleRate: Int = 48_000): DecodedImpulseResponse {
        val fs = sampleRate.coerceIn(44_100, 96_000)
        return when (preset) {
            BuiltInConvolverPreset.ANALOG_CONSOLE -> {
                // Short minimum-phase warm transformer / console impulse (24 ms)
                val frames = (fs * 0.024).toInt().coerceIn(256, 4096)
                val out = FloatArray(frames * 2)
                out[0] = 0.86f
                out[1] = 0.86f
                // Subtle low-mid body resonance & gentle HF phase softening
                for (n in 1 until frames) {
                    val t = n.toDouble() / fs
                    val env = exp(-t * 320.0)
                    val warm = 0.045 * env * cos(2.0 * PI * 140.0 * t) - 0.015 * exp(-t * 1400.0)
                    out[n * 2] = warm.toFloat()
                    out[n * 2 + 1] = warm.toFloat()
                }
                normalizeIrEnergy(out, 2, targetGain = 1.0f)
                DecodedImpulseResponse(preset.label, preset.id, out, 2, fs)
            }
            BuiltInConvolverPreset.NEARFIELD -> {
                // 30° nearfield speaker crosstalk + subtle desk bounce (140 ms)
                val frames = (fs * 0.14).toInt().coerceIn(1024, 16_384)
                val out = FloatArray(frames * 2)
                out[0] = 0.88f
                out[1] = 0.88f
                // Early acoustic reflections (slightly asymmetric L/R for natural width)
                val tapsL = listOf(
                    (fs * 0.0028).toInt() to 0.18f,
                    (fs * 0.0064).toInt() to -0.11f,
                    (fs * 0.0135).toInt() to 0.08f,
                    (fs * 0.0240).toInt() to -0.05f
                )
                val tapsR = listOf(
                    (fs * 0.0031).toInt() to 0.17f,
                    (fs * 0.0069).toInt() to -0.10f,
                    (fs * 0.0142).toInt() to 0.075f,
                    (fs * 0.0255).toInt() to -0.045f
                )
                for ((idx, g) in tapsL) if (idx < frames) out[idx * 2] += g
                for ((idx, g) in tapsR) if (idx < frames) out[idx * 2 + 1] += g
                var rng = 0x1357_9BDF_2468_ACE1UL
                for (n in (fs * 0.012).toInt() until frames) {
                    val t = n.toDouble() / fs
                    val decay = exp(-t * 34.0) * 0.022
                    rng = xorshift64(rng)
                    val nl = ((rng and 0xFFFFUL).toDouble() / 32768.0 - 1.0)
                    rng = xorshift64(rng)
                    val nr = ((rng and 0xFFFFUL).toDouble() / 32768.0 - 1.0)
                    out[n * 2] += (nl * decay).toFloat()
                    out[n * 2 + 1] += (nr * decay).toFloat()
                }
                normalizeIrEnergy(out, 2, targetGain = 1.0f)
                DecodedImpulseResponse(preset.label, preset.id, out, 2, fs)
            }
            BuiltInConvolverPreset.STUDIO_ROOM -> {
                // Controlled mastering studio room (320 ms)
                val frames = (fs * 0.32).toInt().coerceIn(2048, 32_768)
                val out = FloatArray(frames * 2)
                out[0] = 0.80f
                out[1] = 0.80f
                val early = listOf(0.0052 to 0.22f, 0.0114 to -0.16f, 0.0193 to 0.13f, 0.0298 to -0.09f)
                for ((sec, g) in early) {
                    val iL = (fs * sec).toInt()
                    val iR = (fs * (sec * 1.045)).toInt()
                    if (iL < frames) out[iL * 2] += g
                    if (iR < frames) out[iR * 2 + 1] += g * 0.96f
                }
                var rng = 0xCAFE_BABE_1234_5678UL
                var lpL = 0.0
                var lpR = 0.0
                val lpAlpha = 0.22
                for (n in (fs * 0.015).toInt() until frames) {
                    val t = n.toDouble() / fs
                    val env = exp(-t * 17.5) * 0.045
                    rng = xorshift64(rng)
                    val nl = ((rng and 0xFFFFUL).toDouble() / 32768.0 - 1.0)
                    rng = xorshift64(rng)
                    val nr = ((rng and 0xFFFFUL).toDouble() / 32768.0 - 1.0)
                    lpL += lpAlpha * (nl - lpL)
                    lpR += lpAlpha * (nr - lpR)
                    out[n * 2] += (lpL * env).toFloat()
                    out[n * 2 + 1] += (lpR * env).toFloat()
                }
                normalizeIrEnergy(out, 2, targetGain = 1.0f)
                DecodedImpulseResponse(preset.label, preset.id, out, 2, fs)
            }
            BuiltInConvolverPreset.CONCERT_HALL -> {
                // Spacious symphonic hall stereo tail (950 ms)
                val frames = (fs * 0.95).toInt().coerceIn(4096, 96_000)
                val out = FloatArray(frames * 2)
                out[0] = 0.68f
                out[1] = 0.68f
                val early = listOf(
                    0.014 to 0.24f, 0.023 to -0.19f, 0.036 to 0.16f,
                    0.051 to -0.13f, 0.068 to 0.10f
                )
                for ((sec, g) in early) {
                    val iL = (fs * sec).toInt()
                    val iR = (fs * (sec * 1.07)).toInt()
                    if (iL < frames) out[iL * 2] += g
                    if (iR < frames) out[iR * 2 + 1] += g * 0.95f
                }
                var rng = 0xDEAD_BEEF_9876_5432UL
                var lpL = 0.0
                var lpR = 0.0
                val lpAlpha = 0.16
                for (n in (fs * 0.024).toInt() until frames) {
                    val t = n.toDouble() / fs
                    val env = exp(-t * 6.2) * 0.055 * (1.0 - exp(-t * 45.0))
                    rng = xorshift64(rng)
                    val nl = ((rng and 0xFFFFUL).toDouble() / 32768.0 - 1.0)
                    rng = xorshift64(rng)
                    val nr = ((rng and 0xFFFFUL).toDouble() / 32768.0 - 1.0)
                    lpL += lpAlpha * (nl - lpL)
                    lpR += lpAlpha * (nr - lpR)
                    val mod = 0.92 + 0.08 * sin(2.0 * PI * 1.7 * t)
                    out[n * 2] += (lpL * env * mod).toFloat()
                    out[n * 2 + 1] += (lpR * env * mod).toFloat()
                }
                normalizeIrEnergy(out, 2, targetGain = 1.0f)
                DecodedImpulseResponse(preset.label, preset.id, out, 2, fs)
            }
        }
    }

    private fun normalizeIrEnergy(interleaved: FloatArray, channels: Int, targetGain: Float) {
        var energyL = 0.0
        var energyR = 0.0
        var i = 0
        while (i + channels <= interleaved.size) {
            val l = interleaved[i].toDouble()
            energyL += l * l
            if (channels == 2) {
                val r = interleaved[i + 1].toDouble()
                energyR += r * r
            }
            i += channels
        }
        val rms = sqrt(maxOf(energyL, energyR, 1e-12))
        val scale = (targetGain / rms).toFloat().coerceIn(0.05f, 4.0f)
        for (idx in interleaved.indices) {
            interleaved[idx] = (interleaved[idx] * scale).coerceIn(-1.5f, 1.5f)
        }
    }

    private fun xorshift64(state: ULong): ULong {
        var x = state
        x = x xor (x shl 13)
        x = x xor (x shr 7)
        x = x xor (x shl 17)
        return x
    }

    /**
     * Imports a user-selected `.wav` impulse response URI, persists it privately for
     * reboot survival, publishes it into [ConvolverIrMailbox], and returns it.
     */
    fun importFromUri(context: Context, uri: Uri, displayName: String): DecodedImpulseResponse? {
        val bytes = runCatching {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                val raw = stream.readBytes()
                if (raw.size in 44..MAX_WAV_BYTES) raw else null
            }
        }.getOrNull() ?: return null

        val cleanName = displayName.substringAfterLast('/').substringBeforeLast('.').ifBlank { "Custom IR" }
        val decoded = parseWavBytes(bytes, cleanName, presetId = "custom") ?: return null

        runCatching {
            val dest = customIrFile(context.applicationContext ?: context)
            dest.parentFile?.mkdirs()
            dest.writeBytes(bytes)
        }
        ConvolverIrMailbox.publish(decoded)
        return decoded
    }

    /**
     * Restores the active impulse response (built-in preset or saved custom `.wav`) on app/service startup.
     */
    fun restoreForSettings(context: Context, settings: ProDspSettings) {
        val preset = BuiltInConvolverPreset.fromId(settings.convolverPresetId)
        if (preset != null) {
            ConvolverIrMailbox.publish(generateBuiltInPreset(preset))
            return
        }
        if (settings.convolverPresetId == "custom") {
            val file = customIrFile(context.applicationContext ?: context)
            if (file.isFile && file.length() in 44L..MAX_WAV_BYTES.toLong()) {
                val decoded = runCatching {
                    parseWavBytes(file.readBytes(), settings.convolverIrName.ifBlank { "Custom IR" }, "custom")
                }.getOrNull()
                if (decoded != null) {
                    ConvolverIrMailbox.publish(decoded)
                    return
                }
            }
        }
        if (settings.convolverEnabled && ConvolverIrMailbox.current().ir == null) {
            ConvolverIrMailbox.publish(generateBuiltInPreset(BuiltInConvolverPreset.STUDIO_ROOM))
        }
    }
}

/**
 * Lock-free versioned mailbox delivering loaded FIR impulse responses to the Rust DSP audio thread.
 */
object ConvolverIrMailbox {
    data class VersionedIr(val version: Long, val ir: DecodedImpulseResponse?)

    private val ref = AtomicReference(VersionedIr(0L, null))

    fun current(): VersionedIr = ref.get()

    fun publish(ir: DecodedImpulseResponse?) {
        while (true) {
            val prev = ref.get()
            if (ref.compareAndSet(prev, VersionedIr(prev.version + 1L, ir))) break
        }
    }
}
