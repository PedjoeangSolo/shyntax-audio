package com.shyntax.audio

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import java.net.UnknownHostException
import java.text.Normalizer
import kotlin.math.abs

/**
 * Strongly verified MusicBrainz recording match.
 */
data class MusicBrainzMatch(
    val recordingMbid: String,
    val title: String,
    val artist: String,
    val album: String? = null,
    val year: String? = null,
    val releaseMbid: String? = null,
    val durationMs: Long,
    val score: Int
)

/**
 * Why an online lookup failed, kept apart because the honest advice differs per kind.
 *
 * Verified live on 2026-12-21: MusicBrainz answers most search requests right now
 * with `503 {"error":"The MusicBrainz web server is currently busy..."}` plus
 * `Retry-After: 1`. The old client folded that into one "check your internet"
 * message, which blamed the user's connection for the server's load shedding.
 */
enum class OnlineFailureKind {
    /** 503/429: the server itself asked us to come back later. */
    SERVER_BUSY,

    /** DNS/connect failed outright: nothing on this network can reach the host. */
    NO_CONNECTION,

    /** The connection opened but the answer never arrived in time. */
    TIMEOUT,

    /** Any other HTTP or transport failure. */
    HTTP_ERROR
}

data class OnlineLookupFailure(
    val kind: OnlineFailureKind,
    val httpCode: Int? = null
) {
    /**
     * Indonesian explanation for [stageLabel] ("MusicBrainz" for the search,
     * "Cover Art Archive" for the artwork). A busy server is never dressed up
     * as a problem with the user's internet.
     */
    fun message(stageLabel: String): String = when (kind) {
        OnlineFailureKind.SERVER_BUSY ->
            "Server $stageLabel sedang sibuk, sudah dicoba ulang tapi masih ditolak. " +
                "Internetmu belum tentu bermasalah — coba lagi beberapa menit lagi."
        OnlineFailureKind.NO_CONNECTION ->
            "Tidak ada koneksi internet yang bisa menjangkau $stageLabel. " +
                "Periksa data seluler atau Wi-Fi, lalu coba lagi."
        OnlineFailureKind.TIMEOUT ->
            "Koneksi ke $stageLabel kehabisan waktu, servernya lambat menjawab. " +
                "Coba lagi sebentar lagi."
        OnlineFailureKind.HTTP_ERROR ->
            "$stageLabel menjawab dengan galat" +
                (httpCode?.let { " HTTP $it" } ?: "") + ". Coba lagi sebentar lagi."
    }
}

sealed class RecordingSearchResult {
    data class Matched(val match: MusicBrainzMatch) : RecordingSearchResult()

    /** The server answered; no candidate passed the strict title + duration checks. */
    data object NotFound : RecordingSearchResult()
    data class Failed(val failure: OnlineLookupFailure) : RecordingSearchResult()

    /** Unclassified failure, kept for callers that cannot tell the kinds apart. */
    data object NetworkError : RecordingSearchResult()
}

/**
 * Cover-art answer with the failure kept apart from a definitive 404, so a busy
 * archive can never be remembered as "this release has no cover".
 */
sealed class CoverArtResult {
    class Found(val bytes: ByteArray) : CoverArtResult()
    data object NotFound : CoverArtResult()
    data class Failed(val failure: OnlineLookupFailure) : CoverArtResult()
}

/**
 * Pure network boundary for online metadata lookups.
 *
 * Notice the parameter list of [searchRecording]: by type signature, ONLY a clean title
 * and duration in milliseconds can ever be sent — never local artist, album, folder, or URI.
 */
interface OnlineMetadataClient {
    fun searchRecording(cleanTitle: String, durationMs: Long): RecordingSearchResult
    fun fetchCoverArt(releaseMbid: String): ByteArray?

    /**
     * Cover art with the failure kind preserved. The default wraps [fetchCoverArt]
     * for simple fakes; the live client overrides it with the real classification.
     */
    fun fetchCoverArtResult(releaseMbid: String): CoverArtResult =
        fetchCoverArt(releaseMbid)?.takeIf { it.isNotEmpty() }
            ?.let { CoverArtResult.Found(it) } ?: CoverArtResult.NotFound
}

/**
 * Thread-safe rate limiter enforcing MusicBrainz's 1 request/second policy.
 * Injectable [clockMs] and [sleeper] allow deterministic zero-delay unit testing.
 */
class RequestRateLimiter(
    private val minIntervalMs: Long = 1_050L,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val sleeper: (Long) -> Unit = { Thread.sleep(it) }
) {
    private val lock = Any()
    private var lastRequestAtMs: Long = Long.MIN_VALUE

    fun acquire() {
        synchronized(lock) {
            val now = clockMs()
            if (lastRequestAtMs != Long.MIN_VALUE) {
                val elapsed = now - lastRequestAtMs
                val waitMs = minIntervalMs - elapsed
                if (waitMs > 0L) {
                    sleeper(waitMs)
                }
            }
            lastRequestAtMs = clockMs()
        }
    }
}

/**
 * Pure JVM MusicBrainz Lucene query builder and strict JSON response matcher.
 *
 * Rejects weak matches:
 * - Missing or non-positive candidate duration
 * - Duration delta > ±5 seconds ([DURATION_TOLERANCE_MS])
 * - Lucene score < [MIN_SCORE]
 * - Weak title similarity (< [MIN_TITLE_SIMILARITY])
 */
object MusicBrainzMatcher {
    const val DURATION_TOLERANCE_MS = 5_000L
    const val MIN_SCORE = 80
    const val MIN_TITLE_SIMILARITY = 0.80
    const val REPO_CONTACT_URL = "https://github.com/PedjoeangSolo/shyntax-audio"

    private val LUCENE_SPECIAL_CHARS = setOf(
        '+', '-', '&', '|', '!', '(', ')', '{', '}', '[', ']', '^', '"', '~', '*', '?', ':', '\\', '/'
    )
    private val COMBINING_DIACRITICS = Regex("\\p{InCombiningDiacriticalMarks}+")
    private val NON_ALNUM_SPACE = Regex("[^\\p{L}\\p{Nd}]+")
    private val TRAILING_PARENS = Regex("""\s*[\(\[][^\)\]]+[\)\]]\s*$""")
    private val MBID_REGEX = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

    fun buildUserAgent(versionName: String): String {
        val safeVersion = versionName.trim().ifBlank { "2.0" }
        return "SHYNTAX-AUDIO/$safeVersion ($REPO_CONTACT_URL)"
    }

    /**
     * Builds the Lucene query for `/ws/2/recording` using ONLY clean title + duration window.
     * Returns `null` if the title or duration is unusable.
     */
    fun buildRecordingQuery(cleanTitle: String, durationMs: Long): String? {
        val trimmed = cleanTitle.trim()
        if (trimmed.length < 2 || MetadataPrecedence.isPlaceholderTitle(trimmed)) return null
        if (durationMs <= 0L) return null
        val escaped = escapeLucenePhrase(trimmed)
        if (escaped.isBlank()) return null
        val minDur = (durationMs - DURATION_TOLERANCE_MS).coerceAtLeast(1_000L)
        val maxDur = durationMs + DURATION_TOLERANCE_MS
        return """recording:"$escaped" AND dur:[$minDur TO $maxDur]"""
    }

    fun buildRecordingSearchUrl(cleanTitle: String, durationMs: Long, limit: Int = 5): String? {
        val query = buildRecordingQuery(cleanTitle, durationMs) ?: return null
        val encoded = URLEncoder.encode(query, "UTF-8")
        return "https://musicbrainz.org/ws/2/recording/?query=$encoded&fmt=json&limit=${limit.coerceIn(1, 10)}"
    }

    fun isValidMbid(mbid: String?): Boolean =
        !mbid.isNullOrBlank() && MBID_REGEX.matches(mbid.trim())

    /**
     * Parses a MusicBrainz `/ws/2/recording` JSON payload and selects the strongest verified match,
     * or returns `null` if no candidate passes all duration, score, and title checks.
     */
    fun findBestMatch(
        queryTitle: String,
        queryDurationMs: Long,
        responseJson: String
    ): MusicBrainzMatch? {
        if (queryTitle.isBlank() || queryDurationMs <= 0L || responseJson.isBlank()) return null
        val root = runCatching { JSONObject(responseJson) }.getOrNull() ?: return null
        val recordings = root.optJSONArray("recordings") ?: return null

        val normQuery = normalizeForComparison(queryTitle)
        if (normQuery.isBlank()) return null

        data class RankedCandidate(
            val match: MusicBrainzMatch,
            val exactTitle: Boolean,
            val similarity: Double,
            val durationDiffMs: Long,
            val releaseQuality: Int
        )

        var best: RankedCandidate? = null

        for (i in 0 until recordings.length()) {
            val rec = recordings.optJSONObject(i) ?: continue
            val score = rec.optInt("score", -1)
            if (score < MIN_SCORE) continue

            val lengthMs = rec.optLong("length", -1L)
            if (lengthMs <= 0L) continue
            val durationDiff = abs(lengthMs - queryDurationMs)
            if (durationDiff > DURATION_TOLERANCE_MS) continue

            val recTitle = rec.optString("title", "").trim()
            if (recTitle.isBlank()) continue

            val normCandidate = normalizeForComparison(recTitle)
            val normCandidateBase = normalizeForComparison(recTitle.replace(TRAILING_PARENS, ""))
            val exactTitle = normCandidate == normQuery
            val similarity = maxOf(
                titleSimilarity(normQuery, normCandidate),
                if (normCandidateBase.isNotBlank()) titleSimilarity(normQuery, normCandidateBase) * 0.98 else 0.0
            )
            if (similarity < MIN_TITLE_SIMILARITY) continue

            val artist = extractArtistCredit(rec.optJSONArray("artist-credit"))
            if (artist.isNullOrBlank()) continue

            val recordingId = rec.optString("id", "").trim()
            if (recordingId.isBlank()) continue

            val pickedRelease = pickBestRelease(rec.optJSONArray("releases"))
            val fallbackYear = extractFourDigitYear(rec.optString("first-release-date", ""))

            val candidate = RankedCandidate(
                match = MusicBrainzMatch(
                    recordingMbid = recordingId,
                    title = recTitle,
                    artist = artist,
                    album = pickedRelease?.title,
                    year = pickedRelease?.year ?: fallbackYear,
                    releaseMbid = pickedRelease?.id,
                    durationMs = lengthMs,
                    score = score
                ),
                exactTitle = exactTitle,
                similarity = similarity,
                durationDiffMs = durationDiff,
                releaseQuality = pickedRelease?.quality ?: 0
            )

            val currentBest = best
            if (currentBest == null || isBetterCandidate(
                    aExact = candidate.exactTitle,
                    aSim = candidate.similarity,
                    aScore = candidate.match.score,
                    aDiff = candidate.durationDiffMs,
                    aRelQ = candidate.releaseQuality,
                    bExact = currentBest.exactTitle,
                    bSim = currentBest.similarity,
                    bScore = currentBest.match.score,
                    bDiff = currentBest.durationDiffMs,
                    bRelQ = currentBest.releaseQuality
                )
            ) {
                best = candidate
            }
        }

        return best?.match
    }

    private fun isBetterCandidate(
        aExact: Boolean,
        aSim: Double,
        aScore: Int,
        aDiff: Long,
        aRelQ: Int,
        bExact: Boolean,
        bSim: Double,
        bScore: Int,
        bDiff: Long,
        bRelQ: Int
    ): Boolean {
        if (aExact != bExact) return aExact
        if (abs(aSim - bSim) > 0.02) return aSim > bSim
        if (aScore != bScore) return aScore > bScore
        if (aRelQ != bRelQ) return aRelQ > bRelQ
        return aDiff < bDiff
    }

    private data class PickedRelease(
        val id: String,
        val title: String,
        val year: String?,
        val quality: Int
    )

    private fun pickBestRelease(releases: JSONArray?): PickedRelease? {
        if (releases == null || releases.length() == 0) return null
        var best: PickedRelease? = null
        for (i in 0 until releases.length()) {
            val rel = releases.optJSONObject(i) ?: continue
            val id = rel.optString("id", "").trim()
            val title = rel.optString("title", "").trim()
            if (!isValidMbid(id) || title.isBlank()) continue

            val status = rel.optString("status", "")
            val group = rel.optJSONObject("release-group")
            val primaryType = group?.optString("primary-type", "").orEmpty()
            val secondaryTypes = group?.optJSONArray("secondary-types")
            val hasSecondary = secondaryTypes != null && secondaryTypes.length() > 0
            val year = extractFourDigitYear(rel.optString("date", ""))

            var quality = 1
            if (status.equals("Official", ignoreCase = true)) quality += 10
            when {
                primaryType.equals("Album", ignoreCase = true) && !hasSecondary -> quality += 20
                primaryType.equals("Album", ignoreCase = true) -> quality += 10
                primaryType.equals("EP", ignoreCase = true) -> quality += 8
                primaryType.equals("Single", ignoreCase = true) -> quality += 6
            }
            if (year != null) quality += 1

            val candidate = PickedRelease(id = id, title = title, year = year, quality = quality)
            val prev = best
            if (prev == null || candidate.quality > prev.quality) {
                best = candidate
            }
        }
        return best
    }

    private fun extractArtistCredit(credits: JSONArray?): String? {
        if (credits == null || credits.length() == 0) return null
        val sb = StringBuilder()
        for (i in 0 until credits.length()) {
            val credit = credits.optJSONObject(i) ?: continue
            val name = credit.optString("name", "").trim()
                .ifBlank { credit.optJSONObject("artist")?.optString("name", "")?.trim().orEmpty() }
            if (name.isBlank()) continue
            sb.append(name)
            val join = credit.optString("joinphrase", "")
            if (join.isNotEmpty() && i < credits.length() - 1) {
                sb.append(join)
            } else if (i < credits.length() - 1) {
                sb.append(", ")
            }
        }
        return sb.toString().trim().takeIf { it.isNotBlank() }
    }

    internal fun normalizeForComparison(text: String): String {
        val decomposed = Normalizer.normalize(text, Normalizer.Form.NFD)
        val noDiacritics = COMBINING_DIACRITICS.replace(decomposed, "")
        return NON_ALNUM_SPACE.replace(noDiacritics.lowercase(), " ").trim()
    }

    internal fun titleSimilarity(a: String, b: String): Double {
        if (a.isBlank() || b.isBlank()) return 0.0
        if (a == b) return 1.0
        val tokensA = a.split(' ').filter { it.isNotBlank() }
        val tokensB = b.split(' ').filter { it.isNotBlank() }
        if (tokensA.isEmpty() || tokensB.isEmpty()) return 0.0

        val setA = tokensA.toSet()
        val setB = tokensB.toSet()
        val intersection = setA.intersect(setB).size
        val dice = (2.0 * intersection) / (setA.size + setB.size)
        val jaccard = intersection.toDouble() / setA.union(setB).size
        return (dice + jaccard) / 2.0
    }

    private fun escapeLucenePhrase(input: String): String {
        val sb = StringBuilder(input.length)
        for (ch in input) {
            if (ch in LUCENE_SPECIAL_CHARS) {
                sb.append('\\')
            }
            sb.append(ch)
        }
        return sb.toString().trim()
    }

    private fun extractFourDigitYear(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        return Regex("\\b(\\d{4})\\b").find(raw)?.groupValues?.get(1)
    }
}

/**
 * Live HTTPS client for MusicBrainz `/ws/2/recording` + Cover Art Archive `/release/{mbid}/front-500`.
 *
 * - Honest User-Agent containing app name, version, and repository URL (verified
 *   live: MusicBrainz accepts it, no 403)
 * - Enforces 1 request/second via [RequestRateLimiter], retries included
 * - Polite retries only where they can help: a busy server (503/429) gets two more
 *   attempts after a real pause that never undercuts `Retry-After`, a timeout gets
 *   one. No connection at all is not retried — the network will not appear because
 *   we asked twice in the same second.
 * - Timeouts sized for mobile data. The old 5 s connect + 5 s read was shorter
 *   than the lyrics fetch in the same app (10 s/10 s), and MusicBrainz search is
 *   the slower of the two services.
 * - Bounded response sizes, HTTPS-only redirects. Cover Art Archive verified live:
 *   307 to `archive.org/download/...`, then 302 to a `*.archive.org` host, both
 *   HTTPS, so the manual redirect walk stays — just with room for one more hop.
 *
 * [connectionFactory] and [sleeper] exist so unit tests can script 503s, redirects,
 * and timeouts without ever touching the real network.
 */
class MusicBrainzHttpClient(
    versionName: String = BuildConfig.VERSION_NAME,
    private val rateLimiter: RequestRateLimiter = RequestRateLimiter(minIntervalMs = 1_050L),
    private val connectTimeoutMs: Int = 10_000,
    private val readTimeoutMs: Int = 15_000,
    private val artReadTimeoutMs: Int = 20_000,
    private val sleeper: (Long) -> Unit = { Thread.sleep(it) },
    private val connectionFactory: (URL) -> HttpURLConnection = {
        it.openConnection() as HttpURLConnection
    }
) : OnlineMetadataClient {

    private val userAgent: String = MusicBrainzMatcher.buildUserAgent(versionName)

    override fun searchRecording(cleanTitle: String, durationMs: Long): RecordingSearchResult {
        val urlText = MusicBrainzMatcher.buildRecordingSearchUrl(cleanTitle, durationMs)
            ?: return RecordingSearchResult.NotFound
        return when (val response = httpGetWithRetry(
            urlText = urlText,
            acceptHeader = "application/json",
            readTimeout = readTimeoutMs,
            maxBytes = MAX_JSON_BYTES
        )) {
            is HttpResult.Ok -> {
                val match = MusicBrainzMatcher.findBestMatch(
                    queryTitle = cleanTitle,
                    queryDurationMs = durationMs,
                    responseJson = response.bytes.toString(Charsets.UTF_8)
                )
                if (match != null) RecordingSearchResult.Matched(match) else RecordingSearchResult.NotFound
            }
            HttpResult.NotFound -> RecordingSearchResult.NotFound
            is HttpResult.Failed -> RecordingSearchResult.Failed(response.failure)
        }
    }

    override fun fetchCoverArt(releaseMbid: String): ByteArray? =
        (fetchCoverArtResult(releaseMbid) as? CoverArtResult.Found)?.bytes

    override fun fetchCoverArtResult(releaseMbid: String): CoverArtResult {
        if (!MusicBrainzMatcher.isValidMbid(releaseMbid)) return CoverArtResult.NotFound
        val urlText = "https://coverartarchive.org/release/${releaseMbid.trim()}/front-500"
        return when (val res = httpGetWithRetry(
            urlText = urlText,
            acceptHeader = "image/*",
            readTimeout = artReadTimeoutMs,
            maxBytes = MAX_ARTWORK_BYTES
        )) {
            is HttpResult.Ok -> CoverArtResult.Found(res.bytes)
            HttpResult.NotFound -> CoverArtResult.NotFound
            is HttpResult.Failed -> CoverArtResult.Failed(res.failure)
        }
    }

    private sealed class HttpResult {
        class Ok(val bytes: ByteArray) : HttpResult()
        data object NotFound : HttpResult()
        class Failed(
            val failure: OnlineLookupFailure,
            val retryAfterMs: Long? = null
        ) : HttpResult()
    }

    /**
     * One logical GET, retried only for the failures that time can fix. Every
     * attempt — first try and retries alike — passes through the rate limiter, so
     * retrying can never break MusicBrainz's 1 request/second rule.
     */
    private fun httpGetWithRetry(
        urlText: String,
        acceptHeader: String,
        readTimeout: Int,
        maxBytes: Int
    ): HttpResult {
        var lastFailure: HttpResult.Failed? = null
        for (attempt in 0..MAX_RETRIES) {
            if (attempt > 0) {
                val failure = lastFailure ?: break
                // MusicBrainz currently says "Retry-After: 1" and is still busy
                // seconds later, so our own pause is the floor and the header can
                // only ever make it longer.
                val pause = maxOf(failure.retryAfterMs ?: 0L, RETRY_PAUSES_MS[attempt - 1])
                    .coerceAtMost(MAX_RETRY_PAUSE_MS)
                sleeper(pause)
            }
            rateLimiter.acquire()
            when (val result = httpGetBounded(urlText, acceptHeader, readTimeout, maxBytes)) {
                is HttpResult.Ok, HttpResult.NotFound -> return result
                is HttpResult.Failed -> {
                    lastFailure = result
                    val retriesLeft = when (result.failure.kind) {
                        OnlineFailureKind.SERVER_BUSY -> MAX_RETRIES
                        OnlineFailureKind.TIMEOUT -> 1
                        OnlineFailureKind.NO_CONNECTION, OnlineFailureKind.HTTP_ERROR -> 0
                    }
                    if (attempt >= retriesLeft) return result
                }
            }
        }
        return lastFailure ?: HttpResult.Failed(OnlineLookupFailure(OnlineFailureKind.HTTP_ERROR))
    }

    private fun httpGetBounded(
        urlText: String,
        acceptHeader: String,
        readTimeout: Int,
        maxBytes: Int
    ): HttpResult {
        var currentUrl = urlText
        try {
            repeat(MAX_REDIRECTS + 1) {
                val parsed = URL(currentUrl)
                if (!parsed.protocol.equals("https", ignoreCase = true)) {
                    return HttpResult.Failed(OnlineLookupFailure(OnlineFailureKind.HTTP_ERROR))
                }
                val conn = connectionFactory(parsed)
                try {
                    conn.requestMethod = "GET"
                    conn.connectTimeout = connectTimeoutMs
                    conn.readTimeout = readTimeout
                    conn.instanceFollowRedirects = false
                    conn.setRequestProperty("User-Agent", userAgent)
                    conn.setRequestProperty("Accept", acceptHeader)
                    val code = conn.responseCode
                    if (code in 300..399) {
                        val location = conn.getHeaderField("Location")?.trim()
                        if (location.isNullOrBlank()) {
                            return HttpResult.Failed(OnlineLookupFailure(OnlineFailureKind.HTTP_ERROR, code))
                        }
                        val resolved = URL(parsed, location)
                        if (!resolved.protocol.equals("https", ignoreCase = true)) {
                            return HttpResult.Failed(OnlineLookupFailure(OnlineFailureKind.HTTP_ERROR, code))
                        }
                        currentUrl = resolved.toString()
                        return@repeat
                    }
                    if (code == HttpURLConnection.HTTP_NOT_FOUND) return HttpResult.NotFound
                    if (code == 429 || code == HttpURLConnection.HTTP_UNAVAILABLE) {
                        return HttpResult.Failed(
                            failure = OnlineLookupFailure(OnlineFailureKind.SERVER_BUSY, code),
                            retryAfterMs = parseRetryAfterMs(conn.getHeaderField("Retry-After"))
                        )
                    }
                    if (code != HttpURLConnection.HTTP_OK) {
                        return HttpResult.Failed(OnlineLookupFailure(OnlineFailureKind.HTTP_ERROR, code))
                    }
                    val bytes = conn.inputStream.use { stream ->
                        val out = ByteArrayOutputStream()
                        val buf = ByteArray(8192)
                        var total = 0
                        while (true) {
                            val n = stream.read(buf)
                            if (n < 0) break
                            total += n
                            if (total > maxBytes) return@use null
                            out.write(buf, 0, n)
                        }
                        out.toByteArray().takeIf { it.isNotEmpty() }
                    }
                    return if (bytes != null) {
                        HttpResult.Ok(bytes)
                    } else {
                        HttpResult.Failed(OnlineLookupFailure(OnlineFailureKind.HTTP_ERROR, code))
                    }
                } finally {
                    conn.disconnect()
                }
            }
        } catch (e: IOException) {
            return HttpResult.Failed(OnlineLookupFailure(classify(e)))
        } catch (_: Exception) {
            return HttpResult.Failed(OnlineLookupFailure(OnlineFailureKind.HTTP_ERROR))
        }
        return HttpResult.Failed(OnlineLookupFailure(OnlineFailureKind.HTTP_ERROR))
    }

    companion object {
        private const val MAX_REDIRECTS = 5
        private const val MAX_JSON_BYTES = 512 * 1024 // 512 KB
        private const val MAX_ARTWORK_BYTES = 4 * 1024 * 1024 // 4 MB

        /** Two retries after the first try, for a busy server only. */
        private const val MAX_RETRIES = 2
        private val RETRY_PAUSES_MS = longArrayOf(2_500L, 7_000L)
        private const val MAX_RETRY_PAUSE_MS = 30_000L

        internal fun classify(e: IOException): OnlineFailureKind = when (e) {
            is SocketTimeoutException -> OnlineFailureKind.TIMEOUT
            is UnknownHostException, is ConnectException, is NoRouteToHostException ->
                OnlineFailureKind.NO_CONNECTION
            else -> OnlineFailureKind.HTTP_ERROR
        }

        /** `Retry-After` in its seconds form; an HTTP-date falls back to our own pause. */
        internal fun parseRetryAfterMs(raw: String?): Long? =
            raw?.trim()?.toLongOrNull()?.takeIf { it >= 0L }?.times(1_000L)
    }
}

/**
 * Persisted toggle for online MusicBrainz metadata lookup.
 * Stored inside `shyntax_library` so it is included in ZIP backup/restore automatically.
 * Default is ON (approved by user); turning it OFF guarantees zero network requests.
 */
object OnlineMetadataSettings {
    const val PREFS_NAME = "shyntax_library"
    const val KEY_ENABLED = "online_metadata_enabled"
    const val DEFAULT_ENABLED = true

    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLED, DEFAULT_ENABLED)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ENABLED, enabled)
            .apply()
    }
}

/**
 * App-private disk cache for Cover Art Archive downloads (`cacheDir/album_art_online`).
 * Never writes into the user's music folder and never modifies audio files.
 */
object OnlineArtworkCache {
    private const val DIR_NAME = "album_art_online"
    private const val MAX_CACHE_BYTES = 64L * 1024L * 1024L

    fun artworkFile(context: Context, releaseMbid: String): File? {
        if (!MusicBrainzMatcher.isValidMbid(releaseMbid)) return null
        val appContext = context.applicationContext ?: context
        val dir = File(appContext.cacheDir, DIR_NAME)
        return File(dir, "${releaseMbid.trim().lowercase()}.jpg")
    }

    fun save(context: Context, releaseMbid: String, imageBytes: ByteArray): File? {
        if (imageBytes.isEmpty()) return null
        val target = artworkFile(context, releaseMbid) ?: return null
        return runCatching {
            target.parentFile?.mkdirs()
            val temp = File(target.parentFile, "${target.name}.tmp")
            temp.writeBytes(imageBytes)
            if (!temp.renameTo(target)) {
                temp.copyTo(target, overwrite = true)
                temp.delete()
            }
            trimIfNeeded(target.parentFile)
            target
        }.getOrNull()
    }

    fun readBytes(context: Context, releaseMbid: String): ByteArray? {
        val file = artworkFile(context, releaseMbid) ?: return null
        if (!file.isFile) return null
        return runCatching { file.readBytes() }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    private fun trimIfNeeded(dir: File?) {
        val files = dir?.listFiles()?.filter { it.isFile } ?: return
        var total = files.sumOf { it.length() }
        if (total <= MAX_CACHE_BYTES) return
        for (file in files.sortedBy { it.lastModified() }) {
            if (total <= MAX_CACHE_BYTES) break
            val len = file.length()
            if (file.delete()) total -= len
        }
    }
}

/** Which online step failed, so the message can name the right server. */
enum class OnlineLookupStage(val label: String) {
    SEARCH("MusicBrainz"),
    COVER("Cover Art Archive")
}

data class EnrichmentOutcome(
    val updatedTrack: CachedTrack,
    val artworkBytes: ByteArray? = null,
    val networkQueried: Boolean = false,
    /**
     * Nothing in [updatedTrack] is worth persisting — the lookup never got an
     * answer, so the track stays exactly as eligible as it was before.
     */
    val networkError: Boolean = false,
    val failure: OnlineLookupFailure? = null,
    val failureStage: OnlineLookupStage? = null
) {
    /**
     * What the user reads in the metadata dialog. Server busy, no internet,
     * timeout, no strong match, and match-without-cover are five different
     * sentences, because they call for five different reactions.
     */
    fun statusMessage(): String {
        val failed = failure
        if (failed != null) {
            val stage = failureStage ?: OnlineLookupStage.SEARCH
            return if (stage == OnlineLookupStage.COVER &&
                updatedTrack.onlineLookupStatus == OnlineLookupStatus.FOUND
            ) {
                // The match itself is saved; only the picture is still owed, and
                // the background pass will ask for it again on its own.
                "Kecocokan kuat ditemukan di MusicBrainz, tapi sampulnya belum bisa " +
                    "diunduh. " + failed.message(stage.label)
            } else {
                failed.message(stage.label)
            }
        }
        return when (updatedTrack.onlineLookupStatus) {
            OnlineLookupStatus.FOUND -> if (artworkBytes != null) {
                "Kecocokan kuat ditemukan di MusicBrainz dan sampulnya sudah diunduh " +
                    "(edit manual & tag asli tetap dipertahankan)."
            } else {
                "Kecocokan kuat ditemukan di MusicBrainz " +
                    "(edit manual & tag asli tetap dipertahankan)."
            }
            OnlineLookupStatus.FOUND_NO_COVER ->
                "Kecocokan kuat ditemukan di MusicBrainz, tapi Cover Art Archive memang " +
                    "tidak punya sampul untuk rilis itu."
            OnlineLookupStatus.NOT_FOUND ->
                "Tidak ditemukan kecocokan kuat (judul + durasi ±5 detik) di MusicBrainz."
            OnlineLookupStatus.NONE ->
                "Pencarian MusicBrainz belum menghasilkan jawaban. Coba lagi sebentar lagi."
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is EnrichmentOutcome) return false
        return updatedTrack == other.updatedTrack &&
            artworkBytes.contentEquals(other.artworkBytes) &&
            networkQueried == other.networkQueried &&
            networkError == other.networkError &&
            failure == other.failure &&
            failureStage == other.failureStage
    }

    override fun hashCode(): Int {
        var result = updatedTrack.hashCode()
        result = 31 * result + (artworkBytes?.contentHashCode() ?: 0)
        result = 31 * result + networkQueried.hashCode()
        result = 31 * result + networkError.hashCode()
        result = 31 * result + (failure?.hashCode() ?: 0)
        result = 31 * result + (failureStage?.hashCode() ?: 0)
        return result
    }
}

/**
 * Pure JVM coordinator that decides whether a track needs online enrichment, enforces the
 * master toggle (OFF = zero calls), queries [OnlineMetadataClient] with ONLY clean title +
 * duration, and merges results using strict [MetadataPrecedence].
 *
 * A missing cover is a reason to look on its own, even when title, artist, and album
 * all came from the file's own tags — a fully tagged WAV without artwork is exactly
 * the case that used to stay coverless. The lookup only ever fills gaps:
 * [MetadataPrecedence.applyOnlineResult] refuses to overwrite manual edits and
 * embedded tags, so complete tags come back untouched apart from the picture.
 */
class OnlineMetadataEnricher(
    private val client: OnlineMetadataClient
) {
    fun needsEnrichment(track: CachedTrack, force: Boolean = false): Boolean {
        if (track.durationMs <= 0L) return false
        val cleanTitle = cleanQueryTitle(track) ?: return false
        if (cleanTitle.length < 2) return false
        if (force) return true

        val artworkMissing = track.artworkSource == MetadataSource.NONE
        return when (track.onlineLookupStatus) {
            // Definitive answers: only a manual "Cari ulang" asks again.
            OnlineLookupStatus.NOT_FOUND, OnlineLookupStatus.FOUND_NO_COVER -> false
            // The match is known but the picture never arrived — the archive was
            // busy, the connection dropped, or an older version swallowed the
            // failure. The cover is still owed, so the track stays eligible.
            OnlineLookupStatus.FOUND -> artworkMissing
            OnlineLookupStatus.NONE -> {
                val artistMissingOrGuessed = MetadataPrecedence.isPlaceholderArtist(track.artist) ||
                    track.artistSource.rank < MetadataSource.EMBEDDED_TAG.rank
                val albumMissingOrGuessed = MetadataPrecedence.isPlaceholderAlbum(track.album) ||
                    track.albumSource.rank < MetadataSource.EMBEDDED_TAG.rank
                artistMissingOrGuessed || albumMissingOrGuessed || artworkMissing
            }
        }
    }

    fun cleanQueryTitle(track: CachedTrack): String? {
        val candidate = if (track.titleSource.rank >= MetadataSource.EMBEDDED_TAG.rank) {
            track.title.trim()
        } else {
            LocalMetadataGuesser.cleanTitle(track.title) ?: track.title.trim()
        }
        return candidate.takeIf { it.length >= 2 && !MetadataPrecedence.isPlaceholderTitle(it) }
    }

    /**
     * Enriches a single [track] if [onlineEnabled] is true and the track is eligible.
     *
     * Guaranteed invariant: when [onlineEnabled] is `false`, [client] is NEVER invoked
     * (zero network requests).
     *
     * Failure invariant: a busy server, a missing connection, or a timeout is never
     * persisted as "not found" or "no cover". The returned track keeps whatever
     * definitive knowledge it already had (including a fresh match whose cover
     * failed to download) and stays eligible for the next attempt.
     */
    fun enrich(
        track: CachedTrack,
        onlineEnabled: Boolean,
        force: Boolean = false
    ): EnrichmentOutcome? {
        if (!onlineEnabled) return null
        if (!needsEnrichment(track, force = force)) return null

        // Match already known, only the cover is missing: ask the archive
        // directly instead of spending a MusicBrainz search on a settled question.
        if (!force &&
            track.onlineLookupStatus == OnlineLookupStatus.FOUND &&
            track.artworkSource == MetadataSource.NONE &&
            MusicBrainzMatcher.isValidMbid(track.onlineReleaseMbid)
        ) {
            return coverOutcome(track, track.onlineReleaseMbid.trim())
        }

        val queryTitle = cleanQueryTitle(track) ?: return null
        return when (val searchResult = client.searchRecording(cleanTitle = queryTitle, durationMs = track.durationMs)) {
            is RecordingSearchResult.Matched -> {
                val match = searchResult.match
                val wantsArt = track.artworkSource.rank < MetadataSource.EMBEDDED_TAG.rank
                val releaseMbid = match.releaseMbid?.trim()
                if (!wantsArt) {
                    EnrichmentOutcome(
                        updatedTrack = MetadataPrecedence.applyOnlineResult(track, match, hasOnlineArtwork = false),
                        networkQueried = true
                    )
                } else if (!MusicBrainzMatcher.isValidMbid(releaseMbid)) {
                    // No release to ask the archive about: that is a definitive
                    // "no cover from this match", not a failure to retry forever.
                    EnrichmentOutcome(
                        updatedTrack = MetadataPrecedence.applyOnlineResult(track, match, hasOnlineArtwork = false)
                            .copy(onlineLookupStatus = OnlineLookupStatus.FOUND_NO_COVER),
                        networkQueried = true
                    )
                } else {
                    // Save the match first, then let the cover step decide between
                    // picture, definitive 404, and a failure that keeps the match.
                    val merged = MetadataPrecedence.applyOnlineResult(track, match, hasOnlineArtwork = false)
                    coverOutcome(merged, releaseMbid!!)
                }
            }
            RecordingSearchResult.NotFound -> EnrichmentOutcome(
                updatedTrack = MetadataPrecedence.applyOnlineResult(
                    track = track,
                    match = null,
                    hasOnlineArtwork = false
                ),
                networkQueried = true
            )
            is RecordingSearchResult.Failed -> EnrichmentOutcome(
                updatedTrack = track,
                networkQueried = true,
                networkError = true,
                failure = searchResult.failure,
                failureStage = OnlineLookupStage.SEARCH
            )
            RecordingSearchResult.NetworkError -> EnrichmentOutcome(
                updatedTrack = track,
                networkQueried = true,
                networkError = true,
                failure = OnlineLookupFailure(OnlineFailureKind.HTTP_ERROR),
                failureStage = OnlineLookupStage.SEARCH
            )
        }
    }

    /**
     * Fetches the cover for a track whose match is already settled. A transport
     * failure keeps the match and leaves the track eligible ([EnrichmentOutcome.networkError]
     * stays false when [track] carries a match worth saving, and the caller must not
     * mark the URI as done for the session); only the archive's own 404 is final.
     */
    private fun coverOutcome(track: CachedTrack, releaseMbid: String): EnrichmentOutcome =
        when (val art = client.fetchCoverArtResult(releaseMbid)) {
            is CoverArtResult.Found -> EnrichmentOutcome(
                updatedTrack = track.copy(
                    artworkSource = if (MetadataSource.ONLINE_MUSICBRAINZ.rank >= track.artworkSource.rank) {
                        MetadataSource.ONLINE_MUSICBRAINZ
                    } else {
                        track.artworkSource
                    },
                    onlineLookupStatus = OnlineLookupStatus.FOUND,
                    onlineReleaseMbid = releaseMbid
                ),
                artworkBytes = art.bytes,
                networkQueried = true
            )
            CoverArtResult.NotFound -> EnrichmentOutcome(
                updatedTrack = track.copy(
                    onlineLookupStatus = OnlineLookupStatus.FOUND_NO_COVER,
                    onlineReleaseMbid = releaseMbid
                ),
                networkQueried = true
            )
            is CoverArtResult.Failed -> EnrichmentOutcome(
                updatedTrack = track.copy(
                    onlineLookupStatus = OnlineLookupStatus.FOUND,
                    onlineReleaseMbid = releaseMbid
                ),
                networkQueried = true,
                failure = art.failure,
                failureStage = OnlineLookupStage.COVER
            )
        }

    companion object {
        const val MAX_BACKGROUND_BATCH = 32
    }
}
