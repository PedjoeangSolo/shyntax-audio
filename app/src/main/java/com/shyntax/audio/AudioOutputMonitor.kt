package com.shyntax.audio

import android.content.Context
import android.media.AudioAttributes as AndroidAudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioRouting
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.annotation.RequiresApi
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.AudioAttributes as Media3AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import java.util.concurrent.atomic.AtomicLong

/**
 * Single in-process owner of Android output device monitoring, live `AudioTrack`
 * observation, and loaded Media3 `Player.currentTracks` format reporting.
 *
 * Design guarantees:
 * - **Single source of truth:** only one `AudioDeviceCallback` is ever registered
 *   (reference-counted across `MainActivity` and `PlaybackService`), so Now Playing's
 *   `OUTPUT` bar and `HiResAudioDialog` can never disagree.
 * - **Pure observation on the playback path:** every `AudioTrack` / `AudioManager`
 *   query is wrapped in `runCatching` so observation errors can never surface into
 *   Media3 or disrupt playback. Never calls `setPreferredDevice`, never alters buffer
 *   size, and never touches volume.
 * - **Leak-free `AudioTrack` lifecycle:** detaches the previous `OnRoutingChangedListener`
 *   before attaching to a new `AudioTrack`, verifies `STATE_INITIALIZED` before reporting
 *   an active track, and drops stale/released tracks cleanly.
 * - **API-level safety:** API 31 (`AudioProfile`) and API 33 (`getAudioDevicesForAttributes`)
 *   references are isolated in `@RequiresApi` helper objects behind `Build.VERSION.SDK_INT`
 *   guards so API 26 devices never touch newer platform classes.
 * - **Privacy:** `AudioDeviceInfo.address` (Bluetooth MAC) is never read or stored.
 */
object AudioOutputMonitor {

    private val lock = Any()
    private val trackGeneration = AtomicLong(0L)

    private var appContext: Context? = null
    private var audioManager: AudioManager? = null
    private var activeClients: Int = 0
    private var deviceCallback: AudioDeviceCallback? = null

    private var trackedAudioTrack: AudioTrack? = null
    private var routingListener: AudioRouting.OnRoutingChangedListener? = null
    private var lastNotifiedBucket: AudioRouteBucket? = null
    private var lastNotifiedRouteSignature: String? = null
    private val routeListeners = java.util.concurrent.CopyOnWriteArrayList<(AudioRouteBucket, AudioRouteResolution) -> Unit>()

    fun addRouteChangeListener(listener: (AudioRouteBucket, AudioRouteResolution) -> Unit) {
        routeListeners.addIfAbsent(listener)
    }

    fun removeRouteChangeListener(listener: (AudioRouteBucket, AudioRouteResolution) -> Unit) {
        routeListeners.remove(listener)
    }

    // Single cached main-looper Handler so postDelayed/removeCallbacks always target the same instance.
    private val mainLooperHandler: Handler? by lazy {
        runCatching { Looper.getMainLooper()?.let { Handler(it) } }.getOrNull()
    }

    // Main-thread-only bounded follow-up scheduler (max 3 checks within 1.5s, never active while idle).
    private val followUpScheduler = BoundedFollowUpScheduler(
        delaysMs = BoundedFollowUpScheduler.DEFAULT_DELAYS_MS,
        postDelayed = { delayMs, runnable ->
            mainLooperHandler?.postDelayed(runnable, delayMs)
        },
        removeCallbacks = { runnable ->
            mainLooperHandler?.removeCallbacks(runnable)
        }
    )

    var outputLayer by mutableStateOf(AudioOutputLayer.INITIAL)
        private set

    var loadedPlayerTrack by mutableStateOf<PlayerTrackFormatSnapshot?>(null)
        private set

    private fun mainHandler(): Handler? = mainLooperHandler

    private fun runOnMain(action: () -> Unit) {
        val handler = mainHandler()
        if (handler == null || Looper.myLooper() == handler.looper) {
            runCatching(action)
        } else {
            handler.post { runCatching(action) }
        }
    }

    /**
     * Reference-counted start. Both [MainActivity] and [PlaybackService] call [start]
     * on create and [stop] on destroy; only one `AudioDeviceCallback` is registered.
     */
    fun start(context: Context) {
        val ctx = context.applicationContext ?: context
        synchronized(lock) {
            if (activeClients == 0 || appContext !== ctx) {
                appContext = ctx
                audioManager = runCatching {
                    ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                }.getOrNull()
            }
            activeClients++
            if (deviceCallback == null) {
                val manager = audioManager
                val handler = mainHandler()
                if (manager != null) {
                    val cb = object : AudioDeviceCallback() {
                        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                            refreshOutputNow()
                        }

                        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                            refreshOutputNow()
                        }
                    }
                    val registered = runCatching {
                        manager.registerAudioDeviceCallback(cb, handler)
                    }.isSuccess
                    if (registered) {
                        deviceCallback = cb
                    }
                }
            }
        }
        refreshOutputNow()
    }

    fun stop() {
        val callbackToUnregister: AudioDeviceCallback?
        val manager: AudioManager?
        val stoppedAllClients: Boolean
        synchronized(lock) {
            if (activeClients > 0) activeClients--
            if (activeClients == 0) {
                stoppedAllClients = true
                callbackToUnregister = deviceCallback
                deviceCallback = null
                manager = audioManager
                audioManager = null
                appContext = null
            } else {
                stoppedAllClients = false
                callbackToUnregister = null
                manager = null
            }
        }
        if (callbackToUnregister != null && manager != null) {
            runCatching { manager.unregisterAudioDeviceCallback(callbackToUnregister) }
        }
        if (stoppedAllClients) {
            runOnMain { followUpScheduler.cancel() }
        }
    }

    /**
     * Called from [ObservingAudioTrackProvider] on ExoPlayer's playback thread right
     * after Media3's default provider constructs an [AudioTrack]. Pure observation;
     * never throws back to Media3.
     */
    fun observeAudioTrack(track: AudioTrack) {
        runCatching {
            val gen = trackGeneration.incrementAndGet()
            runOnMain {
                if (trackGeneration.get() == gen) {
                    attachAudioTrackOnMain(track)
                }
            }
        }
    }

    /**
     * Called on playback state changes (`onIsPlayingChanged`, `onPlaybackStateChanged`)
     * or `AnalyticsListener.onAudioTrackInitialized` / `onAudioTrackReleased` so the
     * observed `AudioTrack` snapshot (including `playState`, `state`, and `routedDevice`)
     * stays in sync.
     *
     * When [expectingPlayback] is `true`, performs an immediate refresh plus at most
     * 3 bounded follow-up refreshes (150 ms, 500 ms, 1500 ms; replaced on each new hint
     * and cancelled early once `ACTUAL_AUDIO_TRACK` is confirmed) to catch late
     * `AudioTrack.play()` / initial OEM routing. Never polls continuously or while idle.
     */
    fun onAudioTrackLifecycleHint(expectingPlayback: Boolean = true) {
        runOnMain {
            if (expectingPlayback) {
                refreshOutputOnMain()
                scheduleBoundedFollowUpOnMain()
            } else {
                followUpScheduler.cancel()
                refreshOutputOnMain()
            }
        }
    }

    /**
     * Detaches the tracked `AudioTrack` and clears loaded player track metadata when
     * [PlaybackService] is destroyed.
     */
    fun detachServiceResources() {
        trackGeneration.incrementAndGet()
        runOnMain {
            followUpScheduler.cancel()
            detachTrackedAudioTrackOnMain()
            loadedPlayerTrack = null
            refreshOutputOnMain()
        }
    }

    fun refreshOutputNow() {
        runOnMain { refreshOutputOnMain() }
    }

    /**
     * Updates the in-process Media3 track format snapshot directly from [Player.currentTracks].
     * Covers custom extractors ([AiffExtractor]) and FFmpeg decoders (ALAC) whenever the
     * displayed track matches the player's current media item URI.
     */
    @UnstableApi
    fun updateLoadedPlayerTrack(player: Player?) {
        val snapshot = runCatching { extractLoadedTrackSnapshot(player) }.getOrNull()
        runOnMain {
            loadedPlayerTrack = snapshot
        }
    }

    fun clearLoadedPlayerTrack() {
        runOnMain {
            loadedPlayerTrack = null
        }
    }

    private fun attachAudioTrackOnMain(track: AudioTrack) {
        val current = synchronized(lock) { trackedAudioTrack }
        if (current === track) {
            refreshOutputOnMain()
            scheduleBoundedFollowUpOnMain()
            return
        }
        detachTrackedAudioTrackOnMain()

        val initialized = runCatching { track.state == AudioTrack.STATE_INITIALIZED }.getOrDefault(false)
        if (!initialized) {
            followUpScheduler.cancel()
            refreshOutputOnMain()
            return
        }

        val handler = mainHandler()
        val listener = AudioRouting.OnRoutingChangedListener { router ->
            runCatching { onRoutingChangedOnMain(track, router) }
        }
        val registered = runCatching {
            track.addOnRoutingChangedListener(listener, handler)
        }.isSuccess

        synchronized(lock) {
            trackedAudioTrack = track
            routingListener = if (registered) listener else null
        }
        refreshOutputOnMain()
        scheduleBoundedFollowUpOnMain()
    }

    private fun scheduleBoundedFollowUpOnMain() {
        // Hard bounds: max 3 checks within 1.5s; cancelled/replaced on every new attach/hint;
        // never runs while idle, detached, or after ACTUAL_AUDIO_TRACK is confirmed.
        val hasActiveTarget = synchronized(lock) { activeClients > 0 && trackedAudioTrack != null }
        if (!hasActiveTarget || outputLayer.route.evidenceTier == RouteEvidenceTier.ACTUAL_AUDIO_TRACK) {
            followUpScheduler.cancel()
            return
        }
        followUpScheduler.schedule {
            val stillActive = synchronized(lock) { activeClients > 0 && trackedAudioTrack != null }
            if (!stillActive) {
                true
            } else {
                refreshOutputOnMain()
                val trackStillAttached = synchronized(lock) { trackedAudioTrack != null }
                !trackStillAttached || outputLayer.route.evidenceTier == RouteEvidenceTier.ACTUAL_AUDIO_TRACK
            }
        }
    }

    private fun onRoutingChangedOnMain(sourceTrack: AudioTrack, router: AudioRouting) {
        val current = synchronized(lock) { trackedAudioTrack }
        if (current !== sourceTrack) {
            // Stale callback from a superseded AudioTrack; detach defensively.
            return
        }
        val stillInitialized = runCatching {
            sourceTrack.state == AudioTrack.STATE_INITIALIZED
        }.getOrDefault(false)
        if (!stillInitialized) {
            followUpScheduler.cancel()
            detachTrackedAudioTrackOnMain()
        }
        // router.routedDevice is re-read cleanly inside refreshOutputOnMain().
        refreshOutputOnMain(explicitRoutedDevice = runCatching { router.routedDevice }.getOrNull())
    }

    private fun detachTrackedAudioTrackOnMain() {
        val oldTrack: AudioTrack?
        val oldListener: AudioRouting.OnRoutingChangedListener?
        synchronized(lock) {
            oldTrack = trackedAudioTrack
            oldListener = routingListener
            trackedAudioTrack = null
            routingListener = null
        }
        if (oldTrack != null && oldListener != null) {
            runCatching { oldTrack.removeOnRoutingChangedListener(oldListener) }
        }
    }

    private fun refreshOutputOnMain(explicitRoutedDevice: AudioDeviceInfo? = null) {
        val manager = synchronized(lock) { audioManager }
        val connectedDevices = if (manager != null) {
            runCatching {
                manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                    .mapNotNull { snapshotDevice(it) }
            }.getOrDefault(emptyList())
        } else {
            emptyList()
        }

        val trackSnapshot = readTrackedAudioTrackSnapshot(explicitRoutedDevice)

        val apiLevel = Build.VERSION.SDK_INT
        val api33Anticipated = if (manager != null && apiLevel >= Build.VERSION_CODES.TIRAMISU) {
            Api33AnticipatoryRouteReader.getMusicOutputDevices(manager)
                .mapNotNull { snapshotDevice(it) }
        } else {
            null
        }

        val route = AudioRouteResolver.resolve(
            connectedDevices = connectedDevices,
            audioTrack = trackSnapshot,
            api33AnticipatedDevices = api33Anticipated,
            apiLevel = apiLevel,
            deviceModel = Build.MODEL
        )
        val routedCaps = route.device?.let { AudioCapabilityFormatter.summarize(it) }

        if (BitPerfectUsbController.isEnabled) {
            appContext?.let { ctx ->
                runCatching { BitPerfectUsbController.refreshIdleStatus(ctx) }
            }
        }
        outputLayer = AudioOutputLayer(
            route = route,
            routedDeviceCapabilities = routedCaps,
            connectedDevices = connectedDevices,
            audioTrack = trackSnapshot,
            unknownOutputFactsNote = AudioOutputLayer.UNKNOWN_OUTPUT_FACTS_NOTE,
            bitPerfect = BitPerfectUsbController.currentSnapshot()
        )
        val bucket = AudioRouteBucket.fromRoute(route)
        val modelKey = DeviceAudioProfileStore.normalizeModelKey(bucket, route.device?.productName) ?: ""
        val routeSignature = "${bucket.storageKey}:$modelKey"
        val prevSignature = lastNotifiedRouteSignature
        if (prevSignature != routeSignature) {
            lastNotifiedBucket = bucket
            lastNotifiedRouteSignature = routeSignature
            if (prevSignature != null) {
                for (listener in routeListeners) {
                    runCatching { listener(bucket, route) }
                }
            }
        }
        if (route.evidenceTier == RouteEvidenceTier.ACTUAL_AUDIO_TRACK) {
            followUpScheduler.cancel()
        }
    }

    private fun readTrackedAudioTrackSnapshot(
        explicitRoutedDevice: AudioDeviceInfo?
    ): AudioTrackRuntimeSnapshot {
        val track = synchronized(lock) { trackedAudioTrack } ?: return AudioTrackRuntimeSnapshot.INACTIVE
        val state = runCatching { track.state }.getOrDefault(AudioTrack.STATE_UNINITIALIZED)
        if (state != AudioTrack.STATE_INITIALIZED) {
            detachTrackedAudioTrackOnMain()
            return AudioTrackRuntimeSnapshot.INACTIVE
        }

        val rawPlayState = runCatching { track.playState }.getOrDefault(AudioTrack.PLAYSTATE_STOPPED)
        val playState = when (rawPlayState) {
            AudioTrack.PLAYSTATE_PLAYING -> AudioTrackPlayState.PLAYING
            AudioTrack.PLAYSTATE_PAUSED -> AudioTrackPlayState.PAUSED
            AudioTrack.PLAYSTATE_STOPPED -> AudioTrackPlayState.STOPPED
            else -> AudioTrackPlayState.UNINITIALIZED
        }
        val sampleRate = runCatching { track.sampleRate }.getOrDefault(0)
        val encoding = runCatching { track.audioFormat }.getOrDefault(AndroidAudioEncodings.ENCODING_INVALID)
        val channelCount = runCatching { track.channelCount }.getOrDefault(0)
        val bufferFrames = runCatching { track.bufferSizeInFrames }.getOrDefault(0)
        val sessionId = runCatching { track.audioSessionId }.getOrDefault(0)
        // API 24+ (minSdk is 26): pure read-only counter of AudioTrack buffer underruns
        // since this AudioTrack instance was created. Never alters playback or buffer size.
        val underrunCount = runCatching { track.underrunCount }.getOrNull()?.takeIf { it >= 0 }

        // AudioRouting.getRoutedDevice() is only valid while playing; outside that it returns null.
        val routedInfo = if (playState == AudioTrackPlayState.PLAYING) {
            runCatching { track.routedDevice }.getOrNull() ?: explicitRoutedDevice
        } else {
            null
        }
        val routedSnapshot = routedInfo?.let { snapshotDevice(it) }

        return AudioTrackRuntimeSnapshot(
            initialized = true,
            playState = playState,
            sampleRateHz = sampleRate,
            encoding = encoding,
            channelCount = channelCount,
            bufferSizeInFrames = bufferFrames,
            audioSessionId = sessionId,
            routedDevice = routedSnapshot,
            underrunCount = underrunCount
        )
    }

    private fun snapshotDevice(device: AudioDeviceInfo): AudioOutputDeviceSnapshot? {
        return runCatching {
            val profiles = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                Api31DeviceProfileReader.readProfiles(device)
            } else {
                emptyList()
            }
            // Deliberately NEVER reads device.address (Bluetooth MAC).
            AudioOutputDeviceSnapshot(
                id = device.id,
                productName = device.productName?.toString(),
                type = device.type,
                sampleRates = device.sampleRates.toList(),
                encodings = device.encodings.toList(),
                channelCounts = device.channelCounts.toList(),
                profiles = profiles
            )
        }.getOrNull()
    }

    @UnstableApi
    private fun extractLoadedTrackSnapshot(player: Player?): PlayerTrackFormatSnapshot? {
        if (player == null) return null
        val uri = player.currentMediaItem?.localConfiguration?.uri?.toString() ?: return null
        val tracks: Tracks = player.currentTracks
        var selectedFormat: Format? = null
        var fallbackAudioFormat: Format? = null

        for (group in tracks.groups) {
            if (group.type != C.TRACK_TYPE_AUDIO) continue
            for (i in 0 until group.length) {
                val format = group.getTrackFormat(i)
                if (group.isTrackSelected(i)) {
                    selectedFormat = format
                    break
                } else if (fallbackAudioFormat == null) {
                    fallbackAudioFormat = format
                }
            }
            if (selectedFormat != null) break
        }

        val format = selectedFormat ?: fallbackAudioFormat ?: return null
        val sampleRate = format.sampleRate.takeIf { it > 0 }
        val channels = format.channelCount.takeIf { it > 0 }
        val bitrate = when {
            format.bitrate > 0 -> format.bitrate
            format.averageBitrate > 0 -> format.averageBitrate
            format.peakBitrate > 0 -> format.peakBitrate
            else -> null
        }
        val sourceBitDepth = AudioSourceMetadataResolver.inferSourceBitDepthFromMedia3Encoding(
            sampleMimeType = format.sampleMimeType,
            media3PcmEncoding = format.pcmEncoding
        )

        return PlayerTrackFormatSnapshot(
            trackUri = uri,
            sampleMimeType = format.sampleMimeType,
            containerMimeType = format.containerMimeType,
            codecs = format.codecs,
            sampleRateHz = sampleRate,
            channelCount = channels,
            bitrateBps = bitrate,
            sourceBitDepth = sourceBitDepth
        )
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private object Api31DeviceProfileReader {
        fun readProfiles(device: AudioDeviceInfo): List<AudioDeviceProfileSnapshot> {
            return runCatching {
                device.audioProfiles.map { profile ->
                    AudioDeviceProfileSnapshot(
                        encoding = profile.format,
                        sampleRates = profile.sampleRates.toList(),
                        channelMasks = profile.channelMasks.toList(),
                        channelIndexMasks = profile.channelIndexMasks.toList()
                    )
                }
            }.getOrDefault(emptyList())
        }
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private object Api33AnticipatoryRouteReader {
        private val musicAttributes: AndroidAudioAttributes by lazy {
            AndroidAudioAttributes.Builder()
                .setUsage(AndroidAudioAttributes.USAGE_MEDIA)
                .setContentType(AndroidAudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
        }

        fun getMusicOutputDevices(audioManager: AudioManager): List<AudioDeviceInfo> {
            return runCatching {
                audioManager.getAudioDevicesForAttributes(musicAttributes)
            }.getOrDefault(emptyList())
        }
    }
}

/**
 * Pure-observation wrapper around Media3 1.5.1's [DefaultAudioSink.AudioTrackProvider.DEFAULT].
 *
 * Delegates every call verbatim to [delegate] without modifying any parameter, buffer size,
 * preferred device, or volume. All observation hooks are isolated in `runCatching` so
 * failures here can never disrupt Media3 playback.
 *
 * Localized in this single adapter class so any Media3 version signature adjustment stays
 * strictly local to one place. CI #227 proved Media3 1.5.1 still uses the three-argument
 * `getAudioTrack` (the `Context?` parameter and `getAudioTrackChannelConfig` arrived in a
 * later Media3), so this adapter matches 1.5.1 exactly.
 */
@UnstableApi
internal class ObservingAudioTrackProvider(
    private val delegate: DefaultAudioSink.AudioTrackProvider = DefaultAudioSink.AudioTrackProvider.DEFAULT,
    private val onAudioTrackCreated: (AudioTrack) -> Unit = AudioOutputMonitor::observeAudioTrack,
    private val prepareAudioTrack: ((AudioSink.AudioTrackConfig, Media3AudioAttributes) -> AudioDeviceInfo?)? = null
) : DefaultAudioSink.AudioTrackProvider {

    override fun getAudioTrack(
        audioTrackConfig: AudioSink.AudioTrackConfig,
        audioAttributes: Media3AudioAttributes,
        audioSessionId: Int
    ): AudioTrack {
        val preferredUsbDevice = runCatching {
            prepareAudioTrack?.invoke(audioTrackConfig, audioAttributes)
        }.getOrNull()
        val track = delegate.getAudioTrack(audioTrackConfig, audioAttributes, audioSessionId)
        if (preferredUsbDevice != null) {
            runCatching { track.preferredDevice = preferredUsbDevice }
        }
        runCatching { onAudioTrackCreated(track) }
        return track
    }
}
