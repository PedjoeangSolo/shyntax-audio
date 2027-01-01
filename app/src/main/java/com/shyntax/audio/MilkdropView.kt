package com.shyntax.audio

import android.content.Context
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.os.Handler
import android.os.Looper
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * GLSurfaceView GLES3 yang merender preset Milkdrop lewat projectM.
 *
 * Semua panggilan native/GL terjadi di thread GL: Renderer untuk
 * create/resize/render, dan [queueEvent] untuk ganti preset dari UI.
 * Render mengikuti FPS pengaturan visualizer yang ada: renderMode
 * when-dirty + requestRender terjadwal, jadi mode Mati (view tidak
 * dikomposisikan) dan FPS rendah benar-benar menghemat baterai.
 */
class MilkdropView(context: Context) : GLSurfaceView(context) {

    /** Dipanggil di main thread sesudah percobaan memuat preset. */
    var onPresetLoadResult: ((preset: MilkdropPreset, success: Boolean) -> Unit)? = null

    /** Dipanggil di main thread bila mesin native tidak bisa dibuat. */
    var onEngineUnavailable: (() -> Unit)? = null

    private val engine = MilkdropEngine()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val pcmBuffer = FloatArray(MilkdropPcmBridge.SAMPLE_COUNT)

    @Volatile private var targetFps: Int = 30
    @Volatile private var beatSensitivity: Float = 1.0f
    @Volatile private var pendingPreset: MilkdropPreset? = null
    @Volatile private var currentPreset: MilkdropPreset? = null
    @Volatile private var surfaceReady: Boolean = false
    private var frameSchedulerRunning = false

    private val frameRunnable = object : Runnable {
        override fun run() {
            if (!frameSchedulerRunning) return
            requestRender()
            val intervalMs = (1000L / targetFps.coerceIn(1, 240)).coerceAtLeast(1L)
            mainHandler.postDelayed(this, intervalMs)
        }
    }

    init {
        setEGLContextClientVersion(3)
        // Pertahankan konteks GL saat pause supaya instance projectM dan
        // teksturnya tidak perlu dibuat ulang tiap aplikasi ke latar.
        preserveEGLContextOnPause = true
        setRenderer(Renderer())
        renderMode = RENDERMODE_WHEN_DIRTY
    }

    fun setFps(fps: Int) {
        targetFps = fps.coerceIn(15, 60)
        if (surfaceReady) {
            queueEvent { engine.setFps(targetFps) }
        }
    }

    fun setBeatSensitivity(sensitivity: Float) {
        beatSensitivity = sensitivity.coerceIn(0.5f, 2.5f)
    }

    /**
     * Minta preset dimuat (boleh dipanggil dari thread mana pun). Bila
     * surface belum siap, preset diingat dan dimuat saat surface dibuat.
     * Kegagalan dilaporkan lewat [onPresetLoadResult]; preset sebelumnya
     * tetap jalan.
     */
    fun loadPreset(preset: MilkdropPreset) {
        pendingPreset = preset
        if (surfaceReady) {
            queueEvent { loadPresetOnGlThread(preset) }
        }
    }

    override fun onResume() {
        super.onResume()
        startFrameScheduler()
    }

    override fun onPause() {
        stopFrameScheduler()
        super.onPause()
    }

    override fun onDetachedFromWindow() {
        stopFrameScheduler()
        surfaceReady = false
        super.onDetachedFromWindow()
    }

    private fun startFrameScheduler() {
        if (frameSchedulerRunning) return
        frameSchedulerRunning = true
        mainHandler.post(frameRunnable)
    }

    private fun stopFrameScheduler() {
        frameSchedulerRunning = false
        mainHandler.removeCallbacks(frameRunnable)
    }

    private fun loadPresetOnGlThread(preset: MilkdropPreset) {
        val success = engine.loadPresetFile(preset.file, smooth = true)
        if (success) {
            currentPreset = preset
            if (pendingPreset?.id == preset.id) pendingPreset = null
        }
        mainHandler.post { onPresetLoadResult?.invoke(preset, success) }
    }

    private inner class Renderer : GLSurfaceView.Renderer {
        override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
            GLES30.glClearColor(0f, 0f, 0f, 1f)
            // Surface baru berarti konteks GL baru (kecuali konteks yang
            // dipertahankan saat pause, yang tidak memanggil ini lagi):
            // instance lama menunjuk sumber daya GL konteks lama, jadi
            // buat ulang dan muat lagi preset aktif di bawah.
            if (engine.created) engine.destroy()
            if (!engine.create()) {
                surfaceReady = false
                mainHandler.post { onEngineUnavailable?.invoke() }
                return
            }
            engine.setFps(targetFps)
            surfaceReady = true
            (pendingPreset ?: currentPreset)?.let { loadPresetOnGlThread(it) }
        }

        override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
            GLES30.glViewport(0, 0, width, height)
            engine.setWindowSize(width, height)
        }

        override fun onDrawFrame(gl: GL10?) {
            if (!engine.created) {
                GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
                return
            }
            MilkdropPcmBridge.fillFromFeed(pcmBuffer, beatSensitivity)
            engine.addPcmFloat(pcmBuffer)
            engine.renderFrame()
        }
    }
}
