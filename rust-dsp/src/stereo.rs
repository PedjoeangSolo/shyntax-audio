//! Stereo width and balance processing for 2-channel PCM streams.
//!
//! # Channel Rule
//! Active ONLY for 2-channel frames (`frame.len() == 2`). Mono (1-ch) and
//! surround (3..=8-ch) frames pass through unmodified.
//!
//! # Mathematical Laws
//! Applied in order **Width (Mid/Side) -> Balance (attenuation)** so hard
//! panning (`balance = ±1.0`) always silences the opposite channel cleanly.
//!
//! 1. **Constant-Power Mid/Side Width** (`width` in `0.0..=1.0`, mapped from UI `0..100`):
//!    - `M = 0.5 * (L + R)`, `S = 0.5 * (L - R)`
//!    - Side-to-Mid ratio `r = 1.0 + 0.5 * width` (`1.0` at 0%, `1.5` / +3.52 dB at 100%)
//!    - `g_M = sqrt(2.0 / (1.0 + r * r))`, `g_S = r * g_M`
//!    - `L' = g_M * M + g_S * S`, `R' = g_M * M - g_S * S`
//!    - Guarantees:
//!      - `g_M^2 + g_S^2 == 2.0` (exact constant power for uncorrelated stereo).
//!      - At `width = 0`: `g_M = g_S = 1.0` (exact neutral identity).
//!      - Mono (`L == R`, `S == 0`): `L' = R' = g_M * L >= 0.7845 * L` (-2.11 dB max);
//!        mono can never disappear or phase-cancel.
//!      - Worst-case peak gain over all `|L|, |R| <= 1` is `max(g_M, g_S) = g_S <= 1.1767`
//!        (+1.41 dB); gain never explodes.
//!
//! 2. **Attenuation-Only Linear Balance** (`balance` in `-1.0..=1.0`, default `0.0`):
//!    - If `balance >= 0.0`: `g_L = 1.0 - balance`, `g_R = 1.0`
//!    - If `balance < 0.0`:  `g_L = 1.0`, `g_R = 1.0 + balance`
//!    - Never boosts either channel above unity (`g_L, g_R in [0.0, 1.0]`).

use crate::pro_ext::CrossfeedPreset;

/// Per-frame smoothed stereo width + BS2B crossfeed + mono + balance processor.
#[derive(Debug, Clone)]
pub struct StereoProcessor {
    sample_rate: u32,
    width_current: f64,
    width_target: f64,
    balance_current: f64,
    balance_target: f64,
    crossfeed_current: f64,
    crossfeed_target: f64,
    crossfeed_preset: CrossfeedPreset,
    mono: bool,
    cf_lp_alpha: f64,
    cf_bleed_scale: f64,
    cf_direct_attenuation: f64,
    cf_lp_l: f64,
    cf_lp_r: f64,
    alpha: f64,
}

const SNAP_EPS: f64 = 1.0e-6;
const SMOOTH_TAU_SECONDS: f64 = 0.010;

impl StereoProcessor {
    pub fn new(sample_rate: u32) -> Self {
        let fs = (sample_rate.max(1)) as f64;
        let alpha = 1.0 - (-1.0 / (fs * SMOOTH_TAU_SECONDS)).exp();
        let mut s = Self {
            sample_rate: sample_rate.max(1),
            width_current: 0.0,
            width_target: 0.0,
            balance_current: 0.0,
            balance_target: 0.0,
            crossfeed_current: 0.0,
            crossfeed_target: 0.0,
            crossfeed_preset: CrossfeedPreset::Bauer,
            mono: false,
            cf_lp_alpha: 0.0,
            cf_bleed_scale: 0.38,
            cf_direct_attenuation: 0.19,
            cf_lp_l: 0.0,
            cf_lp_r: 0.0,
            alpha,
        };
        s.apply_crossfeed_preset_coeffs();
        s
    }

    fn apply_crossfeed_preset_coeffs(&mut self) {
        let fs = (self.sample_rate.max(1)) as f64;
        let (cutoff_hz, bleed, direct_atten) = match self.crossfeed_preset {
            // Bauer standard: 700 Hz, 4.5 dB feed
            CrossfeedPreset::Bauer => (700.0, 0.38, 0.19),
            // Chu Moy: 700 Hz, 6.0 dB feed (slightly gentler cross-bleed)
            CrossfeedPreset::ChuMoy => (700.0, 0.30, 0.15),
            // Jan Meier: 650 Hz, 9.5 dB feed (warm, subtle long-listening crossfeed)
            CrossfeedPreset::JanMeier => (650.0, 0.22, 0.11),
        };
        self.cf_lp_alpha = 1.0 - (-2.0 * std::f64::consts::PI * cutoff_hz / fs).exp();
        self.cf_bleed_scale = bleed;
        self.cf_direct_attenuation = direct_atten;
    }

    #[inline]
    pub fn set_crossfeed_preset(&mut self, preset: CrossfeedPreset) {
        if self.crossfeed_preset != preset {
            self.crossfeed_preset = preset;
            self.apply_crossfeed_preset_coeffs();
        }
    }

    #[inline]
    pub fn set_targets(&mut self, width: f32, balance: f32) {
        self.width_target = (width as f64).clamp(0.0, 1.0);
        self.balance_target = (balance as f64).clamp(-1.0, 1.0);
    }

    #[inline]
    pub fn set_crossfeed_and_mono(&mut self, crossfeed: f32, mono: bool) {
        self.crossfeed_target = (crossfeed as f64).clamp(0.0, 1.0);
        self.mono = mono;
    }

    /// Snaps smoothers immediately to current targets and clears crossfeed LP state.
    #[inline]
    pub fn snap_to_targets(&mut self) {
        self.width_current = self.width_target;
        self.balance_current = self.balance_target;
        self.crossfeed_current = self.crossfeed_target;
        self.cf_lp_l = 0.0;
        self.cf_lp_r = 0.0;
    }

    /// Returns `true` when width, crossfeed, mono, and balance are all neutral.
    #[inline]
    pub fn is_settled_neutral(&self) -> bool {
        self.width_current == 0.0
            && self.width_target == 0.0
            && self.balance_current == 0.0
            && self.balance_target == 0.0
            && self.crossfeed_current == 0.0
            && self.crossfeed_target == 0.0
            && !self.mono
    }

    /// Processes a single interleaved `f64` frame in-place. Non-stereo frames are left untouched.
    #[inline]
    pub fn process_frame_f64(&mut self, frame: &mut [f64]) {
        let w = advance_one_pole(&mut self.width_current, self.width_target, self.alpha);
        let b = advance_one_pole(&mut self.balance_current, self.balance_target, self.alpha);
        let cf = advance_one_pole(&mut self.crossfeed_current, self.crossfeed_target, self.alpha);

        if frame.len() != 2 || (w == 0.0 && b == 0.0 && cf == 0.0 && !self.mono) {
            return;
        }

        let mut left = frame[0];
        let mut right = frame[1];

        if self.mono {
            let m = 0.5 * (left + right);
            left = m;
            right = m;
        } else {
            if w > 0.0 {
                let mid = 0.5 * (left + right);
                let side = 0.5 * (left - right);
                let ratio = 1.0 + 0.5 * w;
                let g_mid = (2.0 / (1.0 + ratio * ratio)).sqrt();
                let g_side = ratio * g_mid;
                left = g_mid * mid + g_side * side;
                right = g_mid * mid - g_side * side;
            }

            if cf > 0.0 {
                // BS2B headphone crossfeed (Bauer / Chu Moy / Jan Meier preset)
                self.cf_lp_l += self.cf_lp_alpha * (left - self.cf_lp_l);
                self.cf_lp_r += self.cf_lp_alpha * (right - self.cf_lp_r);
                let bleed = self.cf_bleed_scale * cf;
                let direct = 1.0 - self.cf_direct_attenuation * cf;
                let out_l = left * direct + self.cf_lp_r * bleed;
                let out_r = right * direct + self.cf_lp_l * bleed;
                left = out_l;
                right = out_r;
            }
        }

        if b != 0.0 {
            if b > 0.0 {
                left *= 1.0 - b;
            } else {
                right *= 1.0 + b;
            }
        }

        frame[0] = left;
        frame[1] = right;
    }

    /// Processes a single interleaved `f32` frame. Non-stereo frames are left untouched.
    #[inline]
    pub fn process_frame(&mut self, frame: &mut [f32]) {
        if frame.len() != 2 {
            let _ = advance_one_pole(&mut self.width_current, self.width_target, self.alpha);
            let _ = advance_one_pole(&mut self.balance_current, self.balance_target, self.alpha);
            let _ = advance_one_pole(&mut self.crossfeed_current, self.crossfeed_target, self.alpha);
            return;
        }
        let mut f64_frame = [frame[0] as f64, frame[1] as f64];
        self.process_frame_f64(&mut f64_frame);
        frame[0] = f64_frame[0] as f32;
        frame[1] = f64_frame[1] as f32;
    }
}

#[inline]
fn advance_one_pole(current: &mut f64, target: f64, alpha: f64) -> f64 {
    let diff = target - *current;
    if diff.abs() <= SNAP_EPS {
        *current = target;
    } else {
        *current += diff * alpha;
    }
    *current
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn width_preserves_mono_and_bounds_peak_gain() {
        let mut proc = StereoProcessor::new(48_000);
        proc.set_targets(1.0, 0.0);
        proc.snap_to_targets();

        // Mono input must stay mono and well above 0.75 (exact sqrt(2/3.25) ~= 0.78446).
        let mut mono = [0.8_f32, 0.8_f32];
        proc.process_frame(&mut mono);
        assert!((mono[0] - mono[1]).abs() < 1e-6);
        assert!(
            mono[0] > 0.6 && mono[0] < 0.8,
            "mono output with 100% width should stay intact (~0.628), got {}",
            mono[0]
        );

        // Anti-phase worst case: peak gain bounded to <= 1.18 (+1.44 dB).
        let mut side = [1.0_f32, -1.0_f32];
        proc.process_frame(&mut side);
        assert!(side[0].abs() <= 1.18 && side[0].abs() > 1.15);
        assert!((side[0] + side[1]).abs() < 1e-6);

        // Stereo separation actually increases for L-only input.
        let mut left_only = [1.0_f32, 0.0_f32];
        proc.process_frame(&mut left_only);
        let side_out = 0.5 * (left_only[0] - left_only[1]);
        let mid_out = 0.5 * (left_only[0] + left_only[1]);
        let ratio = side_out / mid_out;
        assert!(
            (ratio - 1.5).abs() < 1e-5,
            "expected S/M ratio 1.5 at width=1.0, got {ratio}"
        );
    }

    #[test]
    fn balance_attenuates_opposite_channel_and_non_stereo_is_untouched() {
        let mut proc = StereoProcessor::new(48_000);
        proc.set_targets(1.0, 1.0);
        proc.snap_to_targets();

        // Hard right with width=100%: Left must still be exact 0.0 because width precedes balance.
        let mut frame = [0.7_f32, 0.5_f32];
        proc.process_frame(&mut frame);
        assert_eq!(frame[0], 0.0_f32);
        assert!(frame[1].is_finite() && frame[1] > 0.0);

        // Mono and 4-channel frames pass through untouched.
        let mut mono = [0.42_f32];
        proc.process_frame(&mut mono);
        assert_eq!(mono[0], 0.42_f32);

        let mut quad = [0.1_f32, 0.2, 0.3, 0.4];
        proc.process_frame(&mut quad);
        assert_eq!(quad, [0.1_f32, 0.2, 0.3, 0.4]);
    }

    #[test]
    fn bs2b_crossfeed_bleeds_low_frequencies_more_than_high_frequencies() {
        let measure_right_bleed = |freq_hz: f64| -> f64 {
            let mut proc = StereoProcessor::new(48_000);
            proc.set_crossfeed_and_mono(1.0, false);
            proc.snap_to_targets();
            let mut rms_r = 0.0_f64;
            let n = 4800;
            for i in 0..n {
                let s = (2.0 * std::f64::consts::PI * freq_hz * i as f64 / 48_000.0).sin() as f32;
                let mut frame = [s, 0.0_f32];
                proc.process_frame(&mut frame);
                if i >= 1200 {
                    rms_r += (frame[1] as f64) * (frame[1] as f64);
                }
            }
            (rms_r / (n - 1200) as f64).sqrt()
        };

        let low_bleed = measure_right_bleed(150.0);
        let high_bleed = measure_right_bleed(8_000.0);
        assert!(
            low_bleed > 0.15 && low_bleed > high_bleed * 3.0,
            "expected stronger low-freq crossfeed bleed ({low_bleed}) than high-freq ({high_bleed})"
        );
    }

    #[test]
    fn mono_downmix_sums_channels_equally_before_balance() {
        let mut proc = StereoProcessor::new(48_000);
        proc.set_crossfeed_and_mono(0.0, true);
        proc.snap_to_targets();

        let mut frame = [0.8_f32, 0.2_f32];
        proc.process_frame(&mut frame);
        assert!((frame[0] - 0.5).abs() < 1e-6);
        assert!((frame[1] - 0.5).abs() < 1e-6);
    }
}
