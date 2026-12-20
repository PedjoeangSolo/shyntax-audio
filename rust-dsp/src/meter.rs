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
}
