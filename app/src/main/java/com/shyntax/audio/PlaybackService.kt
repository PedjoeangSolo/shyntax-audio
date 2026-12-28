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
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService

@UnstableApi
class PlaybackService : MediaSessionService() {
    private var mediaSession: MediaSession? = null
    private var audioEffectsController: AudioEffectsController? = null
    private var dspCoordinator: DspEngineCoordinator? = null
    private var resamplerProcessor: ShyntaxResamplerProcessor? = null
    private var rustDspProcessor: RustDspAudioProcessor? = null

    override fun onCreate() {
        super.onCreate()
        AudioOutputMonitor.start(this)
        val initialSettings = AudioEffectSettingsStore.load(this)
        val initialLimiter = AudioEffectSettingsStore.loadLimiterEnabled(this)
        val initialMode = AudioEffectSettingsStore.loadDspMode(this)
        val initialResampler = ResamplerSettingsStore.load(this)

        val effects = AudioEffectsController(initialSettings)
        val coordinator = DspEngineCoordinator(
            effectsController = effects,
            initialMode = initialMode,
            initialSettings = initialSettings,
            initialLimiterEnabled = initialLimiter,
            initialResamplerSettings = initialResampler
        )
        val playbackPrefs = getSharedPreferences("shyntax_playback", MODE_PRIVATE)
        val initialSpeed = playbackPrefs.getFloat("speed", 1f).coerceIn(0.5f, 2f)
        val initialPitch = playbackPrefs.getInt("pitch", 0).coerceIn(-12, 12)
        BitPerfectUsbController.updatePlaybackParameters(initialSpeed, initialPitch)
        BitPerfectUsbController.initialize(this)
        val resampler = ShyntaxResamplerProcessor(this, coordinator)
        val rustProcessor = RustDspAudioProcessor(coordinator)

        audioEffectsController = effects
        dspCoordinator = coordinator
        resamplerProcessor = resampler
        rustDspProcessor = rustProcessor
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
                return DefaultAudioSink.Builder(context)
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
                            listOf(
                                resampler,
                                rustProcessor,
                                ShyntaxLimiterProcessor(context) { coordinator.shouldRunLegacyLimiter() },
                                ShyntaxAnalyzerProcessor(),
                                BitPerfectOutputFormatProcessor()
                            )
                        )
                    )
                    .build()
            }
        }
        // Media3 1.5.1 ships no AIFF extractor, so append the app's own AiffExtractor to the
        // default extractors; every other format keeps using the stock Media3 extractors.
        val extractorsFactory = ExtractorsFactory {
            DefaultExtractorsFactory().createExtractors() + AiffExtractor()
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
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                AudioOutputMonitor.updateLoadedPlayerTrack(player)
                pushWidgetUpdate(player)
            }

            override fun onMediaMetadataChanged(mediaMetadata: androidx.media3.common.MediaMetadata) {
                pushWidgetUpdate(player)
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                AudioOutputMonitor.onAudioTrackLifecycleHint(expectingPlayback = isPlaying)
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
                                if (player.isPlaying) player.pause() else player.play()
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
                        }
                    }
                }
                true
            }
        }
        val initialSessionId = player.audioSessionId.takeIf { it > 0 } ?: 0
        AudioEffectSettingsStore.writeAudioSessionId(this, initialSessionId)
        effects.updateSession(initialSessionId)
        mediaSession = MediaSession.Builder(this, player).build()
    }

    private fun pushWidgetUpdate(player: Player) {
        val meta = player.currentMediaItem?.mediaMetadata
        val state = ShyntaxWidgetState(
            title = meta?.title?.toString() ?: "",
            artist = meta?.artist?.toString() ?: "",
            isPlaying = player.isPlaying
        )
        ShyntaxWidgetProvider.updateAllWidgets(this, state)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = mediaSession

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
        mediaSession?.run {
            player.release()
            release()
        }
        mediaSession = null
        resamplerProcessor?.release()
        resamplerProcessor = null
        rustDspProcessor?.release()
        rustDspProcessor = null
        super.onDestroy()
    }
}
