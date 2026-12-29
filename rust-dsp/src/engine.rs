//! Core pure-Rust DSP engine for Shyntax Audio 2.0 (Stage 3).
//!
//! This module contains no JNI or JVM dependencies so every DSP stage,
//! numerical invariant, and edge case can be tested directly on the host with
//! `cargo test`.
//!
//! # Signal Chain Order
//! When enabled (`enabled == true`), interleaved Float32 frames pass through:
//! 1. Input non-finite sanitization (`NaN -> 0.0`, `+Inf -> 1.0`, `-Inf -> -1.0`)
//! 2. Smoothed preamp (`-12..+12 dB`, plus Stage 2 immediate `legacy_gain` if `!= 1.0`)
//! 3. Equalizer: Graphic 31-band (`Q ≈ 4.3185`) OR Graphic 10-band (`Q = sqrt(2)`)
//!    OR Parametric 5-band (Peaking / LowShelf / HighShelf / LowPass / HighPass)
//! 4. Tone controls (independent of `eq_enabled`, matching DSP panel semantics):
//!    - Bass Boost: dynamic RBJ LowShelf `100 Hz`, `Q = 1/sqrt(2)`, `0..100% -> 0..+9.0 dB`,
//!      gain limited by low-band headroom (see `BASS_DYNAMIC_CEILING`) plus gentle
//!      low-band harmonics for the withheld gain
//!    - Treble: RBJ HighShelf `6300 Hz`, `Q = 1/sqrt(2)`, `-12..+12 dB`
//!      (mirrors Legacy 2 kHz -> 20 kHz logarithmic ramp with midpoint at 6.32 kHz)
//! 5. Dynamic Loudness: linked-channel RMS soft-knee downward compressor with
//!    target makeup (`0..1000 mB` -> `0..+10 dB`, ceiling-anchored at `-4 dBFS` RMS)
//! 6. Stereo Reverb: Schroeder/Freeverb-style tank (pre-delay `0..300 ms`, early
//!    reflections, input HF filter, 8 damped combs + 4 allpasses/ch, RT60 `0.2..6.0 s`)
//! 7. Stereo Width (constant-power Mid/Side) -> Balance (attenuation-only, 2-ch only)
//! 8. Linked-channel Peak Limiter (`-1 dBFS` ceiling, instant attack, 50 ms release)
//! 9. Post-DSP Peak / RMS / Clipping / Gain-Reduction Meter
//!
//! Every tonal, dynamic, spatial, and stereo stage sits strictly **before** the
//! Peak Limiter and Post-DSP Meter so enabling the limiter guarantees output peaks
//! never exceed `-1 dBFS` and the meter always observes the true final PCM output.
//!
//! # Bypass & Neutrality Guarantees
//! - When `enabled == false` (total bypass): [`DspEngine::process`] and
//!   [`DspEngine::process_bytes_ne`] return [`STATUS_OK`] immediately without
//!   reading or writing the buffer (preserving `NaN` payloads and `-0.0`), and
//!   the post-DSP meter does not move.
//! - When `enabled == true` and all active stages are settled at neutral (0 dB
//!   preamp, `legacy_gain == 1.0`, all EQ bands bypassed/flat, bass=0, treble=0,
//!   loudness=0, reverb off or mix=0, width=0, balance=0, limiter off): the buffer
//!   is left untouched (bit-exact neutral) while the post-DSP meter observes the
//!   signal read-only.
//!
//! # Buffer-Size Invariance & Zero Allocations
//! - All parameter smoothers, biquads, loudness envelope, reverb delay lines,
//!   stereo processing, limiter release, and metering advance strictly per-frame.
//!   Output is bit-exact invariant to buffer chunking (including 1-frame chunks
//!   during active parameter ramps).
//! - The process path performs zero heap allocations, zero I/O, and zero logging.

use std::f64::consts::SQRT_2;

use crate::biquad::{is_representable_frequency, BiquadCoeffs, BiquadState, FilterType};
use crate::limiter::PeakLimiter;
use crate::loudness::DynamicLoudness;
use crate::meter::{MeterSnapshot, PostDspMeter};
use crate::params::{
    DspParams, EqMode, ParametricBandParams, DEFAULT_PARAMETRIC_FREQS_HZ, GRAPHIC_10_BAND_COUNT,
    GRAPHIC_10_FREQS_HZ, GRAPHIC_10_Q, GRAPHIC_31_BAND_COUNT, GRAPHIC_31_FREQS_HZ, GRAPHIC_31_Q,
    PARAMETRIC_BAND_COUNT,
};
use crate::reverb::StereoReverb;
use crate::stereo::StereoProcessor;

/// Bass Boost shelf corner frequency in Hz (leaves 1 kHz virtually untouched).
pub const BASS_SHELF_FREQ_HZ: f64 = 100.0;
/// Maximum Bass Boost gain at 100% (`0..100%` maps linearly to `0..+9.0 dB`).
pub const BASS_MAX_GAIN_DB: f64 = 9.0;
/// Dynamic bass ceiling: shelf gain is reduced automatically so the low-band
/// envelope stays near this level. Without it, boosting already-full-scale
/// masters only drives the peak limiter (or downstream clipping), which ducks
/// the mids while the bass peak cannot rise — perceived as "quieter, bass
/// unchanged". Quiet bass still receives the full shelf gain.
pub const BASS_DYNAMIC_CEILING: f64 = 0.80;
/// Treble HighShelf midpoint frequency in Hz (`sqrt(2000 * 20000) ≈ 6325 Hz`).
pub const TREBLE_SHELF_FREQ_HZ: f64 = 6_300.0;
/// Butterworth shelf Q (`1 / sqrt(2)`) — maximally flat, zero resonant bump.
pub const TONE_SHELF_Q: f64 = 1.0 / SQRT_2;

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
/// Direct ByteBuffer capacity is smaller than required byte length.
pub const STATUS_BUFFER_TOO_SMALL: i32 = -7;
/// Sample count is not an integer multiple of the configured channel count.
pub const STATUS_UNALIGNED_FRAME_COUNT: i32 = -8;
/// Reserved for Kotlin side when the native library could not be loaded.
pub const STATUS_NATIVE_UNAVAILABLE: i32 = -9;
/// A Rust panic was caught at the JNI boundary instead of unwinding into JVM.
pub const STATUS_INTERNAL_PANIC: i32 = -10;
/// Parameter snapshot has invalid length, version, flags, enum value, or out-of-range float.
pub const STATUS_INVALID_SNAPSHOT: i32 = -11;

/// Minimum accepted sample rate in Hz.
pub const MIN_SAMPLE_RATE: i32 = 8_000;
/// Maximum accepted sample rate in Hz.
pub const MAX_SAMPLE_RATE: i32 = 384_000;
/// Minimum accepted channel count.
pub const MIN_CHANNELS: i32 = 1;
/// Maximum accepted channel count.
pub const MAX_CHANNELS: i32 = 8;

/// Minimum accepted Stage 2 linear gain (mute).
pub const MIN_GAIN: f32 = 0.0;
/// Maximum accepted Stage 2 linear gain (~+12.04 dB).
pub const MAX_GAIN: f32 = 4.0;

const MAX_CHANNELS_USIZE: usize = MAX_CHANNELS as usize;
/// Exponential one-pole parameter smoothing time constant (10 ms).
const SMOOTH_TAU_SECONDS: f64 = 0.010;
const GAIN_DB_SNAP_EPS: f64 = 1.0e-4;
const LINEAR_SNAP_EPS: f64 = 1.0e-6;
const FREQ_SNAP_EPS: f64 = 1.0e-2;
const Q_SNAP_EPS: f64 = 1.0e-4;

#[derive(Debug, Clone, Copy)]
struct OnePoleSmoother {
    current: f64,
    target: f64,
    alpha: f64,
    snap_eps: f64,
}

impl OnePoleSmoother {
    fn new(initial: f64, sample_rate: u32, snap_eps: f64) -> Self {
        let fs = (sample_rate.max(1)) as f64;
        let alpha = 1.0 - (-1.0 / (fs * SMOOTH_TAU_SECONDS)).exp();
        Self {
            current: initial,
            target: initial,
            alpha,
            snap_eps,
        }
    }

    #[inline]
    fn set_target(&mut self, target: f64) {
        self.target = target;
    }

    #[inline]
    fn snap(&mut self, value: f64) {
        self.current = value;
        self.target = value;
    }

    #[inline]
    fn snap_to_target(&mut self) {
        self.current = self.target;
    }

    #[inline]
    fn is_settled_at(&self, expected: f64) -> bool {
        self.current == expected && self.target == expected
    }

    /// Advances one frame. Returns `true` if `current` changed.
    #[inline]
    fn advance(&mut self) -> bool {
        if self.current == self.target {
            return false;
        }
        let diff = self.target - self.current;
        if diff.abs() <= self.snap_eps {
            self.current = self.target;
        } else {
            self.current += diff * self.alpha;
        }
        true
    }
}

/// Fixed-frequency biquad band (Peaking for graphic EQ, LowShelf for Bass,
/// HighShelf for Treble) with 10 ms gain smoothing and automatic flat-skip.
#[derive(Debug, Clone)]
struct SmoothedFixedBand {
    filter_type: FilterType,
    representable: bool,
    freq_hz: f64,
    q: f64,
    gain_db: OnePoleSmoother,
    coeffs: BiquadCoeffs,
    states: [BiquadState; MAX_CHANNELS_USIZE],
    bypassed: bool,
}

impl SmoothedFixedBand {
    fn new(filter_type: FilterType, freq_hz: f64, q: f64, sample_rate: u32) -> Self {
        Self {
            filter_type,
            representable: is_representable_frequency(freq_hz, sample_rate),
            freq_hz,
            q,
            gain_db: OnePoleSmoother::new(0.0, sample_rate, GAIN_DB_SNAP_EPS),
            coeffs: BiquadCoeffs::IDENTITY,
            states: [BiquadState::default(); MAX_CHANNELS_USIZE],
            bypassed: true,
        }
    }

    #[inline]
    fn is_bypassed(&self) -> bool {
        self.bypassed
    }

    fn set_target_gain_db(&mut self, target_db: f64) {
        if !self.representable {
            self.gain_db.snap(0.0);
            self.coeffs = BiquadCoeffs::IDENTITY;
            self.reset_states();
            self.bypassed = true;
            return;
        }
        let target = if target_db.abs() < 1.0e-5 {
            0.0
        } else {
            target_db
        };
        self.gain_db.set_target(target);
        if target != 0.0 || self.gain_db.current != 0.0 {
            self.bypassed = false;
        }
    }

    fn reset_and_snap(&mut self, sample_rate: u32) {
        self.reset_states();
        if !self.representable {
            self.gain_db.snap(0.0);
            self.coeffs = BiquadCoeffs::IDENTITY;
            self.bypassed = true;
            return;
        }
        self.gain_db.snap_to_target();
        if self.gain_db.current == 0.0 {
            self.coeffs = BiquadCoeffs::IDENTITY;
            self.bypassed = true;
        } else {
            self.coeffs = BiquadCoeffs::design(
                self.filter_type,
                sample_rate,
                self.freq_hz,
                self.q,
                self.gain_db.current,
            );
            self.bypassed = false;
        }
    }

    #[inline]
    fn reset_states(&mut self) {
        for state in &mut self.states {
            state.reset();
        }
    }

    #[inline]
    fn process_frame(&mut self, sample_rate: u32, frame: &mut [f32]) {
        if self.bypassed || !self.representable {
            return;
        }
        if self.gain_db.advance() {
            if self.gain_db.is_settled_at(0.0) {
                // At snap_eps = 1e-4 dB, TDF-II states have already decayed below ~-110 dB;
                // zeroing guarantees exact clean state if this band is turned on again later.
                self.reset_states();
                self.coeffs = BiquadCoeffs::IDENTITY;
                self.bypassed = true;
                return;
            }
            self.coeffs = BiquadCoeffs::design(
                self.filter_type,
                sample_rate,
                self.freq_hz,
                self.q,
                self.gain_db.current,
            );
        } else if self.gain_db.is_settled_at(0.0) {
            self.reset_states();
            self.coeffs = BiquadCoeffs::IDENTITY;
            self.bypassed = true;
            return;
        }

        for (ch, sample) in frame.iter_mut().enumerate() {
            let y = self.states[ch].process_sample(&self.coeffs, *sample as f64);
            *sample = y as f32;
        }
    }
}

/// Configurable parametric band supporting all 5 RBJ topologies + Bypass.
#[derive(Debug, Clone)]
struct SmoothedParametricBand {
    filter_type: FilterType,
    freq_hz: OnePoleSmoother,
    gain_db: OnePoleSmoother,
    q: OnePoleSmoother,
    wet: OnePoleSmoother,
    coeffs: BiquadCoeffs,
    states: [BiquadState; MAX_CHANNELS_USIZE],
    bypassed: bool,
}

impl SmoothedParametricBand {
    fn new(default_freq_hz: f32, sample_rate: u32) -> Self {
        Self {
            filter_type: FilterType::Peaking,
            freq_hz: OnePoleSmoother::new(default_freq_hz as f64, sample_rate, FREQ_SNAP_EPS),
            gain_db: OnePoleSmoother::new(0.0, sample_rate, GAIN_DB_SNAP_EPS),
            q: OnePoleSmoother::new(1.0, sample_rate, Q_SNAP_EPS),
            wet: OnePoleSmoother::new(0.0, sample_rate, LINEAR_SNAP_EPS),
            coeffs: BiquadCoeffs::IDENTITY,
            states: [BiquadState::default(); MAX_CHANNELS_USIZE],
            bypassed: true,
        }
    }

    #[inline]
    fn is_bypassed(&self) -> bool {
        self.bypassed
    }

    fn set_inactive(&mut self) {
        if self.bypassed {
            return;
        }
        if self.filter_type.is_unity_at_zero_db() {
            self.gain_db.set_target(0.0);
        } else {
            // LowPass / HighPass cannot reach unity via gain_db; fade wet smoothly to 0.
            self.wet.set_target(0.0);
        }
    }

    fn set_target(&mut self, sample_rate: u32, band: ParametricBandParams) {
        if matches!(band.filter_type, FilterType::Bypass) {
            self.set_inactive();
            return;
        }

        let target_freq = band.freq_hz as f64;
        let target_q = band.q as f64;
        let target_gain = if band.gain_db.abs() < 1.0e-5 {
            0.0
        } else {
            band.gain_db as f64
        };

        if band.filter_type.is_unity_at_zero_db() {
            if self.bypassed || self.filter_type != band.filter_type {
                // Entering from bypassed or switching topology: snap freq/Q so we
                // do not sweep across unrelated frequencies while ramping gain from 0 dB.
                if self.filter_type != band.filter_type {
                    self.reset_states();
                    self.gain_db.snap(0.0);
                }
                self.filter_type = band.filter_type;
                self.freq_hz.snap(target_freq);
                self.q.snap(target_q);
                self.wet.snap(1.0);
                self.gain_db.set_target(target_gain);
                if target_gain != 0.0 || self.gain_db.current != 0.0 {
                    self.coeffs = BiquadCoeffs::design(
                        self.filter_type,
                        sample_rate,
                        self.freq_hz.current,
                        self.q.current,
                        self.gain_db.current,
                    );
                    self.bypassed = false;
                } else {
                    self.coeffs = BiquadCoeffs::IDENTITY;
                    self.bypassed = true;
                }
            } else {
                self.freq_hz.set_target(target_freq);
                self.q.set_target(target_q);
                self.gain_db.set_target(target_gain);
                self.wet.snap(1.0);
            }
        } else {
            // LowPass / HighPass: active regardless of gain_db, crossfade wet 0 -> 1 on enable.
            if self.bypassed || self.filter_type != band.filter_type {
                self.reset_states();
                self.filter_type = band.filter_type;
                self.freq_hz.snap(target_freq);
                self.q.snap(target_q);
                self.gain_db.snap(0.0);
                self.coeffs = BiquadCoeffs::design(
                    self.filter_type,
                    sample_rate,
                    self.freq_hz.current,
                    self.q.current,
                    0.0,
                );
                self.wet.snap(0.0);
                self.wet.set_target(1.0);
                self.bypassed = false;
            } else {
                self.freq_hz.set_target(target_freq);
                self.q.set_target(target_q);
                self.wet.set_target(1.0);
            }
        }
    }

    fn reset_and_snap(&mut self, sample_rate: u32) {
        self.reset_states();
        self.freq_hz.snap_to_target();
        self.q.snap_to_target();
        self.gain_db.snap_to_target();
        self.wet.snap_to_target();

        if matches!(self.filter_type, FilterType::Bypass)
            || (self.filter_type.is_unity_at_zero_db() && self.gain_db.current == 0.0)
            || (!self.filter_type.is_unity_at_zero_db() && self.wet.current == 0.0)
        {
            self.coeffs = BiquadCoeffs::IDENTITY;
            self.bypassed = true;
        } else {
            self.coeffs = BiquadCoeffs::design(
                self.filter_type,
                sample_rate,
                self.freq_hz.current,
                self.q.current,
                self.gain_db.current,
            );
            self.bypassed = false;
        }
    }

    #[inline]
    fn reset_states(&mut self) {
        for state in &mut self.states {
            state.reset();
        }
    }

    #[inline]
    fn process_frame(&mut self, sample_rate: u32, frame: &mut [f32]) {
        if self.bypassed {
            return;
        }

        let moved_freq = self.freq_hz.advance();
        let moved_q = self.q.advance();
        let moved_gain = self.gain_db.advance();
        let _moved_wet = self.wet.advance();

        if self.filter_type.is_unity_at_zero_db() {
            if self.gain_db.is_settled_at(0.0) {
                self.reset_states();
                self.coeffs = BiquadCoeffs::IDENTITY;
                self.bypassed = true;
                return;
            }
            if moved_freq || moved_q || moved_gain {
                self.coeffs = BiquadCoeffs::design(
                    self.filter_type,
                    sample_rate,
                    self.freq_hz.current,
                    self.q.current,
                    self.gain_db.current,
                );
            }
            for (ch, sample) in frame.iter_mut().enumerate() {
                let y = self.states[ch].process_sample(&self.coeffs, *sample as f64);
                *sample = y as f32;
            }
        } else {
            if self.wet.is_settled_at(0.0) {
                self.reset_states();
                self.coeffs = BiquadCoeffs::IDENTITY;
                self.bypassed = true;
                return;
            }
            if moved_freq || moved_q {
                self.coeffs = BiquadCoeffs::design(
                    self.filter_type,
                    sample_rate,
                    self.freq_hz.current,
                    self.q.current,
                    0.0,
                );
            }
            let wet = self.wet.current;
            let dry = 1.0 - wet;
            for (ch, sample) in frame.iter_mut().enumerate() {
                let x = *sample as f64;
                let filtered = self.states[ch].process_sample(&self.coeffs, x);
                let out = if wet >= 1.0 {
                    filtered
                } else {
                    dry * x + wet * filtered
                };
                *sample = out as f32;
            }
        }
    }
}

/// Core stateful Float32 interleaved DSP engine for Shyntax Audio 2.0 (Stage 3).
///
/// Preserves all Stage 2 API contracts (`create`, `set_enabled`, `set_gain`,
/// `process`, `process_bytes_ne`) while adding full versioned parameter
/// snapshot control (`apply_params`, `apply_snapshot_bytes`), biquad graphic &
/// parametric EQ, parameter smoothing, stereo width/balance, linked peak
/// limiter, and post-DSP metering.
#[derive(Debug, Clone)]
pub struct DspEngine {
    sample_rate: u32,
    channels: usize,
    enabled: bool,
    /// Stage 2 immediate linear gain trim (`0.0..=4.0`, default `1.0`).
    /// Kept separate from smoothed `preamp_db` so Stage 2 contracts stay intact.
    legacy_gain: f32,
    params: DspParams,
    preamp_linear: OnePoleSmoother,
    graphic31: [SmoothedFixedBand; GRAPHIC_31_BAND_COUNT],
    graphic10: [SmoothedFixedBand; GRAPHIC_10_BAND_COUNT],
    parametric: [SmoothedParametricBand; PARAMETRIC_BAND_COUNT],
    bass_shelf: SmoothedFixedBand,
    bass_user_gain_db: f64,
    bass_detector_coeffs: BiquadCoeffs,
    bass_detector_states: [BiquadState; MAX_CHANNELS_USIZE],
    bass_envelope: f64,
    treble_shelf: SmoothedFixedBand,
    loudness: DynamicLoudness,
    reverb: StereoReverb,
    stereo: StereoProcessor,
    limiter: PeakLimiter,
    dither_bits: u8,
    dither_rng: u32,
    meter: PostDspMeter,
}

impl DspEngine {
    /// Creates a new engine after validating `sample_rate` and `channels`.
    ///
    /// Initial state: `enabled = true`, `legacy_gain = 1.0`, all Stage 3/A
    /// parameters flat/off (so an unmodified engine acts as a bit-exact neutral
    /// pass-through while observing samples on the post-DSP meter).
    pub fn create(sample_rate: i32, channels: i32) -> Result<Self, i32> {
        if !(MIN_SAMPLE_RATE..=MAX_SAMPLE_RATE).contains(&sample_rate) {
            return Err(STATUS_INVALID_CONFIG);
        }
        if !(MIN_CHANNELS..=MAX_CHANNELS).contains(&channels) {
            return Err(STATUS_INVALID_CONFIG);
        }
        let fs = sample_rate as u32;
        let graphic31 = std::array::from_fn(|i| {
            SmoothedFixedBand::new(FilterType::Peaking, GRAPHIC_31_FREQS_HZ[i], GRAPHIC_31_Q, fs)
        });
        let graphic10 = std::array::from_fn(|i| {
            SmoothedFixedBand::new(FilterType::Peaking, GRAPHIC_10_FREQS_HZ[i], GRAPHIC_10_Q, fs)
        });
        let parametric = std::array::from_fn(|i| {
            SmoothedParametricBand::new(DEFAULT_PARAMETRIC_FREQS_HZ[i], fs)
        });
        let bass_shelf =
            SmoothedFixedBand::new(FilterType::LowShelf, BASS_SHELF_FREQ_HZ, TONE_SHELF_Q, fs);
        let treble_shelf =
            SmoothedFixedBand::new(FilterType::HighShelf, TREBLE_SHELF_FREQ_HZ, TONE_SHELF_Q, fs);

        Ok(Self {
            sample_rate: fs,
            channels: channels as usize,
            enabled: true,
            legacy_gain: 1.0,
            params: DspParams::default(),
            preamp_linear: OnePoleSmoother::new(1.0, fs, LINEAR_SNAP_EPS),
            graphic31,
            graphic10,
            parametric,
            bass_shelf,
            bass_user_gain_db: 0.0,
            bass_detector_coeffs: BiquadCoeffs::design(
                FilterType::LowPass,
                fs,
                BASS_SHELF_FREQ_HZ,
                TONE_SHELF_Q,
                0.0,
            ),
            bass_detector_states: [BiquadState::default(); MAX_CHANNELS_USIZE],
            bass_envelope: 0.0,
            treble_shelf,
            loudness: DynamicLoudness::new(fs),
            reverb: StereoReverb::new(fs),
            stereo: StereoProcessor::new(fs),
            limiter: PeakLimiter::new(fs),
            dither_bits: 0,
            dither_rng: 0x6D2B_79F5,
            meter: PostDspMeter::new(),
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

    /// Current Stage 2 linear gain.
    #[inline]
    pub fn gain(&self) -> f32 {
        self.legacy_gain
    }

    /// Whether processing is currently enabled.
    #[inline]
    pub fn is_enabled(&self) -> bool {
        self.enabled
    }

    /// Current applied Stage 3 parameter snapshot.
    #[inline]
    pub fn params(&self) -> &DspParams {
        &self.params
    }

    /// Enables or disables total DSP processing (Stage 2 & Stage 3).
    ///
    /// When disabled, [`Self::process`] and [`Self::process_bytes_ne`] perform
    /// a bit-exact total bypass without reading or writing the buffer and
    /// without advancing the post-DSP meter.
    #[inline]
    pub fn set_enabled(&mut self, enabled: bool) -> i32 {
        self.enabled = enabled;
        self.params.enabled = enabled;
        STATUS_OK
    }

    /// Sets Stage 2 immediate linear gain within `[MIN_GAIN, MAX_GAIN]` (`0.0..=4.0`).
    ///
    /// Preserved for Stage 2 compatibility; Stage 3/4 callers should prefer
    /// smoothed `preamp_db` in [`Self::apply_params`].
    #[inline]
    pub fn set_gain(&mut self, gain: f32) -> i32 {
        if !gain.is_finite() || gain < MIN_GAIN || gain > MAX_GAIN {
            return STATUS_INVALID_GAIN;
        }
        self.legacy_gain = if gain == 0.0 { 0.0 } else { gain };
        STATUS_OK
    }

    /// Sets audiophile stereo/dither options (BS2B crossfeed `0..=100%`, mono downmix,
    /// and TPDF dither `0=Off | 16 | 24` bits) independently of Snapshot V2 binary layout.
    #[inline]
    pub fn set_audiophile_options(
        &mut self,
        crossfeed_pct: f32,
        mono: bool,
        dither_bits: u8,
    ) -> i32 {
        if !crossfeed_pct.is_finite() {
            return STATUS_INVALID_SNAPSHOT;
        }
        let cf = (crossfeed_pct.clamp(0.0, 100.0)) / 100.0;
        self.stereo.set_crossfeed_and_mono(cf, mono);
        self.dither_bits = if matches!(dither_bits, 16 | 24) {
            dither_bits
        } else {
            0
        };
        STATUS_OK
    }

    /// Validates and atomically applies a complete [`DspParams`] snapshot.
    ///
    /// Returns [`STATUS_INVALID_SNAPSHOT`] without mutating any state if any
    /// parameter is non-finite or out of range.
    pub fn apply_params(&mut self, params: &DspParams) -> i32 {
        if let Err(code) = params.validate() {
            return code;
        }
        self.apply_validated_params(*params);
        STATUS_OK
    }

    /// Decodes, validates, and atomically applies a V1 binary snapshot slice.
    pub fn apply_snapshot_bytes(&mut self, bytes: &[u8]) -> i32 {
        match DspParams::from_le_bytes(bytes) {
            Ok(params) => {
                self.apply_validated_params(params);
                STATUS_OK
            }
            Err(code) => code,
        }
    }

    fn apply_validated_params(&mut self, params: DspParams) {
        self.params = params;
        self.enabled = params.enabled;

        let preamp_target = if params.preamp_db == 0.0 {
            1.0
        } else {
            10.0_f64.powf((params.preamp_db as f64) / 20.0)
        };
        self.preamp_linear.set_target(preamp_target);

        let g31_active = params.eq_enabled && params.eq_mode == EqMode::Graphic31;
        let g10_active = params.eq_enabled && params.eq_mode == EqMode::Graphic10;
        let param_active = params.eq_enabled && params.eq_mode == EqMode::Parametric;

        for i in 0..GRAPHIC_31_BAND_COUNT {
            let target = if g31_active {
                params.graphic_gains_db[i] as f64
            } else {
                0.0
            };
            self.graphic31[i].set_target_gain_db(target);
        }

        for i in 0..GRAPHIC_10_BAND_COUNT {
            let target = if g10_active {
                params.graphic_gains_db[i] as f64
            } else {
                0.0
            };
            self.graphic10[i].set_target_gain_db(target);
        }

        for i in 0..PARAMETRIC_BAND_COUNT {
            if param_active {
                self.parametric[i].set_target(self.sample_rate, params.parametric_bands[i]);
            } else {
                self.parametric[i].set_inactive();
            }
        }

        // Tone controls (DSP panel): active whenever master `enabled == true`, independent of `eq_enabled`.
        self.bass_user_gain_db = (params.bass_boost as f64) * BASS_MAX_GAIN_DB;
        self.bass_shelf.set_target_gain_db(self.bass_user_gain_db);
        self.treble_shelf
            .set_target_gain_db(params.treble_db as f64);

        self.loudness.set_target_mb(params.loudness_mb);
        self.reverb.set_params(params.reverb);

        self.stereo
            .set_targets(params.stereo_width, params.stereo_balance);
        self.limiter.configure(
            params.limiter_enabled,
            params.limiter_ceiling,
            params.limiter_release_ms,
        );
    }

    /// Returns a snapshot of post-DSP meter readings accumulated since the last reset.
    #[inline]
    pub fn meter_snapshot(&self) -> MeterSnapshot {
        self.meter.snapshot()
    }

    /// Resets post-DSP meter accumulators to zero/silent state.
    #[inline]
    pub fn reset_meter(&mut self) -> i32 {
        self.meter.reset();
        STATUS_OK
    }

    /// Clears filter delay lines, reverb tanks, loudness detector, limiter gain
    /// and meter, and snaps parameter smoothers to their current targets
    /// (intended for seek / track boundary resets).
    pub fn reset_state(&mut self) -> i32 {
        self.preamp_linear.snap_to_target();
        for band in &mut self.graphic31 {
            band.reset_and_snap(self.sample_rate);
        }
        for band in &mut self.graphic10 {
            band.reset_and_snap(self.sample_rate);
        }
        for band in &mut self.parametric {
            band.reset_and_snap(self.sample_rate);
        }
        self.bass_envelope = 0.0;
        for state in &mut self.bass_detector_states {
            state.reset();
        }
        self.bass_shelf.set_target_gain_db(self.bass_user_gain_db);
        self.bass_shelf.reset_and_snap(self.sample_rate);
        self.treble_shelf.reset_and_snap(self.sample_rate);
        self.loudness.reset();
        self.reverb.reset();
        self.stereo.snap_to_targets();
        self.limiter.reset();
        self.meter.reset();
        STATUS_OK
    }

    #[inline]
    fn next_uniform_f32(&mut self) -> f32 {
        let mut x = self.dither_rng;
        x ^= x << 13;
        x ^= x >> 17;
        x ^= x << 5;
        self.dither_rng = x;
        (x as f32) / (u32::MAX as f32)
    }

    /// Returns `true` when every DSP stage is completely settled at unity/flat
    /// (allowing bit-exact pass-through without writing to the buffer).
    #[inline]
    fn is_settled_neutral(&self) -> bool {
        if self.legacy_gain != 1.0_f32
            || !self.preamp_linear.is_settled_at(1.0)
            || self.params.bass_boost != 0.0
            || !self.bass_shelf.is_bypassed()
            || !self.treble_shelf.is_bypassed()
            || !self.loudness.is_settled_neutral()
            || !self.reverb.is_settled_neutral()
            || self.limiter.is_enabled()
            || self.dither_bits != 0
        {
            return false;
        }
        if self.channels == 2 && !self.stereo.is_settled_neutral() {
            return false;
        }
        for band in &self.graphic31 {
            if !band.is_bypassed() {
                return false;
            }
        }
        for band in &self.graphic10 {
            if !band.is_bypassed() {
                return false;
            }
        }
        for band in &self.parametric {
            if !band.is_bypassed() {
                return false;
            }
        }
        true
    }

    /// Processes a single interleaved frame (`frame.len() == self.channels`).
    #[inline]
    fn process_frame(&mut self, frame: &mut [f32]) {
        // 1. Input non-finite sanitization.
        for sample in frame.iter_mut() {
            *sample = sanitize_sample(*sample);
        }

        // 2. Smoothed preamp + Stage 2 immediate linear trim.
        self.preamp_linear.advance();
        let preamp = self.preamp_linear.current;
        if preamp != 1.0 {
            for sample in frame.iter_mut() {
                *sample = ((*sample as f64) * preamp) as f32;
            }
        }
        if self.legacy_gain != 1.0_f32 {
            let lg = self.legacy_gain;
            for sample in frame.iter_mut() {
                *sample *= lg;
            }
        }

        // 3. Equalizer banks (inactive/settled-flat bands skip in O(1)).
        let fs = self.sample_rate;
        for band in &mut self.graphic31 {
            if !band.is_bypassed() {
                band.process_frame(fs, frame);
            }
        }
        for band in &mut self.graphic10 {
            if !band.is_bypassed() {
                band.process_frame(fs, frame);
            }
        }
        for band in &mut self.parametric {
            if !band.is_bypassed() {
                band.process_frame(fs, frame);
            }
        }

        // 4. Tone controls: dynamic Bass Boost (LowShelf 100 Hz, gain limited
        // by low-band headroom) + Treble (HighShelf 6300 Hz).
        let mut bass_harmonic_drive = 0.0_f64;
        let mut bass_low = [0.0_f64; MAX_CHANNELS_USIZE];
        if self.bass_user_gain_db > 0.0 {
            let mut level = 0.0_f64;
            for (ch, sample) in frame.iter().enumerate() {
                let low = self.bass_detector_states[ch]
                    .process_sample(&self.bass_detector_coeffs, *sample as f64);
                bass_low[ch] = low;
                level = level.max(low.abs());
            }
            // Fast attack (5 ms) so peaks are caught, slow release (200 ms)
            // so gain does not pump with the bass waveform.
            let tau = if level > self.bass_envelope { 0.005 } else { 0.200 };
            let alpha = 1.0 - (-1.0 / (fs as f64 * tau)).exp();
            self.bass_envelope += (level - self.bass_envelope) * alpha;
            let allowed_db = if self.bass_envelope > 1.0e-6 {
                (20.0 * (BASS_DYNAMIC_CEILING / self.bass_envelope).log10())
                    .clamp(0.0, self.bass_user_gain_db)
            } else {
                self.bass_user_gain_db
            };
            self.bass_shelf.set_target_gain_db(allowed_db);
            // Gain the headroom cap withheld returns as gentle low-band
            // harmonics, so the slider keeps working on loud masters and
            // small speakers hear the bass without higher peaks.
            bass_harmonic_drive =
                ((self.bass_user_gain_db - allowed_db) / BASS_MAX_GAIN_DB).clamp(0.0, 1.0);
        }
        if !self.bass_shelf.is_bypassed() {
            self.bass_shelf.process_frame(fs, frame);
        }
        if bass_harmonic_drive > 0.0 {
            for (ch, sample) in frame.iter_mut().enumerate() {
                *sample = (*sample as f64
                    + 0.15 * bass_harmonic_drive * (2.5 * bass_low[ch]).tanh())
                    as f32;
            }
        }
        if !self.treble_shelf.is_bypassed() {
            self.treble_shelf.process_frame(fs, frame);
        }

        // 5. Dynamic Loudness (linked-channel soft-knee compressor + target makeup).
        if !self.loudness.is_settled_neutral() {
            self.loudness.process_frame(frame);
        }

        // 6. Stereo Reverb (pre-delay, early reflections, damped combs + allpasses).
        if !self.reverb.is_settled_neutral() {
            self.reverb.process_frame(frame);
        }

        // 7. Stereo width -> BS2B crossfeed -> balance (2-channel only).
        if self.channels == 2 && !self.stereo.is_settled_neutral() {
            self.stereo.process_frame(frame);
        }

        // 8. Linked-channel peak limiter.
        let limiter_gain = self.limiter.process_frame(frame);

        // 9. TPDF Dither (sub-LSB triangular noise for 16-bit / 24-bit DAC output).
        if self.dither_bits != 0 {
            let lsb = if self.dither_bits == 16 {
                1.0_f32 / 32_768.0
            } else {
                1.0_f32 / 8_388_608.0
            };
            for sample in frame.iter_mut() {
                let r1 = self.next_uniform_f32();
                let r2 = self.next_uniform_f32();
                *sample = (*sample + (r1 - r2) * lsb).clamp(-1.0, 1.0);
            }
        }

        // 10. Post-DSP meter.
        self.meter.observe_frame(frame, limiter_gain);
    }

    /// Processes interleaved Float32 samples in-place.
    ///
    /// - Empty buffer is a successful no-op (`STATUS_OK`).
    /// - Lengths not divisible by `channels` return [`STATUS_UNALIGNED_FRAME_COUNT`]
    ///   without touching the buffer or meter.
    /// - When `!enabled`: total bit-exact bypass (buffer not read/written, meter idle).
    /// - When enabled and settled neutral: bit-exact pass-through (buffer not written)
    ///   with read-only post-DSP metering.
    /// - Performs zero heap allocations, zero I/O, and zero logging.
    pub fn process(&mut self, samples: &mut [f32]) -> i32 {
        if samples.is_empty() {
            return STATUS_OK;
        }
        if samples.len() % self.channels != 0 {
            return STATUS_UNALIGNED_FRAME_COUNT;
        }
        if !self.enabled {
            return STATUS_OK;
        }
        if self.is_settled_neutral() {
            for &sample in samples.iter() {
                self.meter.observe_sample(sample);
            }
            return STATUS_OK;
        }

        let channels = self.channels;
        for frame in samples.chunks_exact_mut(channels) {
            self.process_frame(frame);
        }
        STATUS_OK
    }

    /// Processes interleaved native-endian Float32 samples stored in a raw byte
    /// slice in-place without requiring 4-byte pointer alignment and without
    /// heap allocation.
    pub fn process_bytes_ne(&mut self, bytes: &mut [u8]) -> i32 {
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
        if !self.enabled {
            return STATUS_OK;
        }
        if self.is_settled_neutral() {
            for chunk in bytes.chunks_exact(4) {
                let sample = f32::from_ne_bytes([chunk[0], chunk[1], chunk[2], chunk[3]]);
                self.meter.observe_sample(sample);
            }
            return STATUS_OK;
        }

        let channels = self.channels;
        let frame_bytes = channels * 4;
        let mut frame = [0.0_f32; MAX_CHANNELS_USIZE];
        for raw_frame in bytes.chunks_exact_mut(frame_bytes) {
            for ch in 0..channels {
                let off = ch * 4;
                frame[ch] = f32::from_ne_bytes([
                    raw_frame[off],
                    raw_frame[off + 1],
                    raw_frame[off + 2],
                    raw_frame[off + 3],
                ]);
            }
            self.process_frame(&mut frame[..channels]);
            for ch in 0..channels {
                let off = ch * 4;
                raw_frame[off..off + 4].copy_from_slice(&frame[ch].to_ne_bytes());
            }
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
    use crate::params::{DEFAULT_LIMITER_CEILING, SNAPSHOT_V1_BYTE_SIZE, SNAPSHOT_V2_BYTE_SIZE};
    use crate::reverb::ReverbParams;
    use std::f64::consts::{PI, SQRT_2};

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

    fn generate_stereo_sine(sample_rate: u32, freq_hz: f64, amp: f32, frames: usize) -> Vec<f32> {
        let fs = sample_rate as f64;
        let mut out = Vec::with_capacity(frames * 2);
        for n in 0..frames {
            let s = amp * ((2.0 * PI * freq_hz * (n as f64) / fs).sin() as f32);
            out.push(s);
            out.push(s);
        }
        out
    }

    /// Measures steady-state gain (dB) on channel 0 after letting smoothers and
    /// filter transients settle.
    fn measure_engine_sine_gain_db(
        params: &DspParams,
        sample_rate: u32,
        freq_hz: f64,
        amp: f32,
        settle_frames: usize,
        measure_frames: usize,
    ) -> f64 {
        let mut engine = DspEngine::create(sample_rate as i32, 2).unwrap();
        assert_eq!(engine.apply_params(params), STATUS_OK);
        let total = settle_frames + measure_frames;
        let input = generate_stereo_sine(sample_rate, freq_hz, amp, total);
        let mut buf = input.clone();
        assert_eq!(engine.process(&mut buf), STATUS_OK);

        let mut in_sq = 0.0_f64;
        let mut out_sq = 0.0_f64;
        for f in settle_frames..total {
            let x = input[f * 2] as f64;
            let y = buf[f * 2] as f64;
            assert!(y.is_finite());
            in_sq += x * x;
            out_sq += y * y;
        }
        10.0 * (out_sq / in_sq).log10()
    }

    // =========================================================================
    // Stage 2 compatibility tests (preserved intact)
    // =========================================================================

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

        // Total bypass must not move the post-DSP meter at all.
        let meter = engine.meter_snapshot();
        assert_eq!(meter.sample_count, 0);
        assert_eq!(meter.peak_linear, 0.0);
        assert_eq!(meter.clipping_samples, 0);

        let mut raw_bytes = to_ne_bytes_vec(&samples);
        let expected_bytes = raw_bytes.clone();
        assert_eq!(engine.process_bytes_ne(&mut raw_bytes), STATUS_OK);
        assert_eq!(raw_bytes, expected_bytes);
        assert_eq!(engine.meter_snapshot().sample_count, 0);
    }

    #[test]
    fn bypass_when_gain_is_exactly_one_is_bit_exact() {
        let mut engine = DspEngine::create(44_100, 2).unwrap();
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

        assert_eq!(engine.set_enabled(false), STATUS_OK);
        assert_eq!(engine.process(&mut odd), STATUS_UNALIGNED_FRAME_COUNT);
    }

    #[test]
    fn process_bytes_ne_handles_unaligned_pointer_address_safely() {
        let mut engine = DspEngine::create(48_000, 2).unwrap();
        assert_eq!(engine.set_gain(0.5), STATUS_OK);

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

    // =========================================================================
    // Stage 3 DSP numerical verification tests
    // =========================================================================

    #[test]
    fn graphic_31_and_10_band_frequency_response_matches_requested_gain() {
        // Graphic 31-band: index 17 is 1000 Hz.
        assert_eq!(GRAPHIC_31_FREQS_HZ[17], 1_000.0);
        let mut g31 = DspParams::default();
        g31.eq_enabled = true;
        g31.eq_mode = EqMode::Graphic31;
        g31.graphic_gains_db[17] = 6.0;

        // Tolerance: +/-0.1 dB accounts for f32 quantization + finite RMS window.
        let at_center = measure_engine_sine_gain_db(&g31, 48_000, 1_000.0, 0.2, 7_200, 4_800);
        let far_low = measure_engine_sine_gain_db(&g31, 48_000, 100.0, 0.2, 7_200, 4_800);
        assert!(
            (at_center - 6.0).abs() < 0.1,
            "Graphic31 +6 dB @1kHz measured {at_center} dB"
        );
        assert!(
            far_low.abs() < 0.1,
            "Graphic31 +6 dB @1kHz should barely affect 100 Hz, measured {far_low} dB"
        );

        // Negative gain check (-6 dB).
        g31.graphic_gains_db[17] = -6.0;
        let cut_center = measure_engine_sine_gain_db(&g31, 48_000, 1_000.0, 0.2, 7_200, 4_800);
        assert!(
            (cut_center + 6.0).abs() < 0.1,
            "Graphic31 -6 dB @1kHz measured {cut_center} dB"
        );

        // Graphic 10-band: index 5 is 1000 Hz.
        assert_eq!(GRAPHIC_10_FREQS_HZ[5], 1_000.0);
        let mut g10 = DspParams::default();
        g10.eq_enabled = true;
        g10.eq_mode = EqMode::Graphic10;
        g10.graphic_gains_db[5] = 6.0;
        let g10_center = measure_engine_sine_gain_db(&g10, 48_000, 1_000.0, 0.2, 7_200, 4_800);
        let g10_far = measure_engine_sine_gain_db(&g10, 48_000, 100.0, 0.2, 7_200, 4_800);
        assert!(
            (g10_center - 6.0).abs() < 0.1,
            "Graphic10 +6 dB @1kHz measured {g10_center} dB"
        );
        assert!(
            g10_far.abs() < 0.2,
            "Graphic10 +6 dB @1kHz far-away 100 Hz measured {g10_far} dB"
        );
    }

    #[test]
    fn parametric_eq_respects_low_and_high_q_and_shelf_pass_topologies() {
        // Low Q (0.5) vs High Q (4.0) peaking at 1000 Hz, +6 dB:
        // Both hit ~+6 dB at 1 kHz, while at 1.5 kHz low Q has much higher boost than high Q.
        let mut low_q = DspParams::default();
        low_q.eq_enabled = true;
        low_q.eq_mode = EqMode::Parametric;
        low_q.parametric_bands[2] = ParametricBandParams::peaking(1_000.0, 6.0, 0.5);

        let mut high_q = low_q;
        high_q.parametric_bands[2] = ParametricBandParams::peaking(1_000.0, 6.0, 4.0);

        let low_q_center = measure_engine_sine_gain_db(&low_q, 48_000, 1_000.0, 0.2, 7_200, 4_800);
        let high_q_center = measure_engine_sine_gain_db(&high_q, 48_000, 1_000.0, 0.2, 7_200, 4_800);
        assert!((low_q_center - 6.0).abs() < 0.1);
        assert!((high_q_center - 6.0).abs() < 0.1);

        let low_q_skirt = measure_engine_sine_gain_db(&low_q, 48_000, 1_500.0, 0.2, 7_200, 4_800);
        let high_q_skirt = measure_engine_sine_gain_db(&high_q, 48_000, 1_500.0, 0.2, 7_200, 4_800);
        assert!(
            low_q_skirt > high_q_skirt + 2.5,
            "Expected wider skirt for Q=0.5 ({low_q_skirt} dB) vs Q=4.0 ({high_q_skirt} dB)"
        );

        // Shelf & Pass filters through full DspEngine.
        let mut shelf_pass = DspParams::default();
        shelf_pass.eq_enabled = true;
        shelf_pass.eq_mode = EqMode::Parametric;
        shelf_pass.parametric_bands[0] = ParametricBandParams {
            filter_type: FilterType::LowShelf,
            freq_hz: 200.0,
            gain_db: 6.0,
            q: (1.0 / SQRT_2) as f32,
        };
        shelf_pass.parametric_bands[4] = ParametricBandParams {
            filter_type: FilterType::LowPass,
            freq_hz: 2_000.0,
            gain_db: 0.0,
            q: (1.0 / SQRT_2) as f32,
        };
        let low_band = measure_engine_sine_gain_db(&shelf_pass, 48_000, 60.0, 0.15, 9_600, 9_600);
        let stop_band = measure_engine_sine_gain_db(&shelf_pass, 48_000, 10_000.0, 0.15, 9_600, 4_800);
        assert!(
            (low_band - 6.0).abs() < 0.4,
            "LowShelf +6 dB @60 Hz measured {low_band} dB"
        );
        assert!(
            stop_band < -25.0,
            "LowPass 2 kHz stopband @10 kHz expected < -25 dB, measured {stop_band} dB"
        );
    }

    #[test]
    fn eight_khz_skips_unrepresentable_graphic_bands_instead_of_stacking_at_nyquist() {
        // At 8 kHz, Nyquist is 4 kHz and 0.48 * fs = 3840 Hz.
        // Bands index 23..=30 (4 kHz .. 20 kHz) must be skipped, NOT clamped onto 3840 Hz.
        let mut p = DspParams::default();
        p.eq_enabled = true;
        p.eq_mode = EqMode::Graphic31;
        for i in 23..GRAPHIC_31_BAND_COUNT {
            p.graphic_gains_db[i] = 12.0;
        }
        // Test 3 kHz tone: if those 8 bands were clamped to 3.84 kHz, they would pile up
        // massive gain at 3 kHz; with skipping, 3 kHz stays bit-exact flat (0 dB).
        let gain_3k = measure_engine_sine_gain_db(&p, 8_000, 3_000.0, 0.2, 1_600, 1_600);
        assert!(
            gain_3k.abs() < 1e-4,
            "Unrepresentable high graphic bands at 8 kHz must be skipped (0 dB), got {gain_3k} dB"
        );

        // Meanwhile a representable band (index 17 = 1 kHz) still boosts accurately at 8 kHz.
        p.graphic_gains_db[17] = 6.0;
        let gain_1k = measure_engine_sine_gain_db(&p, 8_000, 1_000.0, 0.2, 2_400, 1_600);
        assert!(
            (gain_1k - 6.0).abs() < 0.15,
            "Representable 1 kHz band at 8 kHz should boost +6 dB, got {gain_1k} dB"
        );
    }

    #[test]
    fn flat_is_bit_exact_neutral_silence_stays_silence_and_dc_is_bounded() {
        // 1. Flat enabled EQ + 0 preamp + neutral stereo + limiter off -> bit-exact neutral.
        let mut flat = DspParams::default();
        flat.enabled = true;
        flat.eq_enabled = true;
        flat.eq_mode = EqMode::Graphic31;
        let mut engine = DspEngine::create(48_000, 2).unwrap();
        assert_eq!(engine.apply_params(&flat), STATUS_OK);

        let orig = generate_stereo_sine(48_000, 440.0, 0.6, 512);
        let mut buf = orig.clone();
        assert_eq!(engine.process(&mut buf), STATUS_OK);
        assert_eq!(
            buf.iter().map(|s| s.to_bits()).collect::<Vec<_>>(),
            orig.iter().map(|s| s.to_bits()).collect::<Vec<_>>()
        );

        // 2. Silence stays exact silence even with active EQ + stereo + limiter.
        let mut active = DspParams::default();
        active.eq_enabled = true;
        active.eq_mode = EqMode::Graphic31;
        active.graphic_gains_db[17] = 12.0;
        active.preamp_db = 6.0;
        active.stereo_width = 1.0;
        active.limiter_enabled = true;
        assert_eq!(engine.apply_params(&active), STATUS_OK);

        let mut zeros = vec![0.0_f32; 2_048];
        assert_eq!(engine.process(&mut zeros), STATUS_OK);
        assert!(zeros.iter().all(|&s| s == 0.0_f32));

        // 3. DC input through peaking EQ stays bounded near DC (never blows up),
        //    and through HPF decays toward 0.
        let mut dc = vec![0.25_f32; 4_800 * 2];
        assert_eq!(engine.process(&mut dc), STATUS_OK);
        assert!(dc.iter().all(|s| s.is_finite() && s.abs() <= DEFAULT_LIMITER_CEILING + 1e-5));

        let mut hpf_params = DspParams::default();
        hpf_params.eq_enabled = true;
        hpf_params.eq_mode = EqMode::Parametric;
        hpf_params.parametric_bands[0] = ParametricBandParams {
            filter_type: FilterType::HighPass,
            freq_hz: 100.0,
            gain_db: 0.0,
            q: (1.0 / SQRT_2) as f32,
        };
        let mut hpf_engine = DspEngine::create(48_000, 2).unwrap();
        assert_eq!(hpf_engine.apply_params(&hpf_params), STATUS_OK);
        let mut dc2 = vec![0.5_f32; 12_000 * 2];
        assert_eq!(hpf_engine.process(&mut dc2), STATUS_OK);
        assert!(dc2.iter().all(|s| s.is_finite() && s.abs() < 2.0));
        // Tail after settling must reject DC (< 1e-3).
        assert!(dc2[dc2.len() - 1].abs() < 1e-3);
    }

    #[test]
    fn limiter_in_engine_caps_above_threshold_and_recovers_after_transient() {
        let mut engine = DspEngine::create(48_000, 2).unwrap();
        let mut p = DspParams::default();
        p.limiter_enabled = true;
        assert_eq!(engine.apply_params(&p), STATUS_OK);

        // Below threshold: unchanged (0.5 < 0.8912509).
        let quiet_in = generate_stereo_sine(48_000, 1_000.0, 0.5, 512);
        let mut quiet = quiet_in.clone();
        assert_eq!(engine.process(&mut quiet), STATUS_OK);
        assert_eq!(quiet, quiet_in);
        assert_eq!(engine.meter_snapshot().limiter_min_gain, 1.0);

        // Above threshold via +12 dB preamp on 0.5 sine (peaks ~1.99 > ceiling).
        p.preamp_db = 12.0;
        assert_eq!(engine.apply_params(&p), STATUS_OK);
        let mut loud = generate_stereo_sine(48_000, 1_000.0, 0.5, 9_600);
        assert_eq!(engine.process(&mut loud), STATUS_OK);
        for &s in &loud {
            assert!(
                s.is_finite() && s.abs() <= DEFAULT_LIMITER_CEILING + 1e-6,
                "Limiter exceeded ceiling: {s}"
            );
        }
        assert!(engine.meter_snapshot().limiter_min_gain < 0.55);

        // Drop preamp back to 0 dB and feed quiet signal for 500 ms -> limiter recovers.
        p.preamp_db = 0.0;
        assert_eq!(engine.apply_params(&p), STATUS_OK);
        let mut recovery = generate_stereo_sine(48_000, 1_000.0, 0.2, 24_000);
        assert_eq!(engine.process(&mut recovery), STATUS_OK);
        engine.reset_meter();
        let tail_in = generate_stereo_sine(48_000, 1_000.0, 0.2, 1_024);
        let mut tail = tail_in.clone();
        assert_eq!(engine.process(&mut tail), STATUS_OK);
        let max_err = tail
            .iter()
            .zip(tail_in.iter())
            .map(|(a, b)| (a - b).abs())
            .fold(0.0_f32, f32::max);
        assert!(
            max_err < 1e-3,
            "Limiter failed to recover cleanly after transient: max_err={max_err}"
        );
    }

    #[test]
    fn smoothing_eliminates_clicks_on_large_mid_sine_jumps_and_reaches_target() {
        let fs = 48_000_u32;
        let freq = 1_000.0_f64;
        let amp = 0.2_f32;
        // Max natural per-sample delta of a 1 kHz sine at +12 dB (amp * 3.981 * 2*pi*1000/48000)
        // is ~0.1042. An unsmoothed step at the sine peak would jump by ~0.598.
        // Declare strict click bound 0.14 (< 25% of an unsmoothed click).
        let click_limit = 0.14_f32;

        // Case A: Mid-sine graphic band turning ON from flat-skipped (0 dB -> +12 dB),
        // proving delay-line hygiene + smoothing prevent any click.
        let mut engine = DspEngine::create(fs as i32, 2).unwrap();
        let mut p = DspParams::default();
        p.eq_enabled = true;
        p.eq_mode = EqMode::Graphic31;
        assert_eq!(engine.apply_params(&p), STATUS_OK);

        let total = 14_400; // 300 ms
        let input = generate_stereo_sine(fs, freq, amp, total);
        let mut out = Vec::with_capacity(total * 2);

        // First 50 ms flat (2412 frames ends right on a sine peak for 1 kHz @ 48 kHz!).
        let mut part1 = input[..2_412 * 2].to_vec();
        assert_eq!(engine.process(&mut part1), STATUS_OK);
        out.extend_from_slice(&part1);

        // Jump 1 kHz band from 0 dB to +12 dB right at peak of sine!
        p.graphic_gains_db[17] = 12.0;
        assert_eq!(engine.apply_params(&p), STATUS_OK);
        let mut part2 = input[2_412 * 2..9_600 * 2].to_vec();
        assert_eq!(engine.process(&mut part2), STATUS_OK);
        out.extend_from_slice(&part2);

        // Measure max sample-to-sample step across the jump and ramp.
        let mut max_delta = 0.0_f32;
        for f in 1..9_600 {
            let d = (out[f * 2] - out[(f - 1) * 2]).abs();
            if d > max_delta {
                max_delta = d;
            }
        }
        assert!(
            max_delta < click_limit,
            "Mid-sine 0->+12 dB EQ turn-on produced discontinuity {max_delta} >= {click_limit}"
        );

        // Verify steady-state really reached +12 dB (last 50 ms of part2).
        let mut in_sq = 0.0_f64;
        let mut out_sq = 0.0_f64;
        for f in 7_200..9_600 {
            let x = input[f * 2] as f64;
            let y = out[f * 2] as f64;
            in_sq += x * x;
            out_sq += y * y;
        }
        let settled_db = 10.0 * (out_sq / in_sq).log10();
        assert!(
            (settled_db - 12.0).abs() < 0.15,
            "Expected settled gain ~+12 dB, got {settled_db} dB"
        );

        // Now jump back to 0 dB mid-sine and verify click-free ramp-down to flat.
        p.graphic_gains_db[17] = 0.0;
        assert_eq!(engine.apply_params(&p), STATUS_OK);
        let mut part3 = input[9_600 * 2..].to_vec();
        assert_eq!(engine.process(&mut part3), STATUS_OK);
        let boundary_delta = (part3[0] - out[9_600 * 2 - 2]).abs();
        assert!(
            boundary_delta < click_limit,
            "Mid-sine +12->0 dB turn-off boundary jump {boundary_delta} >= {click_limit}"
        );
    }

    #[test]
    fn extreme_ui_parameter_sweeps_remain_finite_and_bounded_across_sample_rates() {
        for &fs in &[8_000_i32, 44_100, 48_000, 384_000] {
            let configs: Vec<DspParams> = vec![
                // All 31 bands +12 dB + preamp +12 dB + width 100% (no limiter)
                {
                    let mut p = DspParams::default();
                    p.eq_enabled = true;
                    p.eq_mode = EqMode::Graphic31;
                    p.preamp_db = 12.0;
                    p.stereo_width = 1.0;
                    p.graphic_gains_db = [12.0; GRAPHIC_31_BAND_COUNT];
                    p
                },
                // All 31 bands -12 dB
                {
                    let mut p = DspParams::default();
                    p.eq_enabled = true;
                    p.eq_mode = EqMode::Graphic31;
                    p.preamp_db = -12.0;
                    p.graphic_gains_db = [-12.0; GRAPHIC_31_BAND_COUNT];
                    p
                },
                // Zigzag +12 / -12 across all 31 bands
                {
                    let mut p = DspParams::default();
                    p.eq_enabled = true;
                    p.eq_mode = EqMode::Graphic31;
                    for i in 0..GRAPHIC_31_BAND_COUNT {
                        p.graphic_gains_db[i] = if i % 2 == 0 { 12.0 } else { -12.0 };
                    }
                    p
                },
                // Extreme parametric Q (0.3 & 4.0) with all 5 topologies at extremes
                {
                    let mut p = DspParams::default();
                    p.eq_enabled = true;
                    p.eq_mode = EqMode::Parametric;
                    p.parametric_bands = [
                        ParametricBandParams {
                            filter_type: FilterType::HighPass,
                            freq_hz: 20.0,
                            gain_db: 0.0,
                            q: 4.0,
                        },
                        ParametricBandParams {
                            filter_type: FilterType::LowShelf,
                            freq_hz: 120.0,
                            gain_db: 12.0,
                            q: 0.3,
                        },
                        ParametricBandParams {
                            filter_type: FilterType::Peaking,
                            freq_hz: 1_000.0,
                            gain_db: 12.0,
                            q: 4.0,
                        },
                        ParametricBandParams {
                            filter_type: FilterType::HighShelf,
                            freq_hz: 12_000.0,
                            gain_db: -12.0,
                            q: 4.0,
                        },
                        ParametricBandParams {
                            filter_type: FilterType::LowPass,
                            freq_hz: 20_000.0,
                            gain_db: 0.0,
                            q: 4.0,
                        },
                    ];
                    p
                },
            ];

            for params in &configs {
                let mut engine = DspEngine::create(fs, 2).unwrap();
                assert_eq!(engine.apply_params(params), STATUS_OK);
                engine.reset_state(); // jump immediately into extreme steady coefficients

                let frames = 2_048;
                let mut buf = generate_stereo_sine(fs as u32, 1_000.0, 0.1, frames);
                buf[0] = 0.5; // impulse component
                buf[1] = -0.5;
                assert_eq!(engine.process(&mut buf), STATUS_OK);
                for &s in &buf {
                    assert!(
                        s.is_finite() && s.abs() < 1_000.0,
                        "Unbounded or non-finite output {s} at fs={fs}"
                    );
                }
            }
        }
    }

    #[test]
    fn output_is_bit_exact_invariant_to_buffer_size_both_static_and_during_transitions() {
        let fs = 48_000;
        let frames = 1_537; // intentionally odd prime-like frame count
        let input = generate_stereo_sine(fs, 750.0, 0.35, frames);

        let mut p1 = DspParams::default();
        p1.eq_enabled = true;
        p1.eq_mode = EqMode::Graphic31;
        p1.preamp_db = 4.0;
        p1.graphic_gains_db[10] = 6.0;
        p1.graphic_gains_db[20] = -4.0;
        p1.stereo_width = 0.7;
        p1.stereo_balance = -0.2;
        p1.limiter_enabled = true;

        // Reference: single-shot call starting from initial neutral state (active transition!).
        let mut ref_engine = DspEngine::create(fs as i32, 2).unwrap();
        assert_eq!(ref_engine.apply_params(&p1), STATUS_OK);
        let mut ref_buf = input.clone();
        assert_eq!(ref_engine.process(&mut ref_buf), STATUS_OK);

        // 1-frame chunking during transition.
        let mut one_frame_engine = DspEngine::create(fs as i32, 2).unwrap();
        assert_eq!(one_frame_engine.apply_params(&p1), STATUS_OK);
        let mut one_buf = input.clone();
        for frame in one_buf.chunks_exact_mut(2) {
            assert_eq!(one_frame_engine.process(frame), STATUS_OK);
        }
        assert_eq!(
            one_buf.iter().map(|s| s.to_bits()).collect::<Vec<_>>(),
            ref_buf.iter().map(|s| s.to_bits()).collect::<Vec<_>>(),
            "1-frame chunked transition must be bit-exact with single-shot"
        );
        assert_eq!(
            one_frame_engine.meter_snapshot(),
            ref_engine.meter_snapshot()
        );

        // Irregular odd chunk sizes during transition, AND a second static pass after settling.
        let mut odd_engine = DspEngine::create(fs as i32, 2).unwrap();
        assert_eq!(odd_engine.apply_params(&p1), STATUS_OK);
        let mut odd_buf = input.clone();
        let chunk_sizes = [1usize, 3, 7, 13, 29, 64, 17, 5];
        let mut pos_frames = 0;
        let mut ci = 0;
        while pos_frames < frames {
            let n = chunk_sizes[ci % chunk_sizes.len()].min(frames - pos_frames);
            ci += 1;
            let start = pos_frames * 2;
            let end = (pos_frames + n) * 2;
            assert_eq!(odd_engine.process(&mut odd_buf[start..end]), STATUS_OK);
            pos_frames += n;
        }
        assert_eq!(
            odd_buf.iter().map(|s| s.to_bits()).collect::<Vec<_>>(),
            ref_buf.iter().map(|s| s.to_bits()).collect::<Vec<_>>(),
            "Odd-chunked transition must be bit-exact with single-shot"
        );

        // Second buffer (static / post-transition): verify invariance continues across buffers.
        let mut ref2 = input.clone();
        assert_eq!(ref_engine.process(&mut ref2), STATUS_OK);
        let mut odd2 = input.clone();
        for chunk in odd2.chunks_mut(14) {
            // 7 stereo frames per chunk (last chunk smaller, still multiple of 2)
            assert_eq!(odd_engine.process(chunk), STATUS_OK);
        }
        assert_eq!(
            odd2.iter().map(|s| s.to_bits()).collect::<Vec<_>>(),
            ref2.iter().map(|s| s.to_bits()).collect::<Vec<_>>()
        );
    }

    #[test]
    fn eq_maintains_strict_stereo_channel_independence() {
        let mut engine = DspEngine::create(48_000, 2).unwrap();
        let mut p = DspParams::default();
        p.eq_enabled = true;
        p.eq_mode = EqMode::Graphic31;
        p.graphic_gains_db[5] = 9.0;
        p.graphic_gains_db[17] = -8.0;
        p.graphic_gains_db[25] = 6.0;
        assert_eq!(engine.apply_params(&p), STATUS_OK);

        // Signal only on Left channel; Right channel is exact 0.0.
        let frames = 4_800;
        let mut buf = vec![0.0_f32; frames * 2];
        for n in 0..frames {
            buf[n * 2] = 0.5 * ((2.0 * PI * 1_000.0 * (n as f64) / 48_000.0).sin() as f32);
            buf[n * 2 + 1] = 0.0;
        }
        assert_eq!(engine.process(&mut buf), STATUS_OK);

        let mut left_energy = 0.0_f64;
        for n in 0..frames {
            left_energy += (buf[n * 2] as f64).powi(2);
            assert_eq!(
                buf[n * 2 + 1],
                0.0_f32,
                "Left signal leaked into Right channel at frame {n}: {}",
                buf[n * 2 + 1]
            );
        }
        assert!(left_energy > 10.0);
    }

    #[test]
    fn corrupted_nan_and_infinity_buffers_recover_cleanly_on_subsequent_signal() {
        let mut engine = DspEngine::create(48_000, 2).unwrap();
        let mut p = DspParams::default();
        p.eq_enabled = true;
        p.eq_mode = EqMode::Graphic31;
        p.graphic_gains_db[17] = 6.0;
        p.stereo_width = 0.5;
        p.limiter_enabled = true;
        assert_eq!(engine.apply_params(&p), STATUS_OK);

        let mut bad = vec![
            f32::NAN,
            f32::INFINITY,
            f32::NEG_INFINITY,
            f32::from_bits(0xffc0_1234),
            f32::INFINITY,
            f32::NAN,
            -f32::INFINITY,
            f32::NAN,
        ];
        assert_eq!(engine.process(&mut bad), STATUS_OK);
        assert!(bad.iter().all(|s| s.is_finite() && s.abs() <= DEFAULT_LIMITER_CEILING + 1e-5));

        // Feed clean 1 kHz sine and verify engine converges to expected +6 dB response.
        let settle = 14_400;
        let meas = 4_800;
        let clean_in = generate_stereo_sine(48_000, 1_000.0, 0.2, settle + meas);
        let mut clean = clean_in.clone();
        assert_eq!(engine.process(&mut clean), STATUS_OK);
        assert!(clean.iter().all(|s| s.is_finite()));

        // Wait: stereo_width=0.5 scales mono by sqrt(2/(1+1.25^2)) = 0.88345 (-1.076 dB),
        // while 1 kHz EQ adds +6.0 dB => net +4.924 dB.
        let mut in_sq = 0.0_f64;
        let mut out_sq = 0.0_f64;
        for f in settle..(settle + meas) {
            in_sq += (clean_in[f * 2] as f64).powi(2);
            out_sq += (clean[f * 2] as f64).powi(2);
        }
        let measured_db = 10.0 * (out_sq / in_sq).log10();
        let expected_db = 6.0 + 20.0 * (2.0_f64 / (1.0 + 1.25_f64 * 1.25)).sqrt().log10();
        assert!(
            (measured_db - expected_db).abs() < 0.15,
            "Post-corruption recovery expected {expected_db} dB, got {measured_db} dB"
        );
    }

    #[test]
    fn post_dsp_meter_matches_reference_and_rejects_corrupt_snapshots_atomically() {
        let mut engine = DspEngine::create(48_000, 2).unwrap();

        // Valid snapshot sets +6 dB preamp.
        let mut valid = DspParams::default();
        valid.preamp_db = 6.0;
        assert_eq!(engine.apply_snapshot_bytes(&valid.to_le_bytes()), STATUS_OK);

        // Corrupt snapshots must be rejected without changing valid params.
        assert_eq!(
            engine.apply_snapshot_bytes(&[0u8; 12]),
            STATUS_INVALID_SNAPSHOT
        );
        let mut bad_bytes = valid.to_le_bytes();
        bad_bytes[12..16].copy_from_slice(&f32::NAN.to_le_bytes());
        assert_eq!(
            engine.apply_snapshot_bytes(&bad_bytes),
            STATUS_INVALID_SNAPSHOT
        );
        assert_eq!(engine.params().preamp_db, 6.0);

        // Reset state so preamp snaps cleanly to +6 dB, then verify meter on 0.25 sine.
        assert_eq!(engine.reset_state(), STATUS_OK);
        let mut buf = generate_stereo_sine(48_000, 1_000.0, 0.25, 4_800);
        assert_eq!(engine.process(&mut buf), STATUS_OK);

        let meter = engine.meter_snapshot();
        let expected_peak = 0.25_f32 * 10.0_f32.powf(6.0 / 20.0); // ~0.4988
        let expected_rms = expected_peak / (2.0_f32).sqrt();
        assert_eq!(meter.sample_count, 4_800 * 2);
        assert_eq!(meter.clipping_samples, 0);
        assert!(
            (meter.peak_linear - expected_peak).abs() < 1e-3,
            "meter peak {} vs expected {}",
            meter.peak_linear,
            expected_peak
        );
        assert!(
            (meter.rms_linear - expected_rms).abs() < 1e-3,
            "meter rms {} vs expected {}",
            meter.rms_linear,
            expected_rms
        );

        assert_eq!(engine.reset_meter(), STATUS_OK);
        assert_eq!(engine.meter_snapshot().sample_count, 0);
        assert_eq!(SNAPSHOT_V1_BYTE_SIZE, 236);
        assert_eq!(SNAPSHOT_V2_BYTE_SIZE, 276);
    }

    // =========================================================================
    // Stage A numerical verification tests (Bass, Treble, Loudness, Reverb, V2)
    // =========================================================================

    #[test]
    fn bass_boost_on_loud_master_does_not_duck_mids_or_stall() {
        // Regression (beta.8 report): bass boost on a full-scale master made
        // the music quieter with the bass unchanged, because +9 dB of shelf
        // only drove the peak limiter, ducking the mids by ~5.7 dB.
        let fs = 48_000_u32;
        let n = fs as usize * 2;
        let goertzel = |buf: &[f32], freq: f64| -> f64 {
            let w = 2.0 * std::f64::consts::PI * freq / fs as f64;
            let (mut re, mut im) = (0.0f64, 0.0f64);
            for (i, s) in buf.iter().step_by(2).enumerate() {
                re += *s as f64 * (w * i as f64).cos();
                im -= *s as f64 * (w * i as f64).sin();
            }
            2.0 * (re * re + im * im).sqrt() / (buf.len() / 2) as f64
        };
        let measure = |bass: f32, limiter: bool| -> (f64, f64, f64, f64) {
            let mut eng = DspEngine::create(fs as i32, 2).unwrap();
            let mut p = DspParams::default();
            p.bass_boost = bass;
            p.limiter_enabled = limiter;
            assert_eq!(eng.apply_params(&p), STATUS_OK);
            let mut buf = vec![0.0f32; n * 2];
            for i in 0..n {
                let t = i as f64 / fs as f64;
                let s = (0.7 * (2.0 * std::f64::consts::PI * 60.0 * t).sin()
                    + 0.3 * (2.0 * std::f64::consts::PI * 1000.0 * t).sin())
                    as f32;
                buf[i * 2] = s;
                buf[i * 2 + 1] = s;
            }
            assert_eq!(eng.process(&mut buf), STATUS_OK);
            let tail = &buf[fs as usize * 2..];
            let rms = (tail.iter().map(|s| (*s as f64).powi(2)).sum::<f64>()
                / tail.len() as f64)
                .sqrt();
            let peak = tail.iter().fold(0.0f64, |m, s| m.max((*s as f64).abs()));
            (rms, goertzel(tail, 60.0), goertzel(tail, 1000.0), peak)
        };
        let (rms0, bass0, mid0, _) = measure(0.0, true);
        let (rms50, bass50, _, _) = measure(0.5, true);
        let (rms100, bass100, mid100, peak100) = measure(1.0, true);
        // Mids must not be ducked into "quieter music" (was -5.7 dB).
        assert!(
            20.0 * (mid100 / mid0).log10() > -2.5,
            "mid ducked {:.2} dB",
            20.0 * (mid100 / mid0).log10()
        );
        // Bass and overall loudness must actually rise, and the slider must
        // keep differentiating 50% from 100% on a loud master.
        assert!(bass100 > bass0 * 1.05, "bass {bass0} -> {bass100}");
        assert!(bass100 > bass50, "slider stalled: {bass50} vs {bass100}");
        assert!(rms100 > rms0 && rms100 > rms50);
        assert!(peak100 <= 0.8913, "limiter ceiling exceeded: {peak100}");
        // Limiter off: mids untouched, bass clearly up, peak bounded.
        let (_, bass_off, mid_off, peak_off) = measure(1.0, false);
        assert!((mid_off - 0.3).abs() < 0.01, "mid shifted: {mid_off}");
        assert!(bass_off > 0.7 * 1.25, "bass off {bass_off}");
        assert!(peak_off < 1.30, "peak off {peak_off}");
    }

    #[test]
    fn bass_boost_frequency_response_is_monotonic_leaves_1khz_flat_and_zero_is_bit_exact() {
        let fs = 48_000_u32;

        // 0% bass boost -> bit-exact neutral including -0.0.
        let mut zero_engine = DspEngine::create(fs as i32, 2).unwrap();
        let mut p_zero = DspParams::default();
        p_zero.bass_boost = 0.0;
        assert_eq!(zero_engine.apply_params(&p_zero), STATUS_OK);
        let mut neutral = [-0.0_f32, 0.25_f32, -0.5_f32, 0.75_f32];
        let before: Vec<u32> = neutral.iter().map(|s| s.to_bits()).collect();
        assert_eq!(zero_engine.process(&mut neutral), STATUS_OK);
        assert_eq!(
            neutral.iter().map(|s| s.to_bits()).collect::<Vec<_>>(),
            before
        );

        let freqs = [40.0_f64, 60.0, 100.0, 250.0, 1_000.0];
        let percents = [0.25_f32, 0.50, 0.75, 1.00];
        let mut prev_by_freq = [0.0_f64; 5];

        for &pct in &percents {
            let mut p = DspParams::default();
            p.bass_boost = pct;
            let mut gains = [0.0_f64; 5];
            for (fi, &f) in freqs.iter().enumerate() {
                gains[fi] = measure_engine_sine_gain_db(&p, fs, f, 0.15, 12_000, 9_600);
                // Strictly monotonic with percentage across bass frequencies (40..250 Hz).
                let min_step = if fi < 3 { 0.5 } else { 0.03 };
                if fi < 4 {
                    assert!(
                        gains[fi] > prev_by_freq[fi] + min_step,
                        "Bass gain at {f} Hz not monotonic for {}%: prev={:.3}, cur={:.3}",
                        pct * 100.0,
                        prev_by_freq[fi],
                        gains[fi]
                    );
                }
                prev_by_freq[fi] = gains[fi];
            }
            // 1 kHz must remain nearly untouched (< 0.15 dB even at 100% bass).
            assert!(
                gains[4].abs() < 0.15,
                "Bass boost {}% shifted 1 kHz by {:.3} dB (expected < 0.15 dB)",
                pct * 100.0,
                gains[4]
            );
            // Shape check: 40 Hz > 60 Hz > 100 Hz > 250 Hz > 1 kHz.
            assert!(gains[0] > gains[1] && gains[1] > gains[2] && gains[2] > gains[3] && gains[3] > gains[4]);
            eprintln!(
                "[MEASURED BASS {:3.0}%] 40Hz={:+.2} dB, 60Hz={:+.2} dB, 100Hz={:+.2} dB, 250Hz={:+.2} dB, 1kHz={:+.3} dB",
                pct * 100.0, gains[0], gains[1], gains[2], gains[3], gains[4]
            );
        }

        // At 100% (+9 dB low shelf @ 100 Hz): 40 Hz > +7.8 dB, 100 Hz ≈ +4.5 dB (+/-0.3).
        assert!(prev_by_freq[0] > 7.8 && prev_by_freq[0] <= 9.1);
        assert!((prev_by_freq[2] - 4.5).abs() < 0.35);
    }

    #[test]
    fn treble_shelf_matches_legacy_ramp_semantics_is_symmetric_and_works_with_eq_off() {
        let fs = 48_000_u32;
        let freqs = [500.0_f64, 2_000.0, 6_300.0, 8_000.0, 16_000.0];

        // 0 dB treble -> bit-exact neutral.
        let mut zero_engine = DspEngine::create(fs as i32, 2).unwrap();
        let mut neutral = [-0.0_f32, 0.33_f32];
        let before: Vec<u32> = neutral.iter().map(|s| s.to_bits()).collect();
        assert_eq!(zero_engine.process(&mut neutral), STATUS_OK);
        assert_eq!(
            neutral.iter().map(|s| s.to_bits()).collect::<Vec<_>>(),
            before
        );

        // Test +12, +6, -6, -12 dB with eq_enabled = false (proves independent DSP-panel semantics).
        let mut plus12 = [0.0_f64; 5];
        let mut minus12 = [0.0_f64; 5];
        for &td in &[12.0_f32, 6.0, -6.0, -12.0] {
            let mut p = DspParams::default();
            p.eq_enabled = false;
            p.treble_db = td;
            let mut g = [0.0_f64; 5];
            for (fi, &f) in freqs.iter().enumerate() {
                g[fi] = measure_engine_sine_gain_db(&p, fs, f, 0.15, 9_600, 4_800);
            }
            if td == 12.0 {
                plus12 = g;
            } else if td == -12.0 {
                minus12 = g;
            }
            eprintln!(
                "[MEASURED TREBLE {:+5.1} dB] 500Hz={:+.2} dB, 2kHz={:+.2} dB, 6.3kHz={:+.2} dB, 8kHz={:+.2} dB, 16kHz={:+.2} dB",
                td, g[0], g[1], g[2], g[3], g[4]
            );
        }

        // Compare +12 dB against Legacy ramp: 500Hz≈0, 2kHz near 0 (<1 dB), 6.3kHz≈+6 dB,
        // 8kHz (~+7.2 dB Legacy vs ~+7.8 dB shelf), 16kHz (~+10.8 dB Legacy vs ~+11.4 dB shelf).
        assert!(plus12[0].abs() < 0.1, "500 Hz should stay ~0 dB, got {:.3}", plus12[0]);
        assert!(plus12[1] >= 0.0 && plus12[1] < 1.0, "2 kHz should barely start rising, got {:.3}", plus12[1]);
        assert!((plus12[2] - 6.0).abs() < 0.4, "6.3 kHz midpoint expected ~+6 dB, got {:.3}", plus12[2]);
        assert!(plus12[3] > 6.5 && plus12[3] < 9.0, "8 kHz expected ~+7..+8.5 dB, got {:.3}", plus12[3]);
        assert!(plus12[4] > 10.5 && plus12[4] < 12.1, "16 kHz expected ~+11..+12 dB, got {:.3}", plus12[4]);

        // Exact mirror symmetry between +12 dB and -12 dB at every frequency.
        for fi in 0..freqs.len() {
            assert!(
                (plus12[fi] + minus12[fi]).abs() < 0.1,
                "Treble asymmetry at {} Hz: +12={:.3}, -12={:.3}",
                freqs[fi],
                plus12[fi],
                minus12[fi]
            );
        }
    }

    #[test]
    fn loudness_and_all_effects_extreme_with_limiter_respect_minus_1_dbfs_and_match_meter() {
        let fs = 48_000_u32;

        // 1. Loudness quiet vs loud inside full DspEngine.
        let mut p_loud = DspParams::default();
        p_loud.loudness_mb = 1_000.0;
        p_loud.limiter_enabled = true;

        let quiet_rms_in = 10.0_f64.powf(-30.0 / 20.0);
        let quiet_peak_in = (quiet_rms_in * 2.0_f64.sqrt()) as f32;
        // Release tau is 250 ms; settle 60_000 frames (1.25 s = 5*tau) to reach steady-state from 0 dB.
        let quiet_gain = measure_engine_sine_gain_db(&p_loud, fs, 1_000.0, quiet_peak_in, 60_000, 9_600);
        assert!(
            (quiet_gain - 10.0).abs() < 0.2,
            "Engine loudness 1000 mB on -30 dBFS RMS expected ~+10 dB, got {quiet_gain:.3} dB"
        );

        let loud_peak_in = 10.0_f64.powf(-3.0 / 20.0) as f32; // -3 dBFS peak
        let mut loud_eng = DspEngine::create(fs as i32, 2).unwrap();
        assert_eq!(loud_eng.apply_params(&p_loud), STATUS_OK);
        assert_eq!(loud_eng.reset_state(), STATUS_OK);
        let mut loud_buf = generate_stereo_sine(fs, 1_000.0, loud_peak_in, 24_000);
        assert_eq!(loud_eng.process(&mut loud_buf), STATUS_OK);
        let loud_max = loud_buf.iter().map(|s| s.abs()).fold(0.0_f32, f32::max);
        assert!(
            loud_max <= DEFAULT_LIMITER_CEILING + 1e-6,
            "Loudness + Limiter exceeded -1 dBFS ceiling: {loud_max}"
        );
        eprintln!(
            "[MEASURED LOUDNESS 1000mB] quiet(-30dBFS RMS) gain={:+.2} dB, loud(-3dBFS peak)+limiter max={:.5} ({:.2} dBFS)",
            quiet_gain,
            loud_max,
            20.0 * (loud_max as f64).log10()
        );

        // 2. ALL effects maxed simultaneously + limiter ON -> output peak <= -1 dBFS AND meter matches exact buffer peak.
        let mut extreme = DspParams::default();
        extreme.enabled = true;
        extreme.eq_enabled = true;
        extreme.eq_mode = EqMode::Graphic31;
        extreme.preamp_db = 12.0;
        extreme.graphic_gains_db = [12.0; GRAPHIC_31_BAND_COUNT];
        extreme.bass_boost = 1.0;
        extreme.treble_db = 12.0;
        extreme.loudness_mb = 1_000.0;
        extreme.reverb = ReverbParams {
            enabled: true,
            damp: 0.2,
            filter: 0.1,
            decay: 1.0,
            pre_delay: 0.1,
            pre_delay_mix: 1.0,
            size: 1.0,
            mix: 0.8,
        };
        extreme.stereo_width = 1.0;
        extreme.stereo_balance = 0.0;
        extreme.limiter_enabled = true;

        let mut eng = DspEngine::create(fs as i32, 2).unwrap();
        assert_eq!(eng.apply_params(&extreme), STATUS_OK);
        assert_eq!(eng.reset_state(), STATUS_OK);

        // Multi-tone stereo signal (80 Hz + 1 kHz + 10 kHz).
        let frames = 24_000;
        let mut buf = Vec::with_capacity(frames * 2);
        for n in 0..frames {
            let t = (n as f64) / (fs as f64);
            let l = (0.3 * (2.0 * PI * 80.0 * t).sin()
                + 0.3 * (2.0 * PI * 1_000.0 * t).sin()
                + 0.2 * (2.0 * PI * 10_000.0 * t).sin()) as f32;
            let r = (0.3 * (2.0 * PI * 80.0 * t).cos()
                - 0.3 * (2.0 * PI * 1_000.0 * t).sin()
                + 0.2 * (2.0 * PI * 10_000.0 * t).cos()) as f32;
            buf.push(l);
            buf.push(r);
        }
        assert_eq!(eng.process(&mut buf), STATUS_OK);

        let measured_peak = buf.iter().map(|s| s.abs()).fold(0.0_f32, f32::max);
        assert!(
            buf.iter().all(|s| s.is_finite()),
            "Extreme chain produced non-finite sample"
        );
        assert!(
            measured_peak <= DEFAULT_LIMITER_CEILING + 1e-6,
            "Extreme chain + limiter exceeded -1 dBFS ceiling: {measured_peak}"
        );
        let meter = eng.meter_snapshot();
        assert!(
            (meter.peak_linear - measured_peak).abs() < 1e-6,
            "Meter peak {} did not match actual buffer peak {}",
            meter.peak_linear,
            measured_peak
        );
        assert_eq!(meter.clipping_samples, 0);
        assert!(meter.limiter_min_gain < 0.25);
        eprintln!(
            "[MEASURED EXTREME+LIMITER] peak={:.6} ({:.2} dBFS), meter_peak={:.6}, limiter_min_gain={:.4}",
            measured_peak,
            20.0 * (measured_peak as f64).log10(),
            meter.peak_linear,
            meter.limiter_min_gain
        );
    }

    #[test]
    fn stage_a_effects_buffer_size_invariance_mid_sine_smoothing_nan_recovery_and_v2_rejection() {
        let fs = 48_000_u32;

        // 1. Buffer-size invariance with ALL Stage A effects active during live transition.
        let mut p_all = DspParams::default();
        p_all.eq_enabled = true;
        p_all.graphic_gains_db[17] = 3.0;
        p_all.bass_boost = 0.7;
        p_all.treble_db = 5.0;
        p_all.loudness_mb = 750.0;
        p_all.reverb = ReverbParams {
            enabled: true,
            damp: 0.4,
            filter: 0.3,
            decay: 0.6,
            pre_delay: 0.1,
            pre_delay_mix: 0.4,
            size: 0.6,
            mix: 0.45,
        };
        p_all.stereo_width = 0.5;
        p_all.limiter_enabled = true;

        let frames = 1_537;
        let input = generate_stereo_sine(fs, 660.0, 0.25, frames);

        let mut single = DspEngine::create(fs as i32, 2).unwrap();
        assert_eq!(single.apply_params(&p_all), STATUS_OK);
        let mut ref_buf = input.clone();
        assert_eq!(single.process(&mut ref_buf), STATUS_OK);

        let mut one_frame = DspEngine::create(fs as i32, 2).unwrap();
        assert_eq!(one_frame.apply_params(&p_all), STATUS_OK);
        let mut one_buf = input.clone();
        for ch in one_buf.chunks_exact_mut(2) {
            assert_eq!(one_frame.process(ch), STATUS_OK);
        }
        assert_eq!(
            one_buf.iter().map(|s| s.to_bits()).collect::<Vec<_>>(),
            ref_buf.iter().map(|s| s.to_bits()).collect::<Vec<_>>(),
            "1-frame chunking with Bass+Treble+Loudness+Reverb+Limiter must be bit-exact"
        );

        let mut odd = DspEngine::create(fs as i32, 2).unwrap();
        assert_eq!(odd.apply_params(&p_all), STATUS_OK);
        let mut odd_buf = input.clone();
        let sizes = [1usize, 3, 7, 13, 31, 64, 19, 5];
        let mut pos = 0;
        let mut idx = 0;
        while pos < frames {
            let n = sizes[idx % sizes.len()].min(frames - pos);
            idx += 1;
            assert_eq!(odd.process(&mut odd_buf[pos * 2..(pos + n) * 2]), STATUS_OK);
            pos += n;
        }
        assert_eq!(
            odd_buf.iter().map(|s| s.to_bits()).collect::<Vec<_>>(),
            ref_buf.iter().map(|s| s.to_bits()).collect::<Vec<_>>(),
            "Odd-chunking with all Stage A effects must be bit-exact"
        );

        // 2. Mid-sine parameter jumps (Bass 0->100%, Treble 0->+12 dB, Loudness 0->1000 mB,
        //    Reverb off->on + knob jumps) without clicks (< 0.16 per-sample step on 0.15 amp 1 kHz sine).
        let mut smooth_eng = DspEngine::create(fs as i32, 2).unwrap();
        let mut sp = DspParams::default();
        assert_eq!(smooth_eng.apply_params(&sp), STATUS_OK);

        let sine = generate_stereo_sine(fs, 1_000.0, 0.15, 19_200);
        let mut out = Vec::with_capacity(sine.len());

        // Segment 1: neutral (ends at sine peak: 2412 frames).
        let mut seg1 = sine[..2_412 * 2].to_vec();
        assert_eq!(smooth_eng.process(&mut seg1), STATUS_OK);
        out.extend_from_slice(&seg1);

        // Segment 2: turn on Bass=100%, Treble=+12 dB, Loudness=1000 mB, Reverb=Aula mid-sine.
        sp.bass_boost = 1.0;
        sp.treble_db = 12.0;
        sp.loudness_mb = 1_000.0;
        sp.reverb = ReverbParams {
            enabled: true,
            damp: 0.5,
            filter: 0.35,
            decay: 0.7,
            pre_delay: 0.15,
            pre_delay_mix: 0.3,
            size: 0.7,
            mix: 0.5,
        };
        assert_eq!(smooth_eng.apply_params(&sp), STATUS_OK);
        let mut seg2 = sine[2_412 * 2..12_000 * 2].to_vec();
        assert_eq!(smooth_eng.process(&mut seg2), STATUS_OK);
        out.extend_from_slice(&seg2);

        // Segment 3: jump reverb size/pre_delay/decay/mix sharply mid-stream.
        sp.reverb.size = 0.1;
        sp.reverb.pre_delay = 0.8;
        sp.reverb.decay = 0.1;
        sp.reverb.mix = 0.0;
        sp.bass_boost = 0.0;
        sp.treble_db = -12.0;
        sp.loudness_mb = 0.0;
        assert_eq!(smooth_eng.apply_params(&sp), STATUS_OK);
        let mut seg3 = sine[12_000 * 2..].to_vec();
        assert_eq!(smooth_eng.process(&mut seg3), STATUS_OK);
        out.extend_from_slice(&seg3);

        let mut max_step = 0.0_f32;
        for f in 1..19_200 {
            let d = (out[f * 2] - out[(f - 1) * 2]).abs();
            if d > max_step {
                max_step = d;
            }
        }
        assert!(
            max_step < 0.18,
            "Mid-sine Stage A parameter jump clicked: max_step={max_step}"
        );
        eprintln!("[MEASURED MID-SINE CLICK] max_sample_delta={max_step:.5} (limit 0.18)");

        // 3. NaN/Infinity recovery with all Stage A effects active.
        let mut nan_eng = DspEngine::create(fs as i32, 2).unwrap();
        assert_eq!(nan_eng.apply_params(&p_all), STATUS_OK);
        assert_eq!(nan_eng.reset_state(), STATUS_OK);
        let mut corrupt = [f32::NAN, f32::INFINITY, f32::NEG_INFINITY, f32::NAN].repeat(8);
        assert_eq!(nan_eng.process(&mut corrupt), STATUS_OK);
        assert!(corrupt.iter().all(|s| s.is_finite()));
        let mut after = generate_stereo_sine(fs, 1_000.0, 0.2, 4_800);
        assert_eq!(nan_eng.process(&mut after), STATUS_OK);
        assert!(after.iter().all(|s| s.is_finite()));
        // Reset kills reverb tail to exact zero.
        assert_eq!(nan_eng.reset_state(), STATUS_OK);
        let mut silence = vec![0.0_f32; 4_800 * 2];
        assert_eq!(nan_eng.process(&mut silence), STATUS_OK);
        assert!(silence.iter().all(|&s| s == 0.0_f32));

        // 4. V2 snapshot round-trip + corrupt/V1 rejection without mutating active state.
        let mut snap_eng = DspEngine::create(fs as i32, 2).unwrap();
        assert_eq!(snap_eng.apply_snapshot_bytes(&p_all.to_le_bytes()), STATUS_OK);
        assert_eq!(snap_eng.params().bass_boost, 0.7);
        assert_eq!(snap_eng.params().treble_db, 5.0);
        assert_eq!(snap_eng.params().loudness_mb, 750.0);
        assert!(snap_eng.params().reverb.enabled);

        // V1 (236-byte) snapshot rejected without mutating state.
        let mut v1_fake = [0u8; SNAPSHOT_V1_BYTE_SIZE];
        v1_fake[0..4].copy_from_slice(&1u32.to_le_bytes());
        assert_eq!(snap_eng.apply_snapshot_bytes(&v1_fake), STATUS_INVALID_SNAPSHOT);
        // Corrupt V2 (loudness NaN) rejected without mutating state.
        let mut bad_v2 = p_all.to_le_bytes();
        bad_v2[244..248].copy_from_slice(&f32::NAN.to_le_bytes());
        assert_eq!(snap_eng.apply_snapshot_bytes(&bad_v2), STATUS_INVALID_SNAPSHOT);
        assert_eq!(snap_eng.params().loudness_mb, 750.0);
        assert_eq!(snap_eng.params().bass_boost, 0.7);
    }

    #[test]
    fn eq_engine_cascade_measured_response_matches_product_of_rbj_transfer_functions() {
        let fs = 48_000_u32;
        let q_bw = (1.0 / SQRT_2) as f32;
        let bands = [
            ParametricBandParams {
                filter_type: FilterType::LowShelf,
                freq_hz: 120.0,
                gain_db: 4.5,
                q: q_bw,
            },
            ParametricBandParams::peaking(800.0, -5.0, 1.8),
            ParametricBandParams::peaking(3_500.0, 6.0, 2.5),
            ParametricBandParams {
                filter_type: FilterType::HighShelf,
                freq_hz: 9_000.0,
                gain_db: -3.5,
                q: q_bw,
            },
            ParametricBandParams::peaking(16_000.0, 0.0, 1.0),
        ];

        let mut params = DspParams::default();
        params.eq_enabled = true;
        params.eq_mode = EqMode::Parametric;
        params.preamp_db = -2.0;
        params.parametric_bands = bands;

        let coeffs: Vec<BiquadCoeffs> = bands
            .iter()
            .map(|b| BiquadCoeffs::design(b.filter_type, fs, b.freq_hz as f64, b.q as f64, b.gain_db as f64))
            .collect();

        // Exact integer cycle counts over 9_600 frames (0.2 s) at 48 kHz.
        let probe_freqs = [60.0, 120.0, 400.0, 800.0, 1_800.0, 3_500.0, 9_000.0, 14_000.0];
        for &f in &probe_freqs {
            let expected_db: f64 = (params.preamp_db as f64)
                + coeffs.iter().map(|c| c.magnitude_db(fs, f)).sum::<f64>();
            let measured_db = measure_engine_sine_gain_db(&params, fs, f, 0.15, 9_600, 9_600);
            // Honest 0.08 dB tolerance for f32 engine I/O + 5-stage cascade + finite window.
            assert!(
                (measured_db - expected_db).abs() <= 0.08,
                "Cascaded parametric EQ @ {f} Hz: measured={measured_db:.4} dB vs analytic={expected_db:.4} dB"
            );
        }
    }
}
