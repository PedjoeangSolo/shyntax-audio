package com.shyntax.audio

import android.content.Context
import android.media.AudioAttributes as AndroidAudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioMixerAttributes
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.annotation.RequiresApi
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.AudioAttributes as Media3AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

/**
 * Honest runtime status of Android 14+ (API 34+) USB DAC Bit-Perfect output negotiation.
 * Never claims bit-perfect unless Android confirmed `MIXER_BEHAVIOR_BIT_PERFECT` on a
 * connected USB audio device and all app-side processing is bypassed.
 */
enum class BitPerfectState(val label: String) {
    DISABLED("Nonaktif"),
    UNSUPPORTED_ANDROID_VERSION("Butuh Android 14+ (API 34)"),
    NO_USB_DAC("Menunggu USB DAC"),
    BLOCKED_BY_APP_PROCESSING("Tertahan: DSP / Tempo / Pitch aktif"),
    HAL_UNSUPPORTED("Tidak didukung HAL USB untuk format ini"),
    READY_WAITING_PLAYBACK("Siap di USB DAC (menunggu pemutaran)"),
    ACTIVE_VERIFIED("Aktif • USB Bit-Perfect (Android 14+)")
}

/**
 * Pure JVM snapshot of a candidate entry from Android 14's `AudioManager.getSupportedMixerAttributes`.
 */
data class BitPerfectMixerCandidate(
    val encoding: Int,
    val sampleRateHz: Int,
    val channelMask: Int,
    val channelCount: Int,
    val isBitPerfect: Boolean
)

/**
 * Immutable runtime snapshot exposed to SoundEngineScreen, AudioOutputSettingsDialog,
 * AudioDiagnosticsContent, and exported diagnostic reports.
 */
data class BitPerfectRuntimeSnapshot(
    val enabled: Boolean = false,
    val state: BitPerfectState = BitPerfectState.DISABLED,
    val deviceName: String? = null,
    val negotiatedSampleRateHz: Int? = null,
    val negotiatedEncoding: Int? = null,
    val negotiatedChannels: Int? = null,
    val detailNote: String = "Mode Bit-Perfect USB nonaktif. Jalur standar Android AudioTrack digunakan."
) {
    val isActivelyBitPerfect: Boolean
        get() = enabled && state == BitPerfectState.ACTIVE_VERIFIED

    val formatSummary: String?
        get() {
            val sr = negotiatedSampleRateHz ?: return null
            val enc = negotiatedEncoding ?: return null
            val ch = negotiatedChannels ?: return null
            return "${AudioCapabilityFormatter.formatRateHz(sr)} • $ch ch • ${AudioCapabilityFormatter.encodingName(enc)}"
        }

    companion object {
        val INITIAL = BitPerfectRuntimeSnapshot()
    }
}

/**
 * Pure JVM preference matcher and policy checker for Android 14+ `MIXER_BEHAVIOR_BIT_PERFECT`.
 */
object BitPerfectMixerMatcher {
    const val MIN_BIT_PERFECT_API = 34 // Build.VERSION_CODES.UPSIDE_DOWN_CAKE

    /**
     * Checks whether the in-app audio path leaves PCM bits mathematically untouched.
     * Note: `DspProcessingMode.BYPASS` already bypasses Rust DSP, Legacy AudioEffects,
     * Limiter, and ShyntaxResamplerProcessor.
     */
    fun isAppPathBitExact(
        dspMode: DspProcessingMode,
        playbackSpeed: Float,
        pitchSemitones: Int
    ): Boolean {
        return dspMode == DspProcessingMode.BYPASS &&
            abs(playbackSpeed - 1f) < 0.001f &&
            pitchSemitones == 0
    }

    /**
     * Selects the best lossless `MIXER_BEHAVIOR_BIT_PERFECT` candidate advertised by a USB DAC
     * for the requested stream sample rate, channel count, and incoming Media3 PCM encoding.
     *
     * Rules:
     * - Must have `isBitPerfect == true`, exact `sampleRateHz`, and exact `channelCount`.
     * - If `preferredChannelMask != 0` and a matching channelMask exists, prefer it.
     * - For 16-bit PCM input: prefers `PCM_16BIT`, then exact zero-padded `PCM_24BIT_PACKED`,
     *   `PCM_32BIT`, or `PCM_FLOAT`.
     * - For Float32 (24/32-bit Hi-Res) input: prefers `PCM_32BIT` (highest Android 14 USB HAL
     *   compatibility), then `PCM_24BIT_PACKED`, then `PCM_FLOAT`. Never downgrades Hi-Res to 16-bit.
     */
    fun selectBestCandidate(
        candidates: List<BitPerfectMixerCandidate>,
        inputEncoding: Int,
        sampleRateHz: Int,
        channelCount: Int,
        preferredChannelMask: Int = 0
    ): BitPerfectMixerCandidate? {
        if (sampleRateHz <= 0 || channelCount <= 0) return null
        val compatible = candidates.filter { c ->
            c.isBitPerfect &&
                c.sampleRateHz == sampleRateHz &&
                c.channelCount == channelCount
        }
        if (compatible.isEmpty()) return null

        val preferredEncodings = when (inputEncoding) {
            AndroidAudioEncodings.ENCODING_PCM_16BIT -> listOf(
                AndroidAudioEncodings.ENCODING_PCM_16BIT,
                AndroidAudioEncodings.ENCODING_PCM_24BIT_PACKED,
                AndroidAudioEncodings.ENCODING_PCM_32BIT,
                AndroidAudioEncodings.ENCODING_PCM_FLOAT
            )
            AndroidAudioEncodings.ENCODING_PCM_24BIT_PACKED -> listOf(
                AndroidAudioEncodings.ENCODING_PCM_24BIT_PACKED,
                AndroidAudioEncodings.ENCODING_PCM_32BIT,
                AndroidAudioEncodings.ENCODING_PCM_FLOAT
            )
            AndroidAudioEncodings.ENCODING_PCM_32BIT -> listOf(
                AndroidAudioEncodings.ENCODING_PCM_32BIT,
                AndroidAudioEncodings.ENCODING_PCM_FLOAT,
                AndroidAudioEncodings.ENCODING_PCM_24BIT_PACKED
            )
            AndroidAudioEncodings.ENCODING_PCM_FLOAT -> listOf(
                AndroidAudioEncodings.ENCODING_PCM_32BIT,
                AndroidAudioEncodings.ENCODING_PCM_24BIT_PACKED,
                AndroidAudioEncodings.ENCODING_PCM_FLOAT
            )
            else -> listOf(inputEncoding)
        }

        for (targetEncoding in preferredEncodings) {
            val byEnc = compatible.filter { it.encoding == targetEncoding }
            if (byEnc.isEmpty()) continue
            if (preferredChannelMask != 0) {
                byEnc.firstOrNull { it.channelMask == preferredChannelMask }?.let { return it }
            }
            return byEnc.first()
        }
        return null
    }
}

/** Runtime overrides never replace the listener's saved settings, even across restarts. */
internal data class PlaybackSettings(
    val dspMode: DspProcessingMode,
    val resampler: ResamplerSettings,
    val speed: Float,
    val pitch: Int
) {
    companion object {
        fun load(context: Context, bitPerfect: Boolean = BitPerfectSettingsStore.isEnabled(context)): PlaybackSettings {
            val resampler = ResamplerSettingsStore.load(context)
            if (bitPerfect) {
                return PlaybackSettings(DspProcessingMode.BYPASS, resampler.copy(mode = ResamplerMode.OFF), 1f, 0)
            }
            val prefs = context.getSharedPreferences("shyntax_playback", Context.MODE_PRIVATE)
            return PlaybackSettings(
                AudioEffectSettingsStore.loadDspMode(context),
                resampler,
                prefs.getFloat("speed", 1f).takeIf { it.isFinite() }?.coerceIn(0.5f, 2f) ?: 1f,
                prefs.getInt("pitch", 0).coerceIn(-12, 12)
            )
        }
    }
}

object BitPerfectSettingsStore {
    const val KEY_BIT_PERFECT_USB = "bit_perfect_usb_confirmed"
    internal const val LEGACY_ENABLED = "bit_perfect_usb_enabled"
    internal const val LEGACY_DSP = "bit_perfect_prev_dsp_mode"

    private fun prefs(context: Context) =
        context.getSharedPreferences(ResamplerSettingsStore.OUTPUT_PREFS, Context.MODE_PRIVATE)

    // Beta.7 wrote Bypass into the user's preferences and kept only the former DSP mode.
    // Recover it if available. Never carry an unconfirmed full-volume opt-in into beta.8.
    fun migrateLegacy(context: Context) {
        val output = prefs(context)
        if (!output.contains(LEGACY_ENABLED) && !output.contains(LEGACY_DSP)) return
        val previous = output.getString(LEGACY_DSP, null)
        if (output.getBoolean(LEGACY_ENABLED, false) && previous != null &&
            AudioEffectSettingsStore.loadDspMode(context) == DspProcessingMode.BYPASS
        ) {
            AudioEffectSettingsStore.saveDspMode(context, DspProcessingMode.fromStorageKey(previous))
        }
        output.edit().remove(LEGACY_ENABLED).remove(LEGACY_DSP).apply()
    }

    fun isEnabled(context: Context): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            prefs(context).getBoolean(KEY_BIT_PERFECT_USB, false)

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_BIT_PERFECT_USB, enabled).apply()
    }
}

/**
 * Explicit boundary mapper between Android [AudioFormat] `ENCODING_PCM_*` constants
 * (returned by `AudioManager.getSupportedMixerAttributes`) and Media3 [C] `ENCODING_PCM_*`
 * constants (used by `AudioProcessor` and `AudioSink.AudioTrackConfig`).
 *
 * In Media3 1.4+ / 1.5.1, `C.ENCODING_PCM_24BIT == AudioFormat.ENCODING_PCM_24BIT_PACKED (21)`
 * and `C.ENCODING_PCM_32BIT == AudioFormat.ENCODING_PCM_32BIT (22)`. Explicit mapping also
 * defends against legacy synthetic Media3/ExoPlayer constants (`0x20000000` / `0x30000000`)
 * so the 24/32-bit packer and AudioTrack matching never depend on implicit numeric identity.
 */
@OptIn(UnstableApi::class)
object BitPerfectEncodingBridge {
    private const val LEGACY_MEDIA3_PCM_24BIT = 0x20000000
    private const val LEGACY_MEDIA3_PCM_32BIT = 0x30000000

    fun media3ToAndroidPcmEncoding(media3Encoding: Int): Int = when (media3Encoding) {
        C.ENCODING_PCM_16BIT -> AndroidAudioEncodings.ENCODING_PCM_16BIT
        C.ENCODING_PCM_FLOAT -> AndroidAudioEncodings.ENCODING_PCM_FLOAT
        C.ENCODING_PCM_24BIT, LEGACY_MEDIA3_PCM_24BIT -> AndroidAudioEncodings.ENCODING_PCM_24BIT_PACKED
        C.ENCODING_PCM_32BIT, LEGACY_MEDIA3_PCM_32BIT -> AndroidAudioEncodings.ENCODING_PCM_32BIT
        else -> when (media3Encoding) {
            AndroidAudioEncodings.ENCODING_PCM_16BIT -> AndroidAudioEncodings.ENCODING_PCM_16BIT
            AndroidAudioEncodings.ENCODING_PCM_FLOAT -> AndroidAudioEncodings.ENCODING_PCM_FLOAT
            AndroidAudioEncodings.ENCODING_PCM_24BIT_PACKED -> AndroidAudioEncodings.ENCODING_PCM_24BIT_PACKED
            AndroidAudioEncodings.ENCODING_PCM_32BIT -> AndroidAudioEncodings.ENCODING_PCM_32BIT
            else -> AndroidAudioEncodings.ENCODING_INVALID
        }
    }

    fun androidToMedia3PcmEncoding(androidEncoding: Int): Int = when (androidEncoding) {
        AndroidAudioEncodings.ENCODING_PCM_16BIT -> C.ENCODING_PCM_16BIT
        AndroidAudioEncodings.ENCODING_PCM_FLOAT -> C.ENCODING_PCM_FLOAT
        AndroidAudioEncodings.ENCODING_PCM_24BIT_PACKED, LEGACY_MEDIA3_PCM_24BIT -> C.ENCODING_PCM_24BIT
        AndroidAudioEncodings.ENCODING_PCM_32BIT, LEGACY_MEDIA3_PCM_32BIT -> C.ENCODING_PCM_32BIT
        else -> when (androidEncoding) {
            C.ENCODING_PCM_16BIT -> C.ENCODING_PCM_16BIT
            C.ENCODING_PCM_FLOAT -> C.ENCODING_PCM_FLOAT
            C.ENCODING_PCM_24BIT -> C.ENCODING_PCM_24BIT
            C.ENCODING_PCM_32BIT -> C.ENCODING_PCM_32BIT
            else -> C.ENCODING_INVALID
        }
    }
}

/**
 * Coordinates Android 14+ (API 34+) USB DAC `MIXER_BEHAVIOR_BIT_PERFECT` discovery,
 * negotiation, AudioTrack preparation, cleanup, and honest runtime status reporting.
 */
object BitPerfectUsbController {
    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var enabledFlag: Boolean = false

    @Volatile
    private var currentPlaybackSpeed: Float = 1f

    @Volatile
    private var currentPitchSemitones: Int = 0

    @Volatile
    private var lastAppliedUsbDeviceId: Int? = null

    @Volatile
    private var lastAppliedAudioAttributes: AndroidAudioAttributes? = null

    private val snapshotRef = AtomicReference(BitPerfectRuntimeSnapshot.INITIAL)

    var runtimeSnapshot by mutableStateOf(BitPerfectRuntimeSnapshot.INITIAL)
        private set

    val isEnabled: Boolean
        get() = enabledFlag

    /** Lock-free O(1) read of the latest snapshot, safe from audio and background threads. */
    fun currentSnapshot(): BitPerfectRuntimeSnapshot = snapshotRef.get()

    private fun publish(next: BitPerfectRuntimeSnapshot) {
        val prev = snapshotRef.getAndSet(next)
        if (prev == next && runtimeSnapshot == next) return
        val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull()
        if (mainLooper == null || Looper.myLooper() == mainLooper) {
            if (runtimeSnapshot != next) {
                runtimeSnapshot = next
            }
        } else {
            Handler(mainLooper).post {
                val latest = snapshotRef.get()
                if (runtimeSnapshot != latest) {
                    runtimeSnapshot = latest
                }
            }
        }
    }

    fun initialize(context: Context) {
        val app = context.applicationContext ?: context
        appContext = app
        enabledFlag = BitPerfectSettingsStore.isEnabled(app)
        refreshIdleStatus(app)
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        val app = context.applicationContext ?: context
        appContext = app
        enabledFlag = enabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
        BitPerfectSettingsStore.setEnabled(app, enabledFlag)
        if (!enabledFlag) {
            clearActivePreferredMixer(app)
            publish(BitPerfectRuntimeSnapshot.INITIAL)
        } else {
            refreshIdleStatus(app)
        }
    }

    fun updatePlaybackParameters(speed: Float, pitchSemitones: Int) {
        currentPlaybackSpeed = speed
        currentPitchSemitones = pitchSemitones
        appContext?.let { ctx ->
            if (enabledFlag && !isCurrentAppPathBitExact(ctx)) {
                clearActivePreferredMixer(ctx)
                publish(
                    BitPerfectRuntimeSnapshot(
                        enabled = true,
                        state = BitPerfectState.BLOCKED_BY_APP_PROCESSING,
                        detailNote = "Tempo/Pitch atau DSP aktif. Atur mode Bypass dan Tempo 1.0x / Pitch 0 agar Bit-Perfect aktif."
                    )
                )
            }
        }
    }

    fun isCurrentAppPathBitExact(context: Context): Boolean {
        val status = DspRuntimeState.currentStatus()
        // A live resampler can be pending reconfiguration after switching to Bypass.
        if (status.resampler.activeEngine != ActiveResamplerEngine.NONE) return false
        return BitPerfectMixerMatcher.isAppPathBitExact(
            dspMode = status.requestedMode,
            playbackSpeed = currentPlaybackSpeed,
            pitchSemitones = currentPitchSemitones
        )
    }

    /**
     * Queries whether the connected USB DAC wants a specific lossless PCM encoding
     * (e.g. `PCM_32BIT` or `PCM_24BIT_PACKED`) for `MIXER_BEHAVIOR_BIT_PERFECT`
     * so [BitPerfectOutputFormatProcessor] can pack samples losslessly before `AudioTrack`.
     * Returns a Media3 [C] PCM encoding constant, or `null` when Bit-Perfect is disabled,
     * unsupported, or not applicable.
     */
    @OptIn(UnstableApi::class)
    fun resolveTargetBitPerfectEncoding(
        inputEncoding: Int,
        sampleRateHz: Int,
        channelCount: Int
    ): Int? {
        val ctx = appContext ?: return null
        if (!enabledFlag) return null
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return null
        if (!isCurrentAppPathBitExact(ctx)) return null

        val androidInputEncoding = BitPerfectEncodingBridge.media3ToAndroidPcmEncoding(inputEncoding)
        if (androidInputEncoding == AndroidAudioEncodings.ENCODING_INVALID) return null

        val audioManager = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return null
        val usbDevice = findActiveUsbOutputDevice(audioManager) ?: return null
        val candidates = Api34MixerAttributesBridge.querySupportedCandidates(audioManager, usbDevice)
        val channelMask = standardChannelOutMask(channelCount)
        val matched = BitPerfectMixerMatcher.selectBestCandidate(
            candidates = candidates,
            inputEncoding = androidInputEncoding,
            sampleRateHz = sampleRateHz,
            channelCount = channelCount,
            preferredChannelMask = channelMask
        ) ?: return null
        val media3Encoding = BitPerfectEncodingBridge.androidToMedia3PcmEncoding(matched.encoding)
        return media3Encoding.takeIf { it != C.ENCODING_INVALID }
    }

    /**
     * Called on ExoPlayer's playback thread RIGHT BEFORE `AudioTrack` creation inside
     * [ObservingAudioTrackProvider]. Negotiates Android 14+ `MIXER_BEHAVIOR_BIT_PERFECT`
     * when enabled & supported, or clears stale preferred attributes safely otherwise.
     *
     * Returns the negotiated USB [AudioDeviceInfo] to bind via `audioTrack.preferredDevice`,
     * or `null` for standard AudioTrack routing.
     */
    @UnstableApi
    fun prepareBeforeAudioTrack(
        context: Context,
        audioTrackConfig: AudioSink.AudioTrackConfig,
        audioAttributes: Media3AudioAttributes
    ): AudioDeviceInfo? {
        val app = context.applicationContext ?: context
        appContext = app
        if (!enabledFlag) {
            clearActivePreferredMixer(app)
            publish(BitPerfectRuntimeSnapshot.INITIAL)
            return null
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            publish(
                BitPerfectRuntimeSnapshot(
                    enabled = true,
                    state = BitPerfectState.UNSUPPORTED_ANDROID_VERSION,
                    detailNote = "Perangkat berjalan di Android API ${Build.VERSION.SDK_INT}. API publik USB Bit-Perfect tersedia mulai Android 14 (API 34)."
                )
            )
            return null
        }
        if (!isCurrentAppPathBitExact(app)) {
            clearActivePreferredMixer(app)
            publish(
                BitPerfectRuntimeSnapshot(
                    enabled = true,
                    state = BitPerfectState.BLOCKED_BY_APP_PROCESSING,
                    detailNote = "Mode pemrosesan bukan Bypass atau Tempo/Pitch diubah. Jalur aplikasi harus murni tanpa efek untuk Bit-Perfect."
                )
            )
            return null
        }

        val audioManager = app.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return null
        val usbDevice = findActiveUsbOutputDevice(audioManager)
        if (usbDevice == null) {
            clearActivePreferredMixer(app)
            publish(
                BitPerfectRuntimeSnapshot(
                    enabled = true,
                    state = BitPerfectState.NO_USB_DAC,
                    detailNote = "Tidak ada USB DAC terhubung. Hubungkan USB DAC yang kompatibel; sementara ini pemutaran memakai jalur AudioTrack standar."
                )
            )
            return null
        }

        val deviceName = usbDevice.productName?.toString()?.takeIf { it.isNotBlank() } ?: "USB DAC"
        val channelCount = Integer.bitCount(audioTrackConfig.channelConfig).coerceAtLeast(1)
        val androidTrackEncoding = BitPerfectEncodingBridge.media3ToAndroidPcmEncoding(audioTrackConfig.encoding)
        val candidates = Api34MixerAttributesBridge.querySupportedCandidates(audioManager, usbDevice)
        val exactMatch = if (androidTrackEncoding == AndroidAudioEncodings.ENCODING_INVALID) {
            null
        } else {
            BitPerfectMixerMatcher.selectBestCandidate(
                candidates = candidates,
                inputEncoding = androidTrackEncoding,
                sampleRateHz = audioTrackConfig.sampleRate,
                channelCount = channelCount,
                preferredChannelMask = audioTrackConfig.channelConfig
            )?.takeIf { it.encoding == androidTrackEncoding }
        }

        if (exactMatch == null) {
            clearActivePreferredMixer(app)
            val rateLabel = AudioCapabilityFormatter.formatRateHz(audioTrackConfig.sampleRate)
            val encLabel = AudioCapabilityFormatter.encodingName(
                if (androidTrackEncoding != AndroidAudioEncodings.ENCODING_INVALID) androidTrackEncoding
                else audioTrackConfig.encoding
            )
            val hasAnyBp = candidates.any { it.isBitPerfect }
            val detail = if (hasAnyBp) {
                "$deviceName mendukung Bit-Perfect pada sebagian format, tetapi tidak untuk $rateLabel • $encLabel ($channelCount ch). Jatuh aman ke AudioTrack standar."
            } else {
                "HAL USB pada perangkat ini tidak melaporkan dukungan MIXER_BEHAVIOR_BIT_PERFECT untuk $deviceName. Jatuh aman ke AudioTrack standar."
            }
            publish(
                BitPerfectRuntimeSnapshot(
                    enabled = true,
                    state = BitPerfectState.HAL_UNSUPPORTED,
                    deviceName = deviceName,
                    detailNote = detail
                )
            )
            return null
        }

        val androidAttrs = runCatching { audioAttributes.audioAttributesV21.audioAttributes }.getOrNull()
            ?: defaultMusicAttributes()
        val verified = Api34MixerAttributesBridge.applyAndVerifyBitPerfect(
            audioManager = audioManager,
            audioAttributes = androidAttrs,
            device = usbDevice,
            candidate = exactMatch
        )
        if (!verified) {
            clearActivePreferredMixer(app)
            publish(
                BitPerfectRuntimeSnapshot(
                    enabled = true,
                    state = BitPerfectState.HAL_UNSUPPORTED,
                    deviceName = deviceName,
                    detailNote = "Android menolak atau tidak mengonfirmasi MIXER_BEHAVIOR_BIT_PERFECT untuk $deviceName. Menggunakan AudioTrack standar."
                )
            )
            return null
        }

        lastAppliedUsbDeviceId = usbDevice.id
        lastAppliedAudioAttributes = androidAttrs
        val rateLabel = AudioCapabilityFormatter.formatRateHz(exactMatch.sampleRateHz)
        val encLabel = AudioCapabilityFormatter.encodingName(exactMatch.encoding)
        publish(
            BitPerfectRuntimeSnapshot(
                enabled = true,
                state = BitPerfectState.ACTIVE_VERIFIED,
                deviceName = deviceName,
                negotiatedSampleRateHz = exactMatch.sampleRateHz,
                negotiatedEncoding = exactMatch.encoding,
                negotiatedChannels = exactMatch.channelCount,
                detailNote = "Android 14+ mengonfirmasi MIXER_BEHAVIOR_BIT_PERFECT pada $deviceName ($rateLabel • ${exactMatch.channelCount} ch • $encLabel). Volume software dilewati — gunakan kontrol volume fisik USB DAC."
            )
        )
        return usbDevice
    }

    /**
     * Re-evaluates static/idle capability (OS version, USB DAC presence, HAL advertisement)
     * for UI display before or between tracks.
     */
    fun refreshIdleStatus(context: Context) {
        val app = context.applicationContext ?: context
        appContext = app
        if (!enabledFlag) {
            publish(BitPerfectRuntimeSnapshot.INITIAL)
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            publish(
                BitPerfectRuntimeSnapshot(
                    enabled = true,
                    state = BitPerfectState.UNSUPPORTED_ANDROID_VERSION,
                    detailNote = "Perangkat berjalan di Android API ${Build.VERSION.SDK_INT}. API resmi USB Bit-Perfect memerlukan Android 14 (API 34) atau lebih baru."
                )
            )
            return
        }
        if (!isCurrentAppPathBitExact(app)) {
            publish(
                BitPerfectRuntimeSnapshot(
                    enabled = true,
                    state = BitPerfectState.BLOCKED_BY_APP_PROCESSING,
                    detailNote = "Mode pemrosesan bukan Bypass atau Tempo/Pitch berubah. Aktifkan Bypass & Tempo 1.0x agar Bit-Perfect dapat dinegosiasikan."
                )
            )
            return
        }
        val audioManager = app.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val usbDevice = audioManager?.let { findActiveUsbOutputDevice(it) }
        if (usbDevice == null) {
            if (lastAppliedUsbDeviceId != null) {
                clearActivePreferredMixer(app)
            }
            publish(
                BitPerfectRuntimeSnapshot(
                    enabled = true,
                    state = BitPerfectState.NO_USB_DAC,
                    detailNote = "Aktif — hubungkan USB DAC. Saat USB DAC terhubung dan lagu mulai diputar, Shyntax akan menegosiasikan MIXER_BEHAVIOR_BIT_PERFECT."
                )
            )
            return
        }
        // Keep an already verified active session intact if the same USB DAC is still attached.
        if (snapshotRef.get().isActivelyBitPerfect && lastAppliedUsbDeviceId == usbDevice.id) {
            return
        }
        val deviceName = usbDevice.productName?.toString()?.takeIf { it.isNotBlank() } ?: "USB DAC"
        val candidates = Api34MixerAttributesBridge.querySupportedCandidates(audioManager, usbDevice)
        val bpRates = candidates.filter { it.isBitPerfect }.map { it.sampleRateHz }.distinct().sorted()
        if (bpRates.isEmpty()) {
            publish(
                BitPerfectRuntimeSnapshot(
                    enabled = true,
                    state = BitPerfectState.HAL_UNSUPPORTED,
                    deviceName = deviceName,
                    detailNote = "USB DAC $deviceName terdeteksi, tetapi HAL Android perangkat ini tidak melaporkan MIXER_BEHAVIOR_BIT_PERFECT. Pemutaran tetap memakai AudioTrack standar (Bypass)."
                )
            )
        } else {
            val ratesText = AudioCapabilityFormatter.formatSampleRates(bpRates)
            publish(
                BitPerfectRuntimeSnapshot(
                    enabled = true,
                    state = BitPerfectState.READY_WAITING_PLAYBACK,
                    deviceName = deviceName,
                    detailNote = "USB DAC $deviceName mendukung Bit-Perfect untuk $ratesText. Mulai atau ganti lagu agar AudioTrack dibuka dalam mode Bit-Perfect."
                )
            )
        }
    }

    fun clearActivePreferredMixer(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        val app = context.applicationContext ?: context
        val audioManager = app.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        val attrs = lastAppliedAudioAttributes ?: defaultMusicAttributes()
        val prevId = lastAppliedUsbDeviceId
        lastAppliedUsbDeviceId = null
        lastAppliedAudioAttributes = null
        val outputs = runCatching { audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS) }
            .getOrDefault(emptyArray())
        for (dev in outputs) {
            if (AudioDeviceTypes.isUsb(dev.type) || (prevId != null && dev.id == prevId)) {
                Api34MixerAttributesBridge.clearPreferred(audioManager, attrs, dev)
            }
        }
    }

    private fun findActiveUsbOutputDevice(audioManager: AudioManager): AudioDeviceInfo? {
        val outputs = runCatching { audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS) }
            .getOrDefault(emptyArray())
        val routedId = AudioOutputMonitor.outputLayer.route.device?.id
        if (routedId != null) {
            outputs.firstOrNull { it.id == routedId && AudioDeviceTypes.isUsb(it.type) }?.let { return it }
        }
        return outputs.firstOrNull { AudioDeviceTypes.isUsb(it.type) }
    }

    private fun defaultMusicAttributes(): AndroidAudioAttributes {
        return AndroidAudioAttributes.Builder()
            .setUsage(AndroidAudioAttributes.USAGE_MEDIA)
            .setContentType(AndroidAudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
    }

    private fun standardChannelOutMask(channelCount: Int): Int = when (channelCount) {
        1 -> AudioFormat.CHANNEL_OUT_MONO
        2 -> AudioFormat.CHANNEL_OUT_STEREO
        4 -> AudioFormat.CHANNEL_OUT_QUAD
        6 -> AudioFormat.CHANNEL_OUT_5POINT1
        8 -> AudioFormat.CHANNEL_OUT_7POINT1_SURROUND
        else -> 0
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private object Api34MixerAttributesBridge {
        fun querySupportedCandidates(
            audioManager: AudioManager,
            device: AudioDeviceInfo
        ): List<BitPerfectMixerCandidate> {
            return runCatching {
                audioManager.getSupportedMixerAttributes(device).mapNotNull { attrs ->
                    val fmt = attrs.format ?: return@mapNotNull null
                    val mask = fmt.channelMask
                    val count = if (fmt.channelCount > 0) fmt.channelCount else Integer.bitCount(mask)
                    BitPerfectMixerCandidate(
                        encoding = fmt.encoding,
                        sampleRateHz = fmt.sampleRate,
                        channelMask = mask,
                        channelCount = count,
                        isBitPerfect = attrs.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT
                    )
                }
            }.getOrDefault(emptyList())
        }

        fun applyAndVerifyBitPerfect(
            audioManager: AudioManager,
            audioAttributes: AndroidAudioAttributes,
            device: AudioDeviceInfo,
            candidate: BitPerfectMixerCandidate
        ): Boolean {
            return runCatching {
                val fmtBuilder = AudioFormat.Builder()
                    .setEncoding(candidate.encoding)
                    .setSampleRate(candidate.sampleRateHz)
                if (candidate.channelMask != 0) {
                    fmtBuilder.setChannelMask(candidate.channelMask)
                }
                val mixerAttrs = AudioMixerAttributes.Builder(fmtBuilder.build())
                    .setMixerBehavior(AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT)
                    .build()
                val accepted = audioManager.setPreferredMixerAttributes(audioAttributes, device, mixerAttrs)
                if (!accepted) return false
                val confirmed = audioManager.getPreferredMixerAttributes(audioAttributes, device)
                confirmed != null &&
                    confirmed.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT &&
                    confirmed.format.sampleRate == candidate.sampleRateHz &&
                    confirmed.format.encoding == candidate.encoding
            }.getOrDefault(false)
        }

        fun clearPreferred(
            audioManager: AudioManager,
            audioAttributes: AndroidAudioAttributes,
            device: AudioDeviceInfo
        ) {
            runCatching {
                audioManager.clearPreferredMixerAttributes(audioAttributes, device)
            }
        }
    }
}
