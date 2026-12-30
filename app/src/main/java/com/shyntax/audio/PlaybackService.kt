package com.shyntax.audio

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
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
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onCreate() {
        super.onCreate()
        KotlinProDspController.initialize(this)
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
                    .setAudioProcessors(
                        arrayOf(
                            ShyntaxResamplerProcessor(context),
                            ShyntaxParametricDspProcessor(),
                            ShyntaxLimiterProcessor(context),
                            ShyntaxAnalyzerProcessor()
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
                getSharedPreferences("shyntax_audio", MODE_PRIVATE).edit()
                    .putInt("audio_session_id", audioSessionId).apply()
            }
        })
        if (player.audioSessionId > 0) {
            getSharedPreferences("shyntax_audio", MODE_PRIVATE).edit()
                .putInt("audio_session_id", player.audioSessionId).apply()
        }
        PlaybackWidgetBridge.onWidgetAction = { action ->
            val currentSession = mediaSession
            if (currentSession == null) {
                false
            } else {
                mainHandler.post {
                    val p = currentSession.player
                    when (action) {
                        ShyntaxWidgetProvider.ACTION_WIDGET_PLAY_PAUSE -> {
                            if (p.isPlaying) p.pause() else if (p.mediaItemCount > 0) p.play()
                        }
                        ShyntaxWidgetProvider.ACTION_WIDGET_NEXT -> {
                            if (p.hasNextMediaItem()) p.seekToNextMediaItem()
                        }
                        ShyntaxWidgetProvider.ACTION_WIDGET_PREV -> {
                            if (p.hasPreviousMediaItem()) p.seekToPreviousMediaItem()
                        }
                    }
                }
                true
            }
        }
        mediaSession = MediaSession.Builder(this, player).build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = mediaSession

    override fun onDestroy() {
        PlaybackWidgetBridge.onWidgetAction = null
        mediaSession?.run {
            player.release()
            release()
        }
        mediaSession = null
        super.onDestroy()
    }
}
