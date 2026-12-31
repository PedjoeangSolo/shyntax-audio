package com.shyntax.audio

import android.content.Context
import android.content.Intent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * Persistent user settings for Scrobbling (Pano Scrobbler / Last.fm broadcast + ListenBrainz API).
 */
data class ScrobbleSettings(
    val broadcastEnabled: Boolean = false,
    val listenBrainzEnabled: Boolean = false,
    val listenBrainzToken: String = "",
    val thresholdPercent: Int = 50
) {
    fun sanitized(): ScrobbleSettings = copy(
        listenBrainzToken = listenBrainzToken.trim(),
        thresholdPercent = thresholdPercent.coerceIn(30, 90)
    )
}

data class PendingScrobble(
    val title: String,
    val artist: String,
    val album: String,
    val durationMs: Long,
    val listenedAtSec: Long
)

data class ScrobbleStatusSnapshot(
    val lastScrobbledSummary: String = "",
    val pendingQueueCount: Int = 0,
    val lastError: String? = null
)

/**
 * Pure-JVM scrobble eligibility rules & ListenBrainz API v1 JSON payload builder.
 */
object ScrobbleLogic {
    const val MIN_SCROBBLE_DURATION_MS = 30_000L
    const val MAX_THRESHOLD_TIME_MS = 240_000L // 4 minutes per Last.fm / ListenBrainz spec
    const val MAX_OFFLINE_QUEUE = 50

    /**
     * Standard Last.fm / ListenBrainz scrobble threshold:
     * track must be >= 30s and played >= `thresholdPercent%` OR >= 4 minutes.
     */
    fun shouldScrobble(playedMs: Long, durationMs: Long, thresholdPercent: Int = 50): Boolean {
        if (durationMs < MIN_SCROBBLE_DURATION_MS || playedMs <= 0L) return false
        val pct = thresholdPercent.coerceIn(30, 90)
        val requiredMs = minOf((durationMs * pct) / 100L, MAX_THRESHOLD_TIME_MS)
        return playedMs >= requiredMs
    }

    /**
     * Builds a valid ListenBrainz v1 `/1/submit-listens` JSON payload for either
     * `"playing_now"` or `"single"` listen submission.
     */
    fun buildListenBrainzPayload(
        listenType: String,
        title: String,
        artist: String,
        album: String,
        durationMs: Long,
        listenedAtSec: Long? = null
    ): String {
        val additional = JSONObject()
            .put("media_player", "Shyntax Audio")
            .put("submission_client", "Shyntax Audio Android")
        if (durationMs > 0L) {
            additional.put("duration_ms", durationMs)
        }
        val trackMeta = JSONObject()
            .put("artist_name", artist.ifBlank { "Unknown Artist" })
            .put("track_name", title.ifBlank { "Unknown Track" })
            .put("additional_info", additional)
        if (album.isNotBlank()) {
            trackMeta.put("release_name", album)
        }
        val entry = JSONObject().put("track_metadata", trackMeta)
        if (listenType == "single" && listenedAtSec != null) {
            entry.put("listened_at", listenedAtSec)
        }
        return JSONObject()
            .put("listen_type", listenType)
            .put("payload", JSONArray().put(entry))
            .toString()
    }
}

object ScrobbleSettingsStore {
    const val PREFS = "shyntax_scrobble"
    private const val KEY_BROADCAST = "broadcast_enabled"
    private const val KEY_LB_ENABLED = "lb_enabled"
    private const val KEY_LB_TOKEN = "lb_token"
    private const val KEY_THRESHOLD = "threshold_pct"
    private const val KEY_QUEUE = "offline_queue_v1"

    fun load(context: Context): ScrobbleSettings {
        val p = (context.applicationContext ?: context).getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return ScrobbleSettings(
            broadcastEnabled = p.getBoolean(KEY_BROADCAST, false),
            listenBrainzEnabled = p.getBoolean(KEY_LB_ENABLED, false),
            listenBrainzToken = p.getString(KEY_LB_TOKEN, "") ?: "",
            thresholdPercent = p.getInt(KEY_THRESHOLD, 50)
        ).sanitized()
    }

    fun save(context: Context, settings: ScrobbleSettings) {
        val s = settings.sanitized()
        (context.applicationContext ?: context).getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_BROADCAST, s.broadcastEnabled)
            .putBoolean(KEY_LB_ENABLED, s.listenBrainzEnabled)
            .putString(KEY_LB_TOKEN, s.listenBrainzToken)
            .putInt(KEY_THRESHOLD, s.thresholdPercent)
            .apply()
    }

    fun loadQueue(context: Context): MutableList<PendingScrobble> {
        val raw = (context.applicationContext ?: context)
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_QUEUE, null) ?: return mutableListOf()
        val list = mutableListOf<PendingScrobble>()
        runCatching {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                list.add(
                    PendingScrobble(
                        title = o.optString("title", ""),
                        artist = o.optString("artist", ""),
                        album = o.optString("album", ""),
                        durationMs = o.optLong("durationMs", 0L),
                        listenedAtSec = o.optLong("listenedAtSec", 0L)
                    )
                )
            }
        }
        return list
    }

    fun saveQueue(context: Context, queue: List<PendingScrobble>) {
        val capped = queue.takeLast(ScrobbleLogic.MAX_OFFLINE_QUEUE)
        val arr = JSONArray()
        capped.forEach { item ->
            arr.put(
                JSONObject()
                    .put("title", item.title)
                    .put("artist", item.artist)
                    .put("album", item.album)
                    .put("durationMs", item.durationMs)
                    .put("listenedAtSec", item.listenedAtSec)
            )
        }
        (context.applicationContext ?: context)
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_QUEUE, arr.toString())
            .apply()
    }
}

/**
 * Coordinates Pano Scrobbler / Last.fm Android broadcasts and ListenBrainz HTTPS submissions
 * with offline queue persistence and duplicate-scrobble protection per playback session.
 */
object ScrobbleManager {
    private const val ACTION_SLS_STATE = "com.adam.aslfms.notify.playstatechanged"
    private const val ACTION_META_CHANGED = "com.android.music.metachanged"
    private const val ACTION_PLAYSTATE_CHANGED = "com.android.music.playstatechanged"
    private const val LISTENBRAINZ_ENDPOINT = "https://api.listenbrainz.org/1/submit-listens"

    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "shyntax-scrobble").apply { isDaemon = true }
    }

    private var activeTrackKey: String = ""
    private var activeStartEpochSec: Long = 0L
    private var accumulatedPlayMs: Long = 0L
    private var lastTickMs: Long = 0L
    private var scrobbledCurrent: Boolean = false

    var status by mutableStateOf(ScrobbleStatusSnapshot())
        private set

    fun onTrackStarted(
        context: Context,
        trackKey: String,
        title: String,
        artist: String,
        album: String,
        durationMs: Long
    ) {
        if (trackKey.isBlank() || title.isBlank()) return
        val settings = ScrobbleSettingsStore.load(context)
        activeTrackKey = trackKey
        activeStartEpochSec = System.currentTimeMillis() / 1000L
        accumulatedPlayMs = 0L
        lastTickMs = System.currentTimeMillis()
        scrobbledCurrent = false

        if (settings.broadcastEnabled) {
            sendBroadcasts(context, title, artist, album, durationMs, playing = true, slsState = 0, positionMs = 0L)
        }
        if (settings.listenBrainzEnabled && settings.listenBrainzToken.isNotBlank()) {
            val payload = ScrobbleLogic.buildListenBrainzPayload(
                listenType = "playing_now",
                title = title,
                artist = artist,
                album = album,
                durationMs = durationMs
            )
            ioExecutor.execute {
                postListenBrainz(settings.listenBrainzToken, payload)
                flushOfflineQueueInternal(context, settings.listenBrainzToken)
            }
        }
    }

    fun onPlayStateChanged(
        context: Context,
        title: String,
        artist: String,
        album: String,
        durationMs: Long,
        positionMs: Long,
        isPlaying: Boolean
    ) {
        lastTickMs = System.currentTimeMillis()
        val settings = ScrobbleSettingsStore.load(context)
        if (settings.broadcastEnabled && title.isNotBlank()) {
            val slsState = if (isPlaying) 1 else 2 // 1=RESUME, 2=PAUSE
            sendBroadcasts(context, title, artist, album, durationMs, playing = isPlaying, slsState = slsState, positionMs = positionMs)
        }
    }

    /**
     * Called periodically while playing to advance listening time and submit a scrobble once
     * the track passes the configured threshold (default 50% or 4 minutes).
     */
    fun onPlaybackTick(
        context: Context,
        trackKey: String,
        title: String,
        artist: String,
        album: String,
        durationMs: Long,
        positionMs: Long,
        isPlaying: Boolean
    ) {
        if (!isPlaying || trackKey.isBlank() || title.isBlank()) {
            lastTickMs = System.currentTimeMillis()
            return
        }
        if (trackKey != activeTrackKey) {
            onTrackStarted(context, trackKey, title, artist, album, durationMs)
            return
        }
        val now = System.currentTimeMillis()
        val delta = (now - lastTickMs).coerceIn(0L, 2_000L)
        lastTickMs = now
        accumulatedPlayMs += delta

        if (scrobbledCurrent) return
        val settings = ScrobbleSettingsStore.load(context)
        if (!settings.broadcastEnabled && !settings.listenBrainzEnabled) return

        val effectivePlayedMs = maxOf(accumulatedPlayMs, positionMs)
        if (!ScrobbleLogic.shouldScrobble(effectivePlayedMs, durationMs, settings.thresholdPercent)) {
            return
        }
        scrobbledCurrent = true

        if (settings.broadcastEnabled) {
            sendBroadcasts(context, title, artist, album, durationMs, playing = false, slsState = 3, positionMs = positionMs)
        }

        val summary = "$artist — $title"
        if (settings.listenBrainzEnabled && settings.listenBrainzToken.isNotBlank()) {
            val item = PendingScrobble(title, artist, album, durationMs, activeStartEpochSec)
            ioExecutor.execute {
                val payload = ScrobbleLogic.buildListenBrainzPayload(
                    listenType = "single",
                    title = item.title,
                    artist = item.artist,
                    album = item.album,
                    durationMs = item.durationMs,
                    listenedAtSec = item.listenedAtSec
                )
                val ok = postListenBrainz(settings.listenBrainzToken, payload)
                if (ok) {
                    flushOfflineQueueInternal(context, settings.listenBrainzToken)
                    val remaining = ScrobbleSettingsStore.loadQueue(context).size
                    status = ScrobbleStatusSnapshot(
                        lastScrobbledSummary = "$summary (ListenBrainz)",
                        pendingQueueCount = remaining,
                        lastError = null
                    )
                } else {
                    val queue = ScrobbleSettingsStore.loadQueue(context)
                    queue.add(item)
                    ScrobbleSettingsStore.saveQueue(context, queue)
                    status = ScrobbleStatusSnapshot(
                        lastScrobbledSummary = status.lastScrobbledSummary,
                        pendingQueueCount = queue.size,
                        lastError = "Offline — disimpan ke antrean ListenBrainz (${queue.size})"
                    )
                }
            }
        } else if (settings.broadcastEnabled) {
            status = status.copy(
                lastScrobbledSummary = "$summary (Broadcast Pano/Last.fm)",
                lastError = null
            )
        }
    }

    private fun sendBroadcasts(
        context: Context,
        title: String,
        artist: String,
        album: String,
        durationMs: Long,
        playing: Boolean,
        slsState: Int,
        positionMs: Long
    ) {
        val appCtx = context.applicationContext ?: context
        val durationSec = (durationMs / 1000L).toInt().coerceAtLeast(0)
        // 1. Simple Last.fm Scrobbler / Pano Scrobbler broadcast
        runCatching {
            val sls = Intent(ACTION_SLS_STATE).apply {
                putExtra("app-name", "SHYNTAX AUDIO")
                putExtra("app-package", appCtx.packageName)
                putExtra("state", slsState)
                putExtra("artist", artist)
                putExtra("album", album)
                putExtra("track", title)
                putExtra("duration", durationSec)
            }
            appCtx.sendBroadcast(sls)
        }
        // 2. Standard Android Music metachanged / playstatechanged broadcast
        val action = if (slsState == 0) ACTION_META_CHANGED else ACTION_PLAYSTATE_CHANGED
        runCatching {
            val legacy = Intent(action).apply {
                putExtra("artist", artist)
                putExtra("album", album)
                putExtra("track", title)
                putExtra("duration", durationMs)
                putExtra("position", positionMs)
                putExtra("playing", playing)
            }
            appCtx.sendBroadcast(legacy)
        }
    }

    private fun flushOfflineQueueInternal(context: Context, token: String) {
        val queue = ScrobbleSettingsStore.loadQueue(context)
        if (queue.isEmpty()) return
        val remaining = mutableListOf<PendingScrobble>()
        var stopped = false
        for (item in queue) {
            if (stopped) {
                remaining.add(item)
                continue
            }
            val payload = ScrobbleLogic.buildListenBrainzPayload(
                listenType = "single",
                title = item.title,
                artist = item.artist,
                album = item.album,
                durationMs = item.durationMs,
                listenedAtSec = item.listenedAtSec
            )
            if (!postListenBrainz(token, payload)) {
                remaining.add(item)
                stopped = true
            }
        }
        ScrobbleSettingsStore.saveQueue(context, remaining)
    }

    private fun postListenBrainz(token: String, jsonBody: String): Boolean {
        return runCatching {
            val conn = (URL(LISTENBRAINZ_ENDPOINT).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 6_000
                readTimeout = 6_000
                doOutput = true
                setRequestProperty("Authorization", "Token $token")
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("User-Agent", "ShyntaxAudio/2.0-beta.12 (Android)")
            }
            try {
                conn.outputStream.use { it.write(jsonBody.toByteArray(Charsets.UTF_8)) }
                conn.responseCode in 200..299
            } finally {
                conn.disconnect()
            }
        }.getOrDefault(false)
    }
}
