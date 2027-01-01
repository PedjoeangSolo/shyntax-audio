package com.shyntax.audio

import android.content.ComponentName
import android.content.SharedPreferences
import android.media.MediaMetadataRetriever
import android.media.MediaExtractor
import android.media.MediaFormat
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import org.json.JSONObject
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.provider.MediaStore
import android.view.KeyEvent
import android.view.WindowManager
import androidx.documentfile.provider.DocumentFile
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.core.view.WindowCompat
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.compose.foundation.Image
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.MoreExecutors

// Short names for the shared theme tokens; see ShyntaxTheme.kt. These used
// to be dark constants, which is why the phone's light/dark setting never
// changed anything in this app.
private val Ice: Color get() = ShyntaxIce
private val Background: Color get() = ShyntaxBackground
private val Panel: Color get() = ShyntaxPanel
private val PanelRaised: Color get() = ShyntaxPanelRaised
private val MutedText: Color get() = ShyntaxMuted

/**
 * Bright ice for icons sitting on the dark artwork placeholder. That
 * placeholder stays dark in every theme, like a cover would, so the deeper
 * Terang ice would disappear into it.
 */
private val ArtworkIce = Color(0xFF62D9FF)
private const val PREFS = "shyntax_library"
private const val TRACK_URIS = "track_uris"
private val artworkBitmapCache = object : LruCache<String, Bitmap>(12 * 1024 * 1024) {
    override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
}

data class Track(
    val uri: Uri,
    val title: String,
    val artist: String,
    val album: String,
    val durationMs: Long,
    val isFavorite: Boolean = false,
    val folderPath: String = "",
    val folderName: String = "",
    val genre: String = "",
    val year: String = "",
    val composer: String = "",
    val albumArtist: String = "",
    val titleSource: MetadataSource = MetadataSource.NONE,
    val artistSource: MetadataSource = MetadataSource.NONE,
    val albumSource: MetadataSource = MetadataSource.NONE,
    val artworkSource: MetadataSource = MetadataSource.NONE,
    val onlineLookupStatus: OnlineLookupStatus = OnlineLookupStatus.NONE,
    val onlineReleaseMbid: String = "",
    val clipStartMs: Long = 0L,
    val clipEndMs: Long = 0L,
    val cueSource: String = ""
) {
    /**
     * Unique stable key across library lists, Compose LazyColumn keys, and playlists.
     * Regular tracks use their URI string; virtual CUE tracks append `#start-end` so
     * multiple tracks from the same backing audio file never collapse into one entry.
     */
    val identityKey: String
        get() = if (clipStartMs > 0L || clipEndMs > 0L) {
            "$uri#$clipStartMs-$clipEndMs"
        } else {
            uri.toString()
        }
}

/** Folder (path + display name) containing the file at [filePath]; "" to "" when unknown. */
private fun folderOf(filePath: String?): Pair<String, String> {
    if (filePath.isNullOrBlank()) return "" to ""
    val parent = File(filePath).parentFile ?: return "" to ""
    return parent.absolutePath to (parent.name ?: "")
}

/** Same as [folderOf] but for a MediaStore RELATIVE_PATH value such as "Music/Rock/". */
private fun folderOfRelative(relativePath: String?): Pair<String, String> {
    val clean = relativePath?.trim('/')?.takeIf { it.isNotBlank() } ?: return "" to ""
    return clean to clean.substringAfterLast('/')
}

/** True for AIFF-family file names (.aif / .aiff / .aifc), whatever the stored MIME type. */
private fun isAiffFileName(name: String?): Boolean {
    val lower = name?.lowercase() ?: return false
    return lower.endsWith(".aif") || lower.endsWith(".aiff") || lower.endsWith(".aifc")
}

private fun formatDurationMs(ms: Long): String {
    val totalSeconds = (ms.coerceAtLeast(0L) / 1000L).toInt()
    return "%d:%02d".format(totalSeconds / 60, totalSeconds % 60)
}

class MainActivity : ComponentActivity() {
    private var controller: MediaController? = null
    private val tracks = mutableStateListOf<Track>()
    // False until restoreLibrary() has merged the saved library, so the
    // start screen is not decided while `tracks` is still empty only
    // because the restore has not finished yet.
    private var libraryRestoreFinished by mutableStateOf(false)
    private var libraryRestoreJob: Job? = null
    private var libraryRestoreGeneration = 0L
    private val playbackQueue = mutableStateListOf<Track>()
    private val recentTrackUris = mutableStateListOf<String>()
    private val trackPlayCounts = mutableStateMapOf<String, Int>()
    private var abRepeatStart by mutableStateOf<Long?>(null)
    private var abRepeatEnd by mutableStateOf<Long?>(null)
    private var currentTitle by mutableStateOf("Belum ada lagu")
    private var playing by mutableStateOf(false)
    private var shuffleEnabled by mutableStateOf(false)
    private var repeatMode by mutableIntStateOf(Player.REPEAT_MODE_OFF)
    private var position by mutableLongStateOf(0L)
    private var duration by mutableLongStateOf(0L)
    private var eqParametricActive by mutableStateOf(false)
    private var parametricFrequencies by mutableStateOf(AudioEffectSettings.DEFAULT_PARAMETRIC_FREQUENCIES)
    private var parametricGains by mutableStateOf(AudioEffectSettings.DEFAULT_PARAMETRIC_GAINS)
    private var parametricQs by mutableStateOf(AudioEffectSettings.DEFAULT_PARAMETRIC_QS)
    private var parametricFilterTypes by mutableStateOf(AudioEffectSettings.DEFAULT_PARAMETRIC_FILTER_TYPES)
    private var bitPerfectUsbEnabled by mutableStateOf(false)
    private var deviceAutoProfileEnabled by mutableStateOf(false)
    private var savedDeviceBuckets by mutableStateOf<Set<AudioRouteBucket>>(emptySet())
    private var savedModelProfiles by mutableStateOf<List<SavedModelProfileEntry>>(emptyList())
    private var manualCoverVersion by mutableIntStateOf(0)
    private var pendingDiagnosticReportText: String? = null
    private var pendingManualCoverTrackUri: String? = null
    private val routeProfileListener: (AudioRouteBucket, AudioRouteResolution) -> Unit = { bucket, route ->
        runOnUiThread {
            if (!isFinishing && !isDestroyed && deviceAutoProfileEnabled) {
                applySavedDeviceProfile(bucket, route.device?.productName)
            }
        }
    }
    private var showDsp by mutableStateOf(false)
    private var showLyricsControls by mutableStateOf(false)
    private var currentTrackIndex by mutableIntStateOf(0)
    private var lyricsText by mutableStateOf("")
    private var lyricsOnlineStatus by mutableStateOf("")
    private var playbackSpeed by mutableFloatStateOf(1f)
    private var pitchSemitones by mutableIntStateOf(0)
    // Visualizer jadi background layar Putar dengan 3 mode tampilan
    // (Mati/Background/Background-lalu-fullscreen), menggantikan panel
    // terpisah beta.3. Pengaturannya dialog, bukan layar fullscreen lama.
    private var showVisualizerSettings by mutableStateOf(false)
    private var visualizerDisplayState by mutableStateOf(VisualizerDisplayState())
    private var milkdropPresets by mutableStateOf<List<MilkdropPreset>>(emptyList())
    private var milkdropSelectedPresetId by mutableStateOf<String?>(null)
    private var milkdropLastGoodPresetId by mutableStateOf<String?>(null)
    private var milkdropPresetMessage by mutableStateOf("")
    private var milkdropFailedPresetIds by mutableStateOf<Set<String>>(emptySet())
    private var milkdropFavorites by mutableStateOf<Set<String>>(emptySet())
    private var milkdropPresetLocked by mutableStateOf(false)
    private var milkdropBeatSensitivity by mutableFloatStateOf(1.0f)
    private var featureSettings by mutableStateOf(ShyntaxFeatureSettings())
    private var lockScreenSettings by mutableStateOf(LockScreenControlSettings())
    private var scrobbleSettings by mutableStateOf(ScrobbleSettings())
    private var globalEqStatus by mutableStateOf(GlobalEqStatus())
    private var replayGainScanBusy by mutableStateOf(false)
    private var replayGainScanStatus by mutableStateOf("")
    private var replayGainScannedCount by mutableIntStateOf(0)
    private var replayGainScanJob: Job? = null
    private var crossfadePrepareJob: Job? = null
    @Volatile private var preparedCrossfadeTail: CrossfadeTailDecoder.DecodedTail? = null
    @Volatile private var crossfadePreparedUri: String? = null
    @Volatile private var crossfadeTriggeredUri: String? = null
    private val volumeLongPressTracker = VolumeLongPressTracker()
    private var currentReplayGainDb by mutableStateOf<Double?>(null)
    private var currentReplayGainTags by mutableStateOf(ReplayGainTags.EMPTY)
    private var sleepTimerState by mutableStateOf(SleepTimerState.OFF)
    private var excludedFolders by mutableStateOf<Set<String>>(emptySet())
    private var trackStats by mutableStateOf<Map<String, TrackPlayStat>>(emptyMap())
    private var tagWriteStatus by mutableStateOf("")
    private var pausedByHeadset = false
    private var headsetReceiver: android.content.BroadcastReceiver? = null
    private var headsetDeviceCallback: android.media.AudioDeviceCallback? = null
    private var milkdropEngineUnavailable by mutableStateOf(false)
    private var visualizerController: PcmVisualizerController? = null
    private var visualizerWave by mutableStateOf(FloatArray(0))
    private var visualizerFft by mutableStateOf(FloatArray(0))
    private var visualizerStatus by mutableStateOf(PcmVisualizerController.STATUS_WAITING)
    private var visualizerMode by mutableStateOf("Waveform")
    private var visualizerFps by mutableIntStateOf(30)
    private var visualizerQuality by mutableIntStateOf(64)
    private val scanMutex = Mutex()
    private val pendingControllerActions = mutableListOf<(MediaController) -> Unit>()
    private var dspBass by mutableIntStateOf(0)
    private var dspTreble by mutableIntStateOf(0)
    private var dspWidth by mutableIntStateOf(0)
    private var dspLoudness by mutableIntStateOf(0)
    private var dspCrossfeed by mutableIntStateOf(0)
    private var dspBalance by mutableFloatStateOf(0f)
    private var dspMono by mutableStateOf(false)
    private var dspDitherBits by mutableIntStateOf(0)
    private var reverbSettings by mutableStateOf(ReverbSettings())
    private var limiterEnabled by mutableStateOf(false)
    private val eqLevels = mutableStateListOf<Float>().apply { repeat(31) { add(0f) } }
    private var eqEnabled by mutableStateOf(false)
    private var eqPreamp by mutableFloatStateOf(0f)
    private var eqBandCount by mutableIntStateOf(31)
    private var showEqualizer by mutableStateOf(false)
    private var showBackupDialog by mutableStateOf(false)
    private var showAudioOutputSettings by mutableStateOf(false)
    private var backupStatus by mutableStateOf("")
    private data class SourceMetadataFallbackProbe(
        val uri: String,
        val aiffHeader: AiffHeaderInfo?,
        val extractorFallback: ExtractorFormatSnapshot?,
        val errorDetail: String?
    )

    private var sourceFallbackProbe by mutableStateOf<SourceMetadataFallbackProbe?>(null)
    private var sourceProbeJob: Job? = null
    private var currentArtwork by mutableStateOf<Bitmap?>(null)
    private var scanStatus by mutableStateOf("Menyiapkan pemindaian musik…")
    private var onlineMetadataEnabled by mutableStateOf(OnlineMetadataSettings.DEFAULT_ENABLED)
    private var themeMode by mutableStateOf(ShyntaxThemeMode.DARK)
    private val onlineMetadataClient by lazy { MusicBrainzHttpClient(versionName = BuildConfig.VERSION_NAME) }
    private val onlineEnricher by lazy { OnlineMetadataEnricher(onlineMetadataClient) }
    private var onlineEnrichmentJob: Job? = null
    private val sessionAttemptedOnlineUris = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    private var metadataDialogTrackUri by mutableStateOf<String?>(null)
    private var metadataDialogOnlineBusy by mutableStateOf(false)
    private var metadataDialogOnlineStatus by mutableStateOf("")
    private val musicFolderPicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            runCatching { contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            getSharedPreferences("shyntax_music_folder", MODE_PRIVATE).edit().putString("tree_uri", uri.toString()).apply()
            scanMediaLibrary(uri, isNewFolder = true)
        } else if (getSharedPreferences("shyntax_music_folder", MODE_PRIVATE).getString("tree_uri", null) == null) {
            scanStatus = "Pilih folder musik untuk mulai memindai."
        }
    }

    private val backupExportPicker = registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) {
            lifecycleScope.launch(Dispatchers.IO) {
                val result = AppBackupManager.export(this@MainActivity, uri)
                withContext(Dispatchers.Main) { backupStatus = result.fold({ "Backup berhasil dibuat." }, { "Backup gagal: ${it.message}" }) }
            }
        }
    }
    private val backupImportPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            lifecycleScope.launch(Dispatchers.IO) {
                val result = AppBackupManager.restore(this@MainActivity, uri)
                withContext(Dispatchers.Main) {
                    backupStatus = result.fold(
                        { "Pemulihan berhasil. Pengaturan EQ/DSP disinkronkan; perubahan resampler berlaku pada track berikutnya atau buka ulang aplikasi." },
                        { "Restore gagal: ${it.message}" }
                    )
                    if (result.isSuccess) {
                        reloadUiPreferencesAfterRestore()
                        restoreLibrary()
                    }
                }
            }
        }
    }

    private val lyricsPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && currentTrackIndex in tracks.indices) {
            runCatching { contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            val text = runCatching { contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() } }.getOrNull()
            if (text != null) {
                lyricsText = text
                getSharedPreferences("shyntax_lyrics", MODE_PRIVATE).edit()
                    .putString(tracks[currentTrackIndex].uri.toString(), text).apply()
            }
        }
    }

    private val milkdropPresetPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) importMilkdropPreset(uri)
    }

    private val diagnosticsExportPicker = registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        val report = pendingDiagnosticReportText
        pendingDiagnosticReportText = null
        if (uri != null && !report.isNullOrBlank()) {
            lifecycleScope.launch(Dispatchers.IO) {
                runCatching {
                    contentResolver.openOutputStream(uri)?.use { out ->
                        out.write(report.toByteArray(Charsets.UTF_8))
                    }
                }
            }
        }
    }

    private val manualCoverPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val targetUriKey = pendingManualCoverTrackUri
        pendingManualCoverTrackUri = null
        if (uri != null && !targetUriKey.isNullOrBlank()) {
            applyManualCover(targetUriKey, uri)
        }
    }

    private val picker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isEmpty()) return@registerForActivityResult
        uris.forEach { uri ->
            runCatching {
                contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            if (tracks.none { it.uri == uri }) tracks.add(readTrack(uri))
        }
        saveLibrary()
        scheduleOnlineEnrichment()
        if (tracks.isNotEmpty() && controller?.mediaItemCount == 0) playTrack(0)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // targetSdk 35 already forces edge-to-edge on Android 15+, which is
        // how the header ended up under the clock. Asking for it everywhere
        // keeps one layout path, and ShyntaxTheme pads the content clear of
        // the bars. Bars stay transparent so the theme's own background and
        // bottom bar show through instead of a scrim that fights them.
        // Guarded because window decoration must never be able to stop the
        // player starting; the insets padding does the real work either way.
        runCatching {
            val transparentBars = SystemBarStyle.auto(
                android.graphics.Color.TRANSPARENT,
                android.graphics.Color.TRANSPARENT
            )
            enableEdgeToEdge(
                statusBarStyle = transparentBars,
                navigationBarStyle = transparentBars
            )
        }
        themeMode = ShyntaxThemeSettings.load(this)
        featureSettings = ShyntaxFeatureSettingsStore.load(this)
        registerHeadsetHandling()
        onlineMetadataEnabled = OnlineMetadataSettings.isEnabled(this)
        restoreLibrary()
        restorePlayHistory()
        limiterEnabled = AudioEffectSettingsStore.loadLimiterEnabled(this)
        BitPerfectSettingsStore.migrateLegacy(this)
        bitPerfectUsbEnabled = BitPerfectSettingsStore.isEnabled(this)
        val playback = PlaybackSettings.load(this, bitPerfectUsbEnabled)
        DspRuntimeState.syncInitialModeIfIdle(playback.dspMode, playback.resampler)
        loadAudioEffectSettings()
        BitPerfectUsbController.initialize(this)
        deviceAutoProfileEnabled = DeviceAudioProfileStore.isAutoSwitchEnabled(this)
        savedDeviceBuckets = DeviceAudioProfileStore.savedBuckets(this)
        savedModelProfiles = DeviceAudioProfileStore.savedModelProfiles(this)
        milkdropFavorites = MilkdropUxStore.loadFavorites(this)
        milkdropPresetLocked = MilkdropUxStore.isLocked(this)
        milkdropBeatSensitivity = MilkdropUxStore.loadBeatSensitivity(this)
        lockScreenSettings = LockScreenControlStore.load(this)
        applyLockScreenWindowFlags()
        scrobbleSettings = ScrobbleSettingsStore.load(this)
        replayGainScannedCount = ScannedReplayGainStore.count(this)
        if (GlobalEqController.isEnabled(this)) {
            globalEqStatus = GlobalEqController.sync(this, currentAudioEffectSettings(), limiterEnabled, false)
        }
        excludedFolders = FolderBlacklistStore.loadExcluded(this)
        trackStats = TrackStatsAndRatingsStore.loadAll(this)
        AudioOutputMonitor.addRouteChangeListener(routeProfileListener)
        AudioOutputMonitor.start(this)
        refreshSourceMetadata()
        val visualPrefs = getSharedPreferences("shyntax_visualizer", MODE_PRIVATE)
        visualizerMode = visualPrefs.getString("mode", VISUALIZER_MODE_MILKDROP) ?: VISUALIZER_MODE_MILKDROP
        visualizerFps = visualPrefs.getInt("fps", 30).coerceIn(15, 60)
        visualizerQuality = visualPrefs.getInt("quality", 64).coerceIn(32, 128)
        visualizerDisplayState = VisualizerDisplayState(
            mode = VisualizerDisplayMode.fromPref(visualPrefs.getString("display_mode", null)),
            lastTouchMs = android.os.SystemClock.elapsedRealtime()
        )
        milkdropSelectedPresetId = visualPrefs.getString("milkdrop_preset_id", null)
        milkdropLastGoodPresetId = milkdropSelectedPresetId
        refreshMilkdropPresets()
        // Visualizer dari PCM internal analyzer: tanpa izin mikrofon,
        // aktif otomatis mengikuti pemutaran (lihat onIsPlayingChanged).
        visualizerController = PcmVisualizerController(
            initialFps = visualizerFps,
            initialQuality = visualizerQuality,
            onFrame = { wave, fft ->
                visualizerWave = wave
                visualizerFft = fft
            },
            onStatusChange = { status ->
                visualizerStatus = status
            }
        )
        playbackSpeed = playback.speed
        pitchSemitones = playback.pitch
        BitPerfectUsbController.updatePlaybackParameters(playbackSpeed, pitchSemitones)
        val token = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        controllerConnecting = true
        val future = MediaController.Builder(this, token).buildAsync()
        future.addListener({
            controllerConnecting = false
            controller = runCatching { future.get() }.getOrNull()
            applyPlaybackParameters()
            controller?.let {
                registerPlaybackListener(it)
                playing = it.isPlaying
                refreshVisualizerController()
            }
            // Keep an existing MediaSession queue intact. Restore the last track only
            // when the service/player was recreated and its queue is empty.
            if (controller?.mediaItemCount == 0 && pendingControllerActions.isEmpty()) {
                scheduleRestoreLastPlayback()
            }
            val connected = controller
            if (connected != null && pendingControllerActions.isNotEmpty()) {
                val actions = pendingControllerActions.toList()
                pendingControllerActions.clear()
                actions.forEach { it(connected) }
            }
        }, MoreExecutors.directExecutor())

        lifecycleScope.launch {
            var lastPersistAt = 0L
            while (isActive) {
                controller?.let { player ->
                    val newPosition = player.currentPosition.coerceAtLeast(0L)
                    if (newPosition != position) position = newPosition
                    val newDuration = player.duration.takeIf { it > 0 } ?: 0L
                    if (newDuration != duration) duration = newDuration
                    val now = System.currentTimeMillis()
                    if (SleepTimerLogic.isExpired(sleepTimerState, now)) {
                        if (player.isPlaying) player.pause()
                        sleepTimerState = SleepTimerState.OFF
                    }
                    val activeTrack = tracks.getOrNull(currentTrackIndex)
                    if (activeTrack != null && player.isPlaying) {
                        ScrobbleManager.onPlaybackTick(
                            context = this@MainActivity,
                            trackKey = trackScrobbleKey(activeTrack),
                            title = activeTrack.title,
                            artist = activeTrack.artist,
                            album = activeTrack.album,
                            durationMs = if (duration > 0L) duration else activeTrack.durationMs,
                            positionMs = position,
                            isPlaying = true
                        )
                    }
                    val isBitPerfect = bitPerfectUsbEnabled &&
                        BitPerfectUsbController.currentSnapshot().isActivelyBitPerfect
                    val crossfadeMs = featureSettings.crossfadeSeconds * 1000L
                    val currentItemKey = activeTrack?.let(::trackScrobbleKey)
                    val rustNativeActive = DspRuntimeState.currentStatus().nativeEngineActive
                    var rustCrossfadeArmed = false
                    if (!isBitPerfect && rustNativeActive && crossfadeMs > 0L &&
                        player.isPlaying && player.hasNextMediaItem() &&
                        duration > crossfadeMs + 3_000L && activeTrack != null && currentItemKey != null
                    ) {
                        val remainingMs = (duration - position).coerceAtLeast(0L)
                        if (remainingMs <= crossfadeMs + 2_500L && remainingMs > crossfadeMs &&
                            crossfadePreparedUri != currentItemKey && crossfadePrepareJob?.isActive != true
                        ) {
                            crossfadePreparedUri = currentItemKey
                            val tailStartMs = (activeTrack.clipStartMs + duration - crossfadeMs).coerceAtLeast(0L)
                            crossfadePrepareJob = lifecycleScope.launch(Dispatchers.IO) {
                                val decoded = CrossfadeTailDecoder.decodeTail(
                                    context = this@MainActivity,
                                    uri = activeTrack.uri,
                                    startMs = tailStartMs,
                                    durationMs = crossfadeMs
                                )
                                if (isActive && crossfadePreparedUri == currentItemKey) {
                                    preparedCrossfadeTail = decoded
                                }
                            }
                        }
                        val tail = preparedCrossfadeTail
                        if (tail != null && crossfadePreparedUri == currentItemKey) {
                            rustCrossfadeArmed = true
                            if (remainingMs <= crossfadeMs && crossfadeTriggeredUri != currentItemKey) {
                                crossfadeTriggeredUri = currentItemKey
                                preparedCrossfadeTail = null
                                CrossfadeTailMailbox.armTail(
                                    interleavedSamples = tail.interleavedSamples,
                                    sampleRate = tail.sampleRate,
                                    channels = tail.channels
                                )
                                player.seekToNextMediaItem()
                            }
                        }
                    }
                    // Pudarsilang, ReplayGain, dan fade-out timer tidur dilewati saat Mode Bit-Perfect USB aktif agar bit PCM utuh.
                    val targetVolume = if (isBitPerfect) {
                        1f
                    } else {
                        val fadeVolume = if (rustCrossfadeArmed || crossfadeTriggeredUri == currentItemKey) {
                            1f
                        } else {
                            ShyntaxFeatureLogic.crossfadeVolume(
                                position, duration, featureSettings.crossfadeSeconds
                            )
                        }
                        val rgConfig = ReplayGainSettingsStore.load(this@MainActivity)
                        val gainVolume = if (rgConfig.mode != ReplayGainMode.OFF) {
                            ReplayGainTagParser.computeLinearVolume(currentReplayGainTags, rgConfig)
                        } else if (featureSettings.replayGainEnabled) {
                            ShyntaxFeatureLogic.replayGainVolume(currentReplayGainDb)
                        } else {
                            1f
                        }
                        val sleepFade = SleepTimerLogic.fadeOutVolumeMultiplier(sleepTimerState, now)
                        (fadeVolume * gainVolume * sleepFade).coerceIn(0f, 1f)
                    }
                    if (kotlin.math.abs(player.volume - targetVolume) > 0.001f) {
                        player.volume = targetVolume
                    }
                    val loopStart = abRepeatStart
                    val loopEnd = abRepeatEnd
                    if (player.isPlaying && loopStart != null && loopEnd != null && player.currentPosition >= loopEnd) {
                        player.seekTo(loopStart)
                        position = loopStart
                    }
                    if (player.isPlaying && now - lastPersistAt >= 5000L) {
                        persistLastPlayback(player)
                        lastPersistAt = now
                    }
                }
                delay(400)
            }
        }

        setContent {
            ShyntaxTheme(mode = themeMode) { isDark ->
                // Clock and gesture pill follow the theme King picked, not
                // whatever the phone is set to: Terang on a dark phone still
                // needs dark status-bar icons.
                SideEffect {
                    runCatching {
                        val controller = WindowCompat.getInsetsController(window, window.decorView)
                        controller.isAppearanceLightStatusBars = !isDark
                        controller.isAppearanceLightNavigationBars = !isDark
                    }
                }
                val activeTrackForDiagnostics = tracks.getOrNull(currentTrackIndex)
                val displayedUri = activeTrackForDiagnostics?.uri?.toString()
                val matchingProbe = sourceFallbackProbe?.takeIf { it.uri == displayedUri }
                val resolvedSource = AudioSourceMetadataResolver.resolve(
                    displayedTrackUri = displayedUri,
                    playerTrack = AudioOutputMonitor.loadedPlayerTrack,
                    aiffHeader = matchingProbe?.aiffHeader,
                    extractorFallback = matchingProbe?.extractorFallback,
                    extractorErrorDetail = matchingProbe?.errorDetail
                ).copy(
                    trackMetadataSourceLabel = activeTrackForDiagnostics?.let { track ->
                        MetadataPrecedence.summarizeSources(
                            titleSource = track.titleSource,
                            artistSource = track.artistSource,
                            albumSource = track.albumSource
                        )
                    }
                )
                // AudioAnalysisState updates on every audio buffer while playing; keep it out of
                // the root composition so AudioHome does not recompose continuously during playback.
                // Live peak/RMS/clipping values are read only inside SoundEngineScreen's isolated
                // LivePcmMeterSection composable while the Sound Engine screen is open.
                val diagnostics = AudioDiagnosticsBuilder.build(
                    source = resolvedSource,
                    dspStatus = DspRuntimeState.uiStatus,
                    limiterEnabled = limiterEnabled,
                    playbackSpeed = playbackSpeed,
                    pitchSemitones = pitchSemitones,
                    output = AudioOutputMonitor.outputLayer
                )
                AudioHome(
                    tracks = tracks, libraryRestoreFinished = libraryRestoreFinished,
                    recentTrackUris = recentTrackUris.toList(), trackPlayCounts = trackPlayCounts.toMap(), title = currentTitle, playing = playing,
                    position = position, duration = duration,
                    playingTrackIndex = currentTrackIndex, shuffleEnabled = shuffleEnabled, repeatMode = repeatMode,
                    onToggleShuffle = { controller?.let { it.shuffleModeEnabled = !it.shuffleModeEnabled } },
                    onCycleRepeat = { controller?.let { player ->
                        player.repeatMode = when (player.repeatMode) {
                            Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
                            Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
                            else -> Player.REPEAT_MODE_OFF
                        }
                    } },
                    onImport = { picker.launch(arrayOf("audio/*", "audio/aiff", "audio/x-aiff", "audio/x-aif", "audio/x-wavpack", "audio/x-ape", "audio/x-dsf", "audio/x-dff")) },
                    scanStatus = scanStatus,
                    onScan = { requestMusicScan(force = true) },
                    onChooseMusicFolder = { chooseMusicFolder() },
                    onSelect = { playTrack(it) },
                    onPlayQueue = { list, position -> playFromList(list, position) },
                    onFavorite = { index ->
                        if (index in tracks.indices) {
                            tracks[index] = tracks[index].copy(isFavorite = !tracks[index].isFavorite)
                            saveLibrary()
                        }
                    },
                    onPlayPause = { togglePlayback() },
                    onNext = { CrossfadeTailMailbox.requestClear(); controller?.seekToNextMediaItem() },
                    onPrevious = { CrossfadeTailMailbox.requestClear(); controller?.seekToPreviousMediaItem() },
                    onSeek = { CrossfadeTailMailbox.requestClear(); controller?.seekTo(it) },
                    abRepeatStart = abRepeatStart, abRepeatEnd = abRepeatEnd,
                    onSetAbStart = { abRepeatStart = controller?.currentPosition?.coerceAtLeast(0L); abRepeatEnd = null },
                    onSetAbEnd = { val now = controller?.currentPosition?.coerceAtLeast(0L); if (abRepeatStart != null && now != null && now > abRepeatStart!!) abRepeatEnd = now },
                    onClearAbRepeat = { abRepeatStart = null; abRepeatEnd = null },
                    showLyricsControls = showLyricsControls, onShowLyricsControls = { showLyricsControls = it },
                    lyricsText = lyricsText, playbackSpeed = playbackSpeed, pitchSemitones = pitchSemitones,
                    onImportLyrics = { lyricsPicker.launch(arrayOf("text/*", "application/octet-stream")) },
                    lyricsOnlineStatus = lyricsOnlineStatus,
                    onFetchOnlineLyrics = { fetchOnlineLyrics() },
                    onSpeedChange = { value -> playbackSpeed = value.coerceIn(0.5f, 2f); applyPlaybackParameters() },
                    onPitchChange = { value -> pitchSemitones = value.coerceIn(-12, 12); applyPlaybackParameters() },
                    onResetPlayback = { playbackSpeed = 1f; pitchSemitones = 0; applyPlaybackParameters() },
                    eqLevels = eqLevels.toList(), eqEnabled = eqEnabled, eqBandCount = eqBandCount, eqPreamp = eqPreamp,
                    eqParametricActive = eqParametricActive,
                    showEqualizer = showEqualizer, onShowEqualizer = { showEqualizer = it },
                    showDsp = showDsp, onShowDsp = { showDsp = it },
                    showVisualizerSettings = showVisualizerSettings,
                    onShowVisualizerSettings = { showVisualizerSettings = it },
                    visualizerDisplayState = visualizerDisplayState,
                    onVisualizerDisplayMode = { setVisualizerDisplayMode(it) },
                    onCycleVisualizerDisplayMode = {
                        applyVisualizerDisplayState(
                            visualizerDisplayState.onCycleMode(
                                android.os.SystemClock.elapsedRealtime()
                            )
                        )
                    },
                    onVisualizerTouch = {
                        visualizerDisplayState = visualizerDisplayState.onTouch(
                            android.os.SystemClock.elapsedRealtime()
                        )
                    },
                    onVisualizerFadeTimer = {
                        visualizerDisplayState = visualizerDisplayState.onTimerElapsed(
                            android.os.SystemClock.elapsedRealtime()
                        )
                    },
                    onVisualizerBack = {
                        val next = visualizerDisplayState.onBack(
                            android.os.SystemClock.elapsedRealtime()
                        )
                        if (next != null) {
                            applyVisualizerDisplayState(next)
                            true
                        } else {
                            false
                        }
                    },
                    milkdropPresets = milkdropPresets,
                    milkdropFailedPresetIds = milkdropFailedPresetIds,
                    featureSettings = featureSettings,
                    onFeatureSettings = { updateFeatureSettings(it) },
                    milkdropSelectedPreset = selectedMilkdropPreset(),
                    milkdropPresetMessage = milkdropPresetMessage,
                    onSelectMilkdropPreset = { selectMilkdropPreset(it) },
                    onPreviousMilkdropPreset = {
                        stepMilkdropPreset { current, size ->
                            MilkdropPresetStore.previousIndex(current, size)
                        }
                    },
                    onNextMilkdropPreset = {
                        stepMilkdropPreset { current, size ->
                            MilkdropPresetStore.nextIndex(current, size)
                        }
                    },
                    onRandomMilkdropPreset = {
                        stepMilkdropPreset { current, size ->
                            MilkdropPresetStore.randomIndex(current, size)
                        }
                    },
                    onImportMilkdropPreset = {
                        milkdropPresetPicker.launch(arrayOf("*/*"))
                    },
                    onDeleteMilkdropPreset = { deleteMilkdropPreset(it) },
                    onMilkdropPresetResult = { preset, success ->
                        onMilkdropPresetLoadResult(preset, success)
                    },
                    onMilkdropUnavailable = {
                        milkdropEngineUnavailable = true
                        milkdropPresetMessage =
                            "Milkdrop tidak tersedia di perangkat ini (library projectM gagal dimuat)."
                    },
                    diagnostics = diagnostics, artwork = currentArtwork,
                    showBackupDialog = showBackupDialog, onShowBackupDialog = { showBackupDialog = it }, backupStatus = backupStatus,
                    showAudioOutputSettings = showAudioOutputSettings, onShowAudioOutputSettings = { showAudioOutputSettings = it },
                    onExportBackup = { backupExportPicker.launch("SHYNTAX-AUDIO-backup.zip") },
                    onImportBackup = { backupImportPicker.launch(arrayOf("application/zip", "application/octet-stream")) },
                    onRefreshSourceMetadata = { refreshSourceMetadata() },
                    visualizerMode = visualizerMode, visualizerWave = visualizerWave, visualizerFft = visualizerFft,
                    visualizerFps = visualizerFps, visualizerQuality = visualizerQuality, visualizerStatus = visualizerStatusText(),
                    onVisualizerMode = { visualizerMode = it; getSharedPreferences("shyntax_visualizer", MODE_PRIVATE).edit().putString("mode", it).apply(); refreshVisualizerController() },
                    onVisualizerFps = { visualizerFps = it; getSharedPreferences("shyntax_visualizer", MODE_PRIVATE).edit().putInt("fps", it).apply(); visualizerController?.setFrameRate(it) },
                    onVisualizerQuality = { visualizerQuality = it; getSharedPreferences("shyntax_visualizer", MODE_PRIVATE).edit().putInt("quality", it).apply(); visualizerController?.setQuality(it) },
                    dspBass = dspBass, dspTreble = dspTreble, dspWidth = dspWidth, dspLoudness = dspLoudness, reverb = reverbSettings,
                    dspCrossfeed = dspCrossfeed, dspBalance = dspBalance, dspMono = dspMono, dspDitherBits = dspDitherBits,
                    limiterEnabled = limiterEnabled,
                    onLimiterChange = { enabled ->
                        limiterEnabled = enabled
                        AudioEffectSettingsStore.saveLimiterEnabled(this, enabled)
                        AudioEffectsBridge.dispatchLimiterEnabled(enabled)
                    },
                    onDspChange = { bass, treble, width, loudness ->
                        dspBass = bass; dspTreble = treble; dspWidth = width; dspLoudness = loudness
                        if (treble != 0) eqEnabled = true
                        persistAndDispatchAudioEffects(saveDsp = true, saveEq = treble != 0)
                    },
                    onAudiophileDspChange = { crossfeed, balance, mono, ditherBits ->
                        dspCrossfeed = crossfeed.coerceIn(0, 100)
                        dspBalance = balance.coerceIn(-1f, 1f)
                        dspMono = mono
                        dspDitherBits = if (ditherBits == 16 || ditherBits == 24) ditherBits else 0
                        persistAndDispatchAudioEffects(saveDsp = true)
                    },
                    onApplyImportedProfile = { imported ->
                        applyAudioEffectSettingsSnapshot(imported.settings, imported.limiterEnabled)
                    },
                    onReverbChange = { settings ->
                        reverbSettings = settings
                        persistAndDispatchAudioEffects(saveDsp = true)
                    },
                    onEqToggle = { enabled ->
                        eqEnabled = enabled
                        persistAndDispatchAudioEffects(saveEq = true)
                    },
                    onEqBandCount = { count ->
                        eqBandCount = count
                        eqParametricActive = false
                        persistAndDispatchAudioEffects(saveEq = true)
                    },
                    onEqPreampChange = { value ->
                        eqPreamp = value.coerceIn(-12f, 12f)
                        persistAndDispatchAudioEffects(saveEq = true)
                    },
                    onEqBassBoostChange = { value ->
                        dspBass = value.coerceIn(0, 100)
                        persistAndDispatchAudioEffects(saveDsp = true)
                    },
                    onEqCustomPresetApply = { values ->
                        values.take(31).forEachIndexed { i, v -> eqLevels[i] = v.coerceIn(-12f, 12f) }
                        eqParametricActive = false
                        persistAndDispatchAudioEffects(saveEq = true)
                    },
                    onEqChange = { index, value ->
                        if (index in eqLevels.indices) eqLevels[index] = value
                        eqParametricActive = false
                        persistAndDispatchAudioEffects(saveEq = true)
                    },
                    onEqPreset = { preset ->
                        val values = when (preset) {
                            "Bass" -> listOf(6f,5f,4f,2f,0f,-1f,-2f,-2f,-1f,0f)
                            "Treble" -> listOf(-2f,-1f,0f,0f,0f,1f,3f,4f,5f,5f)
                            "Vocal" -> listOf(-2f,-1f,0f,2f,3f,3f,2f,1f,0f,-1f)
                            "Rock" -> listOf(4f,3f,1f,-1f,-2f,1f,3f,4f,4f,3f)
                            "Jazz" -> listOf(3f,2f,1f,2f,-1f,-1f,0f,1f,2f,3f)
                            "Pop" -> listOf(-1f,1f,3f,2f,0f,1f,2f,2f,1f,0f)
                            "Classical" -> listOf(4f,3f,2f,1f,-1f,-1f,0f,2f,3f,4f)
                            "Electronic" -> listOf(5f,4f,1f,-1f,-2f,0f,2f,4f,5f,4f)
                            "Acoustic" -> listOf(3f,2f,1f,1f,2f,2f,3f,3f,2f,1f)
                            else -> List(10) { 0f }
                        }
                        for (i in 0 until 31) {
                            val scaled = i * 9f / 30f
                            val low = scaled.toInt().coerceIn(0, 9)
                            val high = (low + 1).coerceAtMost(9)
                            val fraction = scaled - low
                            eqLevels[i] = values[low] + (values[high] - values[low]) * fraction
                        }
                        eqParametricActive = false
                        persistAndDispatchAudioEffects(saveEq = true)
                    },
                    parametricFrequencies = parametricFrequencies,
                    parametricGains = parametricGains,
                    parametricQs = parametricQs,
                    onParametricApply = { frequencies, gains, qs ->
                        eqParametricActive = true
                        parametricFrequencies = frequencies.toList()
                        parametricGains = gains.toList()
                        parametricQs = qs.toList()
                        eqEnabled = true
                        persistAndDispatchAudioEffects(saveEq = true)
                    },
                    onlineMetadataEnabled = onlineMetadataEnabled,
                    onOnlineMetadataEnabledChange = { enabled -> updateOnlineMetadataEnabled(enabled) },
                    themeMode = themeMode,
                    onThemeModeChange = { mode ->
                        themeMode = mode
                        ShyntaxThemeSettings.save(this, mode)
                    },
                    metadataDialogTrack = metadataDialogTrackUri?.let { uriKey ->
                        tracks.firstOrNull { it.uri.toString() == uriKey }
                    },
                    metadataDialogOnlineBusy = metadataDialogOnlineBusy,
                    metadataDialogOnlineStatus = metadataDialogOnlineStatus,
                    onOpenTrackMetadata = { track ->
                        metadataDialogOnlineStatus = ""
                        metadataDialogOnlineBusy = false
                        metadataDialogTrackUri = track.uri.toString()
                    },
                    onDismissTrackMetadata = {
                        metadataDialogTrackUri = null
                        metadataDialogOnlineStatus = ""
                    },
                    onSaveManualTrackMetadata = { uriKey, newTitle, newArtist, newAlbum ->
                        saveManualTrackMetadata(uriKey, newTitle, newArtist, newAlbum)
                        metadataDialogTrackUri = null
                        metadataDialogOnlineStatus = ""
                    },
                    onForceOnlineLookupForTrack = { uriKey ->
                        forceOnlineLookupForTrack(uriKey)
                    },
                    proFeatures = AudioProFeatures(
                        parametricFilterTypes = parametricFilterTypes,
                        onParametricApplyWithTypes = { frequencies, gains, qs, types ->
                            eqParametricActive = true
                            parametricFrequencies = frequencies.toList()
                            parametricGains = gains.toList()
                            parametricQs = qs.toList()
                            parametricFilterTypes = types.toList()
                            eqEnabled = true
                            persistAndDispatchAudioEffects(saveEq = true)
                        },
                        onAbSnapshotApply = { snap ->
                            snap.graphicLevels.take(31).forEachIndexed { i, v ->
                                if (i in eqLevels.indices) eqLevels[i] = v.coerceIn(-12f, 12f)
                            }
                            eqPreamp = snap.preampDb.coerceIn(-12f, 12f)
                            eqParametricActive = snap.parametricActive
                            parametricFrequencies = snap.parametricFrequencies.toList()
                            parametricGains = snap.parametricGains.toList()
                            parametricQs = snap.parametricQs.toList()
                            parametricFilterTypes = snap.parametricFilterTypes.toList()
                            eqEnabled = true
                            persistAndDispatchAudioEffects(saveEq = true)
                        },
                        deviceAutoProfileEnabled = deviceAutoProfileEnabled,
                        savedDeviceBuckets = savedDeviceBuckets,
                        onToggleDeviceAutoProfile = { enabled ->
                            deviceAutoProfileEnabled = enabled
                            DeviceAudioProfileStore.setAutoSwitchEnabled(this, enabled)
                            if (enabled) {
                                val route = AudioOutputMonitor.outputLayer.route
                                val currentBucket = AudioRouteBucket.fromRoute(route)
                                applySavedDeviceProfile(currentBucket, route.device?.productName)
                            }
                        },
                        onSaveDeviceProfile = { bucket ->
                            DeviceAudioProfileStore.saveProfile(
                                this,
                                bucket,
                                currentAudioEffectSettings(),
                                limiterEnabled
                            )
                            savedDeviceBuckets = DeviceAudioProfileStore.savedBuckets(this)
                        },
                        onApplyDeviceProfile = { bucket ->
                            applySavedDeviceProfile(bucket)
                        },
                        onDeleteDeviceProfile = { bucket ->
                            DeviceAudioProfileStore.deleteProfile(this, bucket)
                            savedDeviceBuckets = DeviceAudioProfileStore.savedBuckets(this)
                        },
                        savedModelProfiles = savedModelProfiles,
                        onSaveModelProfile = { bucket, deviceName ->
                            DeviceAudioProfileStore.saveModelProfile(
                                this,
                                bucket,
                                deviceName,
                                currentAudioEffectSettings(),
                                limiterEnabled
                            )
                            savedModelProfiles = DeviceAudioProfileStore.savedModelProfiles(this)
                        },
                        onApplyModelProfile = { modelKey ->
                            applySavedModelProfile(modelKey)
                        },
                        onDeleteModelProfile = { modelKey ->
                            DeviceAudioProfileStore.deleteModelProfile(this, modelKey)
                            savedModelProfiles = DeviceAudioProfileStore.savedModelProfiles(this)
                        },
                        onExportDiagnostics = { reportText ->
                            pendingDiagnosticReportText = reportText
                            diagnosticsExportPicker.launch("shyntax-audio-diagnostics.txt")
                        },
                        hasManualCover = { uriKey ->
                            @Suppress("UNUSED_VARIABLE")
                            val ver = manualCoverVersion
                            ManualCoverStore.hasManualCover(this, uriKey)
                        },
                        onPickManualCover = { uriKey ->
                            pendingManualCoverTrackUri = uriKey
                            manualCoverPicker.launch(arrayOf("image/*"))
                        },
                        onClearManualCover = { uriKey ->
                            clearManualCoverForTrack(uriKey)
                        },
                        bitPerfectUsbEnabled = bitPerfectUsbEnabled,
                        onToggleBitPerfectUsb = { enabled ->
                            updateBitPerfectUsbEnabled(enabled)
                        },
                        sleepTimerState = sleepTimerState,
                        onSleepTimerStateChange = { next ->
                            sleepTimerState = next
                        },
                        onSaveLyricsOffset = { shifted ->
                            lyricsText = shifted
                            tracks.getOrNull(currentTrackIndex)?.uri?.toString()?.let { key ->
                                getSharedPreferences("shyntax_lyrics", MODE_PRIVATE).edit()
                                    .putString(key, shifted).apply()
                            }
                            lyricsOnlineStatus = "Offset lirik disimpan."
                        },
                        onWriteFileTags = { uri, editableTags ->
                            tagWriteStatus = "Menulis tag berkas…"
                            lifecycleScope.launch(Dispatchers.IO) {
                                val res = AudioTagEditor.writeTagsToUri(this@MainActivity, uri, editableTags)
                                withContext(Dispatchers.Main) {
                                    tagWriteStatus = when (res) {
                                        is TagWriteResult.Success -> "Tag ${res.formatLabel} berhasil ditulis ke berkas."
                                        is TagWriteResult.Unsupported -> res.reason
                                        is TagWriteResult.Failure -> res.reason
                                    }
                                }
                            }
                        },
                        tagWriteStatus = tagWriteStatus,
                        trackStats = trackStats,
                        onSetTrackRating = { uriKey, rating ->
                            trackStats = TrackStatsAndRatingsStore.setRating(this, uriKey, rating)
                        },
                        excludedFolders = excludedFolders,
                        onUpdateExcludedFolders = { updated ->
                            excludedFolders = updated
                            FolderBlacklistStore.saveExcluded(this, updated)
                        },
                        milkdropFavorites = milkdropFavorites,
                        onToggleMilkdropFavorite = { preset ->
                            milkdropFavorites = MilkdropUxStore.toggleFavorite(this, preset.id)
                        },
                        milkdropPresetLocked = milkdropPresetLocked,
                        onToggleMilkdropPresetLock = {
                            milkdropPresetLocked = !milkdropPresetLocked
                            MilkdropUxStore.setLocked(this, milkdropPresetLocked)
                        },
                        milkdropBeatSensitivity = milkdropBeatSensitivity,
                        onMilkdropBeatSensitivityChange = { next ->
                            milkdropBeatSensitivity = MilkdropUxStore.saveBeatSensitivity(this, next)
                        },
                        lockScreenSettings = lockScreenSettings,
                        onLockScreenSettingsChange = { next ->
                            lockScreenSettings = next
                            LockScreenControlStore.save(this, next)
                            applyLockScreenWindowFlags()
                        },
                        scrobbleSettings = scrobbleSettings,
                        onScrobbleSettingsChange = { next ->
                            val safe = next.sanitized()
                            scrobbleSettings = safe
                            ScrobbleSettingsStore.save(this, safe)
                        },
                        globalEqStatus = globalEqStatus,
                        onToggleGlobalEq = { enabled ->
                            globalEqStatus = GlobalEqController.setEnabled(
                                context = this,
                                enabled = enabled,
                                settings = currentAudioEffectSettings(),
                                limiterEnabled = limiterEnabled,
                                shyntaxIsPlaying = playing
                            )
                        },
                        replayGainScanBusy = replayGainScanBusy,
                        replayGainScanStatus = replayGainScanStatus,
                        replayGainScannedCount = replayGainScannedCount,
                        onScanActiveTrackLufs = {
                            val active = tracks.getOrNull(currentTrackIndex)
                            if (active != null) {
                                startOfflineReplayGainScan(listOf(active))
                            } else {
                                replayGainScanStatus = "Pilih atau putar lagu dulu untuk memindai LUFS."
                            }
                        },
                        onScanAllTracksLufs = {
                            startOfflineReplayGainScan(tracks.toList())
                        },
                        onCancelLufsScan = {
                            cancelOfflineReplayGainScan()
                        }
                    )
                )
            }
        }
        lifecycleScope.launch {
            delay(700)
            libraryRestoreJob?.join()
            requestMusicScan()
        }
    }

    private fun requestMusicScan(force: Boolean = false) {
        // On launch, restore the saved library and do not walk the whole folder again.
        // A deliberate Rescan action passes force=true to discover added/removed files.
        val prefs = getSharedPreferences("shyntax_music_folder", MODE_PRIVATE)
        val savedTree = prefs.getString("tree_uri", null)
        if (savedTree.isNullOrBlank()) {
            scanStatus = "Pilih folder musik untuk mulai memindai."
            musicFolderPicker.launch(null)
            return
        }

        val hasCompletedScan = prefs.contains("scan_metadata_index") &&
            prefs.contains("scanned_track_uris")
        val scannedTree = prefs.getString("scanned_tree_uri", null)
        val samePreviouslyScannedFolder = scannedTree == savedTree ||
            (scannedTree == null && hasCompletedScan) // Migrate libraries scanned by older versions.
        if (!force && hasCompletedScan && samePreviouslyScannedFolder) {
            scanStatus = "Perpustakaan dimuat dari penyimpanan. Tekan Rescan jika ingin mencari lagu baru."
            return
        }

        scanMediaLibrary(Uri.parse(savedTree))
    }

    private fun scanMediaLibrary(treeUri: Uri, isNewFolder: Boolean = false) {
        scanStatus = "Memindai folder musik yang dipilih…"
        lifecycleScope.launch {
            libraryRestoreJob?.join()
            scanMutex.withLock {
            scanStatus = "Memindai folder musik yang dipilih…"
            val existingTracks = tracks.toList()
            val prefs = getSharedPreferences("shyntax_music_folder", MODE_PRIVATE)
            val oldScanned = prefs.getStringSet("scanned_track_uris", emptySet()).orEmpty().toSet()
            val oldIndexText = prefs.getString("scan_metadata_index", null)
            val scanOutcome = runCatching {
            withContext(Dispatchers.IO) {
                val root = DocumentFile.fromTreeUri(this@MainActivity, treeUri)
                    ?: return@withContext null
                val supported = setOf(
                    "mp3", "flac", "wav", "m4a", "aac", "ogg", "opus", "wma",
                    "aif", "aiff", "aifc", "alac", "dsf", "dff", "wv", "ape"
                )
                val reusable = existingTracks.filter { it.cueSource.isBlank() }.associateBy { it.uri.toString() }
                val oldIndex = runCatching { oldIndexText?.let(::JSONObject) ?: JSONObject() }.getOrDefault(JSONObject())
                val newIndex = JSONObject()
                val result = mutableListOf<Track>()
                var reusedCount = 0
                var readCount = 0

                fun visit(directory: DocumentFile, relative: String, depth: Int) {
                    if (depth > 20) return
                    val children = directory.listFiles()
                    val subDirs = mutableListOf<Pair<DocumentFile, String>>()
                    val audioFiles = mutableListOf<Pair<DocumentFile, String>>()
                    val cueFiles = mutableListOf<Pair<DocumentFile, String>>()

                    children.forEach { child ->
                        val name = child.name ?: return@forEach
                        when {
                            child.isDirectory -> subDirs.add(child to name)
                            child.isFile -> {
                                val ext = name.substringAfterLast('.', "").lowercase()
                                if (ext in supported) {
                                    audioFiles.add(child to name)
                                } else if (ext == "cue") {
                                    cueFiles.add(child to name)
                                }
                            }
                        }
                    }

                    val folder = relative.ifBlank { root.name ?: "Musik" }
                    val folderDisplayName = folder.substringAfterLast('/')
                    val cueConsumedAudioUris = mutableSetOf<String>()

                    cueFiles.forEach { (cueDoc, cueName) ->
                        val rawCue = runCatching {
                            contentResolver.openInputStream(cueDoc.uri)?.bufferedReader()?.use { reader ->
                                val buf = CharArray(CueSheetParser.MAX_CUE_CHARS)
                                val count = reader.read(buf)
                                if (count > 0) String(buf, 0, count) else null
                            }
                        }.getOrNull() ?: return@forEach
                        val parsed = CueSheetParser.parse(rawCue) ?: return@forEach
                        if (parsed.tracks.size < 2) return@forEach

                        val backingDurationCache = mutableMapOf<String, Long>()
                        parsed.tracks.forEach { entry ->
                            val targetName = entry.backingFileName.substringAfterLast('/').substringAfterLast('\\')
                            val targetStem = targetName.substringBeforeLast('.')
                            val matched = audioFiles.firstOrNull { (_, n) -> n.equals(targetName, ignoreCase = true) }
                                ?: audioFiles.firstOrNull { (_, n) -> n.substringBeforeLast('.').equals(targetStem, ignoreCase = true) }
                                ?: if (audioFiles.size == 1) audioFiles.first() else null
                            val (backingDoc, backingName) = matched ?: return@forEach
                            val backingKey = backingDoc.uri.toString()
                            val backingDur = backingDurationCache.getOrPut(backingKey) {
                                runCatching {
                                    readTrack(backingDoc.uri, displayNameHint = backingName, folderPathHint = folder)?.durationMs
                                }.getOrNull() ?: 0L
                            }
                            val effectiveDuration = when {
                                entry.estimatedDurationMs > 0L -> entry.estimatedDurationMs
                                backingDur > entry.clipStartMs -> backingDur - entry.clipStartMs
                                else -> 0L
                            }
                            cueConsumedAudioUris.add(backingKey)
                            result.add(
                                Track(
                                    uri = backingDoc.uri,
                                    title = entry.title,
                                    artist = entry.artist.ifBlank { parsed.albumPerformer.ifBlank { "Artis tidak diketahui" } },
                                    album = entry.album.ifBlank { parsed.albumTitle.ifBlank { folderDisplayName } },
                                    durationMs = effectiveDuration,
                                    folderPath = folder,
                                    folderName = folderDisplayName,
                                    genre = entry.genre.ifBlank { parsed.genre },
                                    year = entry.year.ifBlank { parsed.year },
                                    titleSource = MetadataSource.EMBEDDED_TAG,
                                    artistSource = MetadataSource.EMBEDDED_TAG,
                                    albumSource = MetadataSource.EMBEDDED_TAG,
                                    clipStartMs = entry.clipStartMs,
                                    clipEndMs = entry.clipEndMs,
                                    cueSource = cueName
                                )
                            )
                        }
                    }

                    audioFiles.forEach { (child, name) ->
                        val uri = child.uri
                        val key = uri.toString()
                        if (key in cueConsumedAudioUris) return@forEach
                        val size = child.length()
                        val modified = child.lastModified()
                        val previous = oldIndex.optJSONObject(key)
                        val cachedTrack = reusable[key]
                        val metadataAvailable = size > 0L && modified > 0L
                        val unchanged = metadataAvailable && previous != null && cachedTrack != null &&
                            previous.optLong("size", -1L) == size &&
                            previous.optLong("modified", -1L) == modified
                        val track = if (unchanged) {
                            reusedCount++
                            cachedTrack!!
                        } else {
                            readCount++
                            val fresh = runCatching {
                                readTrack(uri, displayNameHint = name, folderPathHint = folder)
                            }.getOrNull()
                            if (fresh != null && cachedTrack != null) {
                                MetadataPrecedence.mergeTrack(
                                    existing = cachedTrack.toCachedTrack(),
                                    fresh = fresh.toCachedTrack()
                                ).toTrack() ?: fresh
                            } else {
                                fresh
                            }
                        } ?: return@forEach
                        if (metadataAvailable) {
                            newIndex.put(key, JSONObject().put("size", size).put("modified", modified))
                        }
                        result.add(track.copy(folderPath = folder, folderName = folderDisplayName))
                    }

                    subDirs.forEach { (child, name) ->
                        visit(child, if (relative.isBlank()) name else "$relative/$name", depth + 1)
                    }
                }

                visit(root, "", 0)
                Triple(result.sortedBy { it.title.lowercase() }, newIndex.toString(), reusedCount to readCount)
            }
            }
            val scanResult = scanOutcome.getOrNull()

            if (scanResult == null) {
                if (scanOutcome.exceptionOrNull() is SecurityException) {
                    prefs.edit().remove("tree_uri").apply()
                    scanStatus = "Izin folder musik hilang. Pilih ulang folder musikmu lewat tombol folder."
                } else {
                    scanStatus = "Folder musik tidak dapat dibuka. Periksa izin folder lalu coba lagi."
                }
                return@launch
            }
            val discovered = scanResult.first
            val discoveredUris = discovered.map { it.uri.toString() }.toSet()
            val favorites = existingTracks.associate { it.identityKey to it.isFavorite }
            val retained = existingTracks.filter { existing ->
                val key = existing.uri.toString()
                // The library mirrors the selected folder only: tracks left over from
                // the earlier device-wide scan are dropped; manual imports are kept.
                key !in oldScanned && !key.startsWith("content://media/external/audio/media/")
            }
            tracks.clear()
            tracks.addAll((retained + discovered).distinctBy { it.identityKey }
                .map { it.copy(isFavorite = favorites[it.identityKey] ?: it.isFavorite) })
            prefs.edit()
                .putStringSet("scanned_track_uris", discoveredUris)
                .putString("scan_metadata_index", scanResult.second)
                .putString("scanned_tree_uri", treeUri.toString())
                .apply()
            saveLibrary()
            scheduleOnlineEnrichment()
            val (reused, reread) = scanResult.third
            scanStatus = if (discovered.isEmpty()) {
                "Folder dipindai: tidak ada file audio yang didukung."
            } else {
                "Pemindaian selesai: ${discovered.size} lagu · ${reused} digunakan dari cache · ${reread} dibaca ulang."
            }
            if (tracks.isNotEmpty() && controller?.mediaItemCount == 0) playTrack(0)
            }
        }
    }

    private fun chooseMusicFolder() {
        val current = getSharedPreferences("shyntax_music_folder", MODE_PRIVATE).getString("tree_uri", null)
        musicFolderPicker.launch(current?.let { Uri.parse(it) })
    }

    private fun refreshSourceMetadata(uri: Uri? = tracks.getOrNull(currentTrackIndex)?.uri) {
        sourceProbeJob?.cancel()
        if (uri == null) {
            sourceFallbackProbe = null
            return
        }
        val uriText = uri.toString()
        sourceProbeJob = lifecycleScope.launch {
            val probe = withContext(Dispatchers.IO) {
                val aiffHeader = runCatching {
                    contentResolver.openInputStream(uri)?.use { stream ->
                        AiffHeaderParser.parse(stream)
                    }
                }.getOrNull()
                if (aiffHeader != null) {
                    return@withContext SourceMetadataFallbackProbe(
                        uri = uriText,
                        aiffHeader = aiffHeader,
                        extractorFallback = null,
                        errorDetail = null
                    )
                }
                val extractor = MediaExtractor()
                try {
                    extractor.setDataSource(this@MainActivity, uri, null)
                    var found: ExtractorFormatSnapshot? = null
                    for (index in 0 until extractor.trackCount) {
                        val format = extractor.getTrackFormat(index)
                        val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                        if (!mime.startsWith("audio/")) continue
                        found = ExtractorFormatSnapshot(
                            mimeType = mime,
                            sampleRateHz = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) format.getInteger(MediaFormat.KEY_SAMPLE_RATE) else null,
                            channelCount = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else null,
                            bitrateBps = if (format.containsKey(MediaFormat.KEY_BIT_RATE)) format.getInteger(MediaFormat.KEY_BIT_RATE) else null,
                            androidPcmEncoding = if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) format.getInteger(MediaFormat.KEY_PCM_ENCODING) else null
                        )
                        break
                    }
                    SourceMetadataFallbackProbe(
                        uri = uriText,
                        aiffHeader = null,
                        extractorFallback = found,
                        errorDetail = if (found == null) "track audio tidak dikenali MediaExtractor Android" else null
                    )
                } catch (error: Exception) {
                    SourceMetadataFallbackProbe(
                        uri = uriText,
                        aiffHeader = null,
                        extractorFallback = null,
                        errorDetail = error.message ?: "format atau provider tidak didukung"
                    )
                } finally {
                    runCatching { extractor.release() }
                }
            }
            if (tracks.getOrNull(currentTrackIndex)?.uri == uri) {
                sourceFallbackProbe = probe
            }
        }
    }

    private fun loadLyricsForCurrentTrack() {
        lyricsOnlineStatus = ""
        val track = tracks.getOrNull(currentTrackIndex) ?: run {
            lyricsText = ""
            return
        }
        val trackUri = track.uri
        // A manually imported lyric is an explicit override. Otherwise read embedded tags off the UI thread.
        val manualLyrics = getSharedPreferences("shyntax_lyrics", MODE_PRIVATE)
            .getString(trackUri.toString(), null)
        if (!manualLyrics.isNullOrBlank()) {
            lyricsText = manualLyrics
            return
        }
        lyricsText = ""
        lifecycleScope.launch {
            val embedded = withContext(Dispatchers.IO) {
                EmbeddedLyricsReader.read(contentResolver, trackUri)
            }.orEmpty()
            // Ignore a slow read if the user has already changed to another track.
            if (tracks.getOrNull(currentTrackIndex)?.uri == trackUri) {
                lyricsText = embedded
            }
        }
    }

    /** Fetches lyrics for the current track from LRCLIB (free, no API key) and stores
     *  the result as the track's lyrics override, exactly like a manual import. */
    private fun fetchOnlineLyrics() {
        val track = tracks.getOrNull(currentTrackIndex) ?: return
        val trackUri = track.uri
        lyricsOnlineStatus = "Mencari lirik online…"
        lifecycleScope.launch {
            val found = withContext(Dispatchers.IO) { fetchLrclibLyrics(track) }
            if (tracks.getOrNull(currentTrackIndex)?.uri != trackUri) return@launch
            if (found != null) {
                lyricsText = found
                getSharedPreferences("shyntax_lyrics", MODE_PRIVATE).edit()
                    .putString(trackUri.toString(), found).apply()
                lyricsOnlineStatus = "Lirik online ditemukan dan disimpan."
            } else {
                lyricsOnlineStatus = "Lirik online tidak ditemukan untuk lagu ini."
            }
        }
    }

    private fun fetchLrclibLyrics(track: Track): String? {
        fun clean(value: String): String = value
            .replace(Regex("""\(.*?\)|\[.*?]"""), " ")
            .replace(Regex("""\s+"""), " ").trim()
        fun request(url: String): String? = runCatching {
            val connection = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 10000
                readTimeout = 10000
                setRequestProperty("User-Agent", "ShyntaxAudio/1.6 (https://github.com/PedjoeangSolo/shyntax-audio)")
            }
            if (connection.responseCode in 200..299)
                connection.inputStream.bufferedReader().use { it.readText() } else null
        }.getOrNull()
        val title = clean(track.title)
        val artist = clean(track.artist)
        if (title.isBlank()) return null
        val durationSec = (track.durationMs / 1000L).coerceAtLeast(0L)
        // 1) Exact lookup by title + artist + album + duration.
        val getUrl = "https://lrclib.net/api/get?artist_name=${URLEncoder.encode(artist, "UTF-8")}" +
            "&track_name=${URLEncoder.encode(title, "UTF-8")}" +
            "&album_name=${URLEncoder.encode(clean(track.album), "UTF-8")}" +
            "&duration=$durationSec"
        request(getUrl)?.let { body ->
            runCatching {
                val json = JSONObject(body)
                val synced = json.optString("syncedLyrics")
                if (synced.isNotBlank()) return synced
                val plain = json.optString("plainLyrics")
                if (plain.isNotBlank()) return plain
            }
        }
        // 2) Fallback: search, preferring a synced result whose duration is closest.
        val searchUrl = "https://lrclib.net/api/search?track_name=${URLEncoder.encode(title, "UTF-8")}" +
            "&artist_name=${URLEncoder.encode(artist, "UTF-8")}"
        val body = request(searchUrl) ?: return null
        return runCatching {
            val results = org.json.JSONArray(body)
            var bestSynced: String? = null
            var bestDiff = Long.MAX_VALUE
            var firstPlain: String? = null
            for (i in 0 until results.length()) {
                val item = results.optJSONObject(i) ?: continue
                val synced = item.optString("syncedLyrics")
                val candidateMs = (item.optDouble("duration", 0.0) * 1000).toLong()
                val diff = kotlin.math.abs(candidateMs - track.durationMs)
                if (synced.isNotBlank() && diff < bestDiff) {
                    bestDiff = diff
                    bestSynced = synced
                }
                if (firstPlain == null) {
                    val plain = item.optString("plainLyrics")
                    if (plain.isNotBlank()) firstPlain = plain
                }
            }
            bestSynced ?: firstPlain
        }.getOrNull()
    }

    private fun persistLastPlayback(player: Player) {
        val uri = player.currentMediaItem?.localConfiguration?.uri?.toString() ?: return
        val meta = player.currentMediaItem?.mediaMetadata
        val queueUris = if (playbackQueue.isNotEmpty()) {
            playbackQueue.map { it.uri.toString() }
        } else {
            (0 until player.mediaItemCount).mapNotNull { idx ->
                player.getMediaItemAt(idx).localConfiguration?.uri?.toString()
            }
        }
        val editor = getSharedPreferences("shyntax_playback_state", MODE_PRIVATE).edit()
            .putString("last_uri", uri)
            .putLong("last_position", player.currentPosition.coerceAtLeast(0L))
            .putBoolean("was_playing", player.playWhenReady && player.playbackState != Player.STATE_ENDED)
            // Metadata ikut disimpan supaya restore cepat tidak menunggu pustaka.
            .putString("last_title", meta?.title?.toString() ?: "")
            .putString("last_artist", meta?.artist?.toString() ?: "")
            .putString("last_album", meta?.albumTitle?.toString() ?: "")
        if (queueUris.size > 1 || fastRestoredUri == null || fastQueueExpanded) {
            editor.putString(
                PlaybackQueuePersistence.KEY_QUEUE_URIS,
                PlaybackQueuePersistence.serializeQueueUris(queueUris)
            )
        }
        editor.apply()
    }

    private var controllerConnecting = false

    private fun registerPlaybackListener(player: MediaController) {
        player.addListener(object : androidx.media3.common.Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                playing = isPlaying
                refreshVisualizerController()
                if (GlobalEqController.isEnabled(this@MainActivity)) {
                    globalEqStatus = GlobalEqController.sync(
                        this@MainActivity,
                        currentAudioEffectSettings(),
                        limiterEnabled,
                        isPlaying
                    )
                }
                tracks.getOrNull(currentTrackIndex)?.let { active ->
                    ScrobbleManager.onPlayStateChanged(
                        context = this@MainActivity,
                        title = active.title,
                        artist = active.artist,
                        album = active.album,
                        durationMs = player.duration.takeIf { it > 0 } ?: active.durationMs,
                        positionMs = player.currentPosition.coerceAtLeast(0L),
                        isPlaying = isPlaying
                    )
                }
                if (!isPlaying) persistLastPlayback(player)
            }
            override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
                currentTitle = mediaMetadata.title?.toString() ?: "SHYNTAX AUDIO"
            }
            override fun onPlaybackStateChanged(playbackState: Int) {
                duration = player.duration.takeIf { it > 0 } ?: 0L
            }
            override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
                shuffleEnabled = shuffleModeEnabled
            }
            override fun onRepeatModeChanged(newRepeatMode: Int) {
                repeatMode = newRepeatMode
            }
            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                var deepest: Throwable = error
                var cause = error.cause
                while (cause != null && cause !== deepest) {
                    deepest = cause
                    cause = cause.cause
                }
                scanStatus = if (deepest === error) {
                    "Gagal memutar lagu: ${error.message ?: "kesalahan pemutar"}"
                } else {
                    "Gagal memutar lagu: ${deepest.javaClass.simpleName}: ${deepest.message ?: error.message ?: "kesalahan pemutar"}"
                }
                // A single restored item that can no longer be read (e.g. its folder
                // permission was revoked) must not poison every following launch.
                if (player.mediaItemCount <= 1) {
                    getSharedPreferences("shyntax_playback_state", MODE_PRIVATE).edit().remove("last_uri").apply()
                    player.stop()
                }
            }
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                crossfadePrepareJob?.cancel()
                crossfadePrepareJob = null
                preparedCrossfadeTail = null
                crossfadePreparedUri = null
                crossfadeTriggeredUri = null
                if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED) {
                    CrossfadeTailMailbox.requestClear()
                }
                if (sleepTimerState.mode == SleepTimerMode.END_OF_TRACK &&
                    reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO
                ) {
                    player.pause()
                    sleepTimerState = SleepTimerState.OFF
                }
                val queueIndex = player.currentMediaItemIndex.coerceAtLeast(0)
                val queueTrack = playbackQueue.getOrNull(queueIndex)
                currentTrackIndex = queueTrack
                    ?.let { qt ->
                        tracks.indexOfFirst {
                            it.uri == qt.uri && it.clipStartMs == qt.clipStartMs && it.clipEndMs == qt.clipEndMs
                        }
                    }
                    ?.takeIf { it >= 0 } ?: queueIndex
                abRepeatStart = null
                abRepeatEnd = null
                tracks.getOrNull(currentTrackIndex)?.let {
                    recordPlayedTrack(it.uri)
                    readReplayGain(it.uri)
                    ScrobbleManager.onTrackStarted(
                        context = this@MainActivity,
                        trackKey = trackScrobbleKey(it),
                        title = it.title,
                        artist = it.artist,
                        album = it.album,
                        durationMs = it.durationMs
                    )
                }
                AudioAnalysisState.reset()
                loadLyricsForCurrentTrack()
                tracks.getOrNull(currentTrackIndex)?.let { track ->
                    refreshSourceMetadata(track.uri)
                    loadArtwork(track)
                    scheduleOnlineEnrichment(priorityUri = track.uri.toString())
                }
            }
        })
    }

    /** Runs [action] with the connected controller, connecting to the service first when needed. */
    private fun withController(action: (MediaController) -> Unit) {
        val current = controller
        if (current != null) {
            action(current)
            return
        }
        pendingControllerActions.add(action)
        if (controllerConnecting) return
        controllerConnecting = true
        val token = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        val future = MediaController.Builder(this, token).buildAsync()
        future.addListener({
            val connected = runCatching { future.get() }.getOrNull()
            controllerConnecting = false
            if (connected == null) {
                pendingControllerActions.clear()
                return@addListener
            }
            val isFirstConnection = controller == null
            controller = connected
            if (isFirstConnection) {
                registerPlaybackListener(connected)
                applyPlaybackParameters()
                if (connected.mediaItemCount == 0 && pendingControllerActions.isEmpty()) {
                    scheduleRestoreLastPlayback()
                }
            }
            val actions = pendingControllerActions.toList()
            pendingControllerActions.clear()
            actions.forEach { it(connected) }
        }, MoreExecutors.directExecutor())
    }

    private fun togglePlayback() {
        withController { current ->
            if (current.mediaItemCount == 0) {
                scheduleRestoreLastPlayback(forcePlay = true)
                return@withController
            }
            if (current.isPlaying) current.pause() else current.play()
        }
    }

    private var fastRestoredUri: String? = null
    private var fastQueueExpanded = false

    private fun scheduleRestoreLastPlayback(forcePlay: Boolean = false) {
        val prefs = getSharedPreferences("shyntax_playback_state", MODE_PRIVATE)
        val savedUri = prefs.getString("last_uri", null)
        val decision = FastRestorePolicy.decide(
            savedUri = savedUri,
            libraryRestoreFinished = libraryRestoreFinished,
            forcePlay = forcePlay,
            wasPlaying = prefs.getBoolean("was_playing", false)
        )
        when (decision.action) {
            FastRestorePolicy.Action.NONE -> Unit
            FastRestorePolicy.Action.RESTORE_NOW -> {
                if (savedUri.isNullOrBlank()) {
                    if (tracks.isNotEmpty()) playTrack(0)
                } else {
                    // Langsung, tanpa menunggu pustaka. Antrean diperluas
                    // nanti saat pustaka selesai (expandFastRestoredQueue).
                    val restored = restoreLastPlayback(forcePlay = forcePlay)
                    if (!restored && forcePlay) {
                        if (libraryRestoreFinished) {
                            if (tracks.isNotEmpty()) playTrack(0)
                        } else {
                            lifecycleScope.launch {
                                libraryRestoreJob?.join()
                                val player = controller ?: return@launch
                                if (player.mediaItemCount == 0 && tracks.isNotEmpty()) playTrack(0)
                            }
                        }
                    }
                }
            }
            FastRestorePolicy.Action.WAIT_FOR_LIBRARY -> {
                lifecycleScope.launch {
                    libraryRestoreJob?.join()
                    val player = controller ?: return@launch
                    if (player.mediaItemCount == 0 && tracks.isNotEmpty()) playTrack(0)
                }
            }
        }
    }

    /**
     * Pustaka selesai dimuat sesudah restore cepat: perluas antrean satu
     * lagu menjadi seluruh pustaka tanpa mengganggu yang sedang diputar.
     */
    private fun expandFastRestoredQueue() {
        val player = controller ?: return
        val uriText = fastRestoredUri ?: return
        val activeIndex = tracks.indexOfFirst { it.uri.toString() == uriText }
        fun itemOf(track: Track) = buildMediaItemForTrack(track)

        if (!fastQueueExpanded && player.mediaItemCount == 1 && playbackQueue.size <= 1) {
            val savedQueueUris = PlaybackQueuePersistence.parseQueueUris(
                getSharedPreferences("shyntax_playback_state", MODE_PRIVATE)
                    .getString(PlaybackQueuePersistence.KEY_QUEUE_URIS, null)
            )
            val resolvedCustom = PlaybackQueuePersistence.resolveSavedQueue(
                savedUris = savedQueueUris,
                libraryTracks = tracks,
                activeUri = uriText
            )
            if (resolvedCustom != null) {
                val (customQueue, customIndex) = resolvedCustom
                fastQueueExpanded = true
                val before = customQueue.subList(0, customIndex).map(::itemOf)
                val after = customQueue.subList(customIndex + 1, customQueue.size).map(::itemOf)
                if (before.isNotEmpty()) player.addMediaItems(0, before)
                if (after.isNotEmpty()) player.addMediaItems(after)
                playbackQueue.clear()
                playbackQueue.addAll(customQueue)
                if (activeIndex >= 0) {
                    currentTrackIndex = activeIndex
                    tracks.getOrNull(activeIndex)?.let {
                        loadArtwork(it); loadLyricsForCurrentTrack(); refreshSourceMetadata(it.uri)
                    }
                }
                return
            }
        }

        val expansion = FastRestorePolicy.queueExpansion(
            playerItemCount = player.mediaItemCount,
            playbackQueueSize = playbackQueue.size,
            activeIndexInLibrary = activeIndex,
            librarySize = tracks.size,
            alreadyExpanded = fastQueueExpanded
        ) ?: run {
            // Tetap sinkronkan indeks/artwork bila lagunya ketemu.
            if (activeIndex >= 0 && player.mediaItemCount == 1) {
                currentTrackIndex = activeIndex
                tracks.getOrNull(activeIndex)?.let {
                    loadArtwork(it); loadLyricsForCurrentTrack(); refreshSourceMetadata(it.uri)
                }
            }
            return
        }
        fastQueueExpanded = true
        val before = tracks.subList(0, expansion.first).map(::itemOf)
        val after = tracks.subList(activeIndex + 1, tracks.size).map(::itemOf)
        if (before.isNotEmpty()) player.addMediaItems(0, before)
        if (after.isNotEmpty()) player.addMediaItems(after)
        playbackQueue.clear()
        playbackQueue.addAll(tracks)
        currentTrackIndex = activeIndex
        tracks.getOrNull(activeIndex)?.let {
            loadArtwork(it); loadLyricsForCurrentTrack(); refreshSourceMetadata(it.uri)
        }
    }

    private fun restoreLastPlayback(forcePlay: Boolean = false): Boolean {
        val prefs = getSharedPreferences("shyntax_playback_state", MODE_PRIVATE)
        val uriText = prefs.getString("last_uri", null) ?: return false
        val uri = runCatching { Uri.parse(uriText) }.getOrNull() ?: return false
        // A saved folder (SAF) item whose permission was revoked can never play again;
        // drop it instead of preparing an unreadable item on every launch.
        if (uriText.contains("/document/") || uriText.contains("/tree/")) {
            val readable = runCatching { contentResolver.openInputStream(uri)?.use { } }.isSuccess
            if (!readable) {
                prefs.edit().remove("last_uri").apply()
                return false
            }
        }
        val savedPosition = prefs.getLong("last_position", 0L).coerceAtLeast(0L)
        val shouldResume = prefs.getBoolean("was_playing", false)
        val track = tracks.firstOrNull { it.uri == uri || it.uri.toString() == uriText }
        val resolvedTitle = LibraryCache.resolvePlaybackTitle(
            matchedTitle = track?.title ?: prefs.getString("last_title", null)?.takeIf { it.isNotBlank() },
            fallbackLastPathSegment = uri.lastPathSegment
        )
        val metadata = MediaMetadata.Builder()
            .setTitle(resolvedTitle)
            .setArtist(track?.artist ?: prefs.getString("last_artist", "") ?: "")
            .setAlbumTitle(track?.album ?: prefs.getString("last_album", "") ?: "")
            .build()
        val item = if (track != null && (track.clipStartMs > 0L || track.clipEndMs > 0L)) {
            buildMediaItemForTrack(track)
        } else {
            MediaItem.Builder().setUri(uri).setMediaMetadata(metadata).build()
        }
        val player = controller ?: return false
        currentTitle = resolvedTitle
        fastRestoredUri = uriText
        fastQueueExpanded = false
        player.setMediaItem(item, savedPosition)
        playbackQueue.clear()
        track?.let {
            playbackQueue.add(it)
            currentTrackIndex = tracks.indexOfFirst { saved ->
                saved.uri == uri || saved.uri.toString() == uriText
            }.coerceAtLeast(0)
            loadLyricsForCurrentTrack()
            loadArtwork(it)
            refreshSourceMetadata(it.uri)
        }
        if (libraryRestoreFinished && tracks.isNotEmpty()) {
            expandFastRestoredQueue()
        }
        player.prepare()
        if (forcePlay || shouldResume) player.play() else player.pause()
        return true
    }

    private fun applyPlaybackParameters() {
        val pitch = Math.pow(2.0, pitchSemitones / 12.0).toFloat()
        controller?.playbackParameters = PlaybackParameters(playbackSpeed, pitch)
        BitPerfectUsbController.updatePlaybackParameters(playbackSpeed, pitchSemitones)
        if (!bitPerfectUsbEnabled) {
            getSharedPreferences("shyntax_playback", MODE_PRIVATE).edit()
                .putFloat("speed", playbackSpeed).putInt("pitch", pitchSemitones).apply()
        }
    }

    private fun updateBitPerfectUsbEnabled(enabled: Boolean) {
        if (enabled == bitPerfectUsbEnabled) return
        if (enabled && android.os.Build.VERSION.SDK_INT < 34) return
        // Pause before bypassing any attenuation. Only an explicit Play resumes audio.
        if (enabled) {
            withController { it.pause() }
        } else {
            BitPerfectUsbController.setEnabled(this, false)
        }
        bitPerfectUsbEnabled = enabled
        val playback = PlaybackSettings.load(this, enabled)
        AudioEffectsBridge.dispatchDspMode(playback.dspMode)
        AudioEffectsBridge.dispatchResamplerSettings(playback.resampler)
        playbackSpeed = playback.speed
        pitchSemitones = playback.pitch
        applyPlaybackParameters()
        if (enabled) BitPerfectUsbController.setEnabled(this, true)
        // AudioTrack attributes and a configured resampler cannot change in place.
        // Media3 stop/prepare keeps the queue, current item, position and playWhenReady.
        controller?.let { player ->
            if (player.playbackState == Player.STATE_READY || player.playbackState == Player.STATE_BUFFERING) {
                player.stop()
                player.prepare()
            }
        }
        AudioOutputMonitor.refreshOutputNow()
    }

    // --- Visualizer background + Milkdrop ---

    /**
     * Loop FFT canvas hanya jalan bila benar-benar dibutuhkan: mode
     * tampilan bukan Mati, mode visual bukan Milkdrop (Milkdrop membaca
     * PCM langsung dari feed), dan lagu sedang diputar.
     */
    private fun refreshVisualizerController() {
        val active = playing &&
            visualizerDisplayState.visualizerActive &&
            visualizerMode != VISUALIZER_MODE_MILKDROP
        visualizerController?.onPlayingChanged(active)
    }

    private fun visualizerStatusText(): String = when {
        !visualizerDisplayState.visualizerActive -> "Visualizer mati"
        visualizerMode == VISUALIZER_MODE_MILKDROP && milkdropEngineUnavailable ->
            "Milkdrop tidak tersedia di perangkat ini (library projectM gagal dimuat)"
        visualizerMode == VISUALIZER_MODE_MILKDROP ->
            selectedMilkdropPreset()?.let { "Milkdrop: ${it.displayName}" } ?: "Milkdrop (projectM)"
        else -> visualizerStatus
    }

    private fun selectedMilkdropPreset(): MilkdropPreset? {
        val index = MilkdropPresetStore.indexOfId(milkdropPresets, milkdropSelectedPresetId)
        return milkdropPresets.getOrNull(index)
    }

    private fun setVisualizerDisplayMode(mode: VisualizerDisplayMode) {
        applyVisualizerDisplayState(
            visualizerDisplayState.onModeSelected(
                mode, android.os.SystemClock.elapsedRealtime()
            )
        )
    }

    private fun applyVisualizerDisplayState(state: VisualizerDisplayState) {
        visualizerDisplayState = state
        getSharedPreferences("shyntax_visualizer", MODE_PRIVATE).edit()
            .putString("display_mode", state.mode.prefValue).apply()
        refreshVisualizerController()
    }

    /** Ekstrak preset bawaan + pindai preset pengguna, di luar main thread. */
    private fun refreshMilkdropPresets(selectId: String? = null) {
        lifecycleScope.launch(Dispatchers.IO) {
            val bundled = MilkdropBundledPresets.extract(this@MainActivity)
            val user = MilkdropPresetStore.scanUserPresets(
                MilkdropBundledPresets.userDir(this@MainActivity)
            )
            withContext(Dispatchers.Main) {
                milkdropPresets = bundled + user
                if (selectId != null) {
                    milkdropSelectedPresetId = selectId
                } else if (milkdropPresets.none { it.id == milkdropSelectedPresetId }) {
                    milkdropSelectedPresetId = milkdropPresets.firstOrNull()?.id
                }
            }
        }
    }

    private fun selectMilkdropPreset(preset: MilkdropPreset) {
        // Memilih preset berarti memakai Milkdrop, apa pun mode visual
        // sebelumnya (beta.5: preset tidak lagi tersembunyi di balik mode).
        if (visualizerMode != VISUALIZER_MODE_MILKDROP) {
            visualizerMode = VISUALIZER_MODE_MILKDROP
            getSharedPreferences("shyntax_visualizer", MODE_PRIVATE).edit()
                .putString("mode", VISUALIZER_MODE_MILKDROP).apply()
            refreshVisualizerController()
        }
        milkdropSelectedPresetId = preset.id
        milkdropPresetMessage = ""
        getSharedPreferences("shyntax_visualizer", MODE_PRIVATE).edit()
            .putString("milkdrop_preset_id", preset.id).apply()
    }

    private fun stepMilkdropPreset(step: (Int, Int) -> Int) {
        if (milkdropPresets.isEmpty()) return
        val current = MilkdropPresetStore.indexOfId(milkdropPresets, milkdropSelectedPresetId)
        val next = step(current, milkdropPresets.size)
        milkdropPresets.getOrNull(next)?.let { selectMilkdropPreset(it) }
    }

    private fun onMilkdropPresetLoadResult(preset: MilkdropPreset, success: Boolean) {
        if (success) {
            milkdropFailedPresetIds = milkdropFailedPresetIds - preset.id
            milkdropLastGoodPresetId = preset.id
            milkdropEngineUnavailable = false
            if (milkdropPresetMessage.startsWith("Preset")) milkdropPresetMessage = ""
        } else {
            milkdropFailedPresetIds = milkdropFailedPresetIds + preset.id
            milkdropPresetMessage =
                "Preset \"${preset.displayName}\" gagal dimuat; preset sebelumnya tetap jalan."
            // Kembalikan pilihan ke preset terakhir yang terbukti jalan.
            val lastGood = milkdropLastGoodPresetId
            if (lastGood != null && lastGood != preset.id &&
                milkdropPresets.any { it.id == lastGood }
            ) {
                milkdropSelectedPresetId = lastGood
                getSharedPreferences("shyntax_visualizer", MODE_PRIVATE).edit()
                    .putString("milkdrop_preset_id", lastGood).apply()
            }
        }
    }

    private fun deleteMilkdropPreset(preset: MilkdropPreset) {
        if (!preset.isUser) return
        lifecycleScope.launch(Dispatchers.IO) {
            val deleted = runCatching { preset.file.delete() }.getOrDefault(false)
            withContext(Dispatchers.Main) {
                milkdropPresetMessage = if (deleted) {
                    "Preset \"${preset.displayName}\" dihapus."
                } else {
                    "Preset \"${preset.displayName}\" gagal dihapus."
                }
                if (milkdropSelectedPresetId == preset.id) {
                    milkdropSelectedPresetId =
                        milkdropPresets.firstOrNull { it.id != preset.id }?.id
                }
                refreshMilkdropPresets(selectId = milkdropSelectedPresetId)
            }
        }
    }

    /** Impor preset pengguna (.milk atau .zip berisi .milk) dari pemilih berkas. */
    private fun importMilkdropPreset(uri: Uri) {
        lifecycleScope.launch(Dispatchers.IO) {
            val displayName = queryDisplayName(uri)
                ?: uri.lastPathSegment?.substringAfterLast('/')
                ?: "preset.milk"
            val userDir = MilkdropBundledPresets.userDir(this@MainActivity)
            val result = try {
                when {
                    MilkdropPresetStore.isZipFileName(displayName) -> {
                        val stream = contentResolver.openInputStream(uri)
                        if (stream == null) {
                            MilkdropImportResult(emptyList(), "Berkas zip tidak bisa dibuka.")
                        } else {
                            stream.use { MilkdropPresetStore.importZip(it, userDir) }
                        }
                    }
                    MilkdropPresetStore.isMilkFileName(displayName) -> {
                        val bytes = contentResolver.openInputStream(uri)?.use { input ->
                            val limit = MilkdropPresetStore.MAX_PRESET_BYTES + 1
                            val buffer = ByteArray(8192)
                            val out = java.io.ByteArrayOutputStream()
                            var total = 0L
                            while (true) {
                                val read = input.read(buffer)
                                if (read < 0) break
                                total += read
                                if (total > limit) break
                                out.write(buffer, 0, read)
                            }
                            out.toByteArray()
                        }
                        if (bytes == null) {
                            MilkdropImportResult(emptyList(), "Berkas preset tidak bisa dibuka.")
                        } else {
                            MilkdropPresetStore.importMilkBytes(displayName, bytes, userDir)
                        }
                    }
                    else -> MilkdropImportResult(
                        emptyList(),
                        "Pilih berkas .milk atau .zip berisi preset .milk."
                    )
                }
            } catch (error: Exception) {
                MilkdropImportResult(emptyList(), "Impor preset gagal: ${error.message}")
            }
            withContext(Dispatchers.Main) {
                milkdropPresetMessage = result.message
                val firstImported = result.imported.firstOrNull()
                if (firstImported != null) {
                    // Langsung pakai preset yang baru diimpor supaya King
                    // melihat hasilnya; mode visual pindah ke Milkdrop.
                    visualizerMode = VISUALIZER_MODE_MILKDROP
                    getSharedPreferences("shyntax_visualizer", MODE_PRIVATE).edit()
                        .putString("mode", VISUALIZER_MODE_MILKDROP).apply()
                    refreshVisualizerController()
                    refreshMilkdropPresets(selectId = firstImported.id)
                    getSharedPreferences("shyntax_visualizer", MODE_PRIVATE).edit()
                        .putString("milkdrop_preset_id", firstImported.id).apply()
                } else {
                    refreshMilkdropPresets()
                }
            }
        }
    }

    private fun queryDisplayName(uri: Uri): String? = try {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
    } catch (error: Exception) {
        null
    }

    private fun reloadUiPreferencesAfterRestore() {
        themeMode = ShyntaxThemeSettings.load(this)
        featureSettings = ShyntaxFeatureSettingsStore.load(this)
        registerHeadsetHandling()
        onlineMetadataEnabled = OnlineMetadataSettings.isEnabled(this)
        if (!onlineMetadataEnabled) {
            onlineEnrichmentJob?.cancel()
            onlineEnrichmentJob = null
        }
        limiterEnabled = AudioEffectSettingsStore.loadLimiterEnabled(this)
        loadAudioEffectSettings()
        val visualPrefs = getSharedPreferences("shyntax_visualizer", MODE_PRIVATE)
        visualizerMode = visualPrefs.getString("mode", VISUALIZER_MODE_MILKDROP) ?: VISUALIZER_MODE_MILKDROP
        visualizerFps = visualPrefs.getInt("fps", 30).coerceIn(15, 60)
        visualizerQuality = visualPrefs.getInt("quality", 64).coerceIn(32, 128)
        visualizerDisplayState = VisualizerDisplayState(
            mode = VisualizerDisplayMode.fromPref(visualPrefs.getString("display_mode", null)),
            lastTouchMs = android.os.SystemClock.elapsedRealtime()
        )
        milkdropSelectedPresetId = visualPrefs.getString("milkdrop_preset_id", null)
        milkdropLastGoodPresetId = milkdropSelectedPresetId
        refreshMilkdropPresets()
        visualizerController?.setFrameRate(visualizerFps)
        visualizerController?.setQuality(visualizerQuality)
        refreshVisualizerController()
        bitPerfectUsbEnabled = BitPerfectSettingsStore.isEnabled(this)
        if (!bitPerfectUsbEnabled && BitPerfectUsbController.isEnabled) {
            BitPerfectUsbController.setEnabled(this, false)
        }
        val playback = PlaybackSettings.load(this, bitPerfectUsbEnabled)
        playbackSpeed = playback.speed
        pitchSemitones = playback.pitch
        applyPlaybackParameters()
        savedDeviceBuckets = DeviceAudioProfileStore.savedBuckets(this)
        savedModelProfiles = DeviceAudioProfileStore.savedModelProfiles(this)
        milkdropFavorites = MilkdropUxStore.loadFavorites(this)
        milkdropPresetLocked = MilkdropUxStore.isLocked(this)
        milkdropBeatSensitivity = MilkdropUxStore.loadBeatSensitivity(this)
        lockScreenSettings = LockScreenControlStore.load(this)
        applyLockScreenWindowFlags()
        scrobbleSettings = ScrobbleSettingsStore.load(this)
        replayGainScannedCount = ScannedReplayGainStore.count(this)
        globalEqStatus = if (GlobalEqController.isEnabled(this)) {
            GlobalEqController.sync(this, currentAudioEffectSettings(), limiterEnabled, playing)
        } else {
            GlobalEqStatus(enabled = false)
        }
    }

    private fun loadAudioEffectSettings() {
        val loaded = AudioEffectSettingsStore.load(this)
        dspBass = loaded.bass
        dspTreble = loaded.treble
        dspWidth = loaded.width
        dspLoudness = loaded.loudness
        dspCrossfeed = loaded.crossfeed
        dspBalance = loaded.balance
        dspMono = loaded.mono
        dspDitherBits = loaded.ditherBits
        reverbSettings = loaded.reverb
        eqEnabled = loaded.eqEnabled
        eqBandCount = loaded.eqBandCount
        eqPreamp = loaded.eqPreamp
        loaded.eqLevels.forEachIndexed { i, v -> if (i in eqLevels.indices) eqLevels[i] = v }
        eqParametricActive = loaded.eqParametricActive
        parametricFrequencies = loaded.parametricFrequencies
        parametricGains = loaded.parametricGains
        parametricQs = loaded.parametricQs
        parametricFilterTypes = loaded.parametricFilterTypes
    }

    private fun currentAudioEffectSettings(): AudioEffectSettings {
        return AudioEffectSettings(
            bass = dspBass,
            treble = dspTreble,
            width = dspWidth,
            loudness = dspLoudness,
            crossfeed = dspCrossfeed,
            balance = dspBalance,
            mono = dspMono,
            ditherBits = dspDitherBits,
            reverb = reverbSettings,
            eqEnabled = eqEnabled,
            eqBandCount = eqBandCount,
            eqPreamp = eqPreamp,
            eqLevels = eqLevels.toList(),
            eqParametricActive = eqParametricActive,
            parametricFrequencies = parametricFrequencies,
            parametricGains = parametricGains,
            parametricQs = parametricQs,
            parametricFilterTypes = parametricFilterTypes
        ).normalized()
    }

    private fun applyAudioEffectSettingsSnapshot(
        settings: AudioEffectSettings,
        limiter: Boolean? = null
    ) {
        val s = settings.normalized()
        dspBass = s.bass
        dspTreble = s.treble
        dspWidth = s.width
        dspLoudness = s.loudness
        dspCrossfeed = s.crossfeed
        dspBalance = s.balance
        dspMono = s.mono
        dspDitherBits = s.ditherBits
        reverbSettings = s.reverb
        eqEnabled = s.eqEnabled
        eqBandCount = s.eqBandCount
        eqPreamp = s.eqPreamp
        s.eqLevels.forEachIndexed { i, v -> if (i in eqLevels.indices) eqLevels[i] = v }
        eqParametricActive = s.eqParametricActive
        parametricFrequencies = s.parametricFrequencies
        parametricGains = s.parametricGains
        parametricQs = s.parametricQs
        parametricFilterTypes = s.parametricFilterTypes
        limiter?.let { lim ->
            limiterEnabled = lim
            AudioEffectSettingsStore.saveLimiterEnabled(this, lim)
            AudioEffectsBridge.dispatchLimiterEnabled(lim)
        }
        persistAndDispatchAudioEffects(saveDsp = true, saveEq = true)
    }

    private fun applySavedDeviceProfile(bucket: AudioRouteBucket, deviceName: String? = null): Boolean {
        val profile = DeviceAudioProfileStore.loadBestProfile(this, bucket, deviceName) ?: return false
        applyAudioEffectSettingsSnapshot(profile.settings, profile.limiterEnabled)
        return true
    }

    private fun applySavedModelProfile(modelKey: String): Boolean {
        val profile = DeviceAudioProfileStore.loadModelProfileByKey(this, modelKey) ?: return false
        applyAudioEffectSettingsSnapshot(profile.settings, profile.limiterEnabled)
        return true
    }

    private fun applyManualCover(trackUriKey: String, imageUri: Uri) {
        lifecycleScope.launch {
            val decoded = withContext(Dispatchers.IO) {
                val raw = runCatching {
                    contentResolver.openInputStream(imageUri)?.use { it.readBytes() }
                }.getOrNull() ?: return@withContext null
                val scaled = decodeScaledBitmap(raw) ?: return@withContext null
                val out = java.io.ByteArrayOutputStream()
                if (!scaled.compress(Bitmap.CompressFormat.JPEG, 92, out)) return@withContext null
                val saved = ManualCoverStore.saveCoverBytes(this@MainActivity, trackUriKey, out.toByteArray())
                if (!saved) return@withContext null
                artworkBitmapCache.put(trackUriKey, scaled)
                runCatching {
                    File(File(cacheDir, "album_art"), "${trackUriKey.hashCode()}.jpg").delete()
                }
                scaled
            } ?: return@launch
            val idx = tracks.indexOfFirst { it.uri.toString() == trackUriKey }
            if (idx in tracks.indices) {
                tracks[idx] = tracks[idx].copy(artworkSource = MetadataSource.MANUAL)
                saveLibrary()
            }
            manualCoverVersion++
            if (tracks.getOrNull(currentTrackIndex)?.uri?.toString() == trackUriKey) {
                currentArtwork = decoded
                tracks.getOrNull(currentTrackIndex)?.let { active ->
                    ShyntaxWidgetProvider.updateAllWidgets(
                        context = this@MainActivity,
                        state = ShyntaxWidgetState(active.title, active.artist, playing),
                        artwork = decoded
                    )
                }
            }
        }
    }

    private fun clearManualCoverForTrack(trackUriKey: String) {
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                ManualCoverStore.clearManualCover(this@MainActivity, trackUriKey)
                artworkBitmapCache.remove(trackUriKey)
                runCatching {
                    File(File(cacheDir, "album_art"), "${trackUriKey.hashCode()}.jpg").delete()
                }
            }
            val idx = tracks.indexOfFirst { it.uri.toString() == trackUriKey }
            if (idx in tracks.indices) {
                val updated = tracks[idx].copy(artworkSource = MetadataSource.NONE)
                tracks[idx] = updated
                saveLibrary()
                if (idx == currentTrackIndex) {
                    loadArtwork(updated)
                }
            }
            manualCoverVersion++
        }
    }

    private fun persistAndDispatchAudioEffects(saveDsp: Boolean = false, saveEq: Boolean = false) {
        val snapshot = currentAudioEffectSettings()
        if (saveDsp) AudioEffectSettingsStore.saveDsp(this, snapshot)
        if (saveEq) AudioEffectSettingsStore.saveEq(this, snapshot)
        AudioEffectsBridge.dispatchSettings(snapshot)
        if (GlobalEqController.isEnabled(this)) {
            globalEqStatus = GlobalEqController.sync(this, snapshot, limiterEnabled, playing)
        }
    }

    private fun decodeScaledBitmap(bytes: ByteArray): Bitmap? {
        if (bytes.isEmpty()) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth / sample, bounds.outHeight / sample) > 512) sample *= 2
        return BitmapFactory.decodeByteArray(
            bytes,
            0,
            bytes.size,
            BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.RGB_565
            }
        )
    }

    private fun loadArtwork(track: Track) {
        val uri = track.uri
        val releaseMbid = track.onlineReleaseMbid
        val allowOnline = onlineMetadataEnabled
        currentArtwork = null
        lifecycleScope.launch {
            val bitmap = withContext(Dispatchers.IO) {
                val key = uri.toString()
                artworkBitmapCache.get(key)?.let { return@withContext it }

                // 0. User-picked manual cover art (highest precedence, app-private filesDir)
                ManualCoverStore.readCoverBytes(this@MainActivity, key)?.let { manualBytes ->
                    decodeScaledBitmap(manualBytes)?.let { decoded ->
                        artworkBitmapCache.put(key, decoded)
                        return@withContext decoded
                    }
                }

                val folder = File(cacheDir, "album_art").apply { mkdirs() }
                val cached = File(folder, "${key.hashCode()}.jpg")
                if (cached.isFile) {
                    val cachedBytes = runCatching { cached.readBytes() }.getOrDefault(byteArrayOf())
                    decodeScaledBitmap(cachedBytes)?.let { decoded ->
                        artworkBitmapCache.put(key, decoded)
                        return@withContext decoded
                    }
                }

                // 1. Embedded picture from MediaMetadataRetriever (highest priority)
                val embedded = runCatching {
                    MediaMetadataRetriever().let { retriever ->
                        try {
                            retriever.setDataSource(this@MainActivity, uri)
                            retriever.embeddedPicture?.let { bytes -> decodeScaledBitmap(bytes) }
                        } finally {
                            retriever.release()
                        }
                    }
                }.getOrNull()
                if (embedded != null) {
                    runCatching { cached.outputStream().use { embedded.compress(Bitmap.CompressFormat.JPEG, 92, it) } }
                    return@withContext embedded
                }

                // 2. Embedded APIC picture from RIFF/WAVE embedded ID3v2 chunk
                val riffEmbedded = runCatching {
                    RiffMetadataReader.readArtwork(contentResolver, uri)?.let { bytes ->
                        decodeScaledBitmap(bytes)
                    }
                }.getOrNull()
                if (riffEmbedded != null) {
                    runCatching { cached.outputStream().use { riffEmbedded.compress(Bitmap.CompressFormat.JPEG, 92, it) } }
                    return@withContext riffEmbedded
                }

                // 3. Local folder artwork next to audio file (read-only)
                val localCover = runCatching {
                    val path = contentResolver.query(uri, arrayOf(MediaStore.Audio.Media.DATA), null, null, null)
                        ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
                    val parent = path?.let { File(it).parentFile }
                    val names = listOf("cover.jpg", "folder.jpg", "album.jpg", "front.jpg", "cover.png", "folder.png")
                    names.firstNotNullOfOrNull { name ->
                        parent?.let { File(it, name) }?.takeIf { it.isFile }?.let {
                            decodeScaledBitmap(it.readBytes())
                        }
                    }
                }.getOrNull()
                if (localCover != null) {
                    runCatching { cached.outputStream().use { localCover.compress(Bitmap.CompressFormat.JPEG, 92, it) } }
                    return@withContext localCover
                }

                // 4. App-internal Cover Art Archive cache (offline once downloaded)
                if (MusicBrainzMatcher.isValidMbid(releaseMbid)) {
                    OnlineArtworkCache.readBytes(this@MainActivity, releaseMbid)?.let { bytes ->
                        decodeScaledBitmap(bytes)?.let { decoded ->
                            return@withContext decoded
                        }
                    }
                }

                // 5. Online Cover Art Archive ONLY when toggle is ON and a verified release MBID exists.
                // Toggle OFF guarantees zero network requests.
                if (!allowOnline || !MusicBrainzMatcher.isValidMbid(releaseMbid)) {
                    return@withContext null
                }
                val fetchedBytes = onlineMetadataClient.fetchCoverArt(releaseMbid) ?: return@withContext null
                OnlineArtworkCache.save(this@MainActivity, releaseMbid, fetchedBytes)
                decodeScaledBitmap(fetchedBytes)
            }
            if (bitmap != null) {
                artworkBitmapCache.put(uri.toString(), bitmap)
                runCatching {
                    File(cacheDir, "album_art").listFiles()?.filter { it.isFile }?.let { files ->
                        var total = files.sumOf { it.length() }
                        for (file in files.sortedBy { it.lastModified() }) {
                            if (total <= 64L * 1024L * 1024L) break
                            val length = file.length()
                            if (file.delete()) total -= length
                        }
                    }
                }
            }
            if (tracks.getOrNull(currentTrackIndex)?.uri == uri) {
                currentArtwork = bitmap
                ShyntaxWidgetProvider.updateAllWidgets(
                    context = this@MainActivity,
                    state = ShyntaxWidgetState(track.title, track.artist, playing),
                    artwork = bitmap
                )
            }
        }
    }

    private fun readTrack(
        uri: Uri,
        displayNameHint: String? = null,
        folderPathHint: String? = null
    ): Track {
        val rawDisplayName = displayNameHint?.takeIf { it.isNotBlank() }
            ?: runCatching {
                contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                    ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
            }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }

        // Best effort: MediaStore URIs expose DATA; SAF document URIs often provide folderPathHint
        // during folder scans instead.
        val mediaStoreFolder = folderOf(runCatching {
            contentResolver.query(uri, arrayOf(MediaStore.Audio.Media.DATA), null, null, null)
                ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }.getOrNull())
        val effectiveFolderPath = folderPathHint?.takeIf { it.isNotBlank() } ?: mediaStoreFolder.first
        val effectiveFolderName = effectiveFolderPath.substringAfterLast('/').ifBlank { mediaStoreFolder.second }

        var mmrTitle: String? = null
        var mmrArtist: String? = null
        var mmrAlbum: String? = null
        var mmrDurationMs = 0L
        var mmrGenre: String? = null
        var mmrYear: String? = null
        var mmrComposer: String? = null
        var mmrAlbumArtist: String? = null
        var mmrHasArtwork = false

        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(this, uri)
            mmrTitle = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
                ?.trim()?.takeIf { it.isNotBlank() }
            mmrArtist = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
                ?.trim()?.takeIf { it.isNotBlank() }
            mmrAlbum = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)
                ?.trim()?.takeIf { it.isNotBlank() }
            mmrDurationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
            mmrGenre = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_GENRE)
                ?.trim()?.takeIf { it.isNotBlank() }
            val yearRaw = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_YEAR)
                ?: retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE)
            mmrYear = yearRaw?.trim()?.take(4)
                ?.takeIf { it.length == 4 && it.all { c -> c.isDigit() } }
            mmrComposer = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_COMPOSER)
                ?.trim()?.takeIf { it.isNotBlank() }
            mmrAlbumArtist = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST)
                ?.trim()?.takeIf { it.isNotBlank() }
            mmrHasArtwork = retriever.embeddedPicture != null
        } catch (_: Exception) {
            // Fall through cleanly to RIFF tag reader and local filename/folder heuristics.
        } finally {
            runCatching { retriever.release() }
        }

        // Layer 1 (deeper tags): Read RIFF LIST INFO + embedded ID3v2 when MediaMetadataRetriever
        // leaves core fields or artwork empty (especially WAV files). Safe and bounded; returns null
        // immediately on non-RIFF files.
        val missingAnyCoreTag = mmrTitle == null || mmrArtist == null || mmrAlbum == null ||
            mmrDurationMs <= 0L || !mmrHasArtwork
        val lowerName = (rawDisplayName ?: uri.lastPathSegment).orEmpty().lowercase()
        val couldBeRiff = lowerName.isBlank() ||
            lowerName.endsWith(".wav") ||
            lowerName.endsWith(".wave") ||
            lowerName.endsWith(".riff") ||
            !lowerName.contains('.')
        val riffTags = if (missingAnyCoreTag && couldBeRiff) {
            RiffMetadataReader.read(contentResolver, uri)
        } else {
            null
        }

        val tagTitle = mmrTitle ?: riffTags?.title?.takeIf { it.isNotBlank() }
        val tagArtist = mmrArtist ?: riffTags?.artist?.takeIf { it.isNotBlank() }
        val tagAlbum = mmrAlbum ?: riffTags?.album?.takeIf { it.isNotBlank() }
        val durationMs = if (mmrDurationMs > 0L) mmrDurationMs else (riffTags?.durationMs ?: 0L)
        val genre = mmrGenre ?: riffTags?.genre.orEmpty()
        val year = mmrYear ?: riffTags?.year.orEmpty()
        val composer = mmrComposer ?: riffTags?.composer.orEmpty()
        val albumArtist = mmrAlbumArtist ?: riffTags?.albumArtist.orEmpty()
        val artworkSource = if (mmrHasArtwork || riffTags?.hasEmbeddedArtwork == true) {
            MetadataSource.EMBEDDED_TAG
        } else {
            MetadataSource.NONE
        }

        // Layer 2 (local guess): Parse filename and non-generic parent/grandparent folders ONLY
        // for fields that had no real embedded tag. Explicitly marked LOCAL_GUESS.
        val localGuess = LocalMetadataGuesser.guess(
            fileName = rawDisplayName,
            folderPath = effectiveFolderPath
        )

        val resolvedTitle: String
        val titleSource: MetadataSource
        when {
            tagTitle != null -> {
                resolvedTitle = tagTitle
                titleSource = MetadataSource.EMBEDDED_TAG
            }
            !localGuess.title.isNullOrBlank() -> {
                resolvedTitle = localGuess.title
                titleSource = MetadataSource.LOCAL_GUESS
            }
            else -> {
                resolvedTitle = MetadataPrecedence.DEFAULT_TITLE
                titleSource = MetadataSource.NONE
            }
        }

        val resolvedArtist: String
        val artistSource: MetadataSource
        when {
            tagArtist != null -> {
                resolvedArtist = tagArtist
                artistSource = MetadataSource.EMBEDDED_TAG
            }
            !localGuess.artist.isNullOrBlank() -> {
                resolvedArtist = localGuess.artist
                artistSource = MetadataSource.LOCAL_GUESS
            }
            else -> {
                resolvedArtist = MetadataPrecedence.UNKNOWN_ARTIST
                artistSource = MetadataSource.NONE
            }
        }

        val resolvedAlbum: String
        val albumSource: MetadataSource
        when {
            tagAlbum != null -> {
                resolvedAlbum = tagAlbum
                albumSource = MetadataSource.EMBEDDED_TAG
            }
            !localGuess.album.isNullOrBlank() -> {
                resolvedAlbum = localGuess.album
                albumSource = MetadataSource.LOCAL_GUESS
            }
            else -> {
                resolvedAlbum = MetadataPrecedence.UNKNOWN_ALBUM
                albumSource = MetadataSource.NONE
            }
        }

        return Track(
            uri = uri,
            title = resolvedTitle,
            artist = resolvedArtist,
            album = resolvedAlbum,
            durationMs = durationMs.coerceAtLeast(0L),
            folderPath = effectiveFolderPath,
            folderName = effectiveFolderName,
            genre = genre,
            year = year,
            composer = composer,
            albumArtist = albumArtist,
            titleSource = titleSource,
            artistSource = artistSource,
            albumSource = albumSource,
            artworkSource = artworkSource
        )
    }

    private fun updateOnlineMetadataEnabled(enabled: Boolean) {
        onlineMetadataEnabled = enabled
        OnlineMetadataSettings.setEnabled(this, enabled)
        if (!enabled) {
            onlineEnrichmentJob?.cancel()
            onlineEnrichmentJob = null
        } else {
            sessionAttemptedOnlineUris.clear()
            scheduleOnlineEnrichment(priorityUri = tracks.getOrNull(currentTrackIndex)?.uri?.toString())
        }
    }

    /**
     * Enriches eligible tracks in the background (strictly non-blocking, bounded batch,
     * 1 req/s rate limit and polite busy-server retries in [MusicBrainzHttpClient]).
     * A missing cover makes a track eligible on its own, complete file tags included,
     * and a failed attempt stays eligible instead of being benched for the session.
     * When [onlineMetadataEnabled] is OFF, cancels any pending job and performs ZERO network calls.
     */
    private fun scheduleOnlineEnrichment(priorityUri: String? = null) {
        if (!onlineMetadataEnabled) {
            onlineEnrichmentJob?.cancel()
            onlineEnrichmentJob = null
            return
        }
        val snapshot = tracks.toList()
        if (snapshot.isEmpty()) return

        val ordered = if (!priorityUri.isNullOrBlank()) {
            val prioritized = snapshot.firstOrNull { it.uri.toString() == priorityUri }
            if (prioritized != null) {
                listOf(prioritized) + snapshot.filter { it.uri.toString() != priorityUri }
            } else {
                snapshot
            }
        } else {
            snapshot
        }

        val queue = ordered
            .asSequence()
            .filter { it.uri.toString() !in sessionAttemptedOnlineUris }
            .filter { onlineEnricher.needsEnrichment(it.toCachedTrack(), force = false) }
            .take(OnlineMetadataEnricher.MAX_BACKGROUND_BATCH)
            .toList()

        if (queue.isEmpty()) return
        if (onlineEnrichmentJob?.isActive == true && priorityUri == null) return

        onlineEnrichmentJob?.cancel()
        onlineEnrichmentJob = lifecycleScope.launch(Dispatchers.IO) {
            for (candidate in queue) {
                if (!isActive || !onlineMetadataEnabled) break
                val uriKey = candidate.uri.toString()
                if (!sessionAttemptedOnlineUris.add(uriKey)) continue

                val outcome = runCatching {
                    onlineEnricher.enrich(
                        track = candidate.toCachedTrack(),
                        onlineEnabled = onlineMetadataEnabled,
                        force = false
                    )
                }.getOrNull() ?: continue

                // A failure is not an answer. Give the URI back so the next trigger
                // (playing the track, reopening the app, toggling the switch) tries
                // again, instead of the old behaviour where one 503 quietly benched
                // the track for the whole session while it still said "Belum dicari".
                val serverOrNetworkDown = outcome.failure?.kind == OnlineFailureKind.SERVER_BUSY ||
                    outcome.failure?.kind == OnlineFailureKind.NO_CONNECTION
                if (outcome.failure != null) sessionAttemptedOnlineUris.remove(uriKey)
                if (outcome.networkError) {
                    // MusicBrainz is shedding load or the network is gone: the rest
                    // of the batch would only collect the same answer 31 more times.
                    if (serverOrNetworkDown) break
                    continue
                }

                val mbid = outcome.updatedTrack.onlineReleaseMbid
                if (outcome.artworkBytes != null && MusicBrainzMatcher.isValidMbid(mbid)) {
                    OnlineArtworkCache.save(this@MainActivity, mbid, outcome.artworkBytes)
                }

                // NonCancellable: switching tracks cancels this job to reprioritise,
                // but the request that already finished must not throw its result away.
                withContext(NonCancellable + Dispatchers.Main) {
                    val idx = tracks.indexOfFirst { it.uri.toString() == uriKey }
                    if (idx in tracks.indices) {
                        // Re-merge against live state so any manual edit made while the request
                        // was in flight still wins over everything.
                        val merged = MetadataPrecedence.mergeTrack(
                            existing = tracks[idx].toCachedTrack(),
                            fresh = outcome.updatedTrack
                        ).toTrack()
                        if (merged != null) {
                            tracks[idx] = merged
                            saveLibrary()
                            if (idx == currentTrackIndex) {
                                currentTitle = merged.title
                                if (outcome.artworkBytes != null) {
                                    artworkBitmapCache.remove(uriKey)
                                    loadArtwork(merged)
                                }
                            }
                        }
                    }
                }
                // The match above is saved; its cover failed because the archive is
                // busy or the network dropped, so stop rather than pound either one.
                if (serverOrNetworkDown) break
            }
        }
    }

    private fun saveManualTrackMetadata(
        uriKey: String,
        newTitle: String,
        newArtist: String,
        newAlbum: String
    ) {
        val idx = tracks.indexOfFirst { it.uri.toString() == uriKey }
        if (idx !in tracks.indices) return
        val edited = MetadataPrecedence.applyManualEdit(
            track = tracks[idx].toCachedTrack(),
            title = newTitle,
            artist = newArtist,
            album = newAlbum
        ).toTrack() ?: return
        tracks[idx] = edited
        saveLibrary()
        if (idx == currentTrackIndex) {
            currentTitle = edited.title
        }
    }

    private fun forceOnlineLookupForTrack(uriKey: String) {
        if (!onlineMetadataEnabled) {
            metadataDialogOnlineStatus = "Aktifkan \"Cari metadata online (MusicBrainz)\" di Pengaturan terlebih dahulu."
            return
        }
        val idx = tracks.indexOfFirst { it.uri.toString() == uriKey }
        if (idx !in tracks.indices) return
        val target = tracks[idx]
        if (target.durationMs <= 0L) {
            metadataDialogOnlineStatus = "Durasi lagu belum terbaca; pencarian MusicBrainz membutuhkan judul dan durasi."
            return
        }
        metadataDialogOnlineBusy = true
        metadataDialogOnlineStatus = "Mencari di MusicBrainz…"
        sessionAttemptedOnlineUris.remove(uriKey)
        lifecycleScope.launch {
            val outcome = withContext(Dispatchers.IO) {
                runCatching {
                    onlineEnricher.enrich(
                        track = target.toCachedTrack().copy(onlineLookupStatus = OnlineLookupStatus.NONE),
                        onlineEnabled = onlineMetadataEnabled,
                        force = true
                    )
                }.getOrNull()
            }
            if (outcome != null && !outcome.networkError) {
                val mbid = outcome.updatedTrack.onlineReleaseMbid
                if (outcome.artworkBytes != null && MusicBrainzMatcher.isValidMbid(mbid)) {
                    withContext(Dispatchers.IO) {
                        OnlineArtworkCache.save(this@MainActivity, mbid, outcome.artworkBytes)
                    }
                }
                val liveIdx = tracks.indexOfFirst { it.uri.toString() == uriKey }
                if (liveIdx in tracks.indices) {
                    val merged = MetadataPrecedence.mergeTrack(
                        existing = tracks[liveIdx].toCachedTrack(),
                        fresh = outcome.updatedTrack
                    ).toTrack()
                    if (merged != null) {
                        tracks[liveIdx] = merged
                        saveLibrary()
                        if (liveIdx == currentTrackIndex) {
                            currentTitle = merged.title
                            if (outcome.artworkBytes != null) {
                                artworkBitmapCache.remove(uriKey)
                                loadArtwork(merged)
                            }
                        }
                    }
                }
            }
            metadataDialogOnlineBusy = false
            // The outcome names its own failure: a busy MusicBrainz (503/429) must
            // never be reported as a problem with the user's internet again.
            metadataDialogOnlineStatus = outcome?.statusMessage()
                ?: "Judul lagu ini belum bisa dipakai untuk pencarian MusicBrainz."
        }
    }

    private fun mergeRestoredTracks(restored: List<Track>) {
        // Merge instead of replacing: a user may import files while restore is running.
        val existingKeys = tracks.mapTo(mutableSetOf()) { it.identityKey }
        restored.forEach { track ->
            if (existingKeys.add(track.identityKey)) tracks.add(track)
        }
    }

    private fun restoreLibrary() {
        libraryRestoreJob?.cancel()
        val generation = ++libraryRestoreGeneration
        val cacheFile = LibraryCacheStore.cacheFile(this)
        val libraryPrefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        val folderPrefs = getSharedPreferences("shyntax_music_folder", MODE_PRIVATE)
        val legacyTrackUris = libraryPrefs.getStringSet(TRACK_URIS, emptySet()).orEmpty().toList()
        val legacyScannedUris = folderPrefs.getStringSet("scanned_track_uris", emptySet()).orEmpty().toList()

        // Fast path for a genuinely empty library: finish synchronously so cold
        // start lands immediately on EmptyLibrary without a loading flash.
        if (!cacheFile.exists() && legacyTrackUris.isEmpty() && legacyScannedUris.isEmpty()) {
            libraryRestoreJob = null
            libraryRestoreFinished = true
            return
        }

        libraryRestoreFinished = false
        scanStatus = "Memuat perpustakaan dari penyimpanan…"
        libraryRestoreJob = lifecycleScope.launch {
            try {
                val plan = withContext(Dispatchers.IO) {
                    val cacheResult = LibraryCacheStore.readFile(cacheFile)
                    LibraryCache.planRestore(
                        cacheResult = cacheResult,
                        legacyTrackUris = legacyTrackUris,
                        legacyScannedUris = legacyScannedUris
                    )
                }

                when (plan) {
                    LibraryRestorePlan.Empty -> {
                        if (tracks.isEmpty()) {
                            scanStatus = "Menyiapkan pemindaian musik…"
                        }
                    }
                    is LibraryRestorePlan.FromCache -> {
                        val restored = withContext(Dispatchers.IO) {
                            plan.tracks.mapNotNull { it.toTrack() }
                        }
                        mergeRestoredTracks(restored)
                        scanStatus = if (tracks.isNotEmpty()) {
                            "Perpustakaan dimuat dari penyimpanan. Tekan Rescan jika ingin mencari lagu baru."
                        } else {
                            "Menyiapkan pemindaian musik…"
                        }
                    }
                    is LibraryRestorePlan.MigrateLegacy -> {
                        scanStatus = "Memuat metadata pustaka (${plan.uris.size} lagu)…"
                        val restored = withContext(Dispatchers.IO) {
                            plan.uris.mapNotNull { value ->
                                val uri = runCatching { Uri.parse(value) }.getOrNull() ?: return@mapNotNull null
                                runCatching { readTrack(uri) }.getOrNull()
                            }
                        }
                        mergeRestoredTracks(restored)
                        if (tracks.isNotEmpty()) {
                            saveLibrary()
                            scanStatus = "Perpustakaan dimuat dari penyimpanan. Tekan Rescan jika ingin mencari lagu baru."
                        } else {
                            scanStatus = "Menyiapkan pemindaian musik…"
                        }
                    }
                }
            } finally {
                // Even if the restore fails, the start screen must be
                // decided from whatever library there is, not wait forever.
                // Ignore stale completion if a newer restoreLibrary() replaced this job.
                if (generation == libraryRestoreGeneration) {
                    libraryRestoreFinished = true
                    expandFastRestoredQueue()
                    if (tracks.isNotEmpty()) {
                        scheduleOnlineEnrichment(priorityUri = tracks.getOrNull(currentTrackIndex)?.uri?.toString())
                    }
                }
            }
        }
    }

    private fun saveLibrary() {
        val snapshot = tracks.toList()
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
            .putStringSet(TRACK_URIS, snapshot.map { it.uri.toString() }.toSet()).apply()
        LibraryCacheStore.saveTracksAsync(this, snapshot)
    }

    private fun restorePlayHistory() {
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        val raw = prefs.getString("recent_track_uris", "[]") ?: "[]"
        runCatching {
            val array = org.json.JSONArray(raw)
            for (i in 0 until array.length()) {
                val uri = array.optString(i).takeIf { it.isNotBlank() } ?: continue
                if (recentTrackUris.size < 50 && uri !in recentTrackUris) recentTrackUris.add(uri)
            }
        }
        val rawCounts = prefs.getString("track_play_counts", "{}") ?: "{}"
        runCatching {
            val obj = org.json.JSONObject(rawCounts)
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val c = obj.optInt(k, 0)
                if (k.isNotBlank() && c > 0) trackPlayCounts[k] = c
            }
        }
    }

    private fun recordPlayedTrack(uri: Uri) {
        val value = uri.toString()
        recentTrackUris.remove(value)
        recentTrackUris.add(0, value)
        while (recentTrackUris.size > 50) recentTrackUris.removeAt(recentTrackUris.lastIndex)
        trackPlayCounts[value] = (trackPlayCounts[value] ?: 0) + 1
        val array = org.json.JSONArray()
        recentTrackUris.forEach { array.put(it) }
        val countsObj = org.json.JSONObject()
        trackPlayCounts.entries.sortedByDescending { it.value }.take(200).forEach { (k, v) ->
            countsObj.put(k, v)
        }
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
            .putString("recent_track_uris", array.toString())
            .putString("track_play_counts", countsObj.toString())
            .apply()
        val trackDur = tracks.firstOrNull { it.uri == uri }?.durationMs ?: 0L
        trackStats = TrackStatsAndRatingsStore.recordPlay(this, value, trackDur)
    }

    private fun playTrack(index: Int) {
        if (index !in tracks.indices) return
        playQueue(tracks.toList(), index, index)
    }

    /** Play [list] (e.g. the tracks of one folder) as the queue, starting at [positionInList]. */
    private fun playFromList(list: List<Track>, positionInList: Int) {
        if (positionInList !in list.indices) return
        val globalIndex = tracks.indexOfFirst { it.identityKey == list[positionInList].identityKey }
        playQueue(list, positionInList, globalIndex)
    }

    private fun buildMediaItemForTrack(track: Track): MediaItem {
        val builder = MediaItem.Builder()
            .setUri(track.uri)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(track.title)
                    .setArtist(track.artist)
                    .setAlbumTitle(track.album)
                    .build()
            )
        if (track.clipStartMs > 0L || track.clipEndMs > 0L) {
            builder.setMediaId(track.identityKey)
            val clip = MediaItem.ClippingConfiguration.Builder()
                .setStartPositionMs(track.clipStartMs.coerceAtLeast(0L))
            if (track.clipEndMs > track.clipStartMs) {
                clip.setEndPositionMs(track.clipEndMs)
            }
            builder.setClippingConfiguration(clip.build())
        }
        return builder.build()
    }

    private fun trackScrobbleKey(track: Track): String = track.identityKey

    private fun playQueue(queue: List<Track>, startIndex: Int, globalIndex: Int) {
        if (startIndex !in queue.indices) return
        withController { c ->
        CrossfadeTailMailbox.requestClear()
        crossfadePrepareJob?.cancel()
        crossfadePrepareJob = null
        preparedCrossfadeTail = null
        crossfadePreparedUri = null
        crossfadeTriggeredUri = null
        playbackQueue.clear()
        playbackQueue.addAll(queue)
        currentTrackIndex = if (globalIndex in tracks.indices) globalIndex else startIndex
        val startTrack = queue[startIndex]
        recordPlayedTrack(startTrack.uri)
        readReplayGain(startTrack.uri)
        loadLyricsForCurrentTrack()
        loadArtwork(startTrack)
        scheduleOnlineEnrichment(priorityUri = startTrack.uri.toString())
        val items = queue.map(::buildMediaItemForTrack)
        c.setMediaItems(items, startIndex, 0L)
        refreshSourceMetadata(startTrack.uri)
        c.prepare()
        c.play()
        ScrobbleManager.onTrackStarted(
            context = this,
            trackKey = trackScrobbleKey(startTrack),
            title = startTrack.title,
            artist = startTrack.artist,
            album = startTrack.album,
            durationMs = startTrack.durationMs
        )
        persistLastPlayback(c)
        }
    }

    override fun onStop() {
        controller?.let { persistLastPlayback(it) }
        super.onStop()
    }

    /** Baca tag REPLAYGAIN / R128 lengkap, jatuh ke hasil pindai EBU R128 offline bila tag kosong. */
    private fun readReplayGain(uri: Uri) {
        lifecycleScope.launch(Dispatchers.IO) {
            val embedded = ReplayGainTagParser.parseFromUri(this@MainActivity, uri)
            val tags = if (embedded.trackGainDb != null || embedded.albumGainDb != null) {
                embedded
            } else {
                ScannedReplayGainStore.get(this@MainActivity, uri.toString())?.toReplayGainTags() ?: embedded
            }
            withContext(Dispatchers.Main) {
                currentReplayGainTags = tags
                currentReplayGainDb = tags.trackGainDb ?: tags.albumGainDb
            }
        }
    }

    private fun startOfflineReplayGainScan(targets: List<Track>) {
        if (targets.isEmpty()) {
            replayGainScanStatus = "Tidak ada lagu untuk dipindai."
            return
        }
        replayGainScanJob?.cancel()
        replayGainScanBusy = true
        replayGainScanStatus = "Memindai EBU R128 (0/${targets.size})…"
        replayGainScanJob = lifecycleScope.launch(Dispatchers.IO) {
            var scannedOk = 0
            var failed = 0
            val activeUriStr = tracks.getOrNull(currentTrackIndex)?.uri?.toString()
            for ((idx, track) in targets.withIndex()) {
                if (!isActive) break
                withContext(Dispatchers.Main) {
                    replayGainScanStatus = "Memindai (${idx + 1}/${targets.size}): ${track.title}"
                }
                val entry = ReplayGainScanner.scanTrackUri(
                    context = this@MainActivity,
                    uri = track.uri,
                    clipStartMs = track.clipStartMs,
                    clipEndMs = track.clipEndMs,
                    isCancelled = { !isActive }
                )
                if (entry != null) {
                    ScannedReplayGainStore.put(this@MainActivity, track.uri.toString(), entry)
                    scannedOk++
                    if (track.uri.toString() == activeUriStr) {
                        withContext(Dispatchers.Main) {
                            if (currentReplayGainTags.trackGainDb == null && currentReplayGainTags.albumGainDb == null) {
                                currentReplayGainTags = entry.toReplayGainTags()
                                currentReplayGainDb = entry.trackGainDb.toDouble()
                            }
                        }
                    }
                } else {
                    failed++
                }
            }
            val totalSaved = ScannedReplayGainStore.count(this@MainActivity)
            withContext(Dispatchers.Main) {
                replayGainScanBusy = false
                replayGainScannedCount = totalSaved
                replayGainScanStatus = if (targets.size == 1 && scannedOk == 1) {
                    val e = ScannedReplayGainStore.get(this@MainActivity, targets.first().uri.toString())
                    if (e != null) {
                        String.format(
                            java.util.Locale.US,
                            "Selesai: %.1f LUFS (gain %+.1f dB, peak %.2f)",
                            e.integratedLufs, e.trackGainDb, e.trackPeak
                        )
                    } else {
                        "Pemindaian selesai."
                    }
                } else {
                    "Selesai: $scannedOk dipindai${if (failed > 0) ", $failed dilewati" else ""}."
                }
            }
        }
    }

    private fun cancelOfflineReplayGainScan() {
        replayGainScanJob?.cancel()
        replayGainScanJob = null
        replayGainScanBusy = false
        replayGainScanStatus = "Pemindaian EBU R128 dihentikan."
    }

    private fun applyLockScreenWindowFlags() {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O_MR1) {
            runCatching { setShowWhenLocked(lockScreenSettings.showOverLockScreen) }
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (lockScreenSettings.volumeLongPressSkip &&
            (event.keyCode == KeyEvent.KEYCODE_VOLUME_UP || event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN)
        ) {
            when (event.action) {
                KeyEvent.ACTION_DOWN -> {
                    when (volumeLongPressTracker.onKeyDown(event.keyCode, event.repeatCount)) {
                        VolumeKeySkipAction.NEXT -> {
                            CrossfadeTailMailbox.requestClear()
                            controller?.seekToNextMediaItem()
                            return true
                        }
                        VolumeKeySkipAction.PREVIOUS -> {
                            CrossfadeTailMailbox.requestClear()
                            controller?.seekToPreviousMediaItem()
                            return true
                        }
                        VolumeKeySkipAction.NONE -> {
                            if (volumeLongPressTracker.isHoldingHandledKey(event.keyCode)) {
                                return true
                            }
                        }
                    }
                }
                KeyEvent.ACTION_UP -> {
                    if (volumeLongPressTracker.onKeyUp(event.keyCode)) {
                        return true
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun updateFeatureSettings(settings: ShyntaxFeatureSettings) {
        featureSettings = settings.sanitized()
        ShyntaxFeatureSettingsStore.save(this, featureSettings)
    }

    /** Jeda saat headset dicabut, lanjut saat tersambung (sesuai pengaturan). */
    private fun registerHeadsetHandling() {
        val receiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(context: android.content.Context?, intent: android.content.Intent?) {
                if (intent?.action == android.media.AudioManager.ACTION_AUDIO_BECOMING_NOISY &&
                    featureSettings.headsetPause && controller?.isPlaying == true
                ) {
                    pausedByHeadset = true
                    controller?.pause()
                }
            }
        }
        headsetReceiver = receiver
        runCatching {
            registerReceiver(
                receiver,
                android.content.IntentFilter(android.media.AudioManager.ACTION_AUDIO_BECOMING_NOISY)
            )
        }
        val callback = object : android.media.AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out android.media.AudioDeviceInfo>?) {
                val headset = addedDevices?.any {
                    it.type == android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                        it.type == android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                        it.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                        it.type == android.media.AudioDeviceInfo.TYPE_USB_HEADSET
                } == true
                if (headset && featureSettings.headsetResume && pausedByHeadset) {
                    pausedByHeadset = false
                    controller?.play()
                }
            }
        }
        headsetDeviceCallback = callback
        runCatching {
            (getSystemService(AUDIO_SERVICE) as android.media.AudioManager)
                .registerAudioDeviceCallback(callback, null)
        }
    }

    override fun onDestroy() {
        controller?.let { persistLastPlayback(it) }
        onlineEnrichmentJob?.cancel()
        sourceProbeJob?.cancel()
        replayGainScanJob?.cancel()
        crossfadePrepareJob?.cancel()
        CrossfadeTailMailbox.requestClear()
        volumeLongPressTracker.reset()
        AudioOutputMonitor.removeRouteChangeListener(routeProfileListener)
        AudioOutputMonitor.stop()
        headsetReceiver?.let { runCatching { unregisterReceiver(it) } }
        headsetDeviceCallback?.let {
            runCatching {
                (getSystemService(AUDIO_SERVICE) as android.media.AudioManager)
                    .unregisterAudioDeviceCallback(it)
            }
        }
        // EQ/DSP engines are owned by PlaybackService so they stay alive during background playback.
        visualizerController?.release()
        visualizerController = null
        controller?.release()
        super.onDestroy()
    }
}

/**
 * First-run / empty-library state. One clear call to action: pick the music
 * folder in a single tap, which reuses the existing folder picker and scan
 * flow. Importing individual files stays available as a quiet secondary path.
 */
@Composable
private fun EmptyLibrary(onChooseMusicFolder: () -> Unit, onImport: () -> Unit) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 18.dp)
    ) {
        Icon(Icons.Default.LibraryMusic, null, tint = Ice, modifier = Modifier.size(54.dp))
        Spacer(Modifier.height(12.dp))
        Text("Perpustakaan masih kosong", color = ShyntaxText, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(6.dp))
        Text(
            "Pilih folder tempat lagu-lagumu disimpan. Shyntax akan memindainya sekali, " +
                "lalu semua lagu di folder itu muncul di sini dan siap diputar.",
            color = MutedText, fontSize = 12.sp, textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(16.dp))
        Button(onClick = onChooseMusicFolder) {
            Icon(Icons.Default.Folder, null)
            Spacer(Modifier.width(8.dp))
            Text("Pilih folder musik")
        }
        Spacer(Modifier.height(4.dp))
        TextButton(onClick = onImport) { Text("atau pilih file audio", color = Ice) }
    }
}

@Composable
private fun LoadingLibrary() {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 18.dp)
    ) {
        Icon(Icons.Default.LibraryMusic, null, tint = Ice, modifier = Modifier.size(54.dp))
        Spacer(Modifier.height(12.dp))
        Text("Memuat perpustakaan…", color = ShyntaxText, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(6.dp))
        Text(
            "Membaca daftar lagu yang tersimpan.",
            color = MutedText, fontSize = 12.sp, textAlign = TextAlign.Center
        )
    }
}

private data class AudioProFeatures(
    val parametricFilterTypes: List<RustFilterType>,
    val onParametricApplyWithTypes: (List<Float>, List<Float>, List<Float>, List<RustFilterType>) -> Unit,
    val onAbSnapshotApply: (EqAbSnapshot) -> Unit,
    val deviceAutoProfileEnabled: Boolean,
    val savedDeviceBuckets: Set<AudioRouteBucket>,
    val onToggleDeviceAutoProfile: (Boolean) -> Unit,
    val onSaveDeviceProfile: (AudioRouteBucket) -> Unit,
    val onApplyDeviceProfile: (AudioRouteBucket) -> Unit,
    val onDeleteDeviceProfile: (AudioRouteBucket) -> Unit,
    val savedModelProfiles: List<SavedModelProfileEntry> = emptyList(),
    val onSaveModelProfile: (AudioRouteBucket, String) -> Unit = { _, _ -> },
    val onApplyModelProfile: (String) -> Unit = {},
    val onDeleteModelProfile: (String) -> Unit = {},
    val onExportDiagnostics: (String) -> Unit,
    val hasManualCover: (String) -> Boolean,
    val onPickManualCover: (String) -> Unit,
    val onClearManualCover: (String) -> Unit,
    val bitPerfectUsbEnabled: Boolean,
    val onToggleBitPerfectUsb: (Boolean) -> Unit,
    val sleepTimerState: SleepTimerState,
    val onSleepTimerStateChange: (SleepTimerState) -> Unit,
    val onSaveLyricsOffset: (String) -> Unit,
    val onWriteFileTags: (Uri, EditableTrackTags) -> Unit,
    val tagWriteStatus: String,
    val trackStats: Map<String, TrackPlayStat>,
    val onSetTrackRating: (String, Int) -> Unit,
    val excludedFolders: Set<String>,
    val onUpdateExcludedFolders: (Set<String>) -> Unit,
    val milkdropFavorites: Set<String> = emptySet(),
    val onToggleMilkdropFavorite: (MilkdropPreset) -> Unit = {},
    val milkdropPresetLocked: Boolean = false,
    val onToggleMilkdropPresetLock: () -> Unit = {},
    val milkdropBeatSensitivity: Float = 1.0f,
    val onMilkdropBeatSensitivityChange: (Float) -> Unit = {},
    val lockScreenSettings: LockScreenControlSettings = LockScreenControlSettings(),
    val onLockScreenSettingsChange: (LockScreenControlSettings) -> Unit = {},
    val scrobbleSettings: ScrobbleSettings = ScrobbleSettings(),
    val onScrobbleSettingsChange: (ScrobbleSettings) -> Unit = {},
    val globalEqStatus: GlobalEqStatus = GlobalEqStatus(),
    val onToggleGlobalEq: (Boolean) -> Unit = {},
    val replayGainScanBusy: Boolean = false,
    val replayGainScanStatus: String = "",
    val replayGainScannedCount: Int = 0,
    val onScanActiveTrackLufs: () -> Unit = {},
    val onScanAllTracksLufs: () -> Unit = {},
    val onCancelLufsScan: () -> Unit = {}
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AudioHome(
    tracks: List<Track>, libraryRestoreFinished: Boolean, recentTrackUris: List<String>, trackPlayCounts: Map<String, Int>, title: String, playing: Boolean, position: Long, duration: Long,
    playingTrackIndex: Int, shuffleEnabled: Boolean, repeatMode: Int,
    onToggleShuffle: () -> Unit, onCycleRepeat: () -> Unit,
    abRepeatStart: Long?, abRepeatEnd: Long?, onSetAbStart: () -> Unit, onSetAbEnd: () -> Unit, onClearAbRepeat: () -> Unit,
    onImport: () -> Unit, scanStatus: String, onScan: () -> Unit, onChooseMusicFolder: () -> Unit,
    onSelect: (Int) -> Unit, onPlayQueue: (List<Track>, Int) -> Unit, onFavorite: (Int) -> Unit,
    onPlayPause: () -> Unit, onNext: () -> Unit, onPrevious: () -> Unit, onSeek: (Long) -> Unit,
    eqLevels: List<Float>, eqEnabled: Boolean, eqBandCount: Int, eqPreamp: Float, eqParametricActive: Boolean, showEqualizer: Boolean,
    showLyricsControls: Boolean, onShowLyricsControls: (Boolean) -> Unit,
    lyricsText: String, playbackSpeed: Float, pitchSemitones: Int,
    onImportLyrics: () -> Unit, lyricsOnlineStatus: String, onFetchOnlineLyrics: () -> Unit,
    onSpeedChange: (Float) -> Unit, onPitchChange: (Int) -> Unit, onResetPlayback: () -> Unit,
    showDsp: Boolean, onShowDsp: (Boolean) -> Unit,
    showVisualizerSettings: Boolean, onShowVisualizerSettings: (Boolean) -> Unit,
    visualizerDisplayState: VisualizerDisplayState,
    onVisualizerDisplayMode: (VisualizerDisplayMode) -> Unit,
    onCycleVisualizerDisplayMode: () -> Unit,
    onVisualizerTouch: () -> Unit,
    onVisualizerFadeTimer: () -> Unit,
    onVisualizerBack: () -> Boolean,
    milkdropPresets: List<MilkdropPreset>,
    milkdropFailedPresetIds: Set<String>,
    featureSettings: ShyntaxFeatureSettings,
    onFeatureSettings: (ShyntaxFeatureSettings) -> Unit,
    milkdropSelectedPreset: MilkdropPreset?,
    milkdropPresetMessage: String,
    onSelectMilkdropPreset: (MilkdropPreset) -> Unit,
    onPreviousMilkdropPreset: () -> Unit,
    onNextMilkdropPreset: () -> Unit,
    onRandomMilkdropPreset: () -> Unit,
    onImportMilkdropPreset: () -> Unit,
    onDeleteMilkdropPreset: (MilkdropPreset) -> Unit,
    onMilkdropPresetResult: (MilkdropPreset, Boolean) -> Unit,
    onMilkdropUnavailable: () -> Unit,
    diagnostics: AudioDiagnosticSnapshot, artwork: Bitmap?, onRefreshSourceMetadata: () -> Unit,
    showBackupDialog: Boolean, onShowBackupDialog: (Boolean) -> Unit, backupStatus: String,
    showAudioOutputSettings: Boolean, onShowAudioOutputSettings: (Boolean) -> Unit,
    onExportBackup: () -> Unit, onImportBackup: () -> Unit,
    visualizerMode: String, visualizerWave: FloatArray, visualizerFft: FloatArray,
    visualizerFps: Int, visualizerQuality: Int, visualizerStatus: String,
    onVisualizerMode: (String) -> Unit, onVisualizerFps: (Int) -> Unit, onVisualizerQuality: (Int) -> Unit,
    dspBass: Int, dspTreble: Int, dspWidth: Int, dspLoudness: Int, reverb: ReverbSettings,
    dspCrossfeed: Int, dspBalance: Float, dspMono: Boolean, dspDitherBits: Int,
    limiterEnabled: Boolean, onLimiterChange: (Boolean) -> Unit,
    onDspChange: (Int, Int, Int, Int) -> Unit,
    onAudiophileDspChange: (Int, Float, Boolean, Int) -> Unit,
    onApplyImportedProfile: (ImportedEqProfile) -> Unit,
    onReverbChange: (ReverbSettings) -> Unit,
    onShowEqualizer: (Boolean) -> Unit, onEqToggle: (Boolean) -> Unit, onEqBandCount: (Int) -> Unit,
    onEqPreampChange: (Float) -> Unit, onEqBassBoostChange: (Int) -> Unit,
    onEqCustomPresetApply: (List<Float>) -> Unit,
    onEqChange: (Int, Float) -> Unit, onEqPreset: (String) -> Unit,
    parametricFrequencies: List<Float>, parametricGains: List<Float>, parametricQs: List<Float>,
    onParametricApply: (List<Float>, List<Float>, List<Float>) -> Unit,
    onlineMetadataEnabled: Boolean,
    onOnlineMetadataEnabledChange: (Boolean) -> Unit,
    themeMode: ShyntaxThemeMode,
    onThemeModeChange: (ShyntaxThemeMode) -> Unit,
    metadataDialogTrack: Track?,
    metadataDialogOnlineBusy: Boolean,
    metadataDialogOnlineStatus: String,
    onOpenTrackMetadata: (Track) -> Unit,
    onDismissTrackMetadata: () -> Unit,
    onSaveManualTrackMetadata: (String, String, String, String) -> Unit,
    onForceOnlineLookupForTrack: (String) -> Unit,
    proFeatures: AudioProFeatures
) {
    val screenHeightDp = LocalConfiguration.current.screenHeightDp
    val compactLayout = screenHeightDp < 760
    // Start screen: decided only once the saved library has been restored.
    // A filled library lands on Now Playing; an empty one opens straight on
    // the library, where the empty state offers the one-tap folder picker.
    // While the restore is still running the screen is Now Playing, never
    // the library just because `tracks` has not been filled yet. Once the
    // user navigates manually, that choice sticks.
    var showLibraryChoice by remember { mutableStateOf<Boolean?>(null) }
    // Lock the start-screen decision the moment the restore finishes, so
    // importing into an empty library (or emptying a filled one) later in
    // the same session never flips the screen by itself. A manual choice
    // made while the restore was still running is kept as-is.
    LaunchedEffect(libraryRestoreFinished) {
        if (libraryRestoreFinished && showLibraryChoice == null) {
            showLibraryChoice = tracks.isEmpty()
        }
    }
    val showLibrary = LibraryCache.shouldOpenLibraryOnStart(
        userChoice = showLibraryChoice,
        restoreFinished = libraryRestoreFinished,
        trackCount = tracks.size
    )
    val libraryDisplayState = LibraryCache.resolveDisplayState(
        trackCount = tracks.size,
        restoreFinished = libraryRestoreFinished
    )
    var tab by remember { mutableStateOf("Beranda") }
    var query by remember { mutableStateOf("") }
    var searchMode by remember { mutableStateOf(false) }
    var searchCategory by remember { mutableStateOf("Semua") }
    var searchHistory by remember { mutableStateOf<List<String>>(emptyList()) }
    val searchContext = androidx.compose.ui.platform.LocalContext.current
    LaunchedEffect(Unit) {
        searchHistory = searchContext.getSharedPreferences("shyntax_search", android.content.Context.MODE_PRIVATE)
            .getString("history", "").orEmpty().split("\n").filter { it.isNotBlank() }
    }
    fun rememberSearch(term: String) {
        val clean = term.trim()
        if (clean.isBlank()) return
        searchHistory = (listOf(clean) + searchHistory.filter { !it.equals(clean, true) }).take(10)
        searchContext.getSharedPreferences("shyntax_search", android.content.Context.MODE_PRIVATE)
            .edit().putString("history", searchHistory.joinToString("\n")).apply()
    }
    var groupFilter by remember { mutableStateOf<String?>(null) }
    var favoritesOnly by remember { mutableStateOf(false) }
    var sortMenu by remember { mutableStateOf(false) }
    var sortBy by remember { mutableStateOf("Judul A–Z") }
    var hierarchyPath by remember { mutableStateOf<String?>(null) }
    var openPlaylist by remember { mutableStateOf<String?>(null) }
    var pickingForPlaylist by remember { mutableStateOf(false) }
    var newPlaylistName by remember { mutableStateOf("") }
    val homeContext = androidx.compose.ui.platform.LocalContext.current
    var playlists by remember { mutableStateOf<Map<String, List<String>>>(emptyMap()) }
    LaunchedEffect(Unit) {
        playlists = runCatching {
            val raw = homeContext.getSharedPreferences("shyntax_playlists", android.content.Context.MODE_PRIVATE).getString("data", null)
            if (raw == null) emptyMap() else {
                val json = org.json.JSONObject(raw)
                val map = mutableMapOf<String, List<String>>()
                json.keys().forEach { name ->
                    val arr = json.optJSONArray(name)
                    val uris = mutableListOf<String>()
                    if (arr != null) for (i in 0 until arr.length()) arr.optString(i).takeIf { it.isNotBlank() }?.let { uris.add(it) }
                    map[name] = uris
                }
                map
            }
        }.getOrDefault(emptyMap())
    }
    fun savePlaylists(next: Map<String, List<String>>) {
        playlists = next
        runCatching {
            val json = org.json.JSONObject()
            next.forEach { (name, uris) -> json.put(name, org.json.JSONArray(uris)) }
            homeContext.getSharedPreferences("shyntax_playlists", android.content.Context.MODE_PRIVATE)
                .edit().putString("data", json.toString()).apply()
        }
    }
    // Library position (tab, group filter, favorites, hierarchy path, open
    // playlist) is intentionally kept when leaving and re-entering the
    // library, so the user returns to where they were.
    val hierarchyRootPath = remember(tracks) {
        val allPaths = tracks.map { it.folderPath }.filter { it.isNotBlank() }.distinct()
        if (allPaths.isEmpty()) "" else {
            var prefix = allPaths.first()
            for (p in allPaths) {
                var i = 0
                while (i < prefix.length && i < p.length && prefix[i] == p[i]) i++
                prefix = prefix.substring(0, i)
            }
            if (allPaths.any { it == prefix }) prefix
            else prefix.substringBeforeLast('/', missingDelimiterValue = prefix)
        }
    }
    var showSoundEngine by remember { mutableStateOf(false) }
    var soundEngineTab by remember { mutableIntStateOf(0) }
    fun openSoundEngine(initialTab: Int = 0) {
        // Refresh before the screen composes, not from a LaunchedEffect
        // inside it: these all write state the screen reads.
        AudioEffectsBridge.probeNativeStatus()
        AudioOutputMonitor.refreshOutputNow()
        onRefreshSourceMetadata()
        soundEngineTab = initialTab.coerceIn(0, 1)
        showSoundEngine = true
    }
    // Back moves up one library level at a time instead of leaving the app:
    // picking songs -> playlist -> playlist list -> category -> library home
    // -> Now Playing. Full-screen Equalizer, Sound Engine, and dialogs handle their own Back press.
    BackHandler(enabled = showLibrary && !showSoundEngine && !showEqualizer) {
        when {
            pickingForPlaylist -> pickingForPlaylist = false
            openPlaylist != null -> openPlaylist = null
            query.isNotBlank() -> query = ""
            tab == "Hirarki" && hierarchyPath != null && hierarchyPath != hierarchyRootPath -> {
                val parent = hierarchyPath!!.substringBeforeLast('/', missingDelimiterValue = hierarchyRootPath)
                hierarchyPath = if (parent.length < hierarchyRootPath.length) hierarchyRootPath else parent
            }
            groupFilter != null -> groupFilter = null
            favoritesOnly -> {
                favoritesOnly = false
                if (tab == "Lagu") tab = "Beranda"
            }
            tab != "Beranda" -> {
                tab = "Beranda"
                hierarchyPath = null
            }
            else -> showLibraryChoice = false
        }
    }
    BackHandler(enabled = showSoundEngine && !showEqualizer) {
        showSoundEngine = false
    }
    BackHandler(enabled = showEqualizer) {
        onShowEqualizer(false)
    }
    var showSettings by remember { mutableStateOf(false) }
    var miniSeeking by remember { mutableStateOf(false) }
    var miniSeekPosition by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(playingTrackIndex, duration) {
        if (duration <= 0L) miniSeeking = false
    }
    var showSleepTimer by remember { mutableStateOf(false) }
    var showSmartPlaylists by remember { mutableStateOf(false) }
    var showFolderBrowser by remember { mutableStateOf(false) }
    val sleepTimerEndMs = when (proFeatures.sleepTimerState.mode) {
        SleepTimerMode.COUNTDOWN -> proFeatures.sleepTimerState.endTimeMs
        SleepTimerMode.END_OF_TRACK -> 1L
        SleepTimerMode.OFF -> 0L
    }

    val visibleTracks = remember(tracks, recentTrackUris, trackPlayCounts, tab, groupFilter, favoritesOnly, query, sortBy, searchCategory, proFeatures.excludedFolders) {
        val recentPositions = recentTrackUris.withIndex().associate { it.value to it.index }
        val normalizedQuery = query.lowercase()
        val filtered = tracks.withIndex().filter { (_, track) ->
            !FolderBlacklistStore.isPathExcluded(track.folderPath.ifBlank { track.folderName }, proFeatures.excludedFolders) &&
                (!favoritesOnly || track.isFavorite) &&
                (tab != "Riwayat" || recentPositions.containsKey(track.uri.toString())) &&
                (tab != "Top" || (trackPlayCounts[track.uri.toString()] ?: 0) > 0) &&
                (groupFilter == null || when (tab) {
                    "Album" -> track.album == groupFilter
                    "Artis" -> track.artist == groupFilter
                    "Artis Album" -> track.albumArtist.ifBlank { "Tidak diketahui" } == groupFilter
                    "Aliran" -> track.genre.ifBlank { "Tidak diketahui" } == groupFilter
                    "Tahun" -> track.year.ifBlank { "Tidak diketahui" } == groupFilter
                    "Komposer" -> track.composer.ifBlank { "Tidak diketahui" } == groupFilter
                    "Folder" -> track.folderPath == groupFilter
                    else -> true
                }) &&
                trackMatchesSearchCategory(
                    track.title, track.artist, track.album,
                    track.albumArtist, track.folderName, searchCategory, normalizedQuery
                )
        }
        when {
            tab == "Top" || sortBy == "Terpopuler" -> filtered.sortedByDescending { trackPlayCounts[it.value.uri.toString()] ?: 0 }
            sortBy == "Judul Z–A" -> filtered.sortedByDescending { it.value.title.lowercase() }
            sortBy == "Artis" -> filtered.sortedBy { it.value.artist.lowercase() }
            sortBy == "Album" -> filtered.sortedBy { it.value.album.lowercase() }
            sortBy == "Riwayat" -> filtered.sortedBy { recentPositions[it.value.uri.toString()] ?: Int.MAX_VALUE }
            else -> filtered.sortedBy { it.value.title.lowercase() }
        }
    }
    val selectedFolderName = if (tab == "Folder" && groupFilter != null)
        tracks.firstOrNull { it.folderPath == groupFilter }?.folderName?.ifBlank { "Tidak diketahui" } ?: "Tidak diketahui"
    else ""

    if (showLyricsControls) {
        val currentPlayingTrack = tracks.getOrNull(playingTrackIndex)
        LyricsDialog(
            lyrics = lyricsText, positionMs = position, artwork = artwork,
            onImportLyrics = onImportLyrics, onSeek = onSeek,
            onlineStatus = lyricsOnlineStatus, onFetchOnline = onFetchOnlineLyrics,
            onDismiss = { onShowLyricsControls(false) },
            trackTitle = currentPlayingTrack?.title ?: title,
            trackArtist = currentPlayingTrack?.artist ?: "",
            onSaveLyricsOffset = proFeatures.onSaveLyricsOffset
        )
    }
    // DSP controls now live as a tab inside the Equalizer dialog: opening "DSP"
    // from anywhere lands on that tab.
    var eqInitialTab by remember { mutableIntStateOf(0) }
    LaunchedEffect(showDsp) {
        if (showDsp) {
            eqInitialTab = 3
            onShowEqualizer(true)
            onShowDsp(false)
        }
    }
    if (showVisualizerSettings) {
        VisualizerSettingsDialog(
            displayMode = visualizerDisplayState.mode,
            onDisplayMode = onVisualizerDisplayMode,
            mode = visualizerMode,
            fps = visualizerFps,
            quality = visualizerQuality,
            status = visualizerStatus,
            onMode = onVisualizerMode,
            onFps = onVisualizerFps,
            onQuality = onVisualizerQuality,
            presets = milkdropPresets,
            failedPresetIds = milkdropFailedPresetIds,
            selectedPreset = milkdropSelectedPreset,
            presetMessage = milkdropPresetMessage,
            onSelectPreset = onSelectMilkdropPreset,
            onPreviousPreset = onPreviousMilkdropPreset,
            onNextPreset = onNextMilkdropPreset,
            onRandomPreset = onRandomMilkdropPreset,
            onImportPreset = onImportMilkdropPreset,
            onDeletePreset = onDeleteMilkdropPreset,
            onDismiss = { onShowVisualizerSettings(false) },
            favoritePresetIds = proFeatures.milkdropFavorites,
            onToggleFavoritePreset = proFeatures.onToggleMilkdropFavorite,
            presetLocked = proFeatures.milkdropPresetLocked,
            onTogglePresetLock = proFeatures.onToggleMilkdropPresetLock,
            beatSensitivity = proFeatures.milkdropBeatSensitivity,
            onBeatSensitivityChange = proFeatures.onMilkdropBeatSensitivityChange
        )
    }
    if (showBackupDialog) {
        BackupDialog(status = backupStatus, onExport = onExportBackup, onImport = onImportBackup,
            onDismiss = { onShowBackupDialog(false) })
    }
    if (showAudioOutputSettings) {
        AudioOutputSettingsDialog(
            onDismiss = { onShowAudioOutputSettings(false) },
            bitPerfectEnabled = proFeatures.bitPerfectUsbEnabled,
            onBitPerfectToggle = proFeatures.onToggleBitPerfectUsb
        )
    }
    if (metadataDialogTrack != null) {
        val trackUriKey = metadataDialogTrack.uri.toString()
        TrackMetadataDialog(
            track = metadataDialogTrack,
            onlineMetadataEnabled = onlineMetadataEnabled,
            onlineLookupBusy = metadataDialogOnlineBusy,
            onlineLookupStatusMessage = metadataDialogOnlineStatus,
            onSaveManual = { newTitle, newArtist, newAlbum ->
                onSaveManualTrackMetadata(
                    trackUriKey,
                    newTitle,
                    newArtist,
                    newAlbum
                )
            },
            onForceOnlineLookup = {
                onForceOnlineLookupForTrack(trackUriKey)
            },
            onDismiss = onDismissTrackMetadata,
            hasManualCover = proFeatures.hasManualCover(trackUriKey),
            onPickManualCover = { proFeatures.onPickManualCover(trackUriKey) },
            onClearManualCover = { proFeatures.onClearManualCover(trackUriKey) },
            onWriteFileTags = { tags -> proFeatures.onWriteFileTags(metadataDialogTrack.uri, tags) },
            tagWriteStatusMessage = proFeatures.tagWriteStatus
        )
    }
    if (showSettings) {
        ShyntaxSettingsDialog(
            versionName = BuildConfig.VERSION_NAME,
            onlineMetadataEnabled = onlineMetadataEnabled,
            onOnlineMetadataEnabledChange = onOnlineMetadataEnabledChange,
            themeMode = themeMode,
            onThemeModeChange = onThemeModeChange,
            featureSettings = featureSettings,
            onFeatureSettings = onFeatureSettings,
            bottomBar = { MainBottomBar(
                selected = "Lainnya",
                showMiniPlayer = true,
                artwork = artwork,
                title = title,
                artist = tracks.getOrNull(playingTrackIndex)?.artist ?: "",
                playing = playing,
                position = position,
                duration = duration,
                onMiniClick = { onShowEqualizer(false); showSettings = false; showSoundEngine = false; showLibraryChoice = false },
                onPlayPause = onPlayPause,
                onSeek = onSeek,
                onLibrary = { onShowEqualizer(false); showSettings = false; showSoundEngine = false; if (searchMode) { searchMode = false; tab = "Beranda"; groupFilter = null }; showLibraryChoice = true },
                onEqualizer = { showSettings = false; eqInitialTab = 0; onShowEqualizer(true) },
                onSearch = { onShowEqualizer(false); showSettings = false; showSoundEngine = false; searchMode = true; tab = "Lagu"; showLibraryChoice = true },
                onMoreSettings = { onShowEqualizer(false); showSettings = true }
            ) },
            onDismiss = { showSettings = false },
            onOpenLibrary = { showSettings = false; showSoundEngine = false; showLibraryChoice = true },
            onSleepTimer = { showSettings = false; showSleepTimer = true },
            onOpenSoundEngine = { showSettings = false; openSoundEngine(0) },
            onOpenDiagnostics = { showSettings = false; openSoundEngine(1) },
            onOpenEqualizer = { showSettings = false; eqInitialTab = 0; onShowEqualizer(true) },
            onOpenDsp = { showSettings = false; onShowDsp(true) },
            onOpenVisualizer = { showSettings = false; showLibraryChoice = false; onShowVisualizerSettings(true) },
            onOpenAudioOutput = { showSettings = false; onShowAudioOutputSettings(true) },
            onOpenLyrics = { showSettings = false; onShowLyricsControls(true) },
            onScan = { showSettings = false; onScan() },
            onChooseMusicFolder = { showSettings = false; onChooseMusicFolder() },
            onImport = { showSettings = false; onImport() },
            onOpenBackup = { showSettings = false; onShowBackupDialog(true) },
            onOpenSmartPlaylists = { showSettings = false; showSmartPlaylists = true },
            onOpenFolderBrowser = { showSettings = false; showFolderBrowser = true },
            lockScreenSettings = proFeatures.lockScreenSettings,
            onLockScreenSettingsChange = proFeatures.onLockScreenSettingsChange,
            scrobbleSettings = proFeatures.scrobbleSettings,
            onScrobbleSettingsChange = proFeatures.onScrobbleSettingsChange,
            globalEqStatus = proFeatures.globalEqStatus,
            onToggleGlobalEq = proFeatures.onToggleGlobalEq,
            replayGainScanBusy = proFeatures.replayGainScanBusy,
            replayGainScanStatus = proFeatures.replayGainScanStatus,
            replayGainScannedCount = proFeatures.replayGainScannedCount,
            onScanActiveTrackLufs = proFeatures.onScanActiveTrackLufs,
            onScanAllTracksLufs = proFeatures.onScanAllTracksLufs,
            onCancelLufsScan = proFeatures.onCancelLufsScan
        )
    }
    if (showSleepTimer) {
        SleepTimerProDialog(
            state = proFeatures.sleepTimerState,
            nowMs = System.currentTimeMillis(),
            onSetState = proFeatures.onSleepTimerStateChange,
            onDismiss = { showSleepTimer = false }
        )
    }
    if (showSmartPlaylists) {
        SmartPlaylistsAndStatsDialog(
            tracks = tracks,
            stats = proFeatures.trackStats,
            currentTrack = tracks.getOrNull(playingTrackIndex),
            onPlayTrackList = { list, idx -> onPlayQueue(list, idx); showLibraryChoice = false },
            onSetRating = proFeatures.onSetTrackRating,
            onDismiss = { showSmartPlaylists = false }
        )
    }
    if (showFolderBrowser) {
        FolderBrowserAndFilterDialog(
            allTracks = tracks,
            excludedRules = proFeatures.excludedFolders,
            onUpdateExcludedRules = proFeatures.onUpdateExcludedFolders,
            onPlayTrack = { track, list ->
                val idx = list.indexOfFirst { it.identityKey == track.identityKey }.coerceAtLeast(0)
                onPlayQueue(list, idx)
                showLibraryChoice = false
            },
            onDismiss = { showFolderBrowser = false }
        )
    }
    if (showEqualizer) {
        EqualizerScreen(
            levels = eqLevels, enabled = eqEnabled, bandCount = eqBandCount,
            onDismiss = { onShowEqualizer(false) }, onEnabledChange = onEqToggle,
            onBandCountChange = onEqBandCount, onBandChange = onEqChange,
            preamp = eqPreamp, bassBoost = dspBass, limiterEnabled = limiterEnabled, onLimiterChange = onLimiterChange,
            onPreampChange = onEqPreampChange, onBassBoostChange = onEqBassBoostChange,
            onPreset = onEqPreset, onCustomPresetApply = onEqCustomPresetApply, onParametricApply = onParametricApply,
            initialTab = eqInitialTab,
            speed = playbackSpeed, pitchSemitones = pitchSemitones,
            bitPerfectUsbEnabled = proFeatures.bitPerfectUsbEnabled,
            onSpeedChange = onSpeedChange, onPitchChange = onPitchChange, onResetPlayback = onResetPlayback,
            dspBass = dspBass, dspTreble = dspTreble, dspWidth = dspWidth, dspLoudness = dspLoudness, reverb = reverb,
            onDspChange = onDspChange, onReverbChange = onReverbChange,
            eqParametricActive = eqParametricActive,
            parametricFrequencies = parametricFrequencies,
            parametricGains = parametricGains,
            parametricQs = parametricQs,
            parametricFilterTypes = proFeatures.parametricFilterTypes,
            onParametricApplyWithTypes = proFeatures.onParametricApplyWithTypes,
            onAbSnapshotApply = proFeatures.onAbSnapshotApply,
            dspCrossfeed = dspCrossfeed,
            dspBalance = dspBalance,
            dspMono = dspMono,
            dspDitherBits = dspDitherBits,
            onAudiophileDspChange = onAudiophileDspChange,
            onApplyImportedProfile = onApplyImportedProfile,
            bottomBar = { MainBottomBar(
                selected = "Equalizer",
                showMiniPlayer = true,
                artwork = artwork,
                title = title,
                artist = tracks.getOrNull(playingTrackIndex)?.artist ?: "",
                playing = playing,
                position = position,
                duration = duration,
                onMiniClick = { onShowEqualizer(false); showSettings = false; showSoundEngine = false; showLibraryChoice = false },
                onPlayPause = onPlayPause,
                onSeek = onSeek,
                onLibrary = { onShowEqualizer(false); showSettings = false; showSoundEngine = false; if (searchMode) { searchMode = false; tab = "Beranda"; groupFilter = null }; showLibraryChoice = true },
                onEqualizer = { showSettings = false; onShowEqualizer(true) },
                onSearch = { onShowEqualizer(false); showSettings = false; showSoundEngine = false; searchMode = true; tab = "Lagu"; showLibraryChoice = true },
                onMoreSettings = { onShowEqualizer(false); showSettings = true }
            ) }
        )
    } else if (showSoundEngine) {
        SoundEngineScreen(
            diagnostics = diagnostics,
            selectedTab = soundEngineTab,
            onSelectTab = { soundEngineTab = it },
            onBack = { showSoundEngine = false },
            onSelectDspMode = { mode ->
                AudioEffectSettingsStore.saveDspMode(homeContext, mode)
                AudioEffectsBridge.dispatchDspMode(mode)
                BitPerfectUsbController.refreshIdleStatus(homeContext)
            },
            onLimiterChange = onLimiterChange,
            onRefreshDiagnostics = onRefreshSourceMetadata,
            onOpenEqualizer = { eqInitialTab = 0; onShowEqualizer(true) },
            onOpenDspEffects = { eqInitialTab = 3; onShowEqualizer(true) },
            onOpenTempoPitch = { eqInitialTab = 2; onShowEqualizer(true) },
            onOpenVisualizer = { showSoundEngine = false; showLibraryChoice = false; onShowVisualizerSettings(true) },
            onOpenAudioOutputSettings = { onShowAudioOutputSettings(true) },
            deviceAutoProfileEnabled = proFeatures.deviceAutoProfileEnabled,
            savedDeviceBuckets = proFeatures.savedDeviceBuckets,
            onToggleDeviceAutoProfile = proFeatures.onToggleDeviceAutoProfile,
            onSaveDeviceProfile = proFeatures.onSaveDeviceProfile,
            onApplyDeviceProfile = proFeatures.onApplyDeviceProfile,
            onDeleteDeviceProfile = proFeatures.onDeleteDeviceProfile,
            activeDeviceModelName = diagnostics.output.route.device?.productName?.takeIf { it.isNotBlank() },
            savedModelProfiles = proFeatures.savedModelProfiles,
            onSaveModelProfile = proFeatures.onSaveModelProfile,
            onApplyModelProfile = proFeatures.onApplyModelProfile,
            onDeleteModelProfile = proFeatures.onDeleteModelProfile,
            onExportDiagnostics = proFeatures.onExportDiagnostics,
            bitPerfectUsbEnabled = proFeatures.bitPerfectUsbEnabled,
            onToggleBitPerfectUsb = proFeatures.onToggleBitPerfectUsb,
            bottomBar = {
                MainBottomBar(
            selected = "Lainnya",
            showMiniPlayer = true,
            artwork = artwork,
            title = title,
            artist = tracks.getOrNull(playingTrackIndex)?.artist ?: "",
            playing = playing,
            position = position,
            duration = duration,
            onMiniClick = { showSoundEngine = false; showLibraryChoice = false },
            onPlayPause = onPlayPause,
            onSeek = onSeek,
            onLibrary = { showSoundEngine = false; if (searchMode) { searchMode = false; tab = "Beranda"; groupFilter = null }; showLibraryChoice = true },
            onEqualizer = { eqInitialTab = 0; onShowEqualizer(true) },
            onSearch = { showSoundEngine = false; searchMode = true; tab = "Lagu"; showLibraryChoice = true },
            onMoreSettings = { showSettings = true }
        )
            }
        )
    } else if (showLibrary) {
    val isDarkTheme = ShyntaxThemeState.palette.isDark
    Column(
        Modifier
            .fillMaxSize()
            .background(shyntaxScreenBackdropBrush())
            .testTag(ShyntaxTestTags.LIBRARY_SCREEN)
    ) {
        Column(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(start = 14.dp, end = 14.dp, top = 8.dp)
        ) {
        LibraryBrandHeaderAndSearch(
            isDarkTheme = isDarkTheme,
            trackCount = tracks.size,
            scanStatus = scanStatus,
            query = query,
            onQueryChange = { query = it; groupFilter = null },
            onScan = onScan,
            onOpenSettings = { showSettings = true },
            onOpenSortMenu = { sortMenu = true }
        )
        if (searchMode) {
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(7.dp)
            ) {
                listOf("Semua", "Album", "Artis", "Artis Album", "Folder").forEach { category ->
                    FilterChip(
                        selected = searchCategory == category,
                        onClick = { searchCategory = category },
                        label = { Text(category, fontSize = 12.sp) }
                    )
                }
            }
            if (query.isBlank() && searchHistory.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                searchHistory.forEach { term ->
                    Row(
                        Modifier.fillMaxWidth().clickable { query = term }
                            .padding(vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(term, color = ShyntaxText, fontSize = 15.sp, modifier = Modifier.weight(1f))
                        IconButton(onClick = {
                            searchHistory = searchHistory.filter { it != term }
                            searchContext.getSharedPreferences("shyntax_search", android.content.Context.MODE_PRIVATE)
                                .edit().putString("history", searchHistory.joinToString("\n")).apply()
                        }) {
                            Icon(Icons.Default.Close, "Hapus riwayat $term", tint = MutedText)
                        }
                    }
                }
                TextButton(onClick = {
                    searchHistory = emptyList()
                    searchContext.getSharedPreferences("shyntax_search", android.content.Context.MODE_PRIVATE)
                        .edit().remove("history").apply()
                }) { Text("Hapus riwayat pencarian", color = MutedText) }
            }
            Spacer(Modifier.height(4.dp))
        }
        if (tab != "Beranda") {
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp)
        ) {
            listOf("Lagu" to "Semua", "Album" to "Album", "Artis" to "Artis", "Folder" to "Folder", "Riwayat" to "Riwayat", "Top" to "Top").forEach { (tabKey, label) ->
                val isSel = tab == tabKey && !favoritesOnly
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .background(if (isSel) shyntaxIceGlowBrush() else shyntaxGlassCardBrush())
                        .border(1.dp, shyntaxGlassBorderBrush(highlighted = isSel), RoundedCornerShape(12.dp))
                        .clickable { tab = tabKey; groupFilter = null; favoritesOnly = false; hierarchyPath = null; openPlaylist = null; pickingForPlaylist = false }
                        .padding(horizontal = 13.dp, vertical = 7.dp)
                ) {
                    Text(
                        label,
                        color = if (isSel) ShyntaxOnIce else ShyntaxText,
                        fontSize = 12.sp,
                        fontWeight = if (isSel) FontWeight.Bold else FontWeight.Medium
                    )
                }
            }
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .background(if (favoritesOnly) shyntaxIceGlowBrush() else shyntaxGlassCardBrush())
                    .border(1.dp, shyntaxGlassBorderBrush(highlighted = favoritesOnly), RoundedCornerShape(12.dp))
                    .clickable { favoritesOnly = !favoritesOnly; groupFilter = null }
                    .padding(horizontal = 12.dp, vertical = 7.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    Icon(Icons.Default.Favorite, null, tint = if (favoritesOnly) ShyntaxOnIce else Ice, modifier = Modifier.size(14.dp))
                    Text("Favorit", color = if (favoritesOnly) ShyntaxOnIce else ShyntaxText, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        }
        // Horizontally scrollable labeled action chips
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box {
                ShyntaxActionChip(
                    label = "Urutkan",
                    icon = Icons.Default.Sort,
                    onClick = { sortMenu = true }
                )
                DropdownMenu(expanded = sortMenu, onDismissRequest = { sortMenu = false }) {
                    listOf("Judul A–Z", "Judul Z–A", "Artis", "Album", "Riwayat", "Terpopuler").forEach { option ->
                        DropdownMenuItem(text = { Text(option) }, onClick = { sortBy = option; sortMenu = false })
                    }
                }
            }
            ShyntaxActionChip(
                label = "Tambah",
                icon = Icons.Default.Add,
                onClick = onImport
            )
            ShyntaxActionChip(
                label = "Mesin Suara",
                icon = Icons.Default.GraphicEq,
                onClick = { openSoundEngine(0) }
            )
            ShyntaxActionChip(
                label = "Equalizer",
                icon = Icons.Default.Tune,
                onClick = { eqInitialTab = 0; onShowEqualizer(true) }
            )
            ShyntaxActionChip(
                label = "Lirik",
                icon = Icons.Default.Lyrics,
                onClick = { onShowLyricsControls(true) }
            )
            ShyntaxActionChip(
                label = "Visualizer",
                icon = Icons.Default.Waves,
                onClick = { onShowVisualizerSettings(true) }
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                when {
                    favoritesOnly -> "LAGU FAVORIT"
                    tab == "Folder" && groupFilter != null -> selectedFolderName.uppercase()
                    groupFilter != null -> groupFilter!!.uppercase()
                    tab == "Riwayat" -> "TERAKHIR DIPUTAR"
                    tab == "Top" -> "PALING SERING DIPUTAR"
                    else -> when (tab) { "Album" -> "ALBUM"; "Artis" -> "ARTIS"; "Artis Album" -> "ARTIS ALBUM"; "Aliran" -> "ALIRAN"; "Tahun" -> "TAHUN"; "Komposer" -> "KOMPOSER"; "Folder" -> "FOLDER"; "Hirarki" -> "HIRARKI FOLDER"; "Daftar Putar" -> "DAFTAR PUTAR"; "Beranda" -> "PUSTAKA"; else -> "SEMUA LAGU" }
                },
                color = Ice, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.6.sp,
                modifier = Modifier.weight(1f)
            )
            if (tab == "Beranda" && query.isBlank() && !favoritesOnly && tracks.isNotEmpty()) {
                Text(
                    "${tracks.map { it.album }.distinct().size} album • ${tracks.map { it.artist }.distinct().size} artis",
                    color = MutedText, fontSize = 11.sp, maxLines = 1
                )
            }
        }
        if (tab == "Beranda" && query.isBlank() && !favoritesOnly) {
            data class Category(val label: String, val icon: androidx.compose.ui.graphics.vector.ImageVector, val color: Color, val count: String, val action: () -> Unit)
            val featured = listOf(
                Category("Semua Lagu", Icons.Default.MusicNote, Ice, "${tracks.size} lagu") { tab = "Lagu"; groupFilter = null },
                Category("Album", Icons.Default.Album, Color(0xFF72C4FF), "${tracks.map { it.album }.distinct().size} album") { tab = "Album"; groupFilter = null },
                Category("Artis", Icons.Default.Person, Color(0xFF6BB7F5), "${tracks.map { it.artist }.distinct().size} artis") { tab = "Artis"; groupFilter = null },
                Category("Daftar Putar", Icons.Default.QueueMusic, Color(0xFF7CCDF8), "${playlists.size} daftar") { tab = "Daftar Putar"; openPlaylist = null }
            )
            val secondary = listOf(
                Category("Folder", Icons.Default.Folder, Color(0xFF5FA8F0), "${tracks.map { it.folderPath }.distinct().size} folder") { tab = "Folder"; groupFilter = null },
                Category("Hirarki Folder", Icons.Default.AccountTree, Color(0xFF6B96EE), "") { tab = "Hirarki"; hierarchyPath = null },
                Category("Artis Album", Icons.Default.Person, Color(0xFF8AA8E6), "${tracks.map { it.albumArtist.ifBlank { "Tidak diketahui" } }.distinct().size} artis") { tab = "Artis Album"; groupFilter = null },
                Category("Aliran", Icons.Default.MusicNote, Color(0xFF7BC8E8), "${tracks.map { it.genre.ifBlank { "Tidak diketahui" } }.distinct().size} aliran") { tab = "Aliran"; groupFilter = null },
                Category("Tahun", Icons.Default.DateRange, Color(0xFF56C9CC), "${tracks.map { it.year.ifBlank { "Tidak diketahui" } }.distinct().size} tahun") { tab = "Tahun"; groupFilter = null },
                Category("Komposer", Icons.Default.LibraryMusic, Color(0xFF5ECBA6), "${tracks.map { it.composer.ifBlank { "Tidak diketahui" } }.distinct().size} komposer") { tab = "Komposer"; groupFilter = null },
                Category("Favorit", Icons.Default.Favorite, Color(0xFFE0768A), "${tracks.count { it.isFavorite }} lagu") { tab = "Lagu"; favoritesOnly = true; groupFilter = null },
                Category("Riwayat", Icons.Default.History, Color(0xFF77A2BC), "") { tab = "Riwayat"; groupFilter = null }
            )
            val previewTracks = remember(tracks, recentTrackUris, playingTrackIndex) {
                val recentOrder = recentTrackUris.mapNotNull { uriStr ->
                    tracks.withIndex().firstOrNull { it.value.identityKey == uriStr || it.value.uri.toString() == uriStr }
                }
                val combined = (recentOrder + tracks.withIndex().toList()).distinctBy { it.value.identityKey }
                combined.take(4)
            }
            LazyColumn(
                Modifier.weight(1f),
                contentPadding = PaddingValues(bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                when (libraryDisplayState) {
                    LibraryDisplayState.LOADING -> item { LoadingLibrary() }
                    LibraryDisplayState.EMPTY -> item {
                        EmptyLibrary(onChooseMusicFolder = onChooseMusicFolder, onImport = onImport)
                    }
                    LibraryDisplayState.FILLED -> {
                        // 2x2 compact horizontal Black Ice Blue frosted Bento cards (matching mockup #1)
                        items(featured.chunked(2)) { pair ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                pair.forEachIndexed { idxInRow, category ->
                                    val isPrimary = category.label == "Semua Lagu"
                                    Box(
                                        modifier = Modifier
                                            .weight(1f)
                                            .clip(RoundedCornerShape(16.dp))
                                            .background(shyntaxGlassCardBrush(highlighted = isPrimary && isDarkTheme))
                                            .border(1.dp, shyntaxGlassBorderBrush(highlighted = isPrimary), RoundedCornerShape(16.dp))
                                            .clickable(onClick = category.action)
                                            .padding(horizontal = 10.dp, vertical = 11.dp)
                                    ) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Box(
                                                modifier = Modifier
                                                    .size(34.dp)
                                                    .clip(RoundedCornerShape(10.dp))
                                                    .background(category.color.copy(alpha = if (isDarkTheme) 0.16f else 0.14f))
                                                    .border(1.dp, category.color.copy(alpha = 0.32f), RoundedCornerShape(10.dp)),
                                                contentAlignment = Alignment.Center
                                            ) {
                                                Icon(category.icon, null, tint = category.color, modifier = Modifier.size(17.dp))
                                            }
                                            Spacer(Modifier.width(8.dp))
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(
                                                    category.label,
                                                    color = ShyntaxText,
                                                    fontSize = 12.5.sp,
                                                    fontWeight = FontWeight.SemiBold,
                                                    maxLines = 1,
                                                    softWrap = false,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                                Text(
                                                    category.count,
                                                    color = MutedText,
                                                    fontSize = 11.sp,
                                                    maxLines = 1,
                                                    softWrap = false,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                            Icon(
                                                Icons.Default.ChevronRight,
                                                null,
                                                tint = Ice.copy(alpha = 0.65f),
                                                modifier = Modifier.size(15.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        // Terakhir Diputar quick playback list (matching mockup #1)
                        if (previewTracks.isNotEmpty()) {
                            item {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = "Terakhir Diputar",
                                        color = ShyntaxText,
                                        fontSize = 16.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(8.dp))
                                            .clickable { tab = "Lagu"; groupFilter = null }
                                            .padding(horizontal = 4.dp, vertical = 2.dp)
                                    ) {
                                        Text("Lihat Semua", color = Ice, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                        Icon(Icons.Default.ChevronRight, null, tint = Ice, modifier = Modifier.size(16.dp))
                                    }
                                }
                            }
                            items(previewTracks, key = { "recent_${it.value.identityKey}" }) { indexed ->
                                val tr = indexed.value
                                val isActive = indexed.index == playingTrackIndex
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(15.dp))
                                        .background(shyntaxGlassCardBrush(highlighted = isActive))
                                        .border(1.dp, shyntaxGlassBorderBrush(highlighted = isActive), RoundedCornerShape(15.dp))
                                        .clickable { onSelect(indexed.index) }
                                        .padding(horizontal = 10.dp, vertical = 9.dp)
                                ) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        TrackArtwork(tr.uri, Modifier.size(46.dp).clip(RoundedCornerShape(10.dp)), releaseMbid = tr.onlineReleaseMbid)
                                        Spacer(Modifier.width(12.dp))
                                        Column(Modifier.weight(1f)) {
                                            Text(
                                                tr.title,
                                                color = if (isActive) Ice else ShyntaxText,
                                                fontSize = 14.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            Text(
                                                tr.artist,
                                                color = MutedText,
                                                fontSize = 12.sp,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                        if (isActive) {
                                            ShyntaxMiniEqBars()
                                            Spacer(Modifier.width(10.dp))
                                        }
                                        Text(
                                            formatDurationMs(tr.durationMs),
                                            color = MutedText,
                                            fontSize = 11.5.sp,
                                            fontWeight = FontWeight.Medium
                                        )
                                        IconButton(
                                            onClick = { onOpenTrackMetadata(tr) },
                                            modifier = Modifier.size(32.dp)
                                        ) {
                                            Icon(Icons.Default.MoreVert, "Detail & Edit Metadata", tint = MutedText, modifier = Modifier.size(17.dp))
                                        }
                                    }
                                }
                            }
                        }

                        item {
                            Text(
                                "TELUSURI LAINNYA",
                                color = MutedText,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 1.4.sp,
                                modifier = Modifier.padding(top = 4.dp, start = 2.dp)
                            )
                        }
                        item {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(16.dp))
                                    .background(shyntaxGlassCardBrush())
                                    .border(1.dp, shyntaxGlassBorderBrush(), RoundedCornerShape(16.dp))
                            ) {
                                Column {
                                    secondary.forEachIndexed { idx, category ->
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clickable { category.action() }
                                                .padding(horizontal = 14.dp, vertical = 11.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Box(
                                                modifier = Modifier
                                                    .size(36.dp)
                                                    .clip(RoundedCornerShape(10.dp))
                                                    .background(category.color.copy(alpha = 0.16f))
                                                    .border(1.dp, category.color.copy(alpha = 0.28f), RoundedCornerShape(10.dp)),
                                                contentAlignment = Alignment.Center
                                            ) {
                                                Icon(category.icon, null, tint = category.color, modifier = Modifier.size(18.dp))
                                            }
                                            Spacer(Modifier.width(14.dp))
                                            Text(
                                                category.label,
                                                color = ShyntaxText,
                                                fontSize = 14.5.sp,
                                                fontWeight = FontWeight.Medium,
                                                modifier = Modifier.weight(1f),
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            if (category.count.isNotBlank()) {
                                                Box(
                                                    modifier = Modifier
                                                        .clip(RoundedCornerShape(999.dp))
                                                        .background(PanelRaised)
                                                        .padding(horizontal = 9.dp, vertical = 3.dp)
                                                ) {
                                                    Text(
                                                        category.count,
                                                        color = MutedText,
                                                        fontSize = 11.sp
                                                    )
                                                }
                                                Spacer(Modifier.width(6.dp))
                                            }
                                            Icon(
                                                Icons.Default.ChevronRight,
                                                null,
                                                tint = MutedText.copy(alpha = 0.65f),
                                                modifier = Modifier.size(18.dp)
                                            )
                                        }
                                        if (idx < secondary.lastIndex) {
                                            HorizontalDivider(
                                                color = ShyntaxBorder.copy(alpha = 0.4f),
                                                thickness = 0.5.dp,
                                                modifier = Modifier.padding(start = 64.dp, end = 14.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } else if (tab == "Daftar Putar") {
            val currentPlaylist = openPlaylist
            if (pickingForPlaylist && currentPlaylist != null) {
                Column(Modifier.weight(1f)) {
                    TextButton(onClick = { pickingForPlaylist = false }) { Icon(Icons.Default.ArrowBack, null); Text("Selesai memilih") }
                    Text("Ketuk tanda tambah untuk memasukkan lagu ke \"$currentPlaylist\"", color = MutedText, fontSize = 11.sp, modifier = Modifier.padding(bottom = 6.dp))
                    LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(tracks, key = { it.identityKey }) { track ->
                            val added = playlists[currentPlaylist].orEmpty().contains(track.identityKey) ||
                                playlists[currentPlaylist].orEmpty().contains(track.uri.toString())
                            Surface(color = Panel, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
                                Row(Modifier.padding(start = 8.dp, end = 2.dp, top = 7.dp, bottom = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                                    TrackArtwork(track.uri, Modifier.size(48.dp), releaseMbid = track.onlineReleaseMbid)
                                    Spacer(Modifier.width(11.dp))
                                    Column(Modifier.weight(1f)) {
                                        Text(track.title, color = ShyntaxText, fontWeight = FontWeight.SemiBold, maxLines = 1)
                                        Text(track.artist, color = MutedText, fontSize = 11.sp, maxLines = 1)
                                    }
                                    IconButton(onClick = {
                                        if (!added) savePlaylists(playlists + (currentPlaylist to (playlists[currentPlaylist].orEmpty() + track.identityKey)))
                                    }) { Icon(if (added) Icons.Default.Check else Icons.Default.Add, "Tambah ke daftar putar", tint = Ice) }
                                }
                            }
                        }
                        if (libraryDisplayState == LibraryDisplayState.LOADING) {
                            item { LoadingLibrary() }
                        } else if (tracks.isEmpty()) {
                            item { Text("Belum ada lagu di pustaka.", color = MutedText, modifier = Modifier.padding(18.dp)) }
                        }
                    }
                }
            } else if (currentPlaylist != null) {
                val playlistTracks = playlists[currentPlaylist].orEmpty().mapNotNull { key ->
                    tracks.firstOrNull { it.identityKey == key || it.uri.toString() == key }
                }.distinctBy { it.identityKey }
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = { openPlaylist = null }) { Icon(Icons.Default.ArrowBack, null); Text("Daftar Putar") }
                        Spacer(Modifier.weight(1f))
                        TextButton(onClick = { pickingForPlaylist = true }) { Icon(Icons.Default.Add, null); Text("Tambah Lagu") }
                    }
                    LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(playlistTracks, key = { it.identityKey }) { track ->
                            Surface(color = Panel, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
                                Row(Modifier.padding(start = 8.dp, end = 2.dp, top = 7.dp, bottom = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                                    TrackArtwork(track.uri, Modifier.size(48.dp), releaseMbid = track.onlineReleaseMbid)
                                    Spacer(Modifier.width(11.dp))
                                    Column(Modifier.weight(1f).clickable {
                                        val idx = playlistTracks.indexOfFirst { it.identityKey == track.identityKey }
                                        if (idx >= 0) onPlayQueue(playlistTracks, idx)
                                    }.padding(vertical = 5.dp)) {
                                        Text(track.title, color = ShyntaxText, fontWeight = FontWeight.SemiBold, maxLines = 1)
                                        Text("${track.artist}  •  ${formatDurationMs(track.durationMs)}", color = MutedText, fontSize = 11.sp, maxLines = 1)
                                    }
                                    IconButton(onClick = {
                                        savePlaylists(playlists + (currentPlaylist to playlists[currentPlaylist].orEmpty().filter { it != track.identityKey && it != track.uri.toString() }))
                                    }) { Icon(Icons.Default.Close, "Keluarkan dari daftar putar", tint = MutedText) }
                                }
                            }
                        }
                        if (playlistTracks.isEmpty()) item { Text("Daftar putar ini masih kosong. Ketuk Tambah Lagu untuk mengisinya.", color = MutedText, modifier = Modifier.padding(18.dp)) }
                    }
                }
            } else {
                Column(Modifier.weight(1f)) {
                    TextButton(onClick = { tab = "Beranda" }) { Icon(Icons.Default.ArrowBack, null); Text("Kembali ke pustaka") }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = newPlaylistName, onValueChange = { newPlaylistName = it },
                            modifier = Modifier.weight(1f), singleLine = true,
                            placeholder = { Text("Nama daftar putar baru", color = MutedText, fontSize = 13.sp) },
                            shape = RoundedCornerShape(12.dp),
                            colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = Ice, unfocusedBorderColor = ShyntaxBorder, focusedTextColor = ShyntaxText, unfocusedTextColor = ShyntaxText)
                        )
                        Spacer(Modifier.width(8.dp))
                        Button(onClick = {
                            val name = newPlaylistName.trim()
                            if (name.isNotBlank() && !playlists.containsKey(name)) { savePlaylists(playlists + (name to emptyList())); newPlaylistName = "" }
                        }) { Text("Buat") }
                    }
                    Spacer(Modifier.height(10.dp))
                    LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(playlists.keys.sorted(), key = { it }) { name ->
                            val uris = playlists[name].orEmpty()
                            Surface(color = Panel, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
                                Row(Modifier.padding(start = 8.dp, end = 2.dp, top = 7.dp, bottom = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Box(Modifier.size(46.dp).background(Color(0xFFB08968), androidx.compose.foundation.shape.CircleShape), contentAlignment = Alignment.Center) {
                                        Icon(Icons.Default.QueueMusic, null, tint = Color.White, modifier = Modifier.size(24.dp))
                                    }
                                    Spacer(Modifier.width(11.dp))
                                    Column(Modifier.weight(1f).clickable { openPlaylist = name }.padding(vertical = 5.dp)) {
                                        Text(name, color = ShyntaxText, fontWeight = FontWeight.SemiBold, maxLines = 1)
                                        Text("${uris.size} lagu", color = MutedText, fontSize = 11.sp)
                                    }
                                    IconButton(onClick = {
                                        val pts = uris.mapNotNull { u -> tracks.firstOrNull { it.uri.toString() == u } }
                                        if (pts.isNotEmpty()) onPlayQueue(pts, 0)
                                    }) { Icon(Icons.Default.PlayArrow, "Putar daftar putar", tint = Ice) }
                                    IconButton(onClick = { savePlaylists(playlists - name) }) { Icon(Icons.Default.Delete, "Hapus daftar putar", tint = MutedText) }
                                }
                            }
                        }
                        if (playlists.isEmpty()) item { Text("Belum ada daftar putar. Buat yang pertama dengan kolom di atas.", color = MutedText, modifier = Modifier.padding(18.dp)) }
                    }
                }
            }
        } else if (tab == "Hirarki") {
            val allPaths = remember(tracks) { tracks.map { it.folderPath }.filter { it.isNotBlank() }.distinct() }
            val rootPath = hierarchyRootPath
            val currentPath = hierarchyPath ?: rootPath
            val childFolders = remember(tracks, currentPath) {
                allPaths.filter { it != currentPath && it.startsWith(currentPath + "/") }
                    .map { path ->
                        val segment = path.removePrefix(currentPath + "/").substringBefore('/')
                        val full = currentPath + "/" + segment
                        Triple(segment, full, tracks.count { it.folderPath == full || it.folderPath.startsWith(full + "/") })
                    }.distinctBy { it.second }.sortedBy { it.first.lowercase() }
            }
            val directTracks = remember(tracks, currentPath) { tracks.filter { it.folderPath == currentPath } }
            LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                item {
                    TextButton(onClick = {
                        if (currentPath == rootPath) { tab = "Beranda"; hierarchyPath = null }
                        else hierarchyPath = currentPath.substringBeforeLast('/', missingDelimiterValue = rootPath).let { parent -> if (parent.length < rootPath.length) rootPath else parent }
                    }) { Icon(Icons.Default.ArrowBack, null); Text(if (currentPath == rootPath) "Kembali ke pustaka" else "Folder di atasnya") }
                }
                item {
                    Text(currentPath.substringAfterLast('/').ifBlank { "Folder" }, color = ShyntaxText, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                }
                items(childFolders, key = { it.second }) { child ->
                    Surface(color = Panel, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
                        Row(Modifier.padding(10.dp).clickable { hierarchyPath = child.second }, verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.size(46.dp).background(Color(0xFF4C7DD9), androidx.compose.foundation.shape.CircleShape), contentAlignment = Alignment.Center) {
                                Icon(Icons.Default.Folder, null, tint = Color.White, modifier = Modifier.size(24.dp))
                            }
                            Spacer(Modifier.width(11.dp))
                            Column(Modifier.weight(1f)) {
                                Text(child.first, color = ShyntaxText, fontWeight = FontWeight.SemiBold, maxLines = 1)
                                Text("${child.third} lagu", color = MutedText, fontSize = 11.sp)
                            }
                            Icon(Icons.Default.ChevronRight, null, tint = MutedText)
                        }
                    }
                }
                if (directTracks.isNotEmpty()) item {
                    Surface(color = PanelRaised, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
                        Row(Modifier.padding(10.dp).clickable { tab = "Folder"; groupFilter = currentPath }, verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.PlayArrow, null, tint = Ice)
                            Spacer(Modifier.width(8.dp))
                            Text("Lihat ${directTracks.size} lagu di folder ini", color = ShyntaxText, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
                if (childFolders.isEmpty() && directTracks.isEmpty()) item {
                    Text("Tidak ada folder di sini.", color = MutedText, modifier = Modifier.padding(18.dp))
                }
            }
        } else if (libraryDisplayState != LibraryDisplayState.FILLED) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                if (libraryDisplayState == LibraryDisplayState.LOADING) {
                    LoadingLibrary()
                } else {
                    EmptyLibrary(onChooseMusicFolder = onChooseMusicFolder, onImport = onImport)
                }
            }
        } else if (tab in listOf("Album", "Artis", "Artis Album", "Aliran", "Tahun", "Komposer", "Folder") && groupFilter == null && !favoritesOnly) {
            val groups = when (tab) {
                "Album" -> tracks.groupBy { it.album }
                "Folder" -> tracks.groupBy { it.folderPath }
                "Artis Album" -> tracks.groupBy { it.albumArtist.ifBlank { "Tidak diketahui" } }
                "Aliran" -> tracks.groupBy { it.genre.ifBlank { "Tidak diketahui" } }
                "Tahun" -> tracks.groupBy { it.year.ifBlank { "Tidak diketahui" } }
                "Komposer" -> tracks.groupBy { it.composer.ifBlank { "Tidak diketahui" } }
                else -> tracks.groupBy { it.artist }
            }
            LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                item {
                    TextButton(onClick = { tab = "Beranda" }) { Icon(Icons.Default.ArrowBack, null); Text("Kembali ke pustaka") }
                }
                items(groups.keys.sorted().chunked(2)) { rowNames ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        rowNames.forEach { name ->
                            val groupTracks = groups[name].orEmpty()
                            Surface(color = Panel, shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.weight(1f).clickable { groupFilter = name }) {
                                Column(Modifier.padding(10.dp)) {
                                    val coverTrack = groupTracks.firstOrNull()
                                    if (coverTrack != null && tab == "Album") {
                                        TrackArtwork(coverTrack.uri, Modifier.fillMaxWidth().aspectRatio(1f), releaseMbid = coverTrack.onlineReleaseMbid)
                                    } else {
                                        Box(Modifier.fillMaxWidth().aspectRatio(1f).background(
                                            androidx.compose.ui.graphics.Brush.linearGradient(listOf(Color(0xFF14425C), Color(0xFF0A0D11), Color(0xFF123240))),
                                            RoundedCornerShape(10.dp)), contentAlignment = Alignment.Center) {
                                            Icon(when (tab) { "Folder" -> Icons.Default.Folder; "Aliran" -> Icons.Default.MusicNote; "Tahun" -> Icons.Default.DateRange; "Komposer" -> Icons.Default.LibraryMusic; else -> Icons.Default.Person }, null, tint = ArtworkIce, modifier = Modifier.size(48.dp))
                                        }
                                    }
                                    Spacer(Modifier.height(9.dp))
                                    Text(
                                        if (tab == "Folder") groupTracks.firstOrNull()?.folderName?.ifBlank { "Tidak diketahui" } ?: "Tidak diketahui" else name,
                                        color = ShyntaxText, fontWeight = FontWeight.SemiBold, maxLines = 1
                                    )
                                    Text("${groupTracks.size} lagu", color = MutedText, fontSize = 11.sp)
                                }
                            }
                        }
                        if (rowNames.size == 1) Spacer(Modifier.weight(1f))
                    }
                }
            }
        } else {
            // Inside a folder, playback queues exactly the displayed folder list;
            // everywhere else the historical whole-library behaviour is kept.
            val playIndexed: (IndexedValue<Track>) -> Unit = { indexed ->
                if (tab == "Folder" && groupFilter != null) {
                    val positionInFolder = visibleTracks.indexOfFirst { it.value.identityKey == indexed.value.identityKey }
                    if (positionInFolder >= 0) onPlayQueue(visibleTracks.map { it.value }, positionInFolder)
                    else onSelect(indexed.index)
                } else onSelect(indexed.index)
            }
            LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (groupFilter != null) item {
                    TextButton(onClick = { groupFilter = null }) { Icon(Icons.Default.ArrowBack, null); Text("Kembali ke ${tab.lowercase()}") }
                } else if (tab != "Beranda") item {
                    TextButton(onClick = { tab = "Beranda"; favoritesOnly = false }) { Icon(Icons.Default.ArrowBack, null); Text("Kembali ke pustaka") }
                }
                items(visibleTracks, key = { it.value.identityKey }) { indexed ->
                    val track = indexed.value
                    val isActiveTrack = indexed.index == playingTrackIndex
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(15.dp))
                            .background(shyntaxGlassCardBrush(highlighted = isActiveTrack))
                            .border(1.dp, shyntaxGlassBorderBrush(highlighted = isActiveTrack), RoundedCornerShape(15.dp))
                            .clickable { playIndexed(indexed) }
                            .padding(start = 10.dp, end = 8.dp, top = 8.dp, bottom = 8.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            TrackArtwork(track.uri, Modifier.size(48.dp).clip(RoundedCornerShape(10.dp)), releaseMbid = track.onlineReleaseMbid)
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f)) {
                                Text(
                                    track.title,
                                    color = if (isActiveTrack) Ice else ShyntaxText,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    "${track.artist}  •  ${formatDurationMs(track.durationMs)}",
                                    color = MutedText,
                                    fontSize = 11.5.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            if (isActiveTrack) {
                                ShyntaxMiniEqBars()
                                Spacer(Modifier.width(6.dp))
                            }
                            IconButton(
                                onClick = { onFavorite(indexed.index) },
                                modifier = Modifier.size(34.dp)
                            ) {
                                Icon(
                                    if (track.isFavorite) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                                    "Favorit",
                                    tint = if (track.isFavorite) Ice else MutedText,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                            IconButton(
                                onClick = { onOpenTrackMetadata(track) },
                                modifier = Modifier.size(32.dp)
                            ) {
                                Icon(Icons.Default.Edit, "Detail & Edit Metadata", tint = MutedText, modifier = Modifier.size(16.dp))
                            }
                            Spacer(Modifier.width(2.dp))
                            Box(
                                modifier = Modifier
                                    .size(34.dp)
                                    .clip(CircleShape)
                                    .background(
                                        if (isActiveTrack) shyntaxIceCircleBrush()
                                        else shyntaxGlassCardBrush()
                                    )
                                    .border(1.dp, shyntaxGlassBorderBrush(highlighted = isActiveTrack), CircleShape)
                                    .clickable { if (isActiveTrack) onPlayPause() else playIndexed(indexed) },
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    if (isActiveTrack && playing) Icons.Default.Pause else Icons.Default.PlayArrow,
                                    "Putar",
                                    tint = if (isActiveTrack) ShyntaxOnIce else Ice,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }
                }
                if (visibleTracks.isEmpty()) item {
                    Text(if (tab == "Riwayat") "Belum ada riwayat pemutaran." else "Tidak ada lagu yang cocok.", color = MutedText, fontSize = 13.sp, modifier = Modifier.padding(18.dp))
                }
            }
        }
        }
        MainBottomBar(
            selected = "Pustaka",
            showMiniPlayer = true,
            artwork = artwork,
            title = title,
            artist = tracks.getOrNull(playingTrackIndex)?.artist ?: "",
            playing = playing,
            position = position,
            duration = duration,
            onMiniClick = { showSoundEngine = false; showLibraryChoice = false },
            onPlayPause = onPlayPause,
            onSeek = onSeek,
            onLibrary = { showSoundEngine = false; searchMode = false; tab = "Beranda"; groupFilter = null; favoritesOnly = false; hierarchyPath = null; openPlaylist = null; pickingForPlaylist = false; showLibraryChoice = true },
            onEqualizer = { eqInitialTab = 0; onShowEqualizer(true) },
            onSearch = { showSoundEngine = false; searchMode = true; tab = "Lagu"; showLibraryChoice = true },
            onMoreSettings = { showSettings = true }
        )
    }
    } else {
        val activeIndex = playingTrackIndex.takeIf { it in tracks.indices } ?: -1
        val activeTrack = tracks.getOrNull(activeIndex)
        var isSeeking by remember { mutableStateOf(false) }
        var seekPreview by remember { mutableFloatStateOf(0f) }
        LaunchedEffect(playingTrackIndex, duration) {
            if (duration <= 0L) isSeeking = false
        }
        val maxDuration = duration.coerceAtLeast(1L).toFloat()
        val displayedPositionMs = if (isSeeking) seekPreview.toLong() else position
        val sliderNow = if (duration > 0L) {
            (if (isSeeking) seekPreview else position.toFloat()).coerceIn(0f, maxDuration)
        } else {
            0f
        }
        var dynamicBackground by remember { mutableStateOf(true) }
        val maxArtworkSize = when {
            screenHeightDp < 700 -> 176.dp
            screenHeightDp < 840 -> 206.dp
            else -> 288.dp
        }
        fun timeLabel(ms: Long): String {
            val total = (ms.coerceAtLeast(0L) / 1000L).toInt()
            return "%02d:%02d".format(total / 60, total % 60)
        }
        // Mode Background-lalu-fullscreen: UI fade out sesudah 2 detik tanpa
        // sentuhan, system bar sembunyi; sentuh layar memunculkan UI lagi
        // dan timer mulai ulang; Back keluar ke mode Background.
        val visualizerUiAlpha = if (visualizerDisplayState.uiVisible) 1f else 0f
        val visualizerScrimAlpha = if (visualizerDisplayState.uiVisible) featureSettings.controlTransparency else 0f
        LaunchedEffect(
            visualizerDisplayState.mode,
            visualizerDisplayState.uiVisible,
            visualizerDisplayState.lastTouchMs
        ) {
            if (visualizerDisplayState.mode == VisualizerDisplayMode.BackgroundFullscreen &&
                visualizerDisplayState.uiVisible
            ) {
                delay(VisualizerDisplayState.FADE_DELAY_MS)
                onVisualizerFadeTimer()
            }
        }
        // Durasi preset Milkdrop: ganti otomatis sesudah durasi terpilih (kecuali preset dikunci).
        LaunchedEffect(
            visualizerMode, visualizerDisplayState.mode,
            featureSettings.presetDurationSeconds, milkdropSelectedPreset?.id,
            proFeatures.milkdropPresetLocked
        ) {
            val seconds = featureSettings.presetDurationSeconds
            if (seconds > 0 && !proFeatures.milkdropPresetLocked &&
                visualizerMode == VISUALIZER_MODE_MILKDROP &&
                visualizerDisplayState.visualizerActive
            ) {
                delay(seconds * 1000L)
                onNextMilkdropPreset()
            }
        }
        BackHandler(enabled = visualizerDisplayState.isFullscreenHidden) {
            onVisualizerBack()
        }
        val nowPlayingView = LocalView.current
        val fullscreenHidden = visualizerDisplayState.isFullscreenHidden
        DisposableEffect(fullscreenHidden) {
            val window = (nowPlayingView.context as? android.app.Activity)?.window
            val controller = window?.let { WindowCompat.getInsetsController(it, nowPlayingView) }
            if (fullscreenHidden) {
                controller?.systemBarsBehavior =
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                controller?.hide(WindowInsetsCompat.Type.systemBars())
            }
            onDispose {
                if (fullscreenHidden) controller?.show(WindowInsetsCompat.Type.systemBars())
            }
        }
        val keepScreenOn = proFeatures.lockScreenSettings.keepScreenOnNowPlaying
        DisposableEffect(keepScreenOn) {
            val window = (nowPlayingView.context as? android.app.Activity)?.window
            if (keepScreenOn) {
                window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            onDispose {
                if (keepScreenOn) {
                    window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }
        }
        val fullscreenHiddenState = rememberUpdatedState(fullscreenHidden)
        val visualizerTouchState = rememberUpdatedState(onVisualizerTouch)
        val nextPresetState = rememberUpdatedState(onNextMilkdropPreset)
        val prevPresetState = rememberUpdatedState(onPreviousMilkdropPreset)
        val isDarkNowPlaying = ShyntaxThemeState.palette.isDark
        Box(
            Modifier
                .fillMaxSize()
                .background(shyntaxScreenBackdropBrush())
                .testTag(ShyntaxTestTags.NOW_PLAYING_SCREEN)
        ) {
            if (visualizerDisplayState.visualizerActive) {
                VisualizerBackground(
                    mode = visualizerMode,
                    waveform = visualizerWave,
                    fft = visualizerFft,
                    fps = visualizerFps,
                    quality = visualizerQuality,
                    milkdropPreset = milkdropSelectedPreset,
                    onMilkdropPresetResult = onMilkdropPresetResult,
                    onMilkdropUnavailable = onMilkdropUnavailable,
                    beatSensitivity = proFeatures.milkdropBeatSensitivity,
                    modifier = Modifier.fillMaxSize()
                )
                Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = visualizerScrimAlpha)))
            } else if (dynamicBackground && artwork != null) {
                Image(
                    artwork.asImageBitmap(), null,
                    Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                    alpha = featureSettings.backgroundIntensity,
                    colorFilter = androidx.compose.ui.graphics.ColorFilter.colorMatrix(
                        androidx.compose.ui.graphics.ColorMatrix().apply {
                            setToSaturation(featureSettings.backgroundSaturation)
                        }
                    )
                )
                Box(Modifier.fillMaxSize().background(ShyntaxArtworkScrim))
            }
            Column(Modifier.fillMaxSize().graphicsLayer { alpha = visualizerUiAlpha }) {
                NowPlayingMainBody(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    isDarkNowPlaying = isDarkNowPlaying,
                    activeTrack = activeTrack,
                    activeIndex = activeIndex,
                    tracksSize = tracks.size,
                    artwork = artwork,
                    maxArtworkSize = maxArtworkSize,
                    title = title,
                    playing = playing,
                    position = position,
                    duration = duration,
                    displayedPositionMs = displayedPositionMs,
                    sliderNow = sliderNow,
                    maxDuration = maxDuration,
                    shuffleEnabled = shuffleEnabled,
                    repeatMode = repeatMode,
                    abRepeatStart = abRepeatStart,
                    abRepeatEnd = abRepeatEnd,
                    sleepTimerEndMs = sleepTimerEndMs,
                    dynamicBackground = dynamicBackground,
                    visualizerDisplayState = visualizerDisplayState,
                    diagnostics = diagnostics,
                    onSeekPreview = { isSeeking = true; seekPreview = it },
                    onSeekFinish = {
                        val target = seekPreview.toLong().coerceIn(0L, duration.coerceAtLeast(0L))
                        isSeeking = false
                        onSeek(target)
                    },
                    onPrevious = onPrevious,
                    onPlayPause = onPlayPause,
                    onNext = onNext,
                    onToggleShuffle = onToggleShuffle,
                    onCycleRepeat = onCycleRepeat,
                    onSetAbStart = onSetAbStart,
                    onSetAbEnd = onSetAbEnd,
                    onClearAbRepeat = onClearAbRepeat,
                    onFavoriteActive = { if (activeIndex in tracks.indices) onFavorite(activeIndex) },
                    onOpenLibrary = { showSoundEngine = false; showLibraryChoice = true },
                    onOpenTrackMetadata = onOpenTrackMetadata,
                    onShowLyricsControls = { onShowLyricsControls(true) },
                    onOpenSoundEngine = { openSoundEngine(it) },
                    onOpenEqualizer = { eqInitialTab = 0; onShowEqualizer(true) },
                    onShowVisualizerSettings = { onShowVisualizerSettings(true) },
                    onShowAudioOutputSettings = { onShowAudioOutputSettings(true) },
                    onToggleDynamicBackground = { dynamicBackground = !dynamicBackground },
                    onShowSettings = { showSettings = true },
                    onCycleVisualizerDisplayMode = onCycleVisualizerDisplayMode,
                    onShowSleepTimer = { showSleepTimer = true },
                    timeLabel = ::timeLabel
                )
                // Bilah bawah 4 ikon referensi King: daftar pustaka,
                // equalizer, cari lagu, pengaturan lainnya.
                MainBottomBar(
                    selected = "",
                    showMiniPlayer = false,
                    artwork = artwork,
                    title = title,
                    artist = tracks.getOrNull(playingTrackIndex)?.artist ?: "",
                    playing = playing,
                    position = position,
                    duration = duration,
                    onMiniClick = { showSoundEngine = false; showLibraryChoice = false },
                    onPlayPause = onPlayPause,
                    onSeek = onSeek,
                    onLibrary = { showSoundEngine = false; if (searchMode) { searchMode = false; tab = "Beranda"; groupFilter = null }; showLibraryChoice = true },
                    onEqualizer = { eqInitialTab = 0; onShowEqualizer(true) },
                    onSearch = { showSoundEngine = false; searchMode = true; tab = "Lagu"; showLibraryChoice = true },
                    onMoreSettings = { showSettings = true }
                )
            }
            if (fullscreenHidden) {
                // Ketuk untuk memunculkan UI; geser kiri/kanan saat mode Milkdrop untuk ganti preset.
                Box(
                    Modifier
                        .fillMaxSize()
                        .pointerInput(visualizerMode) {
                            if (visualizerMode == VISUALIZER_MODE_MILKDROP) {
                                var totalDragX = 0f
                                detectHorizontalDragGestures(
                                    onDragStart = { totalDragX = 0f },
                                    onDragCancel = { totalDragX = 0f },
                                    onDragEnd = {
                                        val thresholdPx = 72.dp.toPx()
                                        if (totalDragX <= -thresholdPx) {
                                            nextPresetState.value()
                                        } else if (totalDragX >= thresholdPx) {
                                            prevPresetState.value()
                                        }
                                        totalDragX = 0f
                                    },
                                    onHorizontalDrag = { change, dragAmount ->
                                        totalDragX += dragAmount
                                        if (kotlin.math.abs(totalDragX) > 20f) {
                                            change.consume()
                                        }
                                    }
                                )
                            }
                        }
                        .clickable(
                            interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() },
                            indication = null
                        ) { visualizerTouchState.value() }
                )
            }
        }
    }
}

@Composable
private fun LibraryBrandHeaderAndSearch(
    isDarkTheme: Boolean,
    trackCount: Int,
    scanStatus: String,
    query: String,
    onQueryChange: (String) -> Unit,
    onScan: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenSortMenu: () -> Unit
) {
    // Black Ice Blue top brand bar: SHYNTAX S emblem + stacked brand + circular Pindai & Settings
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp)
    ) {
        ShyntaxBrandMark(size = 36.dp)
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(
                text = buildAnnotatedString {
                    withStyle(SpanStyle(color = ShyntaxText)) { append("SHYNTAX") }
                    withStyle(SpanStyle(color = Ice)) { append(" AUDIO") }
                },
                fontSize = 17.sp,
                fontWeight = FontWeight.Black,
                letterSpacing = 1.4.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = "MUSIC LIBRARY",
                color = MutedText,
                fontSize = 9.5.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.8.sp,
                maxLines = 1,
                softWrap = false
            )
        }
        Spacer(Modifier.width(8.dp))
        Box(
            modifier = Modifier
                .clip(CircleShape)
                .background(shyntaxGlassCardBrush())
                .border(1.dp, shyntaxGlassBorderBrush(), CircleShape)
                .clickable(onClick = onScan)
                .padding(horizontal = 11.dp, vertical = 8.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Refresh, null, tint = Ice, modifier = Modifier.size(15.dp))
                Spacer(Modifier.width(4.dp))
                Text("Pindai", color = ShyntaxText, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
            }
        }
        Spacer(Modifier.width(6.dp))
        Box(
            modifier = Modifier
                .size(36.dp)
                .clip(CircleShape)
                .background(shyntaxGlassCardBrush())
                .border(1.dp, shyntaxGlassBorderBrush(), CircleShape)
                .clickable(onClick = onOpenSettings)
                .testTag(ShyntaxTestTags.SETTINGS_BUTTON),
            contentAlignment = Alignment.Center
        ) {
            Icon(Icons.Default.Settings, "Pengaturan", tint = Ice, modifier = Modifier.size(18.dp))
        }
    }
    // Hero title row: Pustaka Musik + count/status + version pill
    Row(
        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
        verticalAlignment = Alignment.Bottom
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "Pustaka Musik",
                color = ShyntaxText,
                fontSize = 22.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            val subtitleLine = when {
                trackCount > 0 -> "$trackCount lagu • Tersimpan di perangkat"
                scanStatus.isNotBlank() -> scanStatus
                else -> "Tersimpan di perangkat"
            }
            Text(
                text = subtitleLine,
                color = MutedText,
                fontSize = 11.5.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Spacer(Modifier.width(8.dp))
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(999.dp))
                .background(shyntaxGlassCardBrush())
                .border(1.dp, shyntaxGlassBorderBrush(), RoundedCornerShape(999.dp))
                .padding(horizontal = 8.dp, vertical = 3.dp)
        ) {
            Text(
                text = "v${BuildConfig.VERSION_NAME}",
                color = Ice,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                softWrap = false
            )
        }
    }
    OutlinedTextField(
        value = query, onValueChange = onQueryChange,
        modifier = Modifier.fillMaxWidth(), singleLine = true,
        placeholder = { Text("Cari lagu, album, atau artis…", color = MutedText, fontSize = 13.sp) },
        leadingIcon = { Icon(Icons.Default.Search, null, tint = Ice, modifier = Modifier.size(20.dp)) },
        trailingIcon = {
            if (query.isNotEmpty()) {
                IconButton(onClick = { onQueryChange("") }) { Icon(Icons.Default.Close, "Hapus", tint = MutedText) }
            } else {
                IconButton(onClick = onOpenSortMenu) { Icon(Icons.Default.Tune, "Urutkan", tint = Ice.copy(alpha = 0.85f), modifier = Modifier.size(19.dp)) }
            }
        },
        shape = RoundedCornerShape(16.dp),
        colors = OutlinedTextFieldDefaults.colors(
            focusedContainerColor = if (isDarkTheme) Color(0xFF0E1D31) else PanelRaised,
            unfocusedContainerColor = if (isDarkTheme) Color(0xFF091322) else Panel,
            focusedBorderColor = Ice,
            unfocusedBorderColor = if (isDarkTheme) Ice.copy(alpha = 0.24f) else ShyntaxBorder,
            focusedTextColor = ShyntaxText,
            unfocusedTextColor = ShyntaxText
        )
    )
    Spacer(Modifier.height(8.dp))
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun NowPlayingMainBody(
    modifier: Modifier,
    isDarkNowPlaying: Boolean,
    activeTrack: Track?,
    activeIndex: Int,
    tracksSize: Int,
    artwork: Bitmap?,
    maxArtworkSize: Dp,
    title: String,
    playing: Boolean,
    position: Long,
    duration: Long,
    displayedPositionMs: Long,
    sliderNow: Float,
    maxDuration: Float,
    shuffleEnabled: Boolean,
    repeatMode: Int,
    abRepeatStart: Long?,
    abRepeatEnd: Long?,
    sleepTimerEndMs: Long,
    dynamicBackground: Boolean,
    visualizerDisplayState: VisualizerDisplayState,
    diagnostics: AudioDiagnosticSnapshot,
    onSeekPreview: (Float) -> Unit,
    onSeekFinish: () -> Unit,
    onPrevious: () -> Unit,
    onPlayPause: () -> Unit,
    onNext: () -> Unit,
    onToggleShuffle: () -> Unit,
    onCycleRepeat: () -> Unit,
    onSetAbStart: () -> Unit,
    onSetAbEnd: () -> Unit,
    onClearAbRepeat: () -> Unit,
    onFavoriteActive: () -> Unit,
    onOpenLibrary: () -> Unit,
    onOpenTrackMetadata: (Track) -> Unit,
    onShowLyricsControls: () -> Unit,
    onOpenSoundEngine: (Int) -> Unit,
    onOpenEqualizer: () -> Unit,
    onShowVisualizerSettings: () -> Unit,
    onShowAudioOutputSettings: () -> Unit,
    onToggleDynamicBackground: () -> Unit,
    onShowSettings: () -> Unit,
    onCycleVisualizerDisplayMode: () -> Unit,
    onShowSleepTimer: () -> Unit,
    timeLabel: (Long) -> String
) {
    Column(modifier = modifier) {
        // Top brand header: down chevron (Library), centered SHYNTAX AUDIO emblem, right Menu
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(
                onClick = onOpenLibrary,
                modifier = Modifier.size(40.dp)
            ) {
                Icon(Icons.Default.KeyboardArrowDown, "Buka pustaka", tint = ShyntaxText, modifier = Modifier.size(26.dp))
            }
            Row(
                modifier = Modifier.weight(1f),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically
            ) {
                ShyntaxBrandMark(size = 26.dp)
                Spacer(Modifier.width(7.dp))
                Column {
                    Text(
                        text = "SHYNTAX",
                        color = ShyntaxText,
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.Black,
                        letterSpacing = 1.6.sp,
                        maxLines = 1
                    )
                    Text(
                        text = "A U D I O",
                        color = Ice,
                        fontSize = 8.5.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 2.6.sp,
                        maxLines = 1
                    )
                }
            }
            Box {
                var menuExpanded by remember { mutableStateOf(false) }
                IconButton(
                    onClick = { menuExpanded = true },
                    modifier = Modifier.size(40.dp)
                ) {
                    Icon(Icons.Default.MoreVert, "Menu", tint = ShyntaxText)
                }
                DropdownMenu(expanded = menuExpanded, onDismissRequest = { menuExpanded = false }) {
                    if (activeTrack != null) {
                        DropdownMenuItem(
                            text = { Text("Detail & Edit Metadata") },
                            onClick = { menuExpanded = false; onOpenTrackMetadata(activeTrack) }
                        )
                    }
                    DropdownMenuItem(text = { Text("Lirik") }, onClick = { menuExpanded = false; onShowLyricsControls() })
                    DropdownMenuItem(text = { Text("Mesin Suara") }, onClick = { menuExpanded = false; onOpenSoundEngine(0) })
                    DropdownMenuItem(text = { Text("Diagnostik Audio") }, onClick = { menuExpanded = false; onOpenSoundEngine(1) })
                    DropdownMenuItem(text = { Text("Equalizer & DSP") }, onClick = { menuExpanded = false; onOpenEqualizer() })
                    DropdownMenuItem(text = { Text("Pengaturan Visualizer & Preset") }, onClick = { menuExpanded = false; onShowVisualizerSettings() })
                    DropdownMenuItem(text = { Text("Pengaturan Output Audio") }, onClick = { menuExpanded = false; onShowAudioOutputSettings() })
                    DropdownMenuItem(
                        text = { Text(if (dynamicBackground) "Matikan Latar Dinamis" else "Nyalakan Latar Dinamis") },
                        onClick = { menuExpanded = false; onToggleDynamicBackground() }
                    )
                    DropdownMenuItem(text = { Text("Pengaturan") }, onClick = { menuExpanded = false; onShowSettings() })
                }
            }
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 18.dp, vertical = 2.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // Frosted "NOW PLAYING" pill badge (preserves exact test string)
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(shyntaxGlassCardBrush())
                    .border(1.dp, shyntaxGlassBorderBrush(), RoundedCornerShape(999.dp))
                    .padding(horizontal = 12.dp, vertical = 4.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    ShyntaxMiniEqBars(modifier = Modifier.size(width = 14.dp, height = 11.dp))
                    Text(
                        text = "NOW PLAYING",
                        color = Ice,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 1.4.sp
                    )
                }
            }

            Spacer(Modifier.height(6.dp))

            // Luminous framed square album art
            Box(
                modifier = Modifier
                    .widthIn(max = maxArtworkSize)
                    .fillMaxWidth()
                    .aspectRatio(1f)
                    .clip(RoundedCornerShape(22.dp))
                    .background(shyntaxGlassCardBrush(highlighted = isDarkNowPlaying))
                    .border(1.2.dp, shyntaxGlassBorderBrush(highlighted = true), RoundedCornerShape(22.dp))
            ) {
                if (artwork != null) {
                    Image(
                        artwork.asImageBitmap(), "Sampul album",
                        Modifier.fillMaxSize(), contentScale = ContentScale.Crop
                    )
                } else {
                    Box(
                        Modifier.fillMaxSize().background(
                            androidx.compose.ui.graphics.Brush.radialGradient(
                                listOf(
                                    if (isDarkNowPlaying) Color(0xFF174469) else ShyntaxSelectedFill,
                                    if (isDarkNowPlaying) Color(0xFF0A1B2E) else ShyntaxPanel,
                                    if (isDarkNowPlaying) Color(0xFF050D18) else ShyntaxPanelRaised
                                )
                            )
                        ),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(Icons.Default.MusicNote, null, tint = Ice, modifier = Modifier.size(76.dp))
                    }
                }
            }

            Spacer(Modifier.height(10.dp))

            // Title + artist on left, Favorite & Metadata actions on right
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .let { mod ->
                            if (activeTrack != null) mod.clickable { onOpenTrackMetadata(activeTrack) } else mod
                        }
                ) {
                    Text(
                        text = activeTrack?.title ?: "Belum ada lagu",
                        color = ShyntaxText,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = listOfNotNull(
                            activeTrack?.artist?.takeIf { it.isNotBlank() },
                            activeTrack?.album?.takeIf {
                                it.isNotBlank() && !it.equals("Album tidak diketahui", ignoreCase = true)
                            }
                        ).joinToString(" • ").ifBlank { "Pilih lagu dari pustaka" },
                        color = if (isDarkNowPlaying) Ice.copy(alpha = 0.80f) else MutedText,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                IconButton(
                    onClick = { if (activeIndex in 0 until tracksSize) onFavoriteActive() },
                    modifier = Modifier.size(40.dp)
                ) {
                    Icon(
                        if (activeTrack?.isFavorite == true) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                        contentDescription = if (activeTrack?.isFavorite == true) "Hapus dari favorit" else "Tambah ke favorit",
                        tint = if (activeTrack?.isFavorite == true) Ice else MutedText
                    )
                }
                IconButton(
                    onClick = { if (activeTrack != null) onOpenTrackMetadata(activeTrack) else onShowAudioOutputSettings() },
                    modifier = Modifier.size(40.dp)
                ) {
                    Icon(Icons.Default.Info, "Detail & Edit Metadata", tint = MutedText, modifier = Modifier.size(20.dp))
                }
            }

            Spacer(Modifier.height(6.dp))

            // Lossless / Audio Quality + Diagnostic Output Row (tapping opens Sound Engine Diagnostics)
            val sourceSummaryText = compactSourceSummary(diagnostics.source)
            val isLosslessSource = sourceSummaryText.contains("FLAC", ignoreCase = true) ||
                sourceSummaryText.contains("ALAC", ignoreCase = true) ||
                sourceSummaryText.contains("WAV", ignoreCase = true) ||
                sourceSummaryText.contains("AIFF", ignoreCase = true) ||
                sourceSummaryText.contains("PCM", ignoreCase = true) ||
                sourceSummaryText.contains("DSD", ignoreCase = true) ||
                sourceSummaryText.contains("DSF", ignoreCase = true) ||
                sourceSummaryText.contains("DFF", ignoreCase = true) ||
                sourceSummaryText.contains("WAVPACK", ignoreCase = true) ||
                sourceSummaryText.contains("APE", ignoreCase = true)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .clickable { onOpenSoundEngine(1) }
                    .padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(shyntaxGlassCardBrush(highlighted = isLosslessSource))
                        .border(1.dp, shyntaxGlassBorderBrush(highlighted = isLosslessSource), RoundedCornerShape(6.dp))
                        .padding(horizontal = 7.dp, vertical = 2.dp)
                ) {
                    Text(
                        text = if (isLosslessSource) "LOSSLESS" else "AUDIO",
                        color = Ice,
                        fontSize = 9.5.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 0.8.sp
                    )
                }
                Text(
                    text = "${diagnostics.output.route.playerBarLabel} • $sourceSummaryText",
                    color = MutedText,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
            }

            Spacer(Modifier.height(6.dp))

            // Luminous ice-blue waveform visualizer strip
            val barHeights = remember(title) {
                waveformBarHeights(FloatArray(64) { i -> ((title.hashCode() shr (i % 24)) and 15) / 15f }, 52)
            }
            val progressFraction = if (duration > 0L) {
                (displayedPositionMs.toFloat() / duration.toFloat()).coerceIn(0f, 1f)
            } else {
                0f
            }
            Canvas(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(44.dp)
            ) {
                val count = barHeights.size
                if (count > 0) {
                    val slot = size.width / count
                    val barWidth = (slot * 0.52f).coerceAtLeast(2.dp.toPx())
                    barHeights.forEachIndexed { index, heightFraction ->
                        val barHeight = (heightFraction * size.height * 0.92f).coerceAtLeast(4.dp.toPx())
                        val played = (index + 0.5f) / count <= progressFraction
                        val bx = index * slot + (slot - barWidth) / 2f
                        val by = (size.height - barHeight) / 2f
                        drawRoundRect(
                            color = if (played) Ice else ShyntaxText.copy(alpha = if (isDarkNowPlaying) 0.22f else 0.25f),
                            topLeft = androidx.compose.ui.geometry.Offset(bx, by),
                            size = androidx.compose.ui.geometry.Size(barWidth, barHeight),
                            cornerRadius = androidx.compose.ui.geometry.CornerRadius(barWidth / 2f, barWidth / 2f)
                        )
                    }
                    if (progressFraction > 0.01f) {
                        val px = size.width * progressFraction
                        val py = size.height / 2f
                        if (isDarkNowPlaying) {
                            drawCircle(Ice.copy(alpha = 0.30f), radius = 9.dp.toPx(), center = androidx.compose.ui.geometry.Offset(px, py))
                        }
                        drawCircle(Color.White, radius = 4.dp.toPx(), center = androidx.compose.ui.geometry.Offset(px, py))
                    }
                }
            }

            // Sleek glowing scrubber slider
            Slider(
                value = sliderNow,
                onValueChange = onSeekPreview,
                onValueChangeFinished = onSeekFinish,
                valueRange = 0f..maxDuration,
                thumb = {
                    Box(contentAlignment = Alignment.Center) {
                        if (isDarkNowPlaying) {
                            Box(Modifier.size(20.dp).background(Ice.copy(alpha = 0.28f), CircleShape))
                        }
                        Box(Modifier.size(12.dp).background(if (isDarkNowPlaying) Color(0xFFE6FAFF) else ShyntaxText, CircleShape).border(2.dp, Ice, CircleShape))
                    }
                },
                track = { sliderState ->
                    val frac = if (maxDuration > 0f) (sliderState.value / maxDuration).coerceIn(0f, 1f) else 0f
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(3.5.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .background(ShyntaxInactiveTrack)
                    ) {
                        Box(
                            Modifier
                                .fillMaxWidth(frac)
                                .fillMaxHeight()
                                .clip(RoundedCornerShape(999.dp))
                                .background(shyntaxIceGlowBrush())
                        )
                    }
                },
                modifier = Modifier.fillMaxWidth().height(22.dp)
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = timeLabel(displayedPositionMs),
                    color = ShyntaxText,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium
                )
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    val aActive = abRepeatStart != null
                    val bActive = abRepeatEnd != null
                    val canSetB = abRepeatStart != null && position > (abRepeatStart ?: Long.MAX_VALUE)
                    TextButton(
                        onClick = onSetAbStart,
                        modifier = Modifier.height(32.dp),
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                    ) {
                        Text(
                            if (abRepeatStart == null) "Set A" else "A ${timeLabel(abRepeatStart!!)}",
                            color = if (aActive) Ice else MutedText, fontSize = 10.5.sp, maxLines = 1
                        )
                    }
                    TextButton(
                        onClick = onSetAbEnd,
                        enabled = canSetB,
                        modifier = Modifier.height(32.dp),
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                    ) {
                        Text(
                            if (abRepeatEnd == null) "Set B" else "B ${timeLabel(abRepeatEnd!!)}",
                            color = if (bActive) Ice else MutedText, fontSize = 10.5.sp, maxLines = 1
                        )
                    }
                    if (aActive || bActive) {
                        TextButton(
                            onClick = onClearAbRepeat,
                            modifier = Modifier.height(32.dp),
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                        ) {
                            Text("Reset A–B", color = ShyntaxDanger, fontSize = 10.5.sp, maxLines = 1)
                        }
                    }
                }
                Text(
                    text = timeLabel(duration),
                    color = MutedText,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium
                )
            }

            Spacer(Modifier.height(4.dp))

            // Iconic Black Ice Blue transport row
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                TransportToggleIconButton(
                    icon = Icons.Default.Shuffle,
                    contentDescription = if (shuffleEnabled) "Acak aktif" else "Acak nonaktif",
                    active = shuffleEnabled,
                    onClick = onToggleShuffle
                )
                IconButton(onClick = onPrevious, modifier = Modifier.size(46.dp)) {
                    Icon(Icons.Default.SkipPrevious, "Sebelumnya", tint = ShyntaxText, modifier = Modifier.size(30.dp))
                }
                Box(
                    modifier = Modifier
                        .size(72.dp)
                        .clip(CircleShape)
                        .background(
                            if (isDarkNowPlaying) Ice.copy(alpha = 0.16f) else ShyntaxSelectedFill
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Box(
                        modifier = Modifier
                            .size(62.dp)
                            .clip(CircleShape)
                            .background(shyntaxIceCircleBrush())
                            .border(1.5.dp, Color.White.copy(alpha = if (isDarkNowPlaying) 0.45f else 0.25f), CircleShape)
                            .clickable(onClick = onPlayPause),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            if (playing) Icons.Default.Pause else Icons.Default.PlayArrow,
                            contentDescription = "Putar/Jeda",
                            tint = ShyntaxOnIce,
                            modifier = Modifier.size(34.dp)
                        )
                    }
                }
                IconButton(onClick = onNext, modifier = Modifier.size(46.dp)) {
                    Icon(Icons.Default.SkipNext, "Berikutnya", tint = ShyntaxText, modifier = Modifier.size(30.dp))
                }
                TransportToggleIconButton(
                    icon = if (repeatMode == Player.REPEAT_MODE_ONE) Icons.Default.RepeatOne else Icons.Default.Repeat,
                    contentDescription = when (repeatMode) {
                        Player.REPEAT_MODE_ONE -> "Ulang satu lagu"
                        Player.REPEAT_MODE_ALL -> "Ulang semua lagu"
                        else -> "Ulang nonaktif"
                    },
                    active = repeatMode != Player.REPEAT_MODE_OFF,
                    onClick = onCycleRepeat
                )
            }

            Spacer(Modifier.height(6.dp))

            // 4-icon quick utility strip
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceAround,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .clickable(onClick = onShowLyricsControls)
                        .padding(horizontal = 10.dp, vertical = 6.dp)
                ) {
                    Icon(Icons.Default.Lyrics, "Lirik", tint = MutedText, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.height(3.dp))
                    Text("Lirik", color = MutedText, fontSize = 10.5.sp)
                }
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .clickable(onClick = onCycleVisualizerDisplayMode)
                        .padding(horizontal = 10.dp, vertical = 6.dp)
                ) {
                    Icon(
                        Icons.Default.Waves,
                        "Visualizer",
                        tint = if (visualizerDisplayState.visualizerActive) Ice else MutedText,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(Modifier.height(3.dp))
                    Text(
                        "Visualizer",
                        color = if (visualizerDisplayState.visualizerActive) Ice else MutedText,
                        fontSize = 10.5.sp
                    )
                }
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .clickable(onClick = onShowSleepTimer)
                        .padding(horizontal = 10.dp, vertical = 6.dp)
                ) {
                    Icon(
                        Icons.Default.Timer,
                        if (sleepTimerEndMs > 0L) "Timer tidur aktif" else "Timer tidur",
                        tint = if (sleepTimerEndMs > 0L) Ice else MutedText,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(Modifier.height(3.dp))
                    Text(
                        "Timer",
                        color = if (sleepTimerEndMs > 0L) Ice else MutedText,
                        fontSize = 10.5.sp
                    )
                }
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .clickable(onClick = onShowAudioOutputSettings)
                        .padding(horizontal = 10.dp, vertical = 6.dp)
                ) {
                    Icon(Icons.Default.Headphones, "Perangkat", tint = MutedText, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.height(3.dp))
                    Text("Perangkat", color = MutedText, fontSize = 10.5.sp)
                }
            }

            Spacer(Modifier.height(6.dp))
        }
    }
}

@Composable
private fun TransportToggleIconButton(
    icon: ImageVector,
    contentDescription: String,
    active: Boolean,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        color = if (active) ShyntaxSelectedFill else Color.Transparent,
        shape = CircleShape,
        border = if (active) BorderStroke(1.dp, Ice.copy(alpha = 0.65f)) else null,
        modifier = Modifier.size(48.dp)
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                tint = if (active) Ice else MutedText,
                modifier = Modifier.size(22.dp)
            )
            if (active) {
                Spacer(Modifier.height(2.dp))
                Box(
                    modifier = Modifier
                        .size(4.dp)
                        .background(Ice, CircleShape)
                )
            }
        }
    }
}

private fun compactSourceSummary(source: AudioSourceLayer): String {
    val parts = mutableListOf<String>()
    val rawCodec = source.codecOrMime
    // Only a real MIME type counts. Placeholders like "Terbaca saat lagu
    // dimuat" must never be shortened into a fake codec name ("TERBACA").
    if (rawCodec.contains("/")) {
        val shortCodec = rawCodec
            .substringAfter("audio/", rawCodec)
            .substringBefore(" ")
            .uppercase()
        if (shortCodec.isNotBlank()) parts.add(shortCodec)
    }
    source.sampleRateHz?.takeIf { it > 0 }?.let { parts.add(AudioCapabilityFormatter.formatRateHz(it)) }
    source.sourceBitDepth?.takeIf { it > 0 }?.let { parts.add("${it}-bit") }
    return if (parts.isEmpty()) "Sumber belum terbaca" else parts.joinToString(" • ")
}

@Composable
private fun NowPlayingStatusCard(
    diagnostics: AudioDiagnosticSnapshot,
    onClick: () -> Unit
) {
    val dspStatus = diagnostics.process.dspStatus
    val engineBadgeText = when {
        dspStatus.fallbackActive -> "Fallback"
        dspStatus.effectiveMode == EffectiveDspMode.NATIVE -> "Native"
        dspStatus.effectiveMode == EffectiveDspMode.BYPASS -> "Bypass"
        else -> "Legacy"
    }
    val engineBadgeColor = when {
        dspStatus.fallbackActive -> ShyntaxWarning
        dspStatus.effectiveMode == EffectiveDspMode.NATIVE -> Ice
        dspStatus.effectiveMode == EffectiveDspMode.BYPASS -> MutedText
        else -> ShyntaxText
    }

    Surface(
        color = Panel.copy(alpha = 0.82f),
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, ShyntaxBorder),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clickable(onClick = onClick)
            .testTag(ShyntaxTestTags.NOW_PLAYING_STATUS_CARD)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                // Row 1: Source format + optional source HI-RES badge + effective engine pill
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = compactSourceSummary(diagnostics.source),
                        color = ShyntaxText,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    if (diagnostics.source.isSourceHiRes) {
                        Text(
                            text = "HI-RES",
                            color = Ice,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 0.8.sp,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier
                                .background(ShyntaxSelectedFill, RoundedCornerShape(5.dp))
                                .padding(horizontal = 5.dp, vertical = 2.dp)
                        )
                    }
                    Text(
                        text = engineBadgeText,
                        color = engineBadgeColor,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier
                            .background(PanelRaised, RoundedCornerShape(5.dp))
                            .border(1.dp, ShyntaxBorder, RoundedCornerShape(5.dp))
                            .padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }

                // Row 2: Output route with honest evidence marker
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Headphones,
                        contentDescription = null,
                        tint = Ice,
                        modifier = Modifier.size(15.dp)
                    )
                    Text(
                        text = diagnostics.output.route.playerBarLabel,
                        color = Ice,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                }
            }

            Icon(
                imageVector = Icons.Default.ChevronRight,
                contentDescription = "Buka diagnostik audio",
                tint = MutedText,
                modifier = Modifier.size(20.dp)
            )
        }
    }
}

@Composable
private fun NowPlayingActionButton(
    label: String,
    icon: ImageVector,
    active: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        color = if (active) ShyntaxSelectedFill else PanelRaised.copy(alpha = 0.82f),
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, if (active) Ice.copy(alpha = 0.6f) else ShyntaxBorder),
        modifier = modifier
            .heightIn(min = 54.dp)
            .clickable(onClick = onClick)
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = if (active) Ice else ShyntaxText,
                modifier = Modifier.size(20.dp)
            )
            Spacer(Modifier.height(4.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                if (active) {
                    Box(
                        modifier = Modifier
                            .size(5.dp)
                            .background(Ice, CircleShape)
                    )
                }
                Text(
                    text = label,
                    color = if (active) Ice else ShyntaxText,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}



@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ShyntaxSettingsDialog(
    versionName: String,
    onlineMetadataEnabled: Boolean,
    onOnlineMetadataEnabledChange: (Boolean) -> Unit,
    themeMode: ShyntaxThemeMode,
    onThemeModeChange: (ShyntaxThemeMode) -> Unit,
    featureSettings: ShyntaxFeatureSettings,
    onFeatureSettings: (ShyntaxFeatureSettings) -> Unit,
    bottomBar: @Composable () -> Unit,
    onDismiss: () -> Unit,
    onOpenLibrary: () -> Unit,
    onSleepTimer: () -> Unit,
    onOpenSoundEngine: () -> Unit,
    onOpenDiagnostics: () -> Unit,
    onOpenEqualizer: () -> Unit,
    onOpenDsp: () -> Unit,
    onOpenVisualizer: () -> Unit,
    onOpenAudioOutput: () -> Unit,
    onOpenLyrics: () -> Unit,
    onScan: () -> Unit,
    onChooseMusicFolder: () -> Unit,
    onImport: () -> Unit,
    onOpenBackup: () -> Unit,
    onOpenSmartPlaylists: () -> Unit = {},
    onOpenFolderBrowser: () -> Unit = {},
    lockScreenSettings: LockScreenControlSettings = LockScreenControlSettings(),
    onLockScreenSettingsChange: (LockScreenControlSettings) -> Unit = {},
    scrobbleSettings: ScrobbleSettings = ScrobbleSettings(),
    onScrobbleSettingsChange: (ScrobbleSettings) -> Unit = {},
    globalEqStatus: GlobalEqStatus = GlobalEqStatus(),
    onToggleGlobalEq: (Boolean) -> Unit = {},
    replayGainScanBusy: Boolean = false,
    replayGainScanStatus: String = "",
    replayGainScannedCount: Int = 0,
    onScanActiveTrackLufs: () -> Unit = {},
    onScanAllTracksLufs: () -> Unit = {},
    onCancelLufsScan: () -> Unit = {}
) {
    val context = LocalContext.current
    var expanded by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf("") }
    var showChangelog by remember { mutableStateOf(false) }
    var listenBrainzTokenDraft by remember(scrobbleSettings.listenBrainzToken) {
        mutableStateOf(scrobbleSettings.listenBrainzToken)
    }

    fun toggle(name: String) {
        expanded = if (expanded == name) null else name
    }

    val isDarkSettings = ShyntaxThemeState.palette.isDark
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = if (isDarkSettings) Color(0xFF06101E) else Panel
    ) {
        Column(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(horizontal = 16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(bottom = 8.dp)) {
                ShyntaxBrandMark(size = 34.dp)
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text("Pengaturan", color = ShyntaxText, fontSize = 21.sp, fontWeight = FontWeight.Bold)
                    Text("Sesuaikan pengalaman mendengarmu", color = MutedText, fontSize = 11.5.sp)
                }
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .background(shyntaxGlassCardBrush())
                        .border(1.dp, shyntaxGlassBorderBrush(), CircleShape)
                        .clickable(onClick = onDismiss),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Default.Close, "Tutup pengaturan", tint = MutedText, modifier = Modifier.size(18.dp))
                }
            }
            if (notice.isNotBlank()) {
                Text(notice, color = Ice, fontSize = 12.sp, modifier = Modifier.padding(vertical = 4.dp))
            }
            Column(
                Modifier.fillMaxWidth().heightIn(max = 520.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                SettingsMenuRow(
                    Icons.Default.Palette, "Tampilan dan Nuansa",
                    "Tema, antarmuka pemutar, bahasa notifikasi",
                    expanded == "tampilan"
                ) { toggle("tampilan") }
                if (expanded == "tampilan") {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(start = 52.dp)) {
                        listOf(
                            Triple(ShyntaxThemeMode.DARK, "Gelap", ShyntaxTestTags.THEME_OPTION_DARK),
                            Triple(ShyntaxThemeMode.LIGHT, "Terang", ShyntaxTestTags.THEME_OPTION_LIGHT),
                            Triple(ShyntaxThemeMode.AUTO, "Auto", ShyntaxTestTags.THEME_OPTION_AUTO)
                        ).forEach { (mode, label, tag) ->
                            FilterChip(
                                selected = themeMode == mode,
                                onClick = { onThemeModeChange(mode) },
                                modifier = Modifier.testTag(tag),
                                label = { Text(label, fontSize = 12.sp) }
                            )
                        }
                    }
                    Text(
                        "Bahasa notifikasi mengikuti bahasa sistem.",
                        color = MutedText, fontSize = 12.sp,
                        modifier = Modifier.padding(start = 52.dp, top = 4.dp, bottom = 8.dp)
                    )
                }

                SettingsMenuRow(
                    Icons.Default.VolumeUp, "Suara",
                    "Gapless, pudarsilang DSP, ReplayGain / EBU R128 LUFS",
                    expanded == "suara"
                ) { toggle("suara") }
                if (expanded == "suara") {
                    Column(
                        Modifier.padding(start = 52.dp, bottom = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    "Pemutaran Gapless (tanpa jeda)",
                                    color = ShyntaxText, fontSize = 13.sp
                                )
                                Text(
                                    "Menghilangkan celah antar lagu album live/konsep secara mulus.",
                                    color = MutedText, fontSize = 11.sp
                                )
                            }
                            Switch(
                                checked = featureSettings.gaplessPlayback,
                                onCheckedChange = { enabled ->
                                    onFeatureSettings(featureSettings.copy(gaplessPlayback = enabled))
                                }
                            )
                        }
                        Text(
                            if (featureSettings.crossfadeSeconds == 0) {
                                "Pudarsilang DSP (Equal-Power): Mati"
                            } else {
                                "Pudarsilang DSP (Equal-Power): ${featureSettings.crossfadeSeconds} detik"
                            },
                            color = ShyntaxText, fontSize = 13.sp
                        )
                        Slider(
                            value = featureSettings.crossfadeSeconds.toFloat(),
                            onValueChange = {
                                onFeatureSettings(featureSettings.copy(crossfadeSeconds = it.toInt()))
                            },
                            valueRange = 0f..12f, steps = 11
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "ReplayGain / EBU R128 LUFS (Track/Album)",
                                color = ShyntaxText, fontSize = 13.sp, modifier = Modifier.weight(1f)
                            )
                            Switch(
                                checked = featureSettings.replayGainEnabled,
                                onCheckedChange = { enabled ->
                                    onFeatureSettings(featureSettings.copy(replayGainEnabled = enabled))
                                    val rg = ReplayGainSettingsStore.load(context)
                                    ReplayGainSettingsStore.save(
                                        context,
                                        rg.copy(mode = if (enabled) (if (rg.mode == ReplayGainMode.OFF) ReplayGainMode.TRACK else rg.mode) else ReplayGainMode.OFF)
                                    )
                                }
                            )
                        }
                        Surface(
                            color = PanelRaised,
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, ShyntaxBorder),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                Modifier.padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    "Pemindai Loudness Offline (EBU R128 / -18 LUFS)",
                                    color = ShyntaxText, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    "Tersimpan: $replayGainScannedCount lagu. Dipakai otomatis bila lagu belum punya tag ReplayGain.",
                                    color = MutedText, fontSize = 11.sp
                                )
                                if (replayGainScanStatus.isNotBlank()) {
                                    Text(replayGainScanStatus, color = Ice, fontSize = 11.sp)
                                }
                                if (replayGainScanBusy) {
                                    OutlinedButton(
                                        onClick = onCancelLufsScan,
                                        border = BorderStroke(1.dp, ShyntaxDanger),
                                        colors = ButtonDefaults.outlinedButtonColors(contentColor = ShyntaxDanger),
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text("Hentikan Pemindaian LUFS", fontSize = 12.sp)
                                    }
                                } else {
                                    Row(
                                        Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        OutlinedButton(
                                            onClick = onScanActiveTrackLufs,
                                            border = BorderStroke(1.dp, Ice),
                                            colors = ButtonDefaults.outlinedButtonColors(contentColor = Ice),
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                            modifier = Modifier.weight(1f)
                                        ) {
                                            Text("Pindai Lagu Aktif", fontSize = 11.5.sp, maxLines = 1)
                                        }
                                        OutlinedButton(
                                            onClick = onScanAllTracksLufs,
                                            border = BorderStroke(1.dp, ShyntaxBorder),
                                            colors = ButtonDefaults.outlinedButtonColors(contentColor = ShyntaxText),
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                            modifier = Modifier.weight(1f)
                                        ) {
                                            Text("Pindai Semua", fontSize = 11.5.sp, maxLines = 1)
                                        }
                                    }
                                }
                            }
                        }
                        ShyntaxActionRow(Icons.Default.Tune, "Equalizer", "EQ grafis/parametrik Dual-Mono & M/S, AutoEQ", onOpenEqualizer)
                        ShyntaxActionRow(Icons.Default.GraphicEq, "Mesin Suara & DSP", "Convolver FIR, Tube/Tape, Dither, Resampler", onOpenSoundEngine)
                        ShyntaxActionRow(Icons.Default.Headphones, "Output Audio", "Bit-Perfect USB, AAudio Eksklusif, Anti-Pop", onOpenAudioOutput)
                    }
                }

                SettingsMenuRow(
                    Icons.Default.Waves, "Visualisasi",
                    "Transparansi kontrol pudar, durasi preset",
                    expanded == "visual"
                ) { toggle("visual") }
                if (expanded == "visual") {
                    Column(Modifier.padding(start = 52.dp, bottom = 8.dp)) {
                        Text(
                            "Transparansi kontrol ${(featureSettings.controlTransparency * 100).toInt()}%",
                            color = ShyntaxText, fontSize = 13.sp
                        )
                        Slider(
                            value = featureSettings.controlTransparency,
                            onValueChange = {
                                onFeatureSettings(featureSettings.copy(controlTransparency = it))
                            },
                            valueRange = 0f..0.9f
                        )
                        Text(
                            if (featureSettings.presetDurationSeconds == 0) {
                                "Durasi preset Milkdrop: tidak ganti otomatis"
                            } else {
                                "Durasi preset Milkdrop: ${featureSettings.presetDurationSeconds} detik"
                            },
                            color = ShyntaxText, fontSize = 13.sp
                        )
                        Slider(
                            value = featureSettings.presetDurationSeconds.toFloat(),
                            onValueChange = {
                                onFeatureSettings(
                                    featureSettings.copy(presetDurationSeconds = (it.toInt() / 5) * 5)
                                )
                            },
                            valueRange = 0f..120f, steps = 23
                        )
                        ShyntaxActionRow(Icons.Default.Waves, "Pengaturan Visualizer & Preset", "Mode, favorit, pencarian, kunci preset & beat", onOpenVisualizer)
                    }
                }

                SettingsMenuRow(
                    Icons.Default.Image, "Latar Belakang",
                    "Keburaman, detail, intensitas, saturasi",
                    expanded == "latar"
                ) { toggle("latar") }
                if (expanded == "latar") {
                    Column(Modifier.padding(start = 52.dp, bottom = 8.dp)) {
                        Text("Keburaman ${featureSettings.backgroundBlurDp} dp", color = ShyntaxText, fontSize = 13.sp)
                        Slider(
                            value = featureSettings.backgroundBlurDp.toFloat(),
                            onValueChange = {
                                onFeatureSettings(featureSettings.copy(backgroundBlurDp = it.toInt()))
                            },
                            valueRange = 0f..80f
                        )
                        Text(
                            "Intensitas ${(featureSettings.backgroundIntensity * 100).toInt()}%",
                            color = ShyntaxText, fontSize = 13.sp
                        )
                        Slider(
                            value = featureSettings.backgroundIntensity,
                            onValueChange = {
                                onFeatureSettings(featureSettings.copy(backgroundIntensity = it))
                            },
                            valueRange = 0f..1f
                        )
                        Text(
                            "Saturasi ${(featureSettings.backgroundSaturation * 100).toInt()}%",
                            color = ShyntaxText, fontSize = 13.sp
                        )
                        Slider(
                            value = featureSettings.backgroundSaturation,
                            onValueChange = {
                                onFeatureSettings(featureSettings.copy(backgroundSaturation = it))
                            },
                            valueRange = 0f..2f
                        )
                    }
                }

                SettingsMenuRow(
                    Icons.Default.Album, "Sampul Album",
                    "Pengunduhan, kualitas, pembersihan cache",
                    expanded == "sampul"
                ) { toggle("sampul") }
                if (expanded == "sampul") {
                    Column(Modifier.padding(start = 52.dp, bottom = 8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "Unduh sampul & metadata (MusicBrainz)",
                                color = ShyntaxText, fontSize = 13.sp, modifier = Modifier.weight(1f)
                            )
                            Switch(
                                checked = onlineMetadataEnabled,
                                onCheckedChange = onOnlineMetadataEnabledChange
                            )
                        }
                        Text(
                            "Hanya judul bersih + durasi yang dikirim; berkas lagu tidak pernah ditulis.",
                            color = MutedText, fontSize = 12.sp
                        )
                        TextButton(onClick = {
                            val deleted = runCatching {
                                context.cacheDir.deleteRecursively()
                            }.getOrDefault(false)
                            notice = if (deleted) {
                                "Cache dibersihkan."
                            } else {
                                "Cache tidak bisa dibersihkan sepenuhnya."
                            }
                        }) { Text("Bersihkan cache", color = Ice) }
                    }
                }

                SettingsMenuRow(
                    Icons.Default.Folder, "Pustaka",
                    "Pindai ulang, CUE sheet, folder bertingkat, smart playlist",
                    expanded == "pustaka"
                ) { toggle("pustaka") }
                if (expanded == "pustaka") {
                    Column(Modifier.padding(start = 52.dp, bottom = 8.dp)) {
                        ShyntaxActionRow(Icons.Default.Refresh, "Pindai Ulang", "Pindai ulang folder musik (termasuk DSD/WV/APE/CUE)", onScan)
                        ShyntaxActionRow(Icons.Default.FolderOpen, "Folder Musik", "Pilih folder yang boleh dipindai", onChooseMusicFolder)
                        ShyntaxActionRow(Icons.Default.Folder, "Browser & Filter Folder", "Jelajah hierarki folder & kecualikan WhatsApp/Rekaman", onOpenFolderBrowser)
                        ShyntaxActionRow(Icons.Default.Star, "Smart Playlist & Statistik", "Hi-Res/Lossless, Sering Diputar, Rating & Jam Dengar", onOpenSmartPlaylists)
                        ShyntaxActionRow(Icons.Default.QueueMusic, "Daftar Pustaka & Antrean", "Semua lagu, album, artis, folder, daftar putar", onOpenLibrary)
                        ShyntaxActionRow(Icons.Default.Add, "Tambah Lagu", "Impor berkas audio manual", onImport)
                    }
                }

                SettingsMenuRow(
                    Icons.Default.Headphones, "Headset/Bluetooth",
                    "Jeda/lanjutkan saat terkoneksi/dicabut, tombol headset",
                    expanded == "headset"
                ) { toggle("headset") }
                if (expanded == "headset") {
                    Column(Modifier.padding(start = 52.dp, bottom = 8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "Jeda saat headset dicabut",
                                color = ShyntaxText, fontSize = 13.sp, modifier = Modifier.weight(1f)
                            )
                            Switch(
                                checked = featureSettings.headsetPause,
                                onCheckedChange = {
                                    onFeatureSettings(featureSettings.copy(headsetPause = it))
                                }
                            )
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "Lanjutkan saat headset tersambung",
                                color = ShyntaxText, fontSize = 13.sp, modifier = Modifier.weight(1f)
                            )
                            Switch(
                                checked = featureSettings.headsetResume,
                                onCheckedChange = {
                                    onFeatureSettings(featureSettings.copy(headsetResume = it))
                                }
                            )
                        }
                        Text(
                            "Tombol headset mengikuti kontrol media Android (MediaLibrarySession / AVRCP).",
                            color = MutedText, fontSize = 12.sp
                        )
                    }
                }

                SettingsMenuRow(
                    Icons.Default.Lock, "Kunci Layar & Tombol Volume",
                    "Buka di atas layar kunci, tahan Vol +/- ganti lagu, layar menyala",
                    expanded == "kunci"
                ) { toggle("kunci") }
                if (expanded == "kunci") {
                    Column(
                        Modifier.padding(start = 52.dp, bottom = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "Tampilkan sampul & kontrol di layar kunci",
                                color = ShyntaxText, fontSize = 13.sp, modifier = Modifier.weight(1f)
                            )
                            Switch(
                                checked = lockScreenSettings.showArtworkOnLockScreen,
                                onCheckedChange = {
                                    onLockScreenSettingsChange(lockScreenSettings.copy(showArtworkOnLockScreen = it))
                                }
                            )
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "Buka pemutar di atas layar kunci",
                                color = ShyntaxText, fontSize = 13.sp, modifier = Modifier.weight(1f)
                            )
                            Switch(
                                checked = lockScreenSettings.showOverLockScreen,
                                onCheckedChange = {
                                    onLockScreenSettingsChange(lockScreenSettings.copy(showOverLockScreen = it))
                                }
                            )
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "Tahan tombol Volume +/- untuk Berikutnya/Sebelumnya",
                                color = ShyntaxText, fontSize = 13.sp, modifier = Modifier.weight(1f)
                            )
                            Switch(
                                checked = lockScreenSettings.volumeLongPressSkip,
                                onCheckedChange = {
                                    onLockScreenSettingsChange(lockScreenSettings.copy(volumeLongPressSkip = it))
                                }
                            )
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "Jaga layar tetap menyala di layar Putar",
                                color = ShyntaxText, fontSize = 13.sp, modifier = Modifier.weight(1f)
                            )
                            Switch(
                                checked = lockScreenSettings.keepScreenOnNowPlaying,
                                onCheckedChange = {
                                    onLockScreenSettingsChange(lockScreenSettings.copy(keepScreenOnNowPlaying = it))
                                }
                            )
                        }
                        Text(
                            "Tekan pendek tombol volume tetap mengatur volume normal; tahan ≥ 0,4 detik saat di Shyntax untuk ganti lagu.",
                            color = MutedText, fontSize = 11.5.sp
                        )
                    }
                }

                SettingsMenuRow(
                    Icons.Default.MoreHoriz, "Lain-lain",
                    "Android Auto, Scrobbling, timer tidur pro, lirik, diagnostik",
                    expanded == "lain"
                ) { toggle("lain") }
                if (expanded == "lain") {
                    val scrobbleStatus = ScrobbleManager.status
                    Column(
                        Modifier.padding(start = 52.dp, bottom = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            "Android Auto & Wear OS: Aktif (MediaLibraryService mengekspos Lagu, Favorit, Hi-Res, Album, Artis, Playlist & Pencarian).",
                            color = Ice, fontSize = 11.5.sp, modifier = Modifier.padding(vertical = 2.dp)
                        )
                        Surface(
                            color = PanelRaised,
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, ShyntaxBorder),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                Modifier.padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    "Scrobbling (Last.fm / Pano / ListenBrainz)",
                                    color = ShyntaxText, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold
                                )
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        "Broadcast Pano Scrobbler / Last.fm",
                                        color = ShyntaxText, fontSize = 12.5.sp, modifier = Modifier.weight(1f)
                                    )
                                    Switch(
                                        checked = scrobbleSettings.broadcastEnabled,
                                        onCheckedChange = {
                                            onScrobbleSettingsChange(scrobbleSettings.copy(broadcastEnabled = it))
                                        }
                                    )
                                }
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        "ListenBrainz API v1 (antrean offline)",
                                        color = ShyntaxText, fontSize = 12.5.sp, modifier = Modifier.weight(1f)
                                    )
                                    Switch(
                                        checked = scrobbleSettings.listenBrainzEnabled,
                                        onCheckedChange = {
                                            onScrobbleSettingsChange(scrobbleSettings.copy(listenBrainzEnabled = it))
                                        }
                                    )
                                }
                                if (scrobbleSettings.listenBrainzEnabled) {
                                    OutlinedTextField(
                                        value = listenBrainzTokenDraft,
                                        onValueChange = { listenBrainzTokenDraft = it },
                                        singleLine = true,
                                        label = { Text("Token Pengguna ListenBrainz", fontSize = 11.sp) },
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                    TextButton(
                                        onClick = {
                                            onScrobbleSettingsChange(
                                                scrobbleSettings.copy(listenBrainzToken = listenBrainzTokenDraft.trim())
                                            )
                                            notice = "Token ListenBrainz disimpan."
                                        }
                                    ) {
                                        Text("Simpan Token ListenBrainz", color = Ice, fontSize = 12.sp)
                                    }
                                }
                                if (scrobbleStatus.lastScrobbledSummary.isNotBlank() ||
                                    scrobbleStatus.pendingQueueCount > 0 ||
                                    !scrobbleStatus.lastError.isNullOrBlank()
                                ) {
                                    val summary = buildString {
                                        if (scrobbleStatus.lastScrobbledSummary.isNotBlank()) {
                                            append("Terakhir: ${scrobbleStatus.lastScrobbledSummary}")
                                        }
                                        if (scrobbleStatus.pendingQueueCount > 0) {
                                            if (isNotEmpty()) append(" • ")
                                            append("Antrean offline: ${scrobbleStatus.pendingQueueCount}")
                                        }
                                        if (!scrobbleStatus.lastError.isNullOrBlank()) {
                                            if (isNotEmpty()) append(" • ")
                                            append(scrobbleStatus.lastError)
                                        }
                                    }
                                    Text(summary, color = Ice, fontSize = 11.sp)
                                }
                            }
                        }
                        ShyntaxActionRow(Icons.Default.Timer, "Timer Tidur Pro", "Preset cepat, akhir lagu & fade-out halus", onSleepTimer)
                        ShyntaxActionRow(Icons.Default.Lyrics, "Lirik", "Lirik layar penuh, tap-to-seek & offset ±0.1s", onOpenLyrics)
                        ShyntaxActionRow(Icons.Default.Info, "Diagnostik Audio", "Sumber, proses DSP, rute output", onOpenDiagnostics)
                    }
                }

                SettingsMenuRow(
                    Icons.Default.ShowChart, "Tentang",
                    "Versi/log perubahan, info terjemahan",
                    expanded == "tentang"
                ) { toggle("tentang") }
                if (expanded == "tentang") {
                    Column(Modifier.padding(start = 52.dp, bottom = 8.dp)) {
                        Text("Shyntax Audio v$versionName", color = ShyntaxText, fontSize = 13.sp)
                        TextButton(onClick = { showChangelog = !showChangelog }) {
                            Text("Log perubahan", color = Ice)
                        }
                        if (showChangelog) {
                            Text(
                                "beta.12: Convolver FIR (4 preset + WAV IR), Dual-Mono & Mid/Side PEQ 10-band, " +
                                    "Tube/Tape Warmth 2× OS, Psychoacoustic F-Weighted Dither, DSD64/128 (.dsf/.dff), " +
                                    "WavPack (.wv), APE (.ape), CUE Sheet splitter, Pemindai EBU R128 LUFS offline, " +
                                    "Gapless & Crossfade DSP Equal-Power, Global EQ Spotify/YouTube Music, Scrobbling " +
                                    "Last.fm/ListenBrainz, Kontrol Layar Kunci & Volume Long-Press, Auto-Profil Per-Model " +
                                    "USB DAC/Bluetooth, serta Favorit/Cari/Kunci/Swipe/Beat Sensitivity Milkdrop.\n" +
                                    "beta.11: PEQ Pro 10-band, Kompresor Multiband, Crossfeed BS2B, 2× Oversampling, AAudio Eksklusif, Float64.\n" +
                                    "beta.5: tampilan pemutar baru, satu tombol visualizer 3 mode, Milkdrop projectM.",
                                color = MutedText, fontSize = 12.sp
                            )
                        }
                    }
                }

                Text(
                    "Lainnya", color = MutedText, fontSize = 12.sp,
                    modifier = Modifier.padding(top = 14.dp, bottom = 4.dp)
                )
                SettingsMenuRow(
                    Icons.Default.GraphicEq, "Equalizer untuk Spotify dan YouTube Music",
                    "Equalizer global sesi-0 untuk pemutar streaming lain",
                    expanded == "eqstreaming"
                ) { toggle("eqstreaming") }
                if (expanded == "eqstreaming") {
                    Column(
                        Modifier.padding(start = 52.dp, bottom = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    "Aktifkan Global EQ (Spotify, YouTube Music, dll.)",
                                    color = ShyntaxText, fontSize = 13.sp
                                )
                                Text(
                                    "Status: ${globalEqStatus.activeBackend}",
                                    color = if (globalEqStatus.enabled) Ice else MutedText,
                                    fontSize = 11.5.sp
                                )
                            }
                            Switch(
                                checked = globalEqStatus.enabled,
                                onCheckedChange = onToggleGlobalEq
                            )
                        }
                        if (!globalEqStatus.errorDetail.isNullOrBlank()) {
                            Text(
                                globalEqStatus.errorDetail,
                                color = ShyntaxWarning,
                                fontSize = 11.5.sp
                            )
                        }
                        Text(
                            "Menyinkronkan kurva EQ 10-band, Preamp, dan Bass Boost Shyntax ke output global Android (sesi 0) dan otomatis dijeda saat Shyntax memutar agar DSP tidak ganda.",
                            color = MutedText, fontSize = 11.5.sp
                        )
                    }
                }
                SettingsMenuRow(
                    Icons.Default.Help, "Dapatkan Dukungan",
                    "Bantuan memakai Shyntax Audio",
                    expanded == "dukungan"
                ) { toggle("dukungan") }
                if (expanded == "dukungan") {
                    Text(
                        "Laporkan masalah lewat menu Kirim Kesalahan di bawah, atau buka issue " +
                            "di repositori Shyntax Audio. Sertakan versi aplikasi dan langkah " +
                            "yang memicu masalahnya.",
                        color = MutedText, fontSize = 12.sp,
                        modifier = Modifier.padding(start = 52.dp, bottom = 8.dp)
                    )
                }
                SettingsMenuRow(
                    Icons.Default.Upload, "Ekspor Pengaturan/Data",
                    "Simpan pengaturan, data, dan preset pengguna ke ZIP",
                    expanded == "ekspor"
                ) { toggle("ekspor") }
                if (expanded == "ekspor") {
                    Column(Modifier.padding(start = 52.dp, bottom = 8.dp)) {
                        TextButton(onClick = onOpenBackup) {
                            Text("Ekspor ke berkas ZIP…", color = Ice)
                        }
                    }
                }
                SettingsMenuRow(
                    Icons.Default.Download, "Impor Pengaturan/Data",
                    "Pulihkan pengaturan, data, dan preset pengguna dari ZIP",
                    expanded == "impor"
                ) { toggle("impor") }
                if (expanded == "impor") {
                    Column(Modifier.padding(start = 52.dp, bottom = 8.dp)) {
                        TextButton(onClick = onOpenBackup) {
                            Text("Impor dari berkas ZIP…", color = Ice)
                        }
                    }
                }
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Default.Flag, null, tint = MutedText, modifier = Modifier.size(26.dp))
                    Spacer(Modifier.width(16.dp))
                    Column(Modifier.weight(1f)) {
                        Text("Kirim Kesalahan ke Pengembang", color = ShyntaxText, fontSize = 16.sp)
                        Text(
                            "Sarankan untuk mengirim log kerusakan melalui email",
                            color = MutedText, fontSize = 12.sp
                        )
                    }
                    Switch(
                        checked = featureSettings.crashEmailEnabled,
                        onCheckedChange = {
                            onFeatureSettings(featureSettings.copy(crashEmailEnabled = it))
                        }
                    )
                }
                if (featureSettings.crashEmailEnabled) {
                    TextButton(
                        onClick = {
                            val body = "Shyntax Audio v$versionName\n" +
                                "Perangkat: ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}\n" +
                                "Android: ${android.os.Build.VERSION.RELEASE} (API ${android.os.Build.VERSION.SDK_INT})\n\n" +
                                "Ceritakan masalahnya di sini:\n"
                            val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                                type = "message/rfc822"
                                putExtra(android.content.Intent.EXTRA_SUBJECT, "Laporan kesalahan Shyntax Audio v$versionName")
                                putExtra(android.content.Intent.EXTRA_TEXT, body)
                            }
                            runCatching {
                                context.startActivity(
                                    android.content.Intent.createChooser(intent, "Kirim laporan kesalahan")
                                )
                            }.onFailure { notice = "Tidak ada aplikasi email yang bisa dibuka." }
                        },
                        modifier = Modifier.padding(start = 42.dp, bottom = 8.dp)
                    ) { Text("Kirim log kerusakan lewat email…", color = Ice) }
                }
                Spacer(Modifier.height(6.dp))
                Column(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        "SHYNTAX AUDIO  •  v$versionName",
                        color = MutedText,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = 1.sp
                    )
                    Text(
                        "Black Ice Blue",
                        color = Ice.copy(alpha = 0.72f),
                        fontSize = 10.sp
                    )
                }
            }
            }
            bottomBar()
        }
    }
}

@Composable
private fun SettingsMenuRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    expanded: Boolean,
    soon: Boolean = false,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(shyntaxGlassCardBrush(highlighted = expanded))
            .border(1.dp, shyntaxGlassBorderBrush(highlighted = expanded), RoundedCornerShape(16.dp))
            .clickable { onClick() }
            .padding(horizontal = 12.dp, vertical = 11.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Ice.copy(alpha = if (ShyntaxThemeState.palette.isDark) 0.14f else 0.12f))
                    .border(1.dp, Ice.copy(alpha = 0.28f), RoundedCornerShape(12.dp)),
                contentAlignment = Alignment.Center
            ) {
                Icon(icon, null, tint = Ice, modifier = Modifier.size(21.dp))
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(title, color = ShyntaxText, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    if (soon) {
                        Spacer(Modifier.width(8.dp))
                        Text(
                            "Segera hadir", color = Ice, fontSize = 10.sp, fontWeight = FontWeight.Bold,
                            modifier = Modifier
                                .background(ShyntaxSelectedFill, RoundedCornerShape(999.dp))
                                .padding(horizontal = 7.dp, vertical = 2.dp)
                        )
                    }
                }
                Text(subtitle, color = MutedText, fontSize = 11.5.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            Spacer(Modifier.width(6.dp))
            Icon(
                if (expanded) Icons.Default.ExpandLess else Icons.Default.ChevronRight,
                contentDescription = if (expanded) "Tutup $title" else "Buka $title",
                tint = if (expanded) Ice else MutedText,
                modifier = Modifier.size(20.dp)
            )
        }
    }
}

@Composable
private fun SettingsSection(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
        ShyntaxSectionHeader(title)
        content()
    }
}

@Composable
private fun TrackArtwork(uri: Uri, modifier: Modifier = Modifier, releaseMbid: String = "") {
    val context = LocalContext.current
    val bitmap by produceState<Bitmap?>(initialValue = null, key1 = uri, key2 = releaseMbid) {
        value = withContext(Dispatchers.IO) {
            val key = uri.toString()
            artworkBitmapCache.get(key)?.let { return@withContext it }
            ManualCoverStore.readCoverBytes(context, key)?.let { bytes ->
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.let { decoded ->
                    artworkBitmapCache.put(key, decoded)
                    return@withContext decoded
                }
            }
            val fromRetriever = runCatching {
                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(context, uri)
                    retriever.embeddedPicture?.let { bytes ->
                        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) null else {
                            val sampleSize = maxOf(1, maxOf(bounds.outWidth / 512, bounds.outHeight / 512))
                            val options = BitmapFactory.Options().apply { inSampleSize = sampleSize }
                            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                        }
                    }
                } finally {
                    runCatching { retriever.release() }
                }
            }.getOrNull()
            val resolved = fromRetriever
                ?: runCatching {
                    val lower = uri.lastPathSegment.orEmpty().lowercase()
                    if (lower.endsWith(".wav") || lower.endsWith(".wave") || lower.endsWith(".riff")) {
                        RiffMetadataReader.readArtwork(context.contentResolver, uri)?.let { bytes ->
                            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) null else {
                                val sampleSize = maxOf(1, maxOf(bounds.outWidth / 512, bounds.outHeight / 512))
                                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sampleSize })
                            }
                        }
                    } else {
                        null
                    }
                }.getOrNull()
                ?: if (MusicBrainzMatcher.isValidMbid(releaseMbid)) {
                    OnlineArtworkCache.readBytes(context, releaseMbid)?.let { bytes ->
                        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) null else {
                            val sampleSize = maxOf(1, maxOf(bounds.outWidth / 512, bounds.outHeight / 512))
                            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sampleSize })
                        }
                    }
                } else {
                    null
                }
            resolved?.also { artworkBitmapCache.put(key, it) }
        }
    }
    Surface(modifier = modifier, color = PanelRaised, shape = RoundedCornerShape(9.dp)) {
        if (bitmap != null) {
            Image(bitmap!!.asImageBitmap(), contentDescription = "Sampul album", modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        } else {
            Box(Modifier.fillMaxSize().background(
                androidx.compose.ui.graphics.Brush.linearGradient(listOf(Color(0xFF14425C), Color(0xFF0A0D11)))
            ), contentAlignment = Alignment.Center) {
                Icon(Icons.Default.MusicNote, null, tint = ArtworkIce, modifier = Modifier.size(25.dp))
            }
        }
    }
}

/** Tinggi bar waveform 0..1 dari FFT; kosong/rata bila belum ada data. */
internal fun waveformBarHeights(fft: FloatArray, count: Int): List<Float> {
    if (count <= 0) return emptyList()
    if (fft.isEmpty()) return List(count) { 0.12f }
    return List(count) { index ->
        val start = index * fft.size / count
        val end = ((index + 1) * fft.size / count).coerceAtLeast(start + 1)
        var peak = 0f
        for (i in start until end.coerceAtMost(fft.size)) {
            peak = maxOf(peak, fft[i])
        }
        (0.10f + peak.coerceIn(0f, 1f) * 0.90f).coerceIn(0.10f, 1f)
    }
}

/** Cari per kategori chip referensi: Semua/Album/Artis/Artis Album/Folder. */
internal fun trackMatchesSearchCategory(
    title: String, artist: String, album: String,
    albumArtist: String, folderName: String,
    category: String, query: String
): Boolean {
    val q = query.trim().lowercase()
    if (q.isBlank()) return true
    val fields = when (category) {
        "Album" -> listOf(album)
        "Artis" -> listOf(artist)
        "Artis Album" -> listOf(albumArtist)
        "Folder" -> listOf(folderName)
        else -> listOf(title, artist, album, albumArtist, folderName)
    }
    return fields.any { it.lowercase().contains(q) }
}

/** Kecocokan cari lagu: judul/artis/album, tidak peka huruf besar. */
internal fun trackMatchesQuery(title: String, artist: String, album: String, query: String): Boolean {
    val q = query.trim().lowercase()
    return q.isBlank() ||
        title.lowercase().contains(q) ||
        artist.lowercase().contains(q) ||
        album.lowercase().contains(q)
}

/**
 * Bilah bawah gabungan referensi King: mini player (sampul kecil, judul,
 * artis, play/pause, garis progres tipis yang bisa digeser) menempel di
 * atas navigasi 4 ikon (pustaka, equalizer, cari, pengaturan lainnya).
 * Tampil di semua layar selain Putar utama; di Putar hanya navigasinya.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MainBottomBar(
    selected: String,
    showMiniPlayer: Boolean,
    artwork: Bitmap?,
    title: String,
    artist: String,
    playing: Boolean,
    position: Long,
    duration: Long,
    onMiniClick: () -> Unit,
    onPlayPause: () -> Unit,
    onSeek: (Long) -> Unit,
    onLibrary: () -> Unit,
    onEqualizer: () -> Unit,
    onSearch: () -> Unit,
    onMoreSettings: () -> Unit
) {
    val isDarkBar = ShyntaxThemeState.palette.isDark
    var miniSeeking by remember { mutableStateOf(false) }
    var miniSeekPosition by remember { mutableFloatStateOf(0f) }
    val dockShape = RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(dockShape)
            .background(
                if (isDarkBar) {
                    androidx.compose.ui.graphics.Brush.verticalGradient(
                        listOf(Color(0xFF0C1A2D), Color(0xFF060E1B), Color(0xFF030812))
                    )
                } else {
                    androidx.compose.ui.graphics.Brush.verticalGradient(listOf(ShyntaxBottomBar, ShyntaxBottomBar))
                }
            )
            .border(1.dp, shyntaxGlassBorderBrush(highlighted = showMiniPlayer), dockShape)
    ) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 8.dp)) {
            if (showMiniPlayer) {
                val miniMax = duration.coerceAtLeast(1L).toFloat()
                val miniValue = if (duration > 0L) {
                    (if (miniSeeking) miniSeekPosition else position.toFloat())
                        .coerceIn(0f, miniMax)
                } else {
                    0f
                }
                // Sleek top glowing progress bar (like mockups #1 & #5)
                Slider(
                    value = miniValue,
                    onValueChange = { miniSeeking = true; miniSeekPosition = it },
                    onValueChangeFinished = {
                        onSeek(miniSeekPosition.toLong().coerceIn(0L, duration.coerceAtLeast(0L)))
                        miniSeeking = false
                    },
                    valueRange = 0f..miniMax,
                    thumb = {
                        Box(contentAlignment = Alignment.Center) {
                            if (isDarkBar) {
                                Box(Modifier.size(16.dp).background(Ice.copy(alpha = 0.28f), CircleShape))
                            }
                            Box(Modifier.size(10.dp).background(if (isDarkBar) Color(0xFFE6FAFF) else Ice, CircleShape).border(1.5.dp, Ice, CircleShape))
                        }
                    },
                    track = { sliderState ->
                        val fraction = if (miniMax > 0f) (sliderState.value / miniMax).coerceIn(0f, 1f) else 0f
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .height(3.dp)
                                .clip(RoundedCornerShape(999.dp))
                                .background(ShyntaxInactiveTrack)
                        ) {
                            Box(
                                Modifier
                                    .fillMaxWidth(fraction)
                                    .fillMaxHeight()
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(shyntaxIceGlowBrush())
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth().height(16.dp)
                )
                Spacer(Modifier.height(4.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth().testTag(ShyntaxTestTags.BOTTOM_NAV_PLAYER).clickable { onMiniClick() }
                ) {
                    if (artwork != null) {
                        Image(
                            artwork.asImageBitmap(), "Sampul lagu",
                            Modifier
                                .size(44.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .border(1.dp, shyntaxGlassBorderBrush(highlighted = true), RoundedCornerShape(10.dp)),
                            contentScale = ContentScale.Crop
                        )
                    } else {
                        Box(
                            Modifier
                                .size(44.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(shyntaxGlassCardBrush())
                                .border(1.dp, shyntaxGlassBorderBrush(), RoundedCornerShape(10.dp)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(Icons.Default.MusicNote, null, tint = Ice, modifier = Modifier.size(21.dp))
                        }
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            title.ifBlank { "Belum ada lagu" },
                            color = ShyntaxText, fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold, maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            artist.ifBlank { "Shyntax Audio" },
                            color = MutedText, fontSize = 11.5.sp, maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    // Glowing Ice Blue circular Play/Pause button matching mockups #1-#5
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .clip(CircleShape)
                            .background(shyntaxIceCircleBrush())
                            .border(1.dp, Color.White.copy(alpha = if (isDarkBar) 0.4f else 0.2f), CircleShape)
                            .clickable(onClick = onPlayPause),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            if (playing) Icons.Default.Pause else Icons.Default.PlayArrow,
                            "Putar/Jeda", tint = ShyntaxOnIce, modifier = Modifier.size(22.dp)
                        )
                    }
                }
                HorizontalDivider(
                    color = Ice.copy(alpha = if (isDarkBar) 0.14f else 0.18f),
                    thickness = 0.6.dp,
                    modifier = Modifier.padding(top = 8.dp, bottom = 4.dp)
                )
            }
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceAround,
                verticalAlignment = Alignment.CenterVertically
            ) {
                MainNavItem(Icons.Default.LibraryMusic, "Pustaka", selected == "Pustaka", onLibrary, ShyntaxTestTags.BOTTOM_NAV_LIBRARY)
                MainNavItem(Icons.Default.Tune, "Equalizer", selected == "Equalizer", onEqualizer, ShyntaxTestTags.BOTTOM_NAV_AUDIO)
                MainNavItem(Icons.Default.Search, "Cari", selected == "Cari", onSearch, "bottom_nav_search")
                MainNavItem(Icons.Default.MoreHoriz, "Lainnya", selected == "Lainnya", onMoreSettings, "bottom_nav_more")
            }
        }
    }
}

@Composable
private fun MainNavItem(
    icon: ImageVector,
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    testTag: String = ""
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .testTag(testTag)
            .clickable { onClick() }
            .padding(horizontal = 10.dp, vertical = 4.dp)
    ) {
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(999.dp))
                .background(
                    if (selected) shyntaxGlassCardBrush(highlighted = true)
                    else androidx.compose.ui.graphics.Brush.linearGradient(listOf(Color.Transparent, Color.Transparent))
                )
                .then(
                    if (selected) Modifier.border(1.dp, shyntaxGlassBorderBrush(highlighted = true), RoundedCornerShape(999.dp))
                    else Modifier
                )
                .padding(horizontal = 15.dp, vertical = 4.dp),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                icon,
                contentDescription = label,
                tint = if (selected) Ice else MutedText,
                modifier = Modifier.size(21.dp)
            )
        }
        Spacer(Modifier.height(3.dp))
        Text(
            label,
            color = if (selected) Ice else MutedText,
            fontSize = 10.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
            maxLines = 1
        )
    }
}

@Composable
private fun PlayerBottomBar(
    onLibrary: () -> Unit,
    onEqualizer: () -> Unit,
    onSearch: () -> Unit,
    onMoreSettings: () -> Unit
) {
    NavigationBar(
        containerColor = ShyntaxBottomBar,
        contentColor = Ice,
        tonalElevation = 8.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        val colors = NavigationBarItemDefaults.colors(
            selectedIconColor = ShyntaxOnIce,
            selectedTextColor = Ice,
            indicatorColor = Ice,
            unselectedIconColor = MutedText,
            unselectedTextColor = MutedText
        )
        NavigationBarItem(
            selected = false, onClick = onLibrary,
            icon = { Icon(Icons.Default.LibraryMusic, contentDescription = "Daftar pustaka") },
            label = { Text("Pustaka") }, colors = colors
        )
        NavigationBarItem(
            selected = false, onClick = onEqualizer,
            icon = { Icon(Icons.Default.GraphicEq, contentDescription = "Equalizer") },
            label = { Text("Equalizer") }, colors = colors
        )
        NavigationBarItem(
            selected = false, onClick = onSearch,
            icon = { Icon(Icons.Default.Search, contentDescription = "Cari lagu") },
            label = { Text("Cari") }, colors = colors
        )
        NavigationBarItem(
            selected = false, onClick = onMoreSettings,
            icon = { Icon(Icons.Default.Menu, contentDescription = "Pengaturan lainnya") },
            label = { Text("Lainnya") }, colors = colors
        )
    }
}

@Composable
private fun ShyntaxBottomBar(
    selected: String,
    onPlayer: () -> Unit,
    onLibrary: () -> Unit,
    onLyrics: () -> Unit,
    onAudio: () -> Unit
) {
    NavigationBar(
        containerColor = ShyntaxBottomBar,
        contentColor = Ice,
        tonalElevation = 8.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        NavigationBarItem(
            selected = selected == "Pemutar",
            onClick = onPlayer,
            modifier = Modifier.testTag(ShyntaxTestTags.BOTTOM_NAV_PLAYER),
            icon = { Icon(Icons.Default.Home, contentDescription = "Pemutar") },
            label = { Text("Putar") },
            colors = NavigationBarItemDefaults.colors(
                selectedIconColor = ShyntaxOnIce,
                selectedTextColor = Ice,
                indicatorColor = Ice,
                unselectedIconColor = MutedText,
                unselectedTextColor = MutedText
            )
        )
        NavigationBarItem(
            selected = selected == "Pustaka",
            onClick = onLibrary,
            modifier = Modifier.testTag(ShyntaxTestTags.BOTTOM_NAV_LIBRARY),
            icon = { Icon(Icons.Default.LibraryMusic, contentDescription = "Pustaka") },
            label = { Text("Pustaka") },
            colors = NavigationBarItemDefaults.colors(
                selectedIconColor = ShyntaxOnIce,
                selectedTextColor = Ice,
                indicatorColor = Ice,
                unselectedIconColor = MutedText,
                unselectedTextColor = MutedText
            )
        )
        NavigationBarItem(
            selected = selected == "Lirik",
            onClick = onLyrics,
            modifier = Modifier.testTag(ShyntaxTestTags.BOTTOM_NAV_LYRICS),
            icon = { Icon(Icons.Default.Lyrics, contentDescription = "Lirik") },
            label = { Text("Lirik") },
            colors = NavigationBarItemDefaults.colors(
                selectedIconColor = ShyntaxOnIce,
                selectedTextColor = Ice,
                indicatorColor = Ice,
                unselectedIconColor = MutedText,
                unselectedTextColor = MutedText
            )
        )
        NavigationBarItem(
            selected = selected == "Audio",
            onClick = onAudio,
            modifier = Modifier.testTag(ShyntaxTestTags.BOTTOM_NAV_AUDIO),
            icon = { Icon(Icons.Default.GraphicEq, contentDescription = "Audio") },
            label = { Text("Audio") },
            colors = NavigationBarItemDefaults.colors(
                selectedIconColor = ShyntaxOnIce,
                selectedTextColor = Ice,
                indicatorColor = Ice,
                unselectedIconColor = MutedText,
                unselectedTextColor = MutedText
            )
        )
    }
}
