package com.shyntax.audio

import android.content.ComponentName
import android.content.SharedPreferences
import android.media.MediaMetadataRetriever
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.AudioManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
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
import android.os.Handler
import android.provider.OpenableColumns
import android.provider.MediaStore
import androidx.documentfile.provider.DocumentFile
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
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
import androidx.compose.foundation.Image
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.MoreExecutors

private val Ice: Color get() = ShyntaxIce
private val Background: Color get() = ShyntaxBackground
private val Panel: Color get() = ShyntaxPanel
private val PanelRaised: Color get() = ShyntaxPanelRaised
private val MutedText: Color get() = ShyntaxMuted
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
    val albumArtist: String = ""
)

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
    private var abRepeatStart by mutableStateOf<Long?>(null)
    private var abRepeatEnd by mutableStateOf<Long?>(null)
    private var currentTitle by mutableStateOf("Belum ada lagu")
    private var playing by mutableStateOf(false)
    private var shuffleEnabled by mutableStateOf(false)
    private var repeatMode by mutableIntStateOf(Player.REPEAT_MODE_OFF)
    private var position by mutableLongStateOf(0L)
    private var duration by mutableLongStateOf(0L)
    private var eqEngine: NativeEqEngine? = null
    private var dspEngine: NativeDspEngine? = null
    private var attachedEqSessionId = 0
    private var attachedDspSessionId = 0
    private var eqParametricActive = false
    private var parametricFrequencies: List<Float> = emptyList()
    private var parametricGains: List<Float> = emptyList()
    private var parametricQs: List<Float> = emptyList()
    private var audioSessionPrefsListener: SharedPreferences.OnSharedPreferenceChangeListener? = null
    private var showDsp by mutableStateOf(false)
    private var showLyricsControls by mutableStateOf(false)
    private var currentTrackIndex by mutableIntStateOf(0)
    private var lyricsText by mutableStateOf("")
    private var lyricsOnlineStatus by mutableStateOf("")
    private var playbackSpeed by mutableFloatStateOf(1f)
    private var pitchSemitones by mutableIntStateOf(0)
    // showVisualizer sekarang berarti visualizer fullscreen; panelnya
    // sendiri selalu menyatu di tab Putar.
    private var showVisualizer by mutableStateOf(false)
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
    private var reverbSettings by mutableStateOf(ReverbSettings())
    private var limiterEnabled by mutableStateOf(false)
    private val eqLevels = mutableStateListOf<Float>().apply { repeat(31) { add(0f) } }
    private var eqEnabled by mutableStateOf(false)
    private var eqPreamp by mutableFloatStateOf(0f)
    private var eqBandCount by mutableIntStateOf(31)
    private var showEqualizer by mutableStateOf(false)
    private var showHiResDialog by mutableStateOf(false)
    private var showBackupDialog by mutableStateOf(false)
    private var showAudioOutputSettings by mutableStateOf(false)
    private var backupStatus by mutableStateOf("")
    private var currentAudioInfo by mutableStateOf(AudioFileInfo())
    private var currentArtwork by mutableStateOf<Bitmap?>(null)
    private var audioOutputs by mutableStateOf<List<AudioOutputInfo>>(emptyList())
    private var currentOutputLabel by mutableStateOf("Speaker internal")
    private var outputDeviceCallback: AudioDeviceCallback? = null
    private var scanStatus by mutableStateOf("Menyiapkan pemindaian musik…")
    private var themeMode by mutableStateOf(ShyntaxThemeMode.DARK)
    private var autoEqFileStatus by mutableStateOf("")
    private var pendingAutoEqExportText: String = ""
    private var pendingDiagnosticExportText: String = ""
    private var coverRefreshNonce by mutableIntStateOf(0)

    private val autoEqImportPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch(Dispatchers.IO) {
            val raw = runCatching {
                contentResolver.openInputStream(uri)?.use { stream ->
                    val reader = stream.bufferedReader(Charsets.UTF_8)
                    val buf = CharArray(4096)
                    val sb = StringBuilder()
                    while (sb.length < AutoEqTxtParser.MAX_INPUT_CHARS) {
                        val read = reader.read(buf)
                        if (read <= 0) break
                        val take = minOf(read, AutoEqTxtParser.MAX_INPUT_CHARS - sb.length)
                        sb.append(buf, 0, take)
                    }
                    sb.toString()
                }
            }.getOrNull()
            val parsed = AutoEqTxtParser.parse(raw)
            withContext(Dispatchers.Main) {
                if (parsed == null) {
                    autoEqFileStatus = "Berkas AutoEQ tidak valid atau rusak."
                } else {
                    parsed.preampDb?.let { p ->
                        eqPreamp = p.coerceIn(-12f, 12f)
                    }
                    eqEnabled = true
                    saveEqSettings()
                    val nextPro = KotlinProDspController.state.copy(
                        eqEnabled = true,
                        proPeqEnabled = true,
                        preampDb = eqPreamp,
                        parametricBands = parsed.bands
                    )
                    KotlinProDspController.update(this@MainActivity, nextPro)
                    syncAudioEffects()
                    val overflowNote = if (parsed.skippedOverflowCount > 0) " (${parsed.skippedOverflowCount} filter ekstra dilewati)" else ""
                    autoEqFileStatus = "Berhasil impor ${parsed.importedFilterCount} filter AutoEQ$overflowNote."
                }
            }
        }
    }

    private val autoEqExportPicker = registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri == null || pendingAutoEqExportText.isBlank()) return@registerForActivityResult
        val payload = pendingAutoEqExportText
        lifecycleScope.launch(Dispatchers.IO) {
            val ok = runCatching {
                contentResolver.openOutputStream(uri)?.use { it.write(payload.toByteArray(Charsets.UTF_8)) } != null
            }.getOrDefault(false)
            withContext(Dispatchers.Main) {
                autoEqFileStatus = if (ok) "Profil AutoEQ .txt berhasil disimpan." else "Gagal menyimpan profil AutoEQ .txt."
            }
        }
    }

    private val diagnosticExportPicker = registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri == null || pendingDiagnosticExportText.isBlank()) return@registerForActivityResult
        val payload = pendingDiagnosticExportText
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching {
                contentResolver.openOutputStream(uri)?.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            }
        }
    }

    private val manualCoverPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val activeTrack = tracks.getOrNull(currentTrackIndex) ?: return@registerForActivityResult
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch(Dispatchers.IO) {
            val savedBitmap = runCatching {
                val bytes = contentResolver.openInputStream(uri)?.use { stream ->
                    val out = java.io.ByteArrayOutputStream()
                    val buf = ByteArray(8192)
                    var total = 0
                    while (true) {
                        val count = stream.read(buf)
                        if (count <= 0) break
                        total += count
                        if (total > 8 * 1024 * 1024) return@runCatching null
                        out.write(buf, 0, count)
                    }
                    out.toByteArray()
                } ?: return@runCatching null
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
                var sample = 1
                while (maxOf(bounds.outWidth / sample, bounds.outHeight / sample) > 768) sample *= 2
                val decoded = BitmapFactory.decodeByteArray(
                    bytes,
                    0,
                    bytes.size,
                    BitmapFactory.Options().apply { inSampleSize = sample }
                ) ?: return@runCatching null
                val jpeg = java.io.ByteArrayOutputStream().use { bos ->
                    decoded.compress(Bitmap.CompressFormat.JPEG, 90, bos)
                    bos.toByteArray()
                }
                if (ManualCoverStore.saveCoverBytes(this@MainActivity, activeTrack.uri.toString(), jpeg)) {
                    decoded
                } else {
                    null
                }
            }.getOrNull()
            withContext(Dispatchers.Main) {
                if (savedBitmap != null) {
                    artworkBitmapCache.put(activeTrack.uri.toString(), savedBitmap)
                    currentArtwork = savedBitmap
                    coverRefreshNonce++
                    updateHomeScreenWidget()
                }
            }
        }
    }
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
                    backupStatus = result.fold({ "Pemulihan berhasil. Tutup dan buka ulang aplikasi agar semua pengaturan diterapkan." }, { "Restore gagal: ${it.message}" })
                    if (result.isSuccess) restoreLibrary()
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

    private val picker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isEmpty()) return@registerForActivityResult
        uris.forEach { uri ->
            runCatching {
                contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            if (tracks.none { it.uri == uri }) tracks.add(readTrack(uri))
        }
        saveLibrary()
        if (tracks.isNotEmpty() && controller?.mediaItemCount == 0) playTrack(0)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        themeMode = ShyntaxThemeSettings.load(this)
        KotlinProDspController.initialize(this)
        restoreLibrary()
        restorePlayHistory()
        limiterEnabled = getSharedPreferences("shyntax_dsp", MODE_PRIVATE).getBoolean("limiter_enabled", false)
        loadAudioEffectSettings()
        KotlinProDspController.update(
            this,
            KotlinProDspController.state.copy(eqEnabled = eqEnabled, preampDb = eqPreamp)
        )
        PlaybackWidgetBridge.onToggleFavorite = {
            runOnUiThread {
                if (currentTrackIndex in tracks.indices) {
                    tracks[currentTrackIndex] = tracks[currentTrackIndex].copy(isFavorite = !tracks[currentTrackIndex].isFavorite)
                    saveLibrary()
                    updateHomeScreenWidget()
                }
            }
            true
        }
        val audioSessionPrefs = getSharedPreferences("shyntax_audio", MODE_PRIVATE)
        audioSessionPrefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == "audio_session_id") {
                runOnUiThread { syncAudioEffects() }
            }
        }.also { audioSessionPrefs.registerOnSharedPreferenceChangeListener(it) }
        val outputManager = getSystemService(AUDIO_SERVICE) as AudioManager
        outputDeviceCallback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                refreshAudioInfo()
            }
            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                refreshAudioInfo()
            }
        }
        outputManager.registerAudioDeviceCallback(outputDeviceCallback, Handler(mainLooper))
        refreshAudioInfo()
        val visualPrefs = getSharedPreferences("shyntax_visualizer", MODE_PRIVATE)
        visualizerMode = visualPrefs.getString("mode", "Waveform") ?: "Waveform"
        visualizerFps = visualPrefs.getInt("fps", 30).coerceIn(15, 60)
        visualizerQuality = visualPrefs.getInt("quality", 64).coerceIn(32, 128)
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
        val playbackPrefs = getSharedPreferences("shyntax_playback", MODE_PRIVATE)
        playbackSpeed = playbackPrefs.getFloat("speed", 1f).coerceIn(0.5f, 2f)
        pitchSemitones = playbackPrefs.getInt("pitch", 0).coerceIn(-12, 12)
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
                visualizerController?.onPlayingChanged(it.isPlaying)
            }
            val sessionId = getSharedPreferences("shyntax_audio", MODE_PRIVATE).getInt("audio_session_id", 0)
            if (sessionId > 0) syncAudioEffects(sessionId)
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
                    position = player.currentPosition.coerceAtLeast(0L)
                    duration = player.duration.takeIf { it > 0 } ?: 0L
                    val loopStart = abRepeatStart
                    val loopEnd = abRepeatEnd
                    if (player.isPlaying && loopStart != null && loopEnd != null && player.currentPosition >= loopEnd) {
                        player.seekTo(loopStart)
                        position = loopStart
                    }
                    val now = System.currentTimeMillis()
                    if (player.isPlaying && now - lastPersistAt >= 5000L) {
                        persistLastPlayback(player)
                        lastPersistAt = now
                    }
                }
                delay(400)
            }
        }

        setContent {
            ShyntaxTheme(mode = themeMode) { _ ->
                val activeTrackForUi = tracks.getOrNull(currentTrackIndex)
                val proDspState = KotlinProDspController.state
                AudioHome(
                    tracks = tracks.toList(), libraryRestoreFinished = libraryRestoreFinished,
                    recentTrackUris = recentTrackUris.toList(), title = currentTitle, playing = playing,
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
                    onImport = { picker.launch(arrayOf("audio/*", "audio/aiff", "audio/x-aiff", "audio/x-aif")) },
                    scanStatus = scanStatus,
                    onScan = { requestMusicScan(force = true) },
                    onChooseMusicFolder = { chooseMusicFolder() },
                    onSelect = { playTrack(it) },
                    onPlayQueue = { list, position -> playFromList(list, position) },
                    onFavorite = { index ->
                        if (index in tracks.indices) {
                            tracks[index] = tracks[index].copy(isFavorite = !tracks[index].isFavorite)
                            saveLibrary()
                            if (index == currentTrackIndex) updateHomeScreenWidget()
                        }
                    },
                    onPlayPause = { togglePlayback() },
                    onNext = { controller?.seekToNextMediaItem() },
                    onPrevious = { controller?.seekToPreviousMediaItem() },
                    onSeek = { controller?.seekTo(it) },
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
                    showEqualizer = showEqualizer, onShowEqualizer = { showEqualizer = it },
                    showDsp = showDsp, onShowDsp = { showDsp = it },
                    showVisualizer = showVisualizer, onShowVisualizer = { showVisualizer = it },
                    showHiResDialog = showHiResDialog, onShowHiResDialog = { showHiResDialog = it },
                    audioFileInfo = currentAudioInfo, audioOutputs = audioOutputs, outputLabel = currentOutputLabel, artwork = currentArtwork,
                    showBackupDialog = showBackupDialog, onShowBackupDialog = { showBackupDialog = it }, backupStatus = backupStatus,
                    showAudioOutputSettings = showAudioOutputSettings, onShowAudioOutputSettings = { showAudioOutputSettings = it },
                    onExportBackup = { backupExportPicker.launch("SHYNTAX-AUDIO-backup.zip") },
                    onImportBackup = { backupImportPicker.launch(arrayOf("application/zip", "application/octet-stream")) },
                    onRefreshAudioInfo = { refreshAudioInfo() },
                    visualizerMode = visualizerMode, visualizerWave = visualizerWave, visualizerFft = visualizerFft,
                    visualizerFps = visualizerFps, visualizerQuality = visualizerQuality, visualizerStatus = visualizerStatus,
                    onVisualizerMode = { visualizerMode = it; getSharedPreferences("shyntax_visualizer", MODE_PRIVATE).edit().putString("mode", it).apply() },
                    onVisualizerFps = { visualizerFps = it; getSharedPreferences("shyntax_visualizer", MODE_PRIVATE).edit().putInt("fps", it).apply(); visualizerController?.setFrameRate(it) },
                    onVisualizerQuality = { visualizerQuality = it; getSharedPreferences("shyntax_visualizer", MODE_PRIVATE).edit().putInt("quality", it).apply(); visualizerController?.setQuality(it) },
                    dspBass = dspBass, dspTreble = dspTreble, dspWidth = dspWidth, dspLoudness = dspLoudness, reverb = reverbSettings,
                    limiterEnabled = limiterEnabled,
                    onLimiterChange = { enabled -> limiterEnabled = enabled; getSharedPreferences("shyntax_dsp", MODE_PRIVATE).edit().putBoolean("limiter_enabled", enabled).apply() },
                    onDspChange = { bass, treble, width, loudness ->
                        dspBass = bass; dspTreble = treble; dspWidth = width; dspLoudness = loudness
                        if (treble != 0) { eqEnabled = true; saveEqSettings() }
                        getSharedPreferences("shyntax_dsp", MODE_PRIVATE).edit()
                            .putInt("bass", bass).putInt("treble", treble).putInt("width", width)
                            .putInt("loudness", loudness).apply()
                        syncAudioEffects()
                    },
                    onReverbChange = { settings ->
                        reverbSettings = settings
                        getSharedPreferences("shyntax_dsp", MODE_PRIVATE).edit()
                            .putBoolean("reverb_on", settings.enabled)
                            .putFloat("reverb_damp", settings.damp).putFloat("reverb_filter", settings.filter)
                            .putFloat("reverb_decay", settings.decay).putFloat("reverb_predelay", settings.preDelay)
                            .putFloat("reverb_predelay_mix", settings.preDelayMix).putFloat("reverb_size", settings.size)
                            .putFloat("reverb_mix", settings.mix).apply()
                        syncAudioEffects()
                    },
                    onEqToggle = { enabled ->
                        eqEnabled = enabled
                        saveEqSettings()
                        KotlinProDspController.update(this, KotlinProDspController.state.copy(eqEnabled = enabled))
                        syncAudioEffects()
                    },
                    onEqBandCount = { count ->
                        eqBandCount = count
                        eqParametricActive = false
                        saveEqSettings()
                        syncAudioEffects()
                    },
                    onEqPreampChange = { value ->
                        eqPreamp = value.coerceIn(-12f, 12f)
                        saveEqSettings()
                        KotlinProDspController.update(this, KotlinProDspController.state.copy(preampDb = eqPreamp))
                        syncAudioEffects()
                    },
                    onEqBassBoostChange = { value ->
                        dspBass = value.coerceIn(0, 100)
                        getSharedPreferences("shyntax_dsp", MODE_PRIVATE).edit().putInt("bass", dspBass).apply()
                        syncAudioEffects()
                    },
                    onEqCustomPresetApply = { values ->
                        values.take(31).forEachIndexed { i, v -> eqLevels[i] = v.coerceIn(-12f, 12f) }
                        eqParametricActive = false
                        saveEqSettings()
                        syncAudioEffects()
                    },
                    onEqChange = { index, value ->
                        if (index in eqLevels.indices) eqLevels[index] = value
                        eqParametricActive = false
                        saveEqSettings()
                        syncAudioEffects()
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
                        saveEqSettings()
                        syncAudioEffects()
                    },
                    onParametricApply = { frequencies, gains, qs ->
                        eqParametricActive = true
                        parametricFrequencies = frequencies
                        parametricGains = gains
                        parametricQs = qs
                        eqEnabled = true
                        saveEqSettings()
                        KotlinProDspController.update(
                            this,
                            KotlinProDspController.state.copy(eqEnabled = true, proPeqEnabled = false, preampDb = eqPreamp)
                        )
                        syncAudioEffects()
                    },
                    themeMode = themeMode,
                    onThemeModeChange = { nextMode ->
                        themeMode = nextMode
                        ShyntaxThemeSettings.save(this, nextMode)
                    },
                    proDspSettings = proDspState,
                    onProDspChange = { nextPro ->
                        val effectiveEnabled = nextPro.eqEnabled || eqEnabled
                        if (nextPro.eqEnabled != eqEnabled && nextPro.eqEnabled) {
                            eqEnabled = true
                            saveEqSettings()
                        }
                        KotlinProDspController.update(
                            this,
                            nextPro.copy(eqEnabled = effectiveEnabled, preampDb = eqPreamp)
                        )
                        syncAudioEffects()
                    },
                    onImportAutoEqFile = { autoEqImportPicker.launch(arrayOf("text/plain", "text/*", "application/octet-stream")) },
                    onExportAutoEqFile = { payload ->
                        pendingAutoEqExportText = payload
                        autoEqExportPicker.launch("shyntax-autoeq-10band.txt")
                    },
                    autoEqFileStatus = autoEqFileStatus,
                    onClearAutoEqStatus = { autoEqFileStatus = "" },
                    diagnosticReportText = buildDiagnosticReportText(),
                    onExportDiagnosticTxt = { report ->
                        pendingDiagnosticExportText = report
                        diagnosticExportPicker.launch("shyntax-kotlin-diagnostics.txt")
                    },
                    hasManualCover = activeTrackForUi?.let {
                        val unused = coverRefreshNonce
                        ManualCoverStore.hasManualCover(this, it.uri.toString())
                    } == true,
                    onPickManualCover = { manualCoverPicker.launch(arrayOf("image/*")) },
                    onClearManualCover = {
                        tracks.getOrNull(currentTrackIndex)?.let { active ->
                            ManualCoverStore.clearManualCover(this, active.uri.toString())
                            artworkBitmapCache.remove(active.uri.toString())
                            coverRefreshNonce++
                            loadArtwork(active.uri, active.album, active.artist)
                            updateHomeScreenWidget()
                        }
                    },
                    coverRefreshNonce = coverRefreshNonce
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
                val supported = setOf("mp3", "flac", "wav", "m4a", "aac", "ogg", "opus", "wma", "aif", "aiff", "aifc", "alac")
                val reusable = existingTracks.associateBy { it.uri.toString() }
                val oldIndex = runCatching { oldIndexText?.let(::JSONObject) ?: JSONObject() }.getOrDefault(JSONObject())
                val newIndex = JSONObject()
                val result = mutableListOf<Track>()
                var reusedCount = 0
                var readCount = 0

                fun visit(directory: DocumentFile, relative: String, depth: Int) {
                    if (depth > 20) return
                    directory.listFiles().forEach { child ->
                        val name = child.name ?: return@forEach
                        if (child.isDirectory) {
                            visit(child, if (relative.isBlank()) name else "$relative/$name", depth + 1)
                        } else if (child.isFile && name.substringAfterLast('.', "").lowercase() in supported) {
                            val uri = child.uri
                            val key = uri.toString()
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
                                runCatching { readTrack(uri) }.getOrNull()
                            } ?: return@forEach
                            if (metadataAvailable) {
                                newIndex.put(key, JSONObject().put("size", size).put("modified", modified))
                            }
                            val folder = relative.ifBlank { root.name ?: "Musik" }
                            result.add(track.copy(folderPath = folder, folderName = folder.substringAfterLast('/')))
                        }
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
            val favorites = existingTracks.associate { it.uri.toString() to it.isFavorite }
            val retained = existingTracks.filter { existing ->
                val key = existing.uri.toString()
                // The library mirrors the selected folder only: tracks left over from
                // the earlier device-wide scan are dropped; manual imports are kept.
                key !in oldScanned && !key.startsWith("content://media/external/audio/media/")
            }
            tracks.clear()
            tracks.addAll((retained + discovered).distinctBy { it.uri.toString() }
                .map { it.copy(isFavorite = favorites[it.uri.toString()] ?: it.isFavorite) })
            prefs.edit()
                .putStringSet("scanned_track_uris", discoveredUris)
                .putString("scan_metadata_index", scanResult.second)
                .putString("scanned_tree_uri", treeUri.toString())
                .apply()
            saveLibrary()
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

    private fun refreshAudioInfo(uri: Uri? = tracks.getOrNull(currentTrackIndex)?.uri) {
        val audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
        currentOutputLabel = pickActiveOutputLabel(audioManager)
        audioOutputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { device ->
            val type = audioDeviceTypeName(device.type)
            AudioOutputInfo(
                name = device.productName?.toString()?.takeIf { it.isNotBlank() } ?: type,
                type = type,
                isUsb = device.type == android.media.AudioDeviceInfo.TYPE_USB_DEVICE ||
                    device.type == android.media.AudioDeviceInfo.TYPE_USB_HEADSET
            )
        }
        if (uri == null) {
            currentAudioInfo = AudioFileInfo(detail = "Pilih dan putar file audio untuk membaca metadata.")
            return
        }
        lifecycleScope.launch {
            val info = withContext(Dispatchers.IO) {
                val extractor = MediaExtractor()
                try {
                    extractor.setDataSource(this@MainActivity, uri, null)
                    var found: AudioFileInfo? = null
                    for (index in 0 until extractor.trackCount) {
                        val format = extractor.getTrackFormat(index)
                        val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                        if (!mime.startsWith("audio/")) continue
                        found = AudioFileInfo(
                            mimeType = mime,
                            sampleRate = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) format.getInteger(MediaFormat.KEY_SAMPLE_RATE) else null,
                            channels = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else null,
                            bitrate = if (format.containsKey(MediaFormat.KEY_BIT_RATE)) format.getInteger(MediaFormat.KEY_BIT_RATE) else null,
                            pcmEncoding = if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) format.getInteger(MediaFormat.KEY_PCM_ENCODING) else null,
                            detail = "Metadata dari extractor Android; bukan pembacaan sinyal aktual pada DAC."
                        )
                        break
                    }
                    found ?: AudioFileInfo(detail = "Track audio tidak dikenali oleh extractor Android.")
                } catch (error: Exception) {
                    AudioFileInfo(detail = "Metadata tidak dapat dibaca: ${error.message ?: "format atau provider tidak didukung"}.")
                } finally {
                    runCatching { extractor.release() }
                }
            }
            if (tracks.getOrNull(currentTrackIndex)?.uri == uri) currentAudioInfo = info
        }
    }

    /** Best-effort label of the device media audio is routed to, following the usual
     *  routing priority: Bluetooth, wired/USB/HDMI outputs, then the built-in speaker.
     *  A Bluetooth device is shown by its own product name (TWS, speaker, etc.). */
    private fun pickActiveOutputLabel(audioManager: AudioManager): String {
        val devices = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        fun firstOf(vararg types: Int) = devices.firstOrNull { it.type in types }
        val bluetooth = firstOf(
            android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            android.media.AudioDeviceInfo.TYPE_BLE_HEADSET,
            android.media.AudioDeviceInfo.TYPE_BLE_SPEAKER,
            android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO
        )
        if (bluetooth != null) {
            val name = bluetooth.productName?.toString()?.trim().orEmpty()
            val model = android.os.Build.MODEL?.trim().orEmpty()
            return if (name.isNotBlank() && !name.equals(model, ignoreCase = true)) "Bluetooth • $name"
            else "Perangkat Bluetooth"
        }
        val routed = firstOf(
            android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET,
            android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            android.media.AudioDeviceInfo.TYPE_USB_HEADSET,
            android.media.AudioDeviceInfo.TYPE_USB_DEVICE,
            android.media.AudioDeviceInfo.TYPE_HDMI,
            android.media.AudioDeviceInfo.TYPE_HDMI_ARC,
            android.media.AudioDeviceInfo.TYPE_LINE_ANALOG,
            android.media.AudioDeviceInfo.TYPE_LINE_DIGITAL,
            android.media.AudioDeviceInfo.TYPE_DOCK,
            android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
        ) ?: return "Speaker internal"
        return audioDeviceTypeName(routed.type)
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
        getSharedPreferences("shyntax_playback_state", MODE_PRIVATE).edit()
            .putString("last_uri", uri)
            .putLong("last_position", player.currentPosition.coerceAtLeast(0L))
            .putBoolean("was_playing", player.playWhenReady && player.playbackState != Player.STATE_ENDED)
            // Metadata ikut disimpan supaya restore cepat tidak menunggu pustaka.
            .putString("last_title", meta?.title?.toString() ?: "")
            .putString("last_artist", meta?.artist?.toString() ?: "")
            .putString("last_album", meta?.albumTitle?.toString() ?: "")
            .apply()
    }

    private var controllerConnecting = false

    private fun registerPlaybackListener(player: MediaController) {
        player.addListener(object : androidx.media3.common.Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                playing = isPlaying
                visualizerController?.onPlayingChanged(isPlaying)
                if (!isPlaying) persistLastPlayback(player)
                syncAudioEffects()
                updateHomeScreenWidget()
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
                val queueIndex = player.currentMediaItemIndex.coerceAtLeast(0)
                currentTrackIndex = playbackQueue.getOrNull(queueIndex)
                    ?.let { queueTrack -> tracks.indexOfFirst { it.uri == queueTrack.uri } }
                    ?.takeIf { it >= 0 } ?: queueIndex
                abRepeatStart = null
                abRepeatEnd = null
                tracks.getOrNull(currentTrackIndex)?.let { recordPlayedTrack(it.uri) }
                AudioAnalysisState.reset()
                loadLyricsForCurrentTrack()
                tracks.getOrNull(currentTrackIndex)?.let { track ->
                    refreshAudioInfo(track.uri)
                    loadArtwork(track.uri, track.album, track.artist)
                    updateHomeScreenWidget()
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
                    loadArtwork(it.uri, it.album, it.artist)
                    loadLyricsForCurrentTrack()
                    refreshAudioInfo(it.uri)
                }
            }
            return
        }
        fastQueueExpanded = true
        fun itemOf(track: Track) = MediaItem.Builder().setUri(track.uri)
            .setMediaMetadata(
                MediaMetadata.Builder().setTitle(track.title)
                    .setArtist(track.artist).setAlbumTitle(track.album).build()
            ).build()
        val before = tracks.subList(0, expansion.first).map(::itemOf)
        val after = tracks.subList(activeIndex + 1, tracks.size).map(::itemOf)
        if (before.isNotEmpty()) player.addMediaItems(0, before)
        if (after.isNotEmpty()) player.addMediaItems(after)
        playbackQueue.clear()
        playbackQueue.addAll(tracks)
        currentTrackIndex = activeIndex
        tracks.getOrNull(activeIndex)?.let {
            loadArtwork(it.uri, it.album, it.artist)
            loadLyricsForCurrentTrack()
            refreshAudioInfo(it.uri)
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
        val item = MediaItem.Builder().setUri(uri).setMediaMetadata(metadata).build()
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
            loadArtwork(it.uri, it.album, it.artist)
            refreshAudioInfo(it.uri)
        }
        player.prepare()
        if (forcePlay || shouldResume) player.play() else player.pause()
        return true
    }

    private fun applyPlaybackParameters() {
        val pitch = Math.pow(2.0, pitchSemitones / 12.0).toFloat()
        controller?.playbackParameters = PlaybackParameters(playbackSpeed, pitch)
        getSharedPreferences("shyntax_playback", MODE_PRIVATE).edit()
            .putFloat("speed", playbackSpeed).putInt("pitch", pitchSemitones).apply()
    }

    private fun loadAudioEffectSettings() {
        val dspPrefs = getSharedPreferences("shyntax_dsp", MODE_PRIVATE)
        dspBass = dspPrefs.getInt("bass", 0).coerceIn(0, 100)
        dspTreble = dspPrefs.getInt("treble", 0).coerceIn(-12, 12)
        dspWidth = dspPrefs.getInt("width", 0).coerceIn(0, 100)
        dspLoudness = dspPrefs.getInt("loudness", 0).coerceIn(0, 1000)
        reverbSettings = ReverbSettings(
            enabled = dspPrefs.getBoolean("reverb_on", false),
            damp = dspPrefs.getFloat("reverb_damp", 0f).coerceIn(0f, 1f),
            filter = dspPrefs.getFloat("reverb_filter", 0f).coerceIn(0f, 1f),
            decay = dspPrefs.getFloat("reverb_decay", 0f).coerceIn(0f, 1f),
            preDelay = dspPrefs.getFloat("reverb_predelay", 0f).coerceIn(0f, 1f),
            preDelayMix = dspPrefs.getFloat("reverb_predelay_mix", 0f).coerceIn(0f, 1f),
            size = dspPrefs.getFloat("reverb_size", 0f).coerceIn(0f, 1f),
            mix = dspPrefs.getFloat("reverb_mix", 0f).coerceIn(0f, 1f)
        )
        val prefs = getSharedPreferences("shyntax_eq", MODE_PRIVATE)
        eqEnabled = prefs.getBoolean("enabled", false)
        eqBandCount = 31
        eqPreamp = prefs.getFloat("preamp", 0f).coerceIn(-12f, 12f)
        prefs.edit().putInt("band_count", 31).apply()
        val saved = prefs.getString("levels", null)?.split(",")?.mapNotNull { it.toFloatOrNull() }
        if (saved != null && saved.size == 31) saved.forEachIndexed { i, v -> eqLevels[i] = v.coerceIn(-12f, 12f) }
    }

    private fun hasNonFlatEq(): Boolean {
        if (kotlin.math.abs(eqPreamp) >= 0.01f || dspTreble != 0) return true
        if (eqParametricActive) return parametricGains.any { kotlin.math.abs(it) >= 0.01f }
        return if (eqBandCount == 31) {
            eqLevels.take(31).any { kotlin.math.abs(it) >= 0.01f }
        } else {
            (0 until 10).any { i ->
                kotlin.math.abs(eqLevels.getOrElse((i * 30 / 9).coerceIn(0, 30)) { 0f }) >= 0.01f
            }
        }
    }

    private fun hasActiveDsp(): Boolean {
        return dspBass > 0 || dspWidth > 0 || dspLoudness > 0 || reverbSettings.enabled
    }

    private fun releaseEqEngine() {
        eqEngine?.release()
        eqEngine = null
        attachedEqSessionId = 0
    }

    private fun releaseDspEngine() {
        dspEngine?.release()
        dspEngine = null
        attachedDspSessionId = 0
    }

    /**
     * Attaches session effects only when at least one effect is active/non-flat;
     * when processing is off/zero/flat, releases the native effects completely so
     * playback remains on the plain output path.
     */
    private fun syncAudioEffects(
        sessionId: Int = getSharedPreferences("shyntax_audio", MODE_PRIVATE).getInt("audio_session_id", 0)
    ) {
        if (sessionId > 0 && hasActiveDsp()) {
            runCatching {
                if (dspEngine == null || attachedDspSessionId != sessionId) {
                    releaseDspEngine()
                    dspEngine = NativeDspEngine(sessionId)
                    attachedDspSessionId = sessionId
                }
                dspEngine?.apply(dspBass, dspWidth, dspLoudness)
                dspEngine?.applyReverb(reverbSettings)
            }.onFailure {
                releaseDspEngine()
            }
        } else {
            releaseDspEngine()
        }

        val proPeqActive = KotlinProDspController.state.isProPeqActive
        if (sessionId > 0 && eqEnabled && !proPeqActive && hasNonFlatEq()) {
            runCatching {
                if (eqEngine == null || attachedEqSessionId != sessionId) {
                    releaseEqEngine()
                    eqEngine = NativeEqEngine(sessionId)
                    attachedEqSessionId = sessionId
                }
                eqEngine?.let { engine ->
                    engine.setPreamp(eqPreamp)
                    if (eqParametricActive) {
                        engine.applyParametric(parametricFrequencies, parametricGains, parametricQs)
                    } else {
                        engine.applyGraphic(eqLevels.toList(), eqBandCount)
                    }
                    engine.applyTreble(dspTreble)
                    engine.setEnabled(true)
                }
            }.onFailure {
                releaseEqEngine()
                eqEnabled = false
            }
        } else {
            releaseEqEngine()
        }
    }

    private fun saveEqSettings() {
        getSharedPreferences("shyntax_eq", MODE_PRIVATE).edit()
            .putBoolean("enabled", eqEnabled)
            .putInt("band_count", eqBandCount)
            .putFloat("preamp", eqPreamp)
            .putString("levels", eqLevels.joinToString(","))
            .apply()
    }

    private fun loadArtwork(uri: Uri, album: String, artist: String) {
        currentArtwork = null
        lifecycleScope.launch {
            val bitmap = withContext(Dispatchers.IO) {
                val key = uri.toString()
                // Manual user-selected cover takes top precedence over cache/embedded/folder/online art.
                val manualBytes = ManualCoverStore.readCoverBytes(this@MainActivity, key)
                if (manualBytes != null && manualBytes.isNotEmpty()) {
                    val manualBmp = runCatching {
                        BitmapFactory.decodeByteArray(manualBytes, 0, manualBytes.size)
                    }.getOrNull()
                    if (manualBmp != null) {
                        artworkBitmapCache.put(key, manualBmp)
                        return@withContext manualBmp
                    }
                }
                artworkBitmapCache.get(key)?.let { return@withContext it }
                val folder = File(cacheDir, "album_art").apply { mkdirs() }
                val cached = File(folder, "${key.hashCode()}.jpg")
                if (cached.isFile) {
                    val cachedBytes = runCatching { cached.readBytes() }.getOrDefault(byteArrayOf())
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(cachedBytes, 0, cachedBytes.size, bounds)
                    if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                        var sample = 1
                        while (maxOf(bounds.outWidth / sample, bounds.outHeight / sample) > 512) sample *= 2
                        val decoded = BitmapFactory.decodeByteArray(cachedBytes, 0, cachedBytes.size, BitmapFactory.Options().apply { inSampleSize = sample; inPreferredConfig = Bitmap.Config.RGB_565 })
                        if (decoded != null) { artworkBitmapCache.put(key, decoded); return@withContext decoded }
                    }
                }

                val embedded = runCatching {
                    MediaMetadataRetriever().let { retriever ->
                        try {
                            retriever.setDataSource(this@MainActivity, uri)
                            retriever.embeddedPicture?.let { bytes ->
                                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) null else {
                                    var sample = 1
                                    while (maxOf(bounds.outWidth / sample, bounds.outHeight / sample) > 512) sample *= 2
                                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample; inPreferredConfig = Bitmap.Config.RGB_565 })
                                }
                            }
                        } finally { retriever.release() }
                    }
                }.getOrNull()
                if (embedded != null) {
                    runCatching { cached.outputStream().use { embedded.compress(Bitmap.CompressFormat.JPEG, 92, it) } }
                    return@withContext embedded
                }

                val localCover = runCatching {
                    val path = contentResolver.query(uri, arrayOf(MediaStore.Audio.Media.DATA), null, null, null)
                        ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
                    val parent = path?.let { File(it).parentFile }
                    val names = listOf("cover.jpg", "folder.jpg", "album.jpg", "front.jpg", "cover.png", "folder.png")
                    names.firstNotNullOfOrNull { name ->
                        parent?.let { File(it, name) }?.takeIf { it.isFile }?.let { BitmapFactory.decodeFile(it.absolutePath) }
                    }
                }.getOrNull()
                if (localCover != null) {
                    runCatching { cached.outputStream().use { localCover.compress(Bitmap.CompressFormat.JPEG, 92, it) } }
                    return@withContext localCover
                }
                if (cached.exists()) BitmapFactory.decodeFile(cached.absolutePath)?.let { artworkBitmapCache.put(key, it); return@withContext it }

                if (album.isBlank() || album == "Album tidak diketahui" ||
                    artist.isBlank() || artist == "Artis tidak diketahui") return@withContext null
                runCatching {
                    val query = "release:" + "\"" + album + "\"" + " AND artist:" + "\"" + artist + "\""
                    val encoded = URLEncoder.encode(query, "UTF-8")
                    val search = URL("https://musicbrainz.org/ws/2/release/?query=$encoded&fmt=json&limit=1")
                    val connection = (search.openConnection() as HttpURLConnection).apply {
                        connectTimeout = 7000
                        readTimeout = 7000
                        setRequestProperty("User-Agent", "SHYNTAX-AUDIO/1.0 (Android music player)")
                        setRequestProperty("Accept", "application/json")
                    }
                    val releaseId = try {
                        val json = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
                        json.optJSONArray("releases")?.optJSONObject(0)?.optString("id")?.takeIf { it.isNotBlank() }
                    } finally { connection.disconnect() }
                    if (releaseId == null) return@runCatching null
                    val artUrl = URL("https://coverartarchive.org/release/$releaseId/front-500")
                    val artConnection = (artUrl.openConnection() as HttpURLConnection).apply {
                        connectTimeout = 7000
                        readTimeout = 10000
                        instanceFollowRedirects = true
                        setRequestProperty("User-Agent", "SHYNTAX-AUDIO/1.0 (Android music player)")
                    }
                    try { artConnection.inputStream.use { BitmapFactory.decodeStream(it) } }
                    finally { artConnection.disconnect() }
                }.getOrNull()?.also { image ->
                    runCatching { cached.outputStream().use { image.compress(Bitmap.CompressFormat.JPEG, 92, it) } }
                }
            }
            if (bitmap != null) { artworkBitmapCache.put(uri.toString(), bitmap); runCatching { File(cacheDir, "album_art").listFiles()?.filter { it.isFile }?.let { files -> var total = files.sumOf { it.length() }; for (file in files.sortedBy { it.lastModified() }) { if (total <= 64L * 1024L * 1024L) break; val length = file.length(); if (file.delete()) total -= length } } } }
            if (tracks.getOrNull(currentTrackIndex)?.uri == uri) {
                currentArtwork = bitmap
                updateHomeScreenWidget()
            }
        }
    }

    private fun buildDiagnosticReportText(): String {
        val outputPrefs = getSharedPreferences("shyntax_output", MODE_PRIVATE)
        val input = KotlinAudioDiagnosticInput(
            appVersion = "${BuildConfig.VERSION_NAME} (code ${BuildConfig.VERSION_CODE})",
            deviceModel = "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}".trim(),
            mimeType = currentAudioInfo.mimeType,
            sampleRateHz = currentAudioInfo.sampleRate,
            channels = currentAudioInfo.channels,
            bitrateBps = currentAudioInfo.bitrate,
            pcmEncodingLabel = pcmEncodingLabel(currentAudioInfo.pcmEncoding),
            eqEnabled = eqEnabled,
            eqBandCount = eqBandCount,
            proSettings = KotlinProDspController.state,
            limiterEnabled = limiterEnabled,
            resamplerMode = outputPrefs.getString("resampler_mode", "Otomatis") ?: "Otomatis",
            resamplerRateHz = outputPrefs.getInt("resampler_rate", 48000),
            resamplerQuality = outputPrefs.getString("resampler_quality", "Seimbang") ?: "Seimbang",
            speed = playbackSpeed,
            pitchSemitones = pitchSemitones,
            peakDb = AudioAnalysisState.peakDb,
            rmsDb = AudioAnalysisState.rmsDb,
            clippingSamples = AudioAnalysisState.clippingSamples,
            outputs = audioOutputs.map { it.name to (if (it.isUsb) "USB • ${it.type}" else it.type) }
        )
        return KotlinAudioDiagnostics.formatReport(input)
    }

    private fun updateHomeScreenWidget() {
        val active = tracks.getOrNull(currentTrackIndex)
        val srLabel = currentAudioInfo.sampleRate?.let { sr ->
            if (sr >= 1000) "${sr / 1000} kHz" else "$sr Hz"
        } ?: ""
        val codecShort = currentAudioInfo.mimeType.substringAfter('/', "").uppercase(java.util.Locale.US)
            .takeIf { it.isNotBlank() && it != "BELUM TERSEDIA" } ?: ""
        val badge = listOf(codecShort, srLabel).filter { it.isNotBlank() }.joinToString(" • ")
        ShyntaxWidgetProvider.updateAllWidgets(
            context = this,
            state = ShyntaxWidgetState(
                title = active?.title ?: currentTitle,
                artist = active?.artist ?: "",
                isPlaying = playing,
                formatBadge = badge,
                isFavorite = active?.isFavorite == true,
                trackUri = active?.uri?.toString() ?: ""
            ),
            artwork = currentArtwork
        )
    }

    private fun readTrack(uri: Uri): Track {
        val fileName = runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }.getOrNull()?.substringBeforeLast('.', missingDelimiterValue = "")
            ?.takeIf { it.isNotBlank() } ?: "Audio"
        // Best effort: MediaStore URIs expose DATA; SAF document URIs often do not,
        // in which case the track simply lands in the "Tidak diketahui" folder group.
        val folder = folderOf(runCatching {
            contentResolver.query(uri, arrayOf(MediaStore.Audio.Media.DATA), null, null, null)
                ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }.getOrNull())
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(this, uri)
            val title = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
                ?.takeIf { it.isNotBlank() } ?: fileName
            val artist = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
                ?.takeIf { it.isNotBlank() } ?: "Artis tidak diketahui"
            val album = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)
                ?.takeIf { it.isNotBlank() } ?: "Album tidak diketahui"
            val length = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            val genre = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_GENRE)
                ?.takeIf { it.isNotBlank() } ?: ""
            val yearRaw = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_YEAR)
                ?: retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE)
            val year = yearRaw?.trim()?.take(4)?.takeIf { it.length == 4 && it.all { c -> c.isDigit() } } ?: ""
            val composer = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_COMPOSER)
                ?.takeIf { it.isNotBlank() } ?: ""
            val albumArtist = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST)
                ?.takeIf { it.isNotBlank() } ?: ""
            Track(uri, title, artist, album, length, folderPath = folder.first, folderName = folder.second,
                genre = genre, year = year, composer = composer, albumArtist = albumArtist)
        } catch (_: Exception) {
            Track(uri, fileName, "Artis tidak diketahui", "Album tidak diketahui", 0L, folderPath = folder.first, folderName = folder.second)
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun mergeRestoredTracks(restored: List<Track>) {
        // Merge instead of replacing: a user may import files while restore is running.
        val existingUris = tracks.mapTo(mutableSetOf()) { it.uri.toString() }
        restored.forEach { track ->
            if (existingUris.add(track.uri.toString())) tracks.add(track)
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
        val raw = getSharedPreferences(PREFS, MODE_PRIVATE).getString("recent_track_uris", "[]") ?: "[]"
        runCatching {
            val array = org.json.JSONArray(raw)
            for (i in 0 until array.length()) {
                val uri = array.optString(i).takeIf { it.isNotBlank() } ?: continue
                if (recentTrackUris.size < 50 && uri !in recentTrackUris) recentTrackUris.add(uri)
            }
        }
    }

    private fun recordPlayedTrack(uri: Uri) {
        val value = uri.toString()
        recentTrackUris.remove(value)
        recentTrackUris.add(0, value)
        while (recentTrackUris.size > 50) recentTrackUris.removeAt(recentTrackUris.lastIndex)
        val array = org.json.JSONArray()
        recentTrackUris.forEach { array.put(it) }
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
            .putString("recent_track_uris", array.toString()).apply()
    }

    private fun playTrack(index: Int) {
        if (index !in tracks.indices) return
        playQueue(tracks.toList(), index, index)
    }

    /** Play [list] (e.g. the tracks of one folder) as the queue, starting at [positionInList]. */
    private fun playFromList(list: List<Track>, positionInList: Int) {
        if (positionInList !in list.indices) return
        val globalIndex = tracks.indexOfFirst { it.uri == list[positionInList].uri }
        playQueue(list, positionInList, globalIndex)
    }

    private fun playQueue(queue: List<Track>, startIndex: Int, globalIndex: Int) {
        if (startIndex !in queue.indices) return
        withController { c ->
        playbackQueue.clear()
        playbackQueue.addAll(queue)
        currentTrackIndex = if (globalIndex in tracks.indices) globalIndex else startIndex
        val startTrack = queue[startIndex]
        recordPlayedTrack(startTrack.uri)
        loadLyricsForCurrentTrack()
        loadArtwork(startTrack.uri, startTrack.album, startTrack.artist)
        val items = queue.map { track ->
            MediaItem.Builder().setUri(track.uri)
                .setMediaMetadata(MediaMetadata.Builder()
                    .setTitle(track.title).setArtist(track.artist).setAlbumTitle(track.album).build())
                .build()
        }
        c.setMediaItems(items, startIndex, 0L)
        refreshAudioInfo(startTrack.uri)
        c.prepare()
        c.play()
        }
    }

    override fun onStop() {
        controller?.let { persistLastPlayback(it) }
        super.onStop()
    }

    override fun onDestroy() {
        controller?.let { persistLastPlayback(it) }
        outputDeviceCallback?.let {
            (getSystemService(AUDIO_SERVICE) as AudioManager).unregisterAudioDeviceCallback(it)
        }
        audioSessionPrefsListener?.let {
            getSharedPreferences("shyntax_audio", MODE_PRIVATE).unregisterOnSharedPreferenceChangeListener(it)
        }
        audioSessionPrefsListener = null
        PlaybackWidgetBridge.onToggleFavorite = null
        releaseEqEngine()
        releaseDspEngine()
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
        Text("Perpustakaan masih kosong", color = Color.White, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(6.dp))
        Text(
            "Pilih folder tempat lagu-lagumu disimpan. Shyntax akan memindainya sekali, " +
                "lalu semua lagu di folder itu muncul di sini dan siap diputar.",
            color = Color.LightGray, fontSize = 12.sp, textAlign = TextAlign.Center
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
        Text("Memuat perpustakaan…", color = Color.White, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(6.dp))
        Text(
            "Membaca daftar lagu yang tersimpan.",
            color = Color.LightGray, fontSize = 12.sp, textAlign = TextAlign.Center
        )
    }
}

@Composable
private fun AudioHome(
    tracks: List<Track>, libraryRestoreFinished: Boolean, recentTrackUris: List<String>, title: String, playing: Boolean, position: Long, duration: Long,
    playingTrackIndex: Int, shuffleEnabled: Boolean, repeatMode: Int,
    onToggleShuffle: () -> Unit, onCycleRepeat: () -> Unit,
    abRepeatStart: Long?, abRepeatEnd: Long?, onSetAbStart: () -> Unit, onSetAbEnd: () -> Unit, onClearAbRepeat: () -> Unit,
    onImport: () -> Unit, scanStatus: String, onScan: () -> Unit, onChooseMusicFolder: () -> Unit,
    onSelect: (Int) -> Unit, onPlayQueue: (List<Track>, Int) -> Unit, onFavorite: (Int) -> Unit,
    onPlayPause: () -> Unit, onNext: () -> Unit, onPrevious: () -> Unit, onSeek: (Long) -> Unit,
    eqLevels: List<Float>, eqEnabled: Boolean, eqBandCount: Int, eqPreamp: Float, showEqualizer: Boolean,
    showLyricsControls: Boolean, onShowLyricsControls: (Boolean) -> Unit,
    lyricsText: String, playbackSpeed: Float, pitchSemitones: Int,
    onImportLyrics: () -> Unit, lyricsOnlineStatus: String, onFetchOnlineLyrics: () -> Unit,
    onSpeedChange: (Float) -> Unit, onPitchChange: (Int) -> Unit, onResetPlayback: () -> Unit,
    showDsp: Boolean, onShowDsp: (Boolean) -> Unit,
    showVisualizer: Boolean, onShowVisualizer: (Boolean) -> Unit,
    showHiResDialog: Boolean, onShowHiResDialog: (Boolean) -> Unit,
    audioFileInfo: AudioFileInfo, audioOutputs: List<AudioOutputInfo>, outputLabel: String, artwork: Bitmap?, onRefreshAudioInfo: () -> Unit,
    showBackupDialog: Boolean, onShowBackupDialog: (Boolean) -> Unit, backupStatus: String,
    showAudioOutputSettings: Boolean, onShowAudioOutputSettings: (Boolean) -> Unit,
    onExportBackup: () -> Unit, onImportBackup: () -> Unit,
    visualizerMode: String, visualizerWave: FloatArray, visualizerFft: FloatArray,
    visualizerFps: Int, visualizerQuality: Int, visualizerStatus: String,
    onVisualizerMode: (String) -> Unit, onVisualizerFps: (Int) -> Unit, onVisualizerQuality: (Int) -> Unit,
    dspBass: Int, dspTreble: Int, dspWidth: Int, dspLoudness: Int, reverb: ReverbSettings,
    limiterEnabled: Boolean, onLimiterChange: (Boolean) -> Unit,
    onDspChange: (Int, Int, Int, Int) -> Unit,
    onReverbChange: (ReverbSettings) -> Unit,
    onShowEqualizer: (Boolean) -> Unit, onEqToggle: (Boolean) -> Unit, onEqBandCount: (Int) -> Unit,
    onEqPreampChange: (Float) -> Unit, onEqBassBoostChange: (Int) -> Unit,
    onEqCustomPresetApply: (List<Float>) -> Unit,
    onEqChange: (Int, Float) -> Unit, onEqPreset: (String) -> Unit,
    onParametricApply: (List<Float>, List<Float>, List<Float>) -> Unit,
    themeMode: ShyntaxThemeMode = ShyntaxThemeMode.DARK,
    onThemeModeChange: (ShyntaxThemeMode) -> Unit = {},
    proDspSettings: KotlinProDspSettings = KotlinProDspController.state,
    onProDspChange: (KotlinProDspSettings) -> Unit = {},
    onImportAutoEqFile: () -> Unit = {},
    onExportAutoEqFile: (String) -> Unit = {},
    autoEqFileStatus: String = "",
    onClearAutoEqStatus: () -> Unit = {},
    diagnosticReportText: String = "",
    onExportDiagnosticTxt: (String) -> Unit = {},
    hasManualCover: Boolean = false,
    onPickManualCover: () -> Unit = {},
    onClearManualCover: () -> Unit = {},
    coverRefreshNonce: Int = 0
) {
    val screenHeightDp = LocalConfiguration.current.screenHeightDp
    val compactLayout = screenHeightDp < 760
    val artworkFraction = when {
        screenHeightDp < 700 -> 0.60f
        screenHeightDp < 800 -> 0.70f
        else -> 0.80f
    }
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
    // Back moves up one library level at a time instead of leaving the app:
    // picking songs -> playlist -> playlist list -> category -> library home
    // -> Now Playing. Dialogs handle their own Back press.
    BackHandler(enabled = showLibrary) {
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
    var showSettings by remember { mutableStateOf(false) }
    var slider by remember(position) { mutableFloatStateOf(position.toFloat()) }
    var showSleepTimer by remember { mutableStateOf(false) }
    var sleepTimerEndMs by remember { mutableLongStateOf(0L) }
    val currentPlaying by rememberUpdatedState(playing)
    val currentOnPlayPause by rememberUpdatedState(onPlayPause)
    LaunchedEffect(sleepTimerEndMs) {
        if (sleepTimerEndMs > 0L) {
            delay((sleepTimerEndMs - System.currentTimeMillis()).coerceAtLeast(0L))
            if (sleepTimerEndMs > 0L && currentPlaying) currentOnPlayPause()
            sleepTimerEndMs = 0L
        }
    }

    val visibleTracks = remember(tracks, recentTrackUris, tab, groupFilter, favoritesOnly, query, sortBy) {
        val recentPositions = recentTrackUris.withIndex().associate { it.value to it.index }
        val normalizedQuery = query.lowercase()
        val filtered = tracks.withIndex().filter { (_, track) ->
            (!favoritesOnly || track.isFavorite) &&
                (tab != "Riwayat" || recentPositions.containsKey(track.uri.toString())) &&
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
                (normalizedQuery.isBlank() ||
                    track.title.lowercase().contains(normalizedQuery) ||
                    track.artist.lowercase().contains(normalizedQuery) ||
                    track.album.lowercase().contains(normalizedQuery))
        }
        when (sortBy) {
            "Judul Z–A" -> filtered.sortedByDescending { it.value.title.lowercase() }
            "Artis" -> filtered.sortedBy { it.value.artist.lowercase() }
            "Album" -> filtered.sortedBy { it.value.album.lowercase() }
            "Riwayat" -> filtered.sortedBy { recentPositions[it.value.uri.toString()] ?: Int.MAX_VALUE }
            else -> filtered.sortedBy { it.value.title.lowercase() }
        }
    }
    val selectedFolderName = if (tab == "Folder" && groupFilter != null)
        tracks.firstOrNull { it.folderPath == groupFilter }?.folderName?.ifBlank { "Tidak diketahui" } ?: "Tidak diketahui"
    else ""

    if (showLyricsControls) {
        LyricsDialog(
            lyrics = lyricsText, positionMs = position, artwork = artwork,
            onImportLyrics = onImportLyrics, onSeek = onSeek,
            onlineStatus = lyricsOnlineStatus, onFetchOnline = onFetchOnlineLyrics,
            onDismiss = { onShowLyricsControls(false) }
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
    if (showVisualizer) {
        VisualizerFullscreen(
            mode = visualizerMode, waveform = visualizerWave, fft = visualizerFft,
            fps = visualizerFps, quality = visualizerQuality, status = visualizerStatus,
            onMode = onVisualizerMode, onFps = onVisualizerFps, onQuality = onVisualizerQuality,
            onExit = { onShowVisualizer(false) }
        )
        return
    }
    if (showHiResDialog) {
        HiResAudioDialog(
            fileInfo = audioFileInfo,
            outputs = audioOutputs,
            onRefresh = onRefreshAudioInfo,
            onDismiss = { onShowHiResDialog(false) },
            diagnosticReportText = diagnosticReportText,
            onExportDiagnosticTxt = onExportDiagnosticTxt
        )
    }
    if (showBackupDialog) {
        BackupDialog(status = backupStatus, onExport = onExportBackup, onImport = onImportBackup,
            onDismiss = { onShowBackupDialog(false) })
    }
    if (showAudioOutputSettings) {
        AudioOutputSettingsDialog(onDismiss = { onShowAudioOutputSettings(false) })
    }
    if (showEqualizer) {
        EqualizerDialog(
            levels = eqLevels, enabled = eqEnabled, bandCount = eqBandCount,
            onDismiss = { onShowEqualizer(false) }, onEnabledChange = onEqToggle,
            onBandCountChange = onEqBandCount, onBandChange = onEqChange,
            preamp = eqPreamp, bassBoost = dspBass, limiterEnabled = limiterEnabled, onLimiterChange = onLimiterChange,
            onPreampChange = onEqPreampChange, onBassBoostChange = onEqBassBoostChange,
            onPreset = onEqPreset, onCustomPresetApply = onEqCustomPresetApply, onParametricApply = onParametricApply,
            initialTab = eqInitialTab,
            speed = playbackSpeed, pitchSemitones = pitchSemitones,
            onSpeedChange = onSpeedChange, onPitchChange = onPitchChange, onResetPlayback = onResetPlayback,
            dspBass = dspBass, dspTreble = dspTreble, dspWidth = dspWidth, dspLoudness = dspLoudness, reverb = reverb,
            onDspChange = onDspChange, onReverbChange = onReverbChange,
            proDspSettings = proDspSettings,
            onProDspChange = onProDspChange,
            onImportAutoEqFile = onImportAutoEqFile,
            onExportAutoEqFile = onExportAutoEqFile,
            autoEqFileStatus = autoEqFileStatus,
            onClearAutoEqStatus = onClearAutoEqStatus
        )
    }
    if (showSettings) {
        ShyntaxSettingsDialog(
            versionName = BuildConfig.VERSION_NAME,
            themeMode = themeMode,
            onThemeModeChange = onThemeModeChange,
            onDismiss = { showSettings = false },
            onOpenLibrary = { showSettings = false; showLibraryChoice = true },
            onSleepTimer = { showSettings = false; showSleepTimer = true },
            onOpenEqualizer = { showSettings = false; eqInitialTab = 0; onShowEqualizer(true) },
            onOpenDsp = { showSettings = false; onShowDsp(true) },
            onOpenVisualizer = { showSettings = false; onShowVisualizer(true) },
            onOpenAudioOutput = { showSettings = false; onShowAudioOutputSettings(true) },
            onOpenHiRes = { showSettings = false; onShowHiResDialog(true); onRefreshAudioInfo() },
            onOpenLyrics = { showSettings = false; onShowLyricsControls(true) },
            onScan = { showSettings = false; onScan() },
            onChooseMusicFolder = { showSettings = false; onChooseMusicFolder() },
            onImport = { showSettings = false; onImport() },
            onOpenBackup = { showSettings = false; onShowBackupDialog(true) }
        )
    }
    if (showSleepTimer) {
        AlertDialog(
            onDismissRequest = { showSleepTimer = false },
            containerColor = Panel,
            title = { Text("Timer Tidur", color = Color.White) },
            text = {
                Column {
                    Text(
                        if (sleepTimerEndMs > 0L) "Timer sedang aktif. Pemutaran akan berhenti otomatis saat waktu habis."
                        else "Pilih durasi. Pemutaran akan berhenti otomatis saat waktu habis.",
                        color = MutedText, fontSize = 12.sp
                    )
                    Spacer(Modifier.height(10.dp))
                    listOf(15, 30, 45, 60).forEach { minutes ->
                        TextButton(onClick = {
                            sleepTimerEndMs = System.currentTimeMillis() + minutes * 60_000L
                            showSleepTimer = false
                        }) { Text("$minutes menit", color = Ice) }
                    }
                    if (sleepTimerEndMs > 0L) {
                        TextButton(onClick = { sleepTimerEndMs = 0L; showSleepTimer = false }) {
                            Text("Matikan timer", color = Color(0xFFFFA3A3))
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showSleepTimer = false }) { Text("Tutup", color = Ice) }
            }
        )
    }
    if (showLibrary) {
    Column(Modifier.fillMaxSize().background(shyntaxScreenBackdropBrush()).padding(horizontal = 14.dp, vertical = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.weight(1f).padding(end = 4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    ShyntaxBrandMark(size = 20.dp)
                    Spacer(Modifier.width(6.dp))
                    Text(
                        "SHYNTAX",
                        color = ShyntaxText,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Black,
                        letterSpacing = 0.8.sp,
                        maxLines = 1,
                        softWrap = false
                    )
                    Text(
                        " AUDIO",
                        color = Ice,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Black,
                        letterSpacing = 0.5.sp,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Text("MUSIC LIBRARY", color = MutedText, fontSize = 9.sp, letterSpacing = 1.3.sp, maxLines = 1)
            }
            IconButton(onClick = { showLibraryChoice = false }, modifier = Modifier.size(34.dp)) {
                Icon(Icons.Default.Album, "Kembali ke Now Playing", tint = Ice, modifier = Modifier.size(19.dp))
            }
            IconButton(onClick = { onShowAudioOutputSettings(true) }, modifier = Modifier.size(34.dp)) {
                Icon(Icons.Default.Headphones, "Pengaturan output audio", tint = Ice, modifier = Modifier.size(19.dp))
            }
            IconButton(onClick = { showSettings = true }, modifier = Modifier.size(34.dp)) {
                Icon(Icons.Default.Settings, "Pengaturan", tint = Ice, modifier = Modifier.size(19.dp))
            }
            Surface(
                color = PanelRaised,
                shape = RoundedCornerShape(50),
                border = androidx.compose.foundation.BorderStroke(1.dp, ShyntaxBorder)
            ) {
                Text(
                    "v${BuildConfig.VERSION_NAME}",
                    color = Ice,
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 4.dp),
                    fontSize = 9.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    softWrap = false
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(scanStatus, color = Color.LightGray, fontSize = 11.sp, modifier = Modifier.weight(1f), maxLines = 2)
            TextButton(onClick = onScan) { Icon(Icons.Default.Refresh, null, tint = Ice); Spacer(Modifier.width(4.dp)); Text("Pindai") }
        }
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = query, onValueChange = { query = it; groupFilter = null },
            modifier = Modifier.fillMaxWidth(), singleLine = true,
            placeholder = { Text("Cari lagu, album, atau artis…", color = Color.Gray) },
            leadingIcon = { Icon(Icons.Default.Search, null, tint = Ice) },
            trailingIcon = { if (query.isNotEmpty()) IconButton(onClick = { query = "" }) { Icon(Icons.Default.Close, "Hapus") } },
            shape = RoundedCornerShape(14.dp), colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = Ice, unfocusedBorderColor = Color(0xFF2A343E),
                focusedTextColor = Color.White, unfocusedTextColor = Color.White
            )
        )
        Spacer(Modifier.height(10.dp))
        if (tab != "Beranda") {
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp)
        ) {
            listOf("Lagu", "Album", "Artis", "Folder", "Riwayat").forEach {
                FilterChip(
                    selected = tab == it,
                    onClick = { tab = it; groupFilter = null; favoritesOnly = false; hierarchyPath = null; openPlaylist = null; pickingForPlaylist = false },
                    label = { Text(it) }
                )
            }
            FilterChip(
                selected = favoritesOnly,
                onClick = { favoritesOnly = !favoritesOnly; groupFilter = null },
                label = {
                    Icon(Icons.Default.Favorite, null, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Favorit")
                }
            )
        }
        }
        Spacer(Modifier.height(4.dp))
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Box {
                IconButton(onClick = { sortMenu = true }) { Icon(Icons.Default.Sort, "Urutkan", tint = Ice) }
                DropdownMenu(expanded = sortMenu, onDismissRequest = { sortMenu = false }) {
                    listOf("Judul A–Z", "Judul Z–A", "Artis", "Album", "Riwayat").forEach { option ->
                        DropdownMenuItem(text = { Text(option) }, onClick = { sortBy = option; sortMenu = false })
                    }
                }
            }
            IconButton(onClick = { onShowLyricsControls(true) }) {
                Icon(Icons.Default.Lyrics, "Lirik", tint = Ice)
            }
            IconButton(onClick = { eqInitialTab = 0; onShowEqualizer(true) }) {
                Icon(Icons.Default.Tune, "Equalizer", tint = Ice)
            }
            IconButton(onClick = { onShowVisualizer(true) }) {
                Icon(Icons.Default.GraphicEq, "Visualizer", tint = Ice)
            }
            IconButton(onClick = { onShowHiResDialog(true); onRefreshAudioInfo() }) {
                Icon(Icons.Default.Headphones, "Hi-Res dan output audio", tint = Ice)
            }
            IconButton(onClick = { onShowDsp(true) }) {
                Icon(Icons.Default.GraphicEq, "Advanced Audio DSP", tint = Ice)
            }
            IconButton(onClick = onImport) {
                Icon(Icons.Default.Add, "Tambah lagu", tint = Ice)
            }
        }
        Text(
            when {
                favoritesOnly -> "LAGU FAVORIT"
                tab == "Folder" && groupFilter != null -> selectedFolderName.uppercase()
                groupFilter != null -> groupFilter!!.uppercase()
                tab == "Riwayat" -> "TERAKHIR DIPUTAR"
                else -> when (tab) { "Album" -> "ALBUM"; "Artis" -> "ARTIS"; "Artis Album" -> "ARTIS ALBUM"; "Aliran" -> "ALIRAN"; "Tahun" -> "TAHUN"; "Komposer" -> "KOMPOSER"; "Folder" -> "FOLDER"; "Hirarki" -> "HIRARKI FOLDER"; "Daftar Putar" -> "DAFTAR PUTAR"; "Beranda" -> "PUSTAKA"; else -> "SEMUA LAGU" }
            },
            color = Ice, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.5.sp,
            modifier = Modifier.padding(top = 10.dp, bottom = 8.dp)
        )
        if (tab == "Beranda" && query.isBlank() && !favoritesOnly) {
            data class Category(val label: String, val icon: androidx.compose.ui.graphics.vector.ImageVector, val color: Color, val count: String, val action: () -> Unit)
            val categories = listOf(
                Category("Semua Lagu", Icons.Default.MusicNote, Color(0xFF5B8DEF), "${tracks.size} lagu") { tab = "Lagu"; groupFilter = null },
                Category("Folder", Icons.Default.Folder, Color(0xFF4C7DD9), "${tracks.map { it.folderPath }.distinct().size} folder") { tab = "Folder"; groupFilter = null },
                Category("Hirarki Folder", Icons.Default.AccountTree, Color(0xFF5B6EE1), "") { tab = "Hirarki"; hierarchyPath = null },
                Category("Album", Icons.Default.Album, Color(0xFF7A5FD0), "${tracks.map { it.album }.distinct().size} album") { tab = "Album"; groupFilter = null },
                Category("Artis", Icons.Default.Mic, Color(0xFF8E6BC8), "${tracks.map { it.artist }.distinct().size} artis") { tab = "Artis"; groupFilter = null },
                Category("Artis Album", Icons.Default.Person, Color(0xFF9A6BC0), "${tracks.map { it.albumArtist.ifBlank { "Tidak diketahui" } }.distinct().size} artis") { tab = "Artis Album"; groupFilter = null },
                Category("Aliran", Icons.Default.MusicNote, Color(0xFFB05A8A), "${tracks.map { it.genre.ifBlank { "Tidak diketahui" } }.distinct().size} aliran") { tab = "Aliran"; groupFilter = null },
                Category("Tahun", Icons.Default.DateRange, Color(0xFF3FA7A3), "${tracks.map { it.year.ifBlank { "Tidak diketahui" } }.distinct().size} tahun") { tab = "Tahun"; groupFilter = null },
                Category("Komposer", Icons.Default.LibraryMusic, Color(0xFF4CAF7D), "${tracks.map { it.composer.ifBlank { "Tidak diketahui" } }.distinct().size} komposer") { tab = "Komposer"; groupFilter = null },
                Category("Daftar Putar", Icons.Default.QueueMusic, Color(0xFFB08968), "${playlists.size} daftar") { tab = "Daftar Putar"; openPlaylist = null },
                Category("Favorit", Icons.Default.Favorite, Color(0xFFD95F6E), "${tracks.count { it.isFavorite }} lagu") { tab = "Lagu"; favoritesOnly = true; groupFilter = null },
                Category("Riwayat", Icons.Default.History, Color(0xFF607D8B), "") { tab = "Riwayat"; groupFilter = null }
            )
            LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                when (libraryDisplayState) {
                    LibraryDisplayState.LOADING -> item { LoadingLibrary() }
                    LibraryDisplayState.EMPTY -> item {
                        EmptyLibrary(onChooseMusicFolder = onChooseMusicFolder, onImport = onImport)
                    }
                    // With no songs yet the category list is all zeroes and dead ends,
                    // so the empty or loading state above stands alone until tracks land.
                    LibraryDisplayState.FILLED -> items(categories) { category ->
                        Row(
                            Modifier.fillMaxWidth().clickable { category.action() }.padding(vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(Modifier.size(46.dp).background(category.color, androidx.compose.foundation.shape.CircleShape), contentAlignment = Alignment.Center) {
                                Icon(category.icon, null, tint = Color.White, modifier = Modifier.size(24.dp))
                            }
                            Spacer(Modifier.width(16.dp))
                            Text(category.label, color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                            if (category.count.isNotBlank()) Text(category.count, color = MutedText, fontSize = 11.sp)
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
                        items(tracks, key = { it.uri.toString() }) { track ->
                            val added = playlists[currentPlaylist].orEmpty().contains(track.uri.toString())
                            Surface(color = Color(0xFF0A0D11), shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
                                Row(Modifier.padding(start = 8.dp, end = 2.dp, top = 7.dp, bottom = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                                    TrackArtwork(track.uri, Modifier.size(48.dp), refreshKey = coverRefreshNonce)
                                    Spacer(Modifier.width(11.dp))
                                    Column(Modifier.weight(1f)) {
                                        Text(track.title, color = Color.White, fontWeight = FontWeight.SemiBold, maxLines = 1)
                                        Text(track.artist, color = MutedText, fontSize = 11.sp, maxLines = 1)
                                    }
                                    IconButton(onClick = {
                                        if (!added) savePlaylists(playlists + (currentPlaylist to (playlists[currentPlaylist].orEmpty() + track.uri.toString())))
                                    }) { Icon(if (added) Icons.Default.Check else Icons.Default.Add, "Tambah ke daftar putar", tint = Ice) }
                                }
                            }
                        }
                        if (libraryDisplayState == LibraryDisplayState.LOADING) {
                            item { LoadingLibrary() }
                        } else if (tracks.isEmpty()) {
                            item { Text("Belum ada lagu di pustaka.", color = Color.LightGray, modifier = Modifier.padding(18.dp)) }
                        }
                    }
                }
            } else if (currentPlaylist != null) {
                val playlistTracks = playlists[currentPlaylist].orEmpty().mapNotNull { uriString -> tracks.firstOrNull { it.uri.toString() == uriString } }
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = { openPlaylist = null }) { Icon(Icons.Default.ArrowBack, null); Text("Daftar Putar") }
                        Spacer(Modifier.weight(1f))
                        TextButton(onClick = { pickingForPlaylist = true }) { Icon(Icons.Default.Add, null); Text("Tambah Lagu") }
                    }
                    LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(playlistTracks, key = { it.uri.toString() }) { track ->
                            Surface(color = Color(0xFF0A0D11), shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
                                Row(Modifier.padding(start = 8.dp, end = 2.dp, top = 7.dp, bottom = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                                    TrackArtwork(track.uri, Modifier.size(48.dp), refreshKey = coverRefreshNonce)
                                    Spacer(Modifier.width(11.dp))
                                    Column(Modifier.weight(1f).clickable {
                                        val idx = playlistTracks.indexOfFirst { it.uri == track.uri }
                                        if (idx >= 0) onPlayQueue(playlistTracks, idx)
                                    }.padding(vertical = 5.dp)) {
                                        Text(track.title, color = Color.White, fontWeight = FontWeight.SemiBold, maxLines = 1)
                                        Text("${track.artist}  •  ${formatDurationMs(track.durationMs)}", color = MutedText, fontSize = 11.sp, maxLines = 1)
                                    }
                                    IconButton(onClick = {
                                        savePlaylists(playlists + (currentPlaylist to playlists[currentPlaylist].orEmpty().filter { it != track.uri.toString() }))
                                    }) { Icon(Icons.Default.Close, "Keluarkan dari daftar putar", tint = Color.LightGray) }
                                }
                            }
                        }
                        if (playlistTracks.isEmpty()) item { Text("Daftar putar ini masih kosong. Ketuk Tambah Lagu untuk mengisinya.", color = Color.LightGray, modifier = Modifier.padding(18.dp)) }
                    }
                }
            } else {
                Column(Modifier.weight(1f)) {
                    TextButton(onClick = { tab = "Beranda" }) { Icon(Icons.Default.ArrowBack, null); Text("Kembali ke pustaka") }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = newPlaylistName, onValueChange = { newPlaylistName = it },
                            modifier = Modifier.weight(1f), singleLine = true,
                            placeholder = { Text("Nama daftar putar baru", color = Color.Gray) },
                            shape = RoundedCornerShape(12.dp),
                            colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = Ice, unfocusedBorderColor = Color(0xFF2A343E), focusedTextColor = Color.White, unfocusedTextColor = Color.White)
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
                            Surface(color = Color(0xFF0A0D11), shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
                                Row(Modifier.padding(start = 8.dp, end = 2.dp, top = 7.dp, bottom = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Box(Modifier.size(46.dp).background(Color(0xFFB08968), androidx.compose.foundation.shape.CircleShape), contentAlignment = Alignment.Center) {
                                        Icon(Icons.Default.QueueMusic, null, tint = Color.White, modifier = Modifier.size(24.dp))
                                    }
                                    Spacer(Modifier.width(11.dp))
                                    Column(Modifier.weight(1f).clickable { openPlaylist = name }.padding(vertical = 5.dp)) {
                                        Text(name, color = Color.White, fontWeight = FontWeight.SemiBold, maxLines = 1)
                                        Text("${uris.size} lagu", color = MutedText, fontSize = 11.sp)
                                    }
                                    IconButton(onClick = {
                                        val pts = uris.mapNotNull { u -> tracks.firstOrNull { it.uri.toString() == u } }
                                        if (pts.isNotEmpty()) onPlayQueue(pts, 0)
                                    }) { Icon(Icons.Default.PlayArrow, "Putar daftar putar", tint = Ice) }
                                    IconButton(onClick = { savePlaylists(playlists - name) }) { Icon(Icons.Default.Delete, "Hapus daftar putar", tint = Color.LightGray) }
                                }
                            }
                        }
                        if (playlists.isEmpty()) item { Text("Belum ada daftar putar. Buat yang pertama dengan kolom di atas.", color = Color.LightGray, modifier = Modifier.padding(18.dp)) }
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
                    Text(currentPath.substringAfterLast('/').ifBlank { "Folder" }, color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                }
                items(childFolders, key = { it.second }) { child ->
                    Surface(color = Color(0xFF0A0D11), shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
                        Row(Modifier.padding(10.dp).clickable { hierarchyPath = child.second }, verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.size(46.dp).background(Color(0xFF4C7DD9), androidx.compose.foundation.shape.CircleShape), contentAlignment = Alignment.Center) {
                                Icon(Icons.Default.Folder, null, tint = Color.White, modifier = Modifier.size(24.dp))
                            }
                            Spacer(Modifier.width(11.dp))
                            Column(Modifier.weight(1f)) {
                                Text(child.first, color = Color.White, fontWeight = FontWeight.SemiBold, maxLines = 1)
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
                            Text("Lihat ${directTracks.size} lagu di folder ini", color = Color.White, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
                if (childFolders.isEmpty() && directTracks.isEmpty()) item {
                    Text("Tidak ada folder di sini.", color = Color.LightGray, modifier = Modifier.padding(18.dp))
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
                            Surface(color = Color(0xFF10151C), shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.weight(1f).clickable { groupFilter = name }) {
                                Column(Modifier.padding(10.dp)) {
                                    val coverUri = groupTracks.firstOrNull()?.uri
                                    if (coverUri != null && tab == "Album") {
                                        TrackArtwork(coverUri, Modifier.fillMaxWidth().aspectRatio(1f), refreshKey = coverRefreshNonce)
                                    } else {
                                        Box(Modifier.fillMaxWidth().aspectRatio(1f).background(
                                            androidx.compose.ui.graphics.Brush.linearGradient(listOf(Color(0xFF14425C), Color(0xFF0A0D11), Color(0xFF123240))),
                                            RoundedCornerShape(10.dp)), contentAlignment = Alignment.Center) {
                                            Icon(when (tab) { "Folder" -> Icons.Default.Folder; "Aliran" -> Icons.Default.MusicNote; "Tahun" -> Icons.Default.DateRange; "Komposer" -> Icons.Default.LibraryMusic; else -> Icons.Default.Person }, null, tint = Ice, modifier = Modifier.size(48.dp))
                                        }
                                    }
                                    Spacer(Modifier.height(9.dp))
                                    Text(
                                        if (tab == "Folder") groupTracks.firstOrNull()?.folderName?.ifBlank { "Tidak diketahui" } ?: "Tidak diketahui" else name,
                                        color = Color.White, fontWeight = FontWeight.SemiBold, maxLines = 1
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
                    val positionInFolder = visibleTracks.indexOfFirst { it.value.uri == indexed.value.uri }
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
                items(visibleTracks, key = { it.value.uri.toString() }) { indexed ->
                    val track = indexed.value
                    val isActiveTrack = indexed.index == playingTrackIndex
                    Surface(color = if (isActiveTrack) PanelRaised else Color(0xFF0A0D11), shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
                        Row(Modifier.padding(start = 8.dp, end = 2.dp, top = 7.dp, bottom = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                            TrackArtwork(track.uri, Modifier.size(48.dp), refreshKey = coverRefreshNonce)
                            Spacer(Modifier.width(11.dp))
                            Column(Modifier.weight(1f).clickable { playIndexed(indexed) }.padding(vertical = 5.dp)) {
                                Text(track.title, color = if (isActiveTrack) Ice else Color.White, fontWeight = FontWeight.SemiBold, maxLines = 1)
                                Text("${track.artist}  •  ${formatDurationMs(track.durationMs)}", color = MutedText, fontSize = 11.sp, maxLines = 1)
                            }
                            if (isActiveTrack) {
                                Icon(Icons.Default.GraphicEq, "Sedang diputar", tint = Ice, modifier = Modifier.size(19.dp))
                                Spacer(Modifier.width(2.dp))
                            }
                            IconButton(onClick = { onFavorite(indexed.index) }) {
                                Icon(if (track.isFavorite) Icons.Default.Favorite else Icons.Default.FavoriteBorder, "Favorit", tint = if (track.isFavorite) Ice else Color.LightGray)
                            }
                            IconButton(onClick = { playIndexed(indexed) }) { Icon(Icons.Default.PlayArrow, "Putar", tint = Ice) }
                        }
                    }
                }
                if (visibleTracks.isEmpty()) item {
                    Text(if (tab == "Riwayat") "Belum ada riwayat pemutaran." else "Tidak ada lagu yang cocok.", color = Color.LightGray, modifier = Modifier.padding(18.dp))
                }
            }
        }
        Surface(color = Color(0xFF12181F), shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("SEDANG DIPUTAR", color = MutedText, fontSize = 9.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.2.sp)
                        Text(title, color = Color.White, fontWeight = FontWeight.SemiBold, maxLines = 1)
                    }
                    FilledIconButton(onClick = onPlayPause) {
                        Icon(if (playing) Icons.Default.Pause else Icons.Default.PlayArrow, "Putar/Jeda")
                    }
                }
                Slider(value = if (duration > 0) slider.coerceIn(0f, duration.toFloat()) else 0f,
                    onValueChange = { slider = it },
                    onValueChangeFinished = { onSeek(slider.toLong()) },
                    valueRange = 0f..(duration.coerceAtLeast(1L).toFloat()))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceAround, verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onToggleShuffle) {
                        Icon(Icons.Default.Shuffle, "Acak", tint = if (shuffleEnabled) Ice else Color.LightGray)
                    }
                    IconButton(onClick = onPrevious) { Icon(Icons.Default.SkipPrevious, "Sebelumnya", tint = Color.White) }
                    IconButton(onClick = onNext) { Icon(Icons.Default.SkipNext, "Berikutnya", tint = Color.White) }
                    IconButton(onClick = onCycleRepeat) {
                        Icon(if (repeatMode == Player.REPEAT_MODE_ONE) Icons.Default.RepeatOne else Icons.Default.Repeat,
                            "Ulang", tint = if (repeatMode != Player.REPEAT_MODE_OFF) Ice else Color.LightGray)
                    }
                }
            }
        }
        ShyntaxBottomBar(
            selected = "Pustaka",
            onPlayer = { showLibraryChoice = false },
            onLibrary = {},
            onLyrics = { onShowLyricsControls(true) },
            onAudio = { onShowAudioOutputSettings(true) }
        )
    }
    } else {
        val activeIndex = playingTrackIndex.takeIf { it in tracks.indices } ?: -1
        val activeTrack = tracks.getOrNull(activeIndex)
        var sliderNow by remember(position) { mutableFloatStateOf(position.toFloat()) }
        var dynamicBackground by remember { mutableStateOf(true) }
        fun timeLabel(ms: Long): String {
            val total = (ms.coerceAtLeast(0L) / 1000L).toInt()
            return "%02d:%02d".format(total / 60, total % 60)
        }
        val compactPlayerHeight = screenHeightDp < 820
        Box(Modifier.fillMaxSize().background(shyntaxScreenBackdropBrush())) {
            if (dynamicBackground && artwork != null) {
                Image(artwork.asImageBitmap(), null, Modifier.fillMaxSize().blur(42.dp), contentScale = ContentScale.Crop, alpha = 0.38f)
                Box(Modifier.fillMaxSize().background(ShyntaxArtworkScrim))
            }
            Column(Modifier.fillMaxSize()) {
                Column(
                    Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f).padding(end = 6.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                ShyntaxBrandMark(size = 22.dp)
                                Spacer(Modifier.width(7.dp))
                                Text("SHYNTAX", color = ShyntaxText, fontSize = 17.sp, fontWeight = FontWeight.Black, letterSpacing = 1.3.sp, maxLines = 1, softWrap = false)
                                Text(" AUDIO", color = Ice, fontSize = 17.sp, fontWeight = FontWeight.Black, letterSpacing = 0.9.sp, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                            }
                            Text("NOW PLAYING  •  HI-RES", color = MutedText, fontSize = 9.sp, letterSpacing = 1.2.sp, maxLines = 1)
                        }
                        IconButton(onClick = { dynamicBackground = !dynamicBackground }, modifier = Modifier.size(38.dp)) {
                            Icon(if (dynamicBackground) Icons.Default.ColorLens else Icons.Default.DarkMode, "Ganti tampilan latar", tint = Ice)
                        }
                        Box {
                            var menuExpanded by remember { mutableStateOf(false) }
                            IconButton(onClick = { menuExpanded = true }, modifier = Modifier.size(38.dp)) { Icon(Icons.Default.MoreVert, "Menu", tint = ShyntaxText) }
                            DropdownMenu(expanded = menuExpanded, onDismissRequest = { menuExpanded = false }) {
                                DropdownMenuItem(text = { Text("Pustaka Musik") }, onClick = { menuExpanded = false; showLibraryChoice = true })
                                DropdownMenuItem(text = { Text("Pengaturan Output Audio") }, onClick = { menuExpanded = false; onShowAudioOutputSettings(true) })
                                DropdownMenuItem(text = { Text("Visualizer") }, onClick = { menuExpanded = false; onShowVisualizer(true) })
                                DropdownMenuItem(text = { Text("Equalizer") }, onClick = { menuExpanded = false; onShowEqualizer(true) })
                                DropdownMenuItem(text = { Text("Analyzer Hi-Res") }, onClick = { menuExpanded = false; onShowHiResDialog(true); onRefreshAudioInfo() })
                                if (activeTrack != null) {
                                    DropdownMenuItem(
                                        text = { Text("Ganti Sampul Manual") },
                                        onClick = { menuExpanded = false; onPickManualCover() }
                                    )
                                    if (hasManualCover) {
                                        DropdownMenuItem(
                                            text = { Text("Hapus Sampul Manual") },
                                            onClick = { menuExpanded = false; onClearManualCover() }
                                        )
                                    }
                                }
                                DropdownMenuItem(text = { Text("Pengaturan") }, onClick = { menuExpanded = false; showSettings = true })
                            }
                        }
                    }
                    Spacer(Modifier.height(if (compactPlayerHeight) 6.dp else 10.dp))
                    Surface(
                        modifier = Modifier.fillMaxWidth(if (compactPlayerHeight) 0.40f else 0.54f).aspectRatio(1f),
                        shape = RoundedCornerShape(18.dp), color = PanelRaised, shadowElevation = 18.dp,
                        border = androidx.compose.foundation.BorderStroke(1.dp, Color.White.copy(alpha = 0.14f))
                    ) {
                        if (artwork != null) Image(artwork.asImageBitmap(), "Sampul album", Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                        else Box(Modifier.fillMaxSize().background(
                            androidx.compose.ui.graphics.Brush.linearGradient(listOf(Color(0xFF14425C), Color(0xFF0E1A24), Color(0xFF123240)))
                        ), contentAlignment = Alignment.Center) {
                            Icon(Icons.Default.MusicNote, null, tint = Ice, modifier = Modifier.size(if (compactPlayerHeight) 56.dp else 72.dp))
                        }
                    }
                    Spacer(Modifier.height(if (compactPlayerHeight) 6.dp else 10.dp))
                    // Visualizer menyatu di tab Putar, aktif otomatis dari
                    // PCM internal. Ketuk untuk fullscreen.
                    VisualizerPanel(
                        mode = visualizerMode, waveform = visualizerWave, fft = visualizerFft,
                        fps = visualizerFps, quality = visualizerQuality, status = visualizerStatus,
                        onMode = onVisualizerMode, onFps = onVisualizerFps, onQuality = onVisualizerQuality,
                        onFullscreen = { onShowVisualizer(true) },
                        canvasHeight = if (compactPlayerHeight) 82.dp else 118.dp
                    )
                    Spacer(Modifier.height(6.dp))
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(15.dp))
                            .background(shyntaxGlassCardBrush())
                            .border(1.dp, shyntaxGlassBorderBrush(), RoundedCornerShape(15.dp))
                    ) {
                        Row(Modifier.padding(horizontal = 14.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(activeTrack?.title ?: "Belum ada lagu", color = ShyntaxText, fontSize = if (compactPlayerHeight) 15.5.sp else 18.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(activeTrack?.artist ?: "Pilih lagu dari pustaka", color = MutedText, fontSize = 11.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            IconButton(onClick = { if (activeIndex in tracks.indices) onFavorite(activeIndex) }, modifier = Modifier.size(38.dp)) {
                                Icon(if (activeTrack?.isFavorite == true) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                                    "Favorit", tint = if (activeTrack?.isFavorite == true) Ice else MutedText)
                            }
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        listOf(
                            Triple("EQ", Icons.Default.Tune) { onShowEqualizer(true) },
                            Triple("DAFTAR", Icons.Default.QueueMusic) { showLibraryChoice = true },
                            Triple("LIRIK", Icons.Default.Lyrics) { onShowLyricsControls(true) },
                            Triple("TIMER", Icons.Default.Timer) { showSleepTimer = true },
                            Triple("VISUAL", Icons.Default.Waves) { onShowVisualizer(true) }
                        ).forEachIndexed { index, item ->
                            val active = (index == 0 && eqEnabled) || (index == 3 && sleepTimerEndMs > 0L)
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(shyntaxGlassCardBrush(highlighted = active))
                                    .border(1.dp, shyntaxGlassBorderBrush(highlighted = active), RoundedCornerShape(12.dp))
                                    .clickable { item.third() }
                                    .padding(horizontal = 2.dp, vertical = 6.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Icon(item.second, null, tint = if (active) Ice else MutedText, modifier = Modifier.size(15.dp))
                                    Text(
                                        item.first,
                                        color = if (active) Ice else ShyntaxText,
                                        fontSize = 8.5.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        softWrap = false,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }
                    Spacer(Modifier.height(4.dp))
                    Slider(
                        value = if (duration > 0) sliderNow.coerceIn(0f, duration.toFloat()) else 0f,
                        onValueChange = { sliderNow = it }, onValueChangeFinished = { onSeek(sliderNow.toLong()) },
                        valueRange = 0f..duration.coerceAtLeast(1L).toFloat(),
                        modifier = Modifier.height(32.dp),
                        colors = SliderDefaults.colors(thumbColor = ShyntaxText, activeTrackColor = Ice, inactiveTrackColor = ShyntaxInactiveTrack)
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Surface(color = PanelRaised.copy(alpha = 0.85f), shape = RoundedCornerShape(50)) {
                            Text(timeLabel(position), color = ShyntaxText, fontSize = 10.sp, modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp))
                        }
                        Surface(color = PanelRaised.copy(alpha = 0.85f), shape = RoundedCornerShape(50)) {
                            Text(timeLabel(duration), color = ShyntaxText, fontSize = 10.sp, modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp))
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                        TextButton(onClick = onSetAbStart, contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp), modifier = Modifier.height(28.dp)) {
                            Text(if (abRepeatStart == null) "A SET" else "A ${timeLabel(abRepeatStart!!)}", color = Ice, fontSize = 9.sp)
                        }
                        TextButton(onClick = onSetAbEnd, enabled = abRepeatStart != null && position > (abRepeatStart ?: Long.MAX_VALUE), contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp), modifier = Modifier.height(28.dp)) {
                            Text(if (abRepeatEnd == null) "B SET" else "B ${timeLabel(abRepeatEnd!!)}", color = Ice, fontSize = 9.sp)
                        }
                        TextButton(onClick = onClearAbRepeat, enabled = abRepeatStart != null || abRepeatEnd != null, contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp), modifier = Modifier.height(28.dp)) {
                            Text("RESET A–B", color = ShyntaxDanger, fontSize = 9.sp)
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = onToggleShuffle, modifier = Modifier.size(42.dp)) {
                            Icon(Icons.Default.Shuffle, "Acak", tint = if (shuffleEnabled) Ice else MutedText, modifier = Modifier.size(22.dp))
                        }
                        IconButton(onClick = onPrevious, modifier = Modifier.size(48.dp)) {
                            Icon(Icons.Default.SkipPrevious, "Sebelumnya", tint = ShyntaxText, modifier = Modifier.size(30.dp))
                        }
                        FilledIconButton(onClick = onPlayPause, modifier = Modifier.size(if (compactPlayerHeight) 60.dp else 70.dp),
                            colors = IconButtonDefaults.filledIconButtonColors(containerColor = ShyntaxPlayButton, contentColor = ShyntaxOnPlayButton)) {
                            Icon(if (playing) Icons.Default.Pause else Icons.Default.PlayArrow, "Putar/Jeda", modifier = Modifier.size(if (compactPlayerHeight) 34.dp else 38.dp))
                        }
                        IconButton(onClick = onNext, modifier = Modifier.size(48.dp)) {
                            Icon(Icons.Default.SkipNext, "Berikutnya", tint = ShyntaxText, modifier = Modifier.size(30.dp))
                        }
                        IconButton(onClick = onCycleRepeat, modifier = Modifier.size(42.dp)) {
                            Icon(if (repeatMode == Player.REPEAT_MODE_ONE) Icons.Default.RepeatOne else Icons.Default.Repeat,
                                "Ulang", tint = if (repeatMode != Player.REPEAT_MODE_OFF) Ice else MutedText, modifier = Modifier.size(22.dp))
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(shyntaxGlassCardBrush())
                            .border(1.dp, shyntaxGlassBorderBrush(), RoundedCornerShape(12.dp))
                    ) {
                        Row(Modifier.padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("SUMBER", color = MutedText, fontSize = 8.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                    Text(audioFileInfo.sampleRate?.let { "${it / 1000.0} kHz" } ?: "—", color = ShyntaxText, fontSize = 11.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                                    // Hi-Res: above 48 kHz, or a 24/32-bit PCM encoding.
                                    val hiRes = (audioFileInfo.sampleRate ?: 0) > 48000 || (audioFileInfo.pcmEncoding ?: -1) in listOf(4, 21, 22)
                                    if (hiRes) {
                                        Text("HI-RES", color = Ice, fontSize = 7.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp,
                                            modifier = Modifier.background(PanelRaised, RoundedCornerShape(4.dp)).padding(horizontal = 4.dp, vertical = 2.dp))
                                    }
                                }
                            }
                            Box(Modifier.width(1.dp).height(26.dp).background(ShyntaxBorder))
                            Column(Modifier.weight(1f).padding(start = 10.dp)) {
                                Text("OUTPUT", color = MutedText, fontSize = 8.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
                                Text(outputLabel, color = Ice, fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            IconButton(onClick = { onShowHiResDialog(true); onRefreshAudioInfo() }, modifier = Modifier.size(34.dp)) {
                                Icon(Icons.Default.Info, "Detail audio", tint = Ice, modifier = Modifier.size(18.dp))
                            }
                        }
                    }
                    Spacer(Modifier.height(4.dp))
                }
                ShyntaxBottomBar(
                    selected = "Pemutar",
                    onPlayer = {},
                    onLibrary = { showLibraryChoice = true },
                    onLyrics = { onShowLyricsControls(true) },
                    onAudio = { onShowAudioOutputSettings(true) }
                )
            }
        }
    }}



@Composable
private fun ShyntaxSettingsDialog(
    versionName: String,
    themeMode: ShyntaxThemeMode,
    onThemeModeChange: (ShyntaxThemeMode) -> Unit,
    onDismiss: () -> Unit,
    onOpenLibrary: () -> Unit,
    onSleepTimer: () -> Unit,
    onOpenEqualizer: () -> Unit,
    onOpenDsp: () -> Unit,
    onOpenVisualizer: () -> Unit,
    onOpenAudioOutput: () -> Unit,
    onOpenHiRes: () -> Unit,
    onOpenLyrics: () -> Unit,
    onScan: () -> Unit,
    onChooseMusicFolder: () -> Unit,
    onImport: () -> Unit,
    onOpenBackup: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Panel,
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("SHYNTAX", color = Ice, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 2.sp)
                Text("Pengaturan", color = ShyntaxText, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                Text("Pemutaran, audio, pustaka, dan cadangan", color = MutedText, fontSize = 11.sp)
            }
        },
        text = {
            Column(
                Modifier.fillMaxWidth().heightIn(max = 560.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                SettingsSection("TAMPILAN BLACK ICE BLUE") {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        listOf(
                            ShyntaxThemeMode.DARK to "Gelap",
                            ShyntaxThemeMode.LIGHT to "Terang",
                            ShyntaxThemeMode.AUTO to "Otomatis"
                        ).forEach { (mode, label) ->
                            val selected = themeMode == mode
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(if (selected) ShyntaxIce.copy(alpha = 0.22f) else ShyntaxPanelRaised)
                                    .border(1.dp, if (selected) ShyntaxIce else ShyntaxBorder, RoundedCornerShape(10.dp))
                                    .clickable { onThemeModeChange(mode) }
                                    .padding(vertical = 8.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    label,
                                    color = if (selected) ShyntaxIce else ShyntaxText,
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }
                    }
                }
                SettingsSection("PEMUTARAN") {
                    SettingsRow(Icons.Default.QueueMusic, "Pustaka & Daftar Putar", "Jelajahi lagu, album, artis, folder, dan riwayat", onOpenLibrary)
                    SettingsRow(Icons.Default.Timer, "Timer Tidur", "Hentikan pemutaran secara otomatis", onSleepTimer)
                }
                SettingsSection("AUDIO") {
                    SettingsRow(Icons.Default.Tune, "Equalizer", "EQ grafis 31 band, parametrik, dan preset", onOpenEqualizer)
                    SettingsRow(Icons.Default.GraphicEq, "DSP Lanjutan", "Bass, treble, stereo width, dan reverb", onOpenDsp)
                    SettingsRow(Icons.Default.Waves, "Visualizer", "Waveform, spektrum, sirkular, dan partikel", onOpenVisualizer)
                    SettingsRow(Icons.Default.Headphones, "Output Audio", "Driver, resampler, dan format sampel", onOpenAudioOutput)
                    SettingsRow(Icons.Default.Info, "Analyzer Hi-Res", "Info file, analisis PCM, perangkat output", onOpenHiRes)
                }
                SettingsSection("PUSTAKA") {
                    SettingsRow(Icons.Default.FolderOpen, "Pilih Folder Musik", "Tentukan folder dan subfolder yang boleh dipindai", onChooseMusicFolder)
                    SettingsRow(Icons.Default.Refresh, "Pindai Ulang", "Pindai ulang folder musik yang dipilih", onScan)
                    SettingsRow(Icons.Default.Add, "Tambah Lagu", "Impor file audio secara manual", onImport)
                }
                SettingsSection("LIRIK") {
                    SettingsRow(Icons.Default.Lyrics, "Lirik", "Tampilan lirik tersinkron layar penuh", onOpenLyrics)
                }
                SettingsSection("CADANGAN") {
                    SettingsRow(Icons.Default.Settings, "Backup & Pemulihan", "Ekspor dan impor pengaturan (ZIP)", onOpenBackup)
                }
                SettingsSection("TENTANG") {
                    Surface(color = PanelRaised, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
                        Row(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.MusicNote, null, tint = Ice, modifier = Modifier.size(21.dp))
                            Spacer(Modifier.width(11.dp))
                            Column(Modifier.weight(1f)) {
                                Text("SHYNTAX AUDIO", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                                Text("Pemutar musik lokal berbasis Media3", color = MutedText, fontSize = 10.sp)
                            }
                            Text("v$versionName", color = Ice, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Tutup", color = Ice) } }
    )
}

@Composable
private fun SettingsSection(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
        Text(title, color = Ice, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.6.sp)
        content()
    }
}

@Composable
private fun SettingsRow(icon: ImageVector, title: String, subtitle: String, onClick: () -> Unit) {
    Surface(
        color = PanelRaised,
        shape = RoundedCornerShape(12.dp),
        border = androidx.compose.foundation.BorderStroke(1.dp, ShyntaxBorder),
        modifier = Modifier.fillMaxWidth().clickable { onClick() }
    ) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null, tint = Ice, modifier = Modifier.size(21.dp))
            Spacer(Modifier.width(11.dp))
            Column(Modifier.weight(1f)) {
                Text(title, color = ShyntaxText, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(subtitle, color = MutedText, fontSize = 10.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            Icon(Icons.Default.ChevronRight, null, tint = MutedText, modifier = Modifier.size(18.dp))
        }
    }
}

@Composable
private fun TrackArtwork(uri: Uri, modifier: Modifier = Modifier, refreshKey: Int = 0) {
    val context = LocalContext.current
    val bitmap by produceState<Bitmap?>(initialValue = null, key1 = uri, key2 = refreshKey) {
        value = withContext(Dispatchers.IO) {
            val manualBytes = ManualCoverStore.readCoverBytes(context, uri.toString())
            if (manualBytes != null && manualBytes.isNotEmpty()) {
                val manual = runCatching { BitmapFactory.decodeByteArray(manualBytes, 0, manualBytes.size) }.getOrNull()
                if (manual != null) return@withContext manual
            }
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(context, uri)
                retriever.embeddedPicture?.let { bytes ->
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                    val sampleSize = maxOf(1, maxOf(bounds.outWidth / 512, bounds.outHeight / 512))
                    val options = BitmapFactory.Options().apply { inSampleSize = sampleSize }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)?.also { artworkBitmapCache.put(uri.toString(), it) }
                }
            } catch (_: Exception) {
                null
            } finally {
                runCatching { retriever.release() }
            }
        }
    }
    Surface(modifier = modifier, color = Color(0xFF12181F), shape = RoundedCornerShape(9.dp)) {
        if (bitmap != null) {
            Image(bitmap!!.asImageBitmap(), contentDescription = "Sampul album", modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        } else {
            Box(Modifier.fillMaxSize().background(
                androidx.compose.ui.graphics.Brush.linearGradient(listOf(Color(0xFF14425C), Color(0xFF0A0D11)))
            ), contentAlignment = Alignment.Center) {
                Icon(Icons.Default.MusicNote, null, tint = Ice, modifier = Modifier.size(25.dp))
            }
        }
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
        contentColor = ShyntaxIce,
        tonalElevation = 8.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        val barColors = NavigationBarItemDefaults.colors(
            selectedIconColor = ShyntaxOnIce,
            selectedTextColor = ShyntaxIce,
            indicatorColor = ShyntaxIce,
            unselectedIconColor = ShyntaxMuted,
            unselectedTextColor = ShyntaxMuted
        )
        NavigationBarItem(
            selected = selected == "Pemutar",
            onClick = onPlayer,
            icon = { Icon(Icons.Default.Home, contentDescription = "Pemutar") },
            label = { Text("Putar", maxLines = 1, softWrap = false) },
            colors = barColors
        )
        NavigationBarItem(
            selected = selected == "Pustaka",
            onClick = onLibrary,
            icon = { Icon(Icons.Default.LibraryMusic, contentDescription = "Pustaka") },
            label = { Text("Pustaka", maxLines = 1, softWrap = false) },
            colors = barColors
        )
        NavigationBarItem(
            selected = selected == "Lirik",
            onClick = onLyrics,
            icon = { Icon(Icons.Default.Lyrics, contentDescription = "Lirik") },
            label = { Text("Lirik", maxLines = 1, softWrap = false) },
            colors = barColors
        )
        NavigationBarItem(
            selected = selected == "Audio",
            onClick = onAudio,
            icon = { Icon(Icons.Default.GraphicEq, contentDescription = "Audio") },
            label = { Text("Audio", maxLines = 1, softWrap = false) },
            colors = barColors
        )
    }
}
