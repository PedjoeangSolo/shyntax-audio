package com.shyntax.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

/**
 * Pure JVM unit tests for:
 * - [AiffHeaderParser] (AIFF 16-bit 44.1 kHz, AIFF 24-bit 96 kHz, AIFC `sowt`,
 *   foreign chunks before `COMM` including odd-length padding, truncated/non-AIFF/
 *   corrupt `COMM` clean rejection without escaping exceptions)
 * - [AudioSourceMetadataResolver] (loaded player format precedence, mismatched URI
 *   rejection, Float32 decoder never treated as source bit depth, unloaded ALAC
 *   honesty, source-only Hi-Res badge)
 */
class AiffHeaderAndMetadataTest {

    // =========================================================================
    // AIFF / AIFF-C fixture builders (pure JVM)
    // =========================================================================

    private fun extended80Bytes(sampleRateHz: Int): ByteArray = when (sampleRateHz) {
        44_100 -> byteArrayOf(0x40, 0x0E, 0xAC.toByte(), 0x44, 0, 0, 0, 0, 0, 0)
        48_000 -> byteArrayOf(0x40, 0x0E, 0xBB.toByte(), 0x80.toByte(), 0, 0, 0, 0, 0, 0)
        96_000 -> byteArrayOf(0x40, 0x0F, 0xBB.toByte(), 0x80.toByte(), 0, 0, 0, 0, 0, 0)
        192_000 -> byteArrayOf(0x40, 0x10, 0xBB.toByte(), 0x80.toByte(), 0, 0, 0, 0, 0, 0)
        else -> error("Add fixture encoding for $sampleRateHz")
    }

    private fun ByteArrayOutputStream.writeAscii(text: String) {
        for (ch in text) write(ch.code and 0xFF)
    }

    private fun ByteArrayOutputStream.writeInt16BE(value: Int) {
        write((value ushr 8) and 0xFF)
        write(value and 0xFF)
    }

    private fun ByteArrayOutputStream.writeInt32BE(value: Int) {
        write((value ushr 24) and 0xFF)
        write((value ushr 16) and 0xFF)
        write((value ushr 8) and 0xFF)
        write(value and 0xFF)
    }

    private fun buildChunk(id: String, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.writeAscii(id)
        out.writeInt32BE(payload.size)
        out.write(payload)
        if (payload.size % 2 != 0) out.write(0) // IFF even-byte pad
        return out.toByteArray()
    }

    private fun buildCommPayload(
        channels: Int,
        numFrames: Int,
        bitsPerSample: Int,
        rateBytes: ByteArray,
        compressionType: String? = null
    ): ByteArray {
        val out = ByteArrayOutputStream()
        out.writeInt16BE(channels)
        out.writeInt32BE(numFrames)
        out.writeInt16BE(bitsPerSample)
        out.write(rateBytes)
        if (compressionType != null) {
            out.writeAscii(compressionType)
            out.write(0) // 1-byte pascal string length (empty compression name)
        }
        return out.toByteArray()
    }

    private fun buildForm(formType: String, vararg chunks: ByteArray): ByteArray {
        val body = ByteArrayOutputStream()
        body.writeAscii(formType)
        for (chunk in chunks) body.write(chunk)
        val bodyBytes = body.toByteArray()

        val full = ByteArrayOutputStream()
        full.writeAscii("FORM")
        full.writeInt32BE(bodyBytes.size)
        full.write(bodyBytes)
        return full.toByteArray()
    }

    // =========================================================================
    // 1. AiffHeaderParser tests
    // =========================================================================

    @Test
    fun parsesStandardAiff16Bit44100Hz() {
        val comm = buildChunk(
            "COMM",
            buildCommPayload(
                channels = 2,
                numFrames = 44_100,
                bitsPerSample = 16,
                rateBytes = extended80Bytes(44_100)
            )
        )
        val ssnd = buildChunk("SSND", ByteArray(16))
        val file = buildForm("AIFF", comm, ssnd)

        val parsed = AiffHeaderParser.parse(file)
        assertNotNull(parsed)
        assertFalse(parsed!!.isAifc)
        assertEquals(2, parsed.channelCount)
        assertEquals(16, parsed.bitsPerSample)
        assertEquals(16, parsed.sourceBitDepth)
        assertEquals(44_100, parsed.sampleRateHz)
        assertEquals(AiffHeaderInfo.COMPRESSION_NONE, parsed.compressionType)

        val source = parsed.toAudioSourceLayer("content://music/test.aiff")
        assertEquals(SourceMetadataOrigin.AIFF_HEADER_PARSER, source.metadataOrigin)
        assertFalse("16-bit 44.1 kHz AIFF is standard CD rate, not hi-res", source.isSourceHiRes)
    }

    @Test
    fun parsesAiff24Bit96000HzAsSourceHiRes() {
        val comm = buildChunk(
            "COMM",
            buildCommPayload(
                channels = 2,
                numFrames = 96_000,
                bitsPerSample = 24,
                rateBytes = extended80Bytes(96_000)
            )
        )
        val file = buildForm("AIFF", comm)

        val parsed = AiffHeaderParser.parse(file)
        assertNotNull(parsed)
        assertEquals(2, parsed!!.channelCount)
        assertEquals(24, parsed.bitsPerSample)
        assertEquals(24, parsed.sourceBitDepth)
        assertEquals(96_000, parsed.sampleRateHz)

        val source = parsed.toAudioSourceLayer("content://music/master.aif")
        assertTrue("24-bit 96 kHz AIFF must set source Hi-Res badge", source.isSourceHiRes)
        assertEquals("24-bit (sumber)", source.bitDepthLabel)
    }

    @Test
    fun parsesAifcSowtCompressionWithFverChunkBeforeComm() {
        val fver = buildChunk("FVER", byteArrayOf(0xA2.toByte(), 0x80.toByte(), 0x51, 0x40))
        val comm = buildChunk(
            "COMM",
            buildCommPayload(
                channels = 2,
                numFrames = 192_000,
                bitsPerSample = 24,
                rateBytes = extended80Bytes(192_000),
                compressionType = "sowt"
            )
        )
        val file = buildForm("AIFC", fver, comm)

        val parsed = AiffHeaderParser.parse(file)
        assertNotNull(parsed)
        assertTrue(parsed!!.isAifc)
        assertEquals("sowt", parsed.compressionType)
        assertEquals(24, parsed.sourceBitDepth)
        assertEquals(192_000, parsed.sampleRateHz)
        assertTrue(parsed.containerLabel.contains("sowt"))
    }

    @Test
    fun skipsForeignChunksIncludingOddLengthPaddedChunkBeforeComm() {
        // Odd-sized payload (5 bytes) must be padded by 1 byte on disk before next chunk.
        val foreignOdd = buildChunk("NAME", "Hello".toByteArray(Charsets.US_ASCII))
        val foreignEven = buildChunk("ANNO", "TestMeta".toByteArray(Charsets.US_ASCII))
        val comm = buildChunk(
            "COMM",
            buildCommPayload(
                channels = 1,
                numFrames = 48_000,
                bitsPerSample = 24,
                rateBytes = extended80Bytes(48_000)
            )
        )
        val file = buildForm("AIFF", foreignOdd, foreignEven, comm)

        val parsed = AiffHeaderParser.parse(file)
        assertNotNull(parsed)
        assertEquals(1, parsed!!.channelCount)
        assertEquals(24, parsed.bitsPerSample)
        assertEquals(48_000, parsed.sampleRateHz)
    }

    @Test
    fun rejectsTruncatedNonAiffCorruptCommAndOutOfBudgetCleanlyWithoutThrowing() {
        // Empty / short / non-AIFF
        assertNull(AiffHeaderParser.parse(ByteArray(0)))
        assertNull(AiffHeaderParser.parse("FORM1234".toByteArray()))
        assertNull(AiffHeaderParser.parse("RIFF1234WAVEfmt ".toByteArray()))
        assertNull(AiffHeaderParser.parse("fLaC\u0000\u0000\u0000\u0022".toByteArray()))

        // Truncated COMM payload (declares 18 bytes, only 10 bytes present)
        val truncatedComm = ByteArrayOutputStream().apply {
            writeAscii("FORM")
            writeInt32BE(30)
            writeAscii("AIFF")
            writeAscii("COMM")
            writeInt32BE(18)
            write(ByteArray(10))
        }.toByteArray()
        assertNull(AiffHeaderParser.parse(truncatedComm))

        // COMM chunk too small (< 18 bytes)
        val tinyComm = buildForm("AIFF", buildChunk("COMM", ByteArray(12)))
        assertNull(AiffHeaderParser.parse(tinyComm))

        // Corrupt COMM: zero channels
        val zeroChannels = buildForm(
            "AIFF",
            buildChunk("COMM", buildCommPayload(0, 100, 16, extended80Bytes(44_100)))
        )
        assertNull(AiffHeaderParser.parse(zeroChannels))

        // Corrupt COMM: NaN / Infinity extended float (exponent = 0x7FFF)
        val infRate = byteArrayOf(0x7F, 0xFF.toByte(), 0x80.toByte(), 0, 0, 0, 0, 0, 0, 0)
        val corruptRate = buildForm(
            "AIFF",
            buildChunk("COMM", buildCommPayload(2, 100, 16, infRate))
        )
        assertNull(AiffHeaderParser.parse(corruptRate))

        // Corrupt COMM: negative sample rate (sign bit set)
        val negRate = byteArrayOf(0xC0.toByte(), 0x0E, 0xAC.toByte(), 0x44, 0, 0, 0, 0, 0, 0)
        val negativeRateFile = buildForm(
            "AIFF",
            buildChunk("COMM", buildCommPayload(2, 100, 16, negRate))
        )
        assertNull(AiffHeaderParser.parse(negativeRateFile))

        // Huge foreign chunk exceeding maxScanBytes budget must stop cleanly
        val hugeForeignHeader = ByteArrayOutputStream().apply {
            writeAscii("FORM")
            writeInt32BE(2_000_000)
            writeAscii("AIFF")
            writeAscii("SSND")
            writeInt32BE(1_500_000)
            write(ByteArray(64))
        }.toByteArray()
        assertNull(AiffHeaderParser.parse(hugeForeignHeader, maxScanBytes = 1024))
    }

    // =========================================================================
    // 2. Metadata Merging, URI Matching, Bit Depth Honesty & Source Hi-Res Badge
    // =========================================================================

    @Test
    fun loadedPlayerTrackWinsOverFallbacksWhenUriMatches() {
        val uri = "content://music/song.m4a"
        val playerAlac = PlayerTrackFormatSnapshot(
            trackUri = uri,
            sampleMimeType = "audio/alac",
            containerMimeType = "audio/mp4",
            codecs = "alac",
            sampleRateHz = 96_000,
            channelCount = 2,
            bitrateBps = 2_400_000,
            sourceBitDepth = null
        )
        val staleExtractor = ExtractorFormatSnapshot(
            mimeType = "audio/mp4a-latm",
            sampleRateHz = 44_100,
            channelCount = 2
        )

        val resolved = AudioSourceMetadataResolver.resolve(
            displayedTrackUri = uri,
            playerTrack = playerAlac,
            extractorFallback = staleExtractor
        )

        assertEquals(SourceMetadataOrigin.PLAYER_TRACKS, resolved.metadataOrigin)
        assertEquals("audio/alac", resolved.codecOrMime)
        assertEquals("audio/mp4", resolved.containerLabel)
        assertEquals(96_000, resolved.sampleRateHz)
        assertEquals(2, resolved.channelCount)
        assertTrue(resolved.isSourceHiRes)
    }

    @Test
    fun mismatchedPlayerUriIsIgnoredAndFallsBackCleanly() {
        val displayedUri = "content://music/track_b.aiff"
        val otherTrackInPlayer = PlayerTrackFormatSnapshot(
            trackUri = "content://music/track_a.flac",
            sampleMimeType = "audio/flac",
            sampleRateHz = 192_000,
            channelCount = 2,
            sourceBitDepth = 24
        )
        val aiffHeader = AiffHeaderInfo(
            isAifc = false,
            channelCount = 2,
            numSampleFrames = 44_100,
            bitsPerSample = 16,
            sampleRateHz = 44_100,
            compressionType = AiffHeaderInfo.COMPRESSION_NONE
        )

        val resolved = AudioSourceMetadataResolver.resolve(
            displayedTrackUri = displayedUri,
            playerTrack = otherTrackInPlayer,
            aiffHeader = aiffHeader
        )

        assertEquals(SourceMetadataOrigin.AIFF_HEADER_PARSER, resolved.metadataOrigin)
        assertEquals(44_100, resolved.sampleRateHz)
        assertEquals(16, resolved.sourceBitDepth)
        assertFalse(resolved.isSourceHiRes)
    }

    @Test
    fun float32DecoderEncodingIsNeverFabricatedAsSourceBitDepthOrHiResBadge() {
        val uri = "content://music/standard.mp3"
        // Simulate Android extractor/decoder reporting ENCODING_PCM_FLOAT (4) on a 44.1 kHz track.
        val extractorWithFloat = ExtractorFormatSnapshot(
            mimeType = "audio/mpeg",
            sampleRateHz = 44_100,
            channelCount = 2,
            bitrateBps = 320_000,
            androidPcmEncoding = AndroidAudioEncodings.ENCODING_PCM_FLOAT
        )

        val resolved = AudioSourceMetadataResolver.resolve(
            displayedTrackUri = uri,
            extractorFallback = extractorWithFloat
        )

        assertNull("Float32 must NEVER be reported as source bit depth", resolved.sourceBitDepth)
        assertFalse("44.1 kHz MP3 with Float32 decoder output must NOT trigger HI-RES badge", resolved.isSourceHiRes)

        // Even on raw PCM / FLAC, Float32 is rejected by both inference helpers.
        assertNull(
            AudioSourceMetadataResolver.inferSourceBitDepthFromAndroidEncoding(
                "audio/raw",
                AndroidAudioEncodings.ENCODING_PCM_FLOAT
            )
        )
        assertNull(
            AudioSourceMetadataResolver.inferSourceBitDepthFromMedia3Encoding(
                "audio/raw",
                AndroidAudioEncodings.ENCODING_PCM_FLOAT
            )
        )
        assertNull(
            AudioSourceMetadataResolver.inferSourceBitDepthFromMedia3Encoding(
                "audio/mpeg",
                AndroidAudioEncodings.ENCODING_PCM_24BIT_PACKED
            )
        )

        // Genuine raw 24-bit source IS recognized (both Media3 0x20000000 and Android 21) and triggers source Hi-Res.
        assertEquals(
            24,
            AudioSourceMetadataResolver.inferSourceBitDepthFromMedia3Encoding("audio/raw", 0x20000000)
        )
        assertEquals(
            24,
            AudioSourceMetadataResolver.inferSourceBitDepthFromAndroidEncoding(
                "audio/raw",
                AndroidAudioEncodings.ENCODING_PCM_24BIT_PACKED
            )
        )

        val wav24Bit44k = AudioSourceMetadataResolver.resolve(
            displayedTrackUri = "content://music/studio.wav",
            extractorFallback = ExtractorFormatSnapshot(
                mimeType = "audio/raw",
                sampleRateHz = 44_100,
                channelCount = 2,
                androidPcmEncoding = AndroidAudioEncodings.ENCODING_PCM_24BIT_PACKED
            )
        )
        assertEquals(24, wav24Bit44k.sourceBitDepth)
        assertTrue("Known 24-bit source PCM must trigger source Hi-Res badge even at 44.1 kHz", wav24Bit44k.isSourceHiRes)
    }

    @Test
    fun unloadedAlacRejectedByMediaExtractorReportsHonestPendingStatusWithoutFabricatedNumbers() {
        val resolved = AudioSourceMetadataResolver.resolve(
            displayedTrackUri = "content://music/album_track.m4a",
            playerTrack = null,
            aiffHeader = null,
            extractorFallback = null,
            extractorErrorDetail = "Failed to instantiate extractor"
        )

        assertEquals(SourceMetadataOrigin.UNLOADED_REQUIRES_PLAYBACK, resolved.metadataOrigin)
        assertNull(resolved.sampleRateHz)
        assertNull(resolved.channelCount)
        assertNull(resolved.sourceBitDepth)
        assertNull(resolved.bitrateBps)
        assertFalse(resolved.isSourceHiRes)
        assertTrue(resolved.detailNote.contains("dimuat", ignoreCase = true))
    }
}
