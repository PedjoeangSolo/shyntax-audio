package com.shyntax.audio

/**
 * Format snapshot read directly from Media3 `Player.currentTracks` inside
 * `PlaybackService` (including `AiffExtractor` and FFmpeg ALAC).
 *
 * [sourceBitDepth] is mapped using Media3 `C.ENCODING_PCM_*` constants strictly
 * when the source track genuinely states an integer PCM bit depth — never from
 * Float32 decoder output.
 */
data class PlayerTrackFormatSnapshot(
    val trackUri: String?,
    val sampleMimeType: String?,
    val containerMimeType: String? = null,
    val codecs: String? = null,
    val sampleRateHz: Int? = null,
    val channelCount: Int? = null,
    val bitrateBps: Int? = null,
    val sourceBitDepth: Int? = null
) {
    fun hasUsefulFormat(): Boolean =
        !sampleMimeType.isNullOrBlank() ||
            (sampleRateHz != null && sampleRateHz > 0) ||
            (channelCount != null && channelCount > 0)
}

/**
 * Format snapshot obtained from Android's platform `MediaExtractor` for unloaded
 * tracks (or before ExoPlayer has loaded the track).
 */
data class ExtractorFormatSnapshot(
    val mimeType: String?,
    val sampleRateHz: Int? = null,
    val channelCount: Int? = null,
    val bitrateBps: Int? = null,
    val androidPcmEncoding: Int? = null
) {
    fun hasUsefulFormat(): Boolean = !mimeType.isNullOrBlank()
}

/**
 * Pure JVM merger combining the three metadata sources in strict priority order:
 * 1. [PlayerTrackFormatSnapshot] when [PlayerTrackFormatSnapshot.trackUri] matches
 *    [displayedTrackUri] (actual loaded Media3 extractor format — covers AIFF, ALAC,
 *    FLAC, WAV, MP3, Opus, etc.).
 * 2. [AiffHeaderInfo] from [AiffHeaderParser] for unloaded AIFF/AIFF-C tracks.
 * 3. [ExtractorFormatSnapshot] from Android `MediaExtractor` for other unloaded tracks.
 * 4. Honest unloaded notice (including unloaded ALAC / formats rejected by `MediaExtractor`):
 *    states metadata will be read when loaded by the player and never fabricates numbers.
 *
 * Source bit depth is NEVER fabricated from `ENCODING_PCM_FLOAT` (4).
 */
object AudioSourceMetadataResolver {

    fun resolve(
        displayedTrackUri: String?,
        playerTrack: PlayerTrackFormatSnapshot? = null,
        aiffHeader: AiffHeaderInfo? = null,
        extractorFallback: ExtractorFormatSnapshot? = null,
        extractorErrorDetail: String? = null
    ): AudioSourceLayer {
        if (displayedTrackUri.isNullOrBlank()) {
            return AudioSourceLayer.EMPTY
        }

        // 1. Loaded player format wins ONLY when URI matches the displayed track.
        if (playerTrack != null &&
            !playerTrack.trackUri.isNullOrBlank() &&
            playerTrack.trackUri == displayedTrackUri &&
            playerTrack.hasUsefulFormat()
        ) {
            val mime = playerTrack.sampleMimeType?.takeIf { it.isNotBlank() } ?: "Belum tersedia"
            val container = playerTrack.containerMimeType?.takeIf { it.isNotBlank() && it != mime }
            val safeRate = playerTrack.sampleRateHz?.takeIf { it > 0 }
            val safeCh = playerTrack.channelCount?.takeIf { it > 0 }
            val safeBitrate = playerTrack.bitrateBps?.takeIf { it > 0 }
            val safeBitDepth = playerTrack.sourceBitDepth?.takeIf { it > 0 }
            val detail = buildString {
                append("Metadata sumber dibaca langsung dari extractor Media3 saat lagu dimuat pemutar")
                if (!playerTrack.codecs.isNullOrBlank()) {
                    append(" (codec: ")
                    append(playerTrack.codecs)
                    append(")")
                }
                append("; angka ini milik berkas sumber, bukan bukti sinyal akhir di DAC.")
            }
            return AudioSourceLayer(
                trackUri = displayedTrackUri,
                codecOrMime = mime,
                containerLabel = container,
                sampleRateHz = safeRate,
                channelCount = safeCh,
                sourceBitDepth = safeBitDepth,
                bitrateBps = safeBitrate,
                metadataOrigin = SourceMetadataOrigin.PLAYER_TRACKS,
                detailNote = detail
            )
        }

        // 2. Unloaded AIFF / AIFF-C header parser fallback.
        if (aiffHeader != null) {
            return aiffHeader.toAudioSourceLayer(displayedTrackUri)
        }

        // 3. Unloaded Android MediaExtractor fallback.
        if (extractorFallback != null && extractorFallback.hasUsefulFormat()) {
            val mime = extractorFallback.mimeType!!.trim()
            val safeRate = extractorFallback.sampleRateHz?.takeIf { it > 0 }
            val safeCh = extractorFallback.channelCount?.takeIf { it > 0 }
            val safeBitrate = extractorFallback.bitrateBps?.takeIf { it > 0 }
            val sourceBitDepth = inferSourceBitDepthFromAndroidEncoding(
                mimeType = mime,
                androidPcmEncoding = extractorFallback.androidPcmEncoding
            )
            return AudioSourceLayer(
                trackUri = displayedTrackUri,
                codecOrMime = mime,
                containerLabel = null,
                sampleRateHz = safeRate,
                channelCount = safeCh,
                sourceBitDepth = sourceBitDepth,
                bitrateBps = safeBitrate,
                metadataOrigin = SourceMetadataOrigin.ANDROID_MEDIA_EXTRACTOR,
                detailNote = "Metadata cadangan dari MediaExtractor Android (lagu belum dimuat pemutar); angka ini milik berkas sumber, bukan sinyal akhir di DAC."
            )
        }

        // 4. Honest unloaded fallback (e.g. ALAC / unsupported container before player loads it).
        val reason = extractorErrorDetail?.trim()?.takeIf { it.isNotBlank() }
        val detail = if (reason != null) {
            "Metadata sumber terbaca saat lagu dimuat pemutar (extractor Media3 / FFmpeg). Cadangan MediaExtractor Android tidak membacanya: $reason."
        } else {
            "Metadata sumber terbaca saat lagu dimuat pemutar (extractor Media3 / FFmpeg); MediaExtractor Android tidak mengenali track ini sebelum diputar."
        }
        return AudioSourceLayer(
            trackUri = displayedTrackUri,
            codecOrMime = "Terbaca saat lagu dimuat",
            containerLabel = null,
            sampleRateHz = null,
            channelCount = null,
            sourceBitDepth = null,
            bitrateBps = null,
            metadataOrigin = SourceMetadataOrigin.UNLOADED_REQUIRES_PLAYBACK,
            detailNote = detail
        )
    }

    /**
     * Infers source bit depth ONLY when the source container/format itself carries an
     * explicit integer PCM bit depth (raw PCM / WAV / AIFF / FLAC).
     *
     * `ENCODING_PCM_FLOAT` (4) is NEVER treated as source bit depth because decoders
     * commonly output Float32 for 16-bit/lossy/24-bit tracks alike.
     */
    fun inferSourceBitDepthFromAndroidEncoding(
        mimeType: String?,
        androidPcmEncoding: Int?
    ): Int? {
        if (androidPcmEncoding == null || androidPcmEncoding == AndroidAudioEncodings.ENCODING_PCM_FLOAT) {
            return null
        }
        val lower = mimeType?.lowercase().orEmpty()
        val isIntegerPcmBearingSource = lower == "audio/raw" ||
            lower == "audio/wav" ||
            lower == "audio/x-wav" ||
            lower == "audio/aiff" ||
            lower == "audio/x-aiff" ||
            lower == "audio/flac"
        if (!isIntegerPcmBearingSource) return null

        return when (androidPcmEncoding) {
            AndroidAudioEncodings.ENCODING_PCM_8BIT -> 8
            AndroidAudioEncodings.ENCODING_PCM_16BIT -> 16
            AndroidAudioEncodings.ENCODING_PCM_24BIT_PACKED -> 24
            AndroidAudioEncodings.ENCODING_PCM_32BIT -> 32
            else -> null
        }
    }

    /**
     * Maps Media3 `C.ENCODING_PCM_*` values to source bit depth strictly for raw PCM /
     * FLAC extractor formats. Rejects Float32 (`C.ENCODING_PCM_FLOAT` == 4) and lossy
     * codecs so decoder output encoding is never reported as source bit depth.
     */
    fun inferSourceBitDepthFromMedia3Encoding(
        sampleMimeType: String?,
        media3PcmEncoding: Int
    ): Int? {
        if (media3PcmEncoding == AndroidAudioEncodings.ENCODING_PCM_FLOAT) {
            return null
        }
        val lower = sampleMimeType?.lowercase().orEmpty()
        val isIntegerPcmBearingSource = lower == "audio/raw" || lower == "audio/flac"
        if (!isIntegerPcmBearingSource) return null

        return when (media3PcmEncoding) {
            AndroidAudioEncodings.ENCODING_PCM_8BIT -> 8
            AndroidAudioEncodings.ENCODING_PCM_16BIT -> 16
            AndroidAudioEncodings.ENCODING_PCM_24BIT_PACKED,
            0x20000000, // Media3 C.ENCODING_PCM_24BIT
            0x50000000 -> 24 // Media3 C.ENCODING_PCM_24BIT_BIG_ENDIAN
            AndroidAudioEncodings.ENCODING_PCM_32BIT,
            0x30000000, // Media3 C.ENCODING_PCM_32BIT
            0x60000000 -> 32 // Media3 C.ENCODING_PCM_32BIT_BIG_ENDIAN
            else -> null
        }
    }
}
