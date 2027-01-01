package com.shyntax.audio

import android.content.Context
import java.io.File
import java.io.InputStream
import java.util.zip.ZipInputStream
import kotlin.random.Random

/**
 * Satu preset Milkdrop (.milk) yang bisa dipilih pengguna.
 *
 * [id] stabil untuk disimpan di prefs: "bundled:<nama berkas>" untuk preset
 * bawaan cream-of-the-crop, "user:<nama berkas>" untuk preset impor
 * pengguna. [file] adalah berkas .milk siap dimuat projectM (preset bawaan
 * diekstrak dari assets ke filesDir lebih dulu).
 */
data class MilkdropPreset(
    val id: String,
    val fileName: String,
    val category: String,
    val isUser: Boolean,
    val file: File
) {
    /** Nama tampil: nama berkas tanpa ekstensi, atribusi penulis tetap terbaca. */
    val displayName: String get() = fileName.removeSuffix(".milk").removeSuffix(".MILK")
}

/** Hasil impor preset pengguna: yang berhasil masuk + pesan jujur bila ada yang ditolak. */
data class MilkdropImportResult(
    val imported: List<MilkdropPreset>,
    val message: String
)

/**
 * Logika preset Milkdrop yang murni (tanpa Android): daftar bawaan, pindai
 * folder pengguna, validasi impor .milk/.zip, dan navigasi prev/next/acak.
 * Semua bisa dites di JVM dengan folder temp.
 */
object MilkdropPresetStore {
    const val MAX_PRESET_BYTES = 1_000_000L
    const val MAX_ZIP_ENTRIES = 100
    const val MAX_ZIP_TOTAL_BYTES = 20_000_000L
    const val MAX_USER_PRESETS = 500
    const val USER_CATEGORY = "Saya"

    fun bundledId(fileName: String): String = "bundled:$fileName"
    fun userId(fileName: String): String = "user:$fileName"

    /**
     * Parse daftar preset bawaan dari assets/milkdrop/presets.txt
     * (satu baris "Kategori<TAB>nama berkas.milk" per preset).
     * Baris rusak/kosong dilewati, bukan menggagalkan seluruh daftar.
     */
    fun parseBundledIndex(indexText: String, extractedDir: File): List<MilkdropPreset> =
        indexText.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .mapNotNull { line ->
                val parts = line.split('\t', limit = 2)
                if (parts.size != 2) return@mapNotNull null
                val category = parts[0].trim()
                val fileName = parts[1].trim()
                if (category.isEmpty() || !isMilkFileName(fileName)) return@mapNotNull null
                MilkdropPreset(
                    id = bundledId(fileName),
                    fileName = fileName,
                    category = category,
                    isUser = false,
                    file = File(extractedDir, fileName)
                )
            }
            .toList()

    /** Pindai folder preset pengguna; bertahan sesudah aplikasi ditutup. */
    fun scanUserPresets(userDir: File): List<MilkdropPreset> {
        val files = userDir.listFiles() ?: return emptyList()
        return files
            .filter { it.isFile && isMilkFileName(it.name) && it.length() in 1..MAX_PRESET_BYTES }
            .sortedBy { it.name.lowercase() }
            .map {
                MilkdropPreset(
                    id = userId(it.name),
                    fileName = it.name,
                    category = USER_CATEGORY,
                    isUser = true,
                    file = it
                )
            }
    }

    fun isMilkFileName(name: String): Boolean =
        name.lowercase().endsWith(".milk") && name.length > ".milk".length

    fun isZipFileName(name: String): Boolean = name.lowercase().endsWith(".zip")

    /**
     * Nama berkas aman untuk disimpan di folder preset: hanya nama dasarnya
     * (tanpa path), tanpa karakter kontrol/pemisah. Mengembalikan null bila
     * nama tidak menyisakan apa pun yang bisa dipakai.
     */
    fun sanitizeFileName(rawName: String): String? {
        val base = rawName.substringAfterLast('/').substringAfterLast('\\').trim()
        val cleaned = base.filter { it.code >= 32 && it !in "/\\:*?\"<>|" }
        if (cleaned.isBlank() || cleaned == "." || cleaned == "..") return null
        return cleaned.take(120)
    }

    /** Validasi satu preset sebelum ditulis; null berarti lolos. */
    fun validatePreset(fileName: String, sizeBytes: Long): String? = when {
        !isMilkFileName(fileName) -> "Bukan berkas preset .milk: $fileName"
        sizeBytes <= 0L -> "Berkas preset kosong: $fileName"
        sizeBytes > MAX_PRESET_BYTES ->
            "Preset terlalu besar (maks ${MAX_PRESET_BYTES / 1000} KB): $fileName"
        else -> null
    }

    /**
     * Impor satu berkas .milk dari [bytes] ke [userDir]. Nama yang sudah ada
     * diberi akhiran " (2)", " (3)", dst supaya preset lama tidak tertimpa
     * diam-diam.
     */
    fun importMilkBytes(rawName: String, bytes: ByteArray, userDir: File): MilkdropImportResult {
        val safeName = sanitizeFileName(rawName)
            ?: return MilkdropImportResult(emptyList(), "Nama berkas tidak valid: $rawName")
        validatePreset(safeName, bytes.size.toLong())?.let {
            return MilkdropImportResult(emptyList(), it)
        }
        if (scanUserPresets(userDir).size >= MAX_USER_PRESETS) {
            return MilkdropImportResult(
                emptyList(),
                "Preset saya sudah mencapai batas $MAX_USER_PRESETS; hapus dulu sebagian."
            )
        }
        val target = uniqueTarget(userDir, safeName)
        userDir.mkdirs()
        target.writeBytes(bytes)
        val preset = MilkdropPreset(userId(target.name), target.name, USER_CATEGORY, true, target)
        return MilkdropImportResult(listOf(preset), "Preset \"${preset.displayName}\" ditambahkan.")
    }

    /**
     * Impor .zip berisi preset .milk. Entri non-.milk dilewati, entri yang
     * mencoba keluar folder (zip-slip: "../", path absolut) ditolak, jumlah
     * entri dan total ukuran dibatasi. Sebagian berhasil tetap dilaporkan
     * apa adanya, tidak pura-pura semua masuk.
     */
    fun importZip(input: InputStream, userDir: File): MilkdropImportResult {
        userDir.mkdirs()
        val userRoot = userDir.canonicalFile
        val imported = mutableListOf<MilkdropPreset>()
        var rejected = 0
        var entries = 0
        var totalBytes = 0L
        val existingCount = scanUserPresets(userDir).size
        ZipInputStream(input.buffered()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                entries++
                if (entries > MAX_ZIP_ENTRIES) {
                    rejected++
                    break
                }
                if (entry.isDirectory) continue
                val safeName = sanitizeFileName(entry.name)
                if (safeName == null || !isMilkFileName(safeName)) {
                    if (entry.name.lowercase().endsWith(".milk")) rejected++
                    continue
                }
                // Zip-slip: nama sudah dibersihkan jadi nama dasar, tapi
                // pastikan target akhir benar-benar di dalam folder pengguna.
                val probe = File(userRoot, safeName).canonicalFile
                if (probe.parentFile != userRoot) {
                    rejected++
                    continue
                }
                if (existingCount + imported.size >= MAX_USER_PRESETS) {
                    rejected++
                    continue
                }
                val bytes = readEntryLimited(zip, MAX_PRESET_BYTES)
                if (bytes == null) {
                    rejected++
                    continue
                }
                totalBytes += bytes.size
                if (totalBytes > MAX_ZIP_TOTAL_BYTES) {
                    rejected++
                    break
                }
                val target = uniqueTarget(userDir, safeName)
                target.writeBytes(bytes)
                imported += MilkdropPreset(
                    userId(target.name), target.name, USER_CATEGORY, true, target
                )
            }
        }
        val message = when {
            imported.isEmpty() && rejected == 0 ->
                "Tidak ada preset .milk di dalam zip itu."
            imported.isEmpty() ->
                "Tidak ada preset yang bisa diimpor dari zip itu ($rejected ditolak)."
            rejected == 0 ->
                "${imported.size} preset ditambahkan dari zip."
            else ->
                "${imported.size} preset ditambahkan, $rejected ditolak (terlalu besar/bukan .milk/di luar batas)."
        }
        return MilkdropImportResult(imported, message)
    }

    /** Baca entri zip dengan batas keras; null bila melebihi [limit]. */
    private fun readEntryLimited(zip: ZipInputStream, limit: Long): ByteArray? {
        val buffer = ByteArray(8192)
        val out = java.io.ByteArrayOutputStream()
        var total = 0L
        while (true) {
            val read = zip.read(buffer)
            if (read < 0) break
            total += read
            if (total > limit) return null
            out.write(buffer, 0, read)
        }
        return if (total == 0L) null else out.toByteArray()
    }

    private fun uniqueTarget(dir: File, fileName: String): File {
        val first = File(dir, fileName)
        if (!first.exists()) return first
        val stem = fileName.removeSuffix(".milk").removeSuffix(".MILK")
        var n = 2
        while (true) {
            val candidate = File(dir, "$stem ($n).milk")
            if (!candidate.exists()) return candidate
            n++
        }
    }

    /** Indeks berikutnya (melingkar); -1 bila daftar kosong. */
    fun nextIndex(current: Int, size: Int): Int =
        if (size <= 0) -1 else (current + 1).mod(size)

    fun previousIndex(current: Int, size: Int): Int =
        if (size <= 0) -1 else (current - 1).mod(size)

    /** Indeks acak yang berbeda dari [current] bila ada pilihan lain. */
    fun randomIndex(current: Int, size: Int, random: Random = Random.Default): Int {
        if (size <= 0) return -1
        if (size == 1) return 0
        var pick = random.nextInt(size)
        if (pick == current) pick = (pick + 1) % size
        return pick
    }

    /** Indeks preset terpilih dari id tersimpan; 0 bila id tidak dikenal/hilang. */
    fun indexOfId(presets: List<MilkdropPreset>, id: String?): Int {
        if (presets.isEmpty()) return -1
        val index = presets.indexOfFirst { it.id == id }
        return if (index >= 0) index else 0
    }

    /**
     * Filter daftar preset Milkdrop berdasarkan kueri pencarian (nama/kategori)
     * dan filter favorit saja. Preset favorit selalu diurutkan lebih dulu saat
     * kueri kosong.
     */
    fun filterPresets(
        presets: List<MilkdropPreset>,
        query: String,
        favoritesOnly: Boolean,
        favoriteIds: Set<String>
    ): List<MilkdropPreset> {
        val needle = query.trim().lowercase()
        val matching = presets.filter { preset ->
            if (favoritesOnly && preset.id !in favoriteIds) return@filter false
            if (needle.isEmpty()) return@filter true
            preset.displayName.lowercase().contains(needle) ||
                preset.category.lowercase().contains(needle) ||
                (preset.isUser && "saya".contains(needle))
        }
        return if (favoritesOnly || favoriteIds.isEmpty()) {
            matching
        } else {
            matching.sortedByDescending { it.id in favoriteIds }
        }
    }
}

/**
 * Penyimpanan preferensi UX Milkdrop (favorit preset, kunci preset agar tidak
 * berganti otomatis, dan sensitivitas beat 0.5x..2.5x).
 */
object MilkdropUxStore {
    const val PREFS = "shyntax_milkdrop_ux"
    private const val KEY_FAVORITES = "favorite_preset_ids"
    private const val KEY_LOCKED = "preset_locked"
    private const val KEY_BEAT_SENSITIVITY = "beat_sensitivity"

    const val MIN_BEAT_SENSITIVITY = 0.5f
    const val MAX_BEAT_SENSITIVITY = 2.5f

    private fun prefs(context: Context) =
        (context.applicationContext ?: context).getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun loadFavorites(context: Context): Set<String> =
        prefs(context).getStringSet(KEY_FAVORITES, emptySet()).orEmpty().toSet()

    fun toggleFavorite(context: Context, presetId: String): Set<String> {
        val next = loadFavorites(context).toMutableSet()
        if (!next.add(presetId)) next.remove(presetId)
        prefs(context).edit().putStringSet(KEY_FAVORITES, next).apply()
        return next
    }

    fun isLocked(context: Context): Boolean =
        prefs(context).getBoolean(KEY_LOCKED, false)

    fun setLocked(context: Context, locked: Boolean) {
        prefs(context).edit().putBoolean(KEY_LOCKED, locked).apply()
    }

    fun loadBeatSensitivity(context: Context): Float =
        prefs(context).getFloat(KEY_BEAT_SENSITIVITY, 1.0f)
            .coerceIn(MIN_BEAT_SENSITIVITY, MAX_BEAT_SENSITIVITY)

    fun saveBeatSensitivity(context: Context, sensitivity: Float): Float {
        val clamped = sensitivity.coerceIn(MIN_BEAT_SENSITIVITY, MAX_BEAT_SENSITIVITY)
        prefs(context).edit().putFloat(KEY_BEAT_SENSITIVITY, clamped).apply()
        return clamped
    }
}

