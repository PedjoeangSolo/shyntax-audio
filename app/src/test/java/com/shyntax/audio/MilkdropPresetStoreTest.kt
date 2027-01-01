package com.shyntax.audio

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Tes preset Milkdrop: validasi impor .milk/.zip (ekstensi, ukuran,
 * zip-slip), persistensi daftar preset pengguna di folder, daftar bawaan,
 * navigasi prev/next/acak, dan jembatan PCM feed -> array projectM.
 */
class MilkdropPresetStoreTest {

    private lateinit var userDir: File

    @Before
    fun setUp() {
        userDir = Files.createTempDirectory("milkdrop-user").toFile()
        PcmVisualizerFeed.reset()
    }

    private fun milkBytes(size: Int = 128): ByteArray =
        ("MILKDROP_PRESET_VERSION=201\n" + "x".repeat(size)).toByteArray()

    private fun zipBytes(entries: List<Pair<String, ByteArray>>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            entries.forEach { (name, bytes) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    @Test
    fun bundledIndexListsAllFortyPresetsAndEveryFileExists() {
        // Daftar preset yang ditampilkan ke pengguna berasal dari indeks
        // ini; beta.5 memastikan tidak ada preset bawaan yang hilang
        // dari daftar (King hanya melihat 6 mode visual, bukan preset).
        val indexFile = File("src/main/assets/milkdrop/presets.txt")
        assertTrue("indeks preset tidak ketemu: ${indexFile.absolutePath}", indexFile.isFile)
        val presets = MilkdropPresetStore.parseBundledIndex(
            indexFile.readText(), userDir
        )
        assertEquals(40, presets.size)
        assertEquals(40, presets.map { it.id }.toSet().size)
        presets.forEach { preset ->
            assertFalse(preset.isUser)
            assertTrue(preset.displayName.isNotBlank())
            val asset = File("src/main/assets/milkdrop/presets", preset.fileName)
            assertTrue("berkas preset hilang: ${preset.fileName}", asset.isFile)
            assertTrue(asset.length() > 0L)
        }
        // Prev/next menjangkau seluruh daftar, bukan sebagian.
        var index = 0
        val visited = mutableSetOf<Int>()
        repeat(presets.size) {
            visited += index
            index = MilkdropPresetStore.nextIndex(index, presets.size)
        }
        assertEquals(presets.size, visited.size)
        assertEquals(0, index)
    }

    @Test
    fun importMilkAcceptsValidPresetAndPersistsInScan() {
        val result = MilkdropPresetStore.importMilkBytes("Geiss - Test.milk", milkBytes(), userDir)
        assertEquals(1, result.imported.size)
        assertTrue(result.imported[0].isUser)
        assertEquals("Saya", result.imported[0].category)
        assertEquals("user:Geiss - Test.milk", result.imported[0].id)

        // Bertahan sesudah aplikasi ditutup: pindai ulang folder yang sama.
        val scanned = MilkdropPresetStore.scanUserPresets(userDir)
        assertEquals(listOf("Geiss - Test.milk"), scanned.map { it.fileName })
        assertEquals(result.imported[0].id, scanned[0].id)
    }

    @Test
    fun importMilkRejectsWrongExtensionEmptyAndOversize() {
        assertTrue(
            MilkdropPresetStore.importMilkBytes("preset.txt", milkBytes(), userDir)
                .imported.isEmpty()
        )
        assertTrue(
            MilkdropPresetStore.importMilkBytes("kosong.milk", ByteArray(0), userDir)
                .imported.isEmpty()
        )
        val oversize = ByteArray((MilkdropPresetStore.MAX_PRESET_BYTES + 1).toInt()) { 65 }
        val result = MilkdropPresetStore.importMilkBytes("besar.milk", oversize, userDir)
        assertTrue(result.imported.isEmpty())
        assertTrue(result.message.contains("terlalu besar"))
        assertTrue(MilkdropPresetStore.scanUserPresets(userDir).isEmpty())
    }

    @Test
    fun importMilkStripsPathAndDoesNotOverwriteExisting() {
        val first = MilkdropPresetStore.importMilkBytes("../../jahat.milk", milkBytes(), userDir)
        assertEquals("jahat.milk", first.imported[0].fileName)
        assertEquals(userDir.canonicalFile, first.imported[0].file.parentFile?.canonicalFile)

        val second = MilkdropPresetStore.importMilkBytes("jahat.milk", milkBytes(256), userDir)
        assertEquals("jahat (2).milk", second.imported[0].fileName)
        assertEquals(2, MilkdropPresetStore.scanUserPresets(userDir).size)
    }

    @Test
    fun importZipImportsMilkEntriesAndSkipsOthers() {
        val zip = zipBytes(
            listOf(
                "satu.milk" to milkBytes(),
                "folder/dua.milk" to milkBytes(),
                "catatan.txt" to "halo".toByteArray(),
                "gambar.png" to milkBytes()
            )
        )
        val result = MilkdropPresetStore.importZip(ByteArrayInputStream(zip), userDir)
        assertEquals(2, result.imported.size)
        assertEquals(
            setOf("satu.milk", "dua.milk"),
            MilkdropPresetStore.scanUserPresets(userDir).map { it.fileName }.toSet()
        )
    }

    @Test
    fun importZipBlocksZipSlipAndOversizeEntries() {
        val oversize = ByteArray((MilkdropPresetStore.MAX_PRESET_BYTES + 1).toInt()) { 66 }
        val zip = zipBytes(
            listOf(
                "../keluar.milk" to milkBytes(),
                "..\\..\\keluar2.milk" to milkBytes(),
                "/absolut.milk" to milkBytes(),
                "besar.milk" to oversize,
                "aman.milk" to milkBytes()
            )
        )
        val result = MilkdropPresetStore.importZip(ByteArrayInputStream(zip), userDir)
        // Entri slip hanya boleh mendarat sebagai nama dasar di folder pengguna.
        result.imported.forEach { preset ->
            assertEquals(
                userDir.canonicalFile,
                preset.file.parentFile?.canonicalFile
            )
        }
        assertFalse(File(userDir.parentFile, "keluar.milk").exists())
        assertFalse(result.imported.any { it.fileName == "besar.milk" })
        assertTrue(result.imported.any { it.fileName == "aman.milk" })
        assertTrue(result.message.contains("ditolak"))
    }

    @Test
    fun importZipWithoutMilkReportsHonestly() {
        val zip = zipBytes(listOf("a.txt" to "x".toByteArray()))
        val result = MilkdropPresetStore.importZip(ByteArrayInputStream(zip), userDir)
        assertTrue(result.imported.isEmpty())
        assertTrue(result.message.contains("Tidak ada preset"))
    }

    @Test
    fun scanUserPresetsIgnoresNonMilkAndOversizeFiles() {
        File(userDir, "bagus.milk").writeBytes(milkBytes())
        File(userDir, "bukan.txt").writeBytes(milkBytes())
        File(userDir, "kosong.milk").writeBytes(ByteArray(0))
        val scanned = MilkdropPresetStore.scanUserPresets(userDir)
        assertEquals(listOf("bagus.milk"), scanned.map { it.fileName })
    }

    @Test
    fun bundledIndexParsesCategoriesAndSkipsBrokenLines() {
        val index = """
            Waveform${'\t'}Geiss - Liquid Beats.milk
            Fractal${'\t'}EVET - Approaching Singularity.milk
            baris rusak tanpa tab
            ${'\t'}tanpa-kategori.milk
            Sparkle${'\t'}bukan-preset.txt

        """.trimIndent()
        val presets = MilkdropPresetStore.parseBundledIndex(index, userDir)
        assertEquals(2, presets.size)
        assertEquals("Waveform", presets[0].category)
        assertFalse(presets[0].isUser)
        assertEquals("bundled:Geiss - Liquid Beats.milk", presets[0].id)
        assertEquals("Geiss - Liquid Beats", presets[0].displayName)
    }

    @Test
    fun bundledAssetsContainFortyPresetsAcrossCategories() {
        // Daftar bawaan yang benar-benar dikirim di assets harus utuh:
        // ±40 preset cream-of-the-crop dari kategori beragam.
        val assetsDir = listOf(
            File("src/main/assets/milkdrop"),
            File("app/src/main/assets/milkdrop")
        ).firstOrNull { it.isDirectory }
        if (assetsDir == null) return // unit test working dir differs; CI runs from app module
        val index = File(assetsDir, "presets.txt").readText()
        val presets = MilkdropPresetStore.parseBundledIndex(index, userDir)
        assertEquals(40, presets.size)
        assertTrue(presets.map { it.category }.distinct().size >= 8)
        presets.forEach { preset ->
            val asset = File(assetsDir, "presets/${preset.fileName}")
            assertTrue("preset bawaan hilang: ${preset.fileName}", asset.isFile)
            assertTrue(asset.length() in 1..MilkdropPresetStore.MAX_PRESET_BYTES)
            assertTrue(asset.readText(Charsets.ISO_8859_1).contains("MILKDROP_PRESET_VERSION"))
        }
        assertTrue(File(assetsDir, "LICENSE.md").isFile)
    }

    @Test
    fun navigationWrapsAndRandomAvoidsCurrent() {
        assertEquals(0, MilkdropPresetStore.nextIndex(2, 3))
        assertEquals(2, MilkdropPresetStore.previousIndex(0, 3))
        assertEquals(-1, MilkdropPresetStore.nextIndex(0, 0))
        assertEquals(0, MilkdropPresetStore.randomIndex(0, 1, Random(1)))
        repeat(50) {
            val pick = MilkdropPresetStore.randomIndex(1, 5, Random(it))
            assertTrue(pick in 0 until 5)
            assertNotEquals(1, pick)
        }
    }

    @Test
    fun indexOfIdFallsBackToFirstWhenSelectionGone() {
        val presets = listOf(
            MilkdropPreset("bundled:a.milk", "a.milk", "Waveform", false, File(userDir, "a.milk")),
            MilkdropPreset("user:b.milk", "b.milk", "Saya", true, File(userDir, "b.milk"))
        )
        assertEquals(1, MilkdropPresetStore.indexOfId(presets, "user:b.milk"))
        assertEquals(0, MilkdropPresetStore.indexOfId(presets, "user:sudah-dihapus.milk"))
        assertEquals(0, MilkdropPresetStore.indexOfId(presets, null))
        assertEquals(-1, MilkdropPresetStore.indexOfId(emptyList(), "user:b.milk"))
    }

    @Test
    fun validateAndSanitizeRejectBadNames() {
        assertNull(MilkdropPresetStore.validatePreset("ok.milk", 100))
        assertTrue(MilkdropPresetStore.validatePreset("ok.zip", 100) != null)
        assertEquals("preset.milk", MilkdropPresetStore.sanitizeFileName("a/b/preset.milk"))
        assertNull(MilkdropPresetStore.sanitizeFileName("../"))
        assertFalse(MilkdropPresetStore.isMilkFileName(".milk"))
        assertTrue(MilkdropPresetStore.isZipFileName("paket.ZIP"))
    }

    @Test
    fun pcmBridgeCopiesLatestFeedSamplesIntoSentArray() {
        repeat(600) { PcmVisualizerFeed.writeMono(it / 1000f) }
        val out = FloatArray(MilkdropPcmBridge.SAMPLE_COUNT)
        MilkdropPcmBridge.fillFromFeed(out)
        // 512 sampel terakhir dari 600 yang ditulis: 0.088 .. 0.599.
        assertEquals(0.088f, out.first(), 0.0001f)
        assertEquals(0.599f, out.last(), 0.0001f)
        out.forEach { assertTrue(it in -1f..1f) }
    }

    @Test
    fun pcmBridgeZeroPadsWhenFeedIsShort() {
        repeat(4) { PcmVisualizerFeed.writeMono(0.5f) }
        val out = FloatArray(8) { 9f }
        MilkdropPcmBridge.fillFromFeed(out)
        assertEquals(0f, out[0], 0.0001f)
        assertEquals(0.5f, out[7], 0.0001f)
    }
}
