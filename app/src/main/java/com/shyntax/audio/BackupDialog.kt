package com.shyntax.audio

import android.content.Context
import android.net.Uri
import androidx.compose.ui.unit.dp
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

object AppBackupManager {
    internal const val ENTRY = "shyntax-backup.json"
    internal const val LIBRARY_CACHE_ENTRY = LibraryCacheStore.CACHE_FILE_NAME
    internal const val SCHEMA_VERSION = 3
    private const val MAX_BACKUP_BYTES = 16 * 1024 * 1024

    internal val preferenceFiles = listOf(
        "shyntax_library",
        "shyntax_lyrics",
        "shyntax_playback",
        "shyntax_visualizer",
        "shyntax_dsp",
        "shyntax_eq",
        "shyntax_playlists",
        "shyntax_output",
        "shyntax_eq_custom_presets",
        // Theme choice. Backups made before it existed simply don't carry
        // the section, and restore skips what's missing, so an old backup
        // won't reset the theme King is using now.
        ShyntaxThemeSettings.PREFS,
        ShyntaxFeatureSettingsStore.PREFS,
        "shyntax_search",
        DeviceAudioProfileStore.PREFS,
        TrackStatsAndRatingsStore.PREFS,
        FolderBlacklistStore.PREFS,
        ProDspSettingsStore.PREFS,
        AAudioExclusiveSettingsStore.PREFS,
        GlobalEqController.PREFS,
        ScrobbleSettingsStore.PREFS,
        LockScreenControlStore.PREFS,
        MilkdropUxStore.PREFS,
        ScannedReplayGainStore.PREFS
    )

    private fun sha256Hex(bytes: ByteArray): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        return md.digest(bytes).joinToString("") { "%02x".format(java.util.Locale.US, it) }
    }

    private fun canonicalPrefsDigest(prefs: JSONObject): String {
        val sb = StringBuilder()
        val fileNames = mutableListOf<String>()
        val fnIter = prefs.keys()
        while (fnIter.hasNext()) fileNames.add(fnIter.next())
        fileNames.sort()
        for (fileName in fileNames) {
            sb.append(fileName).append('{')
            val obj = prefs.optJSONObject(fileName)
            if (obj != null) {
                val keys = mutableListOf<String>()
                val kIter = obj.keys()
                while (kIter.hasNext()) keys.add(kIter.next())
                keys.sort()
                for (key in keys) {
                    val item = obj.optJSONObject(key) ?: continue
                    val type = item.optString("type", "")
                    val canonicalVal = when (type) {
                        "boolean" -> item.optBoolean("value", false).toString()
                        "int", "long" -> item.optLong("value", 0L).toString()
                        "float" -> String.format(java.util.Locale.US, "%.6f", item.optDouble("value", 0.0))
                        "string" -> item.optString("value", "")
                        "string_set" -> {
                            val arr = item.optJSONArray("value")
                            val elems = mutableListOf<String>()
                            if (arr != null) {
                                for (i in 0 until arr.length()) {
                                    elems.add(arr.optString(i, ""))
                                }
                            }
                            elems.sort()
                            elems.joinToString("\u001f")
                        }
                        else -> item.opt("value")?.toString() ?: ""
                    }
                    sb.append(key).append('=').append(type).append(':').append(canonicalVal).append('\u001e')
                }
            }
            sb.append("}\n")
        }
        return sha256Hex(sb.toString().toByteArray(Charsets.UTF_8))
    }

    fun export(context: Context, uri: Uri): Result<Unit> = runCatching {
        val output = context.contentResolver.openOutputStream(uri)
            ?: error("Tidak dapat membuka lokasi penyimpanan.")
        output.use { stream ->
            exportToStream(context, stream).getOrThrow()
        }
    }

    internal fun exportToStream(context: Context, output: OutputStream): Result<Unit> = runCatching {
        val appContext = context.applicationContext ?: context
        val allPrefs = JSONObject()
        preferenceFiles.forEach { fileName ->
            val source = appContext.getSharedPreferences(fileName, Context.MODE_PRIVATE).all
            val values = JSONObject()
            source.forEach { (key, value) ->
                val encoded = when (value) {
                    is Boolean -> JSONObject().put("type", "boolean").put("value", value)
                    is Int -> JSONObject().put("type", "int").put("value", value)
                    is Long -> JSONObject().put("type", "long").put("value", value)
                    is Float -> if (value.isFinite()) {
                        JSONObject().put("type", "float").put("value", value.toDouble())
                    } else {
                        null
                    }
                    is String -> JSONObject().put("type", "string").put("value", value)
                    is Set<*> -> JSONObject().put("type", "string_set")
                        .put("value", JSONArray(value.filterIsInstance<String>().sorted()))
                    else -> null
                }
                if (encoded != null) values.put(key, encoded)
            }
            allPrefs.put(fileName, values)
        }

        val cacheFile = LibraryCacheStore.cacheFile(appContext)
        val cacheBytes: ByteArray? = if (cacheFile.isFile) {
            val rawText = cacheFile.readText(Charsets.UTF_8)
            when (LibraryCache.decode(rawText)) {
                is LibraryCacheReadResult.Loaded -> rawText.toByteArray(Charsets.UTF_8)
                else -> null
            }
        } else {
            null
        }

        val userPresetDir = MilkdropBundledPresets.userDir(appContext)
        val userPresets = userPresetDir.listFiles()
            ?.filter { it.isFile && MilkdropPresetStore.isMilkFileName(it.name) }
            ?.sortedBy { it.name }
            .orEmpty()

        val integrity = JSONObject()
            .put("algorithm", "SHA-256")
            .put("preferencesSha256", canonicalPrefsDigest(allPrefs))
        if (cacheBytes != null) {
            integrity.put("libraryCacheSha256", sha256Hex(cacheBytes))
        }
        val root = JSONObject()
            .put("app", "SHYNTAX AUDIO")
            .put("schemaVersion", SCHEMA_VERSION)
            .put("createdAt", System.currentTimeMillis())
            .put("integrity", integrity)
            .put("preferences", allPrefs)
        val prefsBytes = root.toString(2).toByteArray(Charsets.UTF_8)

        val totalSize = prefsBytes.size + (cacheBytes?.size ?: 0) +
            userPresets.sumOf { it.length().toInt() }
        require(totalSize <= MAX_BACKUP_BYTES) { "Ukuran data backup melebihi batas aman." }

        ZipOutputStream(output).use { zip ->
            zip.putNextEntry(ZipEntry(ENTRY))
            zip.write(prefsBytes)
            zip.closeEntry()
            if (cacheBytes != null) {
                zip.putNextEntry(ZipEntry(LIBRARY_CACHE_ENTRY))
                zip.write(cacheBytes)
                zip.closeEntry()
            }
            userPresets.forEach { preset ->
                zip.putNextEntry(ZipEntry("milkdrop-user-presets/${preset.name}"))
                zip.write(preset.readBytes())
                zip.closeEntry()
            }
        }
    }

    fun restore(context: Context, uri: Uri): Result<Unit> = runCatching {
        val input = context.contentResolver.openInputStream(uri)
            ?: error("Tidak dapat membaca file backup.")
        input.use { stream ->
            restoreFromStream(context, stream).getOrThrow()
        }
    }

    internal fun restoreFromStream(context: Context, input: InputStream): Result<Unit> = runCatching {
        val appContext = context.applicationContext ?: context
        var prefsEntryBytes: ByteArray? = null
        var cacheEntryBytes: ByteArray? = null
        val userPresetEntries = LinkedHashMap<String, ByteArray>()

        // Phase 1: Read and verify the entire ZIP stream before mutating any local state.
        ZipInputStream(input).use { zip ->
            var totalBytes = 0
            val buffer = ByteArray(8192)
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.isDirectory) {
                    zip.closeEntry()
                    continue
                }
                when (entry.name) {
                    ENTRY -> {
                        require(prefsEntryBytes == null) { "Backup rusak: entri $ENTRY duplikat." }
                        val (bytes, updatedTotal) = readEntryBounded(zip, buffer, totalBytes)
                        totalBytes = updatedTotal
                        prefsEntryBytes = bytes
                    }
                    LIBRARY_CACHE_ENTRY -> {
                        require(cacheEntryBytes == null) { "Backup rusak: entri $LIBRARY_CACHE_ENTRY duplikat." }
                        val (bytes, updatedTotal) = readEntryBounded(zip, buffer, totalBytes)
                        totalBytes = updatedTotal
                        cacheEntryBytes = bytes
                    }
                    else -> {
                        if (entry.name.startsWith("milkdrop-user-presets/")) {
                            val name = entry.name.substringAfterLast('/')
                            require(MilkdropPresetStore.isMilkFileName(name)) {
                                "Preset pengguna dalam backup tidak valid: $name"
                            }
                            val (bytes, updatedTotal) = readEntryBounded(zip, buffer, totalBytes)
                            totalBytes = updatedTotal
                            require(bytes.size.toLong() <= MilkdropPresetStore.MAX_PRESET_BYTES) {
                                "Preset pengguna dalam backup terlalu besar: $name"
                            }
                            userPresetEntries[name] = bytes
                            zip.closeEntry()
                            continue
                        }
                        // Drain unknown entries within the safety bound so a truncated archive still fails.
                        var count: Int
                        while (zip.read(buffer).also { count = it } >= 0) {
                            totalBytes += count
                            require(totalBytes <= MAX_BACKUP_BYTES) { "File backup terlalu besar." }
                        }
                    }
                }
                zip.closeEntry()
            }
        }

        val rawPrefsBytes = prefsEntryBytes ?: error("Isi backup SHYNTAX tidak ditemukan.")
        val root = JSONObject(rawPrefsBytes.toString(Charsets.UTF_8))
        require(root.optString("app") == "SHYNTAX AUDIO") { "File bukan backup SHYNTAX AUDIO." }
        val schemaVersion = root.optInt("schemaVersion", -1)
        require(schemaVersion in 1..SCHEMA_VERSION) { "Versi backup tidak didukung." }
        val prefs = root.opt("preferences") as? JSONObject
            ?: error("Data pengaturan tidak ditemukan.")

        // Verify SHA-256 integrity manifest when present (v3+ backups; legacy v1/v2 remain compatible).
        root.optJSONObject("integrity")?.let { integrity ->
            val expectedPrefsSha = integrity.optString("preferencesSha256", "").trim()
            if (expectedPrefsSha.isNotEmpty()) {
                val actualPrefsSha = canonicalPrefsDigest(prefs)
                require(actualPrefsSha.equals(expectedPrefsSha, ignoreCase = true)) {
                    "Verifikasi checksum SHA-256 pengaturan backup gagal (berkas rusak atau berubah)."
                }
            }
            val expectedCacheSha = integrity.optString("libraryCacheSha256", "").trim()
            if (expectedCacheSha.isNotEmpty()) {
                val actualCacheBytes = cacheEntryBytes
                    ?: error("Cache perpustakaan hilang padahal tercatat di manifest integritas backup.")
                val actualCacheSha = sha256Hex(actualCacheBytes)
                require(actualCacheSha.equals(expectedCacheSha, ignoreCase = true)) {
                    "Verifikasi checksum SHA-256 cache perpustakaan gagal."
                }
            }
        }

        // Phase 2: Validate every present preference file & cache JSON completely before writing.
        // Missing preference sections (e.g. old V1/V2 backups without newer prefs)
        // are intentionally skipped so existing local data is NOT wiped silently.
        val validated = LinkedHashMap<String, Map<String, Any>>()
        preferenceFiles.forEach { fileName ->
            if (!prefs.has(fileName)) return@forEach
            val values = prefs.opt(fileName) as? JSONObject
                ?: error("Data pengaturan $fileName rusak.")
            val map = LinkedHashMap<String, Any>()
            val keys = values.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val item = values.opt(key) as? JSONObject ?: error("Data pengaturan rusak.")
                val value: Any = when (item.optString("type")) {
                    "boolean" -> item.getBoolean("value")
                    "int" -> item.getInt("value")
                    "long" -> item.getLong("value")
                    "float" -> {
                        val d = item.getDouble("value")
                        require(d.isFinite()) { "Nilai float backup tidak valid." }
                        d.toFloat()
                    }
                    "string" -> item.getString("value")
                    "string_set" -> {
                        val array = item.getJSONArray("value")
                        buildSet { for (i in 0 until array.length()) add(array.getString(i)) }
                    }
                    else -> error("Tipe data backup tidak dikenal.")
                }
                map[key] = value
            }
            // A backup cannot grant consent to bypass volume on a different device.
            if (fileName == ResamplerSettingsStore.OUTPUT_PREFS) {
                map.remove(BitPerfectSettingsStore.KEY_BIT_PERFECT_USB)
                map.remove(BitPerfectSettingsStore.LEGACY_ENABLED)
                map.remove(BitPerfectSettingsStore.LEGACY_DSP)
            }
            validated[fileName] = map
        }

        val validatedCacheText: String? = cacheEntryBytes?.let { bytes ->
            val text = bytes.toString(Charsets.UTF_8)
            when (val decoded = LibraryCache.decode(text)) {
                is LibraryCacheReadResult.Loaded -> text
                is LibraryCacheReadResult.Corrupt ->
                    error("Cache perpustakaan dalam backup rusak: ${decoded.reason}")
                LibraryCacheReadResult.Missing ->
                    error("Cache perpustakaan dalam backup kosong.")
            }
        }

        // Phase 3: Snapshot existing state for rollback, then commit atomically.
        val prefBackups = LinkedHashMap<String, Map<String, Any?>>()
        validated.keys.forEach { fileName ->
            prefBackups[fileName] = HashMap(
                appContext.getSharedPreferences(fileName, Context.MODE_PRIVATE).all
            )
        }
        val cacheFile = LibraryCacheStore.cacheFile(appContext)
        val previousCacheExisted = cacheFile.exists()
        val previousCacheBytes = if (validatedCacheText != null && previousCacheExisted) {
            runCatching { cacheFile.readBytes() }.getOrNull()
        } else {
            null
        }

        val committedPrefs = ArrayList<String>()
        var wroteCache = false
        try {
            validated.forEach { (fileName, values) ->
                writePrefsBlocking(appContext, fileName, values)
                committedPrefs.add(fileName)
            }
            if (validatedCacheText != null) {
                LibraryCacheStore.writeTextAtomically(cacheFile, validatedCacheText)
                wroteCache = true
            }
            if (userPresetEntries.isNotEmpty()) {
                val userDir = MilkdropBundledPresets.userDir(appContext)
                userDir.mkdirs()
                userPresetEntries.forEach { (name, bytes) ->
                    java.io.File(userDir, name).writeBytes(bytes)
                }
            }
        } catch (t: Throwable) {
            // Roll back any already-committed state so partial failures never leave half-restored data.
            committedPrefs.forEach { fileName ->
                val prev = prefBackups[fileName]
                if (prev != null) {
                    runCatching { writePrefsBlocking(appContext, fileName, prev) }
                }
            }
            if (wroteCache) {
                runCatching {
                    if (previousCacheExisted && previousCacheBytes != null) {
                        LibraryCacheStore.writeTextAtomically(
                            cacheFile,
                            previousCacheBytes.toString(Charsets.UTF_8)
                        )
                    } else if (!previousCacheExisted) {
                        cacheFile.delete()
                    }
                }
            }
            throw t
        }

        // Phase 4: Synchronize restored audio/resampler settings with the live service bridge
        // so restored DSP, limiter, mode, and resampler configs take effect without requiring a
        // full service recreation (resampler rate/quality takes effect on next Media3 reconfigure).
        val restoredOutput = ResamplerSettingsStore.OUTPUT_PREFS in validated
        val restoredEffects = "shyntax_dsp" in validated || "shyntax_eq" in validated
        if (restoredEffects) {
            AudioEffectsBridge.dispatchSettings(AudioEffectSettingsStore.load(appContext))
            AudioEffectsBridge.dispatchLimiterEnabled(AudioEffectSettingsStore.loadLimiterEnabled(appContext))
        }
        if (restoredOutput || restoredEffects) {
            val playback = PlaybackSettings.load(appContext)
            if (restoredOutput) AudioEffectsBridge.dispatchResamplerSettings(playback.resampler)
            AudioEffectsBridge.dispatchDspMode(playback.dspMode)
        }
    }

    private fun readEntryBounded(
        zip: ZipInputStream,
        buffer: ByteArray,
        initialTotal: Int
    ): Pair<ByteArray, Int> {
        val out = ByteArrayOutputStream()
        var total = initialTotal
        while (true) {
            val count = zip.read(buffer)
            if (count < 0) break
            total += count
            require(total <= MAX_BACKUP_BYTES) { "File backup terlalu besar." }
            out.write(buffer, 0, count)
        }
        return out.toByteArray() to total
    }

    private fun writePrefsBlocking(
        context: Context,
        fileName: String,
        values: Map<String, Any?>
    ) {
        val editor = context.getSharedPreferences(fileName, Context.MODE_PRIVATE).edit().clear()
        values.forEach { (key, value) ->
            when (value) {
                is Boolean -> editor.putBoolean(key, value)
                is Int -> editor.putInt(key, value)
                is Long -> editor.putLong(key, value)
                is Float -> editor.putFloat(key, value)
                is String -> editor.putString(key, value)
                is Set<*> -> editor.putStringSet(key, value.filterIsInstance<String>().toSet())
            }
        }
        check(editor.commit()) { "Gagal menyimpan pengaturan $fileName." }
    }
}

@androidx.compose.runtime.Composable
fun BackupDialog(
    status: String,
    onExport: () -> Unit,
    onImport: () -> Unit,
    onDismiss: () -> Unit
) {
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = ShyntaxPanel,
        title = { androidx.compose.material3.Text("Backup & Pemulihan") },
        text = {
            androidx.compose.foundation.layout.Column(
                verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(10.dp)
            ) {
                androidx.compose.material3.Text(
                    "Simpan atau pulihkan pengaturan SHYNTAX AUDIO dalam satu file ZIP."
                )
                androidx.compose.material3.Text(
                    "Termasuk tema, EQ & preset kustom, DSP, output/resampler, tempo/pitch, visualizer, preset Milkdrop pengguna, playlist, cache perpustakaan, favorit, dan lirik. File musik tidak disalin."
                )
                androidx.compose.material3.Text(
                    "Pengaturan EQ/DSP langsung disinkronkan; perubahan resampler berlaku pada track berikutnya atau setelah membuka ulang aplikasi."
                )
                if (status.isNotBlank()) {
                    androidx.compose.material3.Text(status, color = ShyntaxIce)
                }
            }
        },
        confirmButton = {
            androidx.compose.material3.TextButton(onClick = onExport) {
                androidx.compose.material3.Text("Buat backup")
            }
        },
        dismissButton = {
            androidx.compose.foundation.layout.Row {
                androidx.compose.material3.TextButton(onClick = onImport) {
                    androidx.compose.material3.Text("Pulihkan")
                }
                androidx.compose.material3.TextButton(onClick = onDismiss) {
                    androidx.compose.material3.Text("Tutup")
                }
            }
        }
    )
}
