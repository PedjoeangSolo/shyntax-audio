package com.shyntax.audio

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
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

sealed class RecordingSearchResult {
    data class Matched(val match: MusicBrainzMatch) : RecordingSearchResult()
    data object NotFound : RecordingSearchResult()
    data object NetworkError : RecordingSearchResult()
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
 * - Honest User-Agent containing app name, version, and repository URL
 * - Enforces 1 request/second rate limit via [RequestRateLimiter]
 * - Short timeouts, bounded response sizes, HTTPS-only redirects, zero greedy retries
 */
class MusicBrainzHttpClient(
    versionName: String = BuildConfig.VERSION_NAME,
    private val rateLimiter: RequestRateLimiter = RequestRateLimiter(minIntervalMs = 1_050L),
    private val connectTimeoutMs: Int = 5_000,
    private val readTimeoutMs: Int = 5_000,
    private val artReadTimeoutMs: Int = 8_000
) : OnlineMetadataClient {

    private val userAgent: String = MusicBrainzMatcher.buildUserAgent(versionName)

    override fun searchRecording(cleanTitle: String, durationMs: Long): RecordingSearchResult {
        val urlText = MusicBrainzMatcher.buildRecordingSearchUrl(cleanTitle, durationMs)
            ?: return RecordingSearchResult.NotFound
        return try {
            rateLimiter.acquire()
            val response = httpGetBounded(
                urlText = urlText,
                acceptHeader = "application/json",
                readTimeout = readTimeoutMs,
                maxBytes = MAX_JSON_BYTES
            )
            when (response) {
                is HttpResult.Ok -> {
                    val match = MusicBrainzMatcher.findBestMatch(
                        queryTitle = cleanTitle,
                        queryDurationMs = durationMs,
                        responseJson = response.bytes.toString(Charsets.UTF_8)
                    )
                    if (match != null) RecordingSearchResult.Matched(match) else RecordingSearchResult.NotFound
                }
                HttpResult.NotFound -> RecordingSearchResult.NotFound
                HttpResult.Failed -> RecordingSearchResult.NetworkError
            }
        } catch (_: Exception) {
            RecordingSearchResult.NetworkError
        }
    }

    override fun fetchCoverArt(releaseMbid: String): ByteArray? {
        if (!MusicBrainzMatcher.isValidMbid(releaseMbid)) return null
        val urlText = "https://coverartarchive.org/release/${releaseMbid.trim()}/front-500"
        return runCatching {
            rateLimiter.acquire()
            when (val res = httpGetBounded(
                urlText = urlText,
                acceptHeader = "image/*",
                readTimeout = artReadTimeoutMs,
                maxBytes = MAX_ARTWORK_BYTES
            )) {
                is HttpResult.Ok -> res.bytes
                else -> null
            }
        }.getOrNull()
    }

    private sealed class HttpResult {
        class Ok(val bytes: ByteArray) : HttpResult()
        data object NotFound : HttpResult()
        data object Failed : HttpResult()
    }

    private fun httpGetBounded(
        urlText: String,
        acceptHeader: String,
        readTimeout: Int,
        maxBytes: Int
    ): HttpResult {
        var currentUrl = urlText
        repeat(MAX_REDIRECTS + 1) {
            val parsed = URL(currentUrl)
            if (!parsed.protocol.equals("https", ignoreCase = true)) return HttpResult.Failed
            val conn = (parsed.openConnection() as? HttpURLConnection) ?: return HttpResult.Failed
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
                    if (location.isNullOrBlank()) return HttpResult.Failed
                    val resolved = URL(parsed, location)
                    if (!resolved.protocol.equals("https", ignoreCase = true)) return HttpResult.Failed
                    currentUrl = resolved.toString()
                    return@repeat
                }
                if (code == HttpURLConnection.HTTP_NOT_FOUND) return HttpResult.NotFound
                if (code != HttpURLConnection.HTTP_OK) return HttpResult.Failed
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
                return if (bytes != null) HttpResult.Ok(bytes) else HttpResult.Failed
            } finally {
                conn.disconnect()
            }
        }
        return HttpResult.Failed
    }

    companion object {
        private const val MAX_REDIRECTS = 3
        private const val MAX_JSON_BYTES = 512 * 1024 // 512 KB
        private const val MAX_ARTWORK_BYTES = 4 * 1024 * 1024 // 4 MB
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

data class EnrichmentOutcome(
    val updatedTrack: CachedTrack,
    val artworkBytes: ByteArray? = null,
    val networkQueried: Boolean = false,
    val networkError: Boolean = false
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is EnrichmentOutcome) return false
        return updatedTrack == other.updatedTrack &&
            artworkBytes.contentEquals(other.artworkBytes) &&
            networkQueried == other.networkQueried &&
            networkError == other.networkError
    }

    override fun hashCode(): Int {
        var result = updatedTrack.hashCode()
        result = 31 * result + (artworkBytes?.contentHashCode() ?: 0)
        result = 31 * result + networkQueried.hashCode()
        result = 31 * result + networkError.hashCode()
        return result
    }
}

/**
 * Pure JVM coordinator that decides whether a track needs online enrichment, enforces the
 * master toggle (OFF = zero calls), queries [OnlineMetadataClient] with ONLY clean title +
 * duration, and merges results using strict [MetadataPrecedence].
 */
class OnlineMetadataEnricher(
    private val client: OnlineMetadataClient
) {
    fun needsEnrichment(track: CachedTrack, force: Boolean = false): Boolean {
        if (track.durationMs <= 0L) return false
        val cleanTitle = cleanQueryTitle(track) ?: return false
        if (cleanTitle.length < 2) return false

        if (!force && track.onlineLookupStatus != OnlineLookupStatus.NONE) {
            return false
        }

        val artistMissingOrGuessed = MetadataPrecedence.isPlaceholderArtist(track.artist) ||
            track.artistSource.rank < MetadataSource.EMBEDDED_TAG.rank
        val albumMissingOrGuessed = MetadataPrecedence.isPlaceholderAlbum(track.album) ||
            track.albumSource.rank < MetadataSource.EMBEDDED_TAG.rank
        val artworkMissing = track.artworkSource == MetadataSource.NONE

        return force || artistMissingOrGuessed || albumMissingOrGuessed || artworkMissing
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
     */
    fun enrich(
        track: CachedTrack,
        onlineEnabled: Boolean,
        force: Boolean = false
    ): EnrichmentOutcome? {
        if (!onlineEnabled) return null
        if (!needsEnrichment(track, force = force)) return null

        val queryTitle = cleanQueryTitle(track) ?: return null
        return when (val searchResult = client.searchRecording(cleanTitle = queryTitle, durationMs = track.durationMs)) {
            is RecordingSearchResult.Matched -> {
                val match = searchResult.match
                val shouldFetchArt = MusicBrainzMatcher.isValidMbid(match.releaseMbid) &&
                    track.artworkSource.rank < MetadataSource.EMBEDDED_TAG.rank
                val artBytes = if (shouldFetchArt) {
                    client.fetchCoverArt(match.releaseMbid!!)
                } else {
                    null
                }
                val merged = MetadataPrecedence.applyOnlineResult(
                    track = track,
                    match = match,
                    hasOnlineArtwork = artBytes != null && artBytes.isNotEmpty()
                )
                EnrichmentOutcome(
                    updatedTrack = merged,
                    artworkBytes = artBytes,
                    networkQueried = true
                )
            }
            RecordingSearchResult.NotFound -> {
                val merged = MetadataPrecedence.applyOnlineResult(
                    track = track,
                    match = null,
                    hasOnlineArtwork = false
                )
                EnrichmentOutcome(
                    updatedTrack = merged,
                    artworkBytes = null,
                    networkQueried = true
                )
            }
            RecordingSearchResult.NetworkError -> {
                // Fail silently without poisoning the persisted cache as NOT_FOUND.
                EnrichmentOutcome(
                    updatedTrack = track,
                    artworkBytes = null,
                    networkQueried = true,
                    networkError = true
                )
            }
        }
    }

    companion object {
        const val MAX_BACKGROUND_BATCH = 32
    }
}
