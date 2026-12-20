package com.shyntax.audio

import android.media.audiofx.Visualizer
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

/** Minimal handle over [AudioVisualizerEngine] so session re-attach logic is JVM-testable. */
internal interface VisualizerHandle {
    fun start()
    fun setFrameRate(value: Int)
    fun stop()
}

/**
 * Captures reusable primitive audio frames and publishes only at the selected FPS.
 * The callback arrays are immutable snapshots owned by the receiver.
 */
class AudioVisualizerEngine(
    sessionId: Int,
    frameRate: Int,
    private val onFrame: (FloatArray, FloatArray) -> Unit
) : VisualizerHandle {
    @Volatile private var targetFrameRate = frameRate.coerceIn(15, 60)
    private val stopped = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var lastFrameAt = 0L
    private var lastWaveAt = 0L
    private var latestWave = FloatArray(0)
    private val visualizer: Visualizer

    init {
        val instance = Visualizer(sessionId)
        try {
            val range = Visualizer.getCaptureSizeRange()
            instance.captureSize = range[1].coerceAtMost(1024).coerceAtLeast(range[0])
            instance.setDataCaptureListener(object : Visualizer.OnDataCaptureListener {
                override fun onWaveFormDataCapture(v: Visualizer, data: ByteArray, samplingRate: Int) {
                    if (stopped.get()) return
                    val now = SystemClock.elapsedRealtime()
                    val interval = 1000L / targetFrameRate
                    if (now - lastWaveAt < interval) return
                    lastWaveAt = now
                    val wave = FloatArray(data.size)
                    for (i in data.indices) {
                        wave[i] = ((data[i].toInt() and 0xff) - 128) / 128f
                    }
                    latestWave = wave
                }

                override fun onFftDataCapture(v: Visualizer, data: ByteArray, samplingRate: Int) {
                    if (stopped.get()) return
                    publishFft(data)
                }
            }, Visualizer.getMaxCaptureRate().coerceAtMost(20_000), true, true)
            instance.enabled = false
        } catch (t: Throwable) {
            runCatching { instance.release() }
            throw t
        }
        visualizer = instance
    }

    override fun start() {
        if (!stopped.get()) {
            visualizer.enabled = true
        }
    }

    override fun setFrameRate(value: Int) {
        targetFrameRate = value.coerceIn(15, 60)
    }

    private fun publishFft(bytes: ByteArray) {
        val now = SystemClock.elapsedRealtime()
        val interval = 1000L / targetFrameRate
        if (now - lastFrameAt < interval) return
        lastFrameAt = now

        val bins = FloatArray((bytes.size - 2).coerceAtLeast(0) / 2)
        var source = 2
        var destination = 0
        while (source + 1 < bytes.size) {
            val real = bytes[source].toInt()
            val imaginary = bytes[source + 1].toInt()
            val magnitude = sqrt((real * real + imaginary * imaginary).toFloat()) / 180f
            bins[destination++] = magnitude.coerceIn(0f, 1f)
            source += 2
        }
        val waveSnapshot = latestWave
        mainHandler.post {
            if (!stopped.get()) {
                onFrame(waveSnapshot, bins)
            }
        }
    }

    override fun stop() {
        if (!stopped.compareAndSet(false, true)) return
        runCatching {
            visualizer.enabled = false
            visualizer.setDataCaptureListener(null, 0, false, false)
            visualizer.release()
        }
    }
}

/**
 * Lifecycle controller for [AudioVisualizerEngine] that handles clean audio session
 * transitions without ever leaving two live visualizers or prompting for permissions
 * from background session callbacks.
 *
 * Guarantees:
 * - Permission respected: never attaches if `RECORD_AUDIO` is denied; never triggers
 *   a permission prompt from [onSessionChanged].
 * - Single live instance: always stops & clears the previous handle before creating
 *   a new one for a changed session ID.
 * - Invalid/0 session handling: detaches cleanly and reports waiting status.
 * - Fail-closed without crash: constructor/start errors clean up and report an honest
 *   error status while allowing future session changes to recover.
 */
class AudioVisualizerController internal constructor(
    initialFps: Int = 30,
    private val hasRecordAudioPermission: () -> Boolean,
    private val onFrame: (FloatArray, FloatArray) -> Unit,
    private val onStatusChange: (String) -> Unit,
    private val handleFactory: (Int, Int, (FloatArray, FloatArray) -> Unit) -> VisualizerHandle
) {
    constructor(
        initialFps: Int = 30,
        hasRecordAudioPermission: () -> Boolean,
        onFrame: (FloatArray, FloatArray) -> Unit,
        onStatusChange: (String) -> Unit
    ) : this(
        initialFps = initialFps,
        hasRecordAudioPermission = hasRecordAudioPermission,
        onFrame = onFrame,
        onStatusChange = onStatusChange,
        handleFactory = { sessionId, fps, frameCallback ->
            AudioVisualizerEngine(sessionId, fps, frameCallback)
        }
    )

    private var targetFps: Int = initialFps.coerceIn(15, 60)
    private var runningRequested: Boolean = false
    private var released: Boolean = false
    private var activeHandle: VisualizerHandle? = null
    private var currentSessionId: Int = 0

    val isAttached: Boolean
        @Synchronized get() = activeHandle != null

    val attachedSessionId: Int
        @Synchronized get() = currentSessionId

    val isRunning: Boolean
        @Synchronized get() = runningRequested && !released

    @Synchronized
    fun start(sessionId: Int) {
        if (released) return
        runningRequested = true
        syncSessionLocked(sessionId)
    }

    /**
     * Called when PlaybackService publishes a new `audio_session_id`.
     * Never requests permissions and never attaches if the user has paused/stopped
     * the visualizer or denied `RECORD_AUDIO`.
     */
    @Synchronized
    fun onSessionChanged(sessionId: Int) {
        if (released || !runningRequested) return
        syncSessionLocked(sessionId)
    }

    @Synchronized
    fun setFrameRate(fps: Int) {
        targetFps = fps.coerceIn(15, 60)
        activeHandle?.setFrameRate(targetFps)
    }

    @Synchronized
    fun stop() {
        if (released) return
        runningRequested = false
        detachLocked()
        onStatusChange(STATUS_PAUSED)
    }

    @Synchronized
    fun release() {
        if (released) return
        released = true
        runningRequested = false
        detachLocked()
    }

    private fun syncSessionLocked(rawSessionId: Int) {
        if (!hasRecordAudioPermission()) {
            detachLocked()
            onStatusChange(STATUS_PERMISSION_DENIED)
            return
        }
        val safeSessionId = if (rawSessionId > 0) rawSessionId else 0
        if (safeSessionId <= 0) {
            detachLocked()
            onStatusChange(STATUS_NO_SESSION)
            return
        }
        if (activeHandle != null && currentSessionId == safeSessionId) {
            return
        }

        // Always release the old visualizer before attaching to the new session.
        detachLocked()

        var created: VisualizerHandle? = null
        runCatching {
            created = handleFactory(safeSessionId, targetFps, onFrame)
            created!!.start()
            activeHandle = created
            currentSessionId = safeSessionId
            onStatusChange(STATUS_CONNECTED)
        }.onFailure { err ->
            runCatching { created?.stop() }
            activeHandle = null
            currentSessionId = 0
            onStatusChange("Visualizer tidak tersedia: ${err.message ?: "efek audio ditolak perangkat"}")
        }
    }

    private fun detachLocked() {
        val existing = activeHandle
        activeHandle = null
        currentSessionId = 0
        if (existing != null) {
            runCatching { existing.stop() }
        }
    }

    companion object {
        const val STATUS_CONNECTED = "Terhubung ke sesi audio"
        const val STATUS_PAUSED = "Visualizer dijeda"
        const val STATUS_NO_SESSION = "Sesi audio belum tersedia. Putar lagu terlebih dahulu."
        const val STATUS_PERMISSION_DENIED =
            "Izin Audio ditolak. Izinkan RECORD_AUDIO untuk membaca visualizer."
    }
}
