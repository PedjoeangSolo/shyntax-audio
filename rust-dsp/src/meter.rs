//! Post-DSP peak, RMS, clipping, and limiter gain-reduction meter.
//!
//! # Meter V1 Binary Layout (40 bytes, little-endian)
//! Shared identically with `RustDspSnapshotCodec.decodeMeter` in `RustDspBridge.kt`:
//!
//! | Byte Offset | Size | Type | Field |
//! |---:|---:|---|---|
//! | `0..4` | 4 | `u32` | `version` (`1`, [`METER_VERSION`]) |
//! | `4..8` | 4 | `f32` | `peak_linear` |
//! | `8..12` | 4 | `f32` | `rms_linear` |
//! | `12..16` | 4 | `f32` | `peak_dbfs` (`-120.0` floor when `0`) |
//! | `16..20` | 4 | `f32` | `rms_dbfs` (`-120.0` floor when `0`) |
//! | `20..24` | 4 | `f32` | `limiter_min_gain` (`1.0` = no limiting, `< 1.0` = max attenuation) |
//! | `24..32` | 8 | `u64` | `clipping_samples` (`|x| >= 0.999` or `±Infinity`) |
//! | `32..40` | 8 | `u64` | `sample_count` (valid finite samples observed since reset) |

/// Current meter binary format version.
pub const METER_VERSION: u32 = 1;
/// Exact byte length of a V1 meter snapshot.
pub const METER_V1_BYTE_SIZE: usize = 40;
/// Clipping threshold matching `ShyntaxAnalyzerProcessor.kt`.
pub const CLIPPING_THRESHOLD: f32 = 0.999;
/// Minimum reported dBFS floor matching `AudioAnalysisState`.
pub const MIN_DBFS: f32 = -120.0;

/// Immutable readout of post-DSP meter state.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct MeterSnapshot {
    pub version: u32,
    pub peak_linear: f32,
    pub rms_linear: f32,
    pub peak_dbfs: f32,
    pub rms_dbfs: f32,
    pub limiter_min_gain: f32,
    pub clipping_samples: u64,
    pub sample_count: u64,
}

impl MeterSnapshot {
    /// Encodes the meter snapshot into the 40-byte V1 little-endian layout.
    pub fn to_le_bytes(&self) -> [u8; METER_V1_BYTE_SIZE] {
        let mut out = [0u8; METER_V1_BYTE_SIZE];
        out[0..4].copy_from_slice(&self.version.to_le_bytes());
        out[4..8].copy_from_slice(&self.peak_linear.to_le_bytes());
        out[8..12].copy_from_slice(&self.rms_linear.to_le_bytes());
        out[12..16].copy_from_slice(&self.peak_dbfs.to_le_bytes());
        out[16..20].copy_from_slice(&self.rms_dbfs.to_le_bytes());
        out[20..24].copy_from_slice(&self.limiter_min_gain.to_le_bytes());
        out[24..32].copy_from_slice(&self.clipping_samples.to_le_bytes());
        out[32..40].copy_from_slice(&self.sample_count.to_le_bytes());
        out
    }
}

/// Zero-allocation accumulator for post-DSP peak, RMS, clipping, and limiter activity.
#[derive(Debug, Clone)]
pub struct PostDspMeter {
    peak_linear: f32,
    sum_squares: f64,
    sample_count: u64,
    clipping_samples: u64,
    limiter_min_gain: f32,
}

impl Default for PostDspMeter {
    fn default() -> Self {
        Self::new()
    }
}

impl PostDspMeter {
    pub const fn new() -> Self {
        Self {
            peak_linear: 0.0,
            sum_squares: 0.0,
            sample_count: 0,
            clipping_samples: 0,
            limiter_min_gain: 1.0,
        }
    }

    /// Resets all accumulated measurements to initial silent state.
    #[inline]
    pub fn reset(&mut self) {
        self.peak_linear = 0.0;
        self.sum_squares = 0.0;
        self.sample_count = 0;
        self.clipping_samples = 0;
        self.limiter_min_gain = 1.0;
    }

    /// Observes a single post-DSP interleaved frame without modifying it.
    #[inline]
    pub fn observe_frame(&mut self, frame: &[f32], limiter_gain: f32) {
        if limiter_gain.is_finite() && limiter_gain < self.limiter_min_gain {
            self.limiter_min_gain = limiter_gain.clamp(0.0, 1.0);
        }
        for &sample in frame {
            self.observe_sample(sample);
        }
    }

    /// Observes a single sample without modifying it.
    #[inline]
    pub fn observe_sample(&mut self, sample: f32) {
        if sample.is_finite() {
            let mag = sample.abs();
            if mag > self.peak_linear {
                self.peak_linear = mag;
            }
            let d = sample as f64;
            self.sum_squares += d * d;
            self.sample_count = self.sample_count.saturating_add(1);
            if mag >= CLIPPING_THRESHOLD {
                self.clipping_samples = self.clipping_samples.saturating_add(1);
            }
        } else if sample.is_infinite() {
            self.clipping_samples = self.clipping_samples.saturating_add(1);
        }
    }

    /// Builds a consistent snapshot of the accumulated measurements.
    pub fn snapshot(&self) -> MeterSnapshot {
        let rms_linear = if self.sample_count > 0 {
            (self.sum_squares / (self.sample_count as f64)).sqrt() as f32
        } else {
            0.0
        };
        MeterSnapshot {
            version: METER_VERSION,
            peak_linear: self.peak_linear,
            rms_linear,
            peak_dbfs: linear_to_dbfs(self.peak_linear),
            rms_dbfs: linear_to_dbfs(rms_linear),
            limiter_min_gain: self.limiter_min_gain,
            clipping_samples: self.clipping_samples,
            sample_count: self.sample_count,
        }
    }
}

#[inline]
fn linear_to_dbfs(linear: f32) -> f32 {
    if linear > 0.0 && linear.is_finite() {
        (20.0 * linear.log10()).max(MIN_DBFS)
    } else {
        MIN_DBFS
    }
}

use crate::biquad::{BiquadCoeffs, BiquadState, FilterType};

/// Number of `f32` telemetry values exported by [`StudioMeterSnapshot::to_f32_array`].
pub const STUDIO_METER_LEN: usize = 8;
/// Floor for LUFS loudness readouts.
pub const MIN_LUFS: f32 = -70.0;
const STUDIO_MAX_CH: usize = 8;
const LUFS_BLOCK_COUNT: usize = 30; // 30 × 100 ms = 3.0 s Short-Term window
const LUFS_MOMENTARY_BLOCKS: usize = 4; // 4 × 100 ms = 400 ms Momentary window

/// Real-time studio loudness & dynamics readout (8 × `f32`, shared with Kotlin `StudioMeterState`).
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct StudioMeterSnapshot {
    pub true_peak_dbtp: f32,
    pub lufs_short_term: f32,
    pub lufs_momentary: f32,
    pub mb_gr_bass_db: f32,
    pub mb_gr_mid_db: f32,
    pub mb_gr_treble_db: f32,
    pub limiter_gr_db: f32,
    pub fine_volume_db: f32,
}

impl Default for StudioMeterSnapshot {
    fn default() -> Self {
        Self {
            true_peak_dbtp: MIN_DBFS,
            lufs_short_term: MIN_LUFS,
            lufs_momentary: MIN_LUFS,
            mb_gr_bass_db: 0.0,
            mb_gr_mid_db: 0.0,
            mb_gr_treble_db: 0.0,
            limiter_gr_db: 0.0,
            fine_volume_db: 0.0,
        }
    }
}

impl StudioMeterSnapshot {
    #[inline]
    pub fn to_f32_array(self) -> [f32; STUDIO_METER_LEN] {
        [
            self.true_peak_dbtp,
            self.lufs_short_term,
            self.lufs_momentary,
            self.mb_gr_bass_db,
            self.mb_gr_mid_db,
            self.mb_gr_treble_db,
            self.limiter_gr_db,
            self.fine_volume_db,
        ]
    }
}

/// Zero-allocation ITU-R BS.1770-4 style studio meter:
/// - **True Peak (dBTP)**: 4× oversampled Catmull-Rom cubic inter-sample peak detector with gentle decay.
/// - **LUFS Short-Term (3.0 s) & Momentary (400 ms)**: K-weighted (pre-shelf + RLB HPF) sliding 100 ms blocks.
/// - **Multiband GR** (`[Bass, Mid, Treble]` in dB `<= 0`) + **Limiter GR (dB `<= 0`)**.
#[derive(Debug, Clone)]
pub struct StudioMeter {
    sample_rate: u32,
    k_shelf_coeffs: BiquadCoeffs,
    k_rlb_coeffs: BiquadCoeffs,
    k_shelf_states: [BiquadState; STUDIO_MAX_CH],
    k_rlb_states: [BiquadState; STUDIO_MAX_CH],
    /// Last 8 samples per channel `[x[n-7]..x[n]]` for 8-tap 4× windowed-sinc True Peak.
    tp_hist: [[f64; 8]; STUDIO_MAX_CH],
    tp_decay_per_frame: f64,
    true_peak_lin: f64,
    block_frames_target: usize,
    block_frames_accum: usize,
    block_energy_accum: f64,
    blocks: [f64; LUFS_BLOCK_COUNT],
    block_cursor: usize,
    blocks_filled: usize,
    mb_gr_db: [f32; 3],
    limiter_gr_db: f32,
    fine_volume_db: f32,
}

impl StudioMeter {
    pub fn new(sample_rate: u32) -> Self {
        let fs = sample_rate.max(8_000);
        // ITU-R BS.1770-4 K-weighting: Stage 1 High-Shelf (+4.0 dB @ 1681.97 Hz, Q 0.707175),
        // Stage 2 RLB High-Pass (38.135 Hz, Q 0.500327).
        let k_shelf_coeffs =
            BiquadCoeffs::design(FilterType::HighShelf, fs, 1_681.974_5, 0.707_175, 4.0);
        let k_rlb_coeffs = BiquadCoeffs::design(FilterType::HighPass, fs, 38.135_47, 0.500_327, 0.0);
        // Peak display decay: ~14 dB/s so UI shows readable True Peak peaks without freezing forever.
        let tp_decay_per_frame = (-1.6 / (fs as f64)).exp();
        let block_frames_target = ((fs as usize) / 10).max(1); // 100 ms blocks
        Self {
            sample_rate: fs,
            k_shelf_coeffs,
            k_rlb_coeffs,
            k_shelf_states: [BiquadState::default(); STUDIO_MAX_CH],
            k_rlb_states: [BiquadState::default(); STUDIO_MAX_CH],
            tp_hist: [[0.0; 8]; STUDIO_MAX_CH],
            tp_decay_per_frame,
            true_peak_lin: 0.0,
            block_frames_target,
            block_frames_accum: 0,
            block_energy_accum: 0.0,
            blocks: [0.0; LUFS_BLOCK_COUNT],
            block_cursor: 0,
            blocks_filled: 0,
            mb_gr_db: [0.0; 3],
            limiter_gr_db: 0.0,
            fine_volume_db: 0.0,
        }
    }

    pub fn reset(&mut self) {
        for s in &mut self.k_shelf_states {
            s.reset();
        }
        for s in &mut self.k_rlb_states {
            s.reset();
        }
        self.tp_hist = [[0.0; 8]; STUDIO_MAX_CH];
        self.true_peak_lin = 0.0;
        self.block_frames_accum = 0;
        self.block_energy_accum = 0.0;
        self.blocks = [0.0; LUFS_BLOCK_COUNT];
        self.block_cursor = 0;
        self.blocks_filled = 0;
        self.mb_gr_db = [0.0; 3];
        self.limiter_gr_db = 0.0;
    }

    #[inline]
    pub fn observe_frame(
        &mut self,
        frame: &[f32],
        mb_gr_db: [f32; 3],
        limiter_gain: f32,
        fine_volume_db: f32,
    ) {
        let ch_count = frame.len().min(STUDIO_MAX_CH);
        if ch_count == 0 {
            return;
        }
        self.true_peak_lin *= self.tp_decay_per_frame;

        let mut frame_k_energy = 0.0_f64;
        for ch in 0..ch_count {
            let raw = frame[ch];
            let x = if raw.is_finite() { raw as f64 } else { 0.0 };
            // 8-tap 4× polyphase windowed-sinc inter-sample True Peak estimation
            let h = &mut self.tp_hist[ch];
            h.copy_within(1..8, 0);
            h[7] = x;

            let mut ch_peak = h[3].abs().max(h[4].abs());
            let s25 = dot8(h, &TP_PHASE_25).abs();
            let s50 = dot8(h, &TP_PHASE_50).abs();
            let s75 = dot8(h, &TP_PHASE_75).abs();
            ch_peak = ch_peak.max(s25).max(s50).max(s75);
            if ch_peak > self.true_peak_lin {
                self.true_peak_lin = ch_peak;
            }

            // K-weighting cascade for LUFS (ITU-R BS.1770-4 channel weight = 1.0 for L/R/C)
            let kw1 = self.k_shelf_states[ch].process_sample(&self.k_shelf_coeffs, x);
            let kw2 = self.k_rlb_states[ch].process_sample(&self.k_rlb_coeffs, kw1);
            frame_k_energy += kw2 * kw2;
        }

        // Accumulate into 100 ms energy blocks
        self.block_energy_accum += frame_k_energy;
        self.block_frames_accum += 1;
        if self.block_frames_accum >= self.block_frames_target {
            let mean_sq = self.block_energy_accum / (self.block_frames_accum as f64);
            self.blocks[self.block_cursor] = mean_sq;
            self.block_cursor = (self.block_cursor + 1) % LUFS_BLOCK_COUNT;
            if self.blocks_filled < LUFS_BLOCK_COUNT {
                self.blocks_filled += 1;
            }
            self.block_energy_accum = 0.0;
            self.block_frames_accum = 0;
        }

        // Smooth GR display with fast attack & readable release (~180 ms)
        let gr_rel = (-1.0 / (self.sample_rate as f64 * 0.180)).exp() as f32;
        for i in 0..3 {
            let target = if mb_gr_db[i].is_finite() {
                mb_gr_db[i].min(0.0)
            } else {
                0.0
            };
            self.mb_gr_db[i] = if target < self.mb_gr_db[i] {
                target
            } else {
                self.mb_gr_db[i] * gr_rel + target * (1.0 - gr_rel)
            };
        }
        let lim_db = if limiter_gain.is_finite() && limiter_gain > 1.0e-6 && limiter_gain < 1.0 {
            20.0 * limiter_gain.log10()
        } else {
            0.0
        };
        self.limiter_gr_db = if lim_db < self.limiter_gr_db {
            lim_db
        } else {
            self.limiter_gr_db * gr_rel + lim_db * (1.0 - gr_rel)
        };
        self.fine_volume_db = if fine_volume_db.is_finite() {
            fine_volume_db.clamp(-60.0, 0.0)
        } else {
            0.0
        };
    }

    pub fn snapshot(&self) -> StudioMeterSnapshot {
        let lufs_short_term = self.compute_lufs(LUFS_BLOCK_COUNT);
        let lufs_momentary = self.compute_lufs(LUFS_MOMENTARY_BLOCKS);
        let true_peak_dbtp = if self.true_peak_lin > 0.0 && self.true_peak_lin.is_finite() {
            (20.0 * (self.true_peak_lin as f32).log10()).clamp(MIN_DBFS, 12.0)
        } else {
            MIN_DBFS
        };
        StudioMeterSnapshot {
            true_peak_dbtp,
            lufs_short_term,
            lufs_momentary,
            mb_gr_bass_db: self.mb_gr_db[0],
            mb_gr_mid_db: self.mb_gr_db[1],
            mb_gr_treble_db: self.mb_gr_db[2],
            limiter_gr_db: self.limiter_gr_db,
            fine_volume_db: self.fine_volume_db,
        }
    }

    fn compute_lufs(&self, window_blocks: usize) -> f32 {
        let count = self.blocks_filled.min(window_blocks);
        if count == 0 {
            if self.block_frames_accum > 0 && self.block_energy_accum > 1.0e-15 {
                let mean = self.block_energy_accum / (self.block_frames_accum as f64);
                return ((-0.691 + 10.0 * mean.log10()) as f32).clamp(MIN_LUFS, 0.0);
            }
            return MIN_LUFS;
        }
        let mut sum = 0.0_f64;
        for k in 0..count {
            let idx = (self.block_cursor + LUFS_BLOCK_COUNT - 1 - k) % LUFS_BLOCK_COUNT;
            sum += self.blocks[idx];
        }
        let mean = sum / (count as f64);
        if mean <= 1.0e-15 {
            MIN_LUFS
        } else {
            ((-0.691 + 10.0 * mean.log10()) as f32).clamp(MIN_LUFS, 0.0)
        }
    }
}

// 8-tap Hann-windowed sinc polyphase kernels (normalized to unit DC gain) at t = 0.25, 0.50, 0.75
// between h[3] and h[4] (equivalent to ITU-R BS.1770-4 4× True Peak oversampling).
const TP_PHASE_25: [f64; 8] = [
    -0.002_321, 0.023_333, -0.097_956, 0.892_688, 0.256_428, -0.088_031, 0.018_398, -0.002_539,
];
const TP_PHASE_50: [f64; 8] = [
    -0.003_225, 0.030_679, -0.144_236, 0.616_782, 0.616_782, -0.144_236, 0.030_679, -0.003_225,
];
const TP_PHASE_75: [f64; 8] = [
    -0.002_539, 0.018_398, -0.088_031, 0.256_428, 0.892_688, -0.097_956, 0.023_333, -0.002_321,
];

#[inline]
fn dot8(h: &[f64; 8], k: &[f64; 8]) -> f64 {
    h[0] * k[0]
        + h[1] * k[1]
        + h[2] * k[2]
        + h[3] * k[3]
        + h[4] * k[4]
        + h[5] * k[5]
        + h[6] * k[6]
        + h[7] * k[7]
}

/// ReplayGain 2.0 / EBU R128 offline integrated scan result.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct EbuR128Result {
    /// Integrated loudness in LUFS (`-70.0..=0.0`).
    pub integrated_lufs: f32,
    /// ReplayGain 2.0 track gain in dB (`-18.0 - integrated_lufs`, clamped `-24..+18 dB`).
    pub track_gain_db: f32,
    /// 4× oversampled linear True Peak (`0.0..`).
    pub true_peak_linear: f32,
}

/// Offline ITU-R BS.1770-4 / EBU R128 integrated loudness & 4× True Peak scanner.
///
/// Implements the standard two-stage gating procedure:
/// 1. 400 ms gating blocks stepping every 100 ms (75% overlap).
/// 2. Absolute gate at `-70.0 LUFS`.
/// 3. Relative gate at `ungated_mean - 10.0 LU`.
/// 4. ReplayGain 2.0 track gain referenced to `-18.0 LUFS`.
#[derive(Debug, Clone)]
pub struct EbuR128OfflineAnalyzer {
    channels: usize,
    k_shelf_coeffs: BiquadCoeffs,
    k_rlb_coeffs: BiquadCoeffs,
    k_shelf_states: [BiquadState; STUDIO_MAX_CH],
    k_rlb_states: [BiquadState; STUDIO_MAX_CH],
    tp_hist: [[f64; 8]; STUDIO_MAX_CH],
    true_peak_lin: f64,
    step_frames_target: usize,
    step_frames_accum: usize,
    step_energy_accum: f64,
    /// Ring of last 4 × 100 ms block mean energies to form 400 ms overlapping gating blocks.
    sub_blocks: [f64; 4],
    sub_block_count: usize,
    /// All completed 400 ms gating block mean-square K-weighted powers.
    gating_blocks: Vec<f64>,
    total_frames: u64,
}

impl EbuR128OfflineAnalyzer {
    pub fn new(sample_rate: u32, channels: usize) -> Result<Self, ()> {
        if !(8_000..=384_000).contains(&sample_rate) || !(1..=STUDIO_MAX_CH).contains(&channels) {
            return Err(());
        }
        let k_shelf_coeffs = BiquadCoeffs::design(
            FilterType::HighShelf,
            sample_rate,
            1_681.974_5,
            0.707_175,
            4.0,
        );
        let k_rlb_coeffs =
            BiquadCoeffs::design(FilterType::HighPass, sample_rate, 38.135_47, 0.500_327, 0.0);
        let step_frames_target = ((sample_rate as usize) / 10).max(1); // 100 ms
        Ok(Self {
            channels,
            k_shelf_coeffs,
            k_rlb_coeffs,
            k_shelf_states: [BiquadState::default(); STUDIO_MAX_CH],
            k_rlb_states: [BiquadState::default(); STUDIO_MAX_CH],
            tp_hist: [[0.0; 8]; STUDIO_MAX_CH],
            true_peak_lin: 0.0,
            step_frames_target,
            step_frames_accum: 0,
            step_energy_accum: 0.0,
            sub_blocks: [0.0; 4],
            sub_block_count: 0,
            gating_blocks: Vec::with_capacity(2048),
            total_frames: 0,
        })
    }

    pub fn feed_interleaved(&mut self, samples: &[f32]) {
        let ch_count = self.channels;
        if ch_count == 0 || samples.len() < ch_count {
            return;
        }
        for frame in samples.chunks_exact(ch_count) {
            let mut frame_k_energy = 0.0_f64;
            for ch in 0..ch_count {
                let raw = frame[ch];
                let x = if raw.is_finite() { raw as f64 } else { 0.0 };

                let h = &mut self.tp_hist[ch];
                h.copy_within(1..8, 0);
                h[7] = x;
                let p0 = h[3].abs();
                let p1 = dot8(h, &TP_PHASE_25).abs();
                let p2 = dot8(h, &TP_PHASE_50).abs();
                let p3 = dot8(h, &TP_PHASE_75).abs();
                let peak = p0.max(p1).max(p2).max(p3);
                if peak > self.true_peak_lin {
                    self.true_peak_lin = peak;
                }

                // Channel weight per BS.1770-4 (1.0 for L/R/C, 1.41 for surrounds, 0 for LFE ch 3 in 5.1)
                let ch_weight = if ch_count >= 6 && ch == 3 {
                    0.0
                } else if ch >= 4 {
                    1.41
                } else {
                    1.0
                };
                let s1 = self.k_shelf_states[ch].process_sample(&self.k_shelf_coeffs, x);
                let s2 = self.k_rlb_states[ch].process_sample(&self.k_rlb_coeffs, s1);
                frame_k_energy += ch_weight * s2 * s2;
            }
            self.step_energy_accum += frame_k_energy;
            self.step_frames_accum += 1;
            self.total_frames = self.total_frames.saturating_add(1);

            if self.step_frames_accum >= self.step_frames_target {
                let mean_100ms = self.step_energy_accum / (self.step_frames_accum as f64);
                self.sub_blocks[self.sub_block_count % 4] = mean_100ms;
                self.sub_block_count += 1;
                if self.sub_block_count >= 4 {
                    let block_400ms = 0.25
                        * (self.sub_blocks[0]
                            + self.sub_blocks[1]
                            + self.sub_blocks[2]
                            + self.sub_blocks[3]);
                    self.gating_blocks.push(block_400ms);
                }
                self.step_energy_accum = 0.0;
                self.step_frames_accum = 0;
            }
        }
    }

    pub fn finish(&self) -> EbuR128Result {
        let tp = if self.true_peak_lin.is_finite() {
            self.true_peak_lin as f32
        } else {
            0.0
        };

        // Absolute gate threshold: -70 LUFS -> power = 10^((-70 + 0.691) / 10)
        let abs_gate_power = 10.0_f64.powf((-70.0 + 0.691) / 10.0);

        let integrated = if !self.gating_blocks.is_empty() {
            let mut abs_sum = 0.0_f64;
            let mut abs_count = 0usize;
            for &b in &self.gating_blocks {
                if b > abs_gate_power {
                    abs_sum += b;
                    abs_count += 1;
                }
            }
            if abs_count == 0 {
                MIN_LUFS
            } else {
                let ungated_mean = abs_sum / (abs_count as f64);
                let rel_gate_lufs = (-0.691 + 10.0 * ungated_mean.log10()) - 10.0;
                let rel_gate_power = 10.0_f64.powf((rel_gate_lufs + 0.691) / 10.0);
                let mut rel_sum = 0.0_f64;
                let mut rel_count = 0usize;
                for &b in &self.gating_blocks {
                    if b > abs_gate_power && b >= rel_gate_power {
                        rel_sum += b;
                        rel_count += 1;
                    }
                }
                if rel_count == 0 {
                    MIN_LUFS
                } else {
                    let final_mean = rel_sum / (rel_count as f64);
                    ((-0.691 + 10.0 * final_mean.log10()) as f32).clamp(MIN_LUFS, 0.0)
                }
            }
        } else if self.step_frames_accum > 0 && self.step_energy_accum > 1.0e-15 {
            // Very short clip (< 400 ms): fall back to mean K-weighted power.
            let mean = self.step_energy_accum / (self.step_frames_accum as f64);
            ((-0.691 + 10.0 * mean.log10()) as f32).clamp(MIN_LUFS, 0.0)
        } else {
            MIN_LUFS
        };

        // ReplayGain 2.0 reference loudness is -18.0 LUFS.
        let track_gain_db = if integrated <= MIN_LUFS + 0.1 {
            0.0
        } else {
            (-18.0 - integrated).clamp(-24.0, 18.0)
        };

        EbuR128Result {
            integrated_lufs: integrated,
            track_gain_db,
            true_peak_linear: tp,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::f64::consts::PI;

    #[test]
    fn meter_matches_analytic_sine_peak_and_rms_and_resets_cleanly() {
        let mut meter = PostDspMeter::new();
        let amp = 0.5_f32;
        let frames = 4_800;
        for n in 0..frames {
            let s = amp * ((2.0 * PI * 1_000.0 * (n as f64) / 48_000.0).sin() as f32);
            meter.observe_frame(&[s, -s], 1.0);
        }
        let snap = meter.snapshot();
        assert_eq!(snap.version, METER_VERSION);
        assert_eq!(snap.sample_count, (frames * 2) as u64);
        assert_eq!(snap.clipping_samples, 0);
        assert_eq!(snap.limiter_min_gain, 1.0);
        // 1000 Hz at 48 kHz has 48 samples/cycle, so n=12 hits exact peak sin(pi/2)=1.0.
        assert!((snap.peak_linear - amp).abs() < 1e-5);
        let expected_rms = amp / (2.0_f32).sqrt();
        assert!((snap.rms_linear - expected_rms).abs() < 1e-4);
        assert!((snap.peak_dbfs - (-6.0206)).abs() < 0.01);
        assert!((snap.rms_dbfs - (-9.0309)).abs() < 0.01);

        meter.reset();
        let cleared = meter.snapshot();
        assert_eq!(cleared.peak_linear, 0.0);
        assert_eq!(cleared.rms_linear, 0.0);
        assert_eq!(cleared.peak_dbfs, MIN_DBFS);
        assert_eq!(cleared.rms_dbfs, MIN_DBFS);
        assert_eq!(cleared.sample_count, 0);
        assert_eq!(cleared.clipping_samples, 0);
        assert_eq!(cleared.limiter_min_gain, 1.0);
    }

    #[test]
    fn studio_meter_detects_intersample_true_peak_and_calibrated_1khz_lufs() {
        // 1. Inter-sample true peak: Fs/4 cosine shifted by pi/4 has sample peaks = 0.7071 (-3.01 dBFS)
        //    but true analog peak = 1.0 (0.0 dBTP)!
        let mut sm = StudioMeter::new(48_000);
        for n in 0..4_800 {
            let s = (2.0 * PI * 12_000.0 * (n as f64) / 48_000.0 + PI / 4.0).sin() as f32;
            sm.observe_frame(&[s, s], [-4.5, -1.0, 0.0], 0.89125, -6.0);
        }
        let tp_snap = sm.snapshot();
        assert!(
            tp_snap.true_peak_dbtp > -1.0,
            "4x cubic True Peak should exceed -3 dBFS sample peak (got {} dBTP)",
            tp_snap.true_peak_dbtp
        );
        assert!(tp_snap.mb_gr_bass_db <= -4.0);
        assert!(tp_snap.limiter_gr_db < -0.8);
        assert!((tp_snap.fine_volume_db - (-6.0)).abs() < 1e-4);

        // 2. ITU-R BS.1770-4 stereo 1 kHz sine @ 0 dBFS: each channel RMS^2 = 0.5 -> sum = 1.0 -> ~ -0.691 LUFS
        //    (plus small +~0.6 dB from K-weighting pre-shelf at 1 kHz -> ~ 0..-1.5 LUFS);
        //    at -20 dBFS amplitude (0.1), expect ~ -20 LUFS within ±1.5 LU.
        sm.reset();
        let amp = 0.1_f32;
        for n in 0..48_000 {
            let s = amp * ((2.0 * PI * 1_000.0 * (n as f64) / 48_000.0).sin() as f32);
            sm.observe_frame(&[s, s], [0.0; 3], 1.0, 0.0);
        }
        let lufs_snap = sm.snapshot();
        assert!(
            lufs_snap.lufs_short_term > -22.0 && lufs_snap.lufs_short_term < -18.5,
            "Stereo 1 kHz @ -20 dBFS should measure near -20 LUFS, got {}",
            lufs_snap.lufs_short_term
        );
        assert!(
            (lufs_snap.lufs_momentary - lufs_snap.lufs_short_term).abs() < 0.5,
            "Steady sine momentary & short-term LUFS should match"
        );
    }

    #[test]
    fn ebu_r128_offline_analyzer_gates_silence_and_computes_replaygain_2() {
        let mut r128 = EbuR128OfflineAnalyzer::new(48_000, 2).expect("create r128");
        // Feed 1 second of stereo 1 kHz @ 0.5 (-6 dBFS) + 1 second of silence.
        // Silence must be gated out so integrated loudness stays near ~-6 LUFS, not -9 LUFS!
        let mut chunk = Vec::with_capacity(48_000 * 2);
        for n in 0..48_000 {
            let s = 0.5 * ((2.0 * PI * 1_000.0 * (n as f64) / 48_000.0).sin() as f32);
            chunk.push(s);
            chunk.push(s);
        }
        r128.feed_interleaved(&chunk);
        let silence = vec![0.0_f32; 48_000 * 2];
        r128.feed_interleaved(&silence);

        let res = r128.finish();
        assert!(
            res.integrated_lufs > -8.0 && res.integrated_lufs < -4.5,
            "Gated integrated loudness should stay near -6 LUFS despite 50% silence, got {}",
            res.integrated_lufs
        );
        assert!(
            res.track_gain_db < -10.0 && res.track_gain_db > -14.0,
            "ReplayGain 2.0 (-18 LUFS ref) should attenuate ~-12 dB, got {}",
            res.track_gain_db
        );
        assert!(
            (res.true_peak_linear - 0.5).abs() < 0.05,
            "True peak should be ~0.5, got {}",
            res.true_peak_linear
        );
    }
}
