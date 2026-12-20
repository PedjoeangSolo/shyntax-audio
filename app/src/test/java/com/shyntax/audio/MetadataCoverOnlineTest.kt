package com.shyntax.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException

/**
 * Regression tests for the cover bug seen on the owner's phone (2026-12-21):
 * "A Little Piece of Heaven" had complete RIFF tags, no cover, and "Belum dicari",
 * and a manual retry blamed the internet connection while MusicBrainz itself was
 * answering 503 "server busy" to most requests.
 *
 * Every server behaviour here is scripted — 503 with Retry-After, the Cover Art
 * Archive redirect chain, timeouts, a dead network. No test touches the real
 * network, so CI stays deterministic and MusicBrainz stays unpestered.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MetadataCoverOnlineTest {

    private val releaseMbid = "ef3fdd7b-b023-4248-9d6c-ccf9ccd9aeb3"
    private val coverBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 1, 2, 3)

    /** The exact track from the phone: WAV, every tag from the file, no picture. */
    private fun fullyTaggedWav() = CachedTrack(
        uri = "content://example/09-a-little-piece-of-heaven.wav",
        title = "A Little Piece of Heaven",
        artist = "Avenged Sevenfold",
        album = "Avenged Sevenfold",
        durationMs = 480_000L,
        titleSource = MetadataSource.EMBEDDED_TAG,
        artistSource = MetadataSource.EMBEDDED_TAG,
        albumSource = MetadataSource.EMBEDDED_TAG,
        artworkSource = MetadataSource.NONE,
        onlineLookupStatus = OnlineLookupStatus.NONE
    )

    private fun match(
        title: String = "A Little Piece Of Heaven",
        artist: String = "Avenged Sevenfold (online)",
        album: String? = "Avenged Sevenfold (Deluxe)",
        mbid: String? = releaseMbid
    ) = MusicBrainzMatch(
        recordingMbid = "rec-1",
        title = title,
        artist = artist,
        album = album,
        year = "2007",
        releaseMbid = mbid,
        durationMs = 480_693L,
        score = 100
    )

    private class ScriptedClient(
        val searches: ArrayDeque<RecordingSearchResult> = ArrayDeque(),
        val covers: ArrayDeque<CoverArtResult> = ArrayDeque()
    ) : OnlineMetadataClient {
        val searchQueries = mutableListOf<Pair<String, Long>>()
        val artworkRequests = mutableListOf<String>()

        override fun searchRecording(cleanTitle: String, durationMs: Long): RecordingSearchResult {
            searchQueries.add(cleanTitle to durationMs)
            return searches.removeFirstOrNull() ?: RecordingSearchResult.NotFound
        }

        override fun fetchCoverArt(releaseMbid: String): ByteArray? =
            (fetchCoverArtResult(releaseMbid) as? CoverArtResult.Found)?.bytes

        override fun fetchCoverArtResult(releaseMbid: String): CoverArtResult {
            artworkRequests.add(releaseMbid)
            return covers.removeFirstOrNull() ?: CoverArtResult.NotFound
        }
    }

    // =========================================================================
    // A missing cover is reason enough, and nothing else gets touched
    // =========================================================================

    @Test
    fun fullyTaggedTrackWithoutCoverIsSearchedAndItsTagsSurvive() {
        val client = ScriptedClient(
            searches = ArrayDeque(listOf(RecordingSearchResult.Matched(match()))),
            covers = ArrayDeque(listOf(CoverArtResult.Found(coverBytes)))
        )
        val enricher = OnlineMetadataEnricher(client)
        val track = fullyTaggedWav()

        assertTrue("Sampul kosong saja sudah cukup alasan", enricher.needsEnrichment(track))
        val outcome = enricher.enrich(track, onlineEnabled = true)

        assertNotNull(outcome)
        assertEquals(listOf("A Little Piece of Heaven" to 480_000L), client.searchQueries)
        assertEquals(listOf(releaseMbid), client.artworkRequests)
        assertArrayEquals(coverBytes, outcome!!.artworkBytes)

        // The online match disagreed with every field; the file's tags still win.
        val updated = outcome.updatedTrack
        assertEquals("A Little Piece of Heaven", updated.title)
        assertEquals("Avenged Sevenfold", updated.artist)
        assertEquals("Avenged Sevenfold", updated.album)
        assertEquals(MetadataSource.EMBEDDED_TAG, updated.titleSource)
        assertEquals(MetadataSource.EMBEDDED_TAG, updated.artistSource)
        assertEquals(MetadataSource.EMBEDDED_TAG, updated.albumSource)
        assertEquals(MetadataSource.ONLINE_MUSICBRAINZ, updated.artworkSource)
        assertEquals(OnlineLookupStatus.FOUND, updated.onlineLookupStatus)
        assertFalse("Sudah ada sampul, jangan dicari lagi", enricher.needsEnrichment(updated))
    }

    @Test
    fun manualEditsAreNotOverwrittenByACoverLookup() {
        val client = ScriptedClient(
            searches = ArrayDeque(listOf(RecordingSearchResult.Matched(match()))),
            covers = ArrayDeque(listOf(CoverArtResult.Found(coverBytes)))
        )
        val enricher = OnlineMetadataEnricher(client)
        val track = fullyTaggedWav().copy(
            title = "Judul Pilihan Sendiri",
            artist = "Artis Pilihan Sendiri",
            album = "Album Pilihan Sendiri",
            titleSource = MetadataSource.MANUAL,
            artistSource = MetadataSource.MANUAL,
            albumSource = MetadataSource.MANUAL
        )

        val updated = enricher.enrich(track, onlineEnabled = true)!!.updatedTrack
        assertEquals("Judul Pilihan Sendiri", updated.title)
        assertEquals("Artis Pilihan Sendiri", updated.artist)
        assertEquals("Album Pilihan Sendiri", updated.album)
        assertEquals(MetadataSource.MANUAL, updated.titleSource)
        assertEquals(MetadataSource.MANUAL, updated.artistSource)
        assertEquals(MetadataSource.MANUAL, updated.albumSource)
        assertEquals(MetadataSource.ONLINE_MUSICBRAINZ, updated.artworkSource)
    }

    @Test
    fun embeddedCoverMeansNoLookupAtAll() {
        val client = ScriptedClient()
        val enricher = OnlineMetadataEnricher(client)
        val track = fullyTaggedWav().copy(artworkSource = MetadataSource.EMBEDDED_TAG)

        assertFalse(enricher.needsEnrichment(track))
        assertNull(enricher.enrich(track, onlineEnabled = true))
        assertEquals(0, client.searchQueries.size)
        assertEquals(0, client.artworkRequests.size)
    }

    @Test
    fun toggleOffMeansZeroCallsEvenWhenTheCoverIsMissing() {
        val client = ScriptedClient(
            searches = ArrayDeque(listOf(RecordingSearchResult.Matched(match()))),
            covers = ArrayDeque(listOf(CoverArtResult.Found(coverBytes)))
        )
        val enricher = OnlineMetadataEnricher(client)
        val owedCover = fullyTaggedWav().copy(
            onlineLookupStatus = OnlineLookupStatus.FOUND,
            onlineReleaseMbid = releaseMbid
        )

        assertNull(enricher.enrich(fullyTaggedWav(), onlineEnabled = false))
        assertNull(enricher.enrich(fullyTaggedWav(), onlineEnabled = false, force = true))
        assertNull(enricher.enrich(owedCover, onlineEnabled = false))
        assertEquals("Sakelar mati = nol permintaan", 0, client.searchQueries.size)
        assertEquals(0, client.artworkRequests.size)
    }

    // =========================================================================
    // Failures are not answers
    // =========================================================================

    @Test
    fun busyServerSaysBusyAndDoesNotPoisonTheCache() {
        val client = ScriptedClient(
            searches = ArrayDeque(
                listOf(
                    RecordingSearchResult.Failed(OnlineLookupFailure(OnlineFailureKind.SERVER_BUSY, 503)),
                    RecordingSearchResult.Matched(match())
                )
            ),
            covers = ArrayDeque(listOf(CoverArtResult.Found(coverBytes)))
        )
        val enricher = OnlineMetadataEnricher(client)
        val track = fullyTaggedWav()

        val failed = enricher.enrich(track, onlineEnabled = true)!!
        assertTrue(failed.networkError)
        assertEquals(OnlineFailureKind.SERVER_BUSY, failed.failure?.kind)
        assertEquals("503 bukan 'tidak ditemukan'", OnlineLookupStatus.NONE, failed.updatedTrack.onlineLookupStatus)
        assertEquals(track, failed.updatedTrack)
        assertTrue("Harus tetap layak dicoba lagi", enricher.needsEnrichment(failed.updatedTrack))

        val message = failed.statusMessage()
        assertTrue(message, message.contains("sedang sibuk"))
        assertFalse("Jangan salahkan internet pengguna", message.contains("Periksa data seluler"))

        // The next trigger really does ask again, and this time the cover lands.
        val retried = enricher.enrich(failed.updatedTrack, onlineEnabled = true)!!
        assertEquals(2, client.searchQueries.size)
        assertArrayEquals(coverBytes, retried.artworkBytes)
        assertEquals(OnlineLookupStatus.FOUND, retried.updatedTrack.onlineLookupStatus)
    }

    @Test
    fun noInternetAndNotFoundReadDifferently() {
        val offline = OnlineMetadataEnricher(
            ScriptedClient(
                searches = ArrayDeque(
                    listOf(RecordingSearchResult.Failed(OnlineLookupFailure(OnlineFailureKind.NO_CONNECTION)))
                )
            )
        ).enrich(fullyTaggedWav(), onlineEnabled = true)!!
        assertTrue(offline.statusMessage().contains("Tidak ada koneksi internet"))
        assertEquals(OnlineLookupStatus.NONE, offline.updatedTrack.onlineLookupStatus)

        val notFound = OnlineMetadataEnricher(
            ScriptedClient(searches = ArrayDeque(listOf(RecordingSearchResult.NotFound)))
        ).enrich(fullyTaggedWav(), onlineEnabled = true)!!
        assertTrue(notFound.statusMessage().contains("Tidak ditemukan kecocokan kuat"))
        assertEquals(OnlineLookupStatus.NOT_FOUND, notFound.updatedTrack.onlineLookupStatus)
        assertNull(notFound.failure)
    }

    @Test
    fun knownMatchWithMissingCoverAsksTheArchiveOnlyAndSurvivesAFailure() {
        // What the old code left behind whenever the cover download failed:
        // FOUND, a valid release MBID, no picture, and no way back in.
        val stranded = fullyTaggedWav().copy(
            onlineLookupStatus = OnlineLookupStatus.FOUND,
            onlineReleaseMbid = releaseMbid
        )
        val client = ScriptedClient(
            covers = ArrayDeque(
                listOf(
                    CoverArtResult.Failed(OnlineLookupFailure(OnlineFailureKind.SERVER_BUSY, 503)),
                    CoverArtResult.Found(coverBytes)
                )
            )
        )
        val enricher = OnlineMetadataEnricher(client)

        assertTrue("Sampul yang masih terutang tetap layak", enricher.needsEnrichment(stranded))
        val failed = enricher.enrich(stranded, onlineEnabled = true)!!
        assertEquals("Pertanyaan yang sudah selesai jangan ditanya ulang", 0, client.searchQueries.size)
        assertEquals(OnlineLookupStage.COVER, failed.failureStage)
        assertEquals(OnlineLookupStatus.FOUND, failed.updatedTrack.onlineLookupStatus)
        assertEquals(MetadataSource.NONE, failed.updatedTrack.artworkSource)
        assertTrue(enricher.needsEnrichment(failed.updatedTrack))
        assertTrue(failed.statusMessage().contains("Cover Art Archive"))

        val retried = enricher.enrich(failed.updatedTrack, onlineEnabled = true)!!
        assertEquals(0, client.searchQueries.size)
        assertEquals(listOf(releaseMbid, releaseMbid), client.artworkRequests)
        assertArrayEquals(coverBytes, retried.artworkBytes)
        assertEquals(MetadataSource.ONLINE_MUSICBRAINZ, retried.updatedTrack.artworkSource)
    }

    @Test
    fun coverFailureDuringSearchKeepsTheMatchForLater() {
        val client = ScriptedClient(
            searches = ArrayDeque(listOf(RecordingSearchResult.Matched(match()))),
            covers = ArrayDeque(
                listOf(CoverArtResult.Failed(OnlineLookupFailure(OnlineFailureKind.TIMEOUT)))
            )
        )
        val enricher = OnlineMetadataEnricher(client)

        val outcome = enricher.enrich(fullyTaggedWav(), onlineEnabled = true)!!
        assertFalse("Kecocokannya layak disimpan", outcome.networkError)
        assertEquals(OnlineLookupStatus.FOUND, outcome.updatedTrack.onlineLookupStatus)
        assertEquals(releaseMbid, outcome.updatedTrack.onlineReleaseMbid)
        assertTrue(enricher.needsEnrichment(outcome.updatedTrack))
        assertTrue(outcome.statusMessage().contains("sampulnya belum bisa diunduh"))
    }

    @Test
    fun archiveSayingNoCoverIsFinalUntilTheUserAsksAgain() {
        val client = ScriptedClient(
            searches = ArrayDeque(
                listOf(
                    RecordingSearchResult.Matched(match()),
                    RecordingSearchResult.Matched(match())
                )
            ),
            covers = ArrayDeque(listOf(CoverArtResult.NotFound, CoverArtResult.Found(coverBytes)))
        )
        val enricher = OnlineMetadataEnricher(client)

        val outcome = enricher.enrich(fullyTaggedWav(), onlineEnabled = true)!!
        assertEquals(OnlineLookupStatus.FOUND_NO_COVER, outcome.updatedTrack.onlineLookupStatus)
        assertNull(outcome.failure)
        assertTrue(outcome.statusMessage().contains("tidak punya sampul"))
        assertFalse("404 arsip jangan ditanya tiap aplikasi dibuka", enricher.needsEnrichment(outcome.updatedTrack))

        // "Cari ulang" is still allowed to ask, cover included.
        val forced = enricher.enrich(outcome.updatedTrack, onlineEnabled = true, force = true)!!
        assertEquals(2, client.searchQueries.size)
        assertArrayEquals(coverBytes, forced.artworkBytes)
        assertEquals(OnlineLookupStatus.FOUND, forced.updatedTrack.onlineLookupStatus)
    }

    @Test
    fun foundNoCoverSurvivesTheLibraryCacheRoundTrip() {
        val track = fullyTaggedWav().copy(
            onlineLookupStatus = OnlineLookupStatus.FOUND_NO_COVER,
            onlineReleaseMbid = releaseMbid
        )
        val decoded = LibraryCache.decode(LibraryCache.encode(listOf(track)))
        assertEquals(LibraryCacheReadResult.Loaded(listOf(track)), decoded)
    }

    // =========================================================================
    // The HTTP client itself, against scripted connections
    // =========================================================================

    private class FakeConnection(
        url: URL,
        private val code: Int = 200,
        private val headers: Map<String, String> = emptyMap(),
        private val body: ByteArray = ByteArray(0),
        private val throwOnResponse: IOException? = null
    ) : HttpURLConnection(url) {
        override fun connect() = Unit
        override fun disconnect() = Unit
        override fun usingProxy() = false
        override fun getResponseCode(): Int = throwOnResponse?.let { throw it } ?: code
        override fun getHeaderField(name: String?): String? = name?.let { headers[it] }
        override fun getInputStream(): InputStream = ByteArrayInputStream(body)
    }

    private class ConnectionScript(
        private val steps: ArrayDeque<(URL) -> HttpURLConnection>
    ) {
        val opened = mutableListOf<FakeConnection>()
        val factory: (URL) -> HttpURLConnection = { url ->
            val step = steps.removeFirstOrNull()
                ?: error("Permintaan tak terduga ke $url")
            (step(url) as FakeConnection).also { opened.add(it) }
        }
    }

    private fun busy(retryAfter: String? = "1", code: Int = 503): (URL) -> HttpURLConnection = { url ->
        FakeConnection(
            url = url,
            code = code,
            headers = listOfNotNull(retryAfter?.let { "Retry-After" to it }).toMap(),
            body = """{"error":"The MusicBrainz web server is currently busy. Please try again later."}"""
                .toByteArray()
        )
    }

    private fun okJson(): (URL) -> HttpURLConnection = { url ->
        FakeConnection(url = url, code = 200, body = SEARCH_FIXTURE.toByteArray())
    }

    private fun client(
        script: ConnectionScript,
        pauses: MutableList<Long> = mutableListOf(),
        ratePauses: MutableList<Long> = mutableListOf()
    ) = MusicBrainzHttpClient(
        versionName = "2.0.0-beta.2",
        rateLimiter = RequestRateLimiter(
            minIntervalMs = 1_050L,
            clockMs = { 0L },
            sleeper = { ratePauses.add(it) }
        ),
        sleeper = { pauses.add(it) },
        connectionFactory = script.factory
    )

    @Test
    fun http503IsRetriedPolitelyThenReportedAsBusy() {
        val script = ConnectionScript(
            ArrayDeque(listOf(busy(retryAfter = "1"), busy(retryAfter = "12"), busy(retryAfter = "1")))
        )
        val pauses = mutableListOf<Long>()
        val ratePauses = mutableListOf<Long>()

        val result = client(script, pauses, ratePauses)
            .searchRecording("A Little Piece of Heaven", 480_000L)

        val failure = (result as RecordingSearchResult.Failed).failure
        assertEquals(OnlineFailureKind.SERVER_BUSY, failure.kind)
        assertEquals(503, failure.httpCode)
        assertEquals("Satu percobaan + dua ulangan", 3, script.opened.size)
        // Our own pause is the floor (Retry-After: 1 does not shorten it), and a
        // longer header always wins.
        assertEquals(listOf(2_500L, 12_000L), pauses)
        assertEquals("1 permintaan/detik tetap berlaku buat ulangan", listOf(1_050L, 1_050L), ratePauses)
    }

    @Test
    fun http429CountsAsBusyToo() {
        val script = ConnectionScript(ArrayDeque(listOf(busy(code = 429), okJson())))
        val result = client(script).searchRecording("A Little Piece of Heaven", 480_000L)
        assertTrue(result is RecordingSearchResult.Matched)
        assertEquals(2, script.opened.size)
    }

    @Test
    fun busyThenOkReturnsTheMatchWithMobileSizedTimeouts() {
        val script = ConnectionScript(ArrayDeque(listOf(busy(), busy(), okJson())))
        val result = client(script).searchRecording("A Little Piece of Heaven", 480_000L)

        val matched = (result as RecordingSearchResult.Matched).match
        assertEquals("Avenged Sevenfold", matched.artist)
        assertEquals(releaseMbid, matched.releaseMbid)

        val conn = script.opened.first()
        assertEquals(10_000, conn.connectTimeout)
        assertEquals(15_000, conn.readTimeout)
        assertTrue(conn.getRequestProperty("User-Agent").startsWith("SHYNTAX-AUDIO/2.0.0-beta.2"))
        assertTrue(conn.url.toString().startsWith("https://musicbrainz.org/ws/2/recording/?query="))
    }

    @Test
    fun coverArtRedirectChainToArchiveOrgIsFollowed() {
        // The chain verified live: coverartarchive.org 307 -> archive.org 302 -> host.
        val script = ConnectionScript(
            ArrayDeque(
                listOf(
                    { url: URL ->
                        FakeConnection(
                            url = url, code = 307,
                            headers = mapOf(
                                "Location" to
                                    "https://archive.org/download/mbid-$releaseMbid/mbid-$releaseMbid-30047395373_thumb500.jpg"
                            )
                        )
                    },
                    { url: URL ->
                        FakeConnection(
                            url = url, code = 302,
                            headers = mapOf(
                                "Location" to
                                    "https://dn710102.ca.archive.org/0/items/mbid-$releaseMbid/mbid-$releaseMbid-30047395373_thumb500.jpg"
                            )
                        )
                    },
                    { url: URL -> FakeConnection(url = url, code = 200, body = coverBytes) }
                )
            )
        )

        val result = client(script).fetchCoverArtResult(releaseMbid)
        assertArrayEquals(coverBytes, (result as CoverArtResult.Found).bytes)
        assertEquals(
            listOf("coverartarchive.org", "archive.org", "dn710102.ca.archive.org"),
            script.opened.map { it.url.host }
        )
        assertEquals(20_000, script.opened.first().readTimeout)
    }

    @Test
    fun cover404IsNotFoundAndPlainHttpRedirectIsRefused() {
        val missing = ConnectionScript(
            ArrayDeque(listOf({ url: URL -> FakeConnection(url = url, code = 404) }))
        )
        assertEquals(CoverArtResult.NotFound, client(missing).fetchCoverArtResult(releaseMbid))

        val downgrade = ConnectionScript(
            ArrayDeque(
                listOf(
                    { url: URL ->
                        FakeConnection(
                            url = url, code = 302,
                            headers = mapOf("Location" to "http://archive.org/cover.jpg")
                        )
                    }
                )
            )
        )
        val refused = client(downgrade).fetchCoverArtResult(releaseMbid)
        assertTrue(refused is CoverArtResult.Failed)
        assertEquals(1, downgrade.opened.size)
    }

    @Test
    fun deadNetworkIsReportedOnceAndTimeoutGetsOneRetry() {
        var dnsAttempts = 0
        val offline = MusicBrainzHttpClient(
            versionName = "2.0.0-beta.2",
            rateLimiter = RequestRateLimiter(minIntervalMs = 0L),
            sleeper = { error("Jaringan mati tidak perlu diulang") },
            connectionFactory = { dnsAttempts++; throw UnknownHostException("musicbrainz.org") }
        )
        val offlineResult = offline.searchRecording("A Little Piece of Heaven", 480_000L)
        assertEquals(
            OnlineFailureKind.NO_CONNECTION,
            (offlineResult as RecordingSearchResult.Failed).failure.kind
        )
        assertEquals(1, dnsAttempts)

        val slow = ConnectionScript(
            ArrayDeque(
                listOf(
                    { url: URL -> FakeConnection(url = url, throwOnResponse = SocketTimeoutException("Read timed out")) },
                    { url: URL -> FakeConnection(url = url, throwOnResponse = SocketTimeoutException("Read timed out")) }
                )
            )
        )
        val pauses = mutableListOf<Long>()
        val slowResult = client(slow, pauses).searchRecording("A Little Piece of Heaven", 480_000L)
        assertEquals(
            OnlineFailureKind.TIMEOUT,
            (slowResult as RecordingSearchResult.Failed).failure.kind
        )
        assertEquals(2, slow.opened.size)
        assertEquals(listOf(2_500L), pauses)
    }

    private companion object {
        /** Trimmed from the real answer for this query; only the fields the matcher reads. */
        val SEARCH_FIXTURE = """
            {"created":"2026-12-20T22:33:47.000Z","count":3,"offset":0,"recordings":[
              {"id":"11111111-2222-3333-4444-555555555555","score":100,
               "title":"A Little Piece Of Heaven","length":481000,
               "artist-credit":[{"name":"Avenged Sevenfold"}],
               "releases":[{"id":"4726f092-b713-4932-a167-da1a9faa94cf","title":"Scream",
                 "status":"Official","date":"2007","release-group":{"primary-type":"Single"}}]},
              {"id":"66666666-7777-8888-9999-000000000000","score":100,
               "title":"A Little Piece of Heaven","length":480693,
               "artist-credit":[{"name":"Avenged Sevenfold"}],
               "releases":[{"id":"ef3fdd7b-b023-4248-9d6c-ccf9ccd9aeb3","title":"Avenged Sevenfold",
                 "status":"Official","date":"2007-11-07","release-group":{"primary-type":"Album"}}]}
            ]}
        """.trimIndent()
    }
}
