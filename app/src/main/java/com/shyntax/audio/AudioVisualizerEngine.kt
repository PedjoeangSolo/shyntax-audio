package com.shyntax.audio

import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Ring buffer PCM mono internal untuk visualizer.
 *
 * Ditulis dari jalur audio (analyzer) tanpa alokasi, I/O, atau logging:
 * satu penulisan Float per frame ke array yang sudah dialokasikan.
 * Dibaca dari thread kerja visualizer sebagai snapshot; sobekan kecil
 * saat baca/tulis bersamaan tidak masalah untuk tampilan.
 *
 * Karena datanya PCM kita sendiri (sesudah DSP, sebelum AudioTrack),
 * visualizer tidak lagi memakai API Visualizer Android dan tidak
 * membutuhkan izin RECORD_AUDIO.
 */
object PcmVisualizerFeed {
    const val CAPACITY = 4096
    const val FFT_SIZE = 1024

    private val ring = FloatArray(CAPACITY)

    @Volatile
    private var writeCount: Long = 0L

    @Volatile
    var sampleRateHz: Int = 48_000

    /** Dipanggil dari jalur audio. Tanpa alokasi. */
    fun writeMono(sample: Float) {
        if (!sample.isFinite()) return
        ring[(writeCount % CAPACITY).toInt()] = sample.coerceIn(-1f, 1f)
        writeCount++
    }

    fun totalWritten(): Long = writeCount

    /**
     * Salin [size] sampel terakhir (urutan waktu) ke [out].
     * Bagian yang belum terisi dibiarkan nol di depan.
     */
    fun snapshotInto(out: FloatArray, size: Int = out.size) {
        val n = size.coerceIn(0, minOf(out.size, CAPACITY))
        val total = writeCount
        val available = minOf(total, n.toLong()).toInt()
        val pad = n - available
        for (i in 0 until pad) out[i] = 0f
        var pos = total - available
        for (i in 0 until available) {
            out[pad + i] = ring[(pos % CAPACITY).toInt()]
            pos++
        }
        for (i in n until out.size) out[i] = 0f
    }

    fun reset() {
        ring.fill(0f)
        writeCount = 0L
    }
}

/** FFT + pemetaan bin untuk visualizer & RTA overlay Equalizer. Murni, bisa dites di JVM. */
object PcmVisualizerMath {
    /**
     * Hitung [bins] nilai 0..1 dari [samples] (panjang pangkat dua,
     * mis. 1024) dengan jendela Hann dan pemetaan frekuensi logaritmik
     * supaya bass tidak menelan seluruh tampilan.
     */
    fun computeBins(samples: FloatArray, bins: Int, out: FloatArray = FloatArray(bins)): FloatArray {
        val n = samples.size
        require(n >= 16 && (n and (n - 1)) == 0) { "FFT size harus pangkat dua >= 16" }
        val count = bins.coerceIn(1, out.size)
        val real = DoubleArray(n)
        val imag = DoubleArray(n)
        for (i in 0 until n) {
            val window = 0.5 - 0.5 * cos(2.0 * PI * i / (n - 1))
            real[i] = samples[i].toDouble() * window
        }
        fft(real, imag)
        val half = n / 2
        for (b in 0 until count) {
            // Batas log antara bin FFT 1..half-1.
            val startF = expLerp(1.0, (half - 1).toDouble(), b.toDouble() / count)
            val endF = expLerp(1.0, (half - 1).toDouble(), (b + 1).toDouble() / count)
            val start = startF.toInt().coerceIn(1, half - 1)
            val end = endF.toInt().coerceIn(start + 1, half)
            var peak = 0.0
            for (k in start until end) {
                val mag = sqrt(real[k] * real[k] + imag[k] * imag[k]) * 4.0 / n
                if (mag > peak) peak = mag
            }
            // Kompresi lembut supaya bagian pelan tetap terlihat.
            out[b] = (sqrt(peak.coerceIn(0.0, 1.0))).toFloat().coerceIn(0f, 1f)
        }
        return out
    }

    /**
     * Computes a log-frequency Real-Time Analyzer (RTA) spectrum mapped 1:1 onto the
     * `20 Hz .. 20 kHz` logarithmic horizontal axis of [EqResponse] (`-72..0 dBFS -> 0f..1f`).
     */
    fun computeLogRtaCurve(
        samples: FloatArray,
        sampleRateHz: Int,
        points: Int = 48,
        out: FloatArray = FloatArray(points)
    ): FloatArray {
        val n = samples.size
        require(n >= 16 && (n and (n - 1)) == 0) { "FFT size harus pangkat dua >= 16" }
        val count = points.coerceIn(2, out.size)
        val fs = sampleRateHz.coerceIn(8_000, 384_000).toDouble()
        val real = DoubleArray(n)
        val imag = DoubleArray(n)
        for (i in 0 until n) {
            val window = 0.5 - 0.5 * cos(2.0 * PI * i / (n - 1))
            real[i] = samples[i].toDouble() * window
        }
        fft(real, imag)
        val half = n / 2
        val binHz = fs / n
        val minHz = 20.0
        val maxHz = 20_000.0
        val floorDb = -72.0
        for (i in 0 until count) {
            val t0 = (i.toDouble() - 0.5).coerceAtLeast(0.0) / (count - 1)
            val t1 = (i.toDouble() + 0.5).coerceAtMost((count - 1).toDouble()) / (count - 1)
            val f0 = expLerp(minHz, maxHz, t0)
            val f1 = expLerp(minHz, maxHz, t1)
            val kStart = (f0 / binHz).toInt().coerceIn(1, half - 1)
            val kEnd = (f1 / binHz).toInt().coerceIn(kStart, half - 1)
            var peak = 0.0
            for (k in kStart..kEnd) {
                val mag = sqrt(real[k] * real[k] + imag[k] * imag[k]) * 4.0 / n
                if (mag > peak) peak = mag
            }
            val db = if (peak > 1e-6) (20.0 * kotlin.math.log10(peak)).coerceIn(floorDb, 0.0) else floorDb
            out[i] = ((db - floorDb) / (-floorDb)).toFloat().coerceIn(0f, 1f)
        }
        return out
    }

    private fun expLerp(a: Double, b: Double, t: Double): Double =
        kotlin.math.exp(ln(a) + (ln(b) - ln(a)) * t)

    /** FFT iteratif Cooley-Tukey radix-2, in-place. */
    private fun fft(real: DoubleArray, imag: DoubleArray) {
        val n = real.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                var tmp = real[i]; real[i] = real[j]; real[j] = tmp
                tmp = imag[i]; imag[i] = imag[j]; imag[j] = tmp
            }
        }
        var len = 2
        while (len <= n) {
            val ang = -2.0 * PI / len
            val wReal = cos(ang)
            val wImag = sin(ang)
            var i = 0
            while (i < n) {
                var curReal = 1.0
                var curImag = 0.0
                for (k in 0 until len / 2) {
                    val uReal = real[i + k]
                    val uImag = imag[i + k]
                    val vReal = real[i + k + len / 2] * curReal - imag[i + k + len / 2] * curImag
                    val vImag = real[i + k + len / 2] * curImag + imag[i + k + len / 2] * curReal
                    real[i + k] = uReal + vReal
                    imag[i + k] = uImag + vImag
                    real[i + k + len / 2] = uReal - vReal
                    imag[i + k + len / 2] = uImag - vImag
                    val nextReal = curReal * wReal - curImag * wImag
                    curImag = curReal * wImag + curImag * wReal
                    curReal = nextReal
                }
                i += len
            }
            len = len shl 1
        }
    }
}

/**
 * Pengendali visualizer PCM internal.
 *
 * Aktif otomatis mengikuti pemutaran: [onPlayingChanged] true memulai
 * loop frame di thread kerja, false menjedanya. Tidak ada tombol Mulai,
 * tidak ada izin mikrofon, tidak ada sesi audio Android.
 */
class PcmVisualizerController(
    initialFps: Int = 30,
    initialQuality: Int = 64,
    private val onFrame: (FloatArray, FloatArray) -> Unit,
    private val onStatusChange: (String) -> Unit
) {
    @Volatile private var targetFps = initialFps.coerceIn(15, 60)
    @Volatile private var quality = initialQuality.coerceIn(32, 128)
    @Volatile private var playing = false
    @Volatile private var released = false

    private val mainHandler = Handler(Looper.getMainLooper())
    private var workerThread: HandlerThread? = null
    private var workerHandler: Handler? = null

    val isRunning: Boolean get() = playing && !released

    @Synchronized
    fun onPlayingChanged(isPlaying: Boolean) {
        if (released) return
        if (playing == isPlaying) return
        playing = isPlaying
        if (isPlaying) {
            ensureWorkerLocked()
            onStatusChange(STATUS_ACTIVE)
            workerHandler?.post(frameRunnable)
        } else {
            workerHandler?.removeCallbacks(frameRunnable)
            onStatusChange(STATUS_WAITING)
            // Satu frame kosong supaya tampilan mereda, bukan membeku.
            mainHandler.post { if (!released) onFrame(FloatArray(0), FloatArray(0)) }
        }
    }

    fun setFrameRate(fps: Int) {
        targetFps = fps.coerceIn(15, 60)
    }

    fun setQuality(bins: Int) {
        quality = bins.coerceIn(32, 128)
    }

    @Synchronized
    fun release() {
        if (released) return
        released = true
        playing = false
        workerHandler?.removeCallbacks(frameRunnable)
        workerThread?.quitSafely()
        workerThread = null
        workerHandler = null
    }

    private fun ensureWorkerLocked() {
        if (workerHandler != null) return
        val thread = HandlerThread("shyntax-visualizer").apply { start() }
        workerThread = thread
        workerHandler = Handler(thread.looper)
    }

    private val frameRunnable = object : Runnable {
        override fun run() {
            if (released || !playing) return
            val samples = FloatArray(PcmVisualizerFeed.FFT_SIZE)
            PcmVisualizerFeed.snapshotInto(samples)
            val bins = PcmVisualizerMath.computeBins(samples, quality)
            // Waveform: 256 titik terakhir, cukup untuk canvas.
            val wave = FloatArray(256)
            PcmVisualizerFeed.snapshotInto(wave)
            mainHandler.post { if (!released && playing) onFrame(wave, bins) }
            workerHandler?.postDelayed(this, (1000L / targetFps).coerceAtLeast(1L))
        }
    }

    companion object {
        const val STATUS_ACTIVE = "Visualizer PCM internal aktif"
        const val STATUS_WAITING = "Visualizer menunggu pemutaran"
    }
}
