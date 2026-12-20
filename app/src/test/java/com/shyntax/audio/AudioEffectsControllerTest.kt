package com.shyntax.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM unit tests for [AudioEffectsController] and [AudioEffectsBridge]
 * ownership/session lifecycle without requiring the Android audiofx framework.
 */
class AudioEffectsControllerTest {

    private class FakeEqHandle(val sessionId: Int) : EqEffectHandle {
        var preampCalls = 0
        var graphicCalls = 0
        var parametricCalls = 0
        var trebleCalls = 0
        var enabledCalls = 0
        var releaseCount = 0
        var lastPreamp = 0f
        var lastBandCount = 0
        var lastTreble = 0
        var lastEnabled = false
        var lastParametricGains: List<Float> = emptyList()
        var failOnApply = false

        override fun setPreamp(gainDb: Float) {
            if (failOnApply) throw IllegalStateException("EQ apply failed")
            preampCalls++
            lastPreamp = gainDb
        }

        override fun applyGraphic(values: List<Float>, bandCount: Int) {
            if (failOnApply) throw IllegalStateException("EQ graphic failed")
            graphicCalls++
            lastBandCount = bandCount
        }

        override fun applyParametric(frequencies: List<Float>, gains: List<Float>, qs: List<Float>) {
            if (failOnApply) throw IllegalStateException("EQ parametric failed")
            parametricCalls++
            lastParametricGains = gains
        }

        override fun applyTreble(gainDb: Int) {
            trebleCalls++
            lastTreble = gainDb
        }

        override fun setEnabled(enabled: Boolean) {
            enabledCalls++
            lastEnabled = enabled
        }

        override fun release() {
            releaseCount++
        }
    }

    private class FakeDspHandle(val sessionId: Int) : DspEffectHandle {
        var applyCalls = 0
        var reverbCalls = 0
        var releaseCount = 0
        var lastBass = 0
        var lastWidth = 0
        var lastLoudness = 0
        var lastReverb = ReverbSettings()
        var failOnApply = false

        override fun apply(bassPercent: Int, widthPercent: Int, loudnessMb: Int) {
            if (failOnApply) throw IllegalStateException("DSP apply failed")
            applyCalls++
            lastBass = bassPercent
            lastWidth = widthPercent
            lastLoudness = loudnessMb
        }

        override fun applyReverb(settings: ReverbSettings) {
            reverbCalls++
            lastReverb = settings
        }

        override fun release() {
            releaseCount++
        }
    }

    private fun activeEqSettings(
        preamp: Float = 2f,
        bass: Int = 40
    ): AudioEffectSettings {
        return AudioEffectSettings(
            bass = bass,
            eqEnabled = true,
            eqPreamp = preamp
        )
    }

    @Test
    fun attachesWhenSessionBecomesAvailableWithActiveSettings() {
        val createdEq = mutableListOf<FakeEqHandle>()
        val createdDsp = mutableListOf<FakeDspHandle>()

        val controller = AudioEffectsController(
            initialSettings = activeEqSettings(preamp = 3f, bass = 50),
            eqFactory = { sid -> FakeEqHandle(sid).also { createdEq.add(it) } },
            dspFactory = { sid -> FakeDspHandle(sid).also { createdDsp.add(it) } }
        )

        // Before session ID is available, nothing is attached.
        assertFalse(controller.isEqAttached)
        assertFalse(controller.isDspAttached)
        assertEquals(0, createdEq.size)
        assertEquals(0, createdDsp.size)

        controller.updateSession(101)

        assertTrue(controller.isEqAttached)
        assertTrue(controller.isDspAttached)
        assertEquals(1, createdEq.size)
        assertEquals(1, createdDsp.size)
        assertEquals(101, createdEq[0].sessionId)
        assertEquals(101, createdDsp[0].sessionId)
        assertEquals(3f, createdEq[0].lastPreamp, 1e-5f)
        assertTrue(createdEq[0].lastEnabled)
        assertEquals(50, createdDsp[0].lastBass)
    }

    @Test
    fun repeatedSyncOnSameSessionDoesNotDoubleAttachOrLeak() {
        val createdEq = mutableListOf<FakeEqHandle>()
        val createdDsp = mutableListOf<FakeDspHandle>()

        val controller = AudioEffectsController(
            initialSettings = activeEqSettings(preamp = 1f, bass = 20),
            eqFactory = { sid -> FakeEqHandle(sid).also { createdEq.add(it) } },
            dspFactory = { sid -> FakeDspHandle(sid).also { createdDsp.add(it) } }
        )

        controller.updateSession(42)
        // Simulate rapid slider drags + repeated session callback for the same session.
        controller.updateSettings(activeEqSettings(preamp = 2f, bass = 30))
        controller.updateSettings(activeEqSettings(preamp = 4f, bass = 60))
        controller.updateSession(42)
        controller.updateSettings(activeEqSettings(preamp = 5f, bass = 75))

        assertEquals("EQ engine must be created once for same session", 1, createdEq.size)
        assertEquals("DSP engine must be created once for same session", 1, createdDsp.size)
        assertEquals(0, createdEq[0].releaseCount)
        assertEquals(0, createdDsp[0].releaseCount)
        assertEquals(5f, createdEq[0].lastPreamp, 1e-5f)
        assertEquals(75, createdDsp[0].lastBass)
    }

    @Test
    fun sessionChangeReleasesOldEnginesOnceAndAttachesNewOnesWithLatestSettings() {
        val createdEq = mutableListOf<FakeEqHandle>()
        val createdDsp = mutableListOf<FakeDspHandle>()

        val parametric = AudioEffectSettings(
            bass = 35,
            treble = 4,
            eqEnabled = true,
            eqParametricActive = true,
            parametricFrequencies = listOf(80f, 300f, 1000f, 4000f, 10000f),
            parametricGains = listOf(3f, -2f, 1.5f, 0f, 2f),
            parametricQs = listOf(1.2f, 1.0f, 2.0f, 1.0f, 0.8f)
        )
        val controller = AudioEffectsController(
            initialSettings = parametric,
            eqFactory = { sid -> FakeEqHandle(sid).also { createdEq.add(it) } },
            dspFactory = { sid -> FakeDspHandle(sid).also { createdDsp.add(it) } }
        )

        controller.updateSession(10)
        assertEquals(1, createdEq.size)
        assertEquals(1, createdDsp.size)
        assertEquals(0, createdEq[0].releaseCount)
        assertEquals(0, createdDsp[0].releaseCount)

        // Session changes to 20.
        controller.updateSession(20)

        assertEquals(2, createdEq.size)
        assertEquals(2, createdDsp.size)
        assertEquals("Old EQ engine must be released exactly once", 1, createdEq[0].releaseCount)
        assertEquals("Old DSP engine must be released exactly once", 1, createdDsp[0].releaseCount)
        assertEquals(20, createdEq[1].sessionId)
        assertEquals(20, createdDsp[1].sessionId)
        assertEquals(0, createdEq[1].releaseCount)
        assertEquals(0, createdDsp[1].releaseCount)
        assertEquals(1, createdEq[1].parametricCalls)
        assertEquals(listOf(3f, -2f, 1.5f, 0f, 2f), createdEq[1].lastParametricGains)
        assertEquals(4, createdEq[1].lastTreble)
        assertEquals(35, createdDsp[1].lastBass)
    }

    @Test
    fun plainPathReleasesEnginesCompletelyWhenAllEffectsAreOffOrFlat() {
        val createdEq = mutableListOf<FakeEqHandle>()
        val createdDsp = mutableListOf<FakeDspHandle>()

        val controller = AudioEffectsController(
            initialSettings = activeEqSettings(preamp = 2f, bass = 40),
            eqFactory = { sid -> FakeEqHandle(sid).also { createdEq.add(it) } },
            dspFactory = { sid -> FakeDspHandle(sid).also { createdDsp.add(it) } }
        )

        controller.updateSession(77)
        assertTrue(controller.isEqAttached)
        assertTrue(controller.isDspAttached)

        // All flat (even with eqEnabled=true, flat levels + 0 preamp + 0 treble must release EQ).
        controller.updateSettings(AudioEffectSettings(eqEnabled = true))
        assertFalse(controller.isEqAttached)
        assertFalse(controller.isDspAttached)
        assertEquals(1, createdEq[0].releaseCount)
        assertEquals(1, createdDsp[0].releaseCount)

        // Repeated flat updates must not double-release or create engines.
        controller.updateSettings(AudioEffectSettings(eqEnabled = false))
        assertEquals(1, createdEq.size)
        assertEquals(1, createdDsp.size)
        assertEquals(1, createdEq[0].releaseCount)
        assertEquals(1, createdDsp[0].releaseCount)
    }

    @Test
    fun serviceReleaseIsExactOnceIdempotentAndBlocksSubsequentAttaches() {
        val createdEq = mutableListOf<FakeEqHandle>()
        val createdDsp = mutableListOf<FakeDspHandle>()

        val controller = AudioEffectsController(
            initialSettings = activeEqSettings(preamp = 3f, bass = 45),
            eqFactory = { sid -> FakeEqHandle(sid).also { createdEq.add(it) } },
            dspFactory = { sid -> FakeDspHandle(sid).also { createdDsp.add(it) } }
        )

        controller.updateSession(55)
        assertTrue(controller.isEqAttached)
        assertTrue(controller.isDspAttached)

        controller.release()
        assertFalse(controller.isEqAttached)
        assertFalse(controller.isDspAttached)
        assertEquals(1, createdEq[0].releaseCount)
        assertEquals(1, createdDsp[0].releaseCount)

        // Second release and post-release calls must be strict no-ops.
        controller.release()
        controller.updateSession(88)
        controller.updateSettings(activeEqSettings(preamp = 6f, bass = 90))

        assertFalse(controller.isEqAttached)
        assertFalse(controller.isDspAttached)
        assertEquals(1, createdEq.size)
        assertEquals(1, createdDsp.size)
        assertEquals(1, createdEq[0].releaseCount)
        assertEquals(1, createdDsp[0].releaseCount)
    }

    @Test
    fun factoryAndApplyFailuresAreFailClosedAndAllowRetryWithoutPermanentLockout() {
        var eqAttempts = 0
        var dspAttempts = 0
        var shouldFailEqFactory = true
        var shouldFailDspFactory = true
        val createdEq = mutableListOf<FakeEqHandle>()
        val createdDsp = mutableListOf<FakeDspHandle>()

        val controller = AudioEffectsController(
            initialSettings = activeEqSettings(preamp = 3f, bass = 50),
            eqFactory = { sid ->
                eqAttempts++
                if (shouldFailEqFactory) throw RuntimeException("AudioFlinger EQ init error")
                FakeEqHandle(sid).also { createdEq.add(it) }
            },
            dspFactory = { sid ->
                dspAttempts++
                if (shouldFailDspFactory) throw RuntimeException("AudioFlinger DSP init error")
                FakeDspHandle(sid).also { createdDsp.add(it) }
            }
        )

        // First attach fails cleanly (fail-closed), no crash.
        controller.updateSession(12)
        assertEquals(1, eqAttempts)
        assertEquals(1, dspAttempts)
        assertFalse(controller.isEqAttached)
        assertFalse(controller.isDspAttached)

        // Once the transient failure clears, a subsequent sync or session update retries and attaches.
        shouldFailEqFactory = false
        shouldFailDspFactory = false
        controller.updateSession(12)
        assertEquals(2, eqAttempts)
        assertEquals(2, dspAttempts)
        assertTrue(controller.isEqAttached)
        assertTrue(controller.isDspAttached)
        assertEquals(1, createdEq.size)
        assertEquals(1, createdDsp.size)

        // Mid-flight apply failure must release the broken handle cleanly without permanently disabling EQ.
        createdEq[0].failOnApply = true
        controller.updateSettings(activeEqSettings(preamp = 4f, bass = 50))
        assertFalse(controller.isEqAttached)
        assertEquals(1, createdEq[0].releaseCount)

        // Next sync recovers with a fresh handle.
        controller.updateSettings(activeEqSettings(preamp = 5f, bass = 50))
        assertTrue(controller.isEqAttached)
        assertEquals(2, createdEq.size)
        assertEquals(5f, createdEq[1].lastPreamp, 1e-5f)
    }

    @Test
    fun bridgeDispatchesLiveSettingsToAttachedControllerAndDetachesByIdentity() {
        val createdEq = mutableListOf<FakeEqHandle>()
        val controllerA = AudioEffectsController(
            initialSettings = AudioEffectSettings(),
            eqFactory = { sid -> FakeEqHandle(sid).also { createdEq.add(it) } },
            dspFactory = { sid -> FakeDspHandle(sid) }
        )
        val controllerB = AudioEffectsController(
            initialSettings = AudioEffectSettings(),
            eqFactory = { sid -> FakeEqHandle(sid).also { createdEq.add(it) } },
            dspFactory = { sid -> FakeDspHandle(sid) }
        )

        try {
            controllerA.updateSession(30)
            AudioEffectsBridge.attachController(controllerA)

            AudioEffectsBridge.dispatchSettings(activeEqSettings(preamp = 4f, bass = 0))
            assertTrue(controllerA.isEqAttached)
            assertEquals(1, createdEq.size)
            assertEquals(4f, createdEq[0].lastPreamp, 1e-5f)

            // Recreated service attaches controllerB before old service detaches controllerA.
            controllerB.updateSession(31)
            AudioEffectsBridge.attachController(controllerB)
            AudioEffectsBridge.detachController(controllerA)

            AudioEffectsBridge.dispatchSettings(activeEqSettings(preamp = 6f, bass = 0))
            assertTrue(controllerB.isEqAttached)
            assertEquals(2, createdEq.size)
            assertEquals(31, createdEq[1].sessionId)
            assertEquals(6f, createdEq[1].lastPreamp, 1e-5f)
        } finally {
            AudioEffectsBridge.detachController(controllerA)
            AudioEffectsBridge.detachController(controllerB)
            controllerA.release()
            controllerB.release()
        }
    }
}
