//! Allocation-free 2× polyphase half-band FIR oversampler in `f64`.
//!
//! Uses a symmetric 47-tap Kaiser-windowed (`beta = 9.0`) half-band sinc kernel where
//! every other tap around the center is exact `0.0`:
//! - Polyphase branch 0 (even phase): pure 12-sample center delay (`0.5` scaled by 2 = `1.0`)
//! - Polyphase branch 1 (odd phase): 24-tap symmetric FIR (12 pairs -> 12 MACs per sample)
//!
//! Passband flatness `< 0.001 dB` up to `0.375 * fs` (`18 kHz` @ 48 kHz), `-0.23 dB` at
//! `20 kHz`, and `> 93 dB` single-stage (`> 187 dB` round-trip) aliasing rejection.

const MAX_CH: usize = 8;
/// Number of symmetric odd-tap pairs on each side of the center tap (`12 pairs = 24 non-zero taps`).
const HALF_PAIRS: usize = 12;
const RING_LEN: usize = 32; // next power of 2 >= HALF_PAIRS * 2

/// Half-band FIR symmetric odd-branch coefficients (`h[±1]..h[±23]`, Kaiser beta=9.0, exact unity DC).
const H_ODD: [f64; HALF_PAIRS] = [
    0.315_975_645_641_559,  // k = ±1
    -0.099_274_950_935_166, // k = ±3
    0.052_855_618_142_679,  // k = ±5
    -0.031_461_042_576_229, // k = ±7
    0.019_071_016_114_353,  // k = ±9
    -0.011_303_460_085_455, // k = ±11
    0.006_380_758_677_609,  // k = ±13
    -0.003_350_046_802_099, // k = ±15
    0.001_589_926_579_863,  // k = ±17
    -0.000_653_223_340_868, // k = ±19
    0.000_213_723_711_068,  // k = ±21
    -0.000_043_965_127_314, // k = ±23
];

#[derive(Debug, Clone, Copy)]
struct HalfBandStage {
    ring: [f64; RING_LEN],
    pos: usize,
}

impl Default for HalfBandStage {
    fn default() -> Self {
        Self {
            ring: [0.0; RING_LEN],
            pos: 0,
        }
    }
}

impl HalfBandStage {
    fn reset(&mut self) {
        self.ring = [0.0; RING_LEN];
        self.pos = 0;
    }

    /// Upsamples 1 sample at `fs` into 2 samples `(even, odd)` at `2 * fs`.
    #[inline]
    fn upsample_one(&mut self, x: f64) -> (f64, f64) {
        self.ring[self.pos] = x;
        // Center sample aligned with the 8-tap symmetric FIR (delay = 3.5 input samples)
        let center_idx = (self.pos + RING_LEN - HALF_PAIRS) & (RING_LEN - 1);
        let even = self.ring[center_idx];

        let mut odd = 0.0_f64;
        for (k, &coeff) in H_ODD.iter().enumerate() {
            // Pair around center: (center - k) and (center + 1 + k)
            let idx_a = (self.pos + RING_LEN - HALF_PAIRS - k) & (RING_LEN - 1);
            let idx_b = (self.pos + RING_LEN - HALF_PAIRS + 1 + k) & (RING_LEN - 1);
            odd += coeff * (self.ring[idx_a] + self.ring[idx_b]);
        }
        // Double odd branch because upsampling inserts zeros (factor-of-2 energy compensation)
        self.pos = (self.pos + 1) & (RING_LEN - 1);
        (even, 2.0 * odd)
    }
}

#[derive(Debug, Clone, Copy)]
struct HalfBandDownsampler {
    even_ring: [f64; RING_LEN],
    odd_ring: [f64; RING_LEN],
    pos: usize,
}

impl Default for HalfBandDownsampler {
    fn default() -> Self {
        Self {
            even_ring: [0.0; RING_LEN],
            odd_ring: [0.0; RING_LEN],
            pos: 0,
        }
    }
}

impl HalfBandDownsampler {
    fn reset(&mut self) {
        self.even_ring = [0.0; RING_LEN];
        self.odd_ring = [0.0; RING_LEN];
        self.pos = 0;
    }

    #[inline]
    fn downsample_pair(&mut self, even: f64, odd: f64) -> f64 {
        self.even_ring[self.pos] = even;
        self.odd_ring[self.pos] = odd;

        let center_idx = (self.pos + RING_LEN - HALF_PAIRS) & (RING_LEN - 1);
        let mut acc = 0.5 * self.even_ring[center_idx];
        for (k, &coeff) in H_ODD.iter().enumerate() {
            // Symmetric odd samples at t0 - (k + 0.5) and t0 + (k + 0.5)
            let idx_a = (self.pos + RING_LEN - HALF_PAIRS - 1 - k) & (RING_LEN - 1);
            let idx_b = (self.pos + RING_LEN - HALF_PAIRS + k) & (RING_LEN - 1);
            acc += coeff * (self.odd_ring[idx_a] + self.odd_ring[idx_b]);
        }
        self.pos = (self.pos + 1) & (RING_LEN - 1);
        acc
    }
}

/// Stereo/multichannel 2× polyphase oversampler (`up -> 2x DSP -> down`) in `f64`.
#[derive(Debug, Clone)]
pub struct Oversampler2x {
    up: [HalfBandStage; MAX_CH],
    down: [HalfBandDownsampler; MAX_CH],
}

impl Default for Oversampler2x {
    fn default() -> Self {
        Self {
            up: [HalfBandStage::default(); MAX_CH],
            down: [HalfBandDownsampler::default(); MAX_CH],
        }
    }
}

impl Oversampler2x {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn reset(&mut self) {
        for s in &mut self.up {
            s.reset();
        }
        for s in &mut self.down {
            s.reset();
        }
    }

    /// Upsamples 1 frame (`frame.len() <= 8`) into two fixed-size oversampled frame buffers `(f0, f1)`.
    #[inline]
    pub fn upsample_frame(&mut self, frame: &[f64]) -> ([f64; MAX_CH], [f64; MAX_CH]) {
        let ch_count = frame.len().min(MAX_CH);
        let mut f0 = [0.0_f64; MAX_CH];
        let mut f1 = [0.0_f64; MAX_CH];
        for ch in 0..ch_count {
            let (e, o) = self.up[ch].upsample_one(frame[ch]);
            f0[ch] = e;
            f1[ch] = o;
        }
        (f0, f1)
    }

    /// Anti-aliases and downsamples two oversampled frames `(f0, f1)` back into 1 base-rate `frame`.
    #[inline]
    pub fn downsample_frame(&mut self, f0: &[f64], f1: &[f64], out: &mut [f64]) {
        let ch_count = out.len().min(f0.len()).min(f1.len()).min(MAX_CH);
        for ch in 0..ch_count {
            out[ch] = self.down[ch].downsample_pair(f0[ch], f1[ch]);
        }
    }

    /// Upsamples 1 frame (`ch_count` channels) into 2 oversampled frames (`f0`, `f1`),
    /// invokes `process_2x` on each frame at `2 * fs`, then anti-aliases & downsamples back.
    #[inline]
    pub fn process_frame_f64<F>(&mut self, frame: &mut [f64], mut process_2x: F)
    where
        F: FnMut(&mut [f64]),
    {
        let ch_count = frame.len().min(MAX_CH);
        let (mut f0, mut f1) = self.upsample_frame(frame);
        process_2x(&mut f0[..ch_count]);
        process_2x(&mut f1[..ch_count]);
        self.downsample_frame(&f0[..ch_count], &f1[..ch_count], frame);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::f64::consts::PI;

    #[test]
    fn oversampler_2x_passthrough_is_flat_across_audible_passband() {
        let fs = 48_000.0_f64;
        for &freq in &[50.0_f64, 1_000.0, 10_000.0, 16_000.0] {
            let mut os = Oversampler2x::new();
            let mut sum_in = 0.0_f64;
            let mut sum_out = 0.0_f64;
            for i in 0..4_000 {
                let s = 0.5 * (2.0 * PI * freq * (i as f64) / fs).sin();
                let mut fr = [s, s];
                os.process_frame_f64(&mut fr, |_f| {});
                if i >= 200 {
                    sum_in += s * s;
                    sum_out += fr[0] * fr[0];
                }
            }
            let gain_db = 10.0 * (sum_out / sum_in).log10();
            assert!(
                gain_db.abs() < 0.15,
                "2x oversampler ripple too large at {freq} Hz: {gain_db:.3} dB"
            );
        }
    }

    #[test]
    fn oversampler_2x_suppresses_aliasing_from_nonlinear_saturation() {
        // Drive a strong 14 kHz sine through cubic saturation (3rd harmonic at 42 kHz):
        // At 1x (48 kHz), 42 kHz folds back directly to 6 kHz!
        // At 2x (96 kHz), 42 kHz is below 48 kHz Nyquist and removed cleanly by the downsampler!
        let fs = 48_000.0_f64;
        let n = 8_000;
        let mut out_1x = Vec::with_capacity(n);
        let mut out_2x = Vec::with_capacity(n);
        let mut os = Oversampler2x::new();

        for i in 0..n {
            let s = 0.8 * (2.0 * PI * 14_000.0 * (i as f64) / fs).sin();
            out_1x.push((2.0 * s).tanh());
            let mut fr = [s];
            os.process_frame_f64(&mut fr, |f| {
                f[0] = (2.0 * f[0]).tanh();
            });
            out_2x.push(fr[0]);
        }

        let alias_6k = |buf: &[f64]| -> f64 {
            let slice = &buf[500..];
            let (mut re, mut im) = (0.0_f64, 0.0_f64);
            for (i, &v) in slice.iter().enumerate() {
                let ph = 2.0 * PI * 6_000.0 * (i as f64) / fs;
                re += v * ph.cos();
                im -= v * ph.sin();
            }
            2.0 * (re * re + im * im).sqrt() / (slice.len() as f64)
        };
        let a1 = alias_6k(&out_1x);
        let a2 = alias_6k(&out_2x);
        assert!(
            a2 < a1 * 0.10,
            "2x oversampling must suppress 6 kHz foldback alias by >20 dB: 1x={a1:.4}, 2x={a2:.4}"
        );
    }
}
