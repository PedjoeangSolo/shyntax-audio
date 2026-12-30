package com.shyntax.audio

import kotlin.math.exp
import kotlin.math.pow

/**
 * Pure-Kotlin real-time audio DSP engine for:
 * 1. 10-band Pro Parametric EQ (RBJ biquads in Double-precision Direct Form II Transposed,
 *    supporting 12/24/36/48 dB/oct cascaded slopes + preamp).
 * 2. 100-step IEM fine volume (attenuation-only, default off, click-free per-sample gain ramp).
 *
 * Contains zero Android/Media3 imports so it can be thoroughly unit-tested on plain JVM
 * and called with zero allocations per audio buffer on the Media3 audio thread.
 */
class KotlinBiquadDspEngine {
    private var sampleRateHz: Int = 48_000
    private var channelCount: Int = 2
    private var settings: KotlinProDspSettings = KotlinProDspSettings()

    // Flat arrays for zero-allocation audio processing:
    // Up to 40 biquad stages (10 bands * max 4 slope stages).
    private val b0 = DoubleArray(MAX_STAGES)
    private val b1 = DoubleArray(MAX_STAGES)
    private val b2 = DoubleArray(MAX_STAGES)
    private val a1 = DoubleArray(MAX_STAGES)
    private val a2 = DoubleArray(MAX_STAGES)
    private var activeStageCount: Int = 0

    // Per-channel DF-II transposed state: index = ch * MAX_STAGES + stage
    private var z1 = DoubleArray(MAX_CHANNELS * MAX_STAGES)
    private var z2 = DoubleArray(MAX_CHANNELS * MAX_STAGES)

    private var preampLinear: Double = 1.0
    private var targetAttenuationLinear: Double = 1.0
    private var currentAttenuationLinear: Double = 1.0
    private var gainRampCoeff: Double = 0.995
    private var proPeqActive: Boolean = false

    fun configure(sampleRateHz: Int, channelCount: Int) {
        this.sampleRateHz = sampleRateHz.coerceIn(8_000, 384_000)
        this.channelCount = channelCount.coerceIn(1, MAX_CHANNELS)
        // ~5 ms exponential smoothing time constant for click-free IEM volume changes.
        gainRampCoeff = exp(-1.0 / (this.sampleRateHz * 0.005))
        rebuildFilters(resetState = true)
    }

    fun updateSettings(next: KotlinProDspSettings) {
        val safe = next.normalized()
        val peqTopologyChanged =
            safe.isProPeqActive != settings.isProPeqActive ||
                safe.parametricBands != settings.parametricBands
        settings = safe
        if (peqTopologyChanged) {
            rebuildFilters(resetState = false)
        } else {
            updateGainsOnly()
        }
    }

    fun reset() {
        z1.fill(0.0)
        z2.fill(0.0)
        currentAttenuationLinear = targetAttenuationLinear
    }

    /** True when either Pro 10-band PEQ or IEM attenuation (or its ramp) is modifying audio. */
    fun isProcessingActive(): Boolean =
        proPeqActive ||
            settings.fineVolumeEnabled ||
            kotlin.math.abs(currentAttenuationLinear - 1.0) > 1.0e-6

    fun activeBiquadStageCount(): Int = activeStageCount

    /**
     * Processes a single interleaved sample value for [channel] in-place.
     * Caller ensures `channel in 0 until channelCount`.
     */
    fun processSample(sample: Double, channel: Int, attenuationGain: Double): Double {
        var x = if (sample.isFinite()) sample else 0.0
        if (proPeqActive) {
            x *= preampLinear
            val base = channel * MAX_STAGES
            var s = 0
            while (s < activeStageCount) {
                val idx = base + s
                val y = b0[s] * x + z1[idx]
                z1[idx] = b1[s] * x - a1[s] * y + z2[idx]
                z2[idx] = b2[s] * x - a2[s] * y
                x = if (y.isFinite()) y else 0.0
                s++
            }
        }
        return x * attenuationGain
    }

    /** Advances the smooth per-frame IEM attenuation gain (always strictly in [0.0, 1.0]). */
    fun nextFrameAttenuationGain(): Double {
        val target = targetAttenuationLinear.coerceIn(0.0, 1.0)
        val cur = currentAttenuationLinear
        val next = if (kotlin.math.abs(cur - target) < 1.0e-6) {
            target
        } else {
            target + (cur - target) * gainRampCoeff
        }
        currentAttenuationLinear = next.coerceIn(0.0, 1.0)
        return currentAttenuationLinear
    }

    /**
     * Processes interleaved Float PCM samples in-place.
     * Useful for both Media3 Float32 path and JVM unit tests.
     */
    fun processInterleavedFloat(buffer: FloatArray, sampleCount: Int = buffer.size) {
        if (!isProcessingActive()) return
        val chCount = channelCount
        val limit = sampleCount.coerceAtMost(buffer.size)
        var i = 0
        while (i + chCount <= limit) {
            val att = nextFrameAttenuationGain()
            var ch = 0
            while (ch < chCount) {
                val out = processSample(buffer[i + ch].toDouble(), ch, att)
                buffer[i + ch] = out.toFloat()
                ch++
            }
            i += chCount
        }
    }

    /**
     * Processes interleaved PCM16 samples in-place with soft clamping at full-scale bounds.
     */
    fun processInterleavedPcm16(buffer: ShortArray, sampleCount: Int = buffer.size) {
        if (!isProcessingActive()) return
        val chCount = channelCount
        val limit = sampleCount.coerceAtMost(buffer.size)
        var i = 0
        while (i + chCount <= limit) {
            val att = nextFrameAttenuationGain()
            var ch = 0
            while (ch < chCount) {
                val normalized = buffer[i + ch].toDouble() / 32768.0
                val out = processSample(normalized, ch, att)
                val scaled = (out * 32768.0).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                buffer[i + ch] = scaled.toShort()
                ch++
            }
            i += chCount
        }
    }

    private fun rebuildFilters(resetState: Boolean) {
        val wasActive = proPeqActive
        proPeqActive = settings.isProPeqActive
        var count = 0
        if (proPeqActive) {
            for (band in settings.parametricBands) {
                val stages = EqBiquadCoeffs.designCascaded(band, sampleRateHz)
                for (c in stages) {
                    if (count >= MAX_STAGES) break
                    b0[count] = c.b0
                    b1[count] = c.b1
                    b2[count] = c.b2
                    a1[count] = c.a1
                    a2[count] = c.a2
                    count++
                }
            }
        }
        activeStageCount = count
        if (resetState || !proPeqActive || !wasActive) {
            z1.fill(0.0)
            z2.fill(0.0)
        }
        updateGainsOnly()
        if (resetState) {
            currentAttenuationLinear = targetAttenuationLinear
        }
    }

    private fun updateGainsOnly() {
        preampLinear = if (proPeqActive) {
            10.0.pow(settings.preampDb.toDouble().coerceIn(-12.0, 12.0) / 20.0)
        } else {
            1.0
        }
        // Strictly attenuation-only: never boosts above 1.0!
        targetAttenuationLinear = settings.fineVolumeLinearGain.coerceIn(0.0, 1.0)
    }

    companion object {
        const val MAX_BANDS = KotlinProDspSettings.PRO_PARAMETRIC_BAND_COUNT
        const val MAX_STAGES_PER_BAND = 4
        const val MAX_STAGES = MAX_BANDS * MAX_STAGES_PER_BAND
        const val MAX_CHANNELS = 8
    }
}
