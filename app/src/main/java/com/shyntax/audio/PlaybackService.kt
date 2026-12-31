package com.shyntax.audio

import android.content.Context
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionError
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture

/**
 * Full [MediaLibraryService] backing SHYNTAX AUDIO playback, Android Auto / Wear OS /
 * Bluetooth AVRCP 1.6 library browsing, Rust DSP, Anti-Pop ramp, Android 14+ USB DAC
 * Bit-Perfect negotiation, and home-screen widget updates.
 */
@UnstableApi
class PlaybackService : MediaLibraryService() {
    private var mediaLibrarySession: MediaLibrarySession? = null
    private var audioEffectsController: AudioEffectsController? = null
    private var dspCoordinator: DspEngineCoordinator? = null
    private var resamplerProcessor: ShyntaxResamplerProcessor? = null
    private var rustDspProcessor: RustDspAudioProcessor? = null
    private var antiPopRampProcessor: AntiPopRampProcessor? = null

    override fun onCreate() {
        super.onCreate()
        AudioOutputMonitor.start(this)
        AntiPopRampSettingsStore.load(this)
        ProDspController.initialize(this)
        AAudioExclusiveController.initialize(this)
        val initialSettings = AudioEffectSettingsStore.load(this)
        val initialLimiter = AudioEffectSettingsStore.loadLimiterEnabled(this)
        BitPerfectSettingsStore.migrateLegacy(this)
        val playback = PlaybackSettings.load(this)

        val effects = AudioEffectsController(initialSettings)
        val coordinator = DspEngineCoordinator(
            effectsController = effects,
            initialMode = playback.dspMode,
            initialSettings = initialSettings,
            initialLimiterEnabled = initialLimiter,
            initialResamplerSettings = playback.resampler
        )
        BitPerfectUsbController.updatePlaybackParameters(playback.speed, playback.pitch)
        BitPerfectUsbController.initialize(this)
        val resampler = ShyntaxResamplerProcessor(this, coordinator)
        val rustProcessor = RustDspAudioProcessor(coordinator)
        val antiPop = AntiPopRampProcessor()

        audioEffectsController = effects
        dspCoordinator = coordinator
        resamplerProcessor = resampler
        rustDspProcessor = rustProcessor
        antiPopRampProcessor = antiPop
        AudioEffectsBridge.attachController(effects)
        AudioEffectsBridge.attachCoordinator(coordinator)

        val renderersFactory = object : DefaultRenderersFactory(this) {
            init {
                // Use FFmpeg when the Android platform decoder cannot handle a format such as ALAC.
                setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
                // Keep 24/32-bit sources in float PCM on the way to the output instead of
                // truncating everything to 16-bit; devices that cannot take float fall back safely.
                setEnableAudioFloatOutput(true)
            }
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioOutputPlaybackParams: Boolean
            ): AudioSink {
                val limiterProcessor = ShyntaxLimiterProcessor(context) { coordinator.shouldRunLegacyLimiter() }
                val analyzerProcessor = ShyntaxAnalyzerProcessor()
                val dspPipeline = listOf(
                    resampler,
                    rustProcessor,
                    limiterProcessor,
                    analyzerProcessor,
                    antiPop
                )
                val defaultSink = DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(enableFloatOutput)
                    .setAudioTrackProvider(
                        ObservingAudioTrackProvider(
                            prepareAudioTrack = { cfg, attrs ->
                                BitPerfectUsbController.prepareBeforeAudioTrack(this@PlaybackService, cfg, attrs)
                            }
                        )
                    )
                    // setAudioProcessors() would wrap these in DefaultAudioProcessorChain, whose
                    // raw Sonic/SilenceSkipping throw on Float32. The app chain guards them so the
                    // patched DefaultAudioSink can run this chain for high-res float streams too.
                    .setAudioProcessorChain(
                        ShyntaxAudioProcessorChain(
                            dspPipeline + BitPerfectOutputFormatProcessor()
                        )
                    )
                    .build()
                return ShyntaxAAudioExclusiveSink(
                    delegateSink = defaultSink,
                    dspProcessors = dspPipeline
                )
            }
        }
        // Media3 1.5.1 ships no AIFF/DSD/WavPack/APE extractors, so append Shyntax's own
        // lossless audiophile extractors alongside the stock Media3 extractors.
        val extractorsFactory = ExtractorsFactory {
            DefaultExtractorsFactory().createExtractors() + arrayOf(
                AiffExtractor(),
                DsdExtractor(),
                WavPackExtractor(),
                ApeExtractor()
            )
        }
        val mediaSourceFactory = DefaultMediaSourceFactory(this, extractorsFactory)
        val player = ExoPlayer.Builder(this, renderersFactory)
            .setMediaSourceFactory(mediaSourceFactory)
            .build().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(C.USAGE_MEDIA)
                        .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                        .build(),
                    true
                )
                setHandleAudioBecomingNoisy(true)
            }
        player.addAnalyticsListener(object : AnalyticsListener {
            override fun onAudioSessionIdChanged(eventTime: AnalyticsListener.EventTime, audioSessionId: Int) {
                AudioEffectSettingsStore.writeAudioSessionId(this@PlaybackService, audioSessionId)
                effects.updateSession(audioSessionId)
            }

            override fun onAudioTrackInitialized(
                eventTime: AnalyticsListener.EventTime,
                audioTrackConfig: AudioSink.AudioTrackConfig
            ) {
                AudioOutputMonitor.onAudioTrackLifecycleHint(expectingPlayback = true)
            }

            override fun onAudioTrackReleased(
                eventTime: AnalyticsListener.EventTime,
                audioTrackConfig: AudioSink.AudioTrackConfig
            ) {
                AudioOutputMonitor.onAudioTrackLifecycleHint(expectingPlayback = false)
            }
        })
        player.addListener(object : Player.Listener {
            override fun onTracksChanged(tracks: Tracks) {
                AudioOutputMonitor.updateLoadedPlayerTrack(player)
                pushWidgetUpdate(player)
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO &&
                    !ShyntaxFeatureSettingsStore.load(this@PlaybackService).gaplessPlayback
                ) {
                    antiPop.requestFadeOut()
                }
                AudioOutputMonitor.updateLoadedPlayerTrack(player)
                pushWidgetUpdate(player)
            }

            override fun onMediaMetadataChanged(mediaMetadata: androidx.media3.common.MediaMetadata) {
                pushWidgetUpdate(player)
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                AudioOutputMonitor.onAudioTrackLifecycleHint(expectingPlayback = isPlaying)
                if (GlobalEqController.isEnabled(this@PlaybackService)) {
                    GlobalEqController.sync(
                        context = this@PlaybackService,
                        settings = AudioEffectSettingsStore.load(this@PlaybackService),
                        limiterEnabled = AudioEffectSettingsStore.loadLimiterEnabled(this@PlaybackService),
                        shyntaxIsPlaying = isPlaying
                    )
                }
                pushWidgetUpdate(player)
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                val expectingPlayback =
                    (playbackState == Player.STATE_READY || playbackState == Player.STATE_BUFFERING) &&
                        (player.playWhenReady || player.isPlaying)
                AudioOutputMonitor.onAudioTrackLifecycleHint(expectingPlayback = expectingPlayback)
                if (playbackState == Player.STATE_IDLE) {
                    AudioOutputMonitor.clearLoadedPlayerTrack()
                }
            }
        })
        PlaybackWidgetBridge.onWidgetAction = { action ->
            if (player.mediaItemCount <= 0) {
                false
            } else {
                android.os.Handler(player.applicationLooper).post {
                    runCatching {
                        when (action) {
                            ShyntaxWidgetProvider.ACTION_WIDGET_PLAY_PAUSE -> {
                                if (player.isPlaying) {
                                    antiPop.requestFadeOut()
                                    player.pause()
                                } else {
                                    player.play()
                                }
                            }
                            ShyntaxWidgetProvider.ACTION_WIDGET_NEXT -> {
                                if (player.hasNextMediaItem()) player.seekToNextMediaItem()
                            }
                            ShyntaxWidgetProvider.ACTION_WIDGET_PREV -> {
                                if (player.hasPreviousMediaItem()) {
                                    player.seekToPreviousMediaItem()
                                } else {
                                    player.seekTo(0L)
                                }
                            }
                            ShyntaxWidgetProvider.ACTION_WIDGET_TOGGLE_FAVORITE -> {
                                val uriStr = player.currentMediaItem?.localConfiguration?.uri?.toString()
                                if (!uriStr.isNullOrBlank()) {
                                    val libPrefs = getSharedPreferences("shyntax_library", MODE_PRIVATE)
                                    val favs = libPrefs.getStringSet("favorites", emptySet()).orEmpty().toMutableSet()
                                    if (!favs.remove(uriStr)) favs.add(uriStr)
                                    libPrefs.edit().putStringSet("favorites", favs).apply()
                                    pushWidgetUpdate(player)
                                }
                            }
                        }
                    }
                }
                true
            }
        }
        val initialSessionId = player.audioSessionId.takeIf { it > 0 } ?: 0
        AudioEffectSettingsStore.writeAudioSessionId(this, initialSessionId)
        effects.updateSession(initialSessionId)

        val libraryCallback = object : MediaLibrarySession.Callback {
            override fun onGetLibraryRoot(
                session: MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                params: LibraryParams?
            ): ListenableFuture<LibraryResult<MediaItem>> {
                return Futures.immediateFuture(LibraryResult.ofItem(ShyntaxMediaLibraryTree.rootItem(), params))
            }

            override fun onGetChildren(
                session: MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                parentId: String,
                page: Int,
                pageSize: Int,
                params: LibraryParams?
            ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
                val tracks = ShyntaxMediaLibraryTree.loadTracks(this@PlaybackService)
                val favs = ShyntaxMediaLibraryTree.loadFavoriteUris(this@PlaybackService)
                val playlists = ShyntaxMediaLibraryTree.loadPlaylists(this@PlaybackService)
                val children = ShyntaxMediaLibraryTree.getChildren(parentId, tracks, favs, playlists, page, pageSize)
                return Futures.immediateFuture(LibraryResult.ofItemList(children, params))
            }

            override fun onGetItem(
                session: MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                mediaId: String
            ): ListenableFuture<LibraryResult<MediaItem>> {
                val tracks = ShyntaxMediaLibraryTree.loadTracks(this@PlaybackService)
                val item = ShyntaxMediaLibraryTree.getItem(mediaId, tracks)
                return if (item != null) {
                    Futures.immediateFuture(LibraryResult.ofItem(item, null))
                } else {
                    Futures.immediateFuture(LibraryResult.ofError(SessionError.ERROR_BAD_VALUE))
                }
            }

            override fun onSearch(
                session: MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                query: String,
                params: LibraryParams?
            ): ListenableFuture<LibraryResult<Void>> {
                val tracks = ShyntaxMediaLibraryTree.loadTracks(this@PlaybackService)
                val count = ShyntaxMediaLibraryTree.search(query, tracks).size
                session.notifySearchResultChanged(browser, query, count, params)
                return Futures.immediateFuture(LibraryResult.ofVoid(params))
            }

            override fun onGetSearchResult(
                session: MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                query: String,
                page: Int,
                pageSize: Int,
                params: LibraryParams?
            ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
                val tracks = ShyntaxMediaLibraryTree.loadTracks(this@PlaybackService)
                val items = ShyntaxMediaLibraryTree.search(query, tracks, page, pageSize)
                return Futures.immediateFuture(LibraryResult.ofItemList(items, params))
            }

            override fun onAddMediaItems(
                mediaSession: MediaSession,
                controller: MediaSession.ControllerInfo,
                mediaItems: MutableList<MediaItem>
            ): ListenableFuture<MutableList<MediaItem>> {
                val tracks = ShyntaxMediaLibraryTree.loadTracks(this@PlaybackService)
                val resolved = ShyntaxMediaLibraryTree.resolvePlayableItems(mediaItems, tracks).toMutableList()
                return Futures.immediateFuture(resolved)
            }
        }
        mediaLibrarySession = MediaLibrarySession.Builder(this, player, libraryCallback).build()
    }

    private fun pushWidgetUpdate(player: Player) {
        val meta = player.currentMediaItem?.mediaMetadata
        val uriStr = player.currentMediaItem?.localConfiguration?.uri?.toString() ?: ""
        val favs = getSharedPreferences("shyntax_library", MODE_PRIVATE)
            .getStringSet("favorites", emptySet()).orEmpty()
        val loaded = AudioOutputMonitor.loadedPlayerTrack
        val badge = buildString {
            val mime = loaded?.sampleMimeType?.trim()?.lowercase(java.util.Locale.US).orEmpty()
            val shortCodec = when {
                mime.contains("flac") -> "FLAC"
                mime.contains("alac") -> "ALAC"
                mime.contains("wavpack") -> "WV"
                mime.contains("ape") -> "APE"
                mime.contains("dsd") -> "DSD"
                mime.contains("opus") -> "OPUS"
                mime.contains("vorbis") -> "OGG"
                mime.contains("mpeg") || mime.contains("mp3") -> "MP3"
                mime.contains("mp4a") || mime.contains("aac") -> "AAC"
                mime.contains("raw") || mime.contains("wav") -> "PCM"
                mime.contains("aiff") -> "AIFF"
                mime.contains("/") -> mime.substringAfter('/').uppercase(java.util.Locale.US)
                else -> ""
            }
            if (shortCodec.isNotEmpty()) append(shortCodec)
            val depth = loaded?.sourceBitDepth
            val sr = loaded?.sampleRateHz
            if (depth != null && depth > 0 && sr != null && sr > 0) {
                if (isNotEmpty()) append(" ")
                append("$depth/${sr / 1000}")
            } else if (sr != null && sr > 0) {
                if (isNotEmpty()) append(" ")
                append(AudioCapabilityFormatter.formatRateHz(sr))
            }
        }
        val state = ShyntaxWidgetState(
            title = meta?.title?.toString() ?: "",
            artist = meta?.artist?.toString() ?: "",
            isPlaying = player.isPlaying,
            formatBadge = badge,
            isFavorite = uriStr.isNotEmpty() && uriStr in favs,
            trackUri = uriStr
        )
        ShyntaxWidgetProvider.updateAllWidgets(this, state)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? =
        mediaLibrarySession

    override fun onDestroy() {
        PlaybackWidgetBridge.onWidgetAction = null
        BitPerfectUsbController.clearActivePreferredMixer(this)
        AudioOutputMonitor.detachServiceResources()
        AudioOutputMonitor.stop()
        dspCoordinator?.let { coordinator ->
            AudioEffectsBridge.detachCoordinator(coordinator)
        }
        dspCoordinator = null
        audioEffectsController?.let { effects ->
            AudioEffectsBridge.detachController(effects)
            effects.release()
        }
        audioEffectsController = null
        AudioEffectSettingsStore.clearAudioSessionId(this)
        mediaLibrarySession?.run {
            player.release()
            release()
        }
        mediaLibrarySession = null
        resamplerProcessor?.release()
        resamplerProcessor = null
        rustDspProcessor?.release()
        rustDspProcessor = null
        antiPopRampProcessor = null
        super.onDestroy()
    }
}
