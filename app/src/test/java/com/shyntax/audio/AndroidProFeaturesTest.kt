package com.shyntax.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM unit tests for Paket 1 Android Pro features:
 * - Full PEQ filter topologies (PK / LSC / HSC / LPF / HPF) in EqResponse, RustDspParams, & EqProfileCodec
 * - Per-device AudioRouteBucket mapping
 * - Plain-text privacy-safe diagnostic report export
 * - Ordered playback queue serialization, parsing, and custom resolution
 * - Deterministic SHA-256 manual cover filenames & home-screen widget state formatting
 */
class AndroidProFeaturesTest {

    @Test
    fun peqFilterTypesAffectEqResponseIncludingZeroGainLpfAndHpf() {
        val types = listOf(
            RustFilterType.LOW_SHELF,
            RustFilterType.PEAKING,
            RustFilterType.HIGH_SHELF,
            RustFilterType.LOW_PASS,
            RustFilterType.HIGH_PASS
        )
        val freqs = listOf(100f, 1000f, 8000f, 10000f, 40f)
        val gains = listOf(6.0f, 0.0f, -4.0f, 0.0f, 0.0f)
        val qs = listOf(0.7f, 1.0f, 0.7f, 0.707f, 0.707f)

        // LPF at 10 kHz with 0 dB gain must strongly attenuate 18 kHz
        val at18k = EqResponse.evaluateAt(
            freqHz = 18000.0,
            mode = EqCurveMode.PARAMETRIC,
            eqEnabled = true,
            parametricFrequenciesHz = freqs,
            parametricGainsDb = gains,
            parametricQs = qs,
            parametricFilterTypes = types,
            sampleRateHz = 48000
        )
        // HPF at 40 Hz with 0 dB gain must attenuate 20 Hz even with LSC boost above it
        val lpfOnlyAt18k = EqResponse.evaluateAt(
            freqHz = 18000.0,
            mode = EqCurveMode.PARAMETRIC,
            eqEnabled = true,
            parametricFrequenciesHz = listOf(60f, 250f, 1000f, 4000f, 8000f),
            parametricGainsDb = listOf(0f, 0f, 0f, 0f, 0f),
            parametricQs = listOf(1f, 1f, 1f, 1f, 0.707f),
            parametricFilterTypes = listOf(
                RustFilterType.PEAKING,
                RustFilterType.PEAKING,
                RustFilterType.PEAKING,
                RustFilterType.PEAKING,
                RustFilterType.LOW_PASS
            ),
            sampleRateHz = 48000
        )
        val hpfOnlyAt20 = EqResponse.evaluateAt(
            freqHz = 20.0,
            mode = EqCurveMode.PARAMETRIC,
            eqEnabled = true,
            parametricFrequenciesHz = listOf(80f, 250f, 1000f, 4000f, 12000f),
            parametricGainsDb = listOf(0f, 0f, 0f, 0f, 0f),
            parametricQs = listOf(0.707f, 1f, 1f, 1f, 1f),
            parametricFilterTypes = listOf(
                RustFilterType.HIGH_PASS,
                RustFilterType.PEAKING,
                RustFilterType.PEAKING,
                RustFilterType.PEAKING,
                RustFilterType.PEAKING
            ),
            sampleRateHz = 48000
        )
        val lowShelfAt40 = EqResponse.evaluateAt(
            freqHz = 40.0,
            mode = EqCurveMode.PARAMETRIC,
            eqEnabled = true,
            parametricFrequenciesHz = listOf(120f, 250f, 1000f, 4000f, 12000f),
            parametricGainsDb = listOf(6.0f, 0f, 0f, 0f, 0f),
            parametricQs = listOf(0.7f, 1f, 1f, 1f, 1f),
            parametricFilterTypes = listOf(
                RustFilterType.LOW_SHELF,
                RustFilterType.PEAKING,
                RustFilterType.PEAKING,
                RustFilterType.PEAKING,
                RustFilterType.PEAKING
            ),
            sampleRateHz = 48000
        )

        assertTrue("Expected LPF + HSC to strongly cut 18 kHz, got $at18k dB", at18k < -10.0)
        assertTrue("Expected zero-gain 8 kHz LPF to attenuate 18 kHz, got $lpfOnlyAt18k dB", lpfOnlyAt18k < -10.0)
        assertTrue("Expected zero-gain 80 Hz HPF to attenuate 20 Hz, got $hpfOnlyAt20 dB", hpfOnlyAt20 < -15.0)
        assertTrue("Expected +6 dB 120 Hz LSC to boost 40 Hz, got $lowShelfAt40 dB", lowShelfAt40 > 4.5)
    }

    @Test
    fun eqProfileCodecPreservesAllFivePeqFilterTypesInJsonAndAutoEq() {
        val types = listOf(
            RustFilterType.HIGH_PASS,
            RustFilterType.LOW_SHELF,
            RustFilterType.PEAKING,
            RustFilterType.HIGH_SHELF,
            RustFilterType.LOW_PASS
        )
        val orig = AudioEffectSettings(
            eqEnabled = true,
            eqBandCount = 31,
            eqPreamp = -2.0f,
            eqParametricActive = true,
            parametricFrequencies = listOf(35f, 110f, 1200f, 6500f, 14000f),
            parametricGains = listOf(0f, 3.5f, 0f, -2.5f, 0f),
            parametricQs = listOf(0.71f, 0.8f, 1.5f, 0.7f, 0.71f),
            parametricFilterTypes = types
        )

        val json = EqProfileCodec.exportProfileJson("PEQ 5-Type", orig, limiterEnabled = true)
        assertTrue(json.contains("\"type\":\"HPF\""))
        assertTrue(json.contains("\"type\":\"LSC\""))
        assertTrue(json.contains("\"type\":\"HSC\""))
        assertTrue(json.contains("\"type\":\"LPF\""))

        val imported = EqProfileCodec.importProfileText(json, AudioEffectSettings())
        assertNotNull(imported)
        val restored = imported!!.settings
        assertEquals(RustFilterType.HIGH_PASS, restored.parametricFilterTypes[0])
        assertEquals(RustFilterType.LOW_SHELF, restored.parametricFilterTypes[1])
        assertEquals(RustFilterType.PEAKING, restored.parametricFilterTypes[2])
        assertEquals(RustFilterType.HIGH_SHELF, restored.parametricFilterTypes[3])
        assertEquals(RustFilterType.LOW_PASS, restored.parametricFilterTypes[4])
        assertEquals(35f, restored.parametricFrequencies[0], 0.5f)
        assertEquals(14000f, restored.parametricFrequencies[4], 0.5f)

        val autoEqRaw = """
            Preamp: -3.0 dB
            Filter 1: ON LSC Fc 90 Hz Gain 4.0 dB Q 0.7
            Filter 2: ON HSC Fc 8000 Hz Gain -2.0 dB Q 0.7
            Filter 3: ON LPF Fc 15000 Hz Q 0.71
            Filter 4: ON HPF Fc 30 Hz Q 0.71
        """.trimIndent()
        val parsedAutoEq = EqProfileCodec.importProfileText(autoEqRaw, AudioEffectSettings())
        assertNotNull(parsedAutoEq)
        val s = parsedAutoEq!!.settings
        // parseAutoEqParametric sorts selected filters ascending by frequency (30 -> 90 -> 8000 -> 15000 Hz)
        assertEquals(RustFilterType.HIGH_PASS, s.parametricFilterTypes[0])
        assertEquals(30f, s.parametricFrequencies[0], 0.5f)
        assertEquals(RustFilterType.LOW_SHELF, s.parametricFilterTypes[1])
        assertEquals(90f, s.parametricFrequencies[1], 0.5f)
        assertEquals(4.0f, s.parametricGains[1], 0.01f)
        assertEquals(RustFilterType.HIGH_SHELF, s.parametricFilterTypes[2])
        assertEquals(8000f, s.parametricFrequencies[2], 0.5f)
        assertEquals(-2.0f, s.parametricGains[2], 0.01f)
        assertEquals(RustFilterType.LOW_PASS, s.parametricFilterTypes[3])
        assertEquals(15000f, s.parametricFrequencies[3], 0.5f)
    }

    @Test
    fun audioEffectSettingsHasNonFlatEqAndRustParamsPropagateFilterTypes() {
        val hpfOnly = AudioEffectSettings(
            eqEnabled = true,
            eqParametricActive = true,
            parametricGains = List(5) { 0f },
            parametricFilterTypes = listOf(
                RustFilterType.HIGH_PASS,
                RustFilterType.PEAKING,
                RustFilterType.PEAKING,
                RustFilterType.PEAKING,
                RustFilterType.LOW_PASS
            )
        ).normalized()

        assertTrue("HPF/LPF with 0 dB gain must count as non-flat EQ", hpfOnly.hasNonFlatEq())
        val rustParams = RustDspParams.fromAudioEffectSettings(hpfOnly, limiterEnabled = false)
        assertEquals(RustFilterType.HIGH_PASS, rustParams.parametricBands[0].filterType)
        assertEquals(RustFilterType.LOW_PASS, rustParams.parametricBands[4].filterType)
    }

    @Test
    fun audioRouteBucketMapsAndroidDeviceTypesAccurately() {
        assertEquals(AudioRouteBucket.SPEAKER, AudioRouteBucket.fromDeviceType(null))
        assertEquals(AudioRouteBucket.SPEAKER, AudioRouteBucket.fromDeviceType(AudioDeviceTypes.TYPE_BUILTIN_SPEAKER))
        assertEquals(AudioRouteBucket.WIRED, AudioRouteBucket.fromDeviceType(AudioDeviceTypes.TYPE_WIRED_HEADPHONES))
        assertEquals(AudioRouteBucket.WIRED, AudioRouteBucket.fromDeviceType(AudioDeviceTypes.TYPE_WIRED_HEADSET))
        assertEquals(AudioRouteBucket.BLUETOOTH, AudioRouteBucket.fromDeviceType(AudioDeviceTypes.TYPE_BLUETOOTH_A2DP))
        assertEquals(AudioRouteBucket.BLUETOOTH, AudioRouteBucket.fromDeviceType(AudioDeviceTypes.TYPE_BLE_HEADSET))
        assertEquals(AudioRouteBucket.USB_DAC, AudioRouteBucket.fromDeviceType(AudioDeviceTypes.TYPE_USB_DEVICE))
        assertEquals(AudioRouteBucket.USB_DAC, AudioRouteBucket.fromDeviceType(AudioDeviceTypes.TYPE_USB_HEADSET))
    }

    @Test
    fun diagnosticReportTextContainsAllThreeLayersAndOmitsMacAddresses() {
        val usbDevice = AudioOutputDeviceSnapshot(
            id = 7,
            productName = "FiiO KA13 USB DAC",
            type = AudioDeviceTypes.TYPE_USB_DEVICE,
            sampleRates = listOf(48000, 96000, 192000),
            encodings = listOf(AndroidAudioEncodings.ENCODING_PCM_FLOAT),
            channelCounts = listOf(2)
        )
        val outputLayer = AudioOutputLayer(
            route = AudioRouteResolver.resolve(listOf(usbDevice)),
            routedDeviceCapabilities = AudioCapabilityFormatter.summarize(usbDevice),
            connectedDevices = listOf(usbDevice),
            audioTrack = AudioTrackRuntimeSnapshot.INACTIVE,
            unknownOutputFactsNote = AudioOutputLayer.UNKNOWN_OUTPUT_FACTS_NOTE
        )
        val snapshot = AudioDiagnosticsBuilder.build(
            source = AudioSourceLayer(
                codecOrMime = "FLAC (audio/flac)",
                sampleRateHz = 96000,
                channelCount = 2,
                sourceBitDepth = 24
            ),
            dspStatus = DspRuntimeStatus(),
            limiterEnabled = true,
            playbackSpeed = 1f,
            pitchSemitones = 0,
            output = outputLayer
        )

        val report = snapshot.toDiagnosticReportText(appVersion = "2.0.0-beta.5", deviceModel = "Pixel 9")
        assertTrue(report.contains("[1. SUMBER BERKAS]"))
        assertTrue(report.contains("[2. PROSES DI DALAM APLIKASI]"))
        assertTrue(report.contains("[3. OUTPUT & PERANGKAT ANDROID]"))
        assertTrue(report.contains("FLAC (audio/flac)"))
        assertTrue(report.contains("FiiO KA13 USB DAC"))
        assertTrue(report.contains("2.0.0-beta.5"))
        // Privacy guarantee: no colon-separated Bluetooth MAC patterns
        assertFalse(Regex("""([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}""").containsMatchIn(report))
    }

    @Test
    fun playbackQueuePersistenceSerializesParsesEscapesAndTruncatesAtCap() {
        val special = listOf(
            "content://media/external/audio/media/10",
            "content://com.android.externalstorage/document/primary:Music/Rock \"Live\"\\01.flac",
            "",
            "   ",
            "file:///storage/emulated/0/Audio/Track\t3.wav"
        )
        val serialized = PlaybackQueuePersistence.serializeQueueUris(special)
        val parsed = PlaybackQueuePersistence.parseQueueUris(serialized)
        assertEquals(3, parsed.size)
        assertEquals(special[0], parsed[0])
        assertEquals(special[1], parsed[1])
        assertEquals(special[4], parsed[2])

        // Cap enforcement
        val big = List(600) { "content://track/$it" }
        val cappedJson = PlaybackQueuePersistence.serializeQueueUris(big, maxItems = 500)
        assertEquals(500, PlaybackQueuePersistence.parseQueueUris(cappedJson).size)

        // Malformed inputs never throw
        assertTrue(PlaybackQueuePersistence.parseQueueUris(null).isEmpty())
        assertTrue(PlaybackQueuePersistence.parseQueueUris("not-json").isEmpty())
        assertTrue(PlaybackQueuePersistence.parseQueueUris("[\"unterminated").isEmpty())
    }

    @Test
    fun playbackQueuePersistenceResolvesCustomOrderAndSkipsMissingTracks() {
        val library = listOf("u1", "u2", "u3", "u4")
        val savedOrder = listOf("u4", "u_deleted", "u2", "u1")

        val resolved = PlaybackQueuePersistence.resolveSavedQueueByUri(
            savedUris = savedOrder,
            libraryItems = library,
            activeUri = "u2",
            uriOf = { it }
        )
        assertNotNull(resolved)
        assertEquals(listOf("u4", "u2", "u1"), resolved!!.first)
        assertEquals(1, resolved.second)

        // Returns null when active track is absent from saved queue so caller falls back cleanly
        val missingActive = PlaybackQueuePersistence.resolveSavedQueueByUri(
            savedUris = savedOrder,
            libraryItems = library,
            activeUri = "u3",
            uriOf = { it }
        )
        assertNull(missingActive)
    }

    @Test
    fun manualCoverFileNameIsDeterministicSha256HexAndUniquePerUri() {
        val a1 = ManualCoverStore.coverFileNameForUri("content://media/audio/1")
        val a2 = ManualCoverStore.coverFileNameForUri("content://media/audio/1")
        val b = ManualCoverStore.coverFileNameForUri("content://media/audio/2")

        assertEquals(a1, a2)
        assertNotEquals(a1, b)
        assertTrue(a1.endsWith(".jpg"))
        assertEquals(64 + 4, a1.length)
        assertTrue(a1.removeSuffix(".jpg").all { it in '0'..'9' || it in 'a'..'f' })
    }

    @Test
    fun widgetStateDisplaysSensibleFallbacksAndTrimmedMetadata() {
        val empty = ShyntaxWidgetState()
        assertEquals(ShyntaxWidgetState.DEFAULT_TITLE, empty.displayTitle())
        assertEquals(ShyntaxWidgetState.DEFAULT_ARTIST, empty.displayArtist())

        val active = ShyntaxWidgetState(title = "  Bohemian Rhapsody  ", artist = " Queen ", isPlaying = true)
        assertEquals("Bohemian Rhapsody", active.displayTitle())
        assertEquals("Queen", active.displayArtist())
        assertTrue(active.isPlaying)
    }
}
