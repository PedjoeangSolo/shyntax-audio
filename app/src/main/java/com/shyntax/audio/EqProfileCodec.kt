package com.shyntax.audio

import java.util.Locale
import kotlin.math.ln
import kotlin.math.roundToInt

/**
 * Cross-platform EQ & DSP profile codec (`shyntax-eq-v2` JSON, AutoEQ GraphicEQ,
 * and AutoEQ ParametricEQ) compatible 1:1 with SHYNTAX AUDIO Windows.
 */
data class ImportedEqProfile(
    val name: String,
    val formatLabel: String,
    val settings: AudioEffectSettings,
    val limiterEnabled: Boolean? = null
)

object EqProfileCodec {

    private val ISO_31_FREQS = floatArrayOf(
        20f, 25f, 31.5f, 40f, 50f, 63f, 80f, 100f, 125f, 160f,
        200f, 250f, 315f, 400f, 500f, 630f, 800f, 1000f, 1250f, 1600f,
        2000f, 2500f, 3150f, 4000f, 5000f, 6300f, 8000f, 10000f, 12500f, 16000f,
        20000f
    )

    /**
     * Recommended negative preamp offset (`-max_boost`, snapped to 0.5 dB) to avoid clipping.
     */
    fun recommendedAutoPreampDb(levelsDb: List<Float>): Float {
        val peak = levelsDb.filter { it.isFinite() }.maxOrNull() ?: 0f
        if (peak <= 0.1f) return 0f
        val snapped = -((peak * 2f).roundToInt() / 2f)
        return snapped.coerceIn(-12f, 0f)
    }

    /**
     * Export current Android EQ + DSP state to the exact `shyntax-eq-v2` JSON schema
     * used by SHYNTAX AUDIO Windows for seamless Android <-> Windows profile sync.
     */
    fun exportProfileJson(
        name: String,
        settings: AudioEffectSettings,
        limiterEnabled: Boolean
    ): String {
        val s = settings.normalized()
        val safeName = name.trim().ifEmpty { "Shyntax Android" }
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
        val bandsJson = s.eqLevels.joinToString(",") {
            String.format(Locale.US, "%.2f", it)
        }
        val peqJson = (0 until AudioEffectSettings.PARAMETRIC_BAND_COUNT).joinToString(",") { i ->
            val gain = s.parametricGains[i]
            val enabled = kotlin.math.abs(gain) >= 0.01f
            String.format(
                Locale.US,
                "{\"enabled\":%s,\"type\":\"PK\",\"freq_hz\":%.1f,\"gain_db\":%.2f,\"q\":%.2f}",
                enabled,
                s.parametricFrequencies[i],
                gain,
                s.parametricQs[i]
            )
        }
        // Windows treble_pct is 0..100 (~0..+6 dB shelf); Android treble is -12..+12 dB
        val treblePct = ((s.treble.coerceAtLeast(0) / 12f) * 100f).coerceIn(0f, 100f)
        val loudnessPct = ((s.loudness / 1000f) * 100f).coerceIn(0f, 100f)
        return buildString {
            append("{\n")
            append("  \"format\": \"shyntax-eq-v2\",\n")
            append("  \"name\": \"$safeName\",\n")
            append(String.format(Locale.US, "  \"preamp_db\": %.2f,\n", s.eqPreamp))
            append(String.format(Locale.US, "  \"bass_boost_pct\": %.1f,\n", s.bass.toFloat()))
            append(String.format(Locale.US, "  \"treble_pct\": %.1f,\n", treblePct))
            append(String.format(Locale.US, "  \"treble_db\": %d,\n", s.treble))
            append(String.format(Locale.US, "  \"stereo_width_pct\": %.1f,\n", (100f + s.width).coerceIn(0f, 200f)))
            append(String.format(Locale.US, "  \"crossfeed_pct\": %.1f,\n", s.crossfeed.toFloat()))
            append(String.format(Locale.US, "  \"balance\": %.3f,\n", s.balance))
            append("  \"mono\": ${s.mono},\n")
            append(String.format(Locale.US, "  \"loudness_pct\": %.1f,\n", loudnessPct))
            append("  \"dither_bits\": ${s.ditherBits},\n")
            append("  \"limiter_enabled\": $limiterEnabled,\n")
            append("  \"bands_31_db\": [$bandsJson],\n")
            append("  \"peq_enabled\": ${s.eqParametricActive},\n")
            append("  \"peq_bands\": [$peqJson]\n")
            append("}")
        }
    }

    /**
     * Export 31-band GraphicEQ string compatible with Equalizer APO / AutoEQ / Windows.
     */
    fun exportGraphicEq(levelsDb: List<Float>): String {
        val pairs = ISO_31_FREQS.indices.joinToString("; ") { idx ->
            val hz = ISO_31_FREQS[idx]
            val fStr = if (hz == hz.toInt().toFloat()) "${hz.toInt()}" else String.format(Locale.US, "%.1f", hz)
            val db = levelsDb.getOrElse(idx) { 0f }.coerceIn(-12f, 12f)
            String.format(Locale.US, "%s %.1f", fStr, db)
        }
        return "GraphicEQ: $pairs"
    }

    /**
     * Auto-detects and parses `shyntax-eq-v2` JSON, AutoEQ `GraphicEQ:`, or AutoEQ `ParametricEQ`.
     */
    fun importProfileText(raw: String, base: AudioEffectSettings): ImportedEqProfile? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("{")) {
            return parseProfileJson(trimmed, base)
        }
        if (trimmed.contains("GraphicEQ:", ignoreCase = true)) {
            val bands = parseGraphicEq(trimmed) ?: return null
            val autoPreamp = recommendedAutoPreampDb(bands)
            return ImportedEqProfile(
                name = "AutoEQ GraphicEQ",
                formatLabel = "AutoEQ 31-Band",
                settings = base.copy(
                    eqEnabled = true,
                    eqParametricActive = false,
                    eqBandCount = 31,
                    eqLevels = bands,
                    eqPreamp = autoPreamp
                ).normalized()
            )
        }
        if (Regex("""Filter\s+\d+:""", RegexOption.IGNORE_CASE).containsMatchIn(trimmed)) {
            return parseAutoEqParametric(trimmed, base)
        }
        return null
    }

    /**
     * Parses `GraphicEQ: f1 g1; f2 g2; ...` and log-interpolates onto the 31 ISO 1/3-octave bands.
     */
    fun parseGraphicEq(raw: String): List<Float>? {
        val idx = raw.indexOf("GraphicEQ:", ignoreCase = true)
        val body = if (idx >= 0) raw.substring(idx + "GraphicEQ:".length) else raw
        val points = mutableListOf<Pair<Float, Float>>()
        for (segment in body.split(';')) {
            val tokens = segment.trim().split(Regex("""\s+""")).filter { it.isNotEmpty() }
            if (tokens.size < 2) continue
            val hz = tokens[0].replace(',', '.').toFloatOrNull() ?: continue
            val db = tokens[1].replace(',', '.').toFloatOrNull() ?: continue
            if (hz.isFinite() && hz > 0f && db.isFinite()) {
                points.add(hz to db.coerceIn(-12f, 12f))
            }
        }
        if (points.size < 2) return null
        points.sortBy { it.first }

        return ISO_31_FREQS.map { targetHz ->
            val first = points.first()
            val last = points.last()
            when {
                targetHz <= first.first -> first.second
                targetHz >= last.first -> last.second
                else -> {
                    val logT = ln(targetHz.toDouble())
                    var result = first.second
                    for (w in 0 until points.size - 1) {
                        val (f0, g0) = points[w]
                        val (f1, g1) = points[w + 1]
                        if (targetHz in f0..f1) {
                            val span = ln((f1 / f0).toDouble()).coerceAtLeast(1e-6)
                            val frac = ((logT - ln(f0.toDouble())) / span).toFloat().coerceIn(0f, 1f)
                            result = (g0 + (g1 - g0) * frac).coerceIn(-12f, 12f)
                            break
                        }
                    }
                    result
                }
            }
        }
    }

    private fun parseAutoEqParametric(raw: String, base: AudioEffectSettings): ImportedEqProfile? {
        val preampMatch = Regex("""Preamp:\s*([+-]?\d+(?:[.,]\d+)?)\s*dB""", RegexOption.IGNORE_CASE)
            .find(raw)
        val parsedPreamp = preampMatch?.groupValues?.get(1)?.replace(',', '.')?.toFloatOrNull()
        val filterRegex = Regex(
            """Filter\s+\d+:\s*(ON|OFF)\s+(\w+)\s+Fc\s+(\d+(?:[.,]\d+)?)\s*Hz\s+Gain\s+([+-]?\d+(?:[.,]\d+)?)\s*dB(?:\s+Q\s+(\d+(?:[.,]\d+)?))?""",
            RegexOption.IGNORE_CASE
        )
        val parsed = mutableListOf<Triple<Float, Float, Float>>()
        for (m in filterRegex.findAll(raw)) {
            if (!m.groupValues[1].equals("ON", ignoreCase = true)) continue
            val fc = m.groupValues[3].replace(',', '.').toFloatOrNull() ?: continue
            val gain = m.groupValues[4].replace(',', '.').toFloatOrNull() ?: continue
            val q = m.groupValues[5].replace(',', '.').toFloatOrNull() ?: 1.0f
            parsed.add(Triple(fc.coerceIn(20f, 20000f), gain.coerceIn(-12f, 12f), q.coerceIn(0.3f, 4f)))
        }
        if (parsed.isEmpty()) return null
        // Pick up to 5 most impactful bands (Android Rust DSP has 5 parametric bands) sorted by frequency
        val selected = parsed
            .sortedByDescending { kotlin.math.abs(it.second) }
            .take(AudioEffectSettings.PARAMETRIC_BAND_COUNT)
            .sortedBy { it.first }
        val freqs = MutableList(AudioEffectSettings.PARAMETRIC_BAND_COUNT) {
            AudioEffectSettings.DEFAULT_PARAMETRIC_FREQUENCIES[it]
        }
        val gains = MutableList(AudioEffectSettings.PARAMETRIC_BAND_COUNT) { 0f }
        val qs = MutableList(AudioEffectSettings.PARAMETRIC_BAND_COUNT) { 1f }
        selected.forEachIndexed { i, (f, g, q) ->
            freqs[i] = f
            gains[i] = g
            qs[i] = q
        }
        val finalPreamp = parsedPreamp?.coerceIn(-12f, 12f) ?: recommendedAutoPreampDb(gains)
        return ImportedEqProfile(
            name = "AutoEQ ParametricEQ",
            formatLabel = "AutoEQ PEQ (${selected.size} band)",
            settings = base.copy(
                eqEnabled = true,
                eqParametricActive = true,
                eqPreamp = finalPreamp,
                parametricFrequencies = freqs,
                parametricGains = gains,
                parametricQs = qs
            ).normalized()
        )
    }

    private fun parseProfileJson(json: String, base: AudioEffectSettings): ImportedEqProfile? {
        fun numField(key: String): Float? =
            Regex(""""$key"\s*:\s*([+-]?\d+(?:\.\d+)?)""").find(json)?.groupValues?.get(1)?.toFloatOrNull()
        fun boolField(key: String): Boolean? =
            Regex(""""$key"\s*:\s*(true|false)""").find(json)?.groupValues?.get(1)?.toBooleanStrictOrNull()
        fun strField(key: String): String? =
            Regex(""""$key"\s*:\s*"((?:[^"\\]|\\.)*)"""").find(json)?.groupValues?.get(1)
                ?.replace("\\\"", "\"")?.replace("\\\\", "\\")

        val bandsMatch = Regex(""""bands_31_db"\s*:\s*\[([^\]]*)]""").find(json)
        val parsedBands = bandsMatch?.groupValues?.get(1)
            ?.split(',')
            ?.mapNotNull { it.trim().toFloatOrNull()?.coerceIn(-12f, 12f) }
            ?.takeIf { it.size == 31 }

        // Must contain either shyntax-eq-v2 marker or bands_31_db
        val fmt = strField("format")
        if (parsedBands == null && fmt != "shyntax-eq-v2") return null

        val name = strField("name")?.ifBlank { "Profil Impor" } ?: "Profil Impor"
        val preamp = numField("preamp_db") ?: base.eqPreamp
        val bass = numField("bass_boost_pct")?.roundToInt() ?: base.bass
        val treble = numField("treble_db")?.roundToInt()
            ?: numField("treble_pct")?.let { ((it / 100f) * 6f).roundToInt() }
            ?: base.treble
        val width = numField("stereo_width_pct")?.let { (it - 100f).roundToInt().coerceIn(0, 100) } ?: base.width
        val crossfeed = numField("crossfeed_pct")?.roundToInt() ?: base.crossfeed
        val balance = numField("balance") ?: base.balance
        val mono = boolField("mono") ?: base.mono
        val loudness = numField("loudness_pct")?.let { ((it / 100f) * 1000f).roundToInt() } ?: base.loudness
        val ditherBits = numField("dither_bits")?.roundToInt() ?: base.ditherBits
        val limiterEnabled = boolField("limiter_enabled")
        val peqEnabled = boolField("peq_enabled") ?: base.eqParametricActive

        val peqFreqs = base.parametricFrequencies.toMutableList()
        val peqGains = base.parametricGains.toMutableList()
        val peqQs = base.parametricQs.toMutableList()
        val peqBlock = Regex(""""peq_bands"\s*:\s*\[(.*?)]""", RegexOption.DOT_MATCHES_ALL).find(json)?.groupValues?.get(1)
        if (peqBlock != null) {
            val objRegex = Regex("""\{([^}]*)}""")
            val parsedPeq = mutableListOf<Triple<Float, Float, Float>>()
            for (m in objRegex.findAll(peqBlock)) {
                val obj = m.groupValues[1]
                val en = Regex(""""enabled"\s*:\s*(true|false)""").find(obj)?.groupValues?.get(1)?.toBooleanStrictOrNull() ?: true
                val f = Regex(""""freq_hz"\s*:\s*([+-]?\d+(?:\.\d+)?)""").find(obj)?.groupValues?.get(1)?.toFloatOrNull() ?: continue
                val g = Regex(""""gain_db"\s*:\s*([+-]?\d+(?:\.\d+)?)""").find(obj)?.groupValues?.get(1)?.toFloatOrNull() ?: 0f
                val q = Regex(""""q"\s*:\s*([+-]?\d+(?:\.\d+)?)""").find(obj)?.groupValues?.get(1)?.toFloatOrNull() ?: 1f
                if (en) parsedPeq.add(Triple(f.coerceIn(20f, 20000f), g.coerceIn(-12f, 12f), q.coerceIn(0.3f, 4f)))
            }
            if (parsedPeq.isNotEmpty()) {
                parsedPeq.take(AudioEffectSettings.PARAMETRIC_BAND_COUNT).forEachIndexed { i, (f, g, q) ->
                    peqFreqs[i] = f
                    peqGains[i] = g
                    peqQs[i] = q
                }
            }
        }

        val updated = base.copy(
            eqEnabled = true,
            eqBandCount = 31,
            eqPreamp = preamp,
            eqLevels = parsedBands ?: base.eqLevels,
            eqParametricActive = peqEnabled,
            parametricFrequencies = peqFreqs,
            parametricGains = peqGains,
            parametricQs = peqQs,
            bass = bass,
            treble = treble,
            width = width,
            crossfeed = crossfeed,
            balance = balance,
            mono = mono,
            loudness = loudness,
            ditherBits = ditherBits
        ).normalized()

        return ImportedEqProfile(
            name = name,
            formatLabel = "JSON shyntax-eq-v2",
            settings = updated,
            limiterEnabled = limiterEnabled
        )
    }
}
