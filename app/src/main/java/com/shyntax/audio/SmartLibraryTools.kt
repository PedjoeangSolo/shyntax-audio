package com.shyntax.audio

import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.json.JSONObject
import java.util.Locale

// =============================================================================
// 1. Hierarchical Folder Browser & Folder Blacklist Filter
// =============================================================================

data class FolderTreeEntry(
    val name: String,
    val fullPath: String,
    val trackCount: Int,
    val losslessCount: Int,
    val isExcluded: Boolean
)

object FolderBlacklistStore {
    const val PREFS = "shyntax_folder_filter"
    private const val KEY_EXCLUDED = "excluded_folders"

    val QUICK_PRESETS = listOf(
        "WhatsApp Audio",
        "WhatsApp Voice Notes",
        "Recordings",
        "Ringtones",
        "Notifications",
        "Alarms"
    )

    fun loadExcluded(context: Context): Set<String> {
        val raw = (context.applicationContext ?: context)
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getStringSet(KEY_EXCLUDED, emptySet())
            .orEmpty()
        return raw.map { normalizeFolderPath(it) }.filter { it.isNotEmpty() }.toSet()
    }

    fun saveExcluded(context: Context, excluded: Set<String>) {
        val clean = excluded.map { normalizeFolderPath(it) }.filter { it.isNotEmpty() }.toSet()
        (context.applicationContext ?: context)
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putStringSet(KEY_EXCLUDED, clean)
            .apply()
    }

    fun normalizeFolderPath(raw: String): String =
        raw.replace('\\', '/').trim().trim('/').lowercase(Locale.US)

    fun isPathExcluded(folderPath: String, excludedRules: Set<String>): Boolean {
        if (excludedRules.isEmpty()) return false
        val normalized = normalizeFolderPath(folderPath)
        if (normalized.isEmpty()) return false
        val segments = normalized.split('/')
        return excludedRules.any { rule ->
            val r = normalizeFolderPath(rule)
            if (r.isEmpty()) false
            else if (r.contains('/')) {
                normalized == r || normalized.startsWith("$r/") || normalized.contains("/$r/") || normalized.endsWith("/$r")
            } else {
                segments.any { it == r }
            }
        }
    }
}

object FolderTreeBuilder {
    fun normalizeDisplayPath(raw: String): String =
        raw.replace('\\', '/').trim().trim('/').ifEmpty { "Penyimpanan" }

    fun childFoldersAt(
        tracks: List<Track>,
        currentPath: String,
        excludedRules: Set<String>
    ): List<FolderTreeEntry> {
        val prefix = currentPath.trim().trim('/')
        val counts = LinkedHashMap<String, Pair<Int, Int>>() // fullPath -> (total, lossless)
        for (t in tracks) {
            val full = normalizeDisplayPath(t.folderPath.ifBlank { t.folderName })
            val relative = when {
                prefix.isEmpty() -> full
                full.equals(prefix, ignoreCase = true) -> continue
                full.startsWith("$prefix/", ignoreCase = true) -> full.substring(prefix.length + 1)
                else -> continue
            }
            val nextSeg = relative.substringBefore('/')
            if (nextSeg.isBlank()) continue
            val childPath = if (prefix.isEmpty()) nextSeg else "$prefix/$nextSeg"
            val prev = counts[childPath] ?: (0 to 0)
            val isLossless = SmartPlaylistEngine.isHiResOrLossless(t)
            counts[childPath] = (prev.first + 1) to (prev.second + if (isLossless) 1 else 0)
        }
        return counts.entries.map { (path, pair) ->
            FolderTreeEntry(
                name = path.substringAfterLast('/'),
                fullPath = path,
                trackCount = pair.first,
                losslessCount = pair.second,
                isExcluded = FolderBlacklistStore.isPathExcluded(path, excludedRules)
            )
        }.sortedBy { it.name.lowercase(Locale.US) }
    }

    fun directTracksAt(tracks: List<Track>, currentPath: String): List<Track> {
        val prefix = currentPath.trim().trim('/')
        if (prefix.isEmpty()) return emptyList()
        return tracks.filter {
            normalizeDisplayPath(it.folderPath.ifBlank { it.folderName }).equals(prefix, ignoreCase = true)
        }.sortedBy { it.title.lowercase(Locale.US) }
    }
}

// =============================================================================
// 2. Track Play Statistics, Star Ratings (0..5), and Smart Playlists
// =============================================================================

data class TrackPlayStat(
    val playCount: Int = 0,
    val totalListenMs: Long = 0L,
    val lastPlayedAtMs: Long = 0L,
    val addedAtMs: Long = 0L,
    val rating: Int = 0
) {
    fun sanitized(): TrackPlayStat = copy(
        playCount = playCount.coerceAtLeast(0),
        totalListenMs = totalListenMs.coerceAtLeast(0L),
        lastPlayedAtMs = lastPlayedAtMs.coerceAtLeast(0L),
        addedAtMs = addedAtMs.coerceAtLeast(0L),
        rating = rating.coerceIn(0, 5)
    )
}

object TrackStatsAndRatingsStore {
    const val PREFS = "shyntax_track_stats"
    private const val KEY_STATS_JSON = "stats_v1"

    fun loadAll(context: Context): Map<String, TrackPlayStat> {
        val raw = (context.applicationContext ?: context)
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_STATS_JSON, null)
            ?: return emptyMap()
        return decodeJson(raw)
    }

    fun saveAll(context: Context, stats: Map<String, TrackPlayStat>) {
        (context.applicationContext ?: context)
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_STATS_JSON, encodeJson(stats))
            .apply()
    }

    fun recordPlay(context: Context, uriKey: String, listenMs: Long = 0L, nowMs: Long = System.currentTimeMillis()): Map<String, TrackPlayStat> {
        val map = loadAll(context).toMutableMap()
        val prev = map[uriKey] ?: TrackPlayStat(addedAtMs = nowMs)
        map[uriKey] = prev.copy(
            playCount = prev.playCount + 1,
            totalListenMs = prev.totalListenMs + listenMs.coerceAtLeast(0L),
            lastPlayedAtMs = nowMs,
            addedAtMs = if (prev.addedAtMs > 0L) prev.addedAtMs else nowMs
        ).sanitized()
        saveAll(context, map)
        return map
    }

    fun setRating(context: Context, uriKey: String, rating: Int, nowMs: Long = System.currentTimeMillis()): Map<String, TrackPlayStat> {
        val map = loadAll(context).toMutableMap()
        val prev = map[uriKey] ?: TrackPlayStat(addedAtMs = nowMs)
        map[uriKey] = prev.copy(rating = rating.coerceIn(0, 5)).sanitized()
        saveAll(context, map)
        return map
    }

    fun encodeJson(stats: Map<String, TrackPlayStat>): String {
        val root = JSONObject()
        stats.entries.take(4000).forEach { (uri, s) ->
            val safe = s.sanitized()
            if (safe.playCount > 0 || safe.totalListenMs > 0L || safe.rating > 0 || safe.addedAtMs > 0L) {
                root.put(
                    uri,
                    JSONObject()
                        .put("c", safe.playCount)
                        .put("ms", safe.totalListenMs)
                        .put("lp", safe.lastPlayedAtMs)
                        .put("ad", safe.addedAtMs)
                        .put("r", safe.rating)
                )
            }
        }
        return root.toString()
    }

    fun decodeJson(raw: String?): Map<String, TrackPlayStat> {
        if (raw.isNullOrBlank()) return emptyMap()
        return runCatching {
            val root = JSONObject(raw)
            val result = LinkedHashMap<String, TrackPlayStat>()
            val keys = root.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val obj = root.optJSONObject(k) ?: continue
                result[k] = TrackPlayStat(
                    playCount = obj.optInt("c", 0),
                    totalListenMs = obj.optLong("ms", 0L),
                    lastPlayedAtMs = obj.optLong("lp", 0L),
                    addedAtMs = obj.optLong("ad", 0L),
                    rating = obj.optInt("r", 0)
                ).sanitized()
            }
            result
        }.getOrDefault(emptyMap())
    }
}

enum class SmartPlaylistKind(val label: String, val subtitle: String) {
    HIRES_LOSSLESS("Hi-Res / Lossless", "FLAC, WAV, ALAC, AIFF, DSD & folder Hi-Res"),
    MOST_PLAYED("Sering Diputar", "Diurutkan berdasarkan jumlah putar terbanyak"),
    RECENTLY_ADDED("Baru Ditambahkan", "Koleksi terbaru yang masuk ke pustaka"),
    TOP_RATED("Rating Tinggi (4–5★)", "Lagu pilihan berbintang 4 atau 5"),
    NEVER_PLAYED("Belum Pernah Diputar", "Temukan kembali lagu yang belum sempat didengar")
}

data class ListeningStatsSummary(
    val totalPlays: Int,
    val totalListenMinutes: Long,
    val ratedCount: Int,
    val losslessTrackCount: Int,
    val topArtists: List<Pair<String, Int>>,
    val topTracks: List<Pair<Track, Int>>
)

object SmartPlaylistEngine {
    private val losslessExtensions = listOf(".flac", ".wav", ".alac", ".aiff", ".aif", ".ape", ".wv", ".dsf", ".dff")

    fun isHiResOrLossless(track: Track): Boolean {
        val uriLower = runCatching { android.net.Uri.decode(track.uri.toString()) }
            .getOrDefault(track.uri.toString())
            .lowercase(Locale.US)
        val titleLower = track.title.lowercase(Locale.US)
        val folderLower = track.folderPath.lowercase(Locale.US)
        return losslessExtensions.any { ext -> uriLower.endsWith(ext) || uriLower.contains("$ext?") || titleLower.endsWith(ext) } ||
            folderLower.contains("flac") || folderLower.contains("hi-res") || folderLower.contains("hires") || folderLower.contains("lossless")
    }

    fun isHiResOrLosslessCached(track: CachedTrack): Boolean {
        val uriLower = track.uri.lowercase(Locale.US)
        val titleLower = track.title.lowercase(Locale.US)
        val folderLower = track.folderPath.lowercase(Locale.US)
        return losslessExtensions.any { ext -> uriLower.endsWith(ext) || uriLower.contains("$ext?") || titleLower.endsWith(ext) } ||
            folderLower.contains("flac") || folderLower.contains("hi-res") || folderLower.contains("hires") || folderLower.contains("lossless")
    }

    fun resolve(
        kind: SmartPlaylistKind,
        tracks: List<Track>,
        stats: Map<String, TrackPlayStat>,
        limit: Int = 100
    ): List<Track> {
        return when (kind) {
            SmartPlaylistKind.HIRES_LOSSLESS -> tracks.filter { isHiResOrLossless(it) }
                .sortedBy { it.title.lowercase(Locale.US) }
                .take(limit)
            SmartPlaylistKind.MOST_PLAYED -> tracks.mapNotNull { t ->
                val c = stats[t.uri.toString()]?.playCount ?: 0
                if (c > 0) t to c else null
            }.sortedByDescending { it.second }.map { it.first }.take(limit)
            SmartPlaylistKind.RECENTLY_ADDED -> tracks.sortedByDescending { t ->
                stats[t.uri.toString()]?.addedAtMs ?: 0L
            }.take(limit)
            SmartPlaylistKind.TOP_RATED -> tracks.filter { t ->
                (stats[t.uri.toString()]?.rating ?: 0) >= 4
            }.sortedByDescending { stats[it.uri.toString()]?.rating ?: 0 }.take(limit)
            SmartPlaylistKind.NEVER_PLAYED -> tracks.filter { t ->
                (stats[t.uri.toString()]?.playCount ?: 0) == 0
            }.take(limit)
        }
    }

    fun computeSummary(tracks: List<Track>, stats: Map<String, TrackPlayStat>): ListeningStatsSummary {
        var totalPlays = 0
        var totalMs = 0L
        var rated = 0
        val artistPlays = LinkedHashMap<String, Int>()
        val trackPlays = ArrayList<Pair<Track, Int>>()

        for (t in tracks) {
            val st = stats[t.uri.toString()] ?: continue
            totalPlays += st.playCount
            totalMs += if (st.totalListenMs > 0L) st.totalListenMs else st.playCount * t.durationMs
            if (st.rating > 0) rated++
            if (st.playCount > 0) {
                trackPlays.add(t to st.playCount)
                val artist = t.artist.ifBlank { MetadataPrecedence.UNKNOWN_ARTIST }
                artistPlays[artist] = (artistPlays[artist] ?: 0) + st.playCount
            }
        }
        return ListeningStatsSummary(
            totalPlays = totalPlays,
            totalListenMinutes = totalMs / 60_000L,
            ratedCount = rated,
            losslessTrackCount = tracks.count { isHiResOrLossless(it) },
            topArtists = artistPlays.entries.sortedByDescending { it.value }.take(5).map { it.key to it.value },
            topTracks = trackPlays.sortedByDescending { it.second }.take(5)
        )
    }
}

// =============================================================================
// 3. Modular Compose Dialogs (Smart Playlists + Stats + Folder Hierarchy/Filter)
// =============================================================================

@Composable
fun SmartPlaylistsAndStatsDialog(
    tracks: List<Track>,
    stats: Map<String, TrackPlayStat>,
    currentTrack: Track?,
    onPlayTrackList: (List<Track>, Int) -> Unit,
    onSetRating: (String, Int) -> Unit,
    onDismiss: () -> Unit
) {
    var activeTab by remember { mutableIntStateOf(0) } // 0 = Smart Playlists, 1 = Statistik
    var selectedKind by remember { mutableStateOf(SmartPlaylistKind.HIRES_LOSSLESS) }
    val resolvedTracks = remember(selectedKind, tracks, stats) {
        SmartPlaylistEngine.resolve(selectedKind, tracks, stats)
    }
    val summary = remember(tracks, stats) { SmartPlaylistEngine.computeSummary(tracks, stats) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = ShyntaxPanel,
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("PUSTAKA PINTAR", color = ShyntaxIce, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 2.sp)
                Text("Smart Playlist & Statistik", color = ShyntaxText, fontSize = 19.sp, fontWeight = FontWeight.Bold)
            }
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().heightIn(max = 480.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = activeTab == 0,
                        onClick = { activeTab = 0 },
                        label = { Text("Smart Playlist", fontSize = 12.sp) }
                    )
                    FilterChip(
                        selected = activeTab == 1,
                        onClick = { activeTab = 1 },
                        label = { Text("Statistik & Rating", fontSize = 12.sp) }
                    )
                }

                if (activeTab == 0) {
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        SmartPlaylistKind.entries.forEach { kind ->
                            FilterChip(
                                selected = selectedKind == kind,
                                onClick = { selectedKind = kind },
                                label = { Text(kind.label, fontSize = 11.sp, maxLines = 1) }
                            )
                        }
                    }
                    Text("${selectedKind.subtitle} (${resolvedTracks.size} lagu)", color = ShyntaxMuted, fontSize = 11.5.sp)
                    if (resolvedTracks.isEmpty()) {
                        Text("Belum ada lagu yang cocok untuk daftar ini.", color = ShyntaxMuted, fontSize = 12.5.sp)
                    } else {
                        LazyColumn(
                            modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            items(resolvedTracks.indices.toList()) { idx ->
                                val t = resolvedTracks[idx]
                                val st = stats[t.uri.toString()]
                                Surface(
                                    color = ShyntaxPanelRaised,
                                    shape = RoundedCornerShape(10.dp),
                                    border = BorderStroke(1.dp, ShyntaxBorder),
                                    modifier = Modifier.fillMaxWidth().clickable {
                                        onPlayTrackList(resolvedTracks, idx)
                                        onDismiss()
                                    }
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Icon(Icons.Default.PlayArrow, null, tint = ShyntaxIce, modifier = Modifier.size(18.dp))
                                        Spacer(Modifier.width(8.dp))
                                        Column(Modifier.weight(1f)) {
                                            Text(t.title, color = ShyntaxText, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            Text(
                                                "${t.artist} • ${st?.playCount ?: 0}× putar" +
                                                    if ((st?.rating ?: 0) > 0) " • ${"★".repeat(st!!.rating)}" else "",
                                                color = ShyntaxMuted,
                                                fontSize = 11.sp,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                } else {
                    Surface(
                        color = ShyntaxPanelRaised,
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, ShyntaxBorder),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            ShyntaxSectionHeader("Ringkasan Mendengar")
                            val hours = summary.totalListenMinutes / 60L
                            val mins = summary.totalListenMinutes % 60L
                            ShyntaxInfoRow("Total pemutaran", "${summary.totalPlays} kali", valueColor = ShyntaxIce)
                            ShyntaxInfoRow("Estimasi waktu dengar", "${hours} jam ${mins} menit")
                            ShyntaxInfoRow("Koleksi Hi-Res / Lossless", "${summary.losslessTrackCount} dari ${tracks.size} lagu")
                            ShyntaxInfoRow("Lagu diberi rating", "${summary.ratedCount} lagu")
                        }
                    }
                    if (currentTrack != null) {
                        val currentUri = currentTrack.uri.toString()
                        val currentRating = stats[currentUri]?.rating ?: 0
                        Surface(
                            color = ShyntaxPanelRaised,
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, ShyntaxBorder),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                ShyntaxSectionHeader("Beri Rating Lagu Aktif")
                                Text(currentTrack.title, color = ShyntaxText, fontSize = 12.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                    for (star in 1..5) {
                                        IconButton(
                                            onClick = { onSetRating(currentUri, if (currentRating == star) 0 else star) },
                                            modifier = Modifier.size(34.dp)
                                        ) {
                                            Icon(
                                                Icons.Default.Star,
                                                contentDescription = "$star bintang",
                                                tint = if (star <= currentRating) ShyntaxIce else ShyntaxMuted.copy(alpha = 0.4f)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (summary.topArtists.isNotEmpty()) {
                        ShyntaxSectionHeader("Artis Teratas")
                        summary.topArtists.forEachIndexed { i, (artist, count) ->
                            ShyntaxInfoRow("${i + 1}. $artist", "$count× putar", valueColor = ShyntaxIce)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Tutup", color = ShyntaxIce) } }
    )
}

@Composable
fun FolderBrowserAndFilterDialog(
    allTracks: List<Track>,
    excludedRules: Set<String>,
    onUpdateExcludedRules: (Set<String>) -> Unit,
    onPlayTrack: (Track, List<Track>) -> Unit,
    onDismiss: () -> Unit
) {
    var currentPath by remember { mutableStateOf("") }
    var activeTab by remember { mutableIntStateOf(0) } // 0 = Jelajah Folder, 1 = Filter / Kecualikan
    val subFolders = remember(allTracks, currentPath, excludedRules) {
        FolderTreeBuilder.childFoldersAt(allTracks, currentPath, excludedRules)
    }
    val directTracks = remember(allTracks, currentPath) {
        FolderTreeBuilder.directTracksAt(allTracks, currentPath)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = ShyntaxPanel,
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("FOLDER BERTINGKAT", color = ShyntaxIce, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 2.sp)
                Text("Browser & Filter Folder", color = ShyntaxText, fontSize = 19.sp, fontWeight = FontWeight.Bold)
            }
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().heightIn(max = 480.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = activeTab == 0,
                        onClick = { activeTab = 0 },
                        label = { Text("Hierarki Folder", fontSize = 12.sp) }
                    )
                    FilterChip(
                        selected = activeTab == 1,
                        onClick = { activeTab = 1 },
                        label = { Text("Kecualikan (${excludedRules.size})", fontSize = 12.sp) }
                    )
                }

                if (activeTab == 0) {
                    if (currentPath.isNotEmpty()) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            IconButton(
                                onClick = {
                                    currentPath = if (currentPath.contains('/')) currentPath.substringBeforeLast('/') else ""
                                },
                                modifier = Modifier.size(32.dp)
                            ) {
                                Icon(Icons.Default.ArrowBack, "Naik folder", tint = ShyntaxIce)
                            }
                            Text("/$currentPath", color = ShyntaxIce, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    LazyColumn(
                        modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        items(subFolders, key = { it.fullPath }) { folder ->
                            Surface(
                                color = ShyntaxPanelRaised,
                                shape = RoundedCornerShape(10.dp),
                                border = BorderStroke(1.dp, if (folder.isExcluded) ShyntaxWarning.copy(alpha = 0.5f) else ShyntaxBorder),
                                modifier = Modifier.fillMaxWidth().clickable { currentPath = folder.fullPath }
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(Icons.Default.Folder, null, tint = if (folder.isExcluded) ShyntaxWarning else ShyntaxIce)
                                    Spacer(Modifier.width(8.dp))
                                    Column(Modifier.weight(1f)) {
                                        Text(folder.name, color = ShyntaxText, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        Text(
                                            "${folder.trackCount} lagu" +
                                                (if (folder.losslessCount > 0) " • ${folder.losslessCount} lossless" else "") +
                                                (if (folder.isExcluded) " • Dikecualikan" else ""),
                                            color = if (folder.isExcluded) ShyntaxWarning else ShyntaxMuted,
                                            fontSize = 11.sp
                                        )
                                    }
                                    IconButton(
                                        onClick = {
                                            val key = FolderBlacklistStore.normalizeFolderPath(folder.fullPath)
                                            val next = excludedRules.toMutableSet()
                                            if (folder.isExcluded) next.remove(key) else next.add(key)
                                            onUpdateExcludedRules(next)
                                        },
                                        modifier = Modifier.size(32.dp)
                                    ) {
                                        Icon(
                                            Icons.Default.Block,
                                            contentDescription = "Kecualikan folder",
                                            tint = if (folder.isExcluded) ShyntaxWarning else ShyntaxMuted
                                        )
                                    }
                                }
                            }
                        }
                        if (directTracks.isNotEmpty()) {
                            item { HorizontalDivider(color = ShyntaxBorder) }
                            items(directTracks, key = { it.uri.toString() }) { t ->
                                Row(
                                    modifier = Modifier.fillMaxWidth()
                                        .clickable { onPlayTrack(t, directTracks); onDismiss() }
                                        .padding(horizontal = 6.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(Icons.Default.MusicNote, null, tint = ShyntaxIce, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(8.dp))
                                    Column(Modifier.weight(1f)) {
                                        Text(t.title, color = ShyntaxText, fontSize = 12.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        Text(t.artist, color = ShyntaxMuted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                            }
                        }
                    }
                } else {
                    Text(
                        "Sembunyikan folder non-musik (WhatsApp, rekaman suara, nada dering) dari tampilan pustaka utama.",
                        color = ShyntaxMuted,
                        fontSize = 12.sp
                    )
                    LazyColumn(
                        modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        items(FolderBlacklistStore.QUICK_PRESETS) { preset ->
                            val norm = FolderBlacklistStore.normalizeFolderPath(preset)
                            val checked = excludedRules.contains(norm)
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(preset, color = ShyntaxText, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                                Switch(
                                    checked = checked,
                                    onCheckedChange = { isChecked ->
                                        val next = excludedRules.toMutableSet()
                                        if (isChecked) next.add(norm) else next.remove(norm)
                                        onUpdateExcludedRules(next)
                                    }
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Selesai", color = ShyntaxIce) } }
    )
}
