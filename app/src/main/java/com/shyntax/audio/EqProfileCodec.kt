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

    private fun filterTypeCode(type: RustFilterType): String = when (type) {
        RustFilterType.LOW_SHELF -> "LSC"
        RustFilterType.HIGH_SHELF -> "HSC"
        RustFilterType.LOW_PASS -> "LPF"
        RustFilterType.HIGH_PASS -> "HPF"
        RustFilterType.BAND_PASS -> "BPF"
        RustFilterType.NOTCH -> "NOTCH"
        RustFilterType.ALL_PASS -> "APF"
        RustFilterType.BYPASS -> "OFF"
        RustFilterType.PEAKING -> "PK"
    }

    private fun parseFilterTypeCode(raw: String?): RustFilterType = when (raw?.trim()?.uppercase(Locale.US)) {
        "LSC", "LS", "LOW_SHELF", "LOWSHELF" -> RustFilterType.LOW_SHELF
        "HSC", "HS", "HIGH_SHELF", "HIGHSHELF" -> RustFilterType.HIGH_SHELF
        "LPF", "LP", "LPQ", "LOW_PASS", "LOWPASS" -> RustFilterType.LOW_PASS
        "HPF", "HP", "HPQ", "HIGH_PASS", "HIGHPASS" -> RustFilterType.HIGH_PASS
        "BPF", "BP", "BAND_PASS", "BANDPASS" -> RustFilterType.BAND_PASS
        "NO", "NOTCH", "BAND_REJECT" -> RustFilterType.NOTCH
        "APF", "AP", "ALL_PASS", "ALLPASS" -> RustFilterType.ALL_PASS
        "OFF", "BYPASS" -> RustFilterType.BYPASS
        else -> RustFilterType.PEAKING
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
            val fType = s.parametricFilterTypes.getOrElse(i) { RustFilterType.PEAKING }
            val enabled = fType == RustFilterType.LOW_PASS || fType == RustFilterType.HIGH_PASS ||
                (fType != RustFilterType.BYPASS && kotlin.math.abs(gain) >= 0.01f)
            String.format(
                Locale.US,
                "{\"enabled\":%s,\"type\":\"%s\",\"freq_hz\":%.1f,\"gain_db\":%.2f,\"q\":%.2f}",
                enabled,
                filterTypeCode(fType),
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
            append("  \"eq_enabled\": ${s.eqEnabled},\n")
            append("  \"eq_band_count\": ${s.eqBandCount},\n")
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

    private data class ParsedPeqBand(
        val type: RustFilterType,
        val freqHz: Float,
        val gainDb: Float,
        val q: Float
    )

    private fun parseAutoEqParametric(raw: String, base: AudioEffectSettings): ImportedEqProfile? {
        val preampMatch = Regex("""Preamp:\s*([+-]?\d+(?:[.,]\d+)?)\s*dB""", RegexOption.IGNORE_CASE)
            .find(raw)
        val parsedPreamp = preampMatch?.groupValues?.get(1)?.replace(',', '.')?.toFloatOrNull()
        val filterRegex = Regex(
            """Filter\s+\d+:\s*(ON|OFF)\s+(\w+)\s+Fc\s+(\d+(?:[.,]\d+)?)\s*Hz(?:\s+Gain\s+([+-]?\d+(?:[.,]\d+)?)\s*dB)?(?:\s+Q\s+(\d+(?:[.,]\d+)?))?""",
            RegexOption.IGNORE_CASE
        )
        val parsed = mutableListOf<ParsedPeqBand>()
        for (m in filterRegex.findAll(raw)) {
            if (!m.groupValues[1].equals("ON", ignoreCase = true)) continue
            val fType = parseFilterTypeCode(m.groupValues[2])
            val fc = m.groupValues[3].replace(',', '.').toFloatOrNull() ?: continue
            val gain = m.groupValues[4].replace(',', '.').toFloatOrNull() ?: 0f
            val q = m.groupValues[5].replace(',', '.').toFloatOrNull() ?: 1.0f
            parsed.add(
                ParsedPeqBand(
                    type = fType,
                    freqHz = fc.coerceIn(20f, 20000f),
                    gainDb = gain.coerceIn(-12f, 12f),
                    q = q.coerceIn(0.3f, 4f)
                )
            )
        }
        if (parsed.isEmpty()) return null
        val selected = parsed
            .sortedByDescending {
                if (it.type == RustFilterType.LOW_PASS || it.type == RustFilterType.HIGH_PASS) 100f
                else kotlin.math.abs(it.gainDb)
            }
            .take(AudioEffectSettings.PARAMETRIC_BAND_COUNT)
            .sortedBy { it.freqHz }
        val freqs = MutableList(AudioEffectSettings.PARAMETRIC_BAND_COUNT) {
            AudioEffectSettings.DEFAULT_PARAMETRIC_FREQUENCIES[it]
        }
        val gains = MutableList(AudioEffectSettings.PARAMETRIC_BAND_COUNT) { 0f }
        val qs = MutableList(AudioEffectSettings.PARAMETRIC_BAND_COUNT) { 1f }
        val types = MutableList(AudioEffectSettings.PARAMETRIC_BAND_COUNT) { RustFilterType.PEAKING }
        selected.forEachIndexed { i, b ->
            freqs[i] = b.freqHz
            gains[i] = b.gainDb
            qs[i] = b.q
            types[i] = b.type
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
                parametricQs = qs,
                parametricFilterTypes = types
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
        val eqEnabled = boolField("eq_enabled") ?: true
        val eqBandCount = numField("eq_band_count")?.roundToInt()?.takeIf { it == 10 || it == 31 } ?: 31
        val peqEnabled = boolField("peq_enabled") ?: base.eqParametricActive

        val peqFreqs = base.parametricFrequencies.toMutableList()
        val peqGains = base.parametricGains.toMutableList()
        val peqQs = base.parametricQs.toMutableList()
        val peqTypes = base.parametricFilterTypes.toMutableList()
        val peqBlock = Regex(""""peq_bands"\s*:\s*\[(.*?)]""", RegexOption.DOT_MATCHES_ALL).find(json)?.groupValues?.get(1)
        if (peqBlock != null) {
            val objRegex = Regex("""\{([^}]*)}""")
            val allParsed = mutableListOf<Pair<Boolean, ParsedPeqBand>>()
            for (m in objRegex.findAll(peqBlock)) {
                val obj = m.groupValues[1]
                val en = Regex(""""enabled"\s*:\s*(true|false)""").find(obj)?.groupValues?.get(1)?.toBooleanStrictOrNull() ?: true
                val typeRaw = Regex(""""type"\s*:\s*"([^"]+)"""").find(obj)?.groupValues?.get(1)
                val f = Regex(""""freq_hz"\s*:\s*([+-]?\d+(?:\.\d+)?)""").find(obj)?.groupValues?.get(1)?.toFloatOrNull() ?: continue
                val g = Regex(""""gain_db"\s*:\s*([+-]?\d+(?:\.\d+)?)""").find(obj)?.groupValues?.get(1)?.toFloatOrNull() ?: 0f
                val q = Regex(""""q"\s*:\s*([+-]?\d+(?:\.\d+)?)""").find(obj)?.groupValues?.get(1)?.toFloatOrNull() ?: 1f
                allParsed.add(
                    en to ParsedPeqBand(
                        type = parseFilterTypeCode(typeRaw),
                        freqHz = f.coerceIn(20f, 20000f),
                        gainDb = g.coerceIn(-12f, 12f),
                        q = q.coerceIn(0.3f, 4f)
                    )
                )
            }
            if (allParsed.size == AudioEffectSettings.PARAMETRIC_BAND_COUNT) {
                allParsed.forEachIndexed { i, (en, b) ->
                    peqFreqs[i] = b.freqHz
                    peqGains[i] = if (en) b.gainDb else 0f
                    peqQs[i] = b.q
                    peqTypes[i] = if (en) b.type else RustFilterType.PEAKING
                }
            } else {
                val activeOnly = allParsed.filter { it.first }.map { it.second }
                if (activeOnly.isNotEmpty()) {
                    activeOnly.take(AudioEffectSettings.PARAMETRIC_BAND_COUNT).forEachIndexed { i, b ->
                        peqFreqs[i] = b.freqHz
                        peqGains[i] = b.gainDb
                        peqQs[i] = b.q
                        peqTypes[i] = b.type
                    }
                }
            }
        }

        val updated = base.copy(
            eqEnabled = eqEnabled,
            eqBandCount = eqBandCount,
            eqPreamp = preamp,
            eqLevels = parsedBands ?: base.eqLevels,
            eqParametricActive = peqEnabled,
            parametricFrequencies = peqFreqs,
            parametricGains = peqGains,
            parametricQs = peqQs,
            parametricFilterTypes = peqTypes,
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

    /**
     * Cross-platform 1-file preset bundle (`.shyntax-preset`) carrying multiple EQ/PEQ
     * profiles plus a SHA-256 payload digest for lossless Android <-> Windows sharing.
     */
    fun exportPresetBundleJson(
        presets: List<Pair<String, AudioEffectSettings>>,
        limiterEnabled: Boolean = true
    ): String {
        val entriesJson = presets.joinToString(",\n") { (name, settings) ->
            exportProfileJson(name, settings, limiterEnabled)
                .lines()
                .joinToString("\n") { "    $it" }
        }
        val payload = "[\n$entriesJson\n  ]"
        val digest = sha256Hex(payload)
        return buildString {
            append("{\n")
            append("  \"format\": \"shyntax-preset-bundle-v1\",\n")
            append("  \"version\": 1,\n")
            append("  \"count\": ${presets.size},\n")
            append("  \"sha256\": \"$digest\",\n")
            append("  \"presets\": $payload\n")
            append("}")
        }
    }

    /**
     * Imports a `.shyntax-preset` multi-preset bundle (or gracefully parses a single
     * `shyntax-eq-v2` / AutoEQ profile as a 1-item list). Verifies `sha256` when present.
     * Pure JVM implementation (no `org.json` dependency).
     */
    fun importPresetBundleJson(raw: String, base: AudioEffectSettings): List<ImportedEqProfile> {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return emptyList()
        val formatVal = Regex(""""format"\s*:\s*"([^"]+)"""").find(trimmed)?.groupValues?.get(1)
        if (formatVal != "shyntax-preset-bundle-v1") {
            return listOfNotNull(importProfileText(trimmed, base))
        }
        val presetsKeyIdx = trimmed.indexOf("\"presets\"")
        if (presetsKeyIdx < 0) return emptyList()
        val bracketStart = trimmed.indexOf('[', presetsKeyIdx)
        if (bracketStart < 0) return emptyList()
        val bracketEnd = findMatchingDelimiter(trimmed, bracketStart, '[', ']')
        if (bracketEnd <= bracketStart) return emptyList()

        val payload = trimmed.substring(bracketStart, bracketEnd + 1)
        val expectedSha = Regex(""""sha256"\s*:\s*"([0-9a-fA-F]+)"""").find(trimmed)?.groupValues?.get(1)?.trim()
        if (!expectedSha.isNullOrEmpty() && !sha256Hex(payload).equals(expectedSha, ignoreCase = true)) {
            return emptyList()
        }

        val objects = splitTopLevelJsonObjects(payload)
        val results = mutableListOf<ImportedEqProfile>()
        for (objStr in objects) {
            val parsed = parseProfileJson(objStr, base)
            if (parsed != null) results.add(parsed)
        }
        return results
    }

    private fun findMatchingDelimiter(text: String, openIdx: Int, openCh: Char, closeCh: Char): Int {
        var depth = 0
        var inString = false
        var escaped = false
        for (i in openIdx until text.length) {
            val c = text[i]
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (c == '\\') {
                    escaped = true
                } else if (c == '"') {
                    inString = false
                }
            } else {
                when (c) {
                    '"' -> inString = true
                    openCh -> depth++
                    closeCh -> {
                        depth--
                        if (depth == 0) return i
                    }
                }
            }
        }
        return -1
    }

    private fun splitTopLevelJsonObjects(arrayText: String): List<String> {
        val out = mutableListOf<String>()
        var i = 0
        var inString = false
        var escaped = false
        while (i < arrayText.length) {
            val c = arrayText[i]
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (c == '\\') {
                    escaped = true
                } else if (c == '"') {
                    inString = false
                }
                i++
            } else if (c == '"') {
                inString = true
                i++
            } else if (c == '{') {
                val end = findMatchingDelimiter(arrayText, i, '{', '}')
                if (end <= i) break
                out.add(arrayText.substring(i, end + 1))
                i = end + 1
            } else {
                i++
            }
        }
        return out
    }

    internal fun sha256Hex(text: String): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        return md.digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(Locale.US, it) }
    }
}
