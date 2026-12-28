package com.shyntax.audio

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.widget.RemoteViews

/**
 * Pure UI snapshot for the SHYNTAX AUDIO home-screen widget.
 */
data class ShyntaxWidgetState(
    val title: String = "",
    val artist: String = "",
    val isPlaying: Boolean = false
) {
    fun displayTitle(): String = title.trim().ifBlank { DEFAULT_TITLE }
    fun displayArtist(): String = artist.trim().ifBlank { DEFAULT_ARTIST }

    companion object {
        const val DEFAULT_TITLE = "SHYNTAX AUDIO"
        const val DEFAULT_ARTIST = "Ketuk untuk membuka pemutar"
    }
}

/**
 * Persists the last known widget metadata so newly placed widgets or launcher refreshes
 * show the current/last track immediately.
 */
object ShyntaxWidgetStore {
    const val PREFS = "shyntax_widget_state"
    private const val KEY_TITLE = "title"
    private const val KEY_ARTIST = "artist"
    private const val KEY_IS_PLAYING = "is_playing"

    fun save(context: Context, state: ShyntaxWidgetState) {
        runCatching {
            (context.applicationContext ?: context)
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_TITLE, state.title)
                .putString(KEY_ARTIST, state.artist)
                .putBoolean(KEY_IS_PLAYING, state.isPlaying)
                .apply()
        }
    }

    fun load(context: Context): ShyntaxWidgetState {
        return runCatching {
            val prefs = (context.applicationContext ?: context)
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            ShyntaxWidgetState(
                title = prefs.getString(KEY_TITLE, "") ?: "",
                artist = prefs.getString(KEY_ARTIST, "") ?: "",
                isPlaying = prefs.getBoolean(KEY_IS_PLAYING, false)
            )
        }.getOrDefault(ShyntaxWidgetState())
    }
}

/**
 * Lightweight in-process bridge decoupling [ShyntaxWidgetProvider] from Media3 `@UnstableApi`
 * types while letting an active [PlaybackService] handle Prev / Play-Pause / Next directly.
 */
object PlaybackWidgetBridge {
    @Volatile
    var onWidgetAction: ((String) -> Boolean)? = null

    fun dispatch(action: String): Boolean = runCatching {
        onWidgetAction?.invoke(action) == true
    }.getOrDefault(false)
}

/**
 * Black Ice Blue Android home-screen media widget for SHYNTAX AUDIO.
 */
class ShyntaxWidgetProvider : AppWidgetProvider() {
    override fun onReceive(context: Context, intent: Intent) {
        when (val action = intent.action) {
            ACTION_WIDGET_PLAY_PAUSE,
            ACTION_WIDGET_NEXT,
            ACTION_WIDGET_PREV -> {
                val handled = PlaybackWidgetBridge.dispatch(action)
                if (!handled) {
                    launchMainActivity(context)
                }
            }
        }
        super.onReceive(context, intent)
    }

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        val state = ShyntaxWidgetStore.load(context)
        val views = buildRemoteViews(context, state, artwork = null)
        appWidgetIds.forEach { widgetId ->
            runCatching { appWidgetManager.updateAppWidget(widgetId, views) }
        }
    }

    companion object {
        const val ACTION_WIDGET_PLAY_PAUSE = "com.shyntax.audio.WIDGET_PLAY_PAUSE"
        const val ACTION_WIDGET_NEXT = "com.shyntax.audio.WIDGET_NEXT"
        const val ACTION_WIDGET_PREV = "com.shyntax.audio.WIDGET_PREV"

        fun updateAllWidgets(
            context: Context,
            state: ShyntaxWidgetState,
            artwork: Bitmap? = null
        ) {
            val appCtx = context.applicationContext ?: context
            ShyntaxWidgetStore.save(appCtx, state)
            runCatching {
                val manager = AppWidgetManager.getInstance(appCtx) ?: return
                val ids = manager.getAppWidgetIds(
                    ComponentName(appCtx, ShyntaxWidgetProvider::class.java)
                )
                if (ids.isEmpty()) return
                val views = buildRemoteViews(appCtx, state, artwork)
                ids.forEach { id ->
                    runCatching { manager.updateAppWidget(id, views) }
                }
            }
        }

        private fun buildRemoteViews(
            context: Context,
            state: ShyntaxWidgetState,
            artwork: Bitmap?
        ): RemoteViews {
            val views = RemoteViews(context.packageName, R.layout.widget_shyntax_player)
            views.setTextViewText(R.id.widget_title, state.displayTitle())
            views.setTextViewText(R.id.widget_artist, state.displayArtist())
            views.setImageViewResource(
                R.id.widget_play_pause,
                if (state.isPlaying) {
                    android.R.drawable.ic_media_pause
                } else {
                    android.R.drawable.ic_media_play
                }
            )
            if (artwork != null && !artwork.isRecycled) {
                views.setImageViewBitmap(R.id.widget_art, artwork)
            } else {
                views.setImageViewResource(R.id.widget_art, R.mipmap.ic_launcher)
            }

            val openIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            val openPending = PendingIntent.getActivity(
                context,
                100,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widget_root, openPending)
            views.setOnClickPendingIntent(R.id.widget_prev, actionPendingIntent(context, ACTION_WIDGET_PREV, 101))
            views.setOnClickPendingIntent(R.id.widget_play_pause, actionPendingIntent(context, ACTION_WIDGET_PLAY_PAUSE, 102))
            views.setOnClickPendingIntent(R.id.widget_next, actionPendingIntent(context, ACTION_WIDGET_NEXT, 103))
            return views
        }

        private fun actionPendingIntent(
            context: Context,
            action: String,
            requestCode: Int
        ): PendingIntent {
            val intent = Intent(context, ShyntaxWidgetProvider::class.java).apply {
                this.action = action
            }
            return PendingIntent.getBroadcast(
                context,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        private fun launchMainActivity(context: Context) {
            runCatching {
                val launch = Intent(context, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                }
                context.startActivity(launch)
            }
        }
    }
}
