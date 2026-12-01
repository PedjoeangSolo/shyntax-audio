package com.shyntax.audio

import android.media.audiofx.AudioEffect
import android.media.audiofx.BassBoost
import android.media.audiofx.EnvironmentalReverb
import android.media.audiofx.LoudnessEnhancer
import android.media.audiofx.PresetReverb
import android.media.audiofx.Virtualizer

/** Knob values (0..1) for the reverb panel, mirroring the on-screen controls. */
data class ReverbSettings(
    val enabled: Boolean = false,
    val damp: Float = 0f,
    val filter: Float = 0f,
    val decay: Float = 0f,
    val preDelay: Float = 0f,
    val preDelayMix: Float = 0f,
    val size: Float = 0f,
    val mix: Float = 0f
)

/**
 * Optional Android playback-session effects. Unsupported effects fail closed.
 * Effects are attached only while non-zero/enabled and released when turned off
 * so idle playback stays on the plain output path.
 */
class NativeDspEngine(private val sessionId: Int) {
    private var bass: BassBoost? = null
    private var virtualizer: Virtualizer? = null
    private var loudness: LoudnessEnhancer? = null
    private var presetReverb: PresetReverb? = null
    private var envReverb: EnvironmentalReverb? = null

    private fun releaseEffect(effect: AudioEffect?) {
        if (effect == null) return
        runCatching { effect.enabled = false }
        runCatching { effect.release() }
    }

    fun apply(bassPercent: Int, widthPercent: Int, loudnessMb: Int) {
        if (bassPercent > 0) {
            runCatching {
                val effect = bass ?: BassBoost(0, sessionId).also { bass = it }
                if (effect.strengthSupported) {
                    effect.setStrength((bassPercent.coerceIn(0, 100) * 10).toShort())
                    effect.enabled = true
                } else {
                    releaseEffect(effect)
                    bass = null
                }
            }.onFailure {
                releaseEffect(bass)
                bass = null
            }
        } else {
            releaseEffect(bass)
            bass = null
        }

        if (widthPercent > 0) {
            runCatching {
                val effect = virtualizer ?: Virtualizer(0, sessionId).also { virtualizer = it }
                if (effect.strengthSupported) {
                    effect.setStrength((widthPercent.coerceIn(0, 100) * 10).toShort())
                    effect.enabled = true
                } else {
                    releaseEffect(effect)
                    virtualizer = null
                }
            }.onFailure {
                releaseEffect(virtualizer)
                virtualizer = null
            }
        } else {
            releaseEffect(virtualizer)
            virtualizer = null
        }

        if (loudnessMb > 0) {
            runCatching {
                val effect = loudness ?: LoudnessEnhancer(sessionId).also { loudness = it }
                effect.setTargetGain(loudnessMb.coerceIn(0, 1000))
                effect.enabled = true
            }.onFailure {
                releaseEffect(loudness)
                loudness = null
            }
        } else {
            releaseEffect(loudness)
            loudness = null
        }
    }

    /**
     * Full parametric reverb through EnvironmentalReverb: the panel knobs map onto
     * decay time / HF ratio (Damp), room HF level (Filter), decay (Pudar), reverb and
     * reflections delay (Pra-Delay), reflections level (Mix Pra-Delay), diffusion and
     * density (Ukuran), and reverb level (Mix). Devices without EnvironmentalReverb
     * fall back to the nearest PresetReverb room size.
     */
    fun applyReverb(s: ReverbSettings) {
        if (!s.enabled) {
            releaseEffect(envReverb)
            envReverb = null
            releaseEffect(presetReverb)
            presetReverb = null
            return
        }
        val env = envReverb ?: runCatching { EnvironmentalReverb(0, sessionId) }.getOrNull()?.also { envReverb = it }
        if (env != null) {
            releaseEffect(presetReverb)
            presetReverb = null
            runCatching {
                env.setRoomLevel(0.toShort())
                env.setRoomHFLevel((-9000f * s.filter).toInt().toShort())
                env.setDecayTime((100f + s.decay * 19900f).toInt())
                env.setDecayHFRatio((2000f - s.damp * 1900f).toInt().toShort())
                env.setReflectionsLevel((-9000f + s.preDelayMix * 9000f).toInt().toShort())
                env.setReflectionsDelay((s.preDelay * 300f).toInt())
                env.setReverbLevel((-6000f + s.mix * 6000f).toInt().toShort())
                env.setReverbDelay((s.preDelay * 300f).toInt())
                env.setDiffusion((100f + s.size * 900f).toInt().toShort())
                env.setDensity((100f + s.size * 900f).toInt().toShort())
                env.enabled = true
            }.onFailure {
                releaseEffect(env)
                envReverb = null
            }
            return
        }
        runCatching {
            val effect = presetReverb ?: PresetReverb(0, sessionId).also { presetReverb = it }
            effect.preset = when {
                s.size < 0.34f -> PresetReverb.PRESET_SMALLROOM
                s.size < 0.67f -> PresetReverb.PRESET_MEDIUMHALL
                else -> PresetReverb.PRESET_LARGEHALL
            }
            effect.enabled = true
        }.onFailure {
            releaseEffect(presetReverb)
            presetReverb = null
        }
    }

    fun release() {
        releaseEffect(bass)
        bass = null
        releaseEffect(virtualizer)
        virtualizer = null
        releaseEffect(loudness)
        loudness = null
        releaseEffect(presetReverb)
        presetReverb = null
        releaseEffect(envReverb)
        envReverb = null
    }
}
