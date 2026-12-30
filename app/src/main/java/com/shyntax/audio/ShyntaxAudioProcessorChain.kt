package com.shyntax.audio

import androidx.media3.common.C
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.AudioProcessorChain
import androidx.media3.common.audio.SonicAudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.SilenceSkippingAudioProcessor
import java.nio.ByteBuffer

/**
 * The app-owned replacement for Media3's `DefaultAudioProcessorChain`.
 *
 * Same processor order as before ([appProcessors], then silence skipping, then Sonic), but
 * silence skipping and Sonic are wrapped in [Pcm16OnlyAudioProcessor]. Upstream Media3 1.5.1
 * leaves the whole chain out of the float-output path because both of those processors throw
 * `UnhandledAudioFormatException` for anything but PCM16; with the guard in place the chain is
 * safe for Float32, which lets `scripts/setup-media3-ffmpeg.sh` patch `DefaultAudioSink` to run
 * it for high-resolution sources too (resampler → Rust DSP → limiter → analyzer).
 *
 * Playback parameters, silence skipping and media-duration mapping mirror
 * `DefaultAudioProcessorChain` exactly. The sink never applies speed/pitch through processors on
 * the float path, so tempo/pitch on Float32 streams stays unsupported, as it was upstream.
 */
@UnstableApi
class ShyntaxAudioProcessorChain(
    appProcessors: List<AudioProcessor>,
    private val silenceSkippingAudioProcessor: SilenceSkippingAudioProcessor = SilenceSkippingAudioProcessor(),
    private val sonicAudioProcessor: SonicAudioProcessor = SonicAudioProcessor()
) : AudioProcessorChain {
    private val silenceSkippingGuard = Pcm16OnlyAudioProcessor(silenceSkippingAudioProcessor)
    private val sonicGuard = Pcm16OnlyAudioProcessor(sonicAudioProcessor)

    // Media3 reads this once while building the sink, so the array is created once.
    private val audioProcessors: Array<AudioProcessor> =
        (appProcessors + listOf<AudioProcessor>(silenceSkippingGuard, sonicGuard)).toTypedArray()

    override fun getAudioProcessors(): Array<AudioProcessor> = audioProcessors

    override fun applyPlaybackParameters(playbackParameters: PlaybackParameters): PlaybackParameters {
        sonicAudioProcessor.setSpeed(playbackParameters.speed)
        sonicAudioProcessor.setPitch(playbackParameters.pitch)
        return playbackParameters
    }

    override fun applySkipSilenceEnabled(skipSilenceEnabled: Boolean): Boolean {
        silenceSkippingAudioProcessor.setEnabled(skipSilenceEnabled)
        return skipSilenceEnabled
    }

    // Only Sonic stretches time; the guard reports inactive whenever Sonic is not in the stream.
    override fun getMediaDuration(playoutDuration: Long): Long =
        if (sonicGuard.isActive()) sonicAudioProcessor.getMediaDuration(playoutDuration) else playoutDuration

    override fun getSkippedOutputFrameCount(): Long = silenceSkippingAudioProcessor.getSkippedFrames()
}

/**
 * Lets a PCM16-only Media3 processor sit in a chain that may also receive Float32 or other
 * encodings.
 *
 * For [C.ENCODING_PCM_16BIT] every call is forwarded untouched. For any other encoding
 * [configure] returns [AudioProcessor.AudioFormat.NOT_SET] and the guard reports inactive, so
 * Media3 skips it instead of the delegate throwing `UnhandledAudioFormatException`.
 *
 * Like `BaseAudioProcessor`, a configuration is only pending until [flush]: Media3 configures the
 * next track's pipeline while the previous one may still be draining through these same
 * instances, so the delegate keeps serving the old PCM16 stream until the flush that applies the
 * new format. That flush resets the delegate so no PCM16 state leaks into a later stream.
 */
@UnstableApi
class Pcm16OnlyAudioProcessor(private val delegate: AudioProcessor) : AudioProcessor {
    private var pendingDelegating = false
    private var activeDelegating = false
    private var delegateNeedsReset = false
    private var inputEnded = false

    @Throws(AudioProcessor.UnhandledAudioFormatException::class)
    override fun configure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding == C.ENCODING_PCM_16BIT) {
            val outputFormat = delegate.configure(inputAudioFormat)
            pendingDelegating = true
            delegateNeedsReset = true
            return outputFormat
        }
        pendingDelegating = false
        return AudioProcessor.AudioFormat.NOT_SET
    }

    override fun isActive(): Boolean = pendingDelegating && delegate.isActive()

    override fun getDurationAfterProcessorApplied(durationUs: Long): Long =
        if (isActive()) delegate.getDurationAfterProcessorApplied(durationUs) else durationUs

    override fun queueInput(inputBuffer: ByteBuffer) {
        // Media3 never queues into an inactive processor; failing loudly beats dropping audio.
        check(activeDelegating) { "Pcm16OnlyAudioProcessor menerima input saat tidak aktif" }
        delegate.queueInput(inputBuffer)
    }

    override fun queueEndOfStream() {
        if (activeDelegating) delegate.queueEndOfStream() else inputEnded = true
    }

    override fun getOutput(): ByteBuffer =
        if (activeDelegating) delegate.getOutput() else AudioProcessor.EMPTY_BUFFER

    override fun isEnded(): Boolean = if (activeDelegating) delegate.isEnded() else inputEnded

    override fun flush() {
        inputEnded = false
        activeDelegating = pendingDelegating
        if (activeDelegating) {
            delegate.flush()
        } else if (delegateNeedsReset) {
            delegate.reset()
            delegateNeedsReset = false
        }
    }

    override fun reset() {
        delegate.reset()
        pendingDelegating = false
        activeDelegating = false
        delegateNeedsReset = false
        inputEnded = false
    }
}
