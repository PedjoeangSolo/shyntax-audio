package com.shyntax.audio

import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import android.content.Context
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService

@UnstableApi
class PlaybackService : MediaSessionService() {
    private var mediaSession: MediaSession? = null
    private var audioEffectsController: AudioEffectsController? = null

    override fun onCreate() {
        super.onCreate()
        val effects = AudioEffectsController(AudioEffectSettingsStore.load(this))
        audioEffectsController = effects
        AudioEffectsBridge.attachController(effects)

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
                AudioEffectSettingsStore.writeAudioSessionId(this@PlaybackService, audioSessionId)
                effects.updateSession(audioSessionId)
            }
        })
        val initialSessionId = player.audioSessionId.takeIf { it > 0 } ?: 0
        AudioEffectSettingsStore.writeAudioSessionId(this, initialSessionId)
        effects.updateSession(initialSessionId)
        mediaSession = MediaSession.Builder(this, player).build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = mediaSession

    override fun onDestroy() {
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
        super.onDestroy()
    }
}
