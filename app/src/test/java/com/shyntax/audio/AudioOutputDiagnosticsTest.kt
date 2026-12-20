package com.shyntax.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM unit tests for Stage 5 output diagnostics:
 * - Tiered [AudioRouteResolver] (AudioTrack actual, API 33 anticipatory, <33 ambiguous/estimated,
 *   speaker-only, empty list, mid-stream unplug invalidation, track-aware explanations when playing
 *   with null/disconnected routedDevice)
 * - [BoundedFollowUpScheduler] (hard max-tick bound, early stop on route confirmation,
 *   cancel-and-replace on new hints, clean cancellation on idle/pause)
 * - [AudioDeviceNaming] (product name vs phone model, blank fallback, unknown type safety)
 * - [AudioCapabilityFormatter] (empty rates = arbitrary, sorted distinct rates, known/unknown
 *   encodings, API 31 profiles never mixing rates across encodings, channel counts)
 * - Three-layer [AudioDiagnosticsBuilder] (clean Bypass vs active resampler vs speed/pitch,
 *   idle stream never fabricates formats, zero bit-perfect/exclusive claims)
 */
class AudioOutputDiagnosticsTest {

    private val phoneModel = "Pixel 8 Pro"

    private val speaker = AudioOutputDeviceSnapshot(
        id = 1,
        productName = phoneModel,
        type = AudioDeviceTypes.TYPE_BUILTIN_SPEAKER,
        sampleRates = listOf(48_000),
        encodings = listOf(AndroidAudioEncodings.ENCODING_PCM_16BIT),
        channelCounts = listOf(2)
    )

    private val earpiece = AudioOutputDeviceSnapshot(
        id = 2,
        productName = phoneModel,
        type = AudioDeviceTypes.TYPE_BUILTIN_EARPIECE,
        sampleRates = listOf(48_000),
        encodings = listOf(AndroidAudioEncodings.ENCODING_PCM_16BIT),
        channelCounts = listOf(1)
    )

    private val usbDac = AudioOutputDeviceSnapshot(
        id = 10,
        productName = "FiiO KA13",
        type = AudioDeviceTypes.TYPE_USB_HEADSET,
        sampleRates = listOf(192_000, 44_100, 96_000, 48_000, 96_000),
        encodings = listOf(
            AndroidAudioEncodings.ENCODING_PCM_16BIT,
            AndroidAudioEncodings.ENCODING_PCM_24BIT_PACKED,
            AndroidAudioEncodings.ENCODING_PCM_32BIT
        ),
        channelCounts = listOf(2)
    )

    private val bluetoothHeadphones = AudioOutputDeviceSnapshot(
        id = 20,
        productName = "WH-1000XM5",
        type = AudioDeviceTypes.TYPE_BLUETOOTH_A2DP,
        sampleRates = listOf(44_100, 48_000),
        encodings = listOf(AndroidAudioEncodings.ENCODING_PCM_16BIT),
        channelCounts = listOf(2)
    )

    // =========================================================================
    // 1. Tiered Route Resolver
    // =========================================================================

    @Test
    fun routedDeviceFromPlayingAudioTrackWinsOverEverythingIncludingBtPlusUsb() {
        val connected = listOf(speaker, bluetoothHeadphones, usbDac)
        val playingTrack = AudioTrackRuntimeSnapshot(
            initialized = true,
            playState = AudioTrackPlayState.PLAYING,
            sampleRateHz = 96_000,
            encoding = AndroidAudioEncodings.ENCODING_PCM_FLOAT,
            channelCount = 2,
            bufferSizeInFrames = 4800,
            audioSessionId = 42,
            routedDevice = usbDac
        )

        // Even if API 33 anticipated Bluetooth, actual playing AudioTrack routedDevice wins.
        val resolved = AudioRouteResolver.resolve(
            connectedDevices = connected,
            audioTrack = playingTrack,
            api33AnticipatedDevices = listOf(bluetoothHeadphones),
            apiLevel = 34,
            deviceModel = phoneModel
        )

        assertEquals(RouteEvidenceTier.ACTUAL_AUDIO_TRACK, resolved.evidenceTier)
        assertTrue(resolved.evidenceTier.isConfirmedActual)
        assertEquals(usbDac.id, resolved.device?.id)
        assertEquals("USB • FiiO KA13", resolved.displayLabel)
        assertEquals("USB • FiiO KA13", resolved.playerBarLabel)
        assertFalse(resolved.playerBarLabel.contains("perkiraan", ignoreCase = true))
    }

    @Test
    fun api33AnticipatoryRouteIsUsedAndLabeledWhenNoStreamIsPlaying() {
        val connected = listOf(speaker, bluetoothHeadphones, usbDac)
        val pausedTrack = AudioTrackRuntimeSnapshot(
            initialized = true,
            playState = AudioTrackPlayState.PAUSED,
            sampleRateHz = 48_000,
            encoding = AndroidAudioEncodings.ENCODING_PCM_16BIT,
            channelCount = 2,
            bufferSizeInFrames = 2400,
            routedDevice = bluetoothHeadphones // stale while paused -> MUST NOT be ACTUAL
        )

        val resolved = AudioRouteResolver.resolve(
            connectedDevices = connected,
            audioTrack = pausedTrack,
            api33AnticipatedDevices = listOf(usbDac),
            apiLevel = 33,
            deviceModel = phoneModel
        )

        assertEquals(RouteEvidenceTier.ANTICIPATED_API33, resolved.evidenceTier)
        assertFalse(resolved.evidenceTier.isConfirmedActual)
        assertEquals(usbDac.id, resolved.device?.id)
        assertTrue(resolved.playerBarLabel.contains("USB • FiiO KA13"))
        assertTrue(resolved.playerBarLabel.contains("perkiraan", ignoreCase = true))
        assertTrue(resolved.explanation.contains("getAudioDevicesForAttributes"))
    }

    @Test
    fun belowApi33BluetoothPlusUsbSimultaneouslyIsAmbiguousNotSilentGuess() {
        val connected = listOf(speaker, earpiece, bluetoothHeadphones, usbDac)

        val resolved = AudioRouteResolver.resolve(
            connectedDevices = connected,
            audioTrack = AudioTrackRuntimeSnapshot.INACTIVE,
            api33AnticipatedDevices = listOf(bluetoothHeadphones), // ignored on API 31
            apiLevel = 31,
            deviceModel = phoneModel
        )

        assertEquals(RouteEvidenceTier.AMBIGUOUS, resolved.evidenceTier)
        assertNull(resolved.device)
        assertEquals(2, resolved.candidateDevices.size)
        assertTrue(resolved.displayLabel.contains("Ambigu", ignoreCase = true))
        assertTrue(resolved.playerBarLabel.contains("Ambigu", ignoreCase = true))
        assertTrue(resolved.explanation.contains("WH-1000XM5"))
        assertTrue(resolved.explanation.contains("FiiO KA13"))
    }

    @Test
    fun belowApi33SingleExternalOutputIsLabeledEstimate() {
        val connected = listOf(speaker, earpiece, usbDac)

        val resolved = AudioRouteResolver.resolve(
            connectedDevices = connected,
            audioTrack = AudioTrackRuntimeSnapshot.INACTIVE,
            api33AnticipatedDevices = null,
            apiLevel = 29,
            deviceModel = phoneModel
        )

        assertEquals(RouteEvidenceTier.ESTIMATED_DEVICE_LIST, resolved.evidenceTier)
        assertEquals(usbDac.id, resolved.device?.id)
        assertEquals("USB • FiiO KA13", resolved.displayLabel)
        assertEquals("USB • FiiO KA13 (perkiraan)", resolved.playerBarLabel)
    }

    @Test
    fun speakerOnlyConnectedResolvesToSpeakerWithEstimateMarkerWhenIdle() {
        val connected = listOf(earpiece, speaker)

        val resolved = AudioRouteResolver.resolve(
            connectedDevices = connected,
            audioTrack = AudioTrackRuntimeSnapshot.INACTIVE,
            api33AnticipatedDevices = null,
            apiLevel = 28,
            deviceModel = phoneModel
        )

        assertEquals(RouteEvidenceTier.ESTIMATED_DEVICE_LIST, resolved.evidenceTier)
        assertEquals(speaker.id, resolved.device?.id)
        assertEquals("Speaker internal", resolved.displayLabel)
        assertEquals("Speaker internal (perkiraan)", resolved.playerBarLabel)
    }

    @Test
    fun emptyConnectedDeviceListResolvesToUnknown() {
        val resolved = AudioRouteResolver.resolve(
            connectedDevices = emptyList(),
            audioTrack = AudioTrackRuntimeSnapshot.INACTIVE,
            api33AnticipatedDevices = null,
            apiLevel = 34,
            deviceModel = phoneModel
        )

        assertEquals(RouteEvidenceTier.UNKNOWN, resolved.evidenceTier)
        assertNull(resolved.device)
        assertEquals("Tidak diketahui", resolved.displayLabel)
        assertEquals("Output tidak diketahui", resolved.playerBarLabel)
    }

    @Test
    fun unpluggedRoutedDeviceMissingFromConnectedListIsNoLongerReportedAsActual() {
        // USB DAC was unplugged mid-stream: connectedDevices now only has speaker,
        // while AudioTrack briefly still held stale routedDevice = usbDac.
        val stalePlayingTrack = AudioTrackRuntimeSnapshot(
            initialized = true,
            playState = AudioTrackPlayState.PLAYING,
            sampleRateHz = 48_000,
            encoding = AndroidAudioEncodings.ENCODING_PCM_16BIT,
            channelCount = 2,
            bufferSizeInFrames = 2400,
            routedDevice = usbDac
        )

        val resolved = AudioRouteResolver.resolve(
            connectedDevices = listOf(speaker),
            audioTrack = stalePlayingTrack,
            api33AnticipatedDevices = null,
            apiLevel = 30,
            deviceModel = phoneModel
        )

        assertFalse(
            "Unplugged device must not remain ACTUAL route",
            resolved.evidenceTier == RouteEvidenceTier.ACTUAL_AUDIO_TRACK
        )
        assertFalse(
            "Unplugged USB DAC must not remain the resolved device",
            resolved.device?.id == usbDac.id
        )
        assertEquals(RouteEvidenceTier.ESTIMATED_DEVICE_LIST, resolved.evidenceTier)
        assertEquals(speaker.id, resolved.device?.id)
        assertTrue(resolved.explanation.contains("tidak ada di daftar perangkat terhubung", ignoreCase = true))
        assertFalse(resolved.explanation.contains("tidak ada aliran", ignoreCase = true))
        assertFalse(resolved.explanation.contains("belum ada aliran", ignoreCase = true))
    }

    @Test
    fun playingAudioTrackWithNullRoutedDeviceOnApi33DoesNotClaimNoStream() {
        val connected = listOf(speaker, bluetoothHeadphones, usbDac)
        val playingNoRoute = AudioTrackRuntimeSnapshot(
            initialized = true,
            playState = AudioTrackPlayState.PLAYING,
            sampleRateHz = 96_000,
            encoding = AndroidAudioEncodings.ENCODING_PCM_FLOAT,
            channelCount = 2,
            bufferSizeInFrames = 4800,
            routedDevice = null
        )

        val singleCandidate = AudioRouteResolver.resolve(
            connectedDevices = connected,
            audioTrack = playingNoRoute,
            api33AnticipatedDevices = listOf(usbDac),
            apiLevel = 33,
            deviceModel = phoneModel
        )
        assertEquals(RouteEvidenceTier.ANTICIPATED_API33, singleCandidate.evidenceTier)
        assertEquals(usbDac.id, singleCandidate.device?.id)
        assertTrue(singleCandidate.explanation.contains("sedang bermain", ignoreCase = true))
        assertTrue(singleCandidate.explanation.contains("belum melaporkan rute aktual", ignoreCase = true))
        assertFalse(singleCandidate.explanation.contains("tidak ada aliran", ignoreCase = true))
        assertFalse(singleCandidate.explanation.contains("belum ada aliran", ignoreCase = true))

        val multiCandidate = AudioRouteResolver.resolve(
            connectedDevices = connected,
            audioTrack = playingNoRoute,
            api33AnticipatedDevices = listOf(usbDac, bluetoothHeadphones),
            apiLevel = 34,
            deviceModel = phoneModel
        )
        assertEquals(RouteEvidenceTier.ANTICIPATED_API33, multiCandidate.evidenceTier)
        assertTrue(multiCandidate.explanation.contains("sedang bermain", ignoreCase = true))
        assertTrue(multiCandidate.explanation.contains("belum melaporkan rute aktual", ignoreCase = true))
        assertFalse(multiCandidate.explanation.contains("tidak ada aliran", ignoreCase = true))
        assertFalse(multiCandidate.explanation.contains("belum ada aliran", ignoreCase = true))
    }

    @Test
    fun playingAudioTrackWithNullRoutedDeviceBelowApi33DoesNotClaimNoStreamAcrossFallbackTiers() {
        val playingNoRoute = AudioTrackRuntimeSnapshot(
            initialized = true,
            playState = AudioTrackPlayState.PLAYING,
            sampleRateHz = 48_000,
            encoding = AndroidAudioEncodings.ENCODING_PCM_16BIT,
            channelCount = 2,
            bufferSizeInFrames = 2400,
            routedDevice = null
        )

        val ambiguous = AudioRouteResolver.resolve(
            connectedDevices = listOf(speaker, bluetoothHeadphones, usbDac),
            audioTrack = playingNoRoute,
            api33AnticipatedDevices = null,
            apiLevel = 30,
            deviceModel = phoneModel
        )
        assertEquals(RouteEvidenceTier.AMBIGUOUS, ambiguous.evidenceTier)

        val singleExternal = AudioRouteResolver.resolve(
            connectedDevices = listOf(speaker, usbDac),
            audioTrack = playingNoRoute,
            api33AnticipatedDevices = null,
            apiLevel = 30,
            deviceModel = phoneModel
        )
        assertEquals(RouteEvidenceTier.ESTIMATED_DEVICE_LIST, singleExternal.evidenceTier)

        val speakerOnly = AudioRouteResolver.resolve(
            connectedDevices = listOf(earpiece, speaker),
            audioTrack = playingNoRoute,
            api33AnticipatedDevices = null,
            apiLevel = 29,
            deviceModel = phoneModel
        )
        assertEquals(RouteEvidenceTier.ESTIMATED_DEVICE_LIST, speakerOnly.evidenceTier)

        val emptyDevices = AudioRouteResolver.resolve(
            connectedDevices = emptyList(),
            audioTrack = playingNoRoute,
            api33AnticipatedDevices = null,
            apiLevel = 28,
            deviceModel = phoneModel
        )
        assertEquals(RouteEvidenceTier.UNKNOWN, emptyDevices.evidenceTier)

        for (res in listOf(ambiguous, singleExternal, speakerOnly, emptyDevices)) {
            assertTrue(
                "Playing track with null routedDevice must note active playback: ${res.explanation}",
                res.explanation.contains("sedang bermain", ignoreCase = true)
            )
            assertTrue(
                "Playing track with null routedDevice must explain Android has not reported route yet: ${res.explanation}",
                res.explanation.contains("belum melaporkan rute aktual", ignoreCase = true)
            )
            assertFalse(
                "Must never claim no stream is playing while AudioTrack is PLAYING: ${res.explanation}",
                res.explanation.contains("tidak ada aliran", ignoreCase = true) ||
                    res.explanation.contains("belum ada aliran", ignoreCase = true)
            )
        }
    }

    @Test
    fun playingAudioTrackWithDisconnectedRoutedDeviceExplainsMissingDeviceOnApi33AndBelow() {
        val wiredHeadphones = AudioOutputDeviceSnapshot(
            id = 30,
            productName = "HD 600",
            type = AudioDeviceTypes.TYPE_WIRED_HEADPHONES,
            sampleRates = listOf(48_000),
            encodings = listOf(AndroidAudioEncodings.ENCODING_PCM_16BIT),
            channelCounts = listOf(2)
        )
        val stalePlayingTrack = AudioTrackRuntimeSnapshot(
            initialized = true,
            playState = AudioTrackPlayState.PLAYING,
            sampleRateHz = 48_000,
            encoding = AndroidAudioEncodings.ENCODING_PCM_16BIT,
            channelCount = 2,
            bufferSizeInFrames = 2400,
            routedDevice = usbDac // no longer in connectedDevices
        )

        val api33Fallback = AudioRouteResolver.resolve(
            connectedDevices = listOf(speaker, bluetoothHeadphones),
            audioTrack = stalePlayingTrack,
            api33AnticipatedDevices = listOf(bluetoothHeadphones),
            apiLevel = 34,
            deviceModel = phoneModel
        )
        assertEquals(RouteEvidenceTier.ANTICIPATED_API33, api33Fallback.evidenceTier)

        val below33Ambiguous = AudioRouteResolver.resolve(
            connectedDevices = listOf(speaker, bluetoothHeadphones, wiredHeadphones),
            audioTrack = stalePlayingTrack,
            api33AnticipatedDevices = null,
            apiLevel = 31,
            deviceModel = phoneModel
        )
        assertEquals(RouteEvidenceTier.AMBIGUOUS, below33Ambiguous.evidenceTier)

        for (res in listOf(api33Fallback, below33Ambiguous)) {
            assertTrue(res.explanation.contains("sedang bermain", ignoreCase = true))
            assertTrue(res.explanation.contains("tidak ada di daftar perangkat terhubung", ignoreCase = true))
            assertFalse(res.explanation.contains("tidak ada aliran", ignoreCase = true))
            assertFalse(res.explanation.contains("belum ada aliran", ignoreCase = true))
        }
    }

    @Test
    fun boundedFollowUpSchedulerEnforcesMaxTicksEarlyStopAndCancelReplace() {
        val queued = mutableListOf<Pair<Long, Runnable>>()
        var removedCount = 0
        val scheduler = BoundedFollowUpScheduler(
            delaysMs = BoundedFollowUpScheduler.DEFAULT_DELAYS_MS,
            postDelayed = { delayMs, runnable -> queued.add(delayMs to runnable) },
            removeCallbacks = { runnable ->
                if (queued.removeAll { it.second === runnable }) {
                    removedCount++
                }
            }
        )

        // 1) Bounded to exactly 3 follow-up ticks (150ms, +350ms=500ms, +1000ms=1500ms), then stops.
        val recordedDelays = mutableListOf<Long>()
        var ticks = 0
        scheduler.schedule {
            ticks++
            false
        }
        assertTrue(scheduler.hasPendingWork)
        while (queued.isNotEmpty()) {
            val (delay, action) = queued.removeAt(0)
            recordedDelays.add(delay)
            action.run()
        }
        assertEquals(3, ticks)
        assertEquals(listOf(150L, 350L, 1000L), recordedDelays)
        assertFalse("Scheduler must stop after bounded ticks (never poll forever)", scheduler.hasPendingWork)

        // 2) Stops early as soon as onTick returns true (e.g. ACTUAL_AUDIO_TRACK confirmed).
        var earlyTicks = 0
        scheduler.schedule {
            earlyTicks++
            earlyTicks == 2
        }
        while (queued.isNotEmpty()) {
            val (_, action) = queued.removeAt(0)
            action.run()
        }
        assertEquals(2, earlyTicks)
        assertFalse(scheduler.hasPendingWork)

        // 3) New schedule cancels & replaces previous one so hints never stack.
        var firstSeriesTicks = 0
        var secondSeriesTicks = 0
        scheduler.schedule {
            firstSeriesTicks++
            false
        }
        assertEquals(1, queued.size)
        val removedBefore = removedCount
        scheduler.schedule {
            secondSeriesTicks++
            false
        }
        assertEquals(removedBefore + 1, removedCount)
        assertEquals("Only one pending follow-up runnable should exist at a time", 1, queued.size)
        while (queued.isNotEmpty()) {
            val (_, action) = queued.removeAt(0)
            action.run()
        }
        assertEquals(0, firstSeriesTicks)
        assertEquals(3, secondSeriesTicks)

        // 4) cancel() stops all remaining follow-up work (idle/pause).
        var cancelledTicks = 0
        scheduler.schedule {
            cancelledTicks++
            false
        }
        assertTrue(scheduler.hasPendingWork)
        scheduler.cancel()
        assertFalse(scheduler.hasPendingWork)
        assertTrue(queued.isEmpty())
        assertEquals(0, cancelledTicks)
    }

    // =========================================================================
    // 2. Device Naming
    // =========================================================================

    @Test
    fun deviceNamingUsesProductNameUnlessBlankOrPhoneModelAndHandlesUnknownType() {
        assertEquals("FiiO KA13", AudioDeviceNaming.displayName(usbDac, phoneModel))
        assertEquals("Speaker internal", AudioDeviceNaming.displayName(speaker, phoneModel))

        val blankProductUsb = usbDac.copy(productName = "   ")
        assertEquals("USB Headset / DAC", AudioDeviceNaming.displayName(blankProductUsb, phoneModel))

        val nullProductBt = bluetoothHeadphones.copy(productName = null)
        assertEquals("Bluetooth A2DP", AudioDeviceNaming.displayName(nullProductBt, phoneModel))

        val modelMatchingUsb = usbDac.copy(productName = "pixel 8 pro")
        assertEquals("USB Headset / DAC", AudioDeviceNaming.displayName(modelMatchingUsb, phoneModel))

        val unknownTypeDevice = AudioOutputDeviceSnapshot(
            id = 99,
            productName = "",
            type = 9999
        )
        val unknownLabel = AudioDeviceNaming.displayName(unknownTypeDevice, phoneModel)
        assertTrue(unknownLabel.contains("9999"))
    }

    // =========================================================================
    // 3. Capability Formatting (API 23 flat & API 31 paired profiles)
    // =========================================================================

    @Test
    fun capabilityFormattingHandlesEmptyRatesSortingDeduplicationEncodingsAndApi31Profiles() {
        // Empty sample rate array means device accepts arbitrary rates (NOT "unknown").
        assertEquals(
            "rate sembarang menurut perangkat",
            AudioCapabilityFormatter.formatSampleRates(emptyList())
        )

        // Sorted, distinct, ignores non-positive noise.
        assertEquals(
            "44,1 kHz, 48 kHz, 96 kHz, 192 kHz",
            AudioCapabilityFormatter.formatSampleRates(listOf(192_000, 48_000, 0, -1, 44_100, 96_000, 48_000))
        )

        // Known encoding gets human-readable name; unknown encoding includes numeric code.
        assertEquals("PCM 16-bit", AudioCapabilityFormatter.encodingName(AndroidAudioEncodings.ENCODING_PCM_16BIT))
        assertEquals("PCM 24-bit packed", AudioCapabilityFormatter.encodingName(AndroidAudioEncodings.ENCODING_PCM_24BIT_PACKED))
        assertEquals("PCM Float32", AudioCapabilityFormatter.encodingName(AndroidAudioEncodings.ENCODING_PCM_FLOAT))
        assertEquals("Encoding #777", AudioCapabilityFormatter.encodingName(777))

        // Channel counts formatted cleanly as-is (sorted distinct).
        assertEquals("1 ch, 2 ch", AudioCapabilityFormatter.formatChannelCounts(listOf(2, 1, 2)))
        assertEquals(AudioCapabilityFormatter.NOT_REPORTED_LABEL, AudioCapabilityFormatter.formatChannelCounts(emptyList()))

        // API 31 profiles keep each encoding strictly paired with its own rates & channels.
        val api31Dac = usbDac.copy(
            profiles = listOf(
                AudioDeviceProfileSnapshot(
                    encoding = AndroidAudioEncodings.ENCODING_PCM_16BIT,
                    sampleRates = listOf(48_000, 44_100),
                    channelMasks = listOf(0xC) // STEREO (2 bits)
                ),
                AudioDeviceProfileSnapshot(
                    encoding = AndroidAudioEncodings.ENCODING_PCM_24BIT_PACKED,
                    sampleRates = listOf(96_000, 192_000),
                    channelMasks = listOf(0xC)
                )
            )
        )
        val summary = AudioCapabilityFormatter.summarize(api31Dac)
        assertTrue(summary.usesApi31Profiles)
        assertEquals(2, summary.profileLines.size)
        val pcm16Line = summary.profileLines[0]
        val pcm24Line = summary.profileLines[1]
        assertTrue(pcm16Line.contains("PCM 16-bit"))
        assertTrue(pcm16Line.contains("44,1 kHz, 48 kHz"))
        assertFalse("PCM 16-bit profile must NOT mix in PCM 24-bit 192 kHz rate", pcm16Line.contains("192 kHz"))
        assertTrue(pcm24Line.contains("PCM 24-bit packed"))
        assertTrue(pcm24Line.contains("96 kHz, 192 kHz"))
        assertFalse("PCM 24-bit profile must NOT mix in PCM 16-bit 44,1 kHz rate", pcm24Line.contains("44,1 kHz"))
        assertTrue(pcm24Line.contains("2 ch"))
    }

    // =========================================================================
    // 4. Three-Layer Diagnostics (Bypass variants, idle honesty, no forbidden claims)
    // =========================================================================

    @Test
    fun bypassStatusDistinguishesCleanBypassVsActiveResamplerVsSpeedPitch() {
        val activeBypassDsp = DspRuntimeStatus(
            requestedMode = DspProcessingMode.BYPASS,
            effectiveMode = EffectiveDspMode.BYPASS,
            streamConfigured = true,
            sampleRate = 48_000,
            channelCount = 2,
            pcmEncoding = AndroidAudioEncodings.ENCODING_PCM_FLOAT,
            formatSupported = true,
            formatLabel = "48000 Hz • 2 ch • 32-bit Float PCM (didukung native)",
            legacyEqAllowed = false,
            legacyDspAllowed = false,
            legacyLimiterAllowed = false,
            resampler = ResamplerRuntimeStatus(
                configured = true,
                activeEngine = ActiveResamplerEngine.NONE,
                inputSampleRate = 48_000,
                outputSampleRate = 48_000,
                activePcmEncoding = AndroidAudioEncodings.ENCODING_PCM_FLOAT
            )
        )

        // 1) Clean Bypass: resampler off, speed 1.0, pitch 0.
        val clean = AudioDiagnosticsBuilder.buildProcessLayer(
            dspStatus = activeBypassDsp,
            limiterEnabled = true,
            playbackSpeed = 1.0f,
            pitchSemitones = 0,
            analysis = AudioAnalysisSnapshot()
        )
        assertNotNull(clean.bypassStatusNote)
        assertTrue(clean.bypassStatusNote!!.contains("Bypass bersih"))
        assertFalse(clean.resamplerActive)
        assertFalse(clean.speedOrPitchModified)
        assertTrue(clean.limiterEffectiveLabel.contains("Dilewati"))

        // 2) Bypass mid-track while manual resampler is still configured and running.
        val resamplerStillRunning = activeBypassDsp.copy(
            resampler = ResamplerRuntimeStatus(
                configured = true,
                activeEngine = ActiveResamplerEngine.RUST,
                inputSampleRate = 44_100,
                outputSampleRate = 96_000,
                activeQuality = RustResamplerQuality.HIGH,
                activePcmEncoding = AndroidAudioEncodings.ENCODING_PCM_16BIT,
                pendingReconfigure = true
            )
        )
        val withResampler = AudioDiagnosticsBuilder.buildProcessLayer(
            dspStatus = resamplerStillRunning,
            limiterEnabled = false,
            playbackSpeed = 1.0f,
            pitchSemitones = 0,
            analysis = AudioAnalysisSnapshot()
        )
        assertNotNull(withResampler.bypassStatusNote)
        assertTrue(withResampler.bypassStatusNote!!.contains("Bypass parsial"))
        assertTrue(withResampler.bypassStatusNote!!.contains("resampler", ignoreCase = true))
        assertTrue(withResampler.resamplerActive)

        // 3) Bypass with speed/pitch != 1.0 on PCM16 (Media3 Sonic still processes -> Bypass parsial).
        val pcm16BypassDsp = activeBypassDsp.copy(
            pcmEncoding = AndroidAudioEncodings.ENCODING_PCM_16BIT,
            formatLabel = "48000 Hz • 2 ch • 16-bit PCM (didukung native)",
            resampler = activeBypassDsp.resampler.copy(
                activePcmEncoding = AndroidAudioEncodings.ENCODING_PCM_16BIT
            )
        )
        val withSpeedPitch = AudioDiagnosticsBuilder.buildProcessLayer(
            dspStatus = pcm16BypassDsp,
            limiterEnabled = false,
            playbackSpeed = 1.25f,
            pitchSemitones = 2,
            analysis = AudioAnalysisSnapshot()
        )
        assertNotNull(withSpeedPitch.bypassStatusNote)
        assertTrue(withSpeedPitch.bypassStatusNote!!.contains("Bypass parsial"))
        assertTrue(withSpeedPitch.bypassStatusNote!!.contains("Sonic"))
        assertTrue(withSpeedPitch.speedOrPitchModified)

        // 4) Bypass with speed/pitch != 1.0 on Float32: Sonic skips Float32, so nothing in the
        //    app is processing the audio -> clean bypass with an explicit note that tempo/pitch
        //    was not applied.
        val withFloatSpeedPitch = AudioDiagnosticsBuilder.buildProcessLayer(
            dspStatus = activeBypassDsp,
            limiterEnabled = false,
            playbackSpeed = 1.25f,
            pitchSemitones = 2,
            analysis = AudioAnalysisSnapshot()
        )
        assertNotNull(withFloatSpeedPitch.bypassStatusNote)
        assertTrue(withFloatSpeedPitch.bypassStatusNote!!.contains("Bypass bersih"))
        assertFalse(withFloatSpeedPitch.bypassStatusNote!!.contains("Bypass parsial"))
        assertTrue(withFloatSpeedPitch.bypassStatusNote!!.contains("tidak diterapkan"))
        assertTrue(withFloatSpeedPitch.bypassStatusNote!!.contains("Sonic"))
        assertTrue(withFloatSpeedPitch.speedOrPitchModified)

        // All four wordings must be genuinely distinct.
        assertFalse(clean.bypassStatusNote == withResampler.bypassStatusNote)
        assertFalse(clean.bypassStatusNote == withSpeedPitch.bypassStatusNote)
        assertFalse(withResampler.bypassStatusNote == withSpeedPitch.bypassStatusNote)
        assertFalse(clean.bypassStatusNote == withFloatSpeedPitch.bypassStatusNote)
        assertFalse(withSpeedPitch.bypassStatusNote == withFloatSpeedPitch.bypassStatusNote)
    }

    @Test
    fun float32StreamThroughAppChainShowsRealFormatAndNeverCreditsSonicForTempoPitch() {
        // What the patched sink now reports for a 96 kHz ALAC decoded to Float32.
        val floatNative = DspRuntimeStatus(
            requestedMode = DspProcessingMode.NATIVE,
            effectiveMode = EffectiveDspMode.NATIVE,
            nativeLibraryStatus = NativeLoadStatus.Available,
            streamConfigured = true,
            sampleRate = 96_000,
            channelCount = 2,
            pcmEncoding = AndroidAudioEncodings.ENCODING_PCM_FLOAT,
            formatSupported = true,
            formatLabel = "96000 Hz • 2 ch • 32-bit Float PCM (didukung native)",
            resampler = ResamplerRuntimeStatus(
                configured = true,
                activeEngine = ActiveResamplerEngine.NONE,
                inputSampleRate = 96_000,
                outputSampleRate = 96_000,
                activePcmEncoding = AndroidAudioEncodings.ENCODING_PCM_FLOAT
            )
        )

        val unmodified = AudioDiagnosticsBuilder.buildProcessLayer(
            dspStatus = floatNative,
            limiterEnabled = false,
            playbackSpeed = 1.0f,
            pitchSemitones = 0
        )
        assertTrue(unmodified.hasActivePcmStream)
        assertFalse(unmodified.decoderPcmFormatLabel.contains("Belum ada aliran"))
        assertTrue(unmodified.decoderPcmFormatLabel.contains("96 kHz"))
        assertTrue(unmodified.decoderPcmFormatLabel.contains("Float"))
        assertEquals("1,00x • 0 semitone (tanpa proses Sonic)", unmodified.speedPitchLabel)

        val modified = AudioDiagnosticsBuilder.buildProcessLayer(
            dspStatus = floatNative,
            limiterEnabled = false,
            playbackSpeed = 1.25f,
            pitchSemitones = -2
        )
        assertTrue(modified.speedOrPitchModified)
        assertFalse(modified.speedPitchLabel.contains("diproses Media3 Sonic"))
        assertTrue(modified.speedPitchLabel.contains("tidak memproses Float32"))
        assertTrue(modified.speedPitchLabel.startsWith("1,25x • -2 semitone"))

        // Resampler-only knowledge of the encoding (Rust stage not configured yet) still counts.
        val resamplerOnly = AudioDiagnosticsBuilder.buildProcessLayer(
            dspStatus = floatNative.copy(streamConfigured = false, pcmEncoding = DspRuntimeStatus.ENCODING_NONE),
            limiterEnabled = false,
            playbackSpeed = 0.9f,
            pitchSemitones = 0
        )
        assertFalse(resamplerOnly.speedPitchLabel.contains("diproses Media3 Sonic"))

        // PCM16 keeps crediting Sonic exactly as before.
        val pcm16 = floatNative.copy(
            sampleRate = 44_100,
            pcmEncoding = AndroidAudioEncodings.ENCODING_PCM_16BIT,
            resampler = floatNative.resampler.copy(
                inputSampleRate = 44_100,
                outputSampleRate = 44_100,
                activePcmEncoding = AndroidAudioEncodings.ENCODING_PCM_16BIT
            )
        )
        val pcm16Modified = AudioDiagnosticsBuilder.buildProcessLayer(
            dspStatus = pcm16,
            limiterEnabled = false,
            playbackSpeed = 1.25f,
            pitchSemitones = -2
        )
        assertEquals("1,25x • -2 semitone (diproses Media3 Sonic)", pcm16Modified.speedPitchLabel)

        // Bypass on Float32 with resampler off: Sonic does not touch Float32, so this is a clean
        // bypass with a note explaining that tempo/pitch is not applied.
        val bypassFloat = floatNative.copy(
            requestedMode = DspProcessingMode.BYPASS,
            effectiveMode = EffectiveDspMode.BYPASS
        )
        val bypassNote = AudioDiagnosticsBuilder.buildProcessLayer(
            dspStatus = bypassFloat,
            limiterEnabled = false,
            playbackSpeed = 1.25f,
            pitchSemitones = 0
        ).bypassStatusNote!!
        assertTrue(bypassNote.contains("Bypass bersih"))
        assertFalse(bypassNote.contains("Bypass parsial"))
        assertTrue(bypassNote.contains("tidak diterapkan"))
        assertFalse(bypassNote.contains("Sonic tetap memproses"))

        // Bypass on Float32 while a manual resampler is still draining stays Bypass parsial,
        // while still refusing to credit Sonic.
        val bypassFloatWithResampler = bypassFloat.copy(
            resampler = bypassFloat.resampler.copy(
                activeEngine = ActiveResamplerEngine.RUST,
                outputSampleRate = 48_000,
                activeQuality = RustResamplerQuality.HIGH
            )
        )
        val bypassWithResamplerNote = AudioDiagnosticsBuilder.buildProcessLayer(
            dspStatus = bypassFloatWithResampler,
            limiterEnabled = false,
            playbackSpeed = 1.25f,
            pitchSemitones = 0
        ).bypassStatusNote!!
        assertTrue(bypassWithResamplerNote.contains("Bypass parsial"))
        assertTrue(bypassWithResamplerNote.contains("resampler", ignoreCase = true))
        assertTrue(bypassWithResamplerNote.contains("tidak diterapkan"))
        assertFalse(bypassWithResamplerNote.contains("Media3 Sonic memproses"))
    }

    @Test
    fun idleStateNeverFabricatesProcessOrOutputFormatsAndNeverContainsForbiddenClaims() {
        val route = AudioRouteResolver.resolve(
            connectedDevices = listOf(speaker, usbDac),
            audioTrack = AudioTrackRuntimeSnapshot.INACTIVE,
            api33AnticipatedDevices = listOf(usbDac),
            apiLevel = 34,
            deviceModel = phoneModel
        )
        val outputLayer = AudioOutputLayer(
            route = route,
            routedDeviceCapabilities = route.device?.let { AudioCapabilityFormatter.summarize(it) },
            connectedDevices = listOf(speaker, usbDac),
            audioTrack = AudioTrackRuntimeSnapshot.INACTIVE,
            unknownOutputFactsNote = AudioOutputLayer.UNKNOWN_OUTPUT_FACTS_NOTE
        )

        val idleModes = listOf(
            DspRuntimeStatus(requestedMode = DspProcessingMode.LEGACY, effectiveMode = EffectiveDspMode.LEGACY),
            DspRuntimeStatus(requestedMode = DspProcessingMode.NATIVE, effectiveMode = EffectiveDspMode.NATIVE, nativeLibraryStatus = NativeLoadStatus.Available),
            DspRuntimeStatus(requestedMode = DspProcessingMode.BYPASS, effectiveMode = EffectiveDspMode.BYPASS)
        )

        val forbiddenPhrases = listOf("bit-perfect", "bit perfect", "exclusive", "hi-res output", "output hi-res")

        for (dsp in idleModes) {
            val snapshot = AudioDiagnosticsBuilder.build(
                source = AudioSourceLayer.EMPTY,
                dspStatus = dsp,
                limiterEnabled = false,
                playbackSpeed = 1.0f,
                pitchSemitones = 0,
                analysis = AudioAnalysisSnapshot(),
                output = outputLayer
            )

            assertFalse(snapshot.process.hasActivePcmStream)
            assertEquals("Belum ada aliran PCM aktif", snapshot.process.decoderPcmFormatLabel)
            assertEquals("Belum ada aliran AudioTrack aktif", snapshot.output.audioTrack.formatLabel)
            assertEquals("Tidak ada aliran aktif", snapshot.output.audioTrack.stateLabel)
            assertEquals("Tidak ada aliran aktif", snapshot.output.audioTrack.underrunLabel)

            val allStrings = listOfNotNull(
                snapshot.source.codecOrMime,
                snapshot.source.detailNote,
                snapshot.source.profileLabel,
                snapshot.process.dspStatus.effectiveMode.label,
                snapshot.process.dspStatus.statusReason,
                snapshot.process.dspStatus.hiResNativeNotice,
                snapshot.process.dspStatus.dspPanelStatusNote,
                snapshot.process.dspStatus.reverbPanelStatusNote,
                snapshot.process.bypassStatusNote,
                snapshot.process.analyzerPositionNote,
                snapshot.output.route.displayLabel,
                snapshot.output.route.playerBarLabel,
                snapshot.output.route.explanation,
                snapshot.output.route.evidenceTier.label,
                snapshot.output.routedDeviceCapabilities?.caveatNote,
                snapshot.output.unknownOutputFactsNote
            )
            for (text in allStrings) {
                for (forbidden in forbiddenPhrases) {
                    assertFalse(
                        "Status text must never contain forbidden claim '$forbidden': $text",
                        text.contains(forbidden, ignoreCase = true)
                    )
                }
            }
        }
    }

    @Test
    fun audioTrackUnderrunLabelFormatsInactiveUnavailableZeroAndPositiveCountsHonestly() {
        assertEquals("Tidak ada aliran aktif", AudioTrackRuntimeSnapshot.INACTIVE.underrunLabel)
        assertFalse(AudioTrackRuntimeSnapshot.INACTIVE.hasObservedUnderruns)

        // Uninitialized snapshot must never display a stale positive underrun count.
        val uninitStale = AudioTrackRuntimeSnapshot(initialized = false, underrunCount = 7)
        assertEquals("Tidak ada aliran aktif", uninitStale.underrunLabel)
        assertFalse(uninitStale.hasObservedUnderruns)

        val unavailableNull = AudioTrackRuntimeSnapshot(
            initialized = true,
            playState = AudioTrackPlayState.PLAYING,
            underrunCount = null
        )
        assertEquals("Tidak tersedia", unavailableNull.underrunLabel)
        assertFalse(unavailableNull.hasObservedUnderruns)

        val unavailableNeg = AudioTrackRuntimeSnapshot(
            initialized = true,
            playState = AudioTrackPlayState.PLAYING,
            underrunCount = -1
        )
        assertEquals("Tidak tersedia", unavailableNeg.underrunLabel)
        assertFalse(unavailableNeg.hasObservedUnderruns)

        val zeroUnderruns = AudioTrackRuntimeSnapshot(
            initialized = true,
            playState = AudioTrackPlayState.PLAYING,
            underrunCount = 0
        )
        assertEquals("0 (sejak AudioTrack ini dibuat)", zeroUnderruns.underrunLabel)
        assertFalse(zeroUnderruns.hasObservedUnderruns)

        val someUnderruns = AudioTrackRuntimeSnapshot(
            initialized = true,
            playState = AudioTrackPlayState.PLAYING,
            underrunCount = 4
        )
        assertEquals("4 kali (sejak AudioTrack ini dibuat)", someUnderruns.underrunLabel)
        assertTrue(someUnderruns.hasObservedUnderruns)
    }
}
