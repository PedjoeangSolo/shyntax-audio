package com.shyntax.audio

import java.util.Locale
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sinh

/**
 * Pure Kotlin parser & exporter for standard **EqualizerAPO / AutoEQ / squig.link / REW**
 * Parametric EQ `.txt` profiles, mapping directly into Shyntax Audio's 10-band Pro PEQ + Preamp.
 *
 * Supported formats include:
 * - `Preamp: -6.2 dB`
 * - `Filter 1: ON PK Fc 105 Hz Gain -2.4 dB Q 1.41`
 * - `Filter 2: ON LSC Fc 85 Hz Gain 4.5 dB Q 0.71`
 * - `Filter 3: ON HSC Fc 8000 Hz Gain -1.8 dB Q 0.70`
 * - `Filter 4: ON HPQ Fc 25 Hz Q 0.707` / `LP` / `LPF` / `HPF` / `BP` / `NO` / `NOTCH` / `AP` / `OFF`
 * - Optional slope tokens (`12 dB`, `24 dB`, `36 dB`, `48 dB`, `LP24`, `HP48`)
 * - Optional bandwidth in octaves (`BW Oct 1.2`) converted accurately to Q
 */
object AutoEqTxtParser {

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

    const val MAX_INPUT_CHARS: Int = 256 * 1024

    /**
     * Parses an EqualizerAPO / AutoEQ / REW text payload into up to 10 [ProParametricBandConfig]
     * bands plus optional preamp. Returns `null` if neither Preamp nor any valid Filter was found.
     */
    fun parse(rawText: String?): ParseResult? {
        if (rawText.isNullOrBlank() || rawText.length > MAX_INPUT_CHARS) return null

        var preampDb: Float? = null
        val parsed = ArrayList<ProParametricBandConfig>(16)

        val cleaned = rawText.removePrefix("\uFEFF")
        for (rawLine in cleaned.lineSequence()) {
            val line = rawLine.substringBefore('#').substringBefore("//").substringBefore(';').trim()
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

            val gainDb = GAIN_REGEX.find(rest)?.let { parseLocaleFloat(it.groupValues[1]) } ?: 0f
            val qVal = Q_REGEX.find(rest)?.let { parseLocaleFloat(it.groupValues[1]) }
                ?: BW_OCT_REGEX.find(rest)?.let { parseLocaleFloat(it.groupValues[1]) }?.let(::bwOctToQ)
                ?: defaultQFor(filterType)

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

        val maxBands = ProDspSettings.PRO_PARAMETRIC_BAND_COUNT
        val imported = parsed.take(maxBands)
        val overflow = (parsed.size - maxBands).coerceAtLeast(0)
        val padded = List(maxBands) { idx ->
            if (idx < imported.size) {
                imported[idx]
            } else {
                ProParametricBandConfig(
                    filterType = RustFilterType.PEAKING,
                    slopeOrder = 1,
                    frequencyHz = ProDspSettings.DEFAULT_PRO_PEQ_FREQS_HZ[idx],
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
        appendLine(String.format(Locale.US, "Preamp: %.1f dB", preampDb.coerceIn(-12f, 12f)))
        bands.take(ProDspSettings.PRO_PARAMETRIC_BAND_COUNT).forEachIndexed { idx, b ->
            val num = idx + 1
            if (b.filterType == RustFilterType.BYPASS) {
                appendLine("Filter $num: OFF")
                return@forEachIndexed
            }
            val typeStr = when (b.filterType) {
                RustFilterType.PEAKING -> "PK"
                RustFilterType.LOW_SHELF -> "LSC"
                RustFilterType.HIGH_SHELF -> "HSC"
                RustFilterType.LOW_PASS -> "LPQ"
                RustFilterType.HIGH_PASS -> "HPQ"
                RustFilterType.BAND_PASS -> "BP"
                RustFilterType.NOTCH -> "NO"
                RustFilterType.ALL_PASS -> "AP"
                RustFilterType.BYPASS -> "OFF"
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

    private fun mapFilterToken(token: String): Pair<RustFilterType, Int>? {
        val slopeFromSuffix = when {
            token.endsWith("48") -> 4
            token.endsWith("36") -> 3
            token.endsWith("24") -> 2
            token.endsWith("12") -> 1
            else -> 1
        }
        val base = token.removeSuffix("48").removeSuffix("36").removeSuffix("24").removeSuffix("12")
        val type = when (base) {
            "PK", "PEQ", "BELL" -> RustFilterType.PEAKING
            "LS", "LSC", "LSQ", "LOWSHELF" -> RustFilterType.LOW_SHELF
            "HS", "HSC", "HSQ", "HIGHSHELF" -> RustFilterType.HIGH_SHELF
            "LP", "LPQ", "LPF", "LOWPASS" -> RustFilterType.LOW_PASS
            "HP", "HPQ", "HPF", "HIGHPASS" -> RustFilterType.HIGH_PASS
            "BP", "BPF", "BANDPASS" -> RustFilterType.BAND_PASS
            "NO", "NOTCH" -> RustFilterType.NOTCH
            "AP", "APF", "ALLPASS" -> RustFilterType.ALL_PASS
            else -> return null
        }
        return type to slopeFromSuffix
    }

    private fun defaultQFor(type: RustFilterType): Float = when (type) {
        RustFilterType.LOW_SHELF,
        RustFilterType.HIGH_SHELF,
        RustFilterType.LOW_PASS,
        RustFilterType.HIGH_PASS -> 0.7071f
        RustFilterType.NOTCH -> 4.0f
        else -> 1.41f
    }

    private fun bwOctToQ(bwOct: Float): Float {
        if (!bwOct.isFinite() || bwOct <= 0.01f) return 1.0f
        val q = 1.0 / (2.0 * sinh((ln(2.0) / 2.0) * bwOct.toDouble()))
        return q.toFloat().coerceIn(0.1f, 18.0f)
    }

    private fun parseLocaleFloat(raw: String): Float? =
        raw.trim().replace(',', '.').toFloatOrNull()
}
