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
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets

/**
 * Pure JVM fixture-based tests for the four-layer metadata system (zero real network calls):
 * 1. Local filename & folder parser (including "09. A Little Piece of Heaven.wav" and nasty cases)
 * 2. Safe bounded RIFF/WAVE LIST INFO + embedded ID3v2 reader (synthetic byte fixtures + corrupt files + 80 MB skip)
 * 3. MusicBrainz JSON matcher (duration tolerance ±5 s, score & title checks, release preference, rate limiter)
 * 4. Strict metadata precedence (MANUAL > EMBEDDED_TAG > ONLINE_MUSICBRAINZ > LOCAL_GUESS)
 * 5. Master online toggle (OFF = strictly zero calls on fake client) + caching FOUND / NOT_FOUND / NetworkError
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MetadataLayersTest {

    // =========================================================================
    // 1. Local filename & folder parser (Lapisan 2)
    // =========================================================================

    @Test
    fun localGuesserParsesTrackPrefixPatternsAndRealWorldWavCase() {
        val dotCase = LocalMetadataGuesser.guess("09. A Little Piece of Heaven.wav", "Music")
        assertEquals("A Little Piece of Heaven", dotCase.title)
        assertEquals("09", dotCase.trackNumber)
        assertNull(dotCase.artist)
        assertNull(dotCase.album)
        assertEquals(MetadataSource.LOCAL_GUESS, dotCase.source)

        val dashCase = LocalMetadataGuesser.guess("09 - A Little Piece of Heaven.wav")
        assertEquals("A Little Piece of Heaven", dashCase.title)
        assertEquals("09", dashCase.trackNumber)
        assertNull(dashCase.artist)

        val underscoreCase = LocalMetadataGuesser.guess("09_A_Little_Piece_of_Heaven.wav")
        assertEquals("A Little Piece of Heaven", underscoreCase.title)
        assertEquals("09", underscoreCase.trackNumber)
        assertNull(underscoreCase.artist)

        val artistDashTitle = LocalMetadataGuesser.guess("09. Avenged Sevenfold - A Little Piece of Heaven.wav")
        assertEquals("Avenged Sevenfold", artistDashTitle.artist)
        assertEquals("A Little Piece of Heaven", artistDashTitle.title)
        assertEquals("09", artistDashTitle.trackNumber)

        val underscoredArtistTitle = LocalMetadataGuesser.guess("Avenged_Sevenfold_-_A_Little_Piece_of_Heaven.flac")
        assertEquals("Avenged Sevenfold", underscoredArtistTitle.artist)
        assertEquals("A Little Piece of Heaven", underscoredArtistTitle.title)

        val discTrack = LocalMetadataGuesser.guess("1-09. Nightfall.flac")
        assertEquals("Nightfall", discTrack.title)
        assertEquals("09", discTrack.trackNumber)
    }

    @Test
    fun localGuesserPreservesLegitimateTitlesWithNumbersDotsHyphensAndNastyInputs() {
        assertEquals("1979", LocalMetadataGuesser.guess("1979.wav").title)
        assertEquals("505", LocalMetadataGuesser.guess("505.flac").title)
        assertEquals("21 Guns", LocalMetadataGuesser.guess("21 Guns.mp3").title)
        assertEquals("2.5", LocalMetadataGuesser.guess("2.5.wav").title)
        assertEquals("2.5 Minutes", LocalMetadataGuesser.guess("2.5 Minutes.wav").title)
        assertEquals("3.14159", LocalMetadataGuesser.guess("3.14159.mp3").title)
        assertEquals("1.000.000", LocalMetadataGuesser.guess("1.000.000.wav").title)
        assertEquals("2.5 Minutes", LocalMetadataGuesser.guess("01. 2.5 Minutes.wav").title)
        assertEquals("Mr. Brightside", LocalMetadataGuesser.guess("Mr. Brightside.mp3").title)

        // Hyphenated word without spaces around '-' must NOT be split into artist - title.
        val hyphenated = LocalMetadataGuesser.guess("Self-Titled.wav")
        assertEquals("Self-Titled", hyphenated.title)
        assertNull(hyphenated.artist)

        // 4-digit year before " - " must NOT be stripped as a track number or treated as artist.
        val yearDash = LocalMetadataGuesser.guess("1984 - Jump.wav")
        assertEquals("1984 - Jump", yearDash.title)
        assertNull(yearDash.artist)
        assertNull(yearDash.trackNumber)

        // Degenerate / empty / punctuation-only names must never crash.
        assertEquals("09.", LocalMetadataGuesser.guess("09..wav").title)
        assertNull(LocalMetadataGuesser.guess("").title)
        assertNull(LocalMetadataGuesser.guess("   .wav").title)
        assertNull(LocalMetadataGuesser.guess("...").title)
    }

    @Test
    fun localGuesserExtractsFolderCandidatesAndRejectsGenericFolderNames() {
        // Parent = album, grandparent = artist.
        val nested = LocalMetadataGuesser.guess(
            fileName = "09. A Little Piece of Heaven.wav",
            folderPath = "/storage/emulated/0/Music/Avenged Sevenfold/Self-Titled"
        )
        assertEquals("Self-Titled", nested.album)
        assertEquals("Avenged Sevenfold", nested.artist)

        // Steps up past "CD 1" disc folder cleanly.
        val withDisc = LocalMetadataGuesser.guess(
            fileName = "01. Intro.wav",
            folderPath = "primary:Music/Blind Guardian/Nightfall in Middle-Earth/CD 1"
        )
        assertEquals("Nightfall in Middle-Earth", withDisc.album)
        assertEquals("Blind Guardian", withDisc.artist)

        // Generic folder names must be rejected for both album and artist.
        listOf(
            "Music",
            "Download",
            "Downloads",
            "Songs",
            "/storage/emulated/0/Music",
            "/storage/emulated/0/Download/Songs",
            "/music",
            "primary:Musik/Lagu"
        ).forEach { genericPath ->
            val guessed = LocalMetadataGuesser.guess("09. A Little Piece of Heaven.wav", genericPath)
            assertNull("Expected null album for generic path <$genericPath>", guessed.album)
            assertNull("Expected null artist for generic path <$genericPath>", guessed.artist)
        }

        // Non-generic album directly under generic "Music" -> album kept, generic "Music" rejected as artist.
        val albumOnly = LocalMetadataGuesser.guess(
            fileName = "09. A Little Piece of Heaven.wav",
            folderPath = "/storage/emulated/0/Music/Self-Titled"
        )
        assertEquals("Self-Titled", albumOnly.album)
        assertNull(albumOnly.artist)
    }

    // =========================================================================
    // 2. RIFF LIST INFO + Embedded ID3v2 reader (Lapisan 1)
    // =========================================================================

    @Test
    fun riffReaderParsesListInfoAndComputesPcmDuration() {
        val listInfoChunk = buildListInfoChunk(
            "INAM" to "A Little Piece of Heaven",
            "IART" to "Avenged Sevenfold",
            "IPRD" to "Avenged Sevenfold",
            "ITRK" to "09", // 2 chars + NUL = 3 bytes (odd) -> tests RIFF pad byte before next sub-chunk
            "ICRD" to "2007-10-30",
            "IGNR" to "Heavy Metal"
        )
        // 44.1 kHz, 16-bit stereo -> byteRate = 176400 B/s; 352800 bytes = 2000 ms
        val fmtChunk = buildFmtChunk(sampleRate = 44_100, channels = 2, bitsPerSample = 16)
        val dataChunk = buildRiffChunk("data", ByteArray(352_800))
        val wavBytes = buildWaveFile(fmtChunk, dataChunk, listInfoChunk)

        val parsed = RiffMetadataReader.parse(ByteArrayInputStream(wavBytes))
        assertNotNull(parsed)
        val tags = parsed!!.tags
        assertEquals("A Little Piece of Heaven", tags.title)
        assertEquals("Avenged Sevenfold", tags.artist)
        assertEquals("Avenged Sevenfold", tags.album)
        assertEquals("2007", tags.year)
        assertEquals("Heavy Metal", tags.genre)
        assertEquals("09", tags.trackNumber)
        assertEquals(2_000L, tags.durationMs)
    }

    @Test
    fun riffReaderParsesEmbeddedId3v23AndId3v24WithApicArtwork() {
        val fakeJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x01, 0x02, 0x03)
        val id3v23Bytes = buildId3v23Tag(
            listOf(
                buildId3v23TextFrame("TIT2", "A Little Piece of Heaven", encoding = 3),
                buildId3v23TextFrame("TPE1", "Avenged Sevenfold", encoding = 3),
                buildId3v23TextFrame("TALB", "Avenged Sevenfold", encoding = 1), // UTF-16 with BOM
                buildId3v23TextFrame("TRCK", "09/10", encoding = 0),
                buildId3v23TextFrame("TYER", "2007", encoding = 0),
                buildId3v23TextFrame("TCON", "(17)Heavy Metal", encoding = 0),
                buildId3v23ApicFrame("image/jpeg", picType = 3, description = "Cover", imageBytes = fakeJpeg)
            )
        )
        val wavV23 = buildWaveFile(
            buildFmtChunk(44_100, 2, 16),
            buildRiffChunk("data", ByteArray(16)),
            buildRiffChunk("id3 ", id3v23Bytes)
        )

        val parsed = RiffMetadataReader.parse(ByteArrayInputStream(wavV23), readArtworkBytes = true)
        assertNotNull(parsed)
        assertEquals("A Little Piece of Heaven", parsed!!.tags.title)
        assertEquals("Avenged Sevenfold", parsed.tags.artist)
        assertEquals("Avenged Sevenfold", parsed.tags.album)
        assertEquals("09/10", parsed.tags.trackNumber)
        assertEquals("2007", parsed.tags.year)
        assertEquals("Heavy Metal", parsed.tags.genre)
        assertTrue(parsed.tags.hasEmbeddedArtwork)
        assertArrayEquals(fakeJpeg, parsed.artworkBytes)

        // Uppercase "ID3 " chunk with ID3v2.4 TDRC frame (synchsafe frame sizes).
        val id3v24Bytes = buildId3v24Tag(
            listOf(
                buildId3v24TextFrame("TIT2", "Nightfall"),
                buildId3v24TextFrame("TDRC", "1998-04-28")
            )
        )
        val wavV24 = buildWaveFile(
            buildFmtChunk(44_100, 2, 16),
            buildRiffChunk("ID3 ", id3v24Bytes)
        )
        val parsed24 = RiffMetadataReader.parse(ByteArrayInputStream(wavV24))
        assertNotNull(parsed24)
        assertEquals("Nightfall", parsed24!!.tags.title)
        assertEquals("1998", parsed24.tags.year)
    }

    @Test
    fun riffReaderSkipsLarge80MbDataChunkWithoutLoadingIntoMemoryAndReadsTrailingInfo() {
        val hugeDataSize = 80L * 1024L * 1024L // 80 MB simulated PCM payload
        val fmtChunk = buildFmtChunk(44_100, 2, 16)
        val dataHeader = ByteArrayOutputStream().apply {
            write("data".toByteArray(StandardCharsets.US_ASCII))
            writeUInt32LE(hugeDataSize)
        }.toByteArray()
        val trailingInfo = buildListInfoChunk(
            "INAM" to "Trailing Tag Song",
            "IART" to "Trailing Artist"
        )
        val totalRiffPayload = 4L + fmtChunk.size + dataHeader.size + hugeDataSize + trailingInfo.size
        val riffHeader = ByteArrayOutputStream().apply {
            write("RIFF".toByteArray(StandardCharsets.US_ASCII))
            writeUInt32LE(totalRiffPayload)
            write("WAVE".toByteArray(StandardCharsets.US_ASCII))
            write(fmtChunk)
            write(dataHeader)
        }.toByteArray()

        // Virtual stream: prefix bytes -> 80 MB virtual zero payload (skipped via skip()) -> trailing LIST INFO.
        val virtualStream = VirtualZeroGapInputStream(
            prefix = riffHeader,
            zeroGapLength = hugeDataSize,
            suffix = trailingInfo
        )

        val parsed = RiffMetadataReader.parse(virtualStream)
        assertNotNull(parsed)
        assertEquals("Trailing Tag Song", parsed!!.tags.title)
        assertEquals("Trailing Artist", parsed.tags.artist)
        assertTrue(
            "Expected virtual 80 MB data chunk to be skipped via stream.skip(), skipped=${virtualStream.totalSkipped}",
            virtualStream.totalSkipped >= hugeDataSize
        )
    }

    @Test
    fun riffReaderHandlesCorruptAndTruncatedInputsSafelyWithoutCrashing() {
        val malformed = listOf(
            ByteArray(0),
            "not a riff file".toByteArray(),
            "fLaC\u0000\u0000\u0000\u0022".toByteArray(),
            "RIFF\u0004\u0000\u0000\u0000WAVE".toByteArray(), // empty WAVE
            "RIFF\u00FF\u00FF\u00FF\u007FWAVEdata\u00FF\u00FF\u00FF\u007F".toByteArray(), // bogus 2 GB chunk
            "RIFF\u0020\u0000\u0000\u0000WAVELIST\u00FF\u0000\u0000\u0000INFOINAM\u00FF\u0000\u0000\u0000abc".toByteArray(),
            "RIFF\u0020\u0000\u0000\u0000WAVEid3 \u0014\u0000\u0000\u0000ID3\u0003\u0000\u0000\u0000\u0000\u0000\u007FTIT2\u007F\u007F\u007F\u007F".toByteArray()
        )
        malformed.forEach { bytes ->
            val result = RiffMetadataReader.parse(ByteArrayInputStream(bytes), readArtworkBytes = true)
            assertNull("Corrupt fixture must safely return null", result)
        }
    }

    // =========================================================================
    // 3. MusicBrainz JSON matcher & rate limiter (Lapisan 3, pure fixtures)
    // =========================================================================

    @Test
    fun musicBrainzQueryContainsOnlyCleanTitleAndDurationWindowAndHonestUserAgent() {
        val query = MusicBrainzMatcher.buildRecordingQuery(
            cleanTitle = "A Little Piece of Heaven",
            durationMs = 480_000L
        )
        assertEquals("""recording:"A Little Piece of Heaven" AND dur:[475000 TO 485000]""", query)

        // Blank, placeholder, or zero-duration queries are rejected cleanly.
        assertNull(MusicBrainzMatcher.buildRecordingQuery("", 480_000L))
        assertNull(MusicBrainzMatcher.buildRecordingQuery("Audio", 480_000L))
        assertNull(MusicBrainzMatcher.buildRecordingQuery("A Little Piece of Heaven", 0L))

        val ua = MusicBrainzMatcher.buildUserAgent("2.0.0-beta.1")
        assertTrue(ua.contains("SHYNTAX-AUDIO/2.0.0-beta.1"))
        assertTrue(ua.contains("https://github.com/"))
    }

    @Test
    fun musicBrainzMatcherAcceptsStrongMatchWithin5sAndPrefersOfficialAlbumRelease() {
        val releaseMbidOfficial = "a1b2c3d4-e5f6-4a7b-8c9d-0e1f2a3b4c5d"
        val releaseMbidComp = "99999999-8888-4777-8666-555555555555"
        val json = """
            {
              "recordings": [
                {
                  "id": "rec-wrong-dur",
                  "score": 100,
                  "title": "A Little Piece of Heaven",
                  "length": 495000,
                  "artist-credit": [{"name": "Wrong Live Version"}],
                  "releases": []
                },
                {
                  "id": "rec-strong-match",
                  "score": 100,
                  "title": "A Little Piece of Heaven",
                  "length": 480826,
                  "first-release-date": "2007-10-30",
                  "artist-credit": [{"name": "Avenged Sevenfold"}],
                  "releases": [
                    {
                      "id": "$releaseMbidComp",
                      "title": "Best Metal Compilation",
                      "status": "Official",
                      "date": "2012",
                      "release-group": {
                        "primary-type": "Album",
                        "secondary-types": ["Compilation"]
                      }
                    },
                    {
                      "id": "$releaseMbidOfficial",
                      "title": "Avenged Sevenfold",
                      "status": "Official",
                      "date": "2007-10-30",
                      "release-group": {
                        "primary-type": "Album"
                      }
                    }
                  ]
                }
              ]
            }
        """.trimIndent()

        val match = MusicBrainzMatcher.findBestMatch(
            queryTitle = "A Little Piece of Heaven",
            queryDurationMs = 480_000L,
            responseJson = json
        )
        assertNotNull(match)
        assertEquals("rec-strong-match", match!!.recordingMbid)
        assertEquals("A Little Piece of Heaven", match.title)
        assertEquals("Avenged Sevenfold", match.artist)
        assertEquals("Avenged Sevenfold", match.album)
        assertEquals("2007", match.year)
        assertEquals(releaseMbidOfficial, match.releaseMbid)
    }

    @Test
    fun musicBrainzMatcherRejectsDurationMismatchMissingLengthLowScoreAndWrongTitle() {
        // Duration off by +6s (> ±5s tolerance) -> rejected.
        val tooLongJson = """
            {
              "recordings": [{
                "id": "rec-1",
                "score": 100,
                "title": "A Little Piece of Heaven",
                "length": 486000,
                "artist-credit": [{"name": "Avenged Sevenfold"}]
              }]
            }
        """.trimIndent()
        assertNull(MusicBrainzMatcher.findBestMatch("A Little Piece of Heaven", 480_000L, tooLongJson))

        // Duration off by -6s (> ±5s tolerance) -> rejected.
        val tooShortJson = """
            {
              "recordings": [{
                "id": "rec-2",
                "score": 100,
                "title": "A Little Piece of Heaven",
                "length": 474000,
                "artist-credit": [{"name": "Avenged Sevenfold"}]
              }]
            }
        """.trimIndent()
        assertNull(MusicBrainzMatcher.findBestMatch("A Little Piece of Heaven", 480_000L, tooShortJson))

        // Missing length -> rejected (cannot verify duration).
        val missingLengthJson = """
            {
              "recordings": [{
                "id": "rec-3",
                "score": 100,
                "title": "A Little Piece of Heaven",
                "artist-credit": [{"name": "Avenged Sevenfold"}]
              }]
            }
        """.trimIndent()
        assertNull(MusicBrainzMatcher.findBestMatch("A Little Piece of Heaven", 480_000L, missingLengthJson))

        // Low Lucene score (< 80) -> rejected.
        val lowScoreJson = """
            {
              "recordings": [{
                "id": "rec-4",
                "score": 65,
                "title": "A Little Piece of Heaven",
                "length": 480000,
                "artist-credit": [{"name": "Avenged Sevenfold"}]
              }]
            }
        """.trimIndent()
        assertNull(MusicBrainzMatcher.findBestMatch("A Little Piece of Heaven", 480_000L, lowScoreJson))

        // Unrelated title with matching duration -> rejected.
        val wrongTitleJson = """
            {
              "recordings": [{
                "id": "rec-5",
                "score": 95,
                "title": "Completely Unrelated Ballad",
                "length": 480000,
                "artist-credit": [{"name": "Some Band"}]
              }]
            }
        """.trimIndent()
        assertNull(MusicBrainzMatcher.findBestMatch("A Little Piece of Heaven", 480_000L, wrongTitleJson))
    }

    @Test
    fun rateLimiterEnforcesOneRequestPerSecondDeterministically() {
        var fakeNow = 10_000L
        val sleeps = mutableListOf<Long>()
        val limiter = RequestRateLimiter(
            minIntervalMs = 1_050L,
            clockMs = { fakeNow },
            sleeper = { ms ->
                sleeps.add(ms)
                fakeNow += ms
            }
        )

        limiter.acquire() // First call: immediate, no sleep.
        assertTrue(sleeps.isEmpty())

        fakeNow += 200L // Only 200 ms elapsed -> must wait 850 ms.
        limiter.acquire()
        assertEquals(listOf(850L), sleeps)

        fakeNow += 2_000L // Already > 1050 ms elapsed -> no sleep.
        limiter.acquire()
        assertEquals(listOf(850L), sleeps)
    }

    // =========================================================================
    // 4. Strict Precedence: MANUAL > EMBEDDED_TAG > ONLINE_MUSICBRAINZ > LOCAL_GUESS
    // =========================================================================

    @Test
    fun precedenceStrictlyEnforcesManualOverTagOverOnlineOverLocalGuess() {
        val baseGuess = CachedTrack(
            uri = "content://example/09.wav",
            title = "A Little Piece of Heaven",
            artist = "Guessed Artist",
            album = "Guessed Album",
            durationMs = 480_000L,
            titleSource = MetadataSource.LOCAL_GUESS,
            artistSource = MetadataSource.LOCAL_GUESS,
            albumSource = MetadataSource.LOCAL_GUESS
        )

        val mbMatch = MusicBrainzMatch(
            recordingMbid = "rec-1",
            title = "A Little Piece of Heaven",
            artist = "Avenged Sevenfold",
            album = "Avenged Sevenfold",
            year = "2007",
            releaseMbid = "a1b2c3d4-e5f6-4a7b-8c9d-0e1f2a3b4c5d",
            durationMs = 480_826L,
            score = 100
        )

        // 1. ONLINE beats LOCAL_GUESS.
        val afterOnline = MetadataPrecedence.applyOnlineResult(baseGuess, mbMatch, hasOnlineArtwork = true)
        assertEquals("Avenged Sevenfold", afterOnline.artist)
        assertEquals(MetadataSource.ONLINE_MUSICBRAINZ, afterOnline.artistSource)
        assertEquals(MetadataSource.ONLINE_MUSICBRAINZ, afterOnline.albumSource)
        assertEquals(MetadataSource.ONLINE_MUSICBRAINZ, afterOnline.artworkSource)

        // 2. EMBEDDED_TAG beats ONLINE (e.g. file now has real embedded tags on rescan).
        val freshWithTag = baseGuess.copy(
            title = "Tagged Title",
            artist = "Tagged Artist",
            album = "Tagged Album",
            titleSource = MetadataSource.EMBEDDED_TAG,
            artistSource = MetadataSource.EMBEDDED_TAG,
            albumSource = MetadataSource.EMBEDDED_TAG
        )
        val afterTagRescan = MetadataPrecedence.mergeTrack(existing = afterOnline, fresh = freshWithTag)
        assertEquals("Tagged Title", afterTagRescan.title)
        assertEquals("Tagged Artist", afterTagRescan.artist)
        assertEquals("Tagged Album", afterTagRescan.album)
        assertEquals(MetadataSource.EMBEDDED_TAG, afterTagRescan.artistSource)

        // 3. ONLINE must NEVER overwrite EMBEDDED_TAG.
        val onlineAfterTag = MetadataPrecedence.applyOnlineResult(afterTagRescan, mbMatch, hasOnlineArtwork = false)
        assertEquals("Tagged Title", onlineAfterTag.title)
        assertEquals("Tagged Artist", onlineAfterTag.artist)
        assertEquals("Tagged Album", onlineAfterTag.album)
        assertEquals(MetadataSource.EMBEDDED_TAG, onlineAfterTag.titleSource)
        assertEquals(MetadataSource.EMBEDDED_TAG, onlineAfterTag.artistSource)
        assertEquals(MetadataSource.EMBEDDED_TAG, onlineAfterTag.albumSource)

        // 4. MANUAL beats EVERYTHING (including EMBEDDED_TAG and ONLINE) and survives rescan.
        val manualEdited = MetadataPrecedence.applyManualEdit(
            track = afterTagRescan,
            title = "King's Custom Title",
            artist = "King's Custom Artist",
            album = "King's Custom Album"
        )
        assertEquals(MetadataSource.MANUAL, manualEdited.titleSource)
        assertEquals(MetadataSource.MANUAL, manualEdited.artistSource)
        assertEquals(MetadataSource.MANUAL, manualEdited.albumSource)

        val afterRescanWithTags = MetadataPrecedence.mergeTrack(existing = manualEdited, fresh = freshWithTag)
        assertEquals("King's Custom Title", afterRescanWithTags.title)
        assertEquals("King's Custom Artist", afterRescanWithTags.artist)
        assertEquals("King's Custom Album", afterRescanWithTags.album)
        assertEquals(MetadataSource.MANUAL, afterRescanWithTags.titleSource)
        assertEquals(MetadataSource.MANUAL, afterRescanWithTags.artistSource)
        assertEquals(MetadataSource.MANUAL, afterRescanWithTags.albumSource)

        val afterOnlineAttempt = MetadataPrecedence.applyOnlineResult(afterRescanWithTags, mbMatch, hasOnlineArtwork = false)
        assertEquals("King's Custom Title", afterOnlineAttempt.title)
        assertEquals("King's Custom Artist", afterOnlineAttempt.artist)
        assertEquals("King's Custom Album", afterOnlineAttempt.album)

        // 5. Partial embedded tag: title is EMBEDDED_TAG, artist/album empty -> online fills artist/album only.
        val partialTagTrack = CachedTrack(
            uri = "content://example/partial.wav",
            title = "Original Tag Title",
            artist = MetadataPrecedence.UNKNOWN_ARTIST,
            album = MetadataPrecedence.UNKNOWN_ALBUM,
            durationMs = 480_000L,
            titleSource = MetadataSource.EMBEDDED_TAG,
            artistSource = MetadataSource.NONE,
            albumSource = MetadataSource.NONE
        )
        val partialEnriched = MetadataPrecedence.applyOnlineResult(partialTagTrack, mbMatch, hasOnlineArtwork = true)
        assertEquals("Original Tag Title", partialEnriched.title)
        assertEquals(MetadataSource.EMBEDDED_TAG, partialEnriched.titleSource)
        assertEquals("Avenged Sevenfold", partialEnriched.artist)
        assertEquals(MetadataSource.ONLINE_MUSICBRAINZ, partialEnriched.artistSource)
        assertEquals("Avenged Sevenfold", partialEnriched.album)
        assertEquals(MetadataSource.ONLINE_MUSICBRAINZ, partialEnriched.albumSource)
    }

    // =========================================================================
    // 5. Master toggle OFF = zero calls + caching FOUND / NOT_FOUND / NetworkError
    // =========================================================================

    private class FakeOnlineMetadataClient(
        var nextSearchResult: RecordingSearchResult = RecordingSearchResult.NotFound,
        var nextArtworkBytes: ByteArray? = null
    ) : OnlineMetadataClient {
        val searchQueries = mutableListOf<Pair<String, Long>>()
        val artworkRequests = mutableListOf<String>()

        override fun searchRecording(cleanTitle: String, durationMs: Long): RecordingSearchResult {
            searchQueries.add(cleanTitle to durationMs)
            return nextSearchResult
        }

        override fun fetchCoverArt(releaseMbid: String): ByteArray? {
            artworkRequests.add(releaseMbid)
            return nextArtworkBytes
        }
    }

    @Test
    fun enricherMakesZeroNetworkCallsWhenToggleIsOff() {
        val fakeClient = FakeOnlineMetadataClient(
            nextSearchResult = RecordingSearchResult.Matched(
                MusicBrainzMatch(
                    recordingMbid = "rec-1",
                    title = "A Little Piece of Heaven",
                    artist = "Avenged Sevenfold",
                    album = "Avenged Sevenfold",
                    releaseMbid = "a1b2c3d4-e5f6-4a7b-8c9d-0e1f2a3b4c5d",
                    durationMs = 480_000L,
                    score = 100
                )
            ),
            nextArtworkBytes = byteArrayOf(1, 2, 3)
        )
        val enricher = OnlineMetadataEnricher(fakeClient)
        val track = CachedTrack(
            uri = "content://example/09.wav",
            title = "09. A Little Piece of Heaven",
            artist = MetadataPrecedence.UNKNOWN_ARTIST,
            album = MetadataPrecedence.UNKNOWN_ALBUM,
            durationMs = 480_000L,
            titleSource = MetadataSource.LOCAL_GUESS
        )

        assertNull(enricher.enrich(track, onlineEnabled = false, force = false))
        assertNull(enricher.enrich(track, onlineEnabled = false, force = true))
        assertEquals("Toggle OFF must produce zero recording queries", 0, fakeClient.searchQueries.size)
        assertEquals("Toggle OFF must produce zero artwork requests", 0, fakeClient.artworkRequests.size)
    }

    @Test
    fun enricherSendsOnlyCleanTitleAndDurationCachesNotFoundAndSupportsForceRetry() {
        val mbid = "a1b2c3d4-e5f6-4a7b-8c9d-0e1f2a3b4c5d"
        val fakeClient = FakeOnlineMetadataClient(nextSearchResult = RecordingSearchResult.NotFound)
        val enricher = OnlineMetadataEnricher(fakeClient)

        val kingTrack = CachedTrack(
            uri = "content://example/09.wav",
            title = "09. A Little Piece of Heaven.wav",
            artist = MetadataPrecedence.UNKNOWN_ARTIST,
            album = MetadataPrecedence.UNKNOWN_ALBUM,
            durationMs = 480_000L,
            titleSource = MetadataSource.LOCAL_GUESS
        )

        // First call returns NOT_FOUND -> persisted as NOT_FOUND so it is not re-queried every launch.
        val first = enricher.enrich(kingTrack, onlineEnabled = true)
        assertNotNull(first)
        assertEquals(listOf("A Little Piece of Heaven" to 480_000L), fakeClient.searchQueries)
        assertEquals(OnlineLookupStatus.NOT_FOUND, first!!.updatedTrack.onlineLookupStatus)

        // Second call without force -> zero additional network calls!
        val skipped = enricher.enrich(first.updatedTrack, onlineEnabled = true, force = false)
        assertNull(skipped)
        assertEquals(1, fakeClient.searchQueries.size)

        // Manual force retry -> re-queries and enriches on match.
        fakeClient.nextSearchResult = RecordingSearchResult.Matched(
            MusicBrainzMatch(
                recordingMbid = "rec-1",
                title = "A Little Piece of Heaven",
                artist = "Avenged Sevenfold",
                album = "Avenged Sevenfold",
                year = "2007",
                releaseMbid = mbid,
                durationMs = 480_826L,
                score = 100
            )
        )
        fakeClient.nextArtworkBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x01)

        val forced = enricher.enrich(first.updatedTrack, onlineEnabled = true, force = true)
        assertNotNull(forced)
        assertEquals(2, fakeClient.searchQueries.size)
        assertEquals(listOf(mbid), fakeClient.artworkRequests)
        assertEquals("Avenged Sevenfold", forced!!.updatedTrack.artist)
        assertEquals("Avenged Sevenfold", forced.updatedTrack.album)
        assertEquals(OnlineLookupStatus.FOUND, forced.updatedTrack.onlineLookupStatus)
        assertEquals(mbid, forced.updatedTrack.onlineReleaseMbid)

        // Network error must NOT poison cache with NOT_FOUND.
        fakeClient.nextSearchResult = RecordingSearchResult.NetworkError
        val errOutcome = enricher.enrich(kingTrack, onlineEnabled = true)
        assertNotNull(errOutcome)
        assertTrue(errOutcome!!.networkError)
        assertEquals(OnlineLookupStatus.NONE, errOutcome.updatedTrack.onlineLookupStatus)

        // Track with unknown/zero duration must NEVER hit the network.
        val zeroDurCountBefore = fakeClient.searchQueries.size
        assertNull(enricher.enrich(kingTrack.copy(durationMs = 0L), onlineEnabled = true))
        assertEquals(zeroDurCountBefore, fakeClient.searchQueries.size)
    }

    // =========================================================================
    // Synthetic RIFF / ID3 byte fixture builders
    // =========================================================================

    private fun buildWaveFile(vararg chunks: ByteArray): ByteArray {
        val body = ByteArrayOutputStream()
        body.write("WAVE".toByteArray(StandardCharsets.US_ASCII))
        chunks.forEach { body.write(it) }
        val bodyBytes = body.toByteArray()
        return ByteArrayOutputStream().apply {
            write("RIFF".toByteArray(StandardCharsets.US_ASCII))
            writeUInt32LE(bodyBytes.size.toLong())
            write(bodyBytes)
        }.toByteArray()
    }

    private fun buildRiffChunk(id: String, payload: ByteArray): ByteArray {
        require(id.length == 4)
        return ByteArrayOutputStream().apply {
            write(id.toByteArray(StandardCharsets.US_ASCII))
            writeUInt32LE(payload.size.toLong())
            write(payload)
            if ((payload.size and 1) != 0) write(0)
        }.toByteArray()
    }

    private fun buildFmtChunk(sampleRate: Int, channels: Int, bitsPerSample: Int): ByteArray {
        val blockAlign = channels * (bitsPerSample / 8)
        val byteRate = sampleRate * blockAlign
        val payload = ByteArrayOutputStream().apply {
            writeUInt16LE(1) // PCM
            writeUInt16LE(channels)
            writeUInt32LE(sampleRate.toLong())
            writeUInt32LE(byteRate.toLong())
            writeUInt16LE(blockAlign)
            writeUInt16LE(bitsPerSample)
        }.toByteArray()
        return buildRiffChunk("fmt ", payload)
    }

    private fun buildListInfoChunk(vararg entries: Pair<String, String>): ByteArray {
        val body = ByteArrayOutputStream().apply {
            write("INFO".toByteArray(StandardCharsets.US_ASCII))
            entries.forEach { (id, value) ->
                val raw = value.toByteArray(StandardCharsets.UTF_8) + byteArrayOf(0)
                write(id.toByteArray(StandardCharsets.US_ASCII))
                writeUInt32LE(raw.size.toLong())
                write(raw)
                if ((raw.size and 1) != 0) write(0)
            }
        }.toByteArray()
        return buildRiffChunk("LIST", body)
    }

    private fun buildId3v23Tag(frames: List<ByteArray>): ByteArray {
        val body = ByteArrayOutputStream().apply { frames.forEach { write(it) } }.toByteArray()
        return ByteArrayOutputStream().apply {
            write("ID3".toByteArray(StandardCharsets.US_ASCII))
            write(3) // v2.3
            write(0) // rev 0
            write(0) // flags
            writeSynchsafe(body.size)
            write(body)
        }.toByteArray()
    }

    private fun buildId3v24Tag(frames: List<ByteArray>): ByteArray {
        val body = ByteArrayOutputStream().apply { frames.forEach { write(it) } }.toByteArray()
        return ByteArrayOutputStream().apply {
            write("ID3".toByteArray(StandardCharsets.US_ASCII))
            write(4) // v2.4
            write(0)
            write(0)
            writeSynchsafe(body.size)
            write(body)
        }.toByteArray()
    }

    private fun buildId3v23TextFrame(id: String, text: String, encoding: Int): ByteArray {
        val encoded = when (encoding) {
            0 -> text.toByteArray(StandardCharsets.ISO_8859_1)
            1 -> byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + text.toByteArray(StandardCharsets.UTF_16LE)
            3 -> text.toByteArray(StandardCharsets.UTF_8)
            else -> text.toByteArray(StandardCharsets.UTF_8)
        }
        val payload = byteArrayOf(encoding.toByte()) + encoded
        return ByteArrayOutputStream().apply {
            write(id.toByteArray(StandardCharsets.US_ASCII))
            writeUInt32BE(payload.size)
            write(0); write(0) // flags
            write(payload)
        }.toByteArray()
    }

    private fun buildId3v24TextFrame(id: String, text: String): ByteArray {
        val payload = byteArrayOf(3) + text.toByteArray(StandardCharsets.UTF_8)
        return ByteArrayOutputStream().apply {
            write(id.toByteArray(StandardCharsets.US_ASCII))
            writeSynchsafe(payload.size)
            write(0); write(0) // flags
            write(payload)
        }.toByteArray()
    }

    private fun buildId3v23ApicFrame(
        mime: String,
        picType: Int,
        description: String,
        imageBytes: ByteArray
    ): ByteArray {
        val payload = ByteArrayOutputStream().apply {
            write(0) // ISO-8859-1
            write(mime.toByteArray(StandardCharsets.ISO_8859_1))
            write(0)
            write(picType)
            write(description.toByteArray(StandardCharsets.ISO_8859_1))
            write(0)
            write(imageBytes)
        }.toByteArray()
        return ByteArrayOutputStream().apply {
            write("APIC".toByteArray(StandardCharsets.US_ASCII))
            writeUInt32BE(payload.size)
            write(0); write(0)
            write(payload)
        }.toByteArray()
    }

    private fun ByteArrayOutputStream.writeUInt16LE(value: Int) {
        write(value and 0xFF)
        write((value ushr 8) and 0xFF)
    }

    private fun ByteArrayOutputStream.writeUInt32LE(value: Long) {
        write((value and 0xFFL).toInt())
        write(((value ushr 8) and 0xFFL).toInt())
        write(((value ushr 16) and 0xFFL).toInt())
        write(((value ushr 24) and 0xFFL).toInt())
    }

    private fun ByteArrayOutputStream.writeUInt32BE(value: Int) {
        write((value ushr 24) and 0xFF)
        write((value ushr 16) and 0xFF)
        write((value ushr 8) and 0xFF)
        write(value and 0xFF)
    }

    private fun ByteArrayOutputStream.writeSynchsafe(value: Int) {
        write((value ushr 21) and 0x7F)
        write((value ushr 14) and 0x7F)
        write((value ushr 7) and 0x7F)
        write(value and 0x7F)
    }

    /**
     * Memory-safe virtual stream presenting `[prefix][zeroGapLength zeros][suffix]` without
     * ever allocating the gap in RAM, verifying that [RiffMetadataReader] skips large data
     * chunks instead of loading them into memory.
     */
    private class VirtualZeroGapInputStream(
        private val prefix: ByteArray,
        private val zeroGapLength: Long,
        private val suffix: ByteArray
    ) : InputStream() {
        private var pos = 0L
        var totalSkipped = 0L
            private set

        private val gapEnd = prefix.size.toLong() + zeroGapLength
        private val totalLen = gapEnd + suffix.size.toLong()

        override fun read(): Int {
            val single = ByteArray(1)
            val n = read(single, 0, 1)
            return if (n <= 0) -1 else (single[0].toInt() and 0xFF)
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (pos >= totalLen) return -1
            if (len <= 0) return 0
            return when {
                pos < prefix.size -> {
                    val count = minOf(len.toLong(), prefix.size - pos).toInt()
                    System.arraycopy(prefix, pos.toInt(), b, off, count)
                    pos += count
                    count
                }
                pos < gapEnd -> {
                    val count = minOf(len.toLong(), gapEnd - pos).toInt()
                    for (i in 0 until count) b[off + i] = 0
                    pos += count
                    count
                }
                else -> {
                    val suffixOffset = (pos - gapEnd).toInt()
                    val count = minOf(len.toLong(), totalLen - pos).toInt()
                    System.arraycopy(suffix, suffixOffset, b, off, count)
                    pos += count
                    count
                }
            }
        }

        override fun skip(n: Long): Long {
            if (n <= 0L || pos >= totalLen) return 0L
            val actual = minOf(n, totalLen - pos)
            pos += actual
            totalSkipped += actual
            return actual
        }
    }
}
