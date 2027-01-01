//! Uniformly partitioned FFT overlap-add stereo FIR convolver in `f64`.
//!
//! Zero external crates: uses a precomputed radix-2 Cooley-Tukey iterative FFT
//! (`BLOCK_SIZE = 512`, `FFT_SIZE = 1024`) with zero heap allocations on the
//! real-time audio hot path (`process_frame_f64`).
//!
//! Supports mono (1-ch) and true stereo (2-ch) impulse responses up to
//! [`MAX_IR_FRAMES`] (`131_072` samples ≈ 2.73 s @ 48 kHz), with automatic
//! linear resampling when the loaded IR sample rate differs from the engine rate.

use std::f64::consts::PI;

pub const CONVOLVER_BLOCK_SIZE: usize = 512;
pub const CONVOLVER_FFT_SIZE: usize = CONVOLVER_BLOCK_SIZE * 2; // 1024
pub const MAX_IR_FRAMES: usize = 131_072; // 256 partitions max @ 512 frames/partition
pub const CONVOLVER_MIN_GAIN_DB: f32 = -18.0;
pub const CONVOLVER_MAX_GAIN_DB: f32 = 12.0;

const SMOOTH_TAU_SECONDS: f64 = 0.015;
const SNAP_EPS: f64 = 1.0e-6;

#[derive(Debug, Clone, Copy, Default)]
struct Complex {
    re: f64,
    im: f64,
}

impl Complex {
    #[inline]
    fn new(re: f64, im: f64) -> Self {
        Self { re, im }
    }

    #[inline]
    fn add(self, o: Self) -> Self {
        Self {
            re: self.re + o.re,
            im: self.im + o.im,
        }
    }

    #[inline]
    fn sub(self, o: Self) -> Self {
        Self {
            re: self.re - o.re,
            im: self.im - o.im,
        }
    }

    #[inline]
    fn mul(self, o: Self) -> Self {
        Self {
            re: self.re * o.re - self.im * o.im,
            im: self.re * o.im + self.im * o.re,
        }
    }

    #[inline]
    fn mul_acc(&mut self, a: Self, b: Self) {
        self.re += a.re * b.re - a.im * b.im;
        self.im += a.re * b.im + a.im * b.re;
    }
}

/// Precomputed radix-2 FFT tables for [`CONVOLVER_FFT_SIZE`].
#[derive(Debug, Clone)]
struct Radix2Fft {
    bit_rev: Vec<usize>,
    twiddles_fwd: Vec<Complex>,
    twiddles_inv: Vec<Complex>,
}

impl Radix2Fft {
    fn new() -> Self {
        let n = CONVOLVER_FFT_SIZE;
        let bits = n.trailing_zeros();
        let mut bit_rev = vec![0usize; n];
        for (i, slot) in bit_rev.iter_mut().enumerate() {
            *slot = i.reverse_bits() >> (usize::BITS - bits);
        }
        let mut twiddles_fwd = vec![Complex::default(); n / 2];
        let mut twiddles_inv = vec![Complex::default(); n / 2];
        for k in 0..(n / 2) {
            let angle = 2.0 * PI * (k as f64) / (n as f64);
            let (s, c) = angle.sin_cos();
            twiddles_fwd[k] = Complex::new(c, -s);
            twiddles_inv[k] = Complex::new(c, s);
        }
        Self {
            bit_rev,
            twiddles_fwd,
            twiddles_inv,
        }
    }

    fn transform(&self, buf: &mut [Complex], inverse: bool) {
        let n = CONVOLVER_FFT_SIZE;
        for i in 0..n {
            let j = self.bit_rev[i];
            if i < j {
                buf.swap(i, j);
            }
        }
        let twiddles = if inverse {
            &self.twiddles_inv
        } else {
            &self.twiddles_fwd
        };
        let mut len = 2usize;
        while len <= n {
            let half = len >> 1;
            let step = n / len;
            let mut start = 0usize;
            while start < n {
                for j in 0..half {
                    let w = twiddles[j * step];
                    let u = buf[start + j];
                    let v = buf[start + j + half].mul(w);
                    buf[start + j] = u.add(v);
                    buf[start + j + half] = u.sub(v);
                }
                start += len;
            }
            len <<= 1;
        }
        if inverse {
            let inv_n = 1.0 / (n as f64);
            for c in buf[..n].iter_mut() {
                c.re *= inv_n;
                c.im *= inv_n;
            }
        }
    }
}

/// Partitioned FFT state for a single audio channel (all buffers pre-allocated on heap).
#[derive(Debug, Clone)]
struct ChannelConvolver {
    ir_spectra: Vec<Vec<Complex>>,
    fdl: Vec<Vec<Complex>>,
    fdl_cursor: usize,
    input_block: Vec<f64>,
    output_block: Vec<f64>,
    overlap: Vec<f64>,
    fft_scratch: Vec<Complex>,
    acc_scratch: Vec<Complex>,
}

impl ChannelConvolver {
    fn new() -> Self {
        Self {
            ir_spectra: Vec::new(),
            fdl: Vec::new(),
            fdl_cursor: 0,
            input_block: vec![0.0; CONVOLVER_BLOCK_SIZE],
            output_block: vec![0.0; CONVOLVER_BLOCK_SIZE],
            overlap: vec![0.0; CONVOLVER_BLOCK_SIZE],
            fft_scratch: vec![Complex::default(); CONVOLVER_FFT_SIZE],
            acc_scratch: vec![Complex::default(); CONVOLVER_FFT_SIZE],
        }
    }

    fn load_ir(&mut self, ir: &[f64], fft: &Radix2Fft) {
        self.ir_spectra.clear();
        self.fdl.clear();
        self.fdl_cursor = 0;
        self.reset_buffers();

        if ir.is_empty() {
            return;
        }
        let num_parts = ir.len().div_ceil(CONVOLVER_BLOCK_SIZE);
        self.ir_spectra.reserve_exact(num_parts);
        self.fdl.reserve_exact(num_parts);
        for _ in 0..num_parts {
            self.fdl.push(vec![Complex::default(); CONVOLVER_FFT_SIZE]);
        }

        for p in 0..num_parts {
            let mut spec = vec![Complex::default(); CONVOLVER_FFT_SIZE];
            let start = p * CONVOLVER_BLOCK_SIZE;
            let end = (start + CONVOLVER_BLOCK_SIZE).min(ir.len());
            for (i, &v) in ir[start..end].iter().enumerate() {
                spec[i] = Complex::new(if v.is_finite() { v } else { 0.0 }, 0.0);
            }
            fft.transform(&mut spec, false);
            self.ir_spectra.push(spec);
        }
    }

    fn clear_ir(&mut self) {
        self.ir_spectra.clear();
        self.fdl.clear();
        self.fdl_cursor = 0;
        self.reset_buffers();
    }

    fn reset_buffers(&mut self) {
        self.input_block.fill(0.0);
        self.output_block.fill(0.0);
        self.overlap.fill(0.0);
        for slot in &mut self.fdl {
            slot.fill(Complex::default());
        }
        self.fdl_cursor = 0;
    }

    fn process_block(&mut self, fft: &Radix2Fft) {
        let num_parts = self.ir_spectra.len();
        if num_parts == 0 {
            self.output_block.fill(0.0);
            return;
        }

        // Zero-padded input block -> FFT -> store into frequency-domain delay line.
        for i in 0..CONVOLVER_BLOCK_SIZE {
            self.fft_scratch[i] = Complex::new(self.input_block[i], 0.0);
            self.fft_scratch[CONVOLVER_BLOCK_SIZE + i] = Complex::default();
        }
        fft.transform(&mut self.fft_scratch, false);
        self.fdl[self.fdl_cursor].copy_from_slice(&self.fft_scratch);

        // Complex multiply-accumulate across all IR partitions.
        self.acc_scratch.fill(Complex::default());
        for p in 0..num_parts {
            let fdl_idx = (self.fdl_cursor + num_parts - p) % num_parts;
            let x_spec = &self.fdl[fdl_idx];
            let h_spec = &self.ir_spectra[p];
            for k in 0..CONVOLVER_FFT_SIZE {
                self.acc_scratch[k].mul_acc(x_spec[k], h_spec[k]);
            }
        }

        // IFFT -> overlap-add.
        fft.transform(&mut self.acc_scratch, true);
        for i in 0..CONVOLVER_BLOCK_SIZE {
            self.output_block[i] = self.acc_scratch[i].re + self.overlap[i];
            self.overlap[i] = self.acc_scratch[CONVOLVER_BLOCK_SIZE + i].re;
        }

        self.fdl_cursor = (self.fdl_cursor + 1) % num_parts;
    }
}

/// Stereo partitioned FFT overlap-add FIR convolver with smoothed dry/wet mix & trim gain.
#[derive(Debug, Clone)]
pub struct StereoConvolver {
    sample_rate: u32,
    fft: Radix2Fft,
    left: ChannelConvolver,
    right: ChannelConvolver,
    block_pos: usize,
    ir_loaded: bool,
    ir_frame_count: usize,
    enabled: bool,
    mix_current: f64,
    mix_target: f64,
    gain_current: f64,
    gain_target: f64,
    alpha: f64,
}

impl StereoConvolver {
    pub fn new(sample_rate: u32) -> Self {
        let fs = sample_rate.max(1);
        let alpha = 1.0 - (-1.0 / (fs as f64 * SMOOTH_TAU_SECONDS)).exp();
        Self {
            sample_rate: fs,
            fft: Radix2Fft::new(),
            left: ChannelConvolver::new(),
            right: ChannelConvolver::new(),
            block_pos: 0,
            ir_loaded: false,
            ir_frame_count: 0,
            enabled: false,
            mix_current: 0.0,
            mix_target: 0.0,
            gain_current: 1.0,
            gain_target: 1.0,
            alpha,
        }
    }

    pub fn set_params(&mut self, enabled: bool, mix: f32, gain_db: f32) {
        self.enabled = enabled;
        let effective_mix = if enabled && self.ir_loaded {
            (mix as f64).clamp(0.0, 1.0)
        } else {
            0.0
        };
        self.mix_target = effective_mix;
        let g_db = (gain_db as f64).clamp(CONVOLVER_MIN_GAIN_DB as f64, CONVOLVER_MAX_GAIN_DB as f64);
        self.gain_target = 10.0_f64.powf(g_db / 20.0);
    }

    /// Loads an interleaved mono (`ir_channels == 1`) or stereo (`ir_channels == 2`)
    /// Float32 impulse response, resampling linearly to `self.sample_rate` if needed.
    ///
    /// Returns `Ok(loaded_frames)` or `Err(())` if invalid/empty.
    pub fn load_ir(
        &mut self,
        interleaved: &[f32],
        ir_channels: usize,
        ir_sample_rate: u32,
    ) -> Result<usize, ()> {
        if !(1..=2).contains(&ir_channels) || ir_sample_rate < 8_000 || ir_sample_rate > 384_000 {
            return Err(());
        }
        if interleaved.is_empty() || interleaved.len() % ir_channels != 0 {
            return Err(());
        }
        let src_frames = interleaved.len() / ir_channels;
        if src_frames == 0 {
            return Err(());
        }

        let mut src_l = Vec::with_capacity(src_frames);
        let mut src_r = Vec::with_capacity(src_frames);
        if ir_channels == 1 {
            for &s in interleaved {
                let v = if s.is_finite() { s as f64 } else { 0.0 };
                src_l.push(v);
                src_r.push(v);
            }
        } else {
            for pair in interleaved.chunks_exact(2) {
                src_l.push(if pair[0].is_finite() { pair[0] as f64 } else { 0.0 });
                src_r.push(if pair[1].is_finite() { pair[1] as f64 } else { 0.0 });
            }
        }

        let (ir_l, ir_r) = if ir_sample_rate == self.sample_rate {
            let cap = src_frames.min(MAX_IR_FRAMES);
            (src_l[..cap].to_vec(), src_r[..cap].to_vec())
        } else {
            let ratio = (self.sample_rate as f64) / (ir_sample_rate as f64);
            let out_frames = ((src_frames as f64 * ratio).round() as usize)
                .clamp(1, MAX_IR_FRAMES);
            let res_l = resample_linear_energy(&src_l, out_frames, ratio);
            let res_r = resample_linear_energy(&src_r, out_frames, ratio);
            (res_l, res_r)
        };

        self.left.load_ir(&ir_l, &self.fft);
        self.right.load_ir(&ir_r, &self.fft);
        self.block_pos = 0;
        self.ir_loaded = true;
        self.ir_frame_count = ir_l.len();
        Ok(self.ir_frame_count)
    }

    pub fn clear_ir(&mut self) {
        self.left.clear_ir();
        self.right.clear_ir();
        self.block_pos = 0;
        self.ir_loaded = false;
        self.ir_frame_count = 0;
        self.mix_current = 0.0;
        self.mix_target = 0.0;
    }

    pub fn reset(&mut self) {
        self.left.reset_buffers();
        self.right.reset_buffers();
        self.block_pos = 0;
        self.mix_current = self.mix_target;
        self.gain_current = self.gain_target;
    }

    #[inline]
    pub fn is_ir_loaded(&self) -> bool {
        self.ir_loaded
    }

    #[inline]
    pub fn ir_frame_count(&self) -> usize {
        self.ir_frame_count
    }

    #[inline]
    pub fn is_settled_neutral(&self) -> bool {
        !self.ir_loaded || (self.mix_current == 0.0 && self.mix_target == 0.0)
    }

    /// Processes a single frame in-place (`1` or `2` channels active; `>2` channels pass dry).
    #[inline]
    pub fn process_frame_f64(&mut self, frame: &mut [f64]) {
        if !self.ir_loaded {
            return;
        }
        let mix = advance_one_pole(&mut self.mix_current, self.mix_target, self.alpha);
        let gain = advance_one_pole(&mut self.gain_current, self.gain_target, self.alpha);
        if mix == 0.0 {
            return;
        }
        if frame.is_empty() || frame.len() > 2 {
            return;
        }

        let in_l = frame[0];
        let in_r = if frame.len() == 2 { frame[1] } else { in_l };

        self.left.input_block[self.block_pos] = in_l;
        self.right.input_block[self.block_pos] = in_r;

        let wet_l = self.left.output_block[self.block_pos] * gain;
        let wet_r = self.right.output_block[self.block_pos] * gain;

        self.block_pos += 1;
        if self.block_pos >= CONVOLVER_BLOCK_SIZE {
            self.left.process_block(&self.fft);
            self.right.process_block(&self.fft);
            self.block_pos = 0;
        }

        let dry = 1.0 - mix;
        frame[0] = dry * in_l + mix * wet_l;
        if frame.len() == 2 {
            frame[1] = dry * in_r + mix * wet_r;
        }
    }
}

fn resample_linear_energy(src: &[f64], out_len: usize, ratio: f64) -> Vec<f64> {
    let mut out = Vec::with_capacity(out_len);
    let inv_ratio = 1.0 / ratio;
    // Scale impulse response by 1/ratio so DC / passband convolution gain stays invariant across sample rates.
    let energy_scale = inv_ratio;
    let last_idx = src.len().saturating_sub(1);
    for i in 0..out_len {
        let pos = (i as f64) * inv_ratio;
        let idx = (pos.floor() as usize).min(last_idx);
        let next = (idx + 1).min(last_idx);
        let frac = pos - (idx as f64);
        let sample = src[idx] * (1.0 - frac) + src[next] * frac;
        out.push(sample * energy_scale);
    }
    out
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
    fn dirac_delta_ir_reproduces_signal_at_exact_block_latency() {
        let mut conv = StereoConvolver::new(48_000);
        let loaded = conv.load_ir(&[1.0_f32], 1, 48_000).expect("load delta");
        assert_eq!(loaded, 1);
        conv.set_params(true, 1.0, 0.0);
        conv.reset();

        let total = CONVOLVER_BLOCK_SIZE * 4;
        let mut input = Vec::with_capacity(total);
        let mut output = Vec::with_capacity(total);
        for i in 0..total {
            let s = (2.0 * PI * 440.0 * (i as f64) / 48_000.0).sin() * 0.7;
            input.push(s);
            let mut fr = [s, s];
            conv.process_frame_f64(&mut fr);
            output.push(fr[0]);
        }

        // After 1 block latency, output[i + B] must match input[i] within float precision.
        for i in 0..(total - CONVOLVER_BLOCK_SIZE) {
            let err = (output[i + CONVOLVER_BLOCK_SIZE] - input[i]).abs();
            assert!(
                err < 1e-9,
                "delta mismatch at sample {i}: in={}, out={}, err={err}",
                input[i],
                output[i + CONVOLVER_BLOCK_SIZE]
            );
        }
    }

    #[test]
    fn multi_partition_delayed_stereo_ir_keeps_channels_independent() {
        let mut conv = StereoConvolver::new(48_000);
        // Stereo IR spanning 3 partitions: Left impulse at 600, Right impulse at 1100.
        let ir_len = 1_200;
        let mut ir = vec![0.0_f32; ir_len * 2];
        ir[600 * 2] = 0.8; // Left channel
        ir[1100 * 2 + 1] = -0.5; // Right channel
        conv.load_ir(&ir, 2, 48_000).expect("load stereo IR");
        conv.set_params(true, 1.0, 0.0);
        conv.reset();

        let total = 2_200;
        let mut out_l = vec![0.0_f64; total];
        let mut out_r = vec![0.0_f64; total];
        for i in 0..total {
            let imp = if i == 0 { 1.0 } else { 0.0 };
            let mut fr = [imp, imp];
            conv.process_frame_f64(&mut fr);
            out_l[i] = fr[0];
            out_r[i] = fr[1];
        }

        assert!(
            (out_l[CONVOLVER_BLOCK_SIZE + 600] - 0.8).abs() < 1e-6,
            "left delayed impulse mismatch: {}",
            out_l[CONVOLVER_BLOCK_SIZE + 600]
        );
        assert!(
            (out_r[CONVOLVER_BLOCK_SIZE + 1100] - (-0.5)).abs() < 1e-6,
            "right delayed impulse mismatch: {}",
            out_r[CONVOLVER_BLOCK_SIZE + 1100]
        );
        // Ensure zero cross-bleed on opposite channel at those indices.
        assert!(out_r[CONVOLVER_BLOCK_SIZE + 600].abs() < 1e-9);
        assert!(out_l[CONVOLVER_BLOCK_SIZE + 1100].abs() < 1e-9);
    }

    #[test]
    fn ir_resampling_preserves_dc_gain_and_clear_restores_neutral() {
        let mut conv = StereoConvolver::new(96_000);
        // 4-tap boxcar at 48 kHz with sum = 1.0
        conv.load_ir(&[0.25_f32; 4], 1, 48_000).expect("resample IR");
        assert_eq!(conv.ir_frame_count(), 8);
        conv.set_params(true, 1.0, 0.0);
        conv.reset();

        let mut last = 0.0;
        for _ in 0..(CONVOLVER_BLOCK_SIZE * 3) {
            let mut fr = [0.5_f64, 0.5_f64];
            conv.process_frame_f64(&mut fr);
            last = fr[0];
        }
        assert!(
            (last - 0.5).abs() < 0.02,
            "resampled IR DC gain should remain ~0.5, got {last}"
        );

        conv.clear_ir();
        assert!(!conv.is_ir_loaded());
        assert!(conv.is_settled_neutral());
    }
}
