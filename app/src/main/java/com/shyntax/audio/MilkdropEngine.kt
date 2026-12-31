package com.shyntax.audio

import android.content.Context
import java.io.File

/**
 * Jembatan JNI ke libshyntax_milkdrop.so, yang menaut dinamis ke
 * libprojectM-4.so (projectM, LGPL-2.1, berkas .so terpisah yang bisa
 * diganti; lihat docs/THIRD_PARTY.md).
 *
 * Semua fungsi native hanya boleh dipanggil dari thread GL GLSurfaceView
 * dengan konteks GLES3 aktif. [MilkdropView] yang menegakkan itu.
 */
class MilkdropNative {
    external fun nativeCreate(): Long
    external fun nativeDestroy(handle: Long)
    external fun nativeSetWindowSize(handle: Long, width: Int, height: Int)
    external fun nativeLoadPresetFile(handle: Long, path: String, smooth: Boolean): Boolean
    external fun nativeRenderFrame(handle: Long)
    external fun nativeAddPcmFloat(handle: Long, samples: FloatArray)
    external fun nativeSetFps(handle: Long, fps: Int)
    external fun nativeSetPresetDuration(handle: Long, seconds: Double)

    companion object {
        /**
         * Muat library native sekali, aman gagal: ABI tanpa .so atau .so
         * rusak menghasilkan false dan UI menampilkan keadaan tidak
         * tersedia yang jujur, bukan crash.
         */
        val available: Boolean by lazy {
            try {
                System.loadLibrary("shyntax_milkdrop")
                true
            } catch (error: UnsatisfiedLinkError) {
                false
            } catch (error: SecurityException) {
                false
            }
        }
    }
}

/**
 * Mesin Milkdrop satu instance projectM. Hanya disentuh dari thread GL.
 * [available] false berarti library native tidak bisa dimuat di perangkat
 * ini; semua operasi jadi no-op dan pemanggil menampilkan pesan jujur.
 */
class MilkdropEngine {
    private val native = MilkdropNative()
    private var handle: Long = 0L

    val available: Boolean get() = MilkdropNative.available
    val created: Boolean get() = handle != 0L

    /** Buat instance projectM; false bila native tidak tersedia/gagal. */
    fun create(): Boolean {
        if (!available) return false
        if (handle != 0L) return true
        handle = try {
            native.nativeCreate()
        } catch (error: UnsatisfiedLinkError) {
            0L
        }
        return handle != 0L
    }

    fun destroy() {
        if (handle != 0L) {
            native.nativeDestroy(handle)
            handle = 0L
        }
    }

    fun setWindowSize(width: Int, height: Int) {
        if (handle != 0L) native.nativeSetWindowSize(handle, width, height)
    }

    /**
     * Muat preset .milk; false bila berkas hilang/rusak. Preset sebelumnya
     * tetap jalan (jaminan projectM), jadi kegagalan tidak mengosongkan layar.
     */
    fun loadPresetFile(file: File, smooth: Boolean = true): Boolean {
        if (handle == 0L || !file.isFile) return false
        return try {
            native.nativeLoadPresetFile(handle, file.absolutePath, smooth)
        } catch (error: UnsatisfiedLinkError) {
            false
        }
    }

    fun addPcmFloat(samples: FloatArray) {
        if (handle != 0L && samples.isNotEmpty()) native.nativeAddPcmFloat(handle, samples)
    }

    fun renderFrame() {
        if (handle != 0L) native.nativeRenderFrame(handle)
    }

    fun setFps(fps: Int) {
        if (handle != 0L) native.nativeSetFps(handle, fps.coerceIn(1, 240))
    }
}

/**
 * Jembatan PCM visualizer -> Milkdrop: snapshot mono terakhir dari
 * [PcmVisualizerFeed] (PCM internal sesudah DSP, tanpa izin mikrofon)
 * disalin ke array yang dikirim ke projectM tiap frame.
 */
object MilkdropPcmBridge {
    const val SAMPLE_COUNT = 512

    fun fillFromFeed(out: FloatArray, beatSensitivity: Float = 1.0f) {
        val count = minOf(out.size, SAMPLE_COUNT)
        PcmVisualizerFeed.snapshotInto(out, count)
        val gain = beatSensitivity.coerceIn(0.5f, 2.5f)
        if (kotlin.math.abs(gain - 1.0f) > 0.01f) {
            for (i in 0 until count) {
                out[i] = (out[i] * gain).coerceIn(-1f, 1f)
            }
        }
    }
}

/**
 * Ekstrak preset bawaan dari assets ke filesDir/milkdrop/presets saat
 * pertama dipakai (projectM memuat preset dari path berkas). Idempoten:
 * berkas yang sudah ada dengan ukuran sama tidak ditulis ulang.
 */
object MilkdropBundledPresets {
    private const val ASSET_DIR = "milkdrop"
    private const val INDEX_ASSET = "$ASSET_DIR/presets.txt"
    private const val PRESET_ASSET_DIR = "$ASSET_DIR/presets"

    fun extractedDir(context: Context): File = File(context.filesDir, "milkdrop/presets")
    fun userDir(context: Context): File = File(context.filesDir, "milkdrop/user")

    /** Daftar preset bawaan (belum tentu sudah diekstrak). */
    fun list(context: Context): List<MilkdropPreset> {
        val indexText = try {
            context.assets.open(INDEX_ASSET).bufferedReader().use { it.readText() }
        } catch (error: Exception) {
            return emptyList()
        }
        return MilkdropPresetStore.parseBundledIndex(indexText, extractedDir(context))
    }

    /** Ekstrak semua preset bawaan; mengembalikan daftar yang berkasnya siap. */
    fun extract(context: Context): List<MilkdropPreset> {
        val presets = list(context)
        val dir = extractedDir(context)
        dir.mkdirs()
        // Assets .milk terkompresi di APK sehingga openFd tidak bisa dipakai
        // untuk cek ukuran; stempel dari isi indeks menandai ekstraksi yang
        // sudah sesuai versi aplikasi ini.
        val stampFile = File(dir, ".extracted-stamp")
        val stamp = presets.joinToString("|") { it.fileName }.hashCode().toString()
        val upToDate = stampFile.isFile &&
            runCatching { stampFile.readText() }.getOrNull() == stamp
        val ready = presets.filter { preset ->
            try {
                if (!upToDate || !preset.file.isFile || preset.file.length() == 0L) {
                    context.assets.open("$PRESET_ASSET_DIR/${preset.fileName}").use { input ->
                        preset.file.outputStream().use { output -> input.copyTo(output) }
                    }
                }
                preset.file.isFile && preset.file.length() > 0L
            } catch (error: Exception) {
                false
            }
        }
        if (ready.size == presets.size) {
            runCatching { stampFile.writeText(stamp) }
        }
        return ready
    }
}
