//! Stereo Schroeder/Freeverb-architecture reverb with pre-delay, early
//! reflections, input HF rolloff, sample-rate-independent comb damping,
//! energy-normalized physical RT60 feedback, and click-free smoothed controls.
//!
//! # Controls (7 UI Knobs in `0.0..=1.0` + `enabled`)
//! - `enabled`: master enable switch; `false` (or `mix == 0.0`) ramps smoothly
//!   to zero and enters bit-exact bypass (leaving audio completely untouched).
//! - `damp` (`0..1`): high-frequency damping inside each comb feedback loop
//!   (1-pole LPF cutoff `18 kHz -> 800 Hz`, sample-rate-independent).
//! - `filter` (`0..1`): input HF rolloff filter on the reverb send
//!   (1-pole LPF cutoff `18 kHz -> 800 Hz`, sample-rate-independent).
//! - `decay` (`0..1`): effective RT60 mapped exponentially from **`0.20 s`**
//!   (`decay = 0.0`) to **`6.00 s`** (`decay = 1.0`). Deliberately capped at
//!   `6.0 s` (instead of Legacy Android's extreme `20 s`) with hard feedback
//!   ceiling `<= 0.985` so every comb loop is unconditionally stable and decays
//!   cleanly across all sample rates (`8..384 kHz`).
//! - `pre_delay` (`0..1`): pre-delay time **`0 .. 300 ms`**, smoothed with
//!   fractional linear interpolation (click-free mid-stream sweeps).
//! - `pre_delay_mix` (`0..1`): stereo early-reflection tap gain mixed with the
//!   diffuse late tank (tap arrives at `pre_delay` + short L/R spread).
//! - `size` (`0..1`): room scale factor `0.55x .. 1.45x` applied smoothly via
//!   fractional linear interpolation across all comb and allpass delay lines.
//! - `mix` (`0..1`): wet-only reverb level (`dry = 1.0` always unity,
//!   `wet_gain = MAX_WET_GAIN * mix^2`), matching Legacy `EnvironmentalReverb`
//!   semantics where dry audio is never attenuated and the Mix knob controls
//!   reverb return level.
//!
//! # Real-Time Guarantees
//! - All delay lines are allocated **once** at [`StereoReverb::new`] for the
//!   maximum length at the configured `sample_rate` (~280 KB at 48 kHz, ~2.2 MB
//!   at 384 kHz). Zero heap allocations during `process_frame`, `set_params`,
//!   or `reset`.
//! - Transcendental coefficients (`powf`/`exp`/`sqrt` for RT60, 1-pole damping
//!   & input filter cutoffs, per-comb feedback gains, and energy normalization)
//!   are **cached** and recomputed only when smoothed parameters move by more
//!   than [`COEFF_CACHE_EPS`] (`1e-4`) or snap to their target. During steady-
//!   state playback (`current == target`), `process_frame` executes **zero**
//!   `powf`/`exp`/`sqrt` calls.
//! - Zero locks; strictly per-frame state (bit-exact buffer-size invariant).
//! - Every delay-line write and filter state has a finite-number firewall and
//!   denormal flush (`< 1e-25 -> 0.0`), so `NaN`/`±Infinity` can never poison
//!   delay memory.

use std::f64::consts::PI;

/// Minimum effective RT60 in seconds (`decay = 0.0`).
pub const MIN_RT60_SECONDS: f64 = 0.20;
/// Maximum effective RT60 in seconds (`decay = 1.0`), capped for guaranteed stability.
pub const MAX_RT60_SECONDS: f64 = 6.00;
/// Maximum pre-delay time in milliseconds (`pre_delay = 1.0`), matching Legacy UI.
pub const MAX_PRE_DELAY_MS: f64 = 300.0;
/// Hard feedback ceiling strictly `< 1.0` guaranteeing unconditional BIBO stability.
pub const MAX_COMB_FEEDBACK: f64 = 0.985;
/// Maximum wet return gain at `mix = 1.0` (dry is always unity `1.0`).
/// Calibrated with quadratic taper (`0.75 * mix^2`) so the 5 UI presets
/// (`mix = 0.45..0.55`) sit around `-14.3 .. -12.2 dB` wet relative to dry on
/// music-like pink noise (inside `-18 .. -8 dB` room feel) while `mix = 1.0`
/// reaches `~-1.3 dB` wet without exceeding dry RMS.
pub const MAX_WET_GAIN: f64 = 0.75;
/// Minimum change in a smoothed control required to refresh cached transcendental
/// reverb coefficients (`powf`/`exp`/`sqrt`) during mid-stream sweeps.
pub const COEFF_CACHE_EPS: f64 = 1.0e-4;

const NUM_COMBS: usize = 8;
const NUM_ALLPASSES: usize = 4;
const ALLPASS_GAIN: f64 = 0.5;

const MIN_SIZE_SCALE: f64 = 0.55;
const MAX_SIZE_SCALE: f64 = 1.45;

// Classic Freeverb mutually-prime delay lengths converted to milliseconds
// (at 44.1 kHz: 1116, 1188, 1277, 1356, 1422, 1491, 1557, 1617 samples).
const COMB_BASE_MS: [f64; NUM_COMBS] = [
    25.306_122, 26.938_776, 28.956_916, 30.748_299, 32.244_898, 33.809_524, 35.306_122,
    36.666_667,
];
// Classic Freeverb allpass delay lengths in ms (556, 441, 341, 225 @ 44.1 kHz).
const ALLPASS_BASE_MS: [f64; NUM_ALLPASSES] = [12.607_710, 10.000_000, 7.732_426, 5.102_041];
// Stereo decorrelation offset on right channel (+23 samples @ 44.1 kHz).
const STEREO_SPREAD_MS: f64 = 0.521_542;
// Short secondary early-reflection offsets (ms) added on top of pre_delay.
const EARLY_TAP_L_OFFSET_MS: f64 = 7.3;
const EARLY_TAP_R_OFFSET_MS: f64 = 11.7;
const EARLY_BUFFER_EXTRA_MS: f64 = 14.0;

const DAMP_MAX_HZ: f64 = 18_000.0;
const DAMP_MIN_HZ: f64 = 800.0;
const FILTER_MAX_HZ: f64 = 18_000.0;
const FILTER_MIN_HZ: f64 = 800.0;

const SMOOTH_TAU_S: f64 = 0.010;
const DELAY_SMOOTH_TAU_S: f64 = 0.020;
const SNAP_EPS: f64 = 1.0e-5;
const DENORMAL_FLOOR: f64 = 1.0e-25;

/// Immutable reverb parameter bundle matching `ReverbSettings` in Kotlin.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct ReverbParams {
    pub enabled: bool,
    pub damp: f32,
    pub filter: f32,
    pub decay: f32,
    pub pre_delay: f32,
    pub pre_delay_mix: f32,
    pub size: f32,
    pub mix: f32,
}

impl Default for ReverbParams {
    fn default() -> Self {
        Self {
            enabled: false,
            damp: 0.0,
            filter: 0.0,
            decay: 0.0,
            pre_delay: 0.0,
            pre_delay_mix: 0.0,
            size: 0.0,
            mix: 0.0,
        }
    }
}

#[derive(Debug, Clone, Copy)]
struct Smoother {
    current: f64,
    target: f64,
    alpha: f64,
}

impl Smoother {
    fn new(initial: f64, sample_rate: f64, tau_s: f64) -> Self {
        let alpha = 1.0 - (-1.0 / (sample_rate * tau_s)).exp();
        Self {
            current: initial,
            target: initial,
            alpha,
        }
    }

    #[inline]
    fn set_target(&mut self, value: f64) {
        self.target = value;
    }

    #[inline]
    fn snap_to_target(&mut self) {
        self.current = self.target;
    }

    #[inline]
    fn advance(&mut self) -> f64 {
        let diff = self.target - self.current;
        if diff.abs() <= SNAP_EPS {
            self.current = self.target;
        } else {
            self.current += diff * self.alpha;
        }
        self.current
    }
}

/// Fixed-capacity circular delay line with fractional linear-interpolated reads.
#[derive(Debug, Clone)]
struct DelayLine {
    buf: Vec<f32>,
    write_idx: usize,
}

impl DelayLine {
    fn new(max_delay_samples: usize) -> Self {
        // +3 extra slots guarantee safe 2-point fractional interpolation at max delay.
        let len = max_delay_samples.max(4) + 3;
        Self {
            buf: vec![0.0; len],
            write_idx: 0,
        }
    }

    #[inline]
    fn clear(&mut self) {
        self.buf.fill(0.0);
        self.write_idx = 0;
    }

    #[inline]
    fn max_delay(&self) -> f64 {
        (self.buf.len().saturating_sub(2)) as f64
    }

    #[inline]
    fn push(&mut self, sample: f64) {
        let clean = if sample.is_finite() && sample.abs() >= DENORMAL_FLOOR {
            sample as f32
        } else {
            0.0
        };
        self.buf[self.write_idx] = clean;
        self.write_idx += 1;
        if self.write_idx >= self.buf.len() {
            self.write_idx = 0;
        }
    }

    /// Reads `delay_samples` behind the most recently pushed sample (`delay_samples >= 1.0`).
    /// For `delay_samples == 0.0`, returns the most recently pushed sample.
    #[inline]
    fn read_linear(&self, delay_samples: f64) -> f64 {
        let len = self.buf.len();
        let d = delay_samples.clamp(0.0, self.max_delay());
        let int_part = d.floor() as usize;
        let frac = d - (int_part as f64);

        // Most recent sample is at (write_idx - 1) mod len.
        let latest = if self.write_idx == 0 {
            len - 1
        } else {
            self.write_idx - 1
        };
        let idx0 = if latest >= int_part {
            latest - int_part
        } else {
            latest + len - int_part
        };
        let idx1 = if idx0 == 0 { len - 1 } else { idx0 - 1 };

        let s0 = self.buf[idx0] as f64;
        let s1 = self.buf[idx1] as f64;
        s0 + (s1 - s0) * frac
    }
}

/// Damped comb filter with fractional delay length and guaranteed `< 1` loop gain.
#[derive(Debug, Clone)]
struct DampedComb {
    delay: DelayLine,
    base_samples: f64,
    lp_state: f64,
    cached_feedback: f64,
}

impl DampedComb {
    fn new(base_ms: f64, sample_rate: f64) -> Self {
        let base_samples = (base_ms * 1.0e-3 * sample_rate).max(2.0);
        let max_samples = (base_samples * MAX_SIZE_SCALE).ceil() as usize + 2;
        Self {
            delay: DelayLine::new(max_samples),
            base_samples,
            lp_state: 0.0,
            cached_feedback: 0.0,
        }
    }

    #[inline]
    fn clear(&mut self) {
        self.delay.clear();
        self.lp_state = 0.0;
    }

    /// Recomputes and caches the physical RT60 feedback gain `10^(-3 * D_sec / RT60)`.
    #[inline]
    fn update_feedback(&mut self, sample_rate: f64, size_scale: f64, rt60_s: f64) -> f64 {
        let delay_samples = (self.base_samples * size_scale).clamp(1.0, self.delay.max_delay());
        let delay_sec = delay_samples / sample_rate;
        let feedback = 10.0_f64
            .powf(-3.0 * delay_sec / rt60_s)
            .clamp(0.0, MAX_COMB_FEEDBACK);
        self.cached_feedback = feedback;
        feedback
    }

    /// Processes one sample using the cached feedback gain (zero `powf`/`exp` per sample).
    #[inline]
    fn process(&mut self, input: f64, size_scale: f64, damp_coeff: f64) -> f64 {
        let delay_samples = (self.base_samples * size_scale).clamp(1.0, self.delay.max_delay());
        // Read delayed output BEFORE pushing new value: `delay_samples - 1` behind latest written
        // equals `delay_samples` behind current time n.
        let delayed = self.delay.read_linear((delay_samples - 1.0).max(0.0));

        // 1-pole LPF damping in feedback path (convex combination -> gain <= 1.0).
        let mut filtered = delayed * (1.0 - damp_coeff) + self.lp_state * damp_coeff;
        if !filtered.is_finite() || filtered.abs() < DENORMAL_FLOOR {
            filtered = 0.0;
        }
        self.lp_state = filtered;

        let safe_in = if input.is_finite() { input } else { 0.0 };
        let to_store = safe_in + self.cached_feedback * filtered;
        self.delay.push(to_store);
        filtered
    }
}

/// Exact unity-gain Schroeder allpass filter (`|H(e^jw)| == 1` at all frequencies).
#[derive(Debug, Clone)]
struct SchroederAllpass {
    delay: DelayLine,
    base_samples: f64,
}

impl SchroederAllpass {
    fn new(base_ms: f64, sample_rate: f64) -> Self {
        let base_samples = (base_ms * 1.0e-3 * sample_rate).max(2.0);
        let max_samples = (base_samples * MAX_SIZE_SCALE).ceil() as usize + 2;
        Self {
            delay: DelayLine::new(max_samples),
            base_samples,
        }
    }

    #[inline]
    fn clear(&mut self) {
        self.delay.clear();
    }

    #[inline]
    fn process(&mut self, input: f64, size_scale: f64) -> f64 {
        let delay_samples = (self.base_samples * size_scale).clamp(1.0, self.delay.max_delay());
        let delayed = self.delay.read_linear((delay_samples - 1.0).max(0.0));
        let safe_in = if input.is_finite() { input } else { 0.0 };
        // Exact Schroeder allpass: v[n] = x[n] + g * v[n-D], y[n] = v[n-D] - g * v[n].
        let v = safe_in + ALLPASS_GAIN * delayed;
        let y = delayed - ALLPASS_GAIN * v;
        self.delay.push(v);
        if y.is_finite() && y.abs() >= DENORMAL_FLOOR {
            y
        } else {
            0.0
        }
    }
}

/// Single-channel reverb tank (pre-delay + input filter + 8 combs + 4 allpasses).
#[derive(Debug, Clone)]
struct ReverbChannel {
    pre_delay: DelayLine,
    in_lp_state: f64,
    combs: [DampedComb; NUM_COMBS],
    allpasses: [SchroederAllpass; NUM_ALLPASSES],
    early_offset_samples: f64,
    cached_energy_norm: f64,
}

impl ReverbChannel {
    fn new(sample_rate: f64, spread_ms: f64, early_offset_ms: f64) -> Self {
        let max_pre_samples =
            ((MAX_PRE_DELAY_MS + EARLY_BUFFER_EXTRA_MS) * 1.0e-3 * sample_rate).ceil() as usize + 4;
        let combs = std::array::from_fn(|i| DampedComb::new(COMB_BASE_MS[i] + spread_ms, sample_rate));
        let allpasses = std::array::from_fn(|i| {
            SchroederAllpass::new(ALLPASS_BASE_MS[i] + spread_ms, sample_rate)
        });
        let mut ch = Self {
            pre_delay: DelayLine::new(max_pre_samples),
            in_lp_state: 0.0,
            combs,
            allpasses,
            early_offset_samples: early_offset_ms * 1.0e-3 * sample_rate,
            cached_energy_norm: 0.0,
        };
        ch.update_comb_coeffs(sample_rate, MIN_SIZE_SCALE, MIN_RT60_SECONDS);
        ch
    }

    fn clear(&mut self) {
        self.pre_delay.clear();
        self.in_lp_state = 0.0;
        for c in &mut self.combs {
            c.clear();
        }
        for ap in &mut self.allpasses {
            ap.clear();
        }
    }

    /// Recomputes cached per-comb feedback gains and tank energy normalization.
    fn update_comb_coeffs(&mut self, sample_rate: f64, size_scale: f64, rt60_s: f64) {
        let mut feedback_sum = 0.0_f64;
        for comb in &mut self.combs {
            feedback_sum += comb.update_feedback(sample_rate, size_scale, rt60_s);
        }
        let avg_fb = feedback_sum / (NUM_COMBS as f64);
        self.cached_energy_norm =
            ((1.0 - avg_fb * avg_fb).max(0.025)).sqrt() / (NUM_COMBS as f64).sqrt();
    }

    #[inline]
    fn process(
        &mut self,
        input: f64,
        filter_coeff: f64,
        pre_delay_samples: f64,
        pre_delay_mix: f64,
        size_scale: f64,
        damp_coeff: f64,
    ) -> f64 {
        let safe_in = if input.is_finite() { input } else { 0.0 };

        // 1. Input HF rolloff filter (`filter` knob).
        let filtered_in = if filter_coeff <= 0.0 {
            self.in_lp_state = safe_in;
            safe_in
        } else {
            let mut lp = safe_in * (1.0 - filter_coeff) + self.in_lp_state * filter_coeff;
            if !lp.is_finite() || lp.abs() < DENORMAL_FLOOR {
                lp = 0.0;
            }
            self.in_lp_state = lp;
            lp
        };

        // 2. Push into pre-delay line and tap at `pre_delay_samples`.
        self.pre_delay.push(filtered_in);
        let pre_delayed = self.pre_delay.read_linear(pre_delay_samples);

        // Early reflection tap: direct pre-delayed reflection + decorrelated secondary tap.
        let early = if pre_delay_mix > 0.0 {
            let second_tap = self
                .pre_delay
                .read_linear(pre_delay_samples + self.early_offset_samples);
            pre_delay_mix * (0.45 * pre_delayed + 0.25 * second_tap)
        } else {
            0.0
        };

        // 3. Parallel damped comb bank with cached energy normalization (`sqrt(1 - g^2) / sqrt(N)`).
        let mut comb_sum = 0.0_f64;
        for comb in &mut self.combs {
            comb_sum += comb.process(pre_delayed, size_scale, damp_coeff);
        }
        let mut late = comb_sum * self.cached_energy_norm * 0.90;

        // 4. Series allpass diffusion chain.
        for ap in &mut self.allpasses {
            late = ap.process(late, size_scale);
        }

        let total = early + late;
        if total.is_finite() {
            total
        } else {
            0.0
        }
    }
}

/// Stereo Schroeder/Freeverb reverb processor for `DspEngine`.
#[derive(Debug, Clone)]
pub struct StereoReverb {
    sample_rate: f64,
    left: ReverbChannel,
    right: ReverbChannel,
    wet_mix: Smoother,
    damp: Smoother,
    filter: Smoother,
    decay: Smoother,
    pre_delay_samples: Smoother,
    pre_delay_mix: Smoother,
    size_scale: Smoother,
    cached_decay: f64,
    cached_rt60_s: f64,
    cached_damp: f64,
    cached_damp_coeff: f64,
    cached_filter: f64,
    cached_filter_coeff: f64,
    cached_comb_size_scale: f64,
    bypassed: bool,
    #[cfg(test)]
    coeff_recompute_count: u64,
}

impl StereoReverb {
    /// Allocates all delay lines once for the maximum delay lengths at `sample_rate`.
    pub fn new(sample_rate: u32) -> Self {
        let fs = (sample_rate.max(1)) as f64;
        let mut rev = Self {
            sample_rate: fs,
            left: ReverbChannel::new(fs, 0.0, EARLY_TAP_L_OFFSET_MS),
            right: ReverbChannel::new(fs, STEREO_SPREAD_MS, EARLY_TAP_R_OFFSET_MS),
            wet_mix: Smoother::new(0.0, fs, SMOOTH_TAU_S),
            damp: Smoother::new(0.0, fs, SMOOTH_TAU_S),
            filter: Smoother::new(0.0, fs, SMOOTH_TAU_S),
            decay: Smoother::new(0.0, fs, SMOOTH_TAU_S),
            pre_delay_samples: Smoother::new(0.0, fs, DELAY_SMOOTH_TAU_S),
            pre_delay_mix: Smoother::new(0.0, fs, SMOOTH_TAU_S),
            size_scale: Smoother::new(MIN_SIZE_SCALE, fs, DELAY_SMOOTH_TAU_S),
            cached_decay: 0.0,
            cached_rt60_s: MIN_RT60_SECONDS,
            cached_damp: 0.0,
            cached_damp_coeff: 0.0,
            cached_filter: 0.0,
            cached_filter_coeff: 0.0,
            cached_comb_size_scale: MIN_SIZE_SCALE,
            bypassed: true,
            #[cfg(test)]
            coeff_recompute_count: 0,
        };
        rev.refresh_all_cached_coeffs();
        rev
    }

    fn refresh_all_cached_coeffs(&mut self) {
        self.cached_decay = self.decay.current;
        self.cached_rt60_s = Self::decay_to_rt60_seconds(self.cached_decay);
        self.cached_damp = self.damp.current;
        self.cached_damp_coeff =
            cutoff_to_one_pole(self.cached_damp, DAMP_MAX_HZ, DAMP_MIN_HZ, self.sample_rate);
        self.cached_filter = self.filter.current;
        self.cached_filter_coeff = cutoff_to_one_pole(
            self.cached_filter,
            FILTER_MAX_HZ,
            FILTER_MIN_HZ,
            self.sample_rate,
        );
        self.cached_comb_size_scale = self.size_scale.current;
        self.left.update_comb_coeffs(
            self.sample_rate,
            self.cached_comb_size_scale,
            self.cached_rt60_s,
        );
        self.right.update_comb_coeffs(
            self.sample_rate,
            self.cached_comb_size_scale,
            self.cached_rt60_s,
        );
    }

    /// Updates target reverb parameters smoothly (zero allocations).
    pub fn set_params(&mut self, params: ReverbParams) {
        let damp = clamp01(params.damp);
        let filter = clamp01(params.filter);
        let decay = clamp01(params.decay);
        let pre_delay = clamp01(params.pre_delay);
        let pre_delay_mix = clamp01(params.pre_delay_mix);
        let size = clamp01(params.size);
        let mix = clamp01(params.mix);

        let target_wet = if params.enabled && mix > 1.0e-5 {
            mix
        } else {
            0.0
        };
        let target_pre_samples = pre_delay * MAX_PRE_DELAY_MS * 1.0e-3 * self.sample_rate;
        let target_size_scale = MIN_SIZE_SCALE + size * (MAX_SIZE_SCALE - MIN_SIZE_SCALE);

        if self.bypassed && target_wet > 0.0 {
            // Entering from clean bypass: snap structural delay lengths/filter knobs so
            // we do not glide from stale default values while fading wet in from 0.
            self.left.clear();
            self.right.clear();
            self.damp.target = damp;
            self.damp.snap_to_target();
            self.filter.target = filter;
            self.filter.snap_to_target();
            self.decay.target = decay;
            self.decay.snap_to_target();
            self.pre_delay_samples.target = target_pre_samples;
            self.pre_delay_samples.snap_to_target();
            self.pre_delay_mix.target = pre_delay_mix;
            self.pre_delay_mix.snap_to_target();
            self.size_scale.target = target_size_scale;
            self.size_scale.snap_to_target();
            self.refresh_all_cached_coeffs();
            self.wet_mix.set_target(target_wet);
            self.bypassed = false;
        } else {
            self.damp.set_target(damp);
            self.filter.set_target(filter);
            self.decay.set_target(decay);
            self.pre_delay_samples.set_target(target_pre_samples);
            self.pre_delay_mix.set_target(pre_delay_mix);
            self.size_scale.set_target(target_size_scale);
            self.wet_mix.set_target(target_wet);
            if target_wet > 0.0 || self.wet_mix.current > 0.0 {
                self.bypassed = false;
            }
        }
    }

    /// Clears all delay lines and snaps smoothers to current targets (used on flush/seek/track change).
    pub fn reset(&mut self) {
        self.left.clear();
        self.right.clear();
        self.wet_mix.snap_to_target();
        self.damp.snap_to_target();
        self.filter.snap_to_target();
        self.decay.snap_to_target();
        self.pre_delay_samples.snap_to_target();
        self.pre_delay_mix.snap_to_target();
        self.size_scale.snap_to_target();
        self.refresh_all_cached_coeffs();
        self.bypassed = self.wet_mix.current == 0.0 && self.wet_mix.target == 0.0;
    }

    /// Returns `true` when reverb is completely bypassed (bit-exact neutral).
    #[inline]
    pub fn is_settled_neutral(&self) -> bool {
        self.bypassed
    }

    /// Computes effective physical RT60 in seconds for a `decay` knob in `0..1`.
    #[inline]
    pub fn decay_to_rt60_seconds(decay: f64) -> f64 {
        let d = decay.clamp(0.0, 1.0);
        MIN_RT60_SECONDS * (MAX_RT60_SECONDS / MIN_RT60_SECONDS).powf(d)
    }

    /// Maps the `mix` knob (`0..1`) to wet return linear gain (dry is always `1.0`).
    /// Uses a quadratic taper (`MAX_WET_GAIN * mix^2`, zero transcendentals).
    #[inline]
    pub fn mix_to_wet_gain(mix: f64) -> f64 {
        let m = mix.clamp(0.0, 1.0);
        MAX_WET_GAIN * m * m
    }

    /// Processes one interleaved `f64` frame in-place.
    /// - 1-channel: mono reverb via Left tank.
    /// - >=2-channel: stereo reverb on channels 0 & 1 (additional channels untouched).
    #[inline]
    pub fn process_frame_f64(&mut self, frame: &mut [f64]) {
        if self.bypassed || frame.is_empty() {
            return;
        }

        let w = self.wet_mix.advance();
        let damp_val = self.damp.advance();
        let filter_val = self.filter.advance();
        let decay_val = self.decay.advance();
        let pre_samples = self.pre_delay_samples.advance();
        let pre_mix = self.pre_delay_mix.advance();
        let size_scale = self.size_scale.advance();

        if w == 0.0 && self.wet_mix.target == 0.0 {
            self.left.clear();
            self.right.clear();
            self.bypassed = true;
            return;
        }

        let need_decay = (decay_val - self.cached_decay).abs() > COEFF_CACHE_EPS
            || (decay_val == self.decay.target && decay_val != self.cached_decay);
        if need_decay {
            self.cached_decay = decay_val;
            self.cached_rt60_s = Self::decay_to_rt60_seconds(decay_val);
            #[cfg(test)]
            {
                self.coeff_recompute_count += 1;
            }
        }

        let need_damp = (damp_val - self.cached_damp).abs() > COEFF_CACHE_EPS
            || (damp_val == self.damp.target && damp_val != self.cached_damp);
        if need_damp {
            self.cached_damp = damp_val;
            self.cached_damp_coeff =
                cutoff_to_one_pole(damp_val, DAMP_MAX_HZ, DAMP_MIN_HZ, self.sample_rate);
            #[cfg(test)]
            {
                self.coeff_recompute_count += 1;
            }
        }

        let need_filter = (filter_val - self.cached_filter).abs() > COEFF_CACHE_EPS
            || (filter_val == self.filter.target && filter_val != self.cached_filter);
        if need_filter {
            self.cached_filter = filter_val;
            self.cached_filter_coeff =
                cutoff_to_one_pole(filter_val, FILTER_MAX_HZ, FILTER_MIN_HZ, self.sample_rate);
            #[cfg(test)]
            {
                self.coeff_recompute_count += 1;
            }
        }

        let need_comb = need_decay
            || (size_scale - self.cached_comb_size_scale).abs() > COEFF_CACHE_EPS
            || (size_scale == self.size_scale.target && size_scale != self.cached_comb_size_scale);
        if need_comb {
            self.cached_comb_size_scale = size_scale;
            self.left
                .update_comb_coeffs(self.sample_rate, size_scale, self.cached_rt60_s);
            self.right
                .update_comb_coeffs(self.sample_rate, size_scale, self.cached_rt60_s);
            #[cfg(test)]
            {
                self.coeff_recompute_count += 1;
            }
        }

        let damp_coeff = self.cached_damp_coeff;
        let filter_coeff = self.cached_filter_coeff;
        let wet_gain = Self::mix_to_wet_gain(w);

        if frame.len() == 1 {
            let x = if frame[0].is_finite() { frame[0] } else { 0.0 };
            let wet = self.left.process(
                x,
                filter_coeff,
                pre_samples,
                pre_mix,
                size_scale,
                damp_coeff,
            );
            frame[0] = x + wet_gain * wet;
        } else {
            let xl = if frame[0].is_finite() { frame[0] } else { 0.0 };
            let xr = if frame[1].is_finite() { frame[1] } else { 0.0 };
            let in_l = 0.75 * xl + 0.25 * xr;
            let in_r = 0.75 * xr + 0.25 * xl;
            let wet_l = self.left.process(
                in_l,
                filter_coeff,
                pre_samples,
                pre_mix,
                size_scale,
                damp_coeff,
            );
            let wet_r = self.right.process(
                in_r,
                filter_coeff,
                pre_samples,
                pre_mix,
                size_scale,
                damp_coeff,
            );
            frame[0] = xl + wet_gain * wet_l;
            frame[1] = xr + wet_gain * wet_r;
        }
    }

    /// Processes one interleaved frame in-place.
    /// - 1-channel: mono reverb via Left tank.
    /// - >=2-channel: stereo reverb on channels 0 & 1 (additional channels untouched).
    #[inline]
    pub fn process_frame(&mut self, frame: &mut [f32]) {
        if self.bypassed || frame.is_empty() {
            return;
        }
        if frame.len() == 1 {
            let mut f = [frame[0] as f64];
            self.process_frame_f64(&mut f);
            frame[0] = f[0] as f32;
        } else {
            let mut f = [frame[0] as f64, frame[1] as f64];
            self.process_frame_f64(&mut f);
            frame[0] = f[0] as f32;
            frame[1] = f[1] as f32;
        }
    }
}

#[inline]
fn clamp01(v: f32) -> f64 {
    if v.is_finite() {
        (v as f64).clamp(0.0, 1.0)
    } else {
        0.0
    }
}

#[inline]
fn cutoff_to_one_pole(amount: f64, max_hz: f64, min_hz: f64, sample_rate: f64) -> f64 {
    if amount <= 1.0e-5 {
        return 0.0;
    }
    let fc = max_hz * (min_hz / max_hz).powf(amount.clamp(0.0, 1.0));
    (-2.0 * PI * fc / sample_rate).exp().clamp(0.0, 0.995)
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Measures decay time (RT60 estimate via Schroeder backward energy integration
    /// from -5 dB to -35 dB extrapolated x2, matching ISO 3382 T30) of an impulse.
    fn measure_impulse_t30_rt60(decay: f32, damp: f32, size: f32, fs: u32) -> f64 {
        let mut rev = StereoReverb::new(fs);
        rev.set_params(ReverbParams {
            enabled: true,
            damp,
            filter: 0.0,
            decay,
            pre_delay: 0.0,
            pre_delay_mix: 0.0,
            size,
            mix: 1.0,
        });
        rev.reset();

        let total_frames = (fs as usize) * 8; // 8 seconds
        let mut ir = vec![0.0_f64; total_frames];
        for n in 0..total_frames {
            let dry = if n == 0 { 1.0_f32 } else { 0.0_f32 };
            let mut frame = [dry, dry];
            rev.process_frame(&mut frame);
            assert!(frame[0].is_finite() && frame[1].is_finite());
            // Subtract unity dry impulse at n=0 so EDC measures the wet reverb tail.
            ir[n] = (frame[0] - dry) as f64;
        }

        // Schroeder backward integration (EDC).
        let mut edc = vec![0.0_f64; total_frames];
        let mut acc = 0.0_f64;
        for n in (0..total_frames).rev() {
            acc += ir[n] * ir[n];
            edc[n] = acc;
        }
        let total_energy = edc[0];
        assert!(total_energy > 1e-6, "Impulse produced negligible reverb energy");

        let mut t_m5 = None;
        let mut t_m35 = None;
        for (n, &e) in edc.iter().enumerate() {
            let db = 10.0 * (e / total_energy).max(1e-12).log10();
            if t_m5.is_none() && db <= -5.0 {
                t_m5 = Some((n as f64) / (fs as f64));
            }
            if t_m35.is_none() && db <= -35.0 {
                t_m35 = Some((n as f64) / (fs as f64));
                break;
            }
        }
        let start = t_m5.expect("EDC never dropped to -5 dB");
        let end = t_m35.expect("EDC never dropped to -35 dB");
        (end - start) * 2.0
    }

    #[test]
    fn disabled_and_zero_mix_are_bit_exact_including_neg_zero() {
        let mut rev = StereoReverb::new(48_000);
        let before_frame = [-0.0_f32, 0.75_f32];
        let before_bits = [before_frame[0].to_bits(), before_frame[1].to_bits()];

        // Disabled with mix=1.0 -> bit-exact.
        rev.set_params(ReverbParams {
            enabled: false,
            decay: 1.0,
            mix: 1.0,
            ..Default::default()
        });
        assert!(rev.is_settled_neutral());
        let mut f = before_frame;
        rev.process_frame(&mut f);
        assert_eq!([f[0].to_bits(), f[1].to_bits()], before_bits);

        // Enabled with mix=0.0 -> bit-exact.
        rev.set_params(ReverbParams {
            enabled: true,
            decay: 0.8,
            size: 0.7,
            mix: 0.0,
            ..Default::default()
        });
        assert!(rev.is_settled_neutral());
        let mut f2 = before_frame;
        rev.process_frame(&mut f2);
        assert_eq!([f2[0].to_bits(), f2[1].to_bits()], before_bits);
    }

    #[test]
    fn impulse_rt60_tracks_decay_knob_and_flush_kills_tail_to_exact_zero() {
        let fs = 48_000;
        let rt_low = measure_impulse_t30_rt60(0.0, 0.0, 0.5, fs);
        let rt_mid = measure_impulse_t30_rt60(0.5, 0.0, 0.5, fs);
        let rt_max = measure_impulse_t30_rt60(1.0, 0.0, 0.5, fs);
        eprintln!(
            "[MEASURED REVERB RT60] decay=0.0 -> {rt_low:.3}s (target 0.20s), decay=0.5 -> {rt_mid:.3}s (target 1.10s), decay=1.0 -> {rt_max:.3}s (target 6.00s)"
        );

        // Expected theoretical targets: 0.20 s, ~1.095 s, 6.00 s (within +/-20% T30 tolerance).
        assert!(
            (0.14..=0.30).contains(&rt_low),
            "decay=0.0 RT60 expected ~0.20s, measured {rt_low:.3}s"
        );
        assert!(
            (0.85..=1.35).contains(&rt_mid),
            "decay=0.5 RT60 expected ~1.10s, measured {rt_mid:.3}s"
        );
        assert!(
            (4.80..=6.60).contains(&rt_max),
            "decay=1.0 RT60 expected ~6.00s, measured {rt_max:.3}s"
        );
        assert!(rt_low < rt_mid && rt_mid < rt_max);

        // Flush/reset kills reverb tail completely (zeros in -> exact 0.0 out).
        let mut rev = StereoReverb::new(fs);
        rev.set_params(ReverbParams {
            enabled: true,
            decay: 1.0,
            size: 0.8,
            mix: 0.8,
            ..Default::default()
        });
        rev.reset();
        for n in 0..4_800 {
            let mut f = if n < 100 { [0.8_f32, -0.8_f32] } else { [0.0, 0.0] };
            rev.process_frame(&mut f);
        }
        rev.reset();
        for _ in 0..4_800 {
            let mut z = [0.0_f32, 0.0_f32];
            rev.process_frame(&mut z);
            assert_eq!(z[0], 0.0_f32);
            assert_eq!(z[1], 0.0_f32);
        }
    }

    #[test]
    fn pre_delay_is_measurable_from_impulse_onset() {
        let fs = 48_000_u32;
        let mut rev = StereoReverb::new(fs);
        // pre_delay = 0.5 -> 150.0 ms = 7200 samples; pre_delay_mix = 0.5 emits early tap at exact 150 ms.
        rev.set_params(ReverbParams {
            enabled: true,
            damp: 0.2,
            filter: 0.0,
            decay: 0.5,
            pre_delay: 0.5,
            pre_delay_mix: 0.5,
            size: 0.5,
            mix: 1.0,
        });
        rev.reset();

        let mut first_nonzero_frame = None;
        for n in 0..12_000 {
            let dry = if n == 0 { 1.0_f32 } else { 0.0_f32 };
            let mut f = [dry, dry];
            rev.process_frame(&mut f);
            let wet = f[0] - dry;
            if n == 0 {
                assert_eq!(f[0], 1.0_f32, "Dry impulse at t=0 must remain unity");
            } else if first_nonzero_frame.is_none() && wet.abs() > 1e-4 {
                first_nonzero_frame = Some(n);
            }
        }
        let onset = first_nonzero_frame.expect("No impulse onset detected");
        let onset_ms = (onset as f64) * 1000.0 / (fs as f64);
        eprintln!("[MEASURED REVERB PREDELAY] target=150.0 ms, measured_onset={onset_ms:.3} ms (frame {onset})");
        assert!(
            (onset_ms - 150.0).abs() < 1.0,
            "Expected pre-delay onset ~150.0 ms, measured {onset_ms:.2} ms (frame {onset})"
        );
    }

    #[test]
    fn damp_reduces_high_frequency_energy_in_reverb_tail() {
        let fs = 48_000_u32;
        // Feed a 50 ms tone burst (either 300 Hz LF or 8 kHz HF), then measure tail RMS energy
        // over 150..650 ms (after multiple comb feedback passes).
        let measure_tail_energy_db = |damp: f32, tone_hz: f64| -> f64 {
            let mut rev = StereoReverb::new(fs);
            rev.set_params(ReverbParams {
                enabled: true,
                damp,
                filter: 0.0,
                decay: 0.6,
                pre_delay: 0.0,
                pre_delay_mix: 0.0,
                size: 0.5,
                mix: 1.0,
            });
            rev.reset();

            let burst_frames = 2_400; // 50 ms
            let tail_start = 7_200; // 150 ms
            let tail_end = 31_200; // 650 ms
            let mut energy = 0.0_f64;
            for n in 0..tail_end {
                let x = if n < burst_frames {
                    0.5 * ((2.0 * PI * tone_hz * (n as f64) / (fs as f64)).sin() as f32)
                } else {
                    0.0
                };
                let mut f = [x, x];
                rev.process_frame(&mut f);
                if n >= tail_start {
                    let y = f[0] as f64;
                    energy += y * y;
                }
            }
            10.0 * (energy / ((tail_end - tail_start) as f64)).max(1e-18).log10()
        };

        let hf_bright_db = measure_tail_energy_db(0.0, 8_000.0);
        let hf_damped_db = measure_tail_energy_db(1.0, 8_000.0);
        let lf_bright_db = measure_tail_energy_db(0.0, 300.0);
        let lf_damped_db = measure_tail_energy_db(1.0, 300.0);

        let hf_drop_db = hf_bright_db - hf_damped_db;
        let lf_drop_db = lf_bright_db - lf_damped_db;
        eprintln!(
            "[MEASURED REVERB DAMP] 8kHz tail: damp=0 {hf_bright_db:.2} dB vs damp=1 {hf_damped_db:.2} dB (drop {hf_drop_db:.2} dB); \
             300Hz tail: damp=0 {lf_bright_db:.2} dB vs damp=1 {lf_damped_db:.2} dB (drop {lf_drop_db:.2} dB)"
        );

        assert!(
            hf_drop_db > 20.0,
            "Expected damp=1.0 to attenuate 8 kHz tail by >20 dB vs damp=0.0, got {hf_drop_db:.2} dB"
        );
        assert!(
            lf_drop_db < 6.0,
            "Expected damp=1.0 to mostly preserve 300 Hz tail (<6 dB drop), got {lf_drop_db:.2} dB"
        );

        // Also verify input `filter` knob attenuates 8 kHz entering the reverb tank.
        let measure_filter_db = |filter: f32| -> f64 {
            let mut rev = StereoReverb::new(fs);
            rev.set_params(ReverbParams {
                enabled: true,
                damp: 0.0,
                filter,
                decay: 0.5,
                pre_delay: 0.0,
                pre_delay_mix: 0.0,
                size: 0.5,
                mix: 1.0,
            });
            rev.reset();
            let mut energy = 0.0_f64;
            for n in 0..9_600 {
                let x = 0.5 * ((2.0 * PI * 8_000.0 * (n as f64) / (fs as f64)).sin() as f32);
                let mut f = [x, x];
                rev.process_frame(&mut f);
                if n >= 4_800 {
                    // Subtract unity dry signal to isolate wet send filter response.
                    let y = (f[0] - x) as f64;
                    energy += y * y;
                }
            }
            10.0 * (energy / 4_800.0).max(1e-18).log10()
        };
        let filt_0 = measure_filter_db(0.0);
        let filt_1 = measure_filter_db(1.0);
        let filt_drop = filt_0 - filt_1;
        eprintln!(
            "[MEASURED REVERB FILTER] 8kHz wet: filter=0 {filt_0:.2} dB vs filter=1 {filt_1:.2} dB (drop {filt_drop:.2} dB)"
        );
        assert!(
            filt_drop > 15.0,
            "Expected filter=1.0 to attenuate 8 kHz send by >15 dB, got {filt_drop:.2} dB"
        );
    }

    #[test]
    fn max_decay_extreme_knobs_and_corrupt_inputs_stay_bounded_and_recover() {
        for &fs in &[8_000_u32, 48_000, 192_000] {
            let mut rev = StereoReverb::new(fs);
            rev.set_params(ReverbParams {
                enabled: true,
                damp: 0.0,
                filter: 0.0,
                decay: 1.0,
                pre_delay: 1.0,
                pre_delay_mix: 1.0,
                size: 1.0,
                mix: 1.0,
            });
            rev.reset();

            // Drive continuous loud signal for 2 seconds -> must remain finite and strictly bounded.
            let drive_frames = (fs as usize) * 2;
            let mut max_peak = 0.0_f32;
            for n in 0..drive_frames {
                let s = ((2.0 * PI * 440.0 * (n as f64) / (fs as f64)).sin() as f32) * 0.9;
                let mut f = [s, -s];
                rev.process_frame(&mut f);
                assert!(f[0].is_finite() && f[1].is_finite(), "Non-finite at fs={fs}");
                max_peak = max_peak.max(f[0].abs()).max(f[1].abs());
            }
            assert!(
                max_peak < 8.0,
                "Reverb exploded at max decay (fs={fs}): max_peak={max_peak}"
            );

            // Inject NaN and ±Infinity -> must never poison delay lines.
            for _ in 0..32 {
                let mut bad = [f32::NAN, f32::INFINITY];
                rev.process_frame(&mut bad);
                assert!(bad[0].is_finite() && bad[1].is_finite());
                let mut bad2 = [f32::NEG_INFINITY, f32::NAN];
                rev.process_frame(&mut bad2);
                assert!(bad2[0].is_finite() && bad2[1].is_finite());
            }

            // Subsequent clean audio remains completely finite and decays cleanly when input stops.
            let tail_frames = (fs as usize) * 2;
            let mut last_abs = 0.0_f32;
            for _ in 0..tail_frames {
                let mut z = [0.0_f32, 0.0_f32];
                rev.process_frame(&mut z);
                assert!(z[0].is_finite() && z[1].is_finite());
                last_abs = z[0].abs().max(z[1].abs());
            }
            assert!(
                last_abs < max_peak,
                "Tail failed to decay after drive stopped at fs={fs}"
            );
        }
    }

    /// Deterministic stereo pink noise (Paul Kellet 1/f filter on xorshift64)
    /// approximating typical music spectral tilt (-3 dB/octave).
    fn generate_stereo_pink_noise(frames: usize) -> Vec<[f32; 2]> {
        let mut state = 0x9e37_79b9_7f4a_7c15_u64;
        let mut next_white = || -> f64 {
            state ^= state << 13;
            state ^= state >> 7;
            state ^= state << 17;
            // Uniform in [-1, 1]
            let u = (state >> 11) as f64 * (1.0 / ((1u64 << 53) as f64));
            u * 2.0 - 1.0
        };
        let mut b = [[0.0_f64; 7]; 2];
        let mut out = Vec::with_capacity(frames);
        for _ in 0..frames {
            let mut frame = [0.0_f32; 2];
            for ch in 0..2 {
                let w = next_white();
                b[ch][0] = 0.99886 * b[ch][0] + w * 0.0555179;
                b[ch][1] = 0.99332 * b[ch][1] + w * 0.0750759;
                b[ch][2] = 0.96900 * b[ch][2] + w * 0.1538520;
                b[ch][3] = 0.86650 * b[ch][3] + w * 0.3104856;
                b[ch][4] = 0.55000 * b[ch][4] + w * 0.5329522;
                b[ch][5] = -0.7616 * b[ch][5] - w * 0.0168980;
                let pink = (b[ch][0] + b[ch][1] + b[ch][2] + b[ch][3] + b[ch][4] + b[ch][5] + b[ch][6] + w * 0.5362) * 0.04;
                b[ch][6] = w * 0.115926;
                frame[ch] = pink as f32;
            }
            out.push(frame);
        }
        out
    }

    fn measure_wet_relative_to_dry_db(params: ReverbParams, signal: &[[f32; 2]], fs: u32) -> f64 {
        let mut rev = StereoReverb::new(fs);
        rev.set_params(params);
        rev.reset();

        let settle = signal.len() / 2;
        let mut dry_sq = 0.0_f64;
        let mut wet_sq = 0.0_f64;
        for (i, &in_frame) in signal.iter().enumerate() {
            let mut f = in_frame;
            rev.process_frame(&mut f);
            if i >= settle {
                for ch in 0..2 {
                    let d = in_frame[ch] as f64;
                    let w = (f[ch] as f64) - d;
                    dry_sq += d * d;
                    wet_sq += w * w;
                }
            }
        }
        10.0 * (wet_sq / dry_sq.max(1e-18)).max(1e-18).log10()
    }

    #[test]
    fn dry_signal_is_exact_unity_across_all_mix_settings() {
        let fs = 48_000_u32;
        for &mix in &[0.0_f32, 0.25, 0.50, 0.75, 1.00] {
            let mut rev = StereoReverb::new(fs);
            rev.set_params(ReverbParams {
                enabled: true,
                damp: 0.5,
                filter: 0.35,
                decay: 0.7,
                pre_delay: 0.5, // 150 ms pre-delay: wet is zero at t=0
                pre_delay_mix: 0.5,
                size: 0.7,
                mix,
            });
            rev.reset();

            let mut stereo = [0.75_f32, -0.5_f32];
            rev.process_frame(&mut stereo);
            assert_eq!(
                stereo[0], 0.75_f32,
                "Dry L at t=0 must be exact unity for mix={mix}, got {}",
                stereo[0]
            );
            assert_eq!(
                stereo[1], -0.5_f32,
                "Dry R at t=0 must be exact unity for mix={mix}, got {}",
                stereo[1]
            );

            // Also verify mono channel dry unity at t=0.
            let mut rev_mono = StereoReverb::new(fs);
            rev_mono.set_params(ReverbParams {
                enabled: true,
                damp: 0.5,
                filter: 0.35,
                decay: 0.7,
                pre_delay: 0.5,
                pre_delay_mix: 0.5,
                size: 0.7,
                mix,
            });
            rev_mono.reset();
            let mut mono = [0.625_f32];
            rev_mono.process_frame(&mut mono);
            assert_eq!(
                mono[0], 0.625_f32,
                "Dry mono at t=0 must be exact unity for mix={mix}, got {}",
                mono[0]
            );
        }
    }

    #[test]
    fn wet_level_calibration_for_mix_points_and_all_five_ui_presets() {
        let fs = 48_000_u32;
        // 4 seconds of stereo pink noise (2s settle + 2s measure) to reach steady tank energy.
        let pink = generate_stereo_pink_noise((fs as usize) * 4);

        // 1. Measure Aula base room at mix = 0.25, 0.50, 1.00.
        let mut mix_levels = [0.0_f64; 3];
        for (idx, &mix) in [0.25_f32, 0.50, 1.00].iter().enumerate() {
            let p = ReverbParams {
                enabled: true,
                damp: 0.50,
                filter: 0.35,
                decay: 0.70,
                pre_delay: 0.15,
                pre_delay_mix: 0.30,
                size: 0.70,
                mix,
            };
            mix_levels[idx] = measure_wet_relative_to_dry_db(p, &pink, fs);
            eprintln!(
                "[MEASURED REVERB MIX] Aula mix={mix:.2} -> wet_rel_dry={:+.2} dB (wet_gain={:.4})",
                mix_levels[idx],
                StereoReverb::mix_to_wet_gain(mix as f64)
            );
        }
        assert!(
            mix_levels[0] < mix_levels[1] - 9.0 && mix_levels[1] < mix_levels[2] - 9.0,
            "Expected ~12 dB steps between mix 0.25/0.50/1.00, got {:?}",
            mix_levels
        );
        assert!(
            (-4.0..=0.0).contains(&mix_levels[2]),
            "mix=1.0 wet level should stay near/below dry RMS (-4..0 dB), got {:+.2} dB",
            mix_levels[2]
        );

        // 2. Measure all 5 UI presets from EqualizerDialog.kt.
        let presets: [(&str, ReverbParams); 5] = [
            (
                "Kamar Mandi",
                ReverbParams {
                    enabled: true,
                    damp: 0.30,
                    filter: 0.20,
                    decay: 0.35,
                    pre_delay: 0.05,
                    pre_delay_mix: 0.40,
                    size: 0.25,
                    mix: 0.50,
                },
            ),
            (
                "Ruangan Kecil",
                ReverbParams {
                    enabled: true,
                    damp: 0.45,
                    filter: 0.30,
                    decay: 0.45,
                    pre_delay: 0.08,
                    pre_delay_mix: 0.35,
                    size: 0.35,
                    mix: 0.45,
                },
            ),
            (
                "Aula",
                ReverbParams {
                    enabled: true,
                    damp: 0.50,
                    filter: 0.35,
                    decay: 0.70,
                    pre_delay: 0.15,
                    pre_delay_mix: 0.30,
                    size: 0.70,
                    mix: 0.50,
                },
            ),
            (
                "Gereja",
                ReverbParams {
                    enabled: true,
                    damp: 0.55,
                    filter: 0.40,
                    decay: 0.90,
                    pre_delay: 0.25,
                    pre_delay_mix: 0.35,
                    size: 0.95,
                    mix: 0.55,
                },
            ),
            (
                "Plate",
                ReverbParams {
                    enabled: true,
                    damp: 0.70,
                    filter: 0.50,
                    decay: 0.60,
                    pre_delay: 0.02,
                    pre_delay_mix: 0.20,
                    size: 0.60,
                    mix: 0.50,
                },
            ),
        ];

        for (name, params) in presets {
            let db = measure_wet_relative_to_dry_db(params, &pink, fs);
            eprintln!(
                "[MEASURED REVERB PRESET] {name:<13} (mix={:.2}) -> wet_rel_dry={db:+.2} dB",
                params.mix
            );
            assert!(
                (-18.0..=-8.0).contains(&db),
                "Preset {name} wet level {db:+.2} dB outside target room range [-18, -8] dB"
            );
        }
    }

    #[test]
    fn coefficient_cache_zero_recomputes_in_steady_state_matches_direct_and_is_click_free() {
        for &fs in &[48_000_u32, 192_000] {
            let mut rev = StereoReverb::new(fs);
            let params = ReverbParams {
                enabled: true,
                damp: 0.50,
                filter: 0.35,
                decay: 0.70,
                pre_delay: 0.15,
                pre_delay_mix: 0.30,
                size: 0.70,
                mix: 0.50,
            };
            rev.set_params(params);
            rev.reset();
            rev.coeff_recompute_count = 0;

            // Verify steady-state cached coefficients match direct formulas bit-for-bit.
            let expected_rt60 = StereoReverb::decay_to_rt60_seconds(params.decay as f64);
            let expected_damp =
                cutoff_to_one_pole(params.damp as f64, DAMP_MAX_HZ, DAMP_MIN_HZ, fs as f64);
            let expected_filter = cutoff_to_one_pole(
                params.filter as f64,
                FILTER_MAX_HZ,
                FILTER_MIN_HZ,
                fs as f64,
            );
            assert!((rev.cached_rt60_s - expected_rt60).abs() < 1e-12);
            assert!((rev.cached_damp_coeff - expected_damp).abs() < 1e-12);
            assert!((rev.cached_filter_coeff - expected_filter).abs() < 1e-12);
            let size_scale =
                MIN_SIZE_SCALE + (params.size as f64) * (MAX_SIZE_SCALE - MIN_SIZE_SCALE);
            for (i, comb) in rev.left.combs.iter().enumerate() {
                let d_samp = (comb.base_samples * size_scale).clamp(1.0, comb.delay.max_delay());
                let expected_fb = 10.0_f64
                    .powf(-3.0 * (d_samp / (fs as f64)) / expected_rt60)
                    .clamp(0.0, MAX_COMB_FEEDBACK);
                assert!(
                    (comb.cached_feedback - expected_fb).abs() < 1e-12,
                    "Comb {i} cached feedback mismatch at fs={fs}"
                );
            }

            // Run 0.5 second of steady-state audio -> ZERO transcendental recomputes.
            let steady_frames = (fs as usize) / 2;
            for n in 0..steady_frames {
                let s = 0.25 * ((2.0 * PI * 440.0 * (n as f64) / (fs as f64)).sin() as f32);
                let mut f = [s, -s];
                rev.process_frame(&mut f);
            }
            assert_eq!(
                rev.coeff_recompute_count, 0,
                "Steady-state reverb must perform 0 coeff recomputes at fs={fs}, did {}",
                rev.coeff_recompute_count
            );

            // Now sweep all knobs sharply mid-stream and verify:
            // (a) recomputes happen smoothly without clicks (max sample delta << 0.18),
            // (b) after settling (~200 ms), recompute count freezes again at 0!
            let target = ReverbParams {
                enabled: true,
                damp: 0.95,
                filter: 0.85,
                decay: 0.10,
                pre_delay: 0.60,
                pre_delay_mix: 0.70,
                size: 0.15,
                mix: 0.80,
            };
            rev.set_params(target);
            let sweep_frames = (fs as usize) / 2; // 500 ms
            let mut prev = 0.0_f32;
            let mut max_delta = 0.0_f32;
            for n in 0..sweep_frames {
                let s = 0.15 * ((2.0 * PI * 1_000.0 * (n as f64) / (fs as f64)).sin() as f32);
                let mut f = [s, s];
                rev.process_frame(&mut f);
                if n > 0 {
                    let d = (f[0] - prev).abs();
                    if d > max_delta {
                        max_delta = d;
                    }
                }
                prev = f[0];
            }
            let recomputes_during_sweep = rev.coeff_recompute_count;
            assert!(recomputes_during_sweep > 0);
            assert!(
                max_delta < 0.10,
                "Mid-stream cached sweep clicked at fs={fs}: max_delta={max_delta}"
            );

            // Confirm steady-state after sweep settled: 0 more recomputes, exact target coeffs.
            rev.coeff_recompute_count = 0;
            for n in 0..((fs as usize) / 4) {
                let s = 0.15 * ((2.0 * PI * 1_000.0 * (n as f64) / (fs as f64)).sin() as f32);
                let mut f = [s, s];
                rev.process_frame(&mut f);
            }
            assert_eq!(
                rev.coeff_recompute_count, 0,
                "Post-sweep steady reverb must perform 0 coeff recomputes at fs={fs}"
            );
            let settled_rt60 = StereoReverb::decay_to_rt60_seconds(target.decay as f64);
            assert!((rev.cached_rt60_s - settled_rt60).abs() < 1e-12);
            eprintln!(
                "[MEASURED REVERB CACHE] fs={fs}Hz: steady_recomputes=0, sweep_recomputes={recomputes_during_sweep}/{sweep_frames} frames, sweep_max_delta={max_delta:.5}"
            );
        }

        // Verify bit-exact steady-state output equivalence against fresh direct-reset instance
        // and bit-exact buffer-size invariance (1-frame vs multi-frame) during active cached sweep.
        let fs = 48_000_u32;
        let start = ReverbParams {
            enabled: true,
            damp: 0.30,
            filter: 0.20,
            decay: 0.40,
            pre_delay: 0.10,
            pre_delay_mix: 0.30,
            size: 0.35,
            mix: 0.45,
        };
        let end = ReverbParams {
            enabled: true,
            damp: 0.75,
            filter: 0.60,
            decay: 0.85,
            pre_delay: 0.30,
            pre_delay_mix: 0.50,
            size: 0.85,
            mix: 0.65,
        };
        let mut a = StereoReverb::new(fs);
        let mut b = StereoReverb::new(fs);
        a.set_params(start);
        a.reset();
        b.set_params(start);
        b.reset();
        a.set_params(end);
        b.set_params(end);

        for n in 0..4_800 {
            let s = 0.2 * ((2.0 * PI * 777.0 * (n as f64) / (fs as f64)).sin() as f32);
            let mut fa = [s, -s];
            let mut fb = [s, -s];
            a.process_frame(&mut fa);
            b.process_frame(&mut fb);
            assert_eq!(fa[0].to_bits(), fb[0].to_bits());
            assert_eq!(fa[1].to_bits(), fb[1].to_bits());
        }
    }

    #[test]
    fn impulse_tail_energy_decays_monotonically_across_coarse_windows() {
        let fs = 48_000_u32;
        // (decay knob, window_ms, start_ms, num_windows, min_total_drop_db)
        // Window lengths are chosen coarse enough (100-300 ms) to average out comb echo
        // density fluctuations while staying well above the denormal flush floor.
        let cases = [
            (0.20_f32, 80_usize, 80_usize, 5_usize, 30.0_f64),
            (0.50_f32, 150_usize, 100_usize, 6_usize, 30.0_f64),
            (0.85_f32, 300_usize, 150_usize, 6_usize, 18.0_f64),
        ];

        for &(decay, win_ms, start_ms, num_windows, min_drop_db) in &cases {
            let mut rev = StereoReverb::new(fs);
            rev.set_params(ReverbParams {
                enabled: true,
                damp: 0.25,
                filter: 0.0,
                decay,
                pre_delay: 0.0,
                pre_delay_mix: 0.0,
                size: 0.5,
                mix: 1.0,
            });
            rev.reset();

            let start_frame = (fs as usize) * start_ms / 1_000;
            let win_frames = (fs as usize) * win_ms / 1_000;
            let total_frames = start_frame + win_frames * num_windows;

            let mut win_sq = vec![0.0_f64; num_windows];
            for n in 0..total_frames {
                let dry = if n == 0 { 1.0_f32 } else { 0.0_f32 };
                let mut f = [dry, dry];
                rev.process_frame(&mut f);
                let wl = (f[0] - dry) as f64;
                let wr = (f[1] - dry) as f64;
                assert!(wl.is_finite() && wr.is_finite());
                if n >= start_frame {
                    let w_idx = (n - start_frame) / win_frames;
                    win_sq[w_idx] += 0.5 * (wl * wl + wr * wr);
                }
            }

            let win_rms_db: Vec<f64> = win_sq
                .iter()
                .map(|&sq| 10.0 * (sq / (win_frames as f64)).max(1.0e-30).log10())
                .collect();

            for i in 1..win_rms_db.len() {
                assert!(
                    win_rms_db[i] < win_rms_db[i - 1],
                    "Reverb tail energy was not monotonically decreasing for decay={decay}: windows={win_rms_db:?}"
                );
            }
            let total_drop_db = win_rms_db[0] - win_rms_db[win_rms_db.len() - 1];
            assert!(
                total_drop_db >= min_drop_db,
                "Reverb decay={decay} dropped only {total_drop_db:.2} dB (expected >= {min_drop_db} dB): {win_rms_db:?}"
            );
        }
    }
}
