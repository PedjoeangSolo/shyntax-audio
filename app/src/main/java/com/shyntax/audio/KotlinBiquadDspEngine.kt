package com.shyntax.audio

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.pow

/**
 * Pure-Kotlin 64-bit (`Double`) real-time audio DSP engine for:
 * 1. **10-Band Pro Parametric EQ** (all 9 RBJ filter topologies including All-Pass,
 *    12/24/36/48 dB/oct cascaded slopes + Preamp in Direct Form II Transposed).
 * 2. **Channel & Phase Utility** (Swap L↔R, Invert Phase L / R, Mid/Side Solo monitoring:
 *    Normal, Mid Mono, Side L−R).
 *
 * Contains zero Android/Media3 imports so it can be thoroughly unit-tested on plain JVM
 * and runs with zero allocations per audio buffer on the Media3 audio thread.
 */
class KotlinBiquadDspEngine {
    private var sampleRateHz: Int = 48_000
    private var channelCount: Int = 2

    private var eqEnabled: Boolean = false
    private var preampDb: Float = 0f
    private var proSettings: ProDspSettings = ProDspSettings()

    // Flat arrays for zero-allocation audio processing:
    // Up to 40 biquad stages (10 bands * max 4 slope stages).
    private val b0 = DoubleArray(MAX_STAGES)
    private val b1 = DoubleArray(MAX_STAGES)
    private val b2 = DoubleArray(MAX_STAGES)
    private val a1 = DoubleArray(MAX_STAGES)
    private val a2 = DoubleArray(MAX_STAGES)
    private var activeStageCount: Int = 0

    // Per-channel DF-II transposed state: index = ch * MAX_STAGES + stage
    private val z1 = DoubleArray(MAX_CHANNELS * MAX_STAGES)
    private val z2 = DoubleArray(MAX_CHANNELS * MAX_STAGES)

    private var preampLinear: Double = 1.0
    private var proPeqActive: Boolean = false
    private var channelUtilityActive: Boolean = false

    fun configure(sampleRateHz: Int, channelCount: Int) {
        this.sampleRateHz = sampleRateHz.coerceIn(8_000, 384_000)
        this.channelCount = channelCount.coerceIn(1, MAX_CHANNELS)
        rebuildFilters(resetState = true)
    }

    fun updateSettings(
        eqEnabled: Boolean,
        preampDb: Float,
        proSettings: ProDspSettings
    ) {
        val safePro = proSettings.normalized()
        val safePreamp = if (preampDb.isFinite()) preampDb.coerceIn(-12f, 12f) else 0f
        val nextPeqActive = eqEnabled && safePro.proPeqEnabled
        val topologyChanged =
            nextPeqActive != proPeqActive ||
                safePro.parametricBands != this.proSettings.parametricBands

        this.eqEnabled = eqEnabled
        this.preampDb = safePreamp
        this.proSettings = safePro
        this.channelUtilityActive =
            safePro.swapLr ||
                safePro.invertL ||
                safePro.invertR ||
                safePro.msMonitorMode != MsMonitorMode.NORMAL

        if (topologyChanged) {
            rebuildFilters(resetState = false)
        } else {
            updatePreampGain()
        }
    }

    fun reset() {
        z1.fill(0.0)
        z2.fill(0.0)
    }

    /** True when either Pro 10-Band PEQ or Channel/Phase/Mid-Side utility is active. */
    fun isProcessingActive(): Boolean = proPeqActive || channelUtilityActive

    fun isProPeqActive(): Boolean = proPeqActive

    fun activeBiquadStageCount(): Int = activeStageCount

    /**
     * Processes one sample through the 64-bit cascaded RBJ biquad bank (if Pro PEQ active).
     */
    fun processBiquadSample(sample: Double, channel: Int): Double {
        var x = if (sample.isFinite()) sample else 0.0
        if (!proPeqActive) return x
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
        return x
    }

    /**
     * Processes a single frame (`frame[0 until channelCount]`) in-place:
     * 1) Pro 10-Band 64-bit Biquad PEQ (+ Preamp)
     * 2) Channel & Phase Utility (Swap L↔R, Invert L/R, Mid/Side Solo on stereo)
     */
    fun processFrameInPlace(frame: DoubleArray) {
        val chCount = channelCount
        if (proPeqActive) {
            var ch = 0
            while (ch < chCount) {
                frame[ch] = processBiquadSample(frame[ch], ch)
                ch++
            }
        }
        if (channelUtilityActive && chCount >= 2) {
            var l = if (frame[0].isFinite()) frame[0] else 0.0
            var r = if (frame[1].isFinite()) frame[1] else 0.0
            if (proSettings.swapLr) {
                val tmp = l
                l = r
                r = tmp
            }
            if (proSettings.invertL) l = -l
            if (proSettings.invertR) r = -r
            when (proSettings.msMonitorMode) {
                MsMonitorMode.NORMAL -> Unit
                MsMonitorMode.MID_ONLY -> {
                    val mid = 0.5 * (l + r)
                    l = mid
                    r = mid
                }
                MsMonitorMode.SIDE_ONLY -> {
                    val side = 0.5 * (l - r)
                    l = side
                    r = -side
                }
            }
            frame[0] = l
            frame[1] = r
        } else if (channelUtilityActive && chCount == 1 && proSettings.invertL) {
            frame[0] = -frame[0]
        }
    }

    /** Processes interleaved Float PCM samples in-place (JVM unit tests & Float32 path). */
    fun processInterleavedFloat(buffer: FloatArray, sampleCount: Int = buffer.size) {
        if (!isProcessingActive()) return
        val chCount = channelCount
        val limit = sampleCount.coerceAtMost(buffer.size)
        val scratch = DoubleArray(chCount)
        var i = 0
        while (i + chCount <= limit) {
            var ch = 0
            while (ch < chCount) {
                scratch[ch] = buffer[i + ch].toDouble()
                ch++
            }
            processFrameInPlace(scratch)
            ch = 0
            while (ch < chCount) {
                buffer[i + ch] = scratch[ch].toFloat()
                ch++
            }
            i += chCount
        }
    }

    private fun rebuildFilters(resetState: Boolean) {
        val wasActive = proPeqActive
        proPeqActive = eqEnabled && proSettings.proPeqEnabled
        var count = 0
        if (proPeqActive) {
            for (band in proSettings.parametricBands) {
                val stages = EqBiquadCoeffs.designCascade(
                    filterType = band.filterType,
                    sampleRateHz = sampleRateHz,
                    freqHz = band.frequencyHz.toDouble(),
                    q = band.q.toDouble(),
                    gainDb = band.gainDb.toDouble(),
                    slopeOrder = band.slopeOrder
                )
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
        updatePreampGain()
    }

    private fun updatePreampGain() {
        preampLinear = if (proPeqActive && abs(preampDb) > 1e-5f) {
            10.0.pow(preampDb.toDouble() / 20.0)
        } else {
            1.0
        }
    }

    companion object {
        const val MAX_BANDS = ProDspSettings.PRO_PARAMETRIC_BAND_COUNT
        const val MAX_STAGES_PER_BAND = 4
        const val MAX_STAGES = MAX_BANDS * MAX_STAGES_PER_BAND
        const val MAX_CHANNELS = 8
    }
}

/**
 * Pure-Kotlin 64-bit (`Double`) click-free 100-step IEM Fine Volume attenuator (`0.4 dB/step`).
 * Strictly attenuation-only (`linearGain in [0.0, 1.0]`, never boosts above 0 dB).
 */
class KotlinFineVolumeEngine {
    private var sampleRateHz: Int = 48_000
    private var enabled: Boolean = false
    private var targetLinear: Double = 1.0
    private var currentLinear: Double = 1.0
    private var rampCoeff: Double = 0.995

    fun configure(sampleRateHz: Int) {
        this.sampleRateHz = sampleRateHz.coerceIn(8_000, 384_000)
        rampCoeff = exp(-1.0 / (this.sampleRateHz * 0.005))
        currentLinear = targetLinear
    }

    fun updateSettings(fineVolumeEnabled: Boolean, fineVolumeStep: Int) {
        enabled = fineVolumeEnabled
        val clampedStep = fineVolumeStep.coerceIn(0, ProDspSettings.FINE_VOLUME_MAX_STEP)
        targetLinear = when {
            !fineVolumeEnabled || clampedStep >= ProDspSettings.FINE_VOLUME_MAX_STEP -> 1.0
            clampedStep == 0 -> 0.0
            else -> {
                val db = ProDspSettings.fineVolumeStepToDb(clampedStep).toDouble()
                10.0.pow(db / 20.0).coerceIn(0.0, 1.0)
            }
        }
    }

    fun reset() {
        currentLinear = targetLinear
    }

    fun isActive(): Boolean = enabled || abs(currentLinear - 1.0) > 1.0e-6

    fun nextFrameGain(): Double {
        val target = targetLinear.coerceIn(0.0, 1.0)
        val cur = currentLinear
        val next = if (abs(cur - target) < 1.0e-6) {
            target
        } else {
            target + (cur - target) * rampCoeff
        }
        currentLinear = next.coerceIn(0.0, 1.0)
        return currentLinear
    }

    fun processInterleavedFloat(samples: FloatArray, channels: Int = 2) {
        if (!isActive() || channels <= 0) return
        val frameCount = samples.size / channels
        for (f in 0 until frameCount) {
            val g = nextFrameGain()
            val base = f * channels
            for (ch in 0 until channels) {
                samples[base + ch] = (samples[base + ch].toDouble() * g).toFloat()
            }
        }
    }

    companion object {
        fun stepToLinearGain(step: Int): Double {
            val clamped = step.coerceIn(0, ProDspSettings.FINE_VOLUME_MAX_STEP)
            return when {
                clamped <= 0 -> 0.0
                clamped >= ProDspSettings.FINE_VOLUME_MAX_STEP -> 1.0
                else -> 10.0.pow(ProDspSettings.fineVolumeStepToDb(clamped).toDouble() / 20.0).coerceIn(0.0, 1.0)
            }
        }
    }
}
