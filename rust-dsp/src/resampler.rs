//! Stateful polyphase Kaiser-windowed-sinc audio resampler for Shyntax Audio 2.0.
//!
//! # Filter Architecture
//! - **Exact rational phase tracking:** The ratio `output_rate / input_rate` is
//!   reduced by `gcd(input_rate, output_rate)` into exact integers `P / Q`.
//!   Output frame `m` samples the continuous input timeline at `t(m) = (m * Q) / P`
//!   using integer arithmetic (`phase_num: u64` modulo `P`), eliminating long-term
//!   floating-point phase drift across arbitrarily long streams.
//! - **Polyphase filter bank:**
//!   - When `P <= EXACT_PHASE_LIMIT` (1536 — covering every UI sample rate pair
//!     `44.1 / 48 / 88.2 / 96 / 176.4 / 192 kHz` and standard multiples up to
//!     `384 kHz`), all `P` exact polyphase branches are precomputed at creation.
//!   - For exotic ratios with `P > 1536`, a 1024-phase oversampled polyphase bank
//!     with linear interpolation between adjacent phases is used while phase
//!     tracking remains exact rational `u64`.
//! - **Windowed-sinc anti-aliasing & anti-imaging:**
//!   - Low-pass cutoff in input-sample cycles:
//!     `f_c = 0.5 * alpha * min(1.0, output_rate / input_rate)`
//!   - Tap count scales proportionally with `max(1.0, input_rate / output_rate)` so
//!     downsampling keeps the same sharp transition band relative to output Nyquist
//!     (capped at `MAX_HALF_TAPS = 320` -> `640` taps total for extreme ratios).
//!   - Kaiser window `I0(beta * sqrt(1 - (d / L)^2)) / I0(beta)` with per-phase
//!     DC unity normalization (`sum(h_k) == 1.0`).
//!
//! # Quality Presets
//! | Quality | UI Label | Base Taps (up/1:1) | Kaiser `beta` | Cutoff `alpha` | Latency (in-frames, up) |
//! |---|---|---:|---:|---:|---:|
//! | `Fast` (0) | Cepat | 24 (`L=12`) | 5.65 | 0.860 | 12 |
//! | `Balanced` (1) | Seimbang | 64 (`L=32`) | 8.96 | 0.920 | 32 |
//! | `High` (2) | Tinggi | 128 (`L=64`) | 11.50 | 0.955 | 64 |
//!
//! # Real-Time Contracts
//! - **Zero per-buffer allocations:** History buffer and polyphase table are
//!   allocated once in [`Resampler::create`]; `process`, `drain`, and `reset`
//!   never allocate.
//! - **Bit-exact same-rate bypass:** When `input_rate == output_rate`,
//!   `process` / `process_bytes_ne` copy raw sample bits verbatim (preserving
//!   custom `NaN` payloads and `-0.0`) with zero latency.
//! - **Non-finite input resilience:** During active resampling, incoming `NaN`
//!   (`-> 0.0`) and `±Infinity` (`-> ±1.0`) are sanitized before entering the FIR
//!   history buffer so filter state can never be permanently poisoned.
//! - **Exact EOS tail flushing:** Calling [`Resampler::drain`] pads `L` lookahead
//!   zeros so every real input frame `0..N` is emitted (exact total output count
//!   `ceil(N * P / Q)`).

use std::f64::consts::PI;

use crate::engine::{
    MAX_CHANNELS, MAX_SAMPLE_RATE, MIN_CHANNELS, MIN_SAMPLE_RATE, STATUS_BUFFER_TOO_SMALL,
    STATUS_INVALID_CONFIG, STATUS_INVALID_SAMPLE_COUNT, STATUS_OK, STATUS_UNALIGNED_FRAME_COUNT,
};

const MAX_CHANNELS_USIZE: usize = MAX_CHANNELS as usize;

/// Maximum rational upsampling factor `P` that uses an exact per-phase polyphase table.
/// Covers all standard/UI audio rates (e.g. 44.1k <-> 48/88.2/96/176.4/192/384k: max P = 1280).
pub const EXACT_PHASE_LIMIT: usize = 1536;

/// Number of oversampled phases used with linear phase interpolation when `P > EXACT_PHASE_LIMIT`.
pub const INTERP_PHASES: usize = 1024;

/// Maximum filter half-length in input frames (total taps <= 640).
/// Unclipped for all UI ratios up to `192000 -> 44100` High (`half_taps = 279`, `558` taps).
pub const MAX_HALF_TAPS: usize = 320;

/// Fixed internal streaming block size (frames) so `process` handles arbitrarily
/// large caller buffers with zero heap allocations.
const BLOCK_FRAMES: usize = 512;

/// Resampler quality tier matching the three UI options ("Cepat", "Seimbang", "Tinggi").
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u32)]
pub enum ResamplerQuality {
    Fast = 0,
    Balanced = 1,
    High = 2,
}

impl ResamplerQuality {
    #[inline]
    pub const fn from_u32(code: u32) -> Option<Self> {
        match code {
            0 => Some(Self::Fast),
            1 => Some(Self::Balanced),
            2 => Some(Self::High),
            _ => None,
        }
    }

    #[inline]
    pub const fn from_i32(code: i32) -> Option<Self> {
        if code < 0 {
            None
        } else {
            Self::from_u32(code as u32)
        }
    }

    /// Filter half-length (per side) at unity or upsampling (`base_taps = 2 * base_half_taps`).
    #[inline]
    pub const fn base_half_taps(self) -> usize {
        match self {
            Self::Fast => 12,     // 24 taps
            Self::Balanced => 32, // 64 taps
            Self::High => 64,     // 128 taps
        }
    }

    /// Kaiser window shape parameter `beta`.
    #[inline]
    pub const fn kaiser_beta(self) -> f64 {
        match self {
            Self::Fast => 5.65,     // ~58 dB stopband
            Self::Balanced => 8.96, // ~88 dB stopband
            Self::High => 11.50,    // ~110 dB stopband
        }
    }

    /// Normalized low-pass cutoff as a fraction of the lower Nyquist frequency.
    #[inline]
    pub const fn cutoff_ratio(self) -> f64 {
        match self {
            Self::Fast => 0.860,
            Self::Balanced => 0.920,
            Self::High => 0.955,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum PhaseTableMode {
    /// Exact polyphase table with `P` phases (zero phase quantization error).
    Exact,
    /// Oversampled `INTERP_PHASES + 1` table with linear interpolation between phases.
    Interpolated,
}

/// Stateful polyphase Kaiser-windowed-sinc resampler operating on interleaved `f32` PCM.
#[derive(Debug, Clone)]
pub struct Resampler {
    input_rate: u32,
    output_rate: u32,
    channels: usize,
    quality: ResamplerQuality,
    is_passthrough: bool,
    /// Reduced rational upsampling numerator (`output_rate / gcd`).
    p: u64,
    /// Reduced rational downsampling denominator (`input_rate / gcd`).
    q: u64,
    /// Filter half-length `L` in input frames (`taps = 2 * L`); `0` in passthrough.
    half_taps: usize,
    /// Total FIR taps per output frame (`2 * half_taps`); `0` in passthrough.
    taps: usize,
    /// Number of stored coefficient rows in `coeffs`.
    phase_count: usize,
    table_mode: PhaseTableMode,
    /// Flat row-major polyphase coefficients: `phase_idx * taps + tap_k`.
    coeffs: Vec<f32>,
    /// Pre-allocated interleaved input sliding window (`(taps + BLOCK_FRAMES) * channels`).
    history: Vec<f32>,
    /// Number of valid frames currently stored in `history`.
    buf_len: usize,
    /// Exact rational fractional phase numerator in `0..p`.
    phase_num: u64,
    /// Total real input frames received since creation or last `reset()`.
    total_input_frames: u64,
    /// Integer input frame index corresponding to the next output sample's center.
    center_frame: u64,
    /// Whether `drain()` has flushed the EOS lookahead tail.
    drained: bool,
}

impl Resampler {
    /// Creates a new stateful resampler after validating rates, channels, and quality.
    pub fn create(
        input_rate: i32,
        output_rate: i32,
        channels: i32,
        quality: ResamplerQuality,
    ) -> Result<Self, i32> {
        if !(MIN_SAMPLE_RATE..=MAX_SAMPLE_RATE).contains(&input_rate)
            || !(MIN_SAMPLE_RATE..=MAX_SAMPLE_RATE).contains(&output_rate)
            || !(MIN_CHANNELS..=MAX_CHANNELS).contains(&channels)
        {
            return Err(STATUS_INVALID_CONFIG);
        }

        let in_r = input_rate as u32;
        let out_r = output_rate as u32;
        let ch = channels as usize;
        let g = gcd_u32(in_r, out_r);
        let p = (out_r / g) as u64;
        let q = (in_r / g) as u64;

        if in_r == out_r {
            return Ok(Self {
                input_rate: in_r,
                output_rate: out_r,
                channels: ch,
                quality,
                is_passthrough: true,
                p: 1,
                q: 1,
                half_taps: 0,
                taps: 0,
                phase_count: 0,
                table_mode: PhaseTableMode::Exact,
                coeffs: Vec::new(),
                history: Vec::new(),
                buf_len: 0,
                phase_num: 0,
                total_input_frames: 0,
                center_frame: 0,
                drained: false,
            });
        }

        let down_ratio = if out_r < in_r {
            (in_r as f64) / (out_r as f64)
        } else {
            1.0
        };
        let scaled_half = ((quality.base_half_taps() as f64) * down_ratio).ceil() as usize;
        let half_taps = scaled_half.clamp(quality.base_half_taps(), MAX_HALF_TAPS);
        let taps = half_taps * 2;

        // Low-pass cutoff in cycles per input sample (0.5 = input Nyquist).
        let cutoff = 0.5 * quality.cutoff_ratio() / down_ratio;
        let beta = quality.kaiser_beta();

        let (table_mode, phase_count, coeffs) = if (p as usize) <= EXACT_PHASE_LIMIT {
            let count = p as usize;
            let table = build_polyphase_table(count, taps, half_taps, cutoff, beta, false);
            (PhaseTableMode::Exact, count, table)
        } else {
            let count = INTERP_PHASES + 1;
            let table = build_polyphase_table(INTERP_PHASES, taps, half_taps, cutoff, beta, true);
            (PhaseTableMode::Interpolated, count, table)
        };

        // Capacity holds at least `taps + BLOCK_FRAMES` frames (always >= `taps + half_taps`
        // since `BLOCK_FRAMES = 512 >= MAX_HALF_TAPS = 320`), so neither `process` nor `drain`
        // ever allocates on the audio thread.
        let history_frames = taps + BLOCK_FRAMES;
        let history = vec![0.0_f32; history_frames * ch];

        Ok(Self {
            input_rate: in_r,
            output_rate: out_r,
            channels: ch,
            quality,
            is_passthrough: false,
            p,
            q,
            half_taps,
            taps,
            phase_count,
            table_mode,
            coeffs,
            history,
            buf_len: half_taps - 1,
            phase_num: 0,
            total_input_frames: 0,
            center_frame: 0,
            drained: false,
        })
    }

    #[inline]
    pub fn input_rate(&self) -> u32 {
        self.input_rate
    }

    #[inline]
    pub fn output_rate(&self) -> u32 {
        self.output_rate
    }

    #[inline]
    pub fn channels(&self) -> usize {
        self.channels
    }

    #[inline]
    pub fn quality(&self) -> ResamplerQuality {
        self.quality
    }

    #[inline]
    pub fn is_passthrough(&self) -> bool {
        self.is_passthrough
    }

    #[inline]
    pub fn rational_ratio(&self) -> (u64, u64) {
        (self.p, self.q)
    }

    /// Total FIR taps per output frame (`0` in same-rate passthrough).
    #[inline]
    pub fn tap_count(&self) -> usize {
        self.taps
    }

    /// Number of polyphase branches stored in the filter table (`0` in passthrough).
    #[inline]
    pub fn phase_count(&self) -> usize {
        self.phase_count
    }

    /// Algorithmic lookahead latency in input frames (`L = half_taps`, `0` in passthrough).
    #[inline]
    pub fn latency_input_frames(&self) -> usize {
        self.half_taps
    }

    /// Resets filter history, phase accumulator, and EOS state cleanly without heap allocation.
    pub fn reset(&mut self) -> i32 {
        if !self.is_passthrough {
            let init_frames = self.half_taps - 1;
            let clear_samples = init_frames * self.channels;
            self.history[..clear_samples].fill(0.0);
            self.buf_len = init_frames;
        } else {
            self.buf_len = 0;
        }
        self.phase_num = 0;
        self.total_input_frames = 0;
        self.center_frame = 0;
        self.drained = false;
        STATUS_OK
    }

    /// Exact number of output frames that [`Self::process`] will produce for `input_frames`
    /// given the current internal state.
    pub fn expected_output_frames(&self, input_frames: usize) -> usize {
        if input_frames == 0 {
            return 0;
        }
        if self.is_passthrough {
            return input_frames;
        }
        // If already drained, `process` resets cleanly before accepting a new stream.
        let (buf_len, phase_num) = if self.drained {
            (self.half_taps - 1, 0u64)
        } else {
            (self.buf_len, self.phase_num)
        };
        let Some(max_read) = (buf_len + input_frames).checked_sub(self.taps) else {
            return 0;
        };
        let limit = (max_read as u128 + 1) * (self.p as u128);
        let num = limit - 1 - (phase_num as u128);
        (num / (self.q as u128) + 1) as usize
    }

    /// Exact number of remaining output frames that [`Self::drain`] will emit to flush
    /// the filter lookahead tail at end-of-stream.
    pub fn drain_output_frames(&self) -> usize {
        if self.is_passthrough || self.drained || self.center_frame >= self.total_input_frames {
            return 0;
        }
        let rem_in = (self.total_input_frames - self.center_frame) as u128;
        let limit = rem_in * (self.p as u128);
        let num = limit - 1 - (self.phase_num as u128);
        (num / (self.q as u128) + 1) as usize
    }

    /// Resamples interleaved `f32` frames from `input` into `output`.
    ///
    /// Returns the exact number of output frames written (`Ok(out_frames)`), or
    /// a negative status code without mutating state if validation fails.
    pub fn process(&mut self, input: &[f32], output: &mut [f32]) -> Result<usize, i32> {
        let ch = self.channels;
        if input.len() % ch != 0 || output.len() % ch != 0 {
            return Err(STATUS_UNALIGNED_FRAME_COUNT);
        }
        let input_frames = input.len() / ch;
        let max_output_frames = output.len() / ch;
        if input_frames == 0 {
            return Ok(0);
        }

        if self.is_passthrough {
            if max_output_frames < input_frames {
                return Err(STATUS_BUFFER_TOO_SMALL);
            }
            output[..input.len()].copy_from_slice(input);
            return Ok(input_frames);
        }

        let needed = self.expected_output_frames(input_frames);
        if max_output_frames < needed {
            return Err(STATUS_BUFFER_TOO_SMALL);
        }

        if self.drained {
            self.reset();
        }

        let mut in_offset_frames = 0usize;
        let mut out_offset_frames = 0usize;
        while in_offset_frames < input_frames {
            let chunk_frames = (input_frames - in_offset_frames).min(BLOCK_FRAMES);
            let src_start = in_offset_frames * ch;
            let src_end = (in_offset_frames + chunk_frames) * ch;
            let dst_start = self.buf_len * ch;

            // Sanitize incoming samples before entering FIR history so NaN/Inf
            // can never poison the filter delay line permanently.
            for (dst, &src) in self.history[dst_start..dst_start + chunk_frames * ch]
                .iter_mut()
                .zip(&input[src_start..src_end])
            {
                *dst = sanitize_sample(src);
            }
            self.buf_len += chunk_frames;
            self.total_input_frames += chunk_frames as u64;

            let written = self.emit_available(&mut output[out_offset_frames * ch..], None);
            out_offset_frames += written;
            in_offset_frames += chunk_frames;
        }

        debug_assert_eq!(out_offset_frames, needed);
        Ok(out_offset_frames)
    }

    /// Flushes the lookahead tail at end-of-stream by feeding `half_taps` trailing
    /// zeros so every queued real input frame `0..total_input_frames` is emitted.
    ///
    /// Returns `Ok(out_frames)` written into `output`, or a negative status code.
    pub fn drain(&mut self, output: &mut [f32]) -> Result<usize, i32> {
        let ch = self.channels;
        if output.len() % ch != 0 {
            return Err(STATUS_UNALIGNED_FRAME_COUNT);
        }
        let needed = self.drain_output_frames();
        if needed == 0 {
            self.drained = true;
            return Ok(0);
        }
        let max_output_frames = output.len() / ch;
        if max_output_frames < needed {
            return Err(STATUS_BUFFER_TOO_SMALL);
        }

        let pad_frames = self.half_taps;
        let dst_start = self.buf_len * ch;
        self.history[dst_start..dst_start + pad_frames * ch].fill(0.0);
        self.buf_len += pad_frames;

        let written = self.emit_available(output, Some(self.total_input_frames));
        self.drained = true;
        debug_assert_eq!(written, needed);
        Ok(written)
    }

    /// Raw-byte native-endian entry point for JNI (`GetDirectBufferAddress` without alignment assumptions).
    pub fn process_bytes_ne(
        &mut self,
        input_bytes: &[u8],
        input_frames: usize,
        output_bytes: &mut [u8],
        max_output_frames: usize,
    ) -> Result<usize, i32> {
        if input_frames == 0 {
            return Ok(0);
        }
        let ch = self.channels;
        let frame_bytes = ch.checked_mul(4).ok_or(STATUS_INVALID_SAMPLE_COUNT)?;
        let in_byte_len = input_frames
            .checked_mul(frame_bytes)
            .ok_or(STATUS_INVALID_SAMPLE_COUNT)?;
        let out_byte_cap = max_output_frames
            .checked_mul(frame_bytes)
            .ok_or(STATUS_INVALID_SAMPLE_COUNT)?;
        if input_bytes.len() < in_byte_len || output_bytes.len() < out_byte_cap {
            return Err(STATUS_BUFFER_TOO_SMALL);
        }

        // Bit-exact same-rate passthrough: copy raw bytes verbatim (preserving NaN payloads & -0.0).
        if self.is_passthrough {
            if max_output_frames < input_frames {
                return Err(STATUS_BUFFER_TOO_SMALL);
            }
            output_bytes[..in_byte_len].copy_from_slice(&input_bytes[..in_byte_len]);
            return Ok(input_frames);
        }

        let needed = self.expected_output_frames(input_frames);
        if max_output_frames < needed {
            return Err(STATUS_BUFFER_TOO_SMALL);
        }

        if self.drained {
            self.reset();
        }

        let mut in_offset_frames = 0usize;
        let mut out_offset_frames = 0usize;
        while in_offset_frames < input_frames {
            let chunk_frames = (input_frames - in_offset_frames).min(BLOCK_FRAMES);
            let sample_count = chunk_frames * ch;
            let src_byte_base = in_offset_frames * frame_bytes;
            let dst_sample_base = self.buf_len * ch;

            for i in 0..sample_count {
                let off = src_byte_base + i * 4;
                let sample = f32::from_ne_bytes([
                    input_bytes[off],
                    input_bytes[off + 1],
                    input_bytes[off + 2],
                    input_bytes[off + 3],
                ]);
                self.history[dst_sample_base + i] = sanitize_sample(sample);
            }
            self.buf_len += chunk_frames;
            self.total_input_frames += chunk_frames as u64;

            let written = self.emit_available_bytes_ne(
                &mut output_bytes[out_offset_frames * frame_bytes..],
                None,
            );
            out_offset_frames += written;
            in_offset_frames += chunk_frames;
        }

        debug_assert_eq!(out_offset_frames, needed);
        Ok(out_offset_frames)
    }

    /// Raw-byte native-endian EOS drain entry point for JNI.
    pub fn drain_bytes_ne(
        &mut self,
        output_bytes: &mut [u8],
        max_output_frames: usize,
    ) -> Result<usize, i32> {
        let ch = self.channels;
        let frame_bytes = ch.checked_mul(4).ok_or(STATUS_INVALID_SAMPLE_COUNT)?;
        let out_byte_cap = max_output_frames
            .checked_mul(frame_bytes)
            .ok_or(STATUS_INVALID_SAMPLE_COUNT)?;
        if output_bytes.len() < out_byte_cap {
            return Err(STATUS_BUFFER_TOO_SMALL);
        }

        let needed = self.drain_output_frames();
        if needed == 0 {
            self.drained = true;
            return Ok(0);
        }
        if max_output_frames < needed {
            return Err(STATUS_BUFFER_TOO_SMALL);
        }

        let pad_frames = self.half_taps;
        let dst_start = self.buf_len * ch;
        self.history[dst_start..dst_start + pad_frames * ch].fill(0.0);
        self.buf_len += pad_frames;

        let written = self.emit_available_bytes_ne(output_bytes, Some(self.total_input_frames));
        self.drained = true;
        debug_assert_eq!(written, needed);
        Ok(written)
    }

    #[inline]
    fn compute_frame(&self, read_idx: usize, out_frame: &mut [f32; MAX_CHANNELS_USIZE]) {
        let ch = self.channels;
        let taps = self.taps;
        let base_sample = read_idx * ch;
        let hist = &self.history[base_sample..base_sample + taps * ch];

        match self.table_mode {
            PhaseTableMode::Exact => {
                let phase = self.phase_num as usize;
                let coeffs = &self.coeffs[phase * taps..(phase + 1) * taps];
                if ch == 2 {
                    let mut acc0 = 0.0_f64;
                    let mut acc1 = 0.0_f64;
                    for (k, &c) in coeffs.iter().enumerate() {
                        let cf = c as f64;
                        let s = k * 2;
                        acc0 += cf * (hist[s] as f64);
                        acc1 += cf * (hist[s + 1] as f64);
                    }
                    out_frame[0] = acc0 as f32;
                    out_frame[1] = acc1 as f32;
                } else if ch == 1 {
                    let mut acc = 0.0_f64;
                    for (k, &c) in coeffs.iter().enumerate() {
                        acc += (c as f64) * (hist[k] as f64);
                    }
                    out_frame[0] = acc as f32;
                } else {
                    let mut acc = [0.0_f64; MAX_CHANNELS_USIZE];
                    for (k, &c) in coeffs.iter().enumerate() {
                        let cf = c as f64;
                        let s = k * ch;
                        for c_idx in 0..ch {
                            acc[c_idx] += cf * (hist[s + c_idx] as f64);
                        }
                    }
                    for c_idx in 0..ch {
                        out_frame[c_idx] = acc[c_idx] as f32;
                    }
                }
            }
            PhaseTableMode::Interpolated => {
                let mu = (self.phase_num as f64) / (self.p as f64);
                let scaled = mu * (INTERP_PHASES as f64);
                let idx = (scaled.floor() as usize).min(INTERP_PHASES - 1);
                let frac = scaled - (idx as f64);
                let inv_frac = 1.0 - frac;
                let c0 = &self.coeffs[idx * taps..(idx + 1) * taps];
                let c1 = &self.coeffs[(idx + 1) * taps..(idx + 2) * taps];

                if ch == 2 {
                    let mut acc0 = 0.0_f64;
                    let mut acc1 = 0.0_f64;
                    for k in 0..taps {
                        let cf = inv_frac * (c0[k] as f64) + frac * (c1[k] as f64);
                        let s = k * 2;
                        acc0 += cf * (hist[s] as f64);
                        acc1 += cf * (hist[s + 1] as f64);
                    }
                    out_frame[0] = acc0 as f32;
                    out_frame[1] = acc1 as f32;
                } else {
                    let mut acc = [0.0_f64; MAX_CHANNELS_USIZE];
                    for k in 0..taps {
                        let cf = inv_frac * (c0[k] as f64) + frac * (c1[k] as f64);
                        let s = k * ch;
                        for c_idx in 0..ch {
                            acc[c_idx] += cf * (hist[s + c_idx] as f64);
                        }
                    }
                    for c_idx in 0..ch {
                        out_frame[c_idx] = acc[c_idx] as f32;
                    }
                }
            }
        }
    }

    fn emit_available(&mut self, output: &mut [f32], max_center_exclusive: Option<u64>) -> usize {
        let ch = self.channels;
        let taps = self.taps;
        let p = self.p;
        let q = self.q;
        let mut read_idx = 0usize;
        let mut written = 0usize;
        let mut frame = [0.0_f32; MAX_CHANNELS_USIZE];

        while read_idx + taps <= self.buf_len {
            if let Some(limit_center) = max_center_exclusive {
                if self.center_frame >= limit_center {
                    break;
                }
            }
            self.compute_frame(read_idx, &mut frame);
            let out_base = written * ch;
            output[out_base..out_base + ch].copy_from_slice(&frame[..ch]);
            written += 1;

            let next_num = self.phase_num + q;
            let step = (next_num / p) as usize;
            self.phase_num = next_num % p;
            read_idx += step;
            self.center_frame += step as u64;
        }

        self.compact_history(read_idx);
        written
    }

    fn emit_available_bytes_ne(
        &mut self,
        output_bytes: &mut [u8],
        max_center_exclusive: Option<u64>,
    ) -> usize {
        let ch = self.channels;
        let frame_bytes = ch * 4;
        let taps = self.taps;
        let p = self.p;
        let q = self.q;
        let mut read_idx = 0usize;
        let mut written = 0usize;
        let mut frame = [0.0_f32; MAX_CHANNELS_USIZE];

        while read_idx + taps <= self.buf_len {
            if let Some(limit_center) = max_center_exclusive {
                if self.center_frame >= limit_center {
                    break;
                }
            }
            self.compute_frame(read_idx, &mut frame);
            let out_byte_base = written * frame_bytes;
            for c_idx in 0..ch {
                let off = out_byte_base + c_idx * 4;
                output_bytes[off..off + 4].copy_from_slice(&frame[c_idx].to_ne_bytes());
            }
            written += 1;

            let next_num = self.phase_num + q;
            let step = (next_num / p) as usize;
            self.phase_num = next_num % p;
            read_idx += step;
            self.center_frame += step as u64;
        }

        self.compact_history(read_idx);
        written
    }

    #[inline]
    fn compact_history(&mut self, read_idx: usize) {
        if read_idx == 0 {
            return;
        }
        let ch = self.channels;
        if read_idx < self.buf_len {
            let remaining = self.buf_len - read_idx;
            self.history
                .copy_within(read_idx * ch..self.buf_len * ch, 0);
            self.buf_len = remaining;
        } else {
            self.buf_len = 0;
        }
    }
}

#[inline]
fn gcd_u32(mut a: u32, mut b: u32) -> u32 {
    while b != 0 {
        let t = a % b;
        a = b;
        b = t;
    }
    a.max(1)
}

#[inline]
fn sanitize_sample(sample: f32) -> f32 {
    if sample.is_nan() {
        0.0
    } else if sample.is_infinite() {
        if sample.is_sign_positive() {
            1.0
        } else {
            -1.0
        }
    } else {
        sample
    }
}

/// Modified Bessel function of the first kind, order 0: `I0(x)`.
/// Converges to full `f64` machine precision in < 35 iterations for `|x| <= 15`.
fn bessel_i0(x: f64) -> f64 {
    let half_x = 0.5 * x;
    let half_x_sq = half_x * half_x;
    let mut sum = 1.0_f64;
    let mut term = 1.0_f64;
    let mut k = 1.0_f64;
    while k <= 64.0 {
        term *= half_x_sq / (k * k);
        sum += term;
        if term <= sum * 1.0e-16 {
            break;
        }
        k += 1.0;
    }
    sum
}

#[inline]
fn sinc(x: f64) -> f64 {
    if x.abs() < 1.0e-12 {
        1.0
    } else {
        let px = PI * x;
        px.sin() / px
    }
}

/// Builds a flat row-major polyphase coefficient table normalized to exact unity DC per phase.
fn build_polyphase_table(
    divisions: usize,
    taps: usize,
    half_taps: usize,
    cutoff: f64,
    beta: f64,
    include_endpoint: bool,
) -> Vec<f32> {
    let rows = if include_endpoint {
        divisions + 1
    } else {
        divisions
    };
    let inv_i0_beta = 1.0 / bessel_i0(beta);
    let half_f = half_taps as f64;
    let mut table = vec![0.0_f32; rows * taps];
    let mut row_f64 = vec![0.0_f64; taps];

    for phase in 0..rows {
        let mu = (phase as f64) / (divisions as f64);
        let mut sum = 0.0_f64;

        for (k, slot) in row_f64.iter_mut().enumerate() {
            let d = ((half_taps as isize - 1 - k as isize) as f64) + mu;
            let norm = d / half_f;
            let weight = if norm.abs() < 1.0 {
                let arg = beta * (1.0 - norm * norm).max(0.0).sqrt();
                let window = bessel_i0(arg) * inv_i0_beta;
                2.0 * cutoff * sinc(2.0 * cutoff * d) * window
            } else {
                0.0
            };
            *slot = weight;
            sum += weight;
        }

        let inv_sum = if sum.abs() > 1.0e-12 { 1.0 / sum } else { 1.0 };
        let row_out = &mut table[phase * taps..(phase + 1) * taps];
        for (dst, &w) in row_out.iter_mut().zip(row_f64.iter()) {
            *dst = (w * inv_sum) as f32;
        }
    }

    table
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Runs a full signal through a resampler in one shot + EOS drain.
    fn resample_oneshot(
        in_rate: i32,
        out_rate: i32,
        channels: i32,
        quality: ResamplerQuality,
        input: &[f32],
    ) -> Vec<f32> {
        let mut r = Resampler::create(in_rate, out_rate, channels, quality).unwrap();
        let ch = channels as usize;
        let in_frames = input.len() / ch;
        let expected = r.expected_output_frames(in_frames);
        let mut out = vec![0.0_f32; expected * ch];
        let written = r.process(input, &mut out).unwrap();
        assert_eq!(written, expected);

        let drain_frames = r.drain_output_frames();
        let mut tail = vec![0.0_f32; drain_frames * ch];
        let drained = r.drain(&mut tail).unwrap();
        assert_eq!(drained, drain_frames);
        out.extend_from_slice(&tail);
        out
    }

    /// Hann-windowed single-frequency DFT magnitude (calibrated so a unit-amplitude
    /// pure sine wave yields magnitude ~= 1.0).
    fn dft_magnitude_at_freq(samples: &[f32], sample_rate: f64, freq_hz: f64) -> f64 {
        let n = samples.len();
        assert!(n > 0);
        let mut re = 0.0_f64;
        let mut im = 0.0_f64;
        let mut w_sum = 0.0_f64;
        let omega = 2.0 * PI * freq_hz / sample_rate;
        let denom = (n - 1).max(1) as f64;
        for (i, &s) in samples.iter().enumerate() {
            let w = 0.5 - 0.5 * (2.0 * PI * (i as f64) / denom).cos();
            let angle = omega * (i as f64);
            re += (s as f64) * w * angle.cos();
            im -= (s as f64) * w * angle.sin();
            w_sum += w;
        }
        2.0 * (re * re + im * im).sqrt() / w_sum
    }

    fn rms(samples: &[f32]) -> f64 {
        if samples.is_empty() {
            return 0.0;
        }
        let sum_sq: f64 = samples.iter().map(|&x| (x as f64) * (x as f64)).sum();
        (sum_sq / (samples.len() as f64)).sqrt()
    }

    fn to_db(linear: f64) -> f64 {
        20.0 * linear.max(1.0e-15).log10()
    }

    fn gen_sine_mono(rate: u32, freq_hz: f64, frames: usize, amp: f64) -> Vec<f32> {
        (0..frames)
            .map(|n| (amp * (2.0 * PI * freq_hz * (n as f64) / (rate as f64)).sin()) as f32)
            .collect()
    }

    #[test]
    fn sine_wave_preserves_frequency_phase_and_amplitude_across_ui_ratios() {
        let cases = [
            (44_100, 48_000, 1_000.0),
            (48_000, 96_000, 1_000.0),
            (96_000, 48_000, 1_000.0),
            (192_000, 48_000, 1_000.0),
            (48_000, 44_100, 1_000.0),
            (44_100, 88_200, 3_000.0),
            (192_000, 44_100, 2_000.0),
            (44_100, 192_000, 1_500.0),
            (88_200, 176_400, 5_000.0),
        ];

        for &(in_r, out_r, freq) in &cases {
            let in_frames = (in_rate_frames(in_r, 0.25)) as usize;
            let input = gen_sine_mono(in_r as u32, freq, in_frames, 0.8);

            for quality in [
                ResamplerQuality::Fast,
                ResamplerQuality::Balanced,
                ResamplerQuality::High,
            ] {
                let out = resample_oneshot(in_r, out_r, 1, quality, &input);
                // Trim startup/end filter edges to measure steady-state sine fidelity.
                let margin = 1024.min(out.len() / 4);
                let steady = &out[margin..out.len() - margin];

                // Measure amplitude at exact target frequency and verify no frequency shift.
                let mag_target = dft_magnitude_at_freq(steady, out_r as f64, freq);
                let mag_off_low = dft_magnitude_at_freq(steady, out_r as f64, freq - 50.0);
                let mag_off_high = dft_magnitude_at_freq(steady, out_r as f64, freq + 50.0);
                let amp_err_db = (to_db(mag_target / 0.8)).abs();

                assert!(
                    amp_err_db < 0.02,
                    "Sine amplitude error too high for {in_r}->{out_r} ({quality:?}): {amp_err_db:.4} dB"
                );
                assert!(
                    mag_off_low < 1.0e-3 && mag_off_high < 1.0e-3,
                    "Unexpected spectral leakage off-frequency for {in_r}->{out_r} ({quality:?})"
                );

                // Direct time-domain comparison against analytic sine at output sample rate
                // proves BOTH exact target frequency AND zero phase drift!
                let mut err_sq = 0.0_f64;
                for (k, &sample) in steady.iter().enumerate() {
                    let out_idx = margin + k;
                    let expected =
                        0.8 * (2.0 * PI * freq * (out_idx as f64) / (out_r as f64)).sin();
                    let diff = (sample as f64) - expected;
                    err_sq += diff * diff;
                }
                let err_rms = (err_sq / (steady.len() as f64)).sqrt();
                let snr_db = to_db((0.8 / std::f64::consts::SQRT_2) / err_rms);
                let min_snr_db = match quality {
                    ResamplerQuality::Fast => 52.0,
                    ResamplerQuality::Balanced => 80.0,
                    ResamplerQuality::High => 100.0,
                };
                assert!(
                    snr_db >= min_snr_db,
                    "Sine SNR too low for {in_r}->{out_r} ({quality:?}): {snr_db:.2} dB < {min_snr_db:.1} dB"
                );
            }
        }
    }

    fn in_rate_frames(rate: i32, seconds: f64) -> usize {
        ((rate as f64) * seconds).round() as usize
    }

    #[test]
    fn downsampling_aliasing_attenuation_is_measured_and_distinct_per_quality() {
        // Test 192 kHz -> 48 kHz with a 36 kHz tone (well above 24 kHz output Nyquist,
        // which folds to 12 kHz without anti-aliasing) and 96 kHz -> 48 kHz with 30 kHz
        // (which folds to 18 kHz without anti-aliasing).
        let scenarios = [
            (96_000, 48_000, 30_000.0, 18_000.0),
            (192_000, 48_000, 36_000.0, 12_000.0),
            (192_000, 44_100, 30_000.0, 14_100.0),
        ];

        for &(in_r, out_r, tone_hz, alias_hz) in &scenarios {
            let frames = in_rate_frames(in_r, 0.25);
            let input = gen_sine_mono(in_r as u32, tone_hz, frames, 1.0);

            // Baseline unfiltered nearest-sample decimation (like old Kotlin "Cepat"):
            // exhibits ~0 dB aliasing (full-scale aliased tone!).
            let out_frames_ref = ((frames as u64) * (out_r as u64) / (in_r as u64)) as usize;
            let unfiltered: Vec<f32> = (0..out_frames_ref)
                .map(|m| {
                    let src = ((m as f64) * (in_r as f64) / (out_r as f64)).floor() as usize;
                    input[src.min(frames - 1)]
                })
                .collect();
            let unfiltered_alias_db = to_db(dft_magnitude_at_freq(
                &unfiltered[512..unfiltered.len() - 512],
                out_r as f64,
                alias_hz,
            ));
            assert!(
                unfiltered_alias_db > -2.0,
                "Unfiltered baseline should alias near 0 dB, got {unfiltered_alias_db:.2} dB"
            );

            let mut rejections = [0.0_f64; 3];
            for (idx, quality) in [
                ResamplerQuality::Fast,
                ResamplerQuality::Balanced,
                ResamplerQuality::High,
            ]
            .iter()
            .enumerate()
            {
                let out = resample_oneshot(in_r, out_r, 1, *quality, &input);
                let margin = 1024.min(out.len() / 4);
                let steady = &out[margin..out.len() - margin];
                let alias_mag = dft_magnitude_at_freq(steady, out_r as f64, alias_hz);
                let total_rms_db = to_db(rms(steady) * std::f64::consts::SQRT_2);
                let rejection_db = -to_db(alias_mag);
                rejections[idx] = rejection_db;

                eprintln!(
                    "[MEASURE][ALIAS] {in_r}->{out_r} tone={tone_hz}Hz (alias@{alias_hz}Hz) {quality:?}: rejection={rejection_db:.2} dB, residual_rms={total_rms_db:.2} dBFS (unfiltered={unfiltered_alias_db:.2} dB)"
                );
            }

            // Documented per-quality anti-aliasing guarantees and strict separation across tiers.
            assert!(
                rejections[0] >= 55.0,
                "Fast aliasing rejection too low for {in_r}->{out_r}: {:.2} dB",
                rejections[0]
            );
            assert!(
                rejections[1] >= 85.0,
                "Balanced aliasing rejection too low for {in_r}->{out_r}: {:.2} dB",
                rejections[1]
            );
            assert!(
                rejections[2] >= 105.0,
                "High aliasing rejection too low for {in_r}->{out_r}: {:.2} dB",
                rejections[2]
            );
            assert!(
                rejections[0] + 15.0 < rejections[1] && rejections[1] + 10.0 < rejections[2],
                "Three qualities must be clearly separated for {in_r}->{out_r}: {rejections:?}"
            );
        }
    }

    #[test]
    fn upsampling_imaging_suppression_is_measured_and_distinct_per_quality() {
        // Upsample 48 kHz -> 96 kHz with a 10 kHz tone -> first spectral image sits at 38 kHz
        // (F_in - f = 48 - 10 = 38 kHz), and 44.1 kHz -> 96 kHz with 10 kHz -> image at 34.1 kHz.
        let scenarios = [
            (48_000, 96_000, 10_000.0, 38_000.0),
            (44_100, 96_000, 10_000.0, 34_100.0),
            (44_100, 192_000, 10_000.0, 34_100.0),
        ];

        for &(in_r, out_r, tone_hz, image_hz) in &scenarios {
            let frames = in_rate_frames(in_r, 0.25);
            let input = gen_sine_mono(in_r as u32, tone_hz, frames, 1.0);

            // Unfiltered ZOH upsampling baseline has massive spectral images (~ -12 dB!).
            let out_frames_ref = ((frames as u64) * (out_r as u64) / (in_r as u64)) as usize;
            let zoh: Vec<f32> = (0..out_frames_ref)
                .map(|m| {
                    let src = ((m as f64) * (in_r as f64) / (out_r as f64)).floor() as usize;
                    input[src.min(frames - 1)]
                })
                .collect();
            let zoh_fund = dft_magnitude_at_freq(&zoh[512..zoh.len() - 512], out_r as f64, tone_hz);
            let zoh_img = dft_magnitude_at_freq(&zoh[512..zoh.len() - 512], out_r as f64, image_hz);
            let zoh_suppression = -to_db(zoh_img / zoh_fund);
            assert!(
                zoh_suppression < 18.0,
                "ZOH baseline should have heavy imaging, got {zoh_suppression:.2} dB"
            );

            let mut suppressions = [0.0_f64; 3];
            for (idx, quality) in [
                ResamplerQuality::Fast,
                ResamplerQuality::Balanced,
                ResamplerQuality::High,
            ]
            .iter()
            .enumerate()
            {
                let out = resample_oneshot(in_r, out_r, 1, *quality, &input);
                let margin = 1024.min(out.len() / 4);
                let steady = &out[margin..out.len() - margin];
                let fund = dft_magnitude_at_freq(steady, out_r as f64, tone_hz);
                let img = dft_magnitude_at_freq(steady, out_r as f64, image_hz);
                let suppression_db = -to_db(img / fund);
                suppressions[idx] = suppression_db;

                eprintln!(
                    "[MEASURE][IMAGE] {in_r}->{out_r} tone={tone_hz}Hz (image@{image_hz}Hz) {quality:?}: suppression={suppression_db:.2} dB (ZOH={zoh_suppression:.2} dB)"
                );
            }

            assert!(
                suppressions[0] >= 55.0,
                "Fast imaging suppression too low: {:.2} dB",
                suppressions[0]
            );
            assert!(
                suppressions[1] >= 85.0,
                "Balanced imaging suppression too low: {:.2} dB",
                suppressions[1]
            );
            assert!(
                suppressions[2] >= 105.0,
                "High imaging suppression too low: {:.2} dB",
                suppressions[2]
            );
            assert!(
                suppressions[0] + 15.0 < suppressions[1] && suppressions[1] + 10.0 < suppressions[2],
                "Three qualities must show distinct imaging suppression: {suppressions:?}"
            );
        }
    }

    #[test]
    fn output_is_bit_exact_invariant_to_buffer_chunk_sizes() {
        // Tests 1-frame chunks and irregular prime chunks against one-shot processing.
        // The old stateless Kotlin resampler breaks phase at every chunk boundary and
        // would catastrophically fail this test.
        let ratios = [(44_100, 48_000), (96_000, 48_000), (192_000, 44_100)];
        let chunk_pattern = [1usize, 2, 3, 5, 7, 13, 19, 31, 64, 127, 257, 513, 17];

        for &(in_r, out_r) in &ratios {
            let frames = 2_500usize;
            let ch = 2usize;
            let mut input = Vec::with_capacity(frames * ch);
            for n in 0..frames {
                let t = (n as f64) / (in_r as f64);
                let left = (0.6 * (2.0 * PI * 997.0 * t).sin()
                    + 0.25 * (2.0 * PI * 5_431.0 * t).cos()) as f32;
                let right = (0.5 * (2.0 * PI * 2_311.0 * t).sin() - 0.15) as f32;
                input.push(left);
                input.push(right);
            }

            for quality in [
                ResamplerQuality::Fast,
                ResamplerQuality::Balanced,
                ResamplerQuality::High,
            ] {
                let oneshot = resample_oneshot(in_r, out_r, ch as i32, quality, &input);

                // Irregular prime chunking.
                let mut r_irreg = Resampler::create(in_r, out_r, ch as i32, quality).unwrap();
                let mut out_irreg = Vec::new();
                let mut pos = 0usize;
                let mut pat_idx = 0usize;
                while pos < frames {
                    let take = chunk_pattern[pat_idx % chunk_pattern.len()].min(frames - pos);
                    pat_idx += 1;
                    let exp = r_irreg.expected_output_frames(take);
                    let mut buf = vec![0.0_f32; exp * ch];
                    let w = r_irreg
                        .process(&input[pos * ch..(pos + take) * ch], &mut buf)
                        .unwrap();
                    assert_eq!(w, exp);
                    out_irreg.extend_from_slice(&buf);
                    pos += take;
                }
                let drain_n = r_irreg.drain_output_frames();
                let mut tail = vec![0.0_f32; drain_n * ch];
                let dw = r_irreg.drain(&mut tail).unwrap();
                assert_eq!(dw, drain_n);
                out_irreg.extend_from_slice(&tail);

                assert_eq!(
                    oneshot.len(),
                    out_irreg.len(),
                    "Chunked length mismatch for {in_r}->{out_r} ({quality:?})"
                );
                for (i, (&a, &b)) in oneshot.iter().zip(out_irreg.iter()).enumerate() {
                    assert_eq!(
                        a.to_bits(),
                        b.to_bits(),
                        "Bit-exact chunk invariance violated at sample {i} for {in_r}->{out_r} ({quality:?}): {a} vs {b}"
                    );
                }

                // Extreme 1-frame-at-a-time chunking for Balanced.
                if quality == ResamplerQuality::Balanced {
                    let mut r_one = Resampler::create(in_r, out_r, ch as i32, quality).unwrap();
                    let mut out_one = Vec::new();
                    let mut buf = vec![0.0_f32; 16 * ch];
                    for f in 0..frames {
                        let w = r_one
                            .process(&input[f * ch..(f + 1) * ch], &mut buf)
                            .unwrap();
                        out_one.extend_from_slice(&buf[..w * ch]);
                    }
                    let dn = r_one.drain_output_frames();
                    let mut dtail = vec![0.0_f32; dn * ch];
                    let dw = r_one.drain(&mut dtail).unwrap();
                    assert_eq!(dw, dn);
                    out_one.extend_from_slice(&dtail);
                    assert_eq!(oneshot.len(), out_one.len());
                    for (i, (&a, &b)) in oneshot.iter().zip(out_one.iter()).enumerate() {
                        assert_eq!(
                            a.to_bits(),
                            b.to_bits(),
                            "1-frame invariance violated at sample {i} for {in_r}->{out_r}"
                        );
                    }
                }
            }
        }
    }

    #[test]
    fn passband_ripple_dc_and_silence_are_within_tight_bounds() {
        let freqs_fast = [100.0, 500.0, 1_000.0, 2_000.0, 5_000.0, 10_000.0, 14_000.0];
        let freqs_bal = [
            100.0, 500.0, 1_000.0, 2_000.0, 5_000.0, 10_000.0, 14_000.0, 17_000.0,
        ];
        let freqs_high = [
            100.0, 500.0, 1_000.0, 2_000.0, 5_000.0, 10_000.0, 14_000.0, 17_000.0, 19_000.0,
        ];

        for &(in_r, out_r) in &[(44_100, 48_000), (96_000, 48_000)] {
            for (quality, freqs, max_ripple_db) in [
                (ResamplerQuality::Fast, &freqs_fast[..], 0.05_f64),
                (ResamplerQuality::Balanced, &freqs_bal[..], 0.01_f64),
                (ResamplerQuality::High, &freqs_high[..], 0.002_f64),
            ] {
                let mut worst_dev_db = 0.0_f64;
                for &freq in freqs {
                    let input = gen_sine_mono(in_r as u32, freq, in_rate_frames(in_r, 0.2), 0.75);
                    let out = resample_oneshot(in_r, out_r, 1, quality, &input);
                    let margin = 1024.min(out.len() / 4);
                    let mag = dft_magnitude_at_freq(&out[margin..out.len() - margin], out_r as f64, freq);
                    let dev_db = to_db(mag / 0.75).abs();
                    if dev_db > worst_dev_db {
                        worst_dev_db = dev_db;
                    }
                }
                eprintln!(
                    "[MEASURE][RIPPLE] {in_r}->{out_r} {quality:?}: max_passband_dev={worst_dev_db:.5} dB (limit={max_ripple_db:.4} dB)"
                );
                assert!(
                    worst_dev_db <= max_ripple_db,
                    "Passband ripple exceeded limit for {in_r}->{out_r} ({quality:?}): {worst_dev_db:.5} dB > {max_ripple_db} dB"
                );
            }
        }

        // Exact DC preservation & exact silence.
        for quality in [
            ResamplerQuality::Fast,
            ResamplerQuality::Balanced,
            ResamplerQuality::High,
        ] {
            let dc_in = vec![0.625_f32; 2_000];
            let dc_out = resample_oneshot(44_100, 48_000, 1, quality, &dc_in);
            let steady_dc = &dc_out[200..dc_out.len() - 200];
            let max_dc_err = steady_dc
                .iter()
                .map(|&x| (x - 0.625_f32).abs())
                .fold(0.0_f32, f32::max);
            assert!(
                max_dc_err < 1.0e-5,
                "DC error too high for {quality:?}: {max_dc_err}"
            );

            let zero_in = vec![0.0_f32; 2_000];
            let zero_out = resample_oneshot(44_100, 48_000, 1, quality, &zero_in);
            assert!(zero_out.iter().all(|&x| x == 0.0_f32));
        }
    }

    #[test]
    fn long_stream_has_exact_frame_count_and_zero_rational_drift() {
        // 10 full seconds: 441,000 frames @ 44.1 kHz -> EXACTLY 480,000 frames @ 48 kHz.
        let in_rate = 44_100;
        let out_rate = 48_000;
        let total_in_frames = 441_000usize;
        let expected_total_out = 480_000usize;

        let mut r = Resampler::create(in_rate, out_rate, 1, ResamplerQuality::Fast).unwrap();
        let mut total_out_frames = 0usize;
        let chunk_sizes = [1024usize, 777, 333, 512, 1999];
        let mut out_buf = vec![0.0_f32; 4096];
        let mut last_chunk_tail = Vec::new();
        let mut produced_before_tail = 0usize;

        let mut fed = 0usize;
        let mut c_idx = 0usize;
        while fed < total_in_frames {
            let n = chunk_sizes[c_idx % chunk_sizes.len()].min(total_in_frames - fed);
            c_idx += 1;
            let input: Vec<f32> = (fed..fed + n)
                .map(|k| (0.75 * (2.0 * PI * 1_000.0 * (k as f64) / (in_rate as f64)).sin()) as f32)
                .collect();
            let w = r.process(&input, &mut out_buf).unwrap();
            if fed + n >= total_in_frames - 4096 {
                if last_chunk_tail.is_empty() {
                    produced_before_tail = total_out_frames;
                }
                last_chunk_tail.extend_from_slice(&out_buf[..w]);
            }
            total_out_frames += w;
            fed += n;
        }
        let dw = r.drain(&mut out_buf).unwrap();
        last_chunk_tail.extend_from_slice(&out_buf[..dw]);
        total_out_frames += dw;

        assert_eq!(
            total_out_frames, expected_total_out,
            "10-second stream drifted: got {total_out_frames}, expected {expected_total_out}"
        );

        // Verify phase at second 9.95 still matches analytic 1 kHz sine with zero drift!
        let check_start = last_chunk_tail.len() - 1000;
        let check_end = last_chunk_tail.len() - 200;
        let mut max_err = 0.0_f64;
        for local_i in check_start..check_end {
            let global_out_idx = produced_before_tail + local_i;
            let expected =
                0.75 * (2.0 * PI * 1_000.0 * (global_out_idx as f64) / (out_rate as f64)).sin();
            let err = ((last_chunk_tail[local_i] as f64) - expected).abs();
            if err > max_err {
                max_err = err;
            }
        }
        assert!(
            max_err < 2.0e-3,
            "Phase drifted over 10 seconds: max error at t=9.95s is {max_err}"
        );

        // Reverse direction: 480,000 frames @ 48 kHz -> EXACTLY 441,000 frames @ 44.1 kHz.
        let mut r_rev = Resampler::create(48_000, 44_100, 1, ResamplerQuality::Fast).unwrap();
        let mut rev_out = 0usize;
        let zero_chunk = vec![0.0_f32; 1000];
        for _ in 0..480 {
            rev_out += r_rev.process(&zero_chunk, &mut out_buf).unwrap();
        }
        rev_out += r_rev.drain(&mut out_buf).unwrap();
        assert_eq!(rev_out, 441_000);

        // Exotic prime ratio (exercising Interpolated phase table): 44101 -> 48000.
        let mut r_exotic = Resampler::create(44_101, 48_000, 1, ResamplerQuality::Balanced).unwrap();
        assert_eq!(r_exotic.table_mode, PhaseTableMode::Interpolated);
        let exotic_in = gen_sine_mono(44_101, 1_000.0, 44_101, 0.8);
        let mut exotic_out = vec![0.0_f32; 50_000];
        let ew = r_exotic.process(&exotic_in, &mut exotic_out).unwrap();
        let ed = r_exotic.drain(&mut exotic_out[ew..]).unwrap();
        assert_eq!(ew + ed, 48_000);
        let mag = dft_magnitude_at_freq(&exotic_out[1024..46_000], 48_000.0, 1_000.0);
        assert!((to_db(mag / 0.8)).abs() < 0.01);
    }

    #[test]
    fn latency_eos_drain_and_reset_leave_no_ghost_tail() {
        for quality in [
            ResamplerQuality::Fast,
            ResamplerQuality::Balanced,
            ResamplerQuality::High,
        ] {
            let mut r = Resampler::create(44_100, 48_000, 2, quality).unwrap();
            let lat = r.latency_input_frames();
            assert_eq!(lat, quality.base_half_taps());
            eprintln!(
                "[MEASURE][LATENCY] 44100->48000 {quality:?}: taps={}, phases={}, latency_in_frames={lat} ({:.3} ms)",
                r.tap_count(),
                r.phase_count(),
                (lat as f64) * 1000.0 / 44_100.0
            );

            // Feeding exactly `lat` frames produces 0 outputs (lookahead buffering);
            // feeding 1 more frame emits the first output frame.
            let zeros = vec![0.0_f32; lat * 2];
            let mut out = vec![0.0_f32; 512];
            assert_eq!(r.process(&zeros, &mut out).unwrap(), 0);
            let one_frame = [0.5_f32, -0.5_f32];
            let emitted = r.process(&one_frame, &mut out).unwrap();
            assert!(emitted >= 1);

            // Impulse test: verify peak lands at exact zero-phase aligned output index.
            r.reset();
            let impulse_in_idx = 256usize;
            let mut imp = vec![0.0_f32; 600 * 2];
            imp[impulse_in_idx * 2] = 1.0;
            imp[impulse_in_idx * 2 + 1] = -1.0;
            let out_imp = resample_oneshot(44_100, 48_000, 2, quality, &imp);
            let expected_peak_idx =
                ((impulse_in_idx as f64) * 48_000.0 / 44_100.0).round() as usize;
            let (peak_idx, _) = out_imp
                .chunks_exact(2)
                .enumerate()
                .max_by(|a, b| a.1[0].abs().total_cmp(&b.1[0].abs()))
                .unwrap();
            assert!(
                peak_idx.abs_diff(expected_peak_idx) <= 1,
                "Impulse peak misaligned for {quality:?}: got {peak_idx}, expected {expected_peak_idx}"
            );

            // Drain twice: second drain emits 0 frames.
            let mut r2 = Resampler::create(48_000, 96_000, 2, quality).unwrap();
            let loud = vec![0.8_f32; 400 * 2];
            let mut tmp = vec![0.0_f32; 1024 * 2];
            assert!(r2.process(&loud, &mut tmp).unwrap() > 0);
            let d1 = r2.drain(&mut tmp).unwrap();
            assert!(d1 > 0);
            assert_eq!(r2.drain_output_frames(), 0);
            assert_eq!(r2.drain(&mut tmp).unwrap(), 0);

            // Reset clears history completely -> feeding silence produces exact 0.0 (no ghost audio!).
            r2.reset();
            assert!(r2.process(&loud, &mut tmp).unwrap() > 0);
            r2.reset();
            let silence = vec![0.0_f32; 400 * 2];
            let w_sil = r2.process(&silence, &mut tmp).unwrap();
            assert!(tmp[..w_sil * 2].iter().all(|&x| x == 0.0_f32));
            let d_sil = r2.drain(&mut tmp).unwrap();
            assert!(tmp[..d_sil * 2].iter().all(|&x| x == 0.0_f32));
        }
    }

    #[test]
    fn same_rate_bypass_is_bit_exact_including_nan_payload_and_neg_zero() {
        let mut r = Resampler::create(48_000, 48_000, 2, ResamplerQuality::High).unwrap();
        assert!(r.is_passthrough());
        assert_eq!(r.latency_input_frames(), 0);
        assert_eq!(r.drain_output_frames(), 0);

        let custom_nan = f32::from_bits(0x7FC1_3579);
        let neg_zero = -0.0_f32;
        let input = [custom_nan, neg_zero, f32::INFINITY, f32::NEG_INFINITY];
        let mut output = [0.0_f32; 4];

        let written = r.process(&input, &mut output).unwrap();
        assert_eq!(written, 2);
        for (a, b) in input.iter().zip(output.iter()) {
            assert_eq!(a.to_bits(), b.to_bits());
        }
        assert_eq!(r.drain(&mut output).unwrap(), 0);
    }

    #[test]
    fn corrupted_nan_and_infinity_buffers_never_poison_filter_history() {
        for quality in [
            ResamplerQuality::Fast,
            ResamplerQuality::Balanced,
            ResamplerQuality::High,
        ] {
            let mut r = Resampler::create(44_100, 48_000, 2, quality).unwrap();
            let corrupt = [
                f32::NAN,
                f32::INFINITY,
                f32::NEG_INFINITY,
                f32::from_bits(0x7FC0_ABCD),
            ];
            let mut corrupt_block = Vec::with_capacity(200 * 2);
            for i in 0..200 {
                corrupt_block.push(corrupt[i % 4]);
                corrupt_block.push(corrupt[(i + 1) % 4]);
            }

            let mut out = vec![0.0_f32; 8192];
            let w1 = r.process(&corrupt_block, &mut out).unwrap();
            assert!(
                out[..w1 * 2].iter().all(|x| x.is_finite()),
                "Corrupt input emitted non-finite sample ({quality:?})"
            );

            // Feed clean stereo sine afterwards -> must fully recover to clean finite sine!
            let clean_frames = 4_000usize;
            let mut clean_in = Vec::with_capacity(clean_frames * 2);
            for n in 0..clean_frames {
                let s = (0.75 * (2.0 * PI * 1_000.0 * (n as f64) / 44_100.0).sin()) as f32;
                clean_in.push(s);
                clean_in.push(-s);
            }
            let mut clean_out = vec![0.0_f32; (r.expected_output_frames(clean_frames) + 16) * 2];
            let w2 = r.process(&clean_in, &mut clean_out).unwrap();
            assert!(clean_out[..w2 * 2].iter().all(|x| x.is_finite()));

            // After filter taps flush out the poisoned block, channel 0 must be a clean 1 kHz sine.
            let steady_l: Vec<f32> = clean_out[1024 * 2..(w2 - 256) * 2]
                .iter()
                .step_by(2)
                .copied()
                .collect();
            let mag = dft_magnitude_at_freq(&steady_l, 48_000.0, 1_000.0);
            assert!(
                (to_db(mag / 0.75)).abs() < 0.02,
                "Failed to recover clean sine after NaN/Inf for {quality:?}: mag={mag}"
            );
        }
    }

    #[test]
    fn downsampling_latency_and_taps_scale_for_192k_to_44k1() {
        for quality in [
            ResamplerQuality::Fast,
            ResamplerQuality::Balanced,
            ResamplerQuality::High,
        ] {
            let r = Resampler::create(192_000, 44_100, 2, quality).unwrap();
            let lat_in = r.latency_input_frames();
            let lat_ms = (lat_in as f64) * 1000.0 / 192_000.0;
            eprintln!(
                "[MEASURE][LATENCY] 192000->44100 {quality:?}: taps={}, phases={}, latency_in_frames={lat_in} ({lat_ms:.3} ms)",
                r.tap_count(),
                r.phase_count(),
            );
            assert!(r.tap_count() > quality.base_half_taps() * 2);
            assert!(lat_ms < 2.0);
        }
    }

    #[test]
    fn near_nyquist_aliasing_and_multichannel_independence_are_verified() {
        // Near-Nyquist stress test: 96 kHz -> 48 kHz (output Nyquist = 24 kHz)
        // with a 25.5 kHz tone (only 1.5 kHz above Nyquist -> folds to 22.5 kHz).
        let frames = in_rate_frames(96_000, 0.25);
        let input = gen_sine_mono(96_000, 25_500.0, frames, 1.0);
        let mut near_rej = [0.0_f64; 3];
        for (idx, quality) in [
            ResamplerQuality::Fast,
            ResamplerQuality::Balanced,
            ResamplerQuality::High,
        ]
        .iter()
        .enumerate()
        {
            let out = resample_oneshot(96_000, 48_000, 1, *quality, &input);
            let steady = &out[1024..out.len() - 1024];
            let alias = dft_magnitude_at_freq(steady, 48_000.0, 22_500.0);
            near_rej[idx] = -to_db(alias);
            eprintln!(
                "[MEASURE][NEAR-NYQ] 96000->48000 tone=25500Hz (alias@22500Hz) {quality:?}: rejection={:.2} dB",
                near_rej[idx]
            );
        }
        assert!(near_rej[0] >= 50.0, "Fast near-Nyquist rejection: {:.2} dB", near_rej[0]);
        assert!(near_rej[1] >= 80.0, "Balanced near-Nyquist rejection: {:.2} dB", near_rej[1]);
        assert!(near_rej[2] >= 100.0, "High near-Nyquist rejection: {:.2} dB", near_rej[2]);

        // Multichannel (6ch) independence: active 1 kHz sine on ch 2 only; all other 5 channels stay exact 0.0.
        let ch = 6usize;
        let in_frames = 1_500usize;
        let mut multi_in = vec![0.0_f32; in_frames * ch];
        for n in 0..in_frames {
            multi_in[n * ch + 2] = (0.8 * (2.0 * PI * 1_000.0 * (n as f64) / 44_100.0).sin()) as f32;
        }
        let multi_out = resample_oneshot(44_100, 48_000, ch as i32, ResamplerQuality::Balanced, &multi_in);
        let out_frames = multi_out.len() / ch;
        for f in 0..out_frames {
            for c in 0..ch {
                if c != 2 {
                    assert_eq!(multi_out[f * ch + c], 0.0_f32, "Channel bleed on ch {c}");
                }
            }
        }
        let ch2: Vec<f32> = (0..out_frames).map(|f| multi_out[f * ch + 2]).collect();
        let mag = dft_magnitude_at_freq(&ch2[256..out_frames - 256], 48_000.0, 1_000.0);
        assert!((to_db(mag / 0.8)).abs() < 0.01);
    }
}

