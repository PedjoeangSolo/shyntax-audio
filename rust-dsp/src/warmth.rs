//! Analog Tube Triode & Magnetic Tape harmonic warmth saturator in `f64`.
//!
//! Designed to run inside `DspEngine`'s 2× Kaiser FIR polyphase oversampler so
//! generated 2nd and 3rd harmonics never fold back across Nyquist as aliasing.

const MAX_CH: usize = 8;
const SMOOTH_TAU_SECONDS: f64 = 0.012;
const SNAP_EPS: f64 = 1.0e-6;

/// Selectable harmonic warmth topology.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u32)]
pub enum WarmthMode {
    Off = 0,
    /// Asymmetric Class-A triode tube saturation (rich 2nd harmonic warmth + DC blocker).
    Tube = 1,
    /// Smooth magnetic tape hysteresis-style saturation (warm odd/even glow + gentle HF silk).
    Tape = 2,
}

impl WarmthMode {
    #[inline]
    pub const fn from_u32(code: u32) -> Option<Self> {
        match code {
            0 => Some(Self::Off),
            1 => Some(Self::Tube),
            2 => Some(Self::Tape),
            _ => None,
        }
    }
}

/// Zero-allocation stereo/multichannel Tube & Tape harmonic warmth processor.
#[derive(Debug, Clone)]
pub struct HarmonicWarmth {
    sample_rate: u32,
    mode: WarmthMode,
    drive_current: f64,
    drive_target: f64,
    mix_current: f64,
    mix_target: f64,
    smooth_alpha: f64,
    /// 1st-order DC blocker state per channel (`y[n] = x[n] - x[n-1] + r * y[n-1]`).
    dc_r: f64,
    dc_prev_x: [f64; MAX_CH],
    dc_prev_y: [f64; MAX_CH],
    /// Gentle tape head HF silk 1-pole low-pass state (~12 kHz).
    tape_lp_alpha: f64,
    tape_lp_state: [f64; MAX_CH],
}

impl HarmonicWarmth {
    pub fn new(sample_rate: u32) -> Self {
        let mut s = Self {
            sample_rate: sample_rate.max(8_000),
            mode: WarmthMode::Off,
            drive_current: 0.0,
            drive_target: 0.0,
            mix_current: 0.0,
            mix_target: 0.0,
            smooth_alpha: 0.0,
            dc_r: 0.9985,
            dc_prev_x: [0.0; MAX_CH],
            dc_prev_y: [0.0; MAX_CH],
            tape_lp_alpha: 0.5,
            tape_lp_state: [0.0; MAX_CH],
        };
        s.set_sample_rate(sample_rate);
        s
    }

    pub fn set_sample_rate(&mut self, sample_rate: u32) {
        let fs = (sample_rate.max(8_000)) as f64;
        self.sample_rate = sample_rate.max(8_000);
        self.smooth_alpha = 1.0 - (-1.0 / (fs * SMOOTH_TAU_SECONDS)).exp();
        // ~10 Hz DC blocker pole
        self.dc_r = (-2.0 * std::f64::consts::PI * 10.0 / fs).exp().clamp(0.99, 0.9999);
        // Gentle magnetic head HF roll-off (~13 kHz, blended subtly with drive)
        self.tape_lp_alpha = (1.0 - (-2.0 * std::f64::consts::PI * 13_000.0 / fs).exp()).clamp(0.05, 1.0);
        self.reset_filter_states();
    }

    pub fn set_params(&mut self, mode: WarmthMode, drive: f32, mix: f32) {
        self.mode = mode;
        if mode == WarmthMode::Off {
            self.drive_target = 0.0;
            self.mix_target = 0.0;
        } else {
            self.drive_target = (drive as f64).clamp(0.0, 1.0);
            self.mix_target = (mix as f64).clamp(0.0, 1.0);
        }
    }

    pub fn reset(&mut self) {
        self.drive_current = self.drive_target;
        self.mix_current = self.mix_target;
        self.reset_filter_states();
    }

    fn reset_filter_states(&mut self) {
        self.dc_prev_x = [0.0; MAX_CH];
        self.dc_prev_y = [0.0; MAX_CH];
        self.tape_lp_state = [0.0; MAX_CH];
    }

    #[inline]
    pub fn is_active_target(&self) -> bool {
        self.mode != WarmthMode::Off && self.drive_target > 0.0 && self.mix_target > 0.0
    }

    #[inline]
    pub fn is_settled_neutral(&self) -> bool {
        (self.mode == WarmthMode::Off && self.mix_current == 0.0)
            || (self.mix_current == 0.0 && self.mix_target == 0.0)
            || (self.drive_current == 0.0 && self.drive_target == 0.0)
    }

    #[inline]
    pub fn process_frame_f64(&mut self, frame: &mut [f64]) {
        let drive = advance_one_pole(&mut self.drive_current, self.drive_target, self.smooth_alpha);
        let mix = advance_one_pole(&mut self.mix_current, self.mix_target, self.smooth_alpha);
        if self.mode == WarmthMode::Off || drive == 0.0 || mix == 0.0 {
            return;
        }

        let ch_count = frame.len().min(MAX_CH);
        match self.mode {
            WarmthMode::Off => {}
            WarmthMode::Tube => {
                // Class-A asymmetric triode curve:
                // Small positive bias yields rich even-order (2nd) harmonic warmth;
                // DC blocker strips the tiny constant bias term cleanly.
                let pre_gain = 1.0 + 2.4 * drive;
                let bias = 0.16 * drive;
                let norm = (pre_gain.tanh()).max(0.25);
                let bias_zero = bias.tanh();
                for ch in 0..ch_count {
                    let x = frame[ch];
                    let shaped = ((x * pre_gain + bias).tanh() - bias_zero) / norm;
                    // Soft 2nd-harmonic quadratic warmth blend
                    let warm = shaped + 0.08 * drive * (x * x - 0.5 * x * x * x);
                    let dc_out = warm - self.dc_prev_x[ch] + self.dc_r * self.dc_prev_y[ch];
                    self.dc_prev_x[ch] = warm;
                    self.dc_prev_y[ch] = dc_out;
                    frame[ch] = x * (1.0 - mix) + dc_out * mix;
                }
            }
            WarmthMode::Tape => {
                // Magnetic tape: smooth symmetric saturation + subtle head HF silk + tiny 2nd warmth.
                let pre_gain = 1.0 + 2.8 * drive;
                let norm = pre_gain.tanh().max(0.25);
                let hf_silk = 0.28 * drive;
                for ch in 0..ch_count {
                    let x = frame[ch];
                    // Tape saturation curve (cubic soft knee + tanh)
                    let driven = x * pre_gain;
                    let sat = driven.tanh() / norm;
                    self.tape_lp_state[ch] += self.tape_lp_alpha * (sat - self.tape_lp_state[ch]);
                    let taped = sat * (1.0 - hf_silk) + self.tape_lp_state[ch] * hf_silk;
                    frame[ch] = x * (1.0 - mix) + taped * mix;
                }
            }
        }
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
    use std::f64::consts::PI;

    fn dft_mag(buf: &[f64], freq_hz: f64, fs: f64) -> f64 {
        let (mut re, mut im) = (0.0_f64, 0.0_f64);
        for (i, &v) in buf.iter().enumerate() {
            let ph = 2.0 * PI * freq_hz * (i as f64) / fs;
            re += v * ph.cos();
            im -= v * ph.sin();
        }
        2.0 * (re * re + im * im).sqrt() / (buf.len() as f64)
    }

    #[test]
    fn off_mode_is_exact_identity() {
        let mut w = HarmonicWarmth::new(48_000);
        w.set_params(WarmthMode::Off, 0.8, 0.8);
        w.reset();
        let mut fr = [0.42_f64, -0.37_f64];
        w.process_frame_f64(&mut fr);
        assert_eq!(fr, [0.42_f64, -0.37_f64]);
    }

    #[test]
    fn tube_mode_generates_even_second_harmonic_without_dc_offset() {
        let fs = 96_000.0;
        let mut w = HarmonicWarmth::new(96_000);
        w.set_params(WarmthMode::Tube, 0.8, 1.0);
        w.reset();

        let n = 16_000;
        let mut out = Vec::with_capacity(n);
        for i in 0..n {
            let s = 0.5 * (2.0 * PI * 1_000.0 * (i as f64) / fs).sin();
            let mut fr = [s, s];
            w.process_frame_f64(&mut fr);
            out.push(fr[0]);
        }
        let steady = &out[6_000..];
        let h1 = dft_mag(steady, 1_000.0, fs);
        let h2 = dft_mag(steady, 2_000.0, fs);
        let dc = steady.iter().sum::<f64>() / (steady.len() as f64);

        assert!(h1 > 0.3, "fundamental must stay strong: {h1}");
        assert!(h2 > 0.01, "tube mode must add measurable 2nd harmonic: {h2}");
        assert!(dc.abs() < 0.005, "DC blocker must remove asymmetric bias: dc={dc}");
    }

    #[test]
    fn tape_mode_generates_warm_third_harmonic_and_stays_bounded() {
        let fs = 96_000.0;
        let mut w = HarmonicWarmth::new(96_000);
        w.set_params(WarmthMode::Tape, 0.9, 1.0);
        w.reset();

        let n = 8_000;
        let mut out = Vec::with_capacity(n);
        for i in 0..n {
            let s = 0.65 * (2.0 * PI * 1_000.0 * (i as f64) / fs).sin();
            let mut fr = [s, s];
            w.process_frame_f64(&mut fr);
            assert!(fr[0].is_finite() && fr[0].abs() <= 1.2);
            out.push(fr[0]);
        }
        let steady = &out[1_000..];
        let h3 = dft_mag(steady, 3_000.0, fs);
        assert!(h3 > 0.01, "tape saturation must add audible 3rd harmonic: {h3}");
    }
}
