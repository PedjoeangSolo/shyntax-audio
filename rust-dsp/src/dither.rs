//! Psychoacoustic F-Weighted Noise-Shaped Dither & TPDF Dither.
//!
//! Uses a Lipshitz-Vanderkooy / Wannamaker 3rd-order psychoacoustic error-feedback
//! filter (`H(z) = 1 - 1.623 z^-1 + 0.982 z^-2 - 0.109 z^-3`) that pushes
//! quantization noise out of the sensitive 1–5 kHz ear band into 16–22 kHz.

const MAX_CH: usize = 8;

/// Output dither & noise-shaping topology.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u32)]
pub enum DitherMode {
    Off = 0,
    Tpdf16 = 1,
    Tpdf24 = 2,
    FWeighted16 = 3,
    FWeighted24 = 4,
}

impl DitherMode {
    #[inline]
    pub const fn from_u32(code: u32) -> Option<Self> {
        match code {
            0 => Some(Self::Off),
            1 => Some(Self::Tpdf16),
            2 => Some(Self::Tpdf24),
            3 => Some(Self::FWeighted16),
            4 => Some(Self::FWeighted24),
            _ => None,
        }
    }

    #[inline]
    pub const fn is_active(self) -> bool {
        !matches!(self, Self::Off)
    }
}

/// 3rd-order F-weighted psychoacoustic noise-shaping error-feedback coefficients
/// tuned for 44.1/48 kHz (stable, passive high-frequency boost, zero oscillation).
const F_WEIGHT_COEFFS: [f64; 3] = [1.623, -0.982, 0.109];

/// Zero-allocation output dither & psychoacoustic noise-shaping processor.
#[derive(Debug, Clone)]
pub struct DitherProcessor {
    mode: DitherMode,
    rng_state: u64,
    err_hist: [[f64; 3]; MAX_CH],
}

impl Default for DitherProcessor {
    fn default() -> Self {
        Self::new()
    }
}

impl DitherProcessor {
    pub const fn new() -> Self {
        Self {
            mode: DitherMode::Off,
            rng_state: 0x9E37_79B9_7F4A_7C15,
            err_hist: [[0.0; 3]; MAX_CH],
        }
    }

    #[inline]
    pub fn set_mode(&mut self, mode: DitherMode) {
        if self.mode != mode {
            self.mode = mode;
            self.reset();
        }
    }

    #[inline]
    pub fn mode(&self) -> DitherMode {
        self.mode
    }

    #[inline]
    pub fn is_active(&self) -> bool {
        self.mode.is_active()
    }

    #[inline]
    pub fn reset(&mut self) {
        self.err_hist = [[0.0; 3]; MAX_CH];
    }

    /// Fast xorshift64* uniform PRNG in `[0.0, 1.0)`.
    #[inline]
    fn next_uniform(&mut self) -> f64 {
        let mut x = self.rng_state;
        x ^= x >> 12;
        x ^= x << 25;
        x ^= x >> 27;
        self.rng_state = x;
        let v = x.wrapping_mul(0x2545_F491_4F6C_DD1D) >> 11;
        (v as f64) * (1.0 / ((1u64 << 53) as f64))
    }

    /// Applies selected TPDF or F-weighted noise-shaped dither in-place to an `f32` frame.
    #[inline]
    pub fn process_frame(&mut self, frame: &mut [f32]) {
        let (scale, shaped) = match self.mode {
            DitherMode::Off => return,
            DitherMode::Tpdf16 => (32_768.0_f64, false),
            DitherMode::Tpdf24 => (8_388_608.0_f64, false),
            DitherMode::FWeighted16 => (32_768.0_f64, true),
            DitherMode::FWeighted24 => (8_388_608.0_f64, true),
        };
        let inv_scale = 1.0 / scale;

        if !shaped {
            for sample in frame.iter_mut() {
                let tpdf = (self.next_uniform() - self.next_uniform()) * inv_scale;
                *sample = ((*sample as f64) + tpdf).clamp(-1.0, 1.0) as f32;
            }
            return;
        }

        let ch_count = frame.len().min(MAX_CH);
        for ch in 0..ch_count {
            let x = (frame[ch] as f64).clamp(-1.0, 1.0);
            let tpdf = (self.next_uniform() - self.next_uniform()) * inv_scale;
            let h = &mut self.err_hist[ch];
            let feedback =
                F_WEIGHT_COEFFS[0] * h[0] + F_WEIGHT_COEFFS[1] * h[1] + F_WEIGHT_COEFFS[2] * h[2];
            let target = x - feedback;
            let q = ((target + tpdf) * scale).round().clamp(-scale, scale - 1.0) * inv_scale;
            let err = q - target;
            h[2] = h[1];
            h[1] = h[0];
            h[0] = if err.is_finite() { err.clamp(-4.0 * inv_scale, 4.0 * inv_scale) } else { 0.0 };
            frame[ch] = q as f32;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::f64::consts::PI;

    #[test]
    fn f_weighted_16bit_reduces_midband_noise_floor_vs_flat_tpdf() {
        let fs = 48_000.0;
        let n = 8_192;
        let mut flat = DitherProcessor::new();
        flat.set_mode(DitherMode::Tpdf16);
        let mut shaped = DitherProcessor::new();
        shaped.set_mode(DitherMode::FWeighted16);

        let mut err_flat = Vec::with_capacity(n);
        let mut err_shaped = Vec::with_capacity(n);

        for i in 0..n {
            let x = (0.25 * (2.0 * PI * 997.0 * (i as f64) / fs).sin()) as f32;
            let mut f1 = [x];
            let mut f2 = [x];
            // Quantize flat TPDF to 16-bit grid to compare actual 16-bit quantization error fairly.
            flat.process_frame(&mut f1);
            let q1 = ((f1[0] as f64) * 32_768.0).round() / 32_768.0;
            shaped.process_frame(&mut f2);
            let q2 = f2[0] as f64;
            err_flat.push(q1 - x as f64);
            err_shaped.push(q2 - x as f64);
        }

        // Measure average error power across ear-sensitive 1.5–4.5 kHz band.
        let band_energy = |err: &[f64]| -> f64 {
            let mut total = 0.0;
            for f in (1_500..=4_500).step_by(250) {
                let (mut re, mut im) = (0.0, 0.0);
                for (i, &e) in err.iter().enumerate() {
                    let ph = 2.0 * PI * (f as f64) * (i as f64) / fs;
                    re += e * ph.cos();
                    im -= e * ph.sin();
                }
                total += re * re + im * im;
            }
            total
        };

        let e_flat = band_energy(&err_flat);
        let e_shaped = band_energy(&err_shaped);
        assert!(
            e_shaped < e_flat * 0.35,
            "F-weighted 16-bit noise shaping must lower 1.5-4.5 kHz noise floor: flat={e_flat:.6}, shaped={e_shaped:.6}"
        );
    }
}
