package com.shyntax.audio

import kotlin.math.abs

/**
 * Pure JVM audio output diagnostics model, tiered route resolver, device capability
 * formatter, and three-layer diagnostic snapshot (Source / Process / Output).
 *
 * Designed as the stable, UI-agnostic data model for Stage 5 (USB DAC & honest
 * output diagnostics) and ready to be consumed directly by Stage 6 UI refresh
 * without changing semantics.
 *
 * Never stores or displays device addresses (Bluetooth MAC) and never claims
 * bit-perfect, exclusive USB, or verified DAC output rates.
 */

object AudioDeviceTypes {
    const val TYPE_UNKNOWN: Int = 0
    const val TYPE_BUILTIN_EARPIECE: Int = 1
    const val TYPE_BUILTIN_SPEAKER: Int = 2
    const val TYPE_WIRED_HEADSET: Int = 3
    const val TYPE_WIRED_HEADPHONES: Int = 4
    const val TYPE_LINE_ANALOG: Int = 5
    const val TYPE_LINE_DIGITAL: Int = 6
    const val TYPE_BLUETOOTH_SCO: Int = 7
    const val TYPE_BLUETOOTH_A2DP: Int = 8
    const val TYPE_HDMI: Int = 9
    const val TYPE_HDMI_ARC: Int = 10
    const val TYPE_USB_DEVICE: Int = 11
    const val TYPE_USB_ACCESSORY: Int = 12
    const val TYPE_DOCK: Int = 13
    const val TYPE_FM: Int = 14
    const val TYPE_BUILTIN_MIC: Int = 15
    const val TYPE_FM_TUNER: Int = 16
    const val TYPE_TV_TUNER: Int = 17
    const val TYPE_TELEPHONY: Int = 18
    const val TYPE_AUX_LINE: Int = 19
    const val TYPE_IP: Int = 20
    const val TYPE_BUS: Int = 21
    const val TYPE_USB_HEADSET: Int = 22
    const val TYPE_HEARING_AID: Int = 23
    const val TYPE_BUILTIN_SPEAKER_SAFE: Int = 24
    const val TYPE_REMOTE_SUBMIX: Int = 25
    const val TYPE_BLE_HEADSET: Int = 26
    const val TYPE_BLE_SPEAKER: Int = 27
    const val TYPE_HDMI_EARC: Int = 29
    const val TYPE_BLE_BROADCAST: Int = 30
    const val TYPE_DOCK_ANALOG: Int = 31

    fun isUsb(type: Int): Boolean =
        type == TYPE_USB_DEVICE || type == TYPE_USB_HEADSET || type == TYPE_USB_ACCESSORY

    fun isBluetoothMedia(type: Int): Boolean =
        type == TYPE_BLUETOOTH_A2DP ||
            type == TYPE_BLE_HEADSET ||
            type == TYPE_BLE_SPEAKER ||
            type == TYPE_BLE_BROADCAST

    fun isBluetoothAny(type: Int): Boolean =
        isBluetoothMedia(type) || type == TYPE_BLUETOOTH_SCO

    fun isBuiltInSpeaker(type: Int): Boolean =
        type == TYPE_BUILTIN_SPEAKER

    /**
     * External outputs that Android commonly routes USAGE_MEDIA / CONTENT_TYPE_MUSIC to.
     * Deliberately excludes call/VoIP-only endpoints (earpiece, telephony, Bluetooth SCO)
     * and non-music internal sinks (speaker_safe, remote_submix).
     */
    fun isPlausibleExternalMusicOutput(type: Int): Boolean = when (type) {
        TYPE_USB_DEVICE,
        TYPE_USB_HEADSET,
        TYPE_USB_ACCESSORY,
        TYPE_WIRED_HEADSET,
        TYPE_WIRED_HEADPHONES,
        TYPE_BLUETOOTH_A2DP,
        TYPE_BLE_HEADSET,
        TYPE_BLE_SPEAKER,
        TYPE_BLE_BROADCAST,
        TYPE_HDMI,
        TYPE_HDMI_ARC,
        TYPE_HDMI_EARC,
        TYPE_LINE_ANALOG,
        TYPE_LINE_DIGITAL,
        TYPE_AUX_LINE,
        TYPE_DOCK,
        TYPE_DOCK_ANALOG,
        TYPE_HEARING_AID -> true
        else -> false
    }
}

object AndroidAudioEncodings {
    const val ENCODING_INVALID: Int = 0
    const val ENCODING_DEFAULT: Int = 1
    const val ENCODING_PCM_16BIT: Int = 2
    const val ENCODING_PCM_8BIT: Int = 3
    const val ENCODING_PCM_FLOAT: Int = 4
    const val ENCODING_AC3: Int = 5
    const val ENCODING_E_AC3: Int = 6
    const val ENCODING_DTS: Int = 7
    const val ENCODING_DTS_HD: Int = 8
    const val ENCODING_MP3: Int = 9
    const val ENCODING_AAC_LC: Int = 10
    const val ENCODING_AAC_HE_V1: Int = 11
    const val ENCODING_AAC_HE_V2: Int = 12
    const val ENCODING_IEC61937: Int = 13
    const val ENCODING_DOLBY_TRUEHD: Int = 14
    const val ENCODING_AAC_ELD: Int = 15
    const val ENCODING_AAC_XHE: Int = 16
    const val ENCODING_AC4: Int = 17
    const val ENCODING_E_AC3_JOC: Int = 18
    const val ENCODING_DOLBY_MAT: Int = 19
    const val ENCODING_OPUS: Int = 20
    const val ENCODING_PCM_24BIT_PACKED: Int = 21
    const val ENCODING_PCM_32BIT: Int = 22
    const val ENCODING_MPEGH_BL_L3: Int = 23
    const val ENCODING_MPEGH_BL_L4: Int = 24
    const val ENCODING_MPEGH_LC_L3: Int = 25
    const val ENCODING_MPEGH_LC_L4: Int = 26
    const val ENCODING_DTS_UHD: Int = 27
    const val ENCODING_DRA: Int = 28
    const val ENCODING_DTS_HD_MA: Int = 29
    const val ENCODING_DTS_UHD_P2: Int = 30
    const val ENCODING_DSD: Int = 31
}

/**
 * Snapshot of an API 31+ `android.media.AudioProfile`, pairing one encoding with
 * its own supported sample rates and channel masks so combinations are never mixed.
 */
data class AudioDeviceProfileSnapshot(
    val encoding: Int,
    val sampleRates: List<Int> = emptyList(),
    val channelMasks: List<Int> = emptyList(),
    val channelIndexMasks: List<Int> = emptyList()
)

/**
 * Privacy-safe snapshot of an Android output `AudioDeviceInfo`.
 * Intentionally omits `address` (Bluetooth MAC).
 */
data class AudioOutputDeviceSnapshot(
    val id: Int,
    val productName: String?,
    val type: Int,
    val sampleRates: List<Int> = emptyList(),
    val encodings: List<Int> = emptyList(),
    val channelCounts: List<Int> = emptyList(),
    val profiles: List<AudioDeviceProfileSnapshot> = emptyList()
) {
    val isUsb: Boolean
        get() = AudioDeviceTypes.isUsb(type)

    val isBluetoothMedia: Boolean
        get() = AudioDeviceTypes.isBluetoothMedia(type)

    val isBuiltInSpeaker: Boolean
        get() = AudioDeviceTypes.isBuiltInSpeaker(type)

    val isPlausibleExternalMusicOutput: Boolean
        get() = AudioDeviceTypes.isPlausibleExternalMusicOutput(type)
}

object AudioDeviceNaming {
    fun deviceTypeName(type: Int): String = when (type) {
        AudioDeviceTypes.TYPE_BUILTIN_SPEAKER -> "Speaker internal"
        AudioDeviceTypes.TYPE_BUILTIN_EARPIECE -> "Earpiece"
        AudioDeviceTypes.TYPE_BUILTIN_SPEAKER_SAFE -> "Speaker internal (safe)"
        AudioDeviceTypes.TYPE_WIRED_HEADPHONES -> "Headphone kabel"
        AudioDeviceTypes.TYPE_WIRED_HEADSET -> "Headset kabel"
        AudioDeviceTypes.TYPE_USB_DEVICE -> "USB Audio"
        AudioDeviceTypes.TYPE_USB_HEADSET -> "USB Headset / DAC"
        AudioDeviceTypes.TYPE_USB_ACCESSORY -> "Aksesori USB Audio"
        AudioDeviceTypes.TYPE_BLUETOOTH_A2DP -> "Bluetooth A2DP"
        AudioDeviceTypes.TYPE_BLUETOOTH_SCO -> "Bluetooth SCO (panggilan)"
        AudioDeviceTypes.TYPE_BLE_HEADSET -> "Bluetooth LE"
        AudioDeviceTypes.TYPE_BLE_SPEAKER -> "Bluetooth LE Speaker"
        AudioDeviceTypes.TYPE_BLE_BROADCAST -> "Bluetooth LE Broadcast"
        AudioDeviceTypes.TYPE_HDMI -> "HDMI"
        AudioDeviceTypes.TYPE_HDMI_ARC -> "HDMI ARC"
        AudioDeviceTypes.TYPE_HDMI_EARC -> "HDMI eARC"
        AudioDeviceTypes.TYPE_LINE_ANALOG -> "Line out analog"
        AudioDeviceTypes.TYPE_LINE_DIGITAL -> "Line out digital"
        AudioDeviceTypes.TYPE_AUX_LINE -> "AUX Line"
        AudioDeviceTypes.TYPE_DOCK -> "Dock audio"
        AudioDeviceTypes.TYPE_DOCK_ANALOG -> "Dock analog"
        AudioDeviceTypes.TYPE_HEARING_AID -> "Alat bantu dengar"
        AudioDeviceTypes.TYPE_REMOTE_SUBMIX -> "Remote Submix"
        AudioDeviceTypes.TYPE_IP -> "Audio IP"
        AudioDeviceTypes.TYPE_BUS -> "Audio Bus"
        AudioDeviceTypes.TYPE_TELEPHONY -> "Teleponi"
        else -> "Output audio lain ($type)"
    }

    /**
     * Uses [AudioOutputDeviceSnapshot.productName] when non-blank and not equal to
     * the phone's own [deviceModel], otherwise falls back to [deviceTypeName].
     */
    fun displayName(device: AudioOutputDeviceSnapshot, deviceModel: String?): String {
        val rawName = device.productName?.trim().orEmpty()
        val model = deviceModel?.trim().orEmpty()
        val useProductName = rawName.isNotBlank() &&
            (model.isBlank() || !rawName.equals(model, ignoreCase = true))
        return if (useProductName) rawName else deviceTypeName(device.type)
    }

    /**
     * Concise device label suitable for both the Now Playing OUTPUT bar and dialog summary.
     */
    fun compactLabel(device: AudioOutputDeviceSnapshot, deviceModel: String?): String {
        val name = displayName(device, deviceModel)
        val typeLabel = deviceTypeName(device.type)
        return when {
            device.isUsb && name != typeLabel -> "USB • $name"
            device.isBluetoothMedia && name != typeLabel -> "Bluetooth • $name"
            else -> name
        }
    }
}

data class DeviceCapabilitySummary(
    val usesApi31Profiles: Boolean,
    val profileLines: List<String>,
    val sampleRatesLabel: String,
    val encodingsLabel: String,
    val channelsLabel: String,
    val caveatNote: String
)

object AudioCapabilityFormatter {
    const val ANY_SAMPLE_RATE_LABEL: String = "rate sembarang menurut perangkat"
    const val NOT_REPORTED_LABEL: String = "Tidak dilaporkan perangkat"

    fun encodingName(encoding: Int): String = when (encoding) {
        AndroidAudioEncodings.ENCODING_PCM_16BIT -> "PCM 16-bit"
        AndroidAudioEncodings.ENCODING_PCM_8BIT -> "PCM 8-bit"
        AndroidAudioEncodings.ENCODING_PCM_FLOAT -> "PCM Float32"
        AndroidAudioEncodings.ENCODING_PCM_24BIT_PACKED -> "PCM 24-bit packed"
        AndroidAudioEncodings.ENCODING_PCM_32BIT -> "PCM 32-bit"
        AndroidAudioEncodings.ENCODING_AC3 -> "AC-3"
        AndroidAudioEncodings.ENCODING_E_AC3 -> "E-AC-3"
        AndroidAudioEncodings.ENCODING_DTS -> "DTS"
        AndroidAudioEncodings.ENCODING_DTS_HD -> "DTS-HD"
        AndroidAudioEncodings.ENCODING_MP3 -> "MP3"
        AndroidAudioEncodings.ENCODING_AAC_LC -> "AAC LC"
        AndroidAudioEncodings.ENCODING_AAC_HE_V1 -> "AAC HE v1"
        AndroidAudioEncodings.ENCODING_AAC_HE_V2 -> "AAC HE v2"
        AndroidAudioEncodings.ENCODING_IEC61937 -> "IEC61937"
        AndroidAudioEncodings.ENCODING_DOLBY_TRUEHD -> "Dolby TrueHD"
        AndroidAudioEncodings.ENCODING_AAC_ELD -> "AAC ELD"
        AndroidAudioEncodings.ENCODING_AAC_XHE -> "AAC xHE"
        AndroidAudioEncodings.ENCODING_AC4 -> "AC-4"
        AndroidAudioEncodings.ENCODING_E_AC3_JOC -> "E-AC-3 JOC"
        AndroidAudioEncodings.ENCODING_DOLBY_MAT -> "Dolby MAT"
        AndroidAudioEncodings.ENCODING_OPUS -> "Opus"
        AndroidAudioEncodings.ENCODING_MPEGH_BL_L3 -> "MPEG-H BL L3"
        AndroidAudioEncodings.ENCODING_MPEGH_BL_L4 -> "MPEG-H BL L4"
        AndroidAudioEncodings.ENCODING_MPEGH_LC_L3 -> "MPEG-H LC L3"
        AndroidAudioEncodings.ENCODING_MPEGH_LC_L4 -> "MPEG-H LC L4"
        AndroidAudioEncodings.ENCODING_DTS_UHD -> "DTS:X / UHD"
        AndroidAudioEncodings.ENCODING_DRA -> "DRA"
        AndroidAudioEncodings.ENCODING_DTS_HD_MA -> "DTS-HD MA"
        AndroidAudioEncodings.ENCODING_DTS_UHD_P2 -> "DTS UHD P2"
        AndroidAudioEncodings.ENCODING_DSD -> "DSD"
        AndroidAudioEncodings.ENCODING_DEFAULT -> "Default"
        AndroidAudioEncodings.ENCODING_INVALID -> "Tidak valid"
        else -> "Encoding #$encoding"
    }

    fun formatRateHz(rateHz: Int): String = when {
        rateHz <= 0 -> "Tidak diketahui"
        rateHz < 1000 -> "$rateHz Hz"
        rateHz % 1000 == 0 -> "${rateHz / 1000} kHz"
        rateHz % 100 == 0 -> "${rateHz / 1000},${(rateHz % 1000) / 100} kHz"
        else -> "$rateHz Hz"
    }

    /**
     * In Android's `AudioDeviceInfo.getSampleRates()` / `AudioProfile.getSampleRates()`,
     * an empty array explicitly means the device reports accepting arbitrary sample rates
     * (neither "unknown" nor proof that any specific rate reaches the DAC hardware).
     */
    fun formatSampleRates(rates: List<Int>): String {
        val cleaned = rates.filter { it > 0 }.distinct().sorted()
        if (cleaned.isEmpty()) return ANY_SAMPLE_RATE_LABEL
        return cleaned.joinToString(", ") { formatRateHz(it) }
    }

    fun formatEncodings(encodings: List<Int>): String {
        val cleaned = encodings.filter { it > 0 }.distinct().sorted()
        if (cleaned.isEmpty()) return NOT_REPORTED_LABEL
        return cleaned.joinToString(", ") { encodingName(it) }
    }

    fun formatChannelCounts(channelCounts: List<Int>): String {
        val cleaned = channelCounts.filter { it > 0 }.distinct().sorted()
        if (cleaned.isEmpty()) return NOT_REPORTED_LABEL
        return cleaned.joinToString(", ") { "$it ch" }
    }

    fun formatChannelMasks(
        channelMasks: List<Int>,
        channelIndexMasks: List<Int> = emptyList()
    ): String {
        val counts = (channelMasks + channelIndexMasks)
            .filter { it > 0 }
            .map { Integer.bitCount(it) }
            .filter { it > 0 }
            .distinct()
            .sorted()
        if (counts.isEmpty()) return NOT_REPORTED_LABEL
        return counts.joinToString(", ") { "$it ch" }
    }

    /**
     * Formats API 31+ `AudioProfile` entries without ever mixing sample rates or
     * channel masks across different encodings.
     */
    fun formatProfiles(profiles: List<AudioDeviceProfileSnapshot>): List<String> {
        if (profiles.isEmpty()) return emptyList()
        return profiles.map { profile ->
            val enc = encodingName(profile.encoding)
            val rates = formatSampleRates(profile.sampleRates)
            val channels = formatChannelMasks(profile.channelMasks, profile.channelIndexMasks)
            if (channels == NOT_REPORTED_LABEL) {
                "$enc • $rates"
            } else {
                "$enc • $rates • $channels"
            }
        }.distinct()
    }

    fun summarize(device: AudioOutputDeviceSnapshot): DeviceCapabilitySummary {
        val profileLines = formatProfiles(device.profiles)
        val usesProfiles = profileLines.isNotEmpty()
        val ratesLabel = formatSampleRates(device.sampleRates)
        val encodingsLabel = formatEncodings(device.encodings)
        val channelsLabel = formatChannelCounts(device.channelCounts)
        val caveat = if (usesProfiles) {
            "Profil API 31+ memasangkan encoding dengan rate dan kanal masing-masing; ini laporan kemampuan perangkat ke Android, bukan bukti rate akhir yang mencapai DAC."
        } else {
            "Daftar datar API 23+ melaporkan rate, encoding, dan kanal secara terpisah sehingga tidak menjamin seluruh kombinasinya didukung sekaligus."
        }
        return DeviceCapabilitySummary(
            usesApi31Profiles = usesProfiles,
            profileLines = profileLines,
            sampleRatesLabel = ratesLabel,
            encodingsLabel = encodingsLabel,
            channelsLabel = channelsLabel,
            caveatNote = caveat
        )
    }
}

enum class AudioTrackPlayState(val label: String) {
    UNINITIALIZED("Belum terinisialisasi"),
    STOPPED("Berhenti"),
    PAUSED("Dijeda"),
    PLAYING("Sedang memutar")
}

/**
 * Pure snapshot of what Media3's active Android `AudioTrack` reports.
 * A track whose state is not `STATE_INITIALIZED` must never be treated as active.
 */
data class AudioTrackRuntimeSnapshot(
    val initialized: Boolean = false,
    val playState: AudioTrackPlayState = AudioTrackPlayState.UNINITIALIZED,
    val sampleRateHz: Int = 0,
    val encoding: Int = AndroidAudioEncodings.ENCODING_INVALID,
    val channelCount: Int = 0,
    val bufferSizeInFrames: Int = 0,
    val audioSessionId: Int = 0,
    val routedDevice: AudioOutputDeviceSnapshot? = null,
    val underrunCount: Int? = null
) {
    val isActivelyPlaying: Boolean
        get() = initialized && playState == AudioTrackPlayState.PLAYING

    val hasObservedUnderruns: Boolean
        get() = initialized && (underrunCount ?: 0) > 0

    val formatLabel: String
        get() {
            if (!initialized || sampleRateHz <= 0 || channelCount <= 0) {
                return "Belum ada aliran AudioTrack aktif"
            }
            val encName = if (encoding > 0) AudioCapabilityFormatter.encodingName(encoding) else "Encoding tidak diketahui"
            return "${AudioCapabilityFormatter.formatRateHz(sampleRateHz)} • $channelCount ch • $encName"
        }

    val bufferLabel: String
        get() {
            if (!initialized || bufferSizeInFrames <= 0) return "Tidak tersedia"
            return if (sampleRateHz > 0) {
                val ms = (bufferSizeInFrames * 1000.0) / sampleRateHz.toDouble()
                "$bufferSizeInFrames frame (~${formatOneDecimal(ms)} ms)"
            } else {
                "$bufferSizeInFrames frame"
            }
        }

    val underrunLabel: String
        get() = when {
            !initialized -> "Tidak ada aliran aktif"
            underrunCount == null || underrunCount < 0 -> "Tidak tersedia"
            underrunCount == 0 -> "0 (sejak AudioTrack ini dibuat)"
            else -> "$underrunCount kali (sejak AudioTrack ini dibuat)"
        }

    val stateLabel: String
        get() = if (!initialized) {
            "Tidak ada aliran aktif"
        } else {
            playState.label
        }

    companion object {
        val INACTIVE = AudioTrackRuntimeSnapshot()

        private fun formatOneDecimal(value: Double): String {
            val tenths = kotlin.math.round(value * 10.0).toLong()
            val whole = tenths / 10L
            val frac = abs(tenths % 10L)
            return "$whole,$frac"
        }
    }
}

enum class RouteEvidenceTier(
    val label: String,
    val isConfirmedActual: Boolean
) {
    ACTUAL_AUDIO_TRACK("Aktual (rute AudioTrack)", isConfirmedActual = true),
    ANTICIPATED_API33("Diperkirakan sistem untuk musik (API 33+)", isConfirmedActual = false),
    ESTIMATED_DEVICE_LIST("Perkiraan dari daftar perangkat", isConfirmedActual = false),
    AMBIGUOUS("Ambigu (lebih dari satu keluaran eksternal)", isConfirmedActual = false),
    UNKNOWN("Tidak diketahui", isConfirmedActual = false)
}

data class AudioRouteResolution(
    val device: AudioOutputDeviceSnapshot?,
    val candidateDevices: List<AudioOutputDeviceSnapshot>,
    val evidenceTier: RouteEvidenceTier,
    val displayLabel: String,
    val playerBarLabel: String,
    val explanation: String
)

/**
 * Tiered, pure JVM route resolver replacing the old static-priority heuristic.
 *
 * Evidence tiers (highest to lowest):
 * 1. [RouteEvidenceTier.ACTUAL_AUDIO_TRACK]: valid `AudioTrack.getRoutedDevice()` while
 *    our own `AudioTrack` is `STATE_INITIALIZED` AND `PLAYSTATE_PLAYING`, AND that device
 *    is still present in [connectedDevices].
 * 2. [RouteEvidenceTier.ANTICIPATED_API33]: when not playing (or routed device absent),
 *    Android 13+ `AudioManager.getAudioDevicesForAttributes(USAGE_MEDIA + CONTENT_TYPE_MUSIC)`.
 * 3. [RouteEvidenceTier.ESTIMATED_DEVICE_LIST] / [RouteEvidenceTier.AMBIGUOUS]: below API 33
 *    (or when API 33 returns empty) without an active playing stream:
 *    - > 1 plausible external music outputs (e.g. Bluetooth + USB DAC) -> [AMBIGUOUS].
 *    - 1 plausible external music output -> [ESTIMATED_DEVICE_LIST] with estimate marker.
 *    - 0 external outputs + built-in speaker present -> [ESTIMATED_DEVICE_LIST] speaker.
 * 4. [RouteEvidenceTier.UNKNOWN]: empty device list or no plausible music output.
 */
object AudioRouteResolver {
    private enum class MissingActualRouteReason {
        NOT_PLAYING,
        PLAYING_ROUTED_NULL,
        PLAYING_ROUTED_NOT_CONNECTED
    }

    fun resolve(
        connectedDevices: List<AudioOutputDeviceSnapshot>,
        audioTrack: AudioTrackRuntimeSnapshot = AudioTrackRuntimeSnapshot.INACTIVE,
        api33AnticipatedDevices: List<AudioOutputDeviceSnapshot>? = null,
        apiLevel: Int = 26,
        deviceModel: String? = null
    ): AudioRouteResolution {
        val connectedById = connectedDevices.associateBy { it.id }

        // Tier 1: Actual routed device reported by our live playing AudioTrack.
        val routed = audioTrack.routedDevice
        if (audioTrack.isActivelyPlaying && routed != null && connectedById.containsKey(routed.id)) {
            val freshDevice = connectedById[routed.id] ?: routed
            val compact = AudioDeviceNaming.compactLabel(freshDevice, deviceModel)
            return AudioRouteResolution(
                device = freshDevice,
                candidateDevices = listOf(freshDevice),
                evidenceTier = RouteEvidenceTier.ACTUAL_AUDIO_TRACK,
                displayLabel = compact,
                playerBarLabel = compact,
                explanation = "Dilaporkan langsung oleh AudioTrack.getRoutedDevice() selagi aliran pemutar sedang bermain."
            )
        }

        val missingReason = when {
            !audioTrack.isActivelyPlaying -> MissingActualRouteReason.NOT_PLAYING
            routed == null -> MissingActualRouteReason.PLAYING_ROUTED_NULL
            else -> MissingActualRouteReason.PLAYING_ROUTED_NOT_CONNECTED
        }

        // Empty connected device list -> cannot claim any active or estimated device.
        if (connectedDevices.isEmpty()) {
            val explanation = when (missingReason) {
                MissingActualRouteReason.NOT_PLAYING ->
                    "Android tidak melaporkan perangkat output yang terhubung saat ini."
                MissingActualRouteReason.PLAYING_ROUTED_NULL ->
                    "Aliran AudioTrack sedang bermain tetapi Android belum melaporkan rute aktualnya, dan daftar perangkat output terhubung saat ini kosong."
                MissingActualRouteReason.PLAYING_ROUTED_NOT_CONNECTED ->
                    "Aliran AudioTrack sedang bermain tetapi perangkat rute terakhir sudah tidak ada di daftar perangkat terhubung (daftar perangkat output saat ini kosong)."
            }
            return AudioRouteResolution(
                device = null,
                candidateDevices = emptyList(),
                evidenceTier = RouteEvidenceTier.UNKNOWN,
                displayLabel = "Tidak diketahui",
                playerBarLabel = "Output tidak diketahui",
                explanation = explanation
            )
        }

        // Tier 2: API 33+ anticipatory routing for USAGE_MEDIA + CONTENT_TYPE_MUSIC.
        if (apiLevel >= 33 && !api33AnticipatedDevices.isNullOrEmpty()) {
            val matchedAnticipated = api33AnticipatedDevices
                .mapNotNull { candidate -> connectedById[candidate.id] }
                .distinctBy { it.id }
            if (matchedAnticipated.isNotEmpty()) {
                val primary = matchedAnticipated.first()
                val compact = AudioDeviceNaming.compactLabel(primary, deviceModel)
                val extraCount = matchedAnticipated.size - 1
                val display = if (extraCount > 0) {
                    "$compact (+$extraCount kandidat)"
                } else {
                    compact
                }
                val reasonClause = when (missingReason) {
                    MissingActualRouteReason.NOT_PLAYING ->
                        "karena belum ada aliran AudioTrack yang sedang bermain"
                    MissingActualRouteReason.PLAYING_ROUTED_NULL ->
                        "karena aliran AudioTrack sedang bermain tetapi Android belum melaporkan rute aktualnya"
                    MissingActualRouteReason.PLAYING_ROUTED_NOT_CONNECTED ->
                        "karena aliran AudioTrack sedang bermain tetapi perangkat rute terakhir sudah tidak ada di daftar perangkat terhubung"
                }
                val tailClause = when {
                    extraCount > 0 ->
                        "sistem melaporkan ${matchedAnticipated.size} perangkat kandidat."
                    missingReason == MissingActualRouteReason.NOT_PLAYING ->
                        "bukan bukti aliran sedang berbunyi di perangkat tersebut."
                    else ->
                        "belum merupakan konfirmasi rute aktual dari AudioTrack."
                }
                return AudioRouteResolution(
                    device = primary,
                    candidateDevices = matchedAnticipated,
                    evidenceTier = RouteEvidenceTier.ANTICIPATED_API33,
                    displayLabel = display,
                    playerBarLabel = "$compact (perkiraan)",
                    explanation = "Diperkirakan Android 13+ (getAudioDevicesForAttributes untuk musik) $reasonClause; $tailClause"
                )
            }
        }

        // Tier 3: Device-list estimation (below API 33, or API 33 returned empty).
        val externalMusic = connectedDevices
            .filter { it.isPlausibleExternalMusicOutput }
            .distinctBy { it.id }

        if (externalMusic.size > 1) {
            val names = externalMusic.joinToString(", ") {
                AudioDeviceNaming.compactLabel(it, deviceModel)
            }
            val explanation = when (missingReason) {
                MissingActualRouteReason.NOT_PLAYING ->
                    "Terdapat beberapa keluaran eksternal sekaligus ($names) dan belum ada aliran AudioTrack yang sedang bermain. Android di versi ini tidak memastikan keluaran mana yang akan dipilih sebelum pemutaran berjalan."
                MissingActualRouteReason.PLAYING_ROUTED_NULL ->
                    "Terdapat beberapa keluaran eksternal sekaligus ($names); aliran AudioTrack sedang bermain tetapi Android belum melaporkan rute aktualnya, sehingga perangkat aktif belum dapat dipastikan."
                MissingActualRouteReason.PLAYING_ROUTED_NOT_CONNECTED ->
                    "Terdapat beberapa keluaran eksternal sekaligus ($names); aliran AudioTrack sedang bermain tetapi perangkat rute terakhir sudah tidak ada di daftar perangkat terhubung, sehingga perangkat aktif belum dapat dipastikan."
            }
            return AudioRouteResolution(
                device = null,
                candidateDevices = externalMusic,
                evidenceTier = RouteEvidenceTier.AMBIGUOUS,
                displayLabel = "Ambigu (${externalMusic.size} keluaran eksternal)",
                playerBarLabel = "Ambigu (${externalMusic.size} output)",
                explanation = explanation
            )
        }

        if (externalMusic.size == 1) {
            val onlyExternal = externalMusic.first()
            val compact = AudioDeviceNaming.compactLabel(onlyExternal, deviceModel)
            val explanation = when (missingReason) {
                MissingActualRouteReason.NOT_PLAYING ->
                    "Perkiraan dari daftar perangkat terhubung karena hanya satu keluaran eksternal musik yang tersedia dan belum ada aliran AudioTrack yang sedang bermain."
                MissingActualRouteReason.PLAYING_ROUTED_NULL ->
                    "Perkiraan dari daftar perangkat terhubung karena hanya satu keluaran eksternal musik yang tersedia; aliran AudioTrack sedang bermain tetapi Android belum melaporkan rute aktualnya."
                MissingActualRouteReason.PLAYING_ROUTED_NOT_CONNECTED ->
                    "Perkiraan dari daftar perangkat terhubung karena hanya satu keluaran eksternal musik yang tersedia; aliran AudioTrack sedang bermain tetapi perangkat rute terakhir sudah tidak ada di daftar perangkat terhubung."
            }
            return AudioRouteResolution(
                device = onlyExternal,
                candidateDevices = listOf(onlyExternal),
                evidenceTier = RouteEvidenceTier.ESTIMATED_DEVICE_LIST,
                displayLabel = compact,
                playerBarLabel = "$compact (perkiraan)",
                explanation = explanation
            )
        }

        val speaker = connectedDevices.firstOrNull { it.isBuiltInSpeaker }
        if (speaker != null) {
            val label = AudioDeviceNaming.deviceTypeName(speaker.type)
            val explanation = when (missingReason) {
                MissingActualRouteReason.NOT_PLAYING ->
                    "Perkiraan dari daftar perangkat terhubung karena hanya speaker internal yang tersedia sebagai keluaran musik dan belum ada aliran AudioTrack yang sedang bermain."
                MissingActualRouteReason.PLAYING_ROUTED_NULL ->
                    "Perkiraan dari daftar perangkat terhubung karena hanya speaker internal yang tersedia sebagai keluaran musik; aliran AudioTrack sedang bermain tetapi Android belum melaporkan rute aktualnya."
                MissingActualRouteReason.PLAYING_ROUTED_NOT_CONNECTED ->
                    "Perkiraan dari daftar perangkat terhubung karena hanya speaker internal yang tersedia sebagai keluaran musik; aliran AudioTrack sedang bermain tetapi perangkat rute terakhir sudah tidak ada di daftar perangkat terhubung."
            }
            return AudioRouteResolution(
                device = speaker,
                candidateDevices = listOf(speaker),
                evidenceTier = RouteEvidenceTier.ESTIMATED_DEVICE_LIST,
                displayLabel = label,
                playerBarLabel = "$label (perkiraan)",
                explanation = explanation
            )
        }

        val unknownExplanation = when (missingReason) {
            MissingActualRouteReason.NOT_PLAYING ->
                "Tidak ditemukan perangkat keluaran musik yang dapat dipastikan dari daftar perangkat Android."
            MissingActualRouteReason.PLAYING_ROUTED_NULL ->
                "Aliran AudioTrack sedang bermain tetapi Android belum melaporkan rute aktualnya, dan tidak ditemukan perangkat keluaran musik yang dapat dipastikan dari daftar perangkat."
            MissingActualRouteReason.PLAYING_ROUTED_NOT_CONNECTED ->
                "Aliran AudioTrack sedang bermain tetapi perangkat rute terakhir sudah tidak ada di daftar perangkat terhubung, dan tidak ditemukan perangkat keluaran musik pengganti yang dapat dipastikan."
        }
        return AudioRouteResolution(
            device = null,
            candidateDevices = emptyList(),
            evidenceTier = RouteEvidenceTier.UNKNOWN,
            displayLabel = "Tidak diketahui",
            playerBarLabel = "Output tidak diketahui",
            explanation = unknownExplanation
        )
    }
}

/**
 * Bounded one-shot follow-up scheduler for catching late `AudioTrack.play()` / initial
 * OEM routing without polling forever or polling while idle.
 *
 * Hard bounds:
 * - Executes at most [delaysMs.size] follow-up ticks (default: 3 ticks at 150 ms, 500 ms, 1500 ms).
 * - Each [schedule] call cancels and replaces any previous sequence so hints never stack.
 * - Stops early as soon as [onTick] returns `true` (e.g. actual route confirmed or track detached)
 *   or when [cancel] is called (pause, stop, release, detach, or monitor shutdown).
 */
internal class BoundedFollowUpScheduler(
    private val delaysMs: LongArray = DEFAULT_DELAYS_MS,
    private val postDelayed: (delayMs: Long, action: Runnable) -> Unit,
    private val removeCallbacks: (action: Runnable) -> Unit
) {
    private var generation: Long = 0L
    private var activeRunnable: Runnable? = null

    val hasPendingWork: Boolean
        get() = activeRunnable != null

    fun schedule(onTick: () -> Boolean) {
        cancel()
        if (delaysMs.isEmpty()) return
        val gen = generation
        scheduleStep(gen, stepIndex = 0, previousElapsedMs = 0L, onTick = onTick)
    }

    fun cancel() {
        generation++
        val pending = activeRunnable
        activeRunnable = null
        if (pending != null) {
            removeCallbacks(pending)
        }
    }

    private fun scheduleStep(
        gen: Long,
        stepIndex: Int,
        previousElapsedMs: Long,
        onTick: () -> Boolean
    ) {
        if (stepIndex >= delaysMs.size) {
            activeRunnable = null
            return
        }
        val targetElapsedMs = delaysMs[stepIndex]
        val deltaMs = (targetElapsedMs - previousElapsedMs).coerceAtLeast(1L)
        val runnable = Runnable {
            if (gen != generation) return@Runnable
            activeRunnable = null
            val done = onTick()
            if (!done && gen == generation) {
                scheduleStep(gen, stepIndex + 1, targetElapsedMs, onTick)
            }
        }
        activeRunnable = runnable
        postDelayed(deltaMs, runnable)
    }

    companion object {
        /** Maximum 3 follow-up checks spanning 1.5 seconds after attach / active lifecycle hint. */
        val DEFAULT_DELAYS_MS: LongArray = longArrayOf(150L, 500L, 1500L)
    }
}

// =============================================================================
// Three-Layer Honest Diagnostic Model (Source / Process / Output)
// =============================================================================

enum class SourceMetadataOrigin(val label: String) {
    PLAYER_TRACKS("Extractor Media3 (track dimuat pemutar)"),
    AIFF_HEADER_PARSER("Parser header AIFF/AIFF-C"),
    ANDROID_MEDIA_EXTRACTOR("MediaExtractor Android"),
    UNLOADED_REQUIRES_PLAYBACK("Menunggu lagu dimuat pemutar"),
    NONE("Belum ada lagu")
}

/**
 * Layer 1 — Source file facts only.
 * [sourceBitDepth] is populated ONLY when the source container/header genuinely states
 * an integer PCM bit depth (never inferred from a Float32 decoder output).
 */
data class AudioSourceLayer(
    val trackUri: String? = null,
    val codecOrMime: String = "Belum tersedia",
    val containerLabel: String? = null,
    val sampleRateHz: Int? = null,
    val channelCount: Int? = null,
    val sourceBitDepth: Int? = null,
    val bitrateBps: Int? = null,
    val metadataOrigin: SourceMetadataOrigin = SourceMetadataOrigin.NONE,
    val detailNote: String = "Pilih dan putar file audio untuk membaca metadata.",
    val trackMetadataSourceLabel: String? = null
) {
    /**
     * Source-only Hi-Res classification: strictly based on source sample rate > 48 kHz
     * or a genuinely known source bit depth >= 24. Never triggered by decoder Float32.
     */
    val isSourceHiRes: Boolean
        get() = (sampleRateHz != null && sampleRateHz > 48_000) ||
            (sourceBitDepth != null && sourceBitDepth >= 24)

    val profileLabel: String
        get() {
            val lower = codecOrMime.lowercase()
            return when {
                lower.contains("flac") ||
                    lower.contains("alac") ||
                    lower.contains("wav") ||
                    lower.contains("raw") ||
                    lower.contains("aiff") ||
                    lower.contains("ape") ||
                    lower.contains("wavpack") ||
                    lower.contains("pcm") -> "Format lossless / PCM sumber"
                lower.contains("mpeg") ||
                    lower.contains("mp3") ||
                    lower.contains("aac") ||
                    lower.contains("mp4") ||
                    lower.contains("ogg") ||
                    lower.contains("vorbis") ||
                    lower.contains("opus") ||
                    lower.contains("ulaw") ||
                    lower.contains("g711") ||
                    lower.contains("alaw") -> "Format terkompresi"
                else -> "Format belum diklasifikasikan"
            }
        }

    val sampleRateLabel: String
        get() = sampleRateHz?.let { "$it Hz (${AudioCapabilityFormatter.formatRateHz(it)})" }
            ?: "Tidak diketahui"

    val compactSampleRateLabel: String
        get() = sampleRateHz?.let { AudioCapabilityFormatter.formatRateHz(it) } ?: "—"

    val bitDepthLabel: String
        get() = sourceBitDepth?.let { "$it-bit (sumber)" } ?: "Tidak dilaporkan sumber"

    val channelLabel: String
        get() = channelCount?.let { "$it ch" } ?: "Tidak diketahui"

    val bitrateLabel: String
        get() = bitrateBps?.takeIf { it > 0 }?.let { "${it / 1000} kbps" } ?: "Tidak tersedia"

    companion object {
        val EMPTY = AudioSourceLayer()
    }
}

data class AudioAnalysisSnapshot(
    val peakDb: Float = -120f,
    val rmsDb: Float = -120f,
    val clippingSamples: Long = 0L
)

/**
 * Layer 2 — In-app audio processing status derived directly from [DspRuntimeStatus]
 * (single source of truth) plus limiter toggle, Media3 speed/pitch, and analyzer meter.
 */
data class AudioProcessLayer(
    val dspStatus: DspRuntimeStatus,
    val hasActivePcmStream: Boolean,
    val decoderPcmFormatLabel: String,
    val resamplerActive: Boolean,
    val resamplerSummary: String,
    val androidSessionEffectsLabel: String,
    val limiterEnabled: Boolean,
    val limiterEffectiveLabel: String,
    val playbackSpeed: Float,
    val pitchSemitones: Int,
    val speedOrPitchModified: Boolean,
    val speedPitchLabel: String,
    val bypassStatusNote: String?,
    val analysis: AudioAnalysisSnapshot,
    val analyzerPositionNote: String
)

/**
 * Layer 3 — Output routing, device capabilities, AudioTrack format handed to Android,
 * and explicit statement of what Android public APIs cannot verify.
 */
data class AudioOutputLayer(
    val route: AudioRouteResolution,
    val routedDeviceCapabilities: DeviceCapabilitySummary?,
    val connectedDevices: List<AudioOutputDeviceSnapshot>,
    val audioTrack: AudioTrackRuntimeSnapshot,
    val unknownOutputFactsNote: String,
    val bitPerfect: BitPerfectRuntimeSnapshot = BitPerfectRuntimeSnapshot.INITIAL
) {
    companion object {
        const val UNKNOWN_OUTPUT_FACTS_NOTE: String =
            "Yang tidak dapat dibaca lewat API publik Android: laju sampel dan encoding akhir pada perangkat keras DAC, serta apakah mixer Android (AudioFlinger) melakukan resampling ulang sesudah AudioTrack."

        val INITIAL = AudioOutputLayer(
            route = AudioRouteResolver.resolve(emptyList()),
            routedDeviceCapabilities = null,
            connectedDevices = emptyList(),
            audioTrack = AudioTrackRuntimeSnapshot.INACTIVE,
            unknownOutputFactsNote = UNKNOWN_OUTPUT_FACTS_NOTE,
            bitPerfect = BitPerfectRuntimeSnapshot.INITIAL
        )
    }
}

/**
 * Complete three-layer diagnostic snapshot ready for both current [HiResAudioDialog]
 * and future Stage 6 UI refresh.
 */
data class AudioDiagnosticSnapshot(
    val source: AudioSourceLayer,
    val process: AudioProcessLayer,
    val output: AudioOutputLayer
)

object AudioDiagnosticsBuilder {
    const val ANALYZER_POSITION_NOTE: String =
        "Peak, RMS, dan clipping dihitung dari PCM sesudah processor internal aplikasi, sebelum AudioTrack dan efek sesi Android."

    fun build(
        source: AudioSourceLayer,
        dspStatus: DspRuntimeStatus,
        limiterEnabled: Boolean,
        playbackSpeed: Float,
        pitchSemitones: Int,
        analysis: AudioAnalysisSnapshot = AudioAnalysisSnapshot(),
        output: AudioOutputLayer
    ): AudioDiagnosticSnapshot {
        val process = buildProcessLayer(
            dspStatus = dspStatus,
            limiterEnabled = limiterEnabled,
            playbackSpeed = playbackSpeed,
            pitchSemitones = pitchSemitones,
            analysis = analysis
        )
        return AudioDiagnosticSnapshot(
            source = source,
            process = process,
            output = output
        )
    }

    fun buildProcessLayer(
        dspStatus: DspRuntimeStatus,
        limiterEnabled: Boolean,
        playbackSpeed: Float,
        pitchSemitones: Int,
        analysis: AudioAnalysisSnapshot = AudioAnalysisSnapshot()
    ): AudioProcessLayer {
        val safeSpeed = if (playbackSpeed.isFinite() && playbackSpeed > 0f) playbackSpeed else 1f
        val safePitch = pitchSemitones.coerceIn(-12, 12)
        val speedOrPitchModified = abs(safeSpeed - 1.0f) > 0.001f || safePitch != 0

        val resampler = dspStatus.resampler
        val hasActivePcmStream = dspStatus.streamConfigured || resampler.configured
        val resamplerActive = resampler.configured &&
            resampler.activeEngine != ActiveResamplerEngine.NONE

        val decoderPcmFormatLabel = when {
            !hasActivePcmStream -> "Belum ada aliran PCM aktif"
            resampler.configured && resampler.inputSampleRate > 0 -> {
                val encLabel = encodingFromMedia3OrAndroid(resampler.activePcmEncoding)
                val chPart = if (dspStatus.channelCount > 0) " • ${dspStatus.channelCount} ch" else ""
                "${AudioCapabilityFormatter.formatRateHz(resampler.inputSampleRate)}$chPart • $encLabel"
            }
            dspStatus.streamConfigured && dspStatus.sampleRate > 0 -> dspStatus.formatLabel
            else -> "Belum ada aliran PCM aktif"
        }

        val resamplerSummary = when {
            !resampler.configured -> "Belum ada aliran aktif (${resampler.requestedSettings.summaryLabel()})"
            resamplerActive -> "${resampler.activeEngine.label} (${resampler.rateTransitionLabel})"
            else -> "${resampler.activeEngine.label} (${resampler.rateTransitionLabel})"
        }

        val androidSessionEffectsLabel = when {
            dspStatus.legacyEqAllowed && dspStatus.legacyDspAllowed -> "Diizinkan (mode Legacy)"
            dspStatus.effectiveMode == EffectiveDspMode.NATIVE -> "Nonaktif (digantikan Rust sebelum AudioTrack)"
            else -> "Nonaktif (Bypass)"
        }

        val limiterEffectiveLabel = when {
            !limiterEnabled -> "Nonaktif"
            dspStatus.effectiveMode == EffectiveDspMode.BYPASS -> "Dilewati (mode Bypass)"
            dspStatus.effectiveMode == EffectiveDspMode.NATIVE -> "Aktif (Rust PeakLimiter -1 dBFS)"
            else -> "Aktif (Kotlin Limiter -1 dBFS)"
        }

        // Sonic only handles PCM16; Media3 forces speed/pitch back to 1.0 for float output, so
        // a Float32/hi-res stream must not be credited with tempo/pitch processing.
        val activeStreamEncoding = when {
            dspStatus.streamConfigured && dspStatus.pcmEncoding != DspRuntimeStatus.ENCODING_NONE ->
                dspStatus.pcmEncoding
            resampler.configured && resampler.activePcmEncoding != DspRuntimeStatus.ENCODING_NONE ->
                resampler.activePcmEncoding
            else -> null
        }
        val sonicSkipsStream = activeStreamEncoding != null &&
            activeStreamEncoding != AndroidAudioEncodings.ENCODING_PCM_16BIT

        val speedPitchLabel = if (!speedOrPitchModified) {
            "1,00x • 0 semitone (tanpa proses Sonic)"
        } else {
            val pitchSign = if (safePitch > 0) "+$safePitch" else "$safePitch"
            if (sonicSkipsStream) {
                "${formatTwoDecimals(safeSpeed)}x • $pitchSign semitone (tidak diterapkan: Sonic Media3 tidak memproses Float32/hi-res)"
            } else {
                "${formatTwoDecimals(safeSpeed)}x • $pitchSign semitone (diproses Media3 Sonic)"
            }
        }

        val bypassNote = if (dspStatus.effectiveMode == EffectiveDspMode.BYPASS) {
            buildBypassNote(
                hasActivePcmStream = hasActivePcmStream,
                resamplerActive = resamplerActive,
                resampler = resampler,
                speedOrPitchModified = speedOrPitchModified,
                sonicSkipsStream = sonicSkipsStream,
                safeSpeed = safeSpeed,
                safePitch = safePitch
            )
        } else {
            null
        }

        return AudioProcessLayer(
            dspStatus = dspStatus,
            hasActivePcmStream = hasActivePcmStream,
            decoderPcmFormatLabel = decoderPcmFormatLabel,
            resamplerActive = resamplerActive,
            resamplerSummary = resamplerSummary,
            androidSessionEffectsLabel = androidSessionEffectsLabel,
            limiterEnabled = limiterEnabled,
            limiterEffectiveLabel = limiterEffectiveLabel,
            playbackSpeed = safeSpeed,
            pitchSemitones = safePitch,
            speedOrPitchModified = speedOrPitchModified,
            speedPitchLabel = speedPitchLabel,
            bypassStatusNote = bypassNote,
            analysis = analysis,
            analyzerPositionNote = ANALYZER_POSITION_NOTE
        )
    }

    private fun buildBypassNote(
        hasActivePcmStream: Boolean,
        resamplerActive: Boolean,
        resampler: ResamplerRuntimeStatus,
        speedOrPitchModified: Boolean,
        sonicSkipsStream: Boolean,
        safeSpeed: Float,
        safePitch: Int
    ): String {
        val androidPathDisclaimer =
            "Sinyal tetap melalui decoder, mixer Android (AudioFlinger), volume sistem, dan perangkat keluaran."
        return when {
            resamplerActive && speedOrPitchModified -> {
                val pitchSign = if (safePitch > 0) "+$safePitch" else "$safePitch"
                if (sonicSkipsStream) {
                    "Bypass parsial: EQ, DSP, dan limiter aplikasi dilewati, tetapi resampler (${resampler.activeEngine.label}, ${resampler.rateTransitionLabel}) masih aktif sampai rekonfigurasi berikutnya; tempo/pitch (${formatTwoDecimals(safeSpeed)}x, $pitchSign st) tidak diterapkan karena Media3 Sonic tidak memproses Float32/hi-res. $androidPathDisclaimer"
                } else {
                    "Bypass parsial: EQ, DSP, dan limiter aplikasi dilewati, tetapi resampler (${resampler.activeEngine.label}, ${resampler.rateTransitionLabel}) masih aktif sampai rekonfigurasi berikutnya dan Media3 Sonic memproses tempo/pitch (${formatTwoDecimals(safeSpeed)}x, $pitchSign st). $androidPathDisclaimer"
                }
            }
            resamplerActive -> {
                "Bypass parsial: EQ, DSP, dan limiter aplikasi dilewati, tetapi resampler (${resampler.activeEngine.label}, ${resampler.rateTransitionLabel}) masih berjalan sampai track atau rekonfigurasi audio berikutnya. $androidPathDisclaimer"
            }
            speedOrPitchModified && sonicSkipsStream -> {
                val pitchSign = if (safePitch > 0) "+$safePitch" else "$safePitch"
                "Bypass bersih di dalam aplikasi: EQ, DSP, limiter, dan resampler dilewati; tempo/pitch (${formatTwoDecimals(safeSpeed)}x, $pitchSign st) tidak diterapkan karena Media3 Sonic tidak memproses Float32/hi-res. $androidPathDisclaimer"
            }
            speedOrPitchModified -> {
                val pitchSign = if (safePitch > 0) "+$safePitch" else "$safePitch"
                "Bypass parsial: EQ, DSP, dan limiter aplikasi dilewati, tetapi Media3 Sonic tetap memproses tempo/pitch (${formatTwoDecimals(safeSpeed)}x, $pitchSign st). $androidPathDisclaimer"
            }
            !hasActivePcmStream -> {
                "Bypass siap: EQ, DSP, dan limiter aplikasi akan dilewati saat pemutaran berjalan (speed 1,00x, pitch 0 st). $androidPathDisclaimer"
            }
            else -> {
                "Bypass bersih di dalam aplikasi: EQ, DSP, limiter, dan resampler dilewati (speed 1,00x, pitch 0 st). $androidPathDisclaimer"
            }
        }
    }

    private fun encodingFromMedia3OrAndroid(encoding: Int): String = when (encoding) {
        AndroidAudioEncodings.ENCODING_PCM_8BIT -> "8-bit PCM"
        AndroidAudioEncodings.ENCODING_PCM_16BIT -> "16-bit PCM"
        AndroidAudioEncodings.ENCODING_PCM_FLOAT -> "32-bit Float PCM"
        AndroidAudioEncodings.ENCODING_PCM_24BIT_PACKED, 0x20000000 -> "24-bit packed PCM"
        AndroidAudioEncodings.ENCODING_PCM_32BIT, 0x30000000 -> "32-bit PCM"
        0 -> "Encoding tidak diketahui"
        else -> AudioCapabilityFormatter.encodingName(encoding)
    }

    private fun formatTwoDecimals(value: Float): String {
        val hundredths = kotlin.math.round(value * 100.0).toLong()
        val whole = hundredths / 100L
        val frac = abs(hundredths % 100L)
        val fracStr = if (frac < 10L) "0$frac" else "$frac"
        return "$whole,$fracStr"
    }
}

/**
 * Formats a complete, privacy-safe (zero MAC addresses) plain-text audio diagnostic report
 * covering Source, Process/DSP/Resampler, and Output/AudioTrack/Devices layers for clipboard
 * sharing or `.txt` export.
 */
fun AudioDiagnosticSnapshot.toDiagnosticReportText(
    appVersion: String = "",
    deviceModel: String = ""
): String = buildString {
    appendLine("=== SHYNTAX AUDIO — LAPORAN DIAGNOSTIK AUDIO ===")
    if (appVersion.isNotBlank()) appendLine("Versi Aplikasi : $appVersion")
    if (deviceModel.isNotBlank()) appendLine("Model Perangkat: $deviceModel")
    appendLine()

    appendLine("[1. SUMBER BERKAS]")
    appendLine("Codec / MIME    : ${source.codecOrMime}")
    source.containerLabel?.let { appendLine("Container       : $it") }
    appendLine("Profil Sumber   : ${source.profileLabel}")
    appendLine("Sample Rate     : ${source.sampleRateLabel}")
    appendLine("Kanal           : ${source.channelLabel}")
    appendLine("Kedalaman Bit   : ${source.bitDepthLabel}")
    appendLine("Bitrate         : ${source.bitrateLabel}")
    appendLine("Hi-Res Sumber   : ${if (source.isSourceHiRes) "Ya" else "Tidak"}")
    appendLine("Asal Metadata   : ${source.metadataOrigin.label}")
    if (source.detailNote.isNotBlank()) appendLine("Catatan         : ${source.detailNote}")
    appendLine()

    val dsp = process.dspStatus
    val res = dsp.resampler
    appendLine("[2. PROSES DI DALAM APLIKASI]")
    appendLine("Mode Diminta    : ${dsp.requestedMode.label}")
    appendLine("Mode Efektif    : ${dsp.effectiveMode.label}")
    appendLine("Library Rust    : ${when (val s = dsp.nativeLibraryStatus) {
        null -> "Belum diperiksa"
        is NativeLoadStatus.Available -> "Tersedia"
        is NativeLoadStatus.Unavailable -> "Gagal (${s.reason})"
    }}")
    appendLine("PCM Masuk Rantai: ${process.decoderPcmFormatLabel}")
    appendLine("Format DSP      : ${dsp.formatLabel}")
    appendLine("Fallback Aktif  : ${if (dsp.fallbackActive) "Ya (${dsp.statusReason})" else "Tidak"}")
    appendLine("Efek Native     : ${dsp.nativeEffectsSummary}")
    appendLine("Efek Sesi OS    : ${process.androidSessionEffectsLabel}")
    appendLine("Limiter         : ${process.limiterEffectiveLabel}")
    appendLine("Tempo / Pitch   : ${process.speedPitchLabel}")
    appendLine("Resampler       : ${res.activeEngine.label} (${res.rateTransitionLabel})")
    appendLine("Kualitas Resamp.: ${res.qualityLabel}")
    appendLine("Analyzer Peak   : ${process.analysis.peakDb} dBFS (clipping: ${process.analysis.clippingSamples})")
    appendLine()

    val route = output.route
    appendLine("[3. OUTPUT & PERANGKAT ANDROID]")
    appendLine("Rute Output     : ${route.displayLabel}")
    appendLine("Bukti Rute      : ${route.evidenceTier.label}")
    appendLine("Penjelasan Rute : ${route.explanation}")
    appendLine("AudioTrack      : ${output.audioTrack.stateLabel} | ${output.audioTrack.formatLabel}")
    appendLine("Buffer Track    : ${output.audioTrack.bufferLabel}")
    appendLine("Underrun        : ${output.audioTrack.underrunLabel}")
    appendLine("USB Bit-Perfect : ${output.bitPerfect.state.label}${output.bitPerfect.formatSummary?.let { " ($it)" } ?: ""}")
    if (output.bitPerfect.enabled) {
        appendLine("Catatan BitPerf.: ${output.bitPerfect.detailNote}")
    }
    output.routedDeviceCapabilities?.let { caps ->
        appendLine("Rate Perangkat  : ${caps.sampleRatesLabel}")
        appendLine("Encoding Perangk: ${caps.encodingsLabel}")
        appendLine("Kanal Perangkat : ${caps.channelsLabel}")
    }
    appendLine("Perangkat Terhubung (${output.connectedDevices.size}):")
    output.connectedDevices.forEach { dev ->
        val name = AudioDeviceNaming.displayName(dev, deviceModel.ifBlank { null })
        val type = AudioDeviceNaming.deviceTypeName(dev.type)
        val rates = AudioCapabilityFormatter.formatSampleRates(dev.sampleRates)
        appendLine("  - $name ($type) • $rates")
    }
    appendLine()
    appendLine("Catatan API: ${output.unknownOutputFactsNote}")
}
