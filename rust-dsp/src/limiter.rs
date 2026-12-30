//! Linked-channel peak limiter consistent with `ShyntaxLimiterProcessor.kt`.
//!
//! # Algorithm
//! - Ceiling: `-1.0 dBFS` (`0.8912509` linear) by default, configurable within `[0.1, 1.0]`.
//! - Attack: instantaneous (0-sample attack) using linked max-peak across all
//!   channels in the current frame.
//! - Release: 50 ms exponential decay (`release = exp(-1.0 / (sample_rate * 0.050))`),
//!   configurable within `[5.0, 500.0]` ms.
//! - Below threshold (when `current_gain >= 1.0`): samples are untouched.
//! - Non-finite safety: `NaN` is replaced with `0.0` and `±Infinity` with
//!   `±ceiling` without ever poisoning `current_gain`.

use crate::params::{
    DEFAULT_LIMITER_CEILING, DEFAULT_LIMITER_RELEASE_MS, MAX_LIMITER_CEILING,
    MAX_LIMITER_RELEASE_MS, MIN_LIMITER_CEILING, MIN_LIMITER_RELEASE_MS,
};

/// Linked-channel peak limiter with instant attack and exponential release.
#[derive(Debug, Clone)]
pub struct PeakLimiter {
    sample_rate: u32,
    enabled: bool,
    ceiling: f32,
    release_ms: f32,
    release_coeff: f64,
    current_gain: f64,
}

impl PeakLimiter {
    pub fn new(sample_rate: u32) -> Self {
        let mut limiter = Self {
            sample_rate: sample_rate.max(1),
            enabled: false,
            ceiling: DEFAULT_LIMITER_CEILING,
            release_ms: DEFAULT_LIMITER_RELEASE_MS,
            release_coeff: 0.0,
            current_gain: 1.0,
        };
        limiter.recompute_release_coeff();
        limiter
    }

    /// Updates limiter settings. Disabling resets `current_gain` to `1.0`,
    /// matching `ShyntaxLimiterProcessor.kt`.
    pub fn configure(&mut self, enabled: bool, ceiling: f32, release_ms: f32) {
        self.enabled = enabled;
        if !enabled {
            self.current_gain = 1.0;
        }
        self.ceiling = ceiling.clamp(MIN_LIMITER_CEILING, MAX_LIMITER_CEILING);
        let next_release = release_ms.clamp(MIN_LIMITER_RELEASE_MS, MAX_LIMITER_RELEASE_MS);
        if (next_release - self.release_ms).abs() > 1.0e-6 {
            self.release_ms = next_release;
            self.recompute_release_coeff();
        }
    }

    #[inline]
    pub fn is_enabled(&self) -> bool {
        self.enabled
    }

    #[inline]
    pub fn current_gain(&self) -> f32 {
        self.current_gain as f32
    }

    pub fn set_sample_rate(&mut self, sample_rate: u32) {
        let fs = sample_rate.max(1);
        if fs != self.sample_rate {
            self.sample_rate = fs;
            self.recompute_release_coeff();
        }
    }

    #[inline]
    pub fn reset(&mut self) {
        self.current_gain = 1.0;
    }

    /// Processes a single interleaved `f64` frame in-place and returns the linear
    /// gain applied to this frame (`1.0` when disabled or below threshold).
    #[inline]
    pub fn process_frame_f64(&mut self, frame: &mut [f64]) -> f32 {
        if !self.enabled {
            self.current_gain = 1.0;
            return 1.0;
        }

        let ceiling = self.ceiling as f64;
        let mut frame_peak = 0.0_f64;
        for &s in frame.iter() {
            if s.is_finite() {
                let mag = s.abs();
                if mag > frame_peak {
                    frame_peak = mag;
                }
            }
        }

        let target_gain = if frame_peak > ceiling {
            let ratio = ceiling / frame_peak;
            if ratio.is_finite() && ratio > 0.0 {
                ratio
            } else {
                1.0
            }
        } else {
            1.0
        };

        let released_gain = 1.0 - (1.0 - self.current_gain) * self.release_coeff;
        let next_gain = target_gain.min(released_gain);
        self.current_gain = if next_gain.is_finite() {
            next_gain.clamp(0.0, 1.0)
        } else {
            1.0
        };

        let gain_f64 = self.current_gain;
        for sample in frame.iter_mut() {
            let s = *sample;
            if s.is_nan() {
                *sample = 0.0;
            } else if s.is_infinite() {
                *sample = if s.is_sign_positive() { ceiling } else { -ceiling };
            } else if gain_f64 < 1.0 {
                let scaled = s * gain_f64;
                *sample = if scaled.is_finite() {
                    scaled.clamp(-ceiling, ceiling)
                } else {
                    0.0
                };
            }
        }

        self.current_gain as f32
    }

    /// Processes a single interleaved frame in-place and returns the linear
    /// gain applied to this frame (`1.0` when disabled or below threshold).
    #[inline]
    pub fn process_frame(&mut self, frame: &mut [f32]) -> f32 {
        if !self.enabled {
            self.current_gain = 1.0;
            return 1.0;
        }

        let ceiling = self.ceiling as f64;
        let mut frame_peak = 0.0_f64;
        for &s in frame.iter() {
            if s.is_finite() {
                let mag = (s as f64).abs();
                if mag > frame_peak {
                    frame_peak = mag;
                }
            }
        }

        let target_gain = if frame_peak > ceiling {
            let ratio = ceiling / frame_peak;
            if ratio.is_finite() && ratio > 0.0 {
                ratio
            } else {
                1.0
            }
        } else {
            1.0
        };

        let released_gain = 1.0 - (1.0 - self.current_gain) * self.release_coeff;
        let next_gain = target_gain.min(released_gain);
        self.current_gain = if next_gain.is_finite() {
            next_gain.clamp(0.0, 1.0)
        } else {
            1.0
        };

        let gain_f64 = self.current_gain;
        let ceiling_f32 = self.ceiling;
        for sample in frame.iter_mut() {
            let s = *sample;
            if s.is_nan() {
                *sample = 0.0;
            } else if s.is_infinite() {
                *sample = if s.is_sign_positive() {
                    ceiling_f32
                } else {
                    -ceiling_f32
                };
            } else if gain_f64 < 1.0 {
                let scaled = (s as f64) * gain_f64;
                *sample = if scaled.is_finite() {
                    (scaled as f32).clamp(-ceiling_f32, ceiling_f32)
                } else {
                    0.0
                };
            }
        }

        self.current_gain as f32
    }

    fn recompute_release_coeff(&mut self) {
        let release_sec = (self.release_ms as f64) * 1.0e-3;
        self.release_coeff = (-1.0 / ((self.sample_rate as f64) * release_sec)).exp();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn below_threshold_samples_are_unchanged() {
        let mut lim = PeakLimiter::new(48_000);
        lim.configure(true, DEFAULT_LIMITER_CEILING, DEFAULT_LIMITER_RELEASE_MS);
        let original = [0.25_f32, -0.5_f32];
        let mut frame = original;
        let g = lim.process_frame(&mut frame);
        assert_eq!(g, 1.0);
        assert_eq!(frame, original);
    }

    #[test]
    fn above_threshold_never_exceeds_ceiling_and_releases_after_transient() {
        let fs = 48_000;
        let mut lim = PeakLimiter::new(fs);
        lim.configure(true, DEFAULT_LIMITER_CEILING, 50.0);

        // Loud transient on left channel, quiet on right -> linked attenuation.
        let mut loud = [2.0_f32, 0.5_f32];
        let g0 = lim.process_frame(&mut loud);
        assert!(loud[0].abs() <= DEFAULT_LIMITER_CEILING + 1e-6);
        assert!((loud[0] - DEFAULT_LIMITER_CEILING).abs() < 1e-5);
        // Right channel scaled by exact same linked gain.
        assert!((loud[1] - 0.5 * g0).abs() < 1e-5);
        assert!(g0 < 0.5);

        // Release over 50 ms (1 time constant): (1 - g) shrinks by 1/e (~0.3679).
        let frames_50ms = (fs as usize) * 50 / 1000;
        let mut g_after_50ms = g0;
        for _ in 0..frames_50ms {
            let mut quiet = [0.1_f32, -0.1_f32];
            g_after_50ms = lim.process_frame(&mut quiet);
            assert!(quiet[0].abs() <= DEFAULT_LIMITER_CEILING);
        }
        let expected_50ms = 1.0 - (1.0 - (g0 as f64)) * (-1.0_f64).exp();
        // Tolerance 1e-3 covers float/rounding over 2400 exponential steps.
        assert!(
            ((g_after_50ms as f64) - expected_50ms).abs() < 1e-3,
            "after 50 ms expected gain ~{expected_50ms}, got {g_after_50ms}"
        );

        // After 500 ms (10 time constants), gain recovers to > 0.9999.
        for _ in 0..(frames_50ms * 9) {
            let mut quiet = [0.1_f32, -0.1_f32];
            lim.process_frame(&mut quiet);
        }
        assert!(lim.current_gain() > 0.9999);
    }

    #[test]
    fn non_finite_inputs_do_not_poison_limiter_state() {
        let mut lim = PeakLimiter::new(48_000);
        lim.configure(true, DEFAULT_LIMITER_CEILING, 50.0);

        let mut corrupt = [f32::NAN, f32::INFINITY];
        let g = lim.process_frame(&mut corrupt);
        assert!(g.is_finite() && g == 1.0);
        assert_eq!(corrupt[0], 0.0);
        assert_eq!(corrupt[1], DEFAULT_LIMITER_CEILING);

        let mut corrupt_neg = [f32::NEG_INFINITY, f32::NAN];
        lim.process_frame(&mut corrupt_neg);
        assert_eq!(corrupt_neg[0], -DEFAULT_LIMITER_CEILING);
        assert_eq!(corrupt_neg[1], 0.0);

        let mut clean = [0.4_f32, -0.3_f32];
        let g_clean = lim.process_frame(&mut clean);
        assert_eq!(g_clean, 1.0);
        assert_eq!(clean, [0.4_f32, -0.3_f32]);
    }

    #[test]
    fn ceiling_is_never_exceeded_across_loud_waveforms_and_sample_rates() {
        let ceiling = DEFAULT_LIMITER_CEILING;
        let tol = 1.0e-6_f32;

        for &fs in &[44_100_u32, 48_000, 96_000, 192_000] {
            let mut lim = PeakLimiter::new(fs);
            lim.configure(true, ceiling, DEFAULT_LIMITER_RELEASE_MS);

            // 1. +24 dBFS overdrive sine wave (peak 16.0).
            for n in 0..4_096 {
                let phase = 2.0 * std::f64::consts::PI * 997.0 * (n as f64) / (fs as f64);
                let mut frame = [(16.0 * phase.sin()) as f32, (-12.0 * phase.cos()) as f32];
                let g = lim.process_frame(&mut frame);
                assert!(g.is_finite() && g > 0.0 && g <= 1.0);
                assert!(
                    frame[0].is_finite() && frame[0].abs() <= ceiling + tol,
                    "fs={fs} sine L exceeded ceiling: {}",
                    frame[0]
                );
                assert!(
                    frame[1].is_finite() && frame[1].abs() <= ceiling + tol,
                    "fs={fs} sine R exceeded ceiling: {}",
                    frame[1]
                );
            }

            // 2. Hard step, polarity reversals, and asymmetric spikes interleaved with quiet frames.
            let stimuli: [[f32; 2]; 8] = [
                [0.0, 0.0],
                [8.0, -8.0],
                [-10.0, 10.0],
                [12.0, -0.25],
                [0.1, -0.1],
                [25.0, 0.0],
                [-0.5, -30.0],
                [0.05, 0.05],
            ];
            for rep in 0..256 {
                let src = stimuli[rep % stimuli.len()];
                let mut frame = src;
                let g = lim.process_frame(&mut frame);
                assert!(g.is_finite() && g > 0.0 && g <= 1.0);
                assert!(
                    frame[0].is_finite() && frame[0].abs() <= ceiling + tol,
                    "fs={fs} stimulus L exceeded ceiling: {}",
                    frame[0]
                );
                assert!(
                    frame[1].is_finite() && frame[1].abs() <= ceiling + tol,
                    "fs={fs} stimulus R exceeded ceiling: {}",
                    frame[1]
                );
                // Stereo linking check: both channels are multiplied by identical gain g.
                assert!((frame[0] - src[0] * g).abs() <= 1.0e-4);
                assert!((frame[1] - src[1] * g).abs() <= 1.0e-4);
            }
        }
    }
}
