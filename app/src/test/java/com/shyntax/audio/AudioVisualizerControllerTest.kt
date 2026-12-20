package com.shyntax.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pure JVM unit tests for [AudioVisualizerController] session re-attach,
 * permission enforcement, single-active-instance guarantee, invalid session
 * handling, and fail-closed error recovery.
 *
 * Note: actual `android.media.audiofx.Visualizer` FFT capture on Android
 * AudioFlinger requires a real device with `RECORD_AUDIO` granted.
 */
class AudioVisualizerControllerTest {

    private class FakeVisualizerHandle(
        val sessionId: Int,
        var fps: Int,
        private val liveCounter: AtomicInteger,
        private val maxConcurrent: AtomicInteger,
        var failOnStart: Boolean = false
    ) : VisualizerHandle {
        var startCount = 0
        var stopCount = 0
        private var active = false

        override fun start() {
            if (failOnStart) throw RuntimeException("Visualizer start denied by device")
            startCount++
            if (!active) {
                active = true
                val now = liveCounter.incrementAndGet()
                maxConcurrent.accumulateAndGet(now) { prev, cur -> if (cur > prev) cur else prev }
            }
        }

        override fun setFrameRate(value: Int) {
            fps = value
        }

        override fun stop() {
            stopCount++
            if (active) {
                active = false
                liveCounter.decrementAndGet()
            }
        }
    }

    @Test
    fun reattachesCleanlyOnSessionChangeWithoutEverRunningTwoVisualizersSimultaneously() {
        val liveCounter = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        val created = mutableListOf<FakeVisualizerHandle>()
        var lastStatus = ""

        val controller = AudioVisualizerController(
            initialFps = 30,
            hasRecordAudioPermission = { true },
            onFrame = { _, _ -> },
            onStatusChange = { lastStatus = it },
            handleFactory = { sid, fps, _ ->
                // Old visualizer MUST already be stopped before constructing the next one.
                assertEquals("Previous visualizer must be stopped before new attach", 0, liveCounter.get())
                FakeVisualizerHandle(sid, fps, liveCounter, maxConcurrent).also { created.add(it) }
            }
        )

        controller.start(101)
        assertTrue(controller.isAttached)
        assertEquals(101, controller.attachedSessionId)
        assertEquals(AudioVisualizerController.STATUS_CONNECTED, lastStatus)
        assertEquals(1, created.size)
        assertEquals(1, liveCounter.get())

        // Repeated callback for same session ID must be a no-op (no double attach).
        controller.onSessionChanged(101)
        assertEquals(1, created.size)
        assertEquals(0, created[0].stopCount)

        // Session changes to 202 -> old handle 101 stopped cleanly, new handle 202 started.
        controller.setFrameRate(60)
        controller.onSessionChanged(202)
        assertEquals(2, created.size)
        assertEquals(1, created[0].stopCount)
        assertEquals(202, created[1].sessionId)
        assertEquals(60, created[1].fps)
        assertEquals(1, created[1].startCount)
        assertEquals(0, created[1].stopCount)
        assertEquals(202, controller.attachedSessionId)
        assertEquals(1, liveCounter.get())
        assertEquals("Never allow two visualizers alive concurrently", 1, maxConcurrent.get())

        controller.release()
        assertFalse(controller.isAttached)
        assertEquals(0, liveCounter.get())
        assertEquals(1, created[1].stopCount)
    }

    @Test
    fun respectsDeniedRecordAudioPermissionWithoutCrashingOrAttaching() {
        var permissionGranted = false
        val created = mutableListOf<FakeVisualizerHandle>()
        val liveCounter = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        var lastStatus = ""

        val controller = AudioVisualizerController(
            initialFps = 30,
            hasRecordAudioPermission = { permissionGranted },
            onFrame = { _, _ -> },
            onStatusChange = { lastStatus = it },
            handleFactory = { sid, fps, _ ->
                FakeVisualizerHandle(sid, fps, liveCounter, maxConcurrent).also { created.add(it) }
            }
        )

        // Start while permission is denied -> no attach, honest status, no crash.
        controller.start(55)
        assertFalse(controller.isAttached)
        assertEquals(0, created.size)
        assertEquals(AudioVisualizerController.STATUS_PERMISSION_DENIED, lastStatus)

        // Session change while permission is still denied -> still no attach.
        controller.onSessionChanged(66)
        assertFalse(controller.isAttached)
        assertEquals(0, created.size)
        assertEquals(AudioVisualizerController.STATUS_PERMISSION_DENIED, lastStatus)

        // Grant permission and attach, then revoke permission before next session change -> detaches cleanly!
        permissionGranted = true
        controller.start(66)
        assertTrue(controller.isAttached)
        assertEquals(1, created.size)

        permissionGranted = false
        controller.onSessionChanged(77)
        assertFalse(controller.isAttached)
        assertEquals(0, controller.attachedSessionId)
        assertEquals(1, created[0].stopCount)
        assertEquals(1, created.size)
        assertEquals(AudioVisualizerController.STATUS_PERMISSION_DENIED, lastStatus)
    }

    @Test
    fun handlesZeroAndNegativeSessionIdsAndReattachesWhenValidSessionReturns() {
        val liveCounter = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        val created = mutableListOf<FakeVisualizerHandle>()
        var lastStatus = ""

        val controller = AudioVisualizerController(
            initialFps = 30,
            hasRecordAudioPermission = { true },
            onFrame = { _, _ -> },
            onStatusChange = { lastStatus = it },
            handleFactory = { sid, fps, _ ->
                FakeVisualizerHandle(sid, fps, liveCounter, maxConcurrent).also { created.add(it) }
            }
        )

        // Start before playback has a valid session ID (0 or negative).
        controller.start(0)
        assertFalse(controller.isAttached)
        assertEquals(AudioVisualizerController.STATUS_NO_SESSION, lastStatus)
        controller.onSessionChanged(-5)
        assertFalse(controller.isAttached)
        assertEquals(0, created.size)

        // Valid session arrives -> automatically attaches!
        controller.onSessionChanged(301)
        assertTrue(controller.isAttached)
        assertEquals(301, controller.attachedSessionId)
        assertEquals(1, created.size)

        // Service stops and clears session to 0 -> detaches cleanly.
        controller.onSessionChanged(0)
        assertFalse(controller.isAttached)
        assertEquals(0, controller.attachedSessionId)
        assertEquals(1, created[0].stopCount)
        assertEquals(AudioVisualizerController.STATUS_NO_SESSION, lastStatus)

        // New session 302 starts -> re-attaches automatically.
        controller.onSessionChanged(302)
        assertTrue(controller.isAttached)
        assertEquals(302, controller.attachedSessionId)
        assertEquals(2, created.size)
    }

    @Test
    fun stopAndReleasePreventBackgroundReattachAndFactoryFailureRecoversOnNextSession() {
        val liveCounter = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        val created = mutableListOf<FakeVisualizerHandle>()
        var failNext = true
        var lastStatus = ""

        val controller = AudioVisualizerController(
            initialFps = 30,
            hasRecordAudioPermission = { true },
            onFrame = { _, _ -> },
            onStatusChange = { lastStatus = it },
            handleFactory = { sid, fps, _ ->
                FakeVisualizerHandle(sid, fps, liveCounter, maxConcurrent, failOnStart = failNext).also {
                    created.add(it)
                }
            }
        )

        // First attach fails on start() -> cleans up partial handle without crashing.
        controller.start(401)
        assertFalse(controller.isAttached)
        assertEquals(1, created.size)
        assertEquals(1, created[0].stopCount)
        assertTrue(lastStatus.startsWith("Visualizer tidak tersedia:"))

        // Next session change recovers cleanly once device allows visualizer.
        failNext = false
        controller.onSessionChanged(402)
        assertTrue(controller.isAttached)
        assertEquals(402, controller.attachedSessionId)
        assertEquals(AudioVisualizerController.STATUS_CONNECTED, lastStatus)

        // User pauses -> session changes MUST NOT re-attach while paused.
        controller.stop()
        assertFalse(controller.isAttached)
        assertEquals(AudioVisualizerController.STATUS_PAUSED, lastStatus)
        controller.onSessionChanged(403)
        assertFalse(controller.isAttached)
        assertEquals(2, created.size)

        // Release is idempotent and blocks future start() calls.
        controller.release()
        controller.release()
        controller.start(404)
        assertFalse(controller.isAttached)
        assertEquals(2, created.size)
    }
}
