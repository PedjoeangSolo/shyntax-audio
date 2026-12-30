package com.shyntax.audio

import java.util.Locale
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.sinh

/**
 * Pure-Kotlin parser & exporter for standard **EqualizerAPO / AutoEQ / squig.link / REW**
 * Parametric EQ `.txt` profiles, mapping directly into Shyntax Audio's 10-band Kotlin Pro PEQ + Preamp.
 *
 * Hardened against malformed, truncated, binary, oversized, or non-standard files:
 * never throws on untrusted input and returns `null` when no valid Preamp or Filter is found.
 */
object AutoEqTxtParser {

    /** Safety limits to prevent OOM/hang on corrupt or multi-megabyte non-text files. */
    const val MAX_INPUT_CHARS = 256_000
    const val MAX_LINES = 4_000
    const val MAX_LINE_LENGTH = 512

    data class ParseResult(
        val preampDb: Float?,
        val bands: List<ProParametricBandConfig>,
        val importedFilterCount: Int,
        val skippedOverflowCount: Int
    )

    private val PREAMP_REGEX = Regex(
        """^\s*Preamp\s*:\s*([+-]?\d+(?:[.,]\d+)?)\s*(?:dB)?""",
        RegexOption.IGNORE_CASE
    )
    private val FILTER_HEADER_REGEX = Regex(
        """^\s*Filter(?:\s+\d+)?\s*:\s*(ON|OFF)\s+([A-Za-z0-9_]+)(.*)$""",
        RegexOption.IGNORE_CASE
    )
    private val FC_REGEX = Regex("""\bFc\s+([+-]?\d+(?:[.,]\d+)?)\s*(k?Hz)?""", RegexOption.IGNORE_CASE)
    private val GAIN_REGEX = Regex("""\bGain\s+([+-]?\d+(?:[.,]\d+)?)\s*(?:dB)?""", RegexOption.IGNORE_CASE)
    private val Q_REGEX = Regex("""\bQ\s+([+-]?\d+(?:[.,]\d+)?)""", RegexOption.IGNORE_CASE)
    private val BW_OCT_REGEX = Regex("""\bBW\s+Oct\s+([+-]?\d+(?:[.,]\d+)?)""", RegexOption.IGNORE_CASE)
    private val SLOPE_DB_REGEX = Regex("""\b(12|24|36|48)\s*dB(?:/oct)?\b""", RegexOption.IGNORE_CASE)

    /**
     * Parses an EqualizerAPO / AutoEQ / REW text payload into up to 10 [ProParametricBandConfig]
     * bands plus optional preamp. Returns `null` if input is empty, binary/corrupt, or contains
     * neither Preamp nor any valid Filter.
     */
    fun parse(rawText: String?): ParseResult? {
        if (rawText.isNullOrBlank()) return null
        val bounded = if (rawText.length > MAX_INPUT_CHARS) rawText.substring(0, MAX_INPUT_CHARS) else rawText
        // Reject obvious binary payloads (NUL bytes or excessive control characters).
        if (looksBinary(bounded)) return null

        var preampDb: Float? = null
        val parsed = ArrayList<ProParametricBandConfig>(16)
        var lineCount = 0

        for (rawLine in bounded.lineSequence()) {
            lineCount++
            if (lineCount > MAX_LINES) break
            val clipped = if (rawLine.length > MAX_LINE_LENGTH) rawLine.substring(0, MAX_LINE_LENGTH) else rawLine
            val line = clipped
                .trimStart('\uFEFF') // UTF-8 BOM safety
                .substringBefore('#')
                .substringBefore("//")
                .substringBefore(';')
                .trim()
            if (line.isEmpty()) continue

            val preampMatch = PREAMP_REGEX.find(line)
            if (preampMatch != null) {
                val parsedPreamp = parseLocaleFloat(preampMatch.groupValues[1])
                if (parsedPreamp != null && parsedPreamp.isFinite()) {
                    preampDb = parsedPreamp.coerceIn(-12f, 12f)
                }
                continue
            }

            val filterMatch = FILTER_HEADER_REGEX.find(line) ?: continue
            val enabledToken = filterMatch.groupValues[1].uppercase(Locale.US)
            val typeToken = filterMatch.groupValues[2].uppercase(Locale.US)
            val rest = filterMatch.groupValues[3]

            if (enabledToken == "OFF" || typeToken == "NONE" || typeToken == "OFF") {
                continue
            }

            val (filterType, tokenSlopeOrder) = mapFilterToken(typeToken) ?: continue
            val fcMatch = FC_REGEX.find(rest) ?: continue
            val rawFc = parseLocaleFloat(fcMatch.groupValues[1]) ?: continue
            val freqHz = if (fcMatch.groupValues[2].equals("kHz", ignoreCase = true)) {
                rawFc * 1000f
            } else {
                rawFc
            }
            if (!freqHz.isFinite() || freqHz < 10f || freqHz > 20_000f) continue

            val rawGain = GAIN_REGEX.find(rest)?.let { parseLocaleFloat(it.groupValues[1]) }
            val gainDb = if (rawGain != null && rawGain.isFinite()) rawGain else 0f

            val rawQ = Q_REGEX.find(rest)?.let { parseLocaleFloat(it.groupValues[1]) }
            val rawBw = BW_OCT_REGEX.find(rest)?.let { parseLocaleFloat(it.groupValues[1]) }
            val qVal = when {
                rawQ != null && rawQ.isFinite() && rawQ > 0f -> rawQ
                rawBw != null && rawBw.isFinite() && rawBw > 0.01f -> bwOctToQ(rawBw)
                else -> defaultQFor(filterType)
            }

            val explicitSlopeOrder = SLOPE_DB_REGEX.find(rest)?.groupValues?.get(1)?.toIntOrNull()?.let { db ->
                (db / 12).coerceIn(1, 4)
            }
            val slopeOrder = explicitSlopeOrder ?: tokenSlopeOrder

            parsed.add(
                ProParametricBandConfig(
                    filterType = filterType,
                    slopeOrder = slopeOrder,
                    frequencyHz = freqHz,
                    gainDb = if (filterType.isUnityAtZeroDb) gainDb else 0f,
                    q = qVal
                ).normalized(freqHz)
            )
        }

        if (parsed.isEmpty() && preampDb == null) return null

        val maxBands = KotlinProDspSettings.PRO_PARAMETRIC_BAND_COUNT
        val imported = parsed.take(maxBands)
        val overflow = (parsed.size - maxBands).coerceAtLeast(0)
        val padded = List(maxBands) { idx ->
            if (idx < imported.size) {
                imported[idx]
            } else {
                ProParametricBandConfig(
                    filterType = ProFilterType.PEAKING,
                    slopeOrder = 1,
                    frequencyHz = KotlinProDspSettings.DEFAULT_PRO_PEQ_FREQS_HZ[idx],
                    gainDb = 0f,
                    q = 1.0f
                )
            }
        }
        return ParseResult(
            preampDb = preampDb,
            bands = padded,
            importedFilterCount = imported.size,
            skippedOverflowCount = overflow
        )
    }

    /**
     * Formats the 10-band Pro PEQ + Preamp into standard EqualizerAPO / AutoEQ `.txt` format.
     */
    fun formatToEqualizerApoTxt(
        preampDb: Float,
        bands: List<ProParametricBandConfig>
    ): String = buildString {
        val safePreamp = if (preampDb.isFinite()) preampDb.coerceIn(-12f, 12f) else 0f
        appendLine(String.format(Locale.US, "Preamp: %.1f dB", safePreamp))
        bands.take(KotlinProDspSettings.PRO_PARAMETRIC_BAND_COUNT).forEachIndexed { idx, rawBand ->
            val b = rawBand.normalized()
            val num = idx + 1
            if (b.filterType == ProFilterType.BYPASS) {
                appendLine("Filter $num: OFF")
                return@forEachIndexed
            }
            val typeStr = when (b.filterType) {
                ProFilterType.PEAKING -> "PK"
                ProFilterType.LOW_SHELF -> "LSC"
                ProFilterType.HIGH_SHELF -> "HSC"
                ProFilterType.LOW_PASS -> "LPQ"
                ProFilterType.HIGH_PASS -> "HPQ"
                ProFilterType.BAND_PASS -> "BP"
                ProFilterType.NOTCH -> "NO"
                ProFilterType.ALL_PASS -> "AP"
                ProFilterType.BYPASS -> "OFF"
            }
            val fcStr = if (b.frequencyHz >= 100f) {
                "${b.frequencyHz.roundToInt()}"
            } else {
                String.format(Locale.US, "%.1f", b.frequencyHz)
            }
            val slopeSuffix = if (b.slopeOrder > 1) " ${b.slopeDbPerOct} dB" else ""
            if (b.filterType.isUnityAtZeroDb) {
                appendLine(
                    String.format(
                        Locale.US,
                        "Filter %d: ON %s Fc %s Hz Gain %+.1f dB Q %.2f%s",
                        num,
                        typeStr,
                        fcStr,
                        b.gainDb,
                        b.q,
                        slopeSuffix
                    )
                )
            } else {
                appendLine(
                    String.format(
                        Locale.US,
                        "Filter %d: ON %s Fc %s Hz Q %.2f%s",
                        num,
                        typeStr,
                        fcStr,
                        b.q,
                        slopeSuffix
                    )
                )
            }
        }
    }.trimEnd()

    private fun looksBinary(text: String): Boolean {
        val sampleLen = minOf(text.length, 4096)
        var controlCount = 0
        for (i in 0 until sampleLen) {
            val ch = text[i]
            if (ch == '\u0000') return true
            if (ch < ' ' && ch != '\n' && ch != '\r' && ch != '\t') {
                controlCount++
            }
        }
        return sampleLen > 0 && controlCount * 10 > sampleLen
    }

    private fun mapFilterToken(token: String): Pair<ProFilterType, Int>? {
        val slopeFromSuffix = when {
            token.endsWith("48") -> 4
            token.endsWith("36") -> 3
            token.endsWith("24") -> 2
            token.endsWith("12") -> 1
            else -> 1
        }
        val base = token.removeSuffix("48").removeSuffix("36").removeSuffix("24").removeSuffix("12")
        val type = when (base) {
            "PK", "PEQ", "BELL" -> ProFilterType.PEAKING
            "LS", "LSC", "LSQ", "LOWSHELF" -> ProFilterType.LOW_SHELF
            "HS", "HSC", "HSQ", "HIGHSHELF" -> ProFilterType.HIGH_SHELF
            "LP", "LPQ", "LPF", "LOWPASS" -> ProFilterType.LOW_PASS
            "HP", "HPQ", "HPF", "HIGHPASS" -> ProFilterType.HIGH_PASS
            "BP", "BPF", "BANDPASS" -> ProFilterType.BAND_PASS
            "NO", "NOTCH" -> ProFilterType.NOTCH
            "AP", "APF", "ALLPASS" -> ProFilterType.ALL_PASS
            else -> return null
        }
        return type to slopeFromSuffix
    }

    private fun defaultQFor(type: ProFilterType): Float = when (type) {
        ProFilterType.LOW_SHELF,
        ProFilterType.HIGH_SHELF,
        ProFilterType.LOW_PASS,
        ProFilterType.HIGH_PASS -> 0.7071f
        ProFilterType.NOTCH -> 4.0f
        else -> 1.41f
    }

    private fun bwOctToQ(bwOct: Float): Float {
        if (!bwOct.isFinite() || bwOct <= 0.01f) return 1.0f
        val q = 1.0 / (2.0 * sinh((ln(2.0) / 2.0) * bwOct.toDouble()))
        return q.toFloat().coerceIn(0.1f, 18.0f)
    }

    private fun parseLocaleFloat(raw: String): Float? =
        raw.trim().replace(',', '.').toFloatOrNull()?.takeIf { it.isFinite() }
}
