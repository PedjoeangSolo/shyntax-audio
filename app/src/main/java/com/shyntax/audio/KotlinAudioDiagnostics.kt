package com.shyntax.audio

import java.util.Locale

/**
 * Pure-Kotlin snapshot & plain-text formatter for privacy-safe audio diagnostics export
 * (clipboard or `.txt` file). Contains zero MAC addresses or personal identifiers.
 */
data class KotlinAudioDiagnosticInput(
    val appVersion: String,
    val deviceModel: String,
    val mimeType: String,
    val sampleRateHz: Int?,
    val channels: Int?,
    val bitrateBps: Int?,
    val pcmEncodingLabel: String,
    val eqEnabled: Boolean,
    val eqBandCount: Int,
    val proSettings: KotlinProDspSettings,
    val limiterEnabled: Boolean,
    val resamplerMode: String,
    val resamplerRateHz: Int,
    val resamplerQuality: String,
    val speed: Float,
    val pitchSemitones: Int,
    val peakDb: Float,
    val rmsDb: Float,
    val clippingSamples: Long,
    val outputs: List<Pair<String, String>>
)

object KotlinAudioDiagnostics {
    fun formatReport(input: KotlinAudioDiagnosticInput): String = buildString {
        appendLine("=== SHYNTAX AUDIO (KOTLIN) — LAPORAN DIAGNOSTIK AUDIO ===")
        if (input.appVersion.isNotBlank()) appendLine("Versi Aplikasi : ${input.appVersion}")
        if (input.deviceModel.isNotBlank()) appendLine("Model Perangkat: ${input.deviceModel}")
        appendLine("Mesin DSP      : Kotlin Murni + Media3 AudioTrack")
        appendLine()

        appendLine("[1. SUMBER BERKAS]")
        appendLine("Codec / MIME    : ${input.mimeType.ifBlank { "Belum tersedia" }}")
        appendLine("Sample Rate     : ${input.sampleRateHz?.let { "$it Hz" } ?: "Tidak dilaporkan decoder"}")
        appendLine("Kanal           : ${input.channels?.toString() ?: "Tidak tersedia"}")
        appendLine("Bitrate         : ${input.bitrateBps?.let { "${it / 1000} kbps" } ?: "Tidak tersedia"}")
        appendLine("Format PCM      : ${input.pcmEncodingLabel}")
        appendLine()

        appendLine("[2. RANTAI PROSES KOTLIN]")
        val eqModeLabel = when {
            !input.eqEnabled -> "Nonaktif (Bypass)"
            input.proSettings.proPeqEnabled -> "Parametrik Pro 10-Band (Biquad Kotlin 64-bit)"
            else -> "Graphic / Android Equalizer (${input.eqBandCount}-Band)"
        }
        appendLine("Equalizer       : $eqModeLabel")
        appendLine(String.format(Locale.US, "Preamp          : %+.1f dB", input.proSettings.preampDb))
        val activeProBands = input.proSettings.parametricBands.count {
            it.filterType != ProFilterType.BYPASS &&
                (!it.filterType.isUnityAtZeroDb || kotlin.math.abs(it.gainDb) >= 0.05f)
        }
        appendLine("Filter Pro Aktif: $activeProBands / ${KotlinProDspSettings.PRO_PARAMETRIC_BAND_COUNT}")
        val fineVolLabel = if (input.proSettings.fineVolumeEnabled) {
            String.format(
                Locale.US,
                "Aktif (Langkah %d/100 • %.1f dB, redaman saja)",
                input.proSettings.fineVolumeStep,
                input.proSettings.fineVolumeDb
            )
        } else {
            "Nonaktif (default)"
        }
        appendLine("Volume Halus IEM: $fineVolLabel")
        appendLine("Limiter PCM16   : ${if (input.limiterEnabled) "Aktif (-1 dBFS)" else "Nonaktif"}")
        appendLine("Resampler PCM   : ${input.resamplerMode} (target ${input.resamplerRateHz} Hz, ${input.resamplerQuality})")
        appendLine(String.format(Locale.US, "Tempo / Pitch   : %.2fx / %+d semitone", input.speed, input.pitchSemitones))
        appendLine(String.format(Locale.US, "Analyzer PCM    : Peak %.1f dBFS | RMS %.1f dBFS | Clipping: %d", input.peakDb, input.rmsDb, input.clippingSamples))
        appendLine()

        appendLine("[3. PERANGKAT OUTPUT TERDETEKSI (${input.outputs.size})]")
        if (input.outputs.isEmpty()) {
            appendLine("  - Belum ada perangkat output yang terdeteksi")
        } else {
            input.outputs.forEach { (name, type) ->
                appendLine("  - $name ($type)")
            }
        }
        appendLine()
        appendLine("Catatan: Multiband GR, LUFS/True Peak presisi, Phase/M-S, USB Bit-Perfect, AAudio Exclusive, dan Milkdrop khusus tersedia di edisi Shyntax Audio 2.0 Rust.")
    }.trimEnd()
}
