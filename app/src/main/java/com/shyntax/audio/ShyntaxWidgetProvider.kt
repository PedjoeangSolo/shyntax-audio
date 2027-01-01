package com.shyntax.audio

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.view.View
import android.widget.RemoteViews

/**
 * Pure UI snapshot for the SHYNTAX AUDIO home-screen widget.
 */
data class ShyntaxWidgetState(
    val title: String = "",
    val artist: String = "",
    val isPlaying: Boolean = false,
    val formatBadge: String = "",
    val isFavorite: Boolean = false,
    val trackUri: String = ""
) {
    fun displayTitle(): String = title.trim().ifBlank { DEFAULT_TITLE }
    fun displayArtist(): String = artist.trim().ifBlank { DEFAULT_ARTIST }
    fun displayBadge(): String = formatBadge.trim()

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
    private const val KEY_FORMAT_BADGE = "format_badge"
    private const val KEY_IS_FAVORITE = "is_favorite"
    private const val KEY_TRACK_URI = "track_uri"

    fun save(context: Context, state: ShyntaxWidgetState) {
        runCatching {
            (context.applicationContext ?: context)
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_TITLE, state.title)
                .putString(KEY_ARTIST, state.artist)
                .putBoolean(KEY_IS_PLAYING, state.isPlaying)
                .putString(KEY_FORMAT_BADGE, state.formatBadge)
                .putBoolean(KEY_IS_FAVORITE, state.isFavorite)
                .putString(KEY_TRACK_URI, state.trackUri)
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
                isPlaying = prefs.getBoolean(KEY_IS_PLAYING, false),
                formatBadge = prefs.getString(KEY_FORMAT_BADGE, "") ?: "",
                isFavorite = prefs.getBoolean(KEY_IS_FAVORITE, false),
                trackUri = prefs.getString(KEY_TRACK_URI, "") ?: ""
            )
        }.getOrDefault(ShyntaxWidgetState())
    }
}

/**
 * Lightweight in-process bridge decoupling [ShyntaxWidgetProvider] from Media3 `@UnstableApi`
 * types while letting an active [PlaybackService] handle Prev / Play-Pause / Next / Favorite directly.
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
 * Displays album cover thumbnail, title, artist, audio format badge (e.g. FLAC 24/96),
 * favorite toggle, and Prev / Play-Pause / Next controls.
 */
class ShyntaxWidgetProvider : AppWidgetProvider() {
    override fun onReceive(context: Context, intent: Intent) {
        when (val action = intent.action) {
            ACTION_WIDGET_PLAY_PAUSE,
            ACTION_WIDGET_NEXT,
            ACTION_WIDGET_PREV,
            ACTION_WIDGET_TOGGLE_FAVORITE -> {
                val handled = PlaybackWidgetBridge.dispatch(action)
                if (!handled && action != ACTION_WIDGET_TOGGLE_FAVORITE) {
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
        val art = loadWidgetArtwork(context, state.trackUri)
        val views = buildRemoteViews(context, state, artwork = art)
        appWidgetIds.forEach { widgetId ->
            runCatching { appWidgetManager.updateAppWidget(widgetId, views) }
        }
    }

    companion object {
        const val ACTION_WIDGET_PLAY_PAUSE = "com.shyntax.audio.WIDGET_PLAY_PAUSE"
        const val ACTION_WIDGET_NEXT = "com.shyntax.audio.WIDGET_NEXT"
        const val ACTION_WIDGET_PREV = "com.shyntax.audio.WIDGET_PREV"
        const val ACTION_WIDGET_TOGGLE_FAVORITE = "com.shyntax.audio.WIDGET_TOGGLE_FAVORITE"

        fun loadWidgetArtwork(context: Context, trackUri: String, maxSizePx: Int = 160): Bitmap? {
            if (trackUri.isBlank()) return null
            val appCtx = context.applicationContext ?: context
            // 1) Manual custom cover first
            val manualBytes = runCatching {
                ManualCoverStore.readCoverBytes(appCtx, trackUri)
            }.getOrNull()
            if (manualBytes != null && manualBytes.isNotEmpty()) {
                return decodeScaledBitmap(manualBytes, maxSizePx)
            }
            // 2) Embedded picture via MediaMetadataRetriever
            return runCatching {
                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(appCtx, Uri.parse(trackUri))
                    val pic = retriever.embeddedPicture
                    if (pic != null && pic.isNotEmpty()) decodeScaledBitmap(pic, maxSizePx) else null
                } finally {
                    runCatching { retriever.release() }
                }
            }.getOrNull()
        }

        private fun decodeScaledBitmap(bytes: ByteArray, maxSizePx: Int): Bitmap? {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            val maxDim = maxOf(bounds.outWidth, bounds.outHeight)
            if (maxDim <= 0) return null
            var sample = 1
            while (maxDim / (sample * 2) >= maxSizePx) sample *= 2
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
            return if (decoded.width > maxSizePx || decoded.height > maxSizePx) {
                val scale = maxSizePx.toFloat() / maxOf(decoded.width, decoded.height).toFloat()
                Bitmap.createScaledBitmap(
                    decoded,
                    (decoded.width * scale).toInt().coerceAtLeast(1),
                    (decoded.height * scale).toInt().coerceAtLeast(1),
                    true
                )
            } else {
                decoded
            }
        }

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
                val resolvedArt = artwork ?: loadWidgetArtwork(appCtx, state.trackUri)
                val views = buildRemoteViews(appCtx, state, resolvedArt)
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
            val badge = state.displayBadge()
            if (badge.isNotEmpty()) {
                views.setTextViewText(R.id.widget_badge, badge)
                views.setViewVisibility(R.id.widget_badge, View.VISIBLE)
            } else {
                views.setViewVisibility(R.id.widget_badge, View.GONE)
            }
            views.setImageViewResource(
                R.id.widget_favorite,
                if (state.isFavorite) {
                    android.R.drawable.btn_star_big_on
                } else {
                    android.R.drawable.btn_star_big_off
                }
            )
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
            views.setOnClickPendingIntent(R.id.widget_favorite, actionPendingIntent(context, ACTION_WIDGET_TOGGLE_FAVORITE, 104))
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
