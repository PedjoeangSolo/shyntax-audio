//! Pure-Rust DSP prototype engine for Shyntax Audio 2.0 (Stage 2).
//!
//! This module contains no JNI or JVM dependencies so that every behavior and
//! edge case can be tested directly on the host with `cargo test`.

/// Operation succeeded.
pub const STATUS_OK: i32 = 0;
/// Handle is zero or invalid (or closed on the Kotlin side).
pub const STATUS_INVALID_HANDLE: i32 = -1;
/// Engine creation parameters are out of the supported range.
pub const STATUS_INVALID_CONFIG: i32 = -2;
/// Gain value is non-finite, negative, or above [`MAX_GAIN`].
pub const STATUS_INVALID_GAIN: i32 = -3;
/// Buffer reference passed over JNI is null.
pub const STATUS_NULL_BUFFER: i32 = -4;
/// ByteBuffer passed over JNI is not a direct ByteBuffer.
pub const STATUS_NOT_DIRECT_BUFFER: i32 = -5;
/// Sample count is negative or overflows byte length calculation.
pub const STATUS_INVALID_SAMPLE_COUNT: i32 = -6;
/// Direct ByteBuffer capacity is smaller than `sample_count * 4` bytes.
pub const STATUS_BUFFER_TOO_SMALL: i32 = -7;
/// Sample count is not an integer multiple of the configured channel count.
pub const STATUS_UNALIGNED_FRAME_COUNT: i32 = -8;
/// Reserved for Kotlin side when the native library could not be loaded.
pub const STATUS_NATIVE_UNAVAILABLE: i32 = -9;
/// A Rust panic was caught at the JNI boundary instead of unwinding into JVM.
pub const STATUS_INTERNAL_PANIC: i32 = -10;

/// Minimum accepted sample rate in Hz.
pub const MIN_SAMPLE_RATE: i32 = 8_000;
/// Maximum accepted sample rate in Hz.
pub const MAX_SAMPLE_RATE: i32 = 384_000;
/// Minimum accepted channel count.
pub const MIN_CHANNELS: i32 = 1;
/// Maximum accepted channel count.
pub const MAX_CHANNELS: i32 = 8;

/// Minimum accepted linear gain (mute).
pub const MIN_GAIN: f32 = 0.0;
/// Maximum accepted linear gain (~+12.04 dB).
pub const MAX_GAIN: f32 = 4.0;

/// Minimal Float32 interleaved gain/bypass engine for Stage 2 toolchain verification.
///
/// Initial state on [`DspEngine::create`]:
/// - `enabled = true`
/// - `gain = 1.0` (which triggers bit-exact neutral bypass until gain changes)
#[derive(Debug, Clone)]
pub struct DspEngine {
    sample_rate: u32,
    channels: usize,
    gain: f32,
    enabled: bool,
}

impl DspEngine {
    /// Creates a new engine after validating `sample_rate` and `channels`.
    ///
    /// Returns `Err(STATUS_INVALID_CONFIG)` if `sample_rate` is outside
    /// `8_000..=384_000` or `channels` is outside `1..=8`.
    pub fn create(sample_rate: i32, channels: i32) -> Result<Self, i32> {
        if !(MIN_SAMPLE_RATE..=MAX_SAMPLE_RATE).contains(&sample_rate) {
            return Err(STATUS_INVALID_CONFIG);
        }
        if !(MIN_CHANNELS..=MAX_CHANNELS).contains(&channels) {
            return Err(STATUS_INVALID_CONFIG);
        }
        Ok(Self {
            sample_rate: sample_rate as u32,
            channels: channels as usize,
            gain: 1.0,
            enabled: true,
        })
    }

    /// Configured sample rate in Hz.
    #[inline]
    pub fn sample_rate(&self) -> u32 {
        self.sample_rate
    }

    /// Configured channel count.
    #[inline]
    pub fn channels(&self) -> usize {
        self.channels
    }

    /// Current linear gain.
    #[inline]
    pub fn gain(&self) -> f32 {
        self.gain
    }

    /// Whether processing is currently enabled.
    #[inline]
    pub fn is_enabled(&self) -> bool {
        self.enabled
    }

    /// Enables or disables processing.
    ///
    /// When disabled, [`Self::process`] and [`Self::process_bytes_ne`] perform
    /// a bit-exact neutral bypass without touching the buffer.
    #[inline]
    pub fn set_enabled(&mut self, enabled: bool) -> i32 {
        self.enabled = enabled;
        STATUS_OK
    }

    /// Sets linear gain within `[MIN_GAIN, MAX_GAIN]` (`0.0..=4.0`).
    ///
    /// Rejects `NaN`, `±Infinity`, negative values, and values above `MAX_GAIN`
    /// with [`STATUS_INVALID_GAIN`] while keeping the previous gain intact.
    /// Negative zero (`-0.0`) is normalized to `+0.0`.
    #[inline]
    pub fn set_gain(&mut self, gain: f32) -> i32 {
        if !gain.is_finite() || gain < MIN_GAIN || gain > MAX_GAIN {
            return STATUS_INVALID_GAIN;
        }
        self.gain = if gain == 0.0 { 0.0 } else { gain };
        STATUS_OK
    }

    /// Processes interleaved Float32 samples in-place.
    ///
    /// - Empty buffer is a successful no-op (`STATUS_OK`).
    /// - Lengths that are not an integer multiple of `channels` are rejected with
    ///   [`STATUS_UNALIGNED_FRAME_COUNT`] without modifying the buffer.
    /// - When `!enabled || gain == 1.0`, performs a bit-exact bypass without
    ///   reading or writing any sample (preserving `NaN` payloads and `-0.0`).
    /// - When active, sanitizes non-finite input before multiplying by `gain`:
    ///   `NaN -> 0.0`, `+Infinity -> 1.0`, `-Infinity -> -1.0`.
    /// - Performs zero heap allocations, zero I/O, and zero logging.
    pub fn process(&self, samples: &mut [f32]) -> i32 {
        if samples.is_empty() {
            return STATUS_OK;
        }
        if samples.len() % self.channels != 0 {
            return STATUS_UNALIGNED_FRAME_COUNT;
        }
        if !self.enabled || self.gain == 1.0_f32 {
            return STATUS_OK;
        }

        let gain = self.gain;
        for sample in samples.iter_mut() {
            *sample = sanitize_sample(*sample) * gain;
        }
        STATUS_OK
    }

    /// Processes interleaved native-endian Float32 samples stored in a raw byte
    /// slice in-place, without requiring 4-byte pointer alignment.
    ///
    /// Used by the JNI direct-`ByteBuffer` entry point so an unaligned direct
    /// buffer slice never creates an invalid `&mut [f32]` reference.
    pub fn process_bytes_ne(&self, bytes: &mut [u8]) -> i32 {
        if bytes.len() % 4 != 0 {
            return STATUS_INVALID_SAMPLE_COUNT;
        }
        let sample_count = bytes.len() / 4;
        if sample_count == 0 {
            return STATUS_OK;
        }
        if sample_count % self.channels != 0 {
            return STATUS_UNALIGNED_FRAME_COUNT;
        }
        if !self.enabled || self.gain == 1.0_f32 {
            return STATUS_OK;
        }

        let gain = self.gain;
        for chunk in bytes.chunks_exact_mut(4) {
            let sample = f32::from_ne_bytes([chunk[0], chunk[1], chunk[2], chunk[3]]);
            let out = sanitize_sample(sample) * gain;
            chunk.copy_from_slice(&out.to_ne_bytes());
        }
        STATUS_OK
    }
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

#[cfg(test)]
mod tests {
    use super::*;

    fn to_ne_bytes_vec(samples: &[f32]) -> Vec<u8> {
        let mut out = Vec::with_capacity(samples.len() * 4);
        for &s in samples {
            out.extend_from_slice(&s.to_ne_bytes());
        }
        out
    }

    fn from_ne_bytes_vec(bytes: &[u8]) -> Vec<f32> {
        bytes
            .chunks_exact(4)
            .map(|c| f32::from_ne_bytes([c[0], c[1], c[2], c[3]]))
            .collect()
    }

    #[test]
    fn create_rejects_out_of_range_parameters() {
        assert_eq!(DspEngine::create(0, 2).unwrap_err(), STATUS_INVALID_CONFIG);
        assert_eq!(
            DspEngine::create(-48_000, 2).unwrap_err(),
            STATUS_INVALID_CONFIG
        );
        assert_eq!(
            DspEngine::create(MIN_SAMPLE_RATE - 1, 2).unwrap_err(),
            STATUS_INVALID_CONFIG
        );
        assert_eq!(
            DspEngine::create(MAX_SAMPLE_RATE + 1, 2).unwrap_err(),
            STATUS_INVALID_CONFIG
        );
        assert_eq!(
            DspEngine::create(48_000, 0).unwrap_err(),
            STATUS_INVALID_CONFIG
        );
        assert_eq!(
            DspEngine::create(48_000, -1).unwrap_err(),
            STATUS_INVALID_CONFIG
        );
        assert_eq!(
            DspEngine::create(48_000, MAX_CHANNELS + 1).unwrap_err(),
            STATUS_INVALID_CONFIG
        );

        let min_ok = DspEngine::create(MIN_SAMPLE_RATE, MIN_CHANNELS).unwrap();
        assert_eq!(min_ok.sample_rate(), MIN_SAMPLE_RATE as u32);
        assert_eq!(min_ok.channels(), MIN_CHANNELS as usize);
        assert!(min_ok.is_enabled());
        assert_eq!(min_ok.gain().to_bits(), 1.0_f32.to_bits());

        let max_ok = DspEngine::create(MAX_SAMPLE_RATE, MAX_CHANNELS).unwrap();
        assert_eq!(max_ok.sample_rate(), MAX_SAMPLE_RATE as u32);
        assert_eq!(max_ok.channels(), MAX_CHANNELS as usize);
    }

    #[test]
    fn bypass_when_disabled_is_bit_exact_including_nan_payload_and_neg_zero() {
        let mut engine = DspEngine::create(48_000, 2).unwrap();
        assert_eq!(engine.set_gain(0.5), STATUS_OK);
        assert_eq!(engine.set_enabled(false), STATUS_OK);

        let custom_nan = f32::from_bits(0x7fc0_1234);
        let neg_nan = f32::from_bits(0xffc0_5678);
        let mut samples = [
            -0.0_f32,
            0.0_f32,
            custom_nan,
            neg_nan,
            f32::INFINITY,
            f32::NEG_INFINITY,
            0.25_f32,
            -0.75_f32,
        ];
        let expected_bits: Vec<u32> = samples.iter().map(|s| s.to_bits()).collect();

        assert_eq!(engine.process(&mut samples), STATUS_OK);
        let actual_bits: Vec<u32> = samples.iter().map(|s| s.to_bits()).collect();
        assert_eq!(actual_bits, expected_bits);

        let mut raw_bytes = to_ne_bytes_vec(&samples);
        let expected_bytes = raw_bytes.clone();
        assert_eq!(engine.process_bytes_ne(&mut raw_bytes), STATUS_OK);
        assert_eq!(raw_bytes, expected_bytes);
    }

    #[test]
    fn bypass_when_gain_is_exactly_one_is_bit_exact() {
        let engine = DspEngine::create(44_100, 2).unwrap();
        assert!(engine.is_enabled());
        assert_eq!(engine.gain().to_bits(), 1.0_f32.to_bits());

        let custom_nan = f32::from_bits(0x7fc1_abcd);
        let mut samples = [-0.0_f32, custom_nan, f32::INFINITY, f32::NEG_INFINITY];
        let expected_bits: Vec<u32> = samples.iter().map(|s| s.to_bits()).collect();

        assert_eq!(engine.process(&mut samples), STATUS_OK);
        let actual_bits: Vec<u32> = samples.iter().map(|s| s.to_bits()).collect();
        assert_eq!(actual_bits, expected_bits);
    }

    #[test]
    fn active_gain_scales_samples_accurately() {
        let mut engine = DspEngine::create(48_000, 2).unwrap();
        assert_eq!(engine.set_gain(0.5), STATUS_OK);

        let mut samples = [1.0_f32, -0.5_f32, 0.25_f32, 0.0_f32];
        assert_eq!(engine.process(&mut samples), STATUS_OK);
        assert_eq!(samples, [0.5_f32, -0.25_f32, 0.125_f32, 0.0_f32]);

        assert_eq!(engine.set_gain(2.0), STATUS_OK);
        assert_eq!(engine.process(&mut samples), STATUS_OK);
        assert_eq!(samples, [1.0_f32, -0.5_f32, 0.25_f32, 0.0_f32]);

        // Negative zero gain is normalized to +0.0 so positive samples do not become -0.0.
        assert_eq!(engine.set_gain(-0.0), STATUS_OK);
        assert_eq!(engine.gain().to_bits(), 0.0_f32.to_bits());
        let mut ones = [1.0_f32, 0.5_f32];
        assert_eq!(engine.process(&mut ones), STATUS_OK);
        assert_eq!(ones[0].to_bits(), 0.0_f32.to_bits());
        assert_eq!(ones[1].to_bits(), 0.0_f32.to_bits());
    }

    #[test]
    fn active_processing_sanitizes_nan_and_infinities_before_gain() {
        let mut engine = DspEngine::create(48_000, 2).unwrap();
        assert_eq!(engine.set_gain(0.5), STATUS_OK);

        let mut samples = [
            f32::NAN,
            f32::from_bits(0xffc0_0001),
            f32::INFINITY,
            f32::NEG_INFINITY,
        ];
        assert_eq!(engine.process(&mut samples), STATUS_OK);
        assert_eq!(samples[0].to_bits(), 0.0_f32.to_bits());
        assert_eq!(samples[1].to_bits(), 0.0_f32.to_bits());
        assert_eq!(samples[2].to_bits(), 0.5_f32.to_bits());
        assert_eq!(samples[3].to_bits(), (-0.5_f32).to_bits());
    }

    #[test]
    fn invalid_gains_are_rejected_without_mutating_state() {
        let mut engine = DspEngine::create(48_000, 2).unwrap();
        assert_eq!(engine.set_gain(0.75), STATUS_OK);

        for bad in [
            f32::NAN,
            f32::INFINITY,
            f32::NEG_INFINITY,
            -0.0001,
            -1.0,
            MAX_GAIN + 0.001,
            100.0,
        ] {
            assert_eq!(engine.set_gain(bad), STATUS_INVALID_GAIN);
            assert_eq!(engine.gain().to_bits(), 0.75_f32.to_bits());
        }

        assert_eq!(engine.set_gain(MAX_GAIN), STATUS_OK);
        assert_eq!(engine.gain().to_bits(), MAX_GAIN.to_bits());
    }

    #[test]
    fn empty_buffer_is_successful_noop() {
        let mut engine = DspEngine::create(48_000, 2).unwrap();
        assert_eq!(engine.set_gain(0.25), STATUS_OK);

        let mut empty: [f32; 0] = [];
        assert_eq!(engine.process(&mut empty), STATUS_OK);

        let mut empty_bytes: [u8; 0] = [];
        assert_eq!(engine.process_bytes_ne(&mut empty_bytes), STATUS_OK);
    }

    #[test]
    fn sample_count_not_multiple_of_channels_is_rejected_without_touching_buffer() {
        let mut engine = DspEngine::create(48_000, 2).unwrap();
        assert_eq!(engine.set_gain(0.5), STATUS_OK);

        let mut odd = [0.2_f32, 0.4_f32, 0.6_f32];
        let before: Vec<u32> = odd.iter().map(|s| s.to_bits()).collect();
        assert_eq!(engine.process(&mut odd), STATUS_UNALIGNED_FRAME_COUNT);
        assert_eq!(
            odd.iter().map(|s| s.to_bits()).collect::<Vec<_>>(),
            before
        );

        // Even while disabled / bypassing, misaligned frame count is rejected consistently.
        assert_eq!(engine.set_enabled(false), STATUS_OK);
        assert_eq!(engine.process(&mut odd), STATUS_UNALIGNED_FRAME_COUNT);
    }

    #[test]
    fn process_bytes_ne_handles_unaligned_pointer_address_safely() {
        let mut engine = DspEngine::create(48_000, 2).unwrap();
        assert_eq!(engine.set_gain(0.5), STATUS_OK);

        // Prefix 1 byte so the slice starts at an intentionally unaligned address (addr % 4 != 0).
        let input = [1.0_f32, -2.0_f32, f32::NAN, f32::INFINITY];
        let mut storage = vec![0xAA_u8];
        storage.extend_from_slice(&to_ne_bytes_vec(&input));
        let unaligned_slice = &mut storage[1..];
        assert_ne!((unaligned_slice.as_ptr() as usize) % 4, 0);

        assert_eq!(engine.process_bytes_ne(unaligned_slice), STATUS_OK);
        let decoded = from_ne_bytes_vec(unaligned_slice);
        assert_eq!(decoded[0], 0.5_f32);
        assert_eq!(decoded[1], -1.0_f32);
        assert_eq!(decoded[2].to_bits(), 0.0_f32.to_bits());
        assert_eq!(decoded[3], 0.5_f32);
        assert_eq!(storage[0], 0xAA_u8);
    }
}
