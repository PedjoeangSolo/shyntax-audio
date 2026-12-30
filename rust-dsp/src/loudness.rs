//! Linked-channel dynamic loudness enhancer (soft-knee downward compressor
//! with target makeup gain, ceiling-anchored at -4 dBFS RMS / -1 dBFS sine peak,
//! plus instant linked peak-safety guard at 0 dBFS).
//!
//! # Algorithm & Terminology
//! This processor is a **linked-stereo soft-knee downward compressor with target
//! makeup gain** (`0..1000 mB` -> `0.0..=10.0 dB`), mathematically equivalent to
//! a ceiling-anchored upward loudness booster:
//! - Quiet passages (below the knee) receive the full requested target boost
//!   (`target_db = loudness_mb / 100.0`).
//! - Loud passages approaching the reference ceiling (`-4.0 dBFS` RMS, which
//!   corresponds to a `-1.0 dBFS` peak sine wave) are smoothly compressed with
//!   ratio `2.5:1` (`slope = 0.6`) so loud peaks are NOT pushed over the
//!   `-1 dBFS` limiter ceiling and are NOT aggressively squashed.
//! - A single mono power detector (`mean(ch^2)`) and linked peak envelope
//!   (`max_ch(|x|)`) drive an identical gain for all channels so stereo imaging
//!   never shifts even on lopsided L/R material.
//!
//! # Detector, Peak-Safety Guard & Time Constants
//! - RMS integration window: `25 ms` one-pole power smoother (`tau_rms = 25 ms`),
//!   long enough to avoid modulating low bass (e.g. 50 Hz sine gain ripple < 0.05 dB).
//! - Linked peak-safety guard (`PEAK_CEILING_DB = 0.0 dBFS`, linear `1.0`):
//!   tracks instantaneous frame peak with instant attack and `80 ms` release,
//!   capping **positive** loudness boost (`desired_peak_gain_db in [0, target_db]`)
//!   with instant downward gain pull whenever a quiet-to-loud transient would
//!   otherwise exceed `0 dBFS` (preventing hard clipping even when the optional
//!   Peak Limiter is off). Because every steady sine wave `<= 0 dBFS` sits strictly
//!   below `0 dBFS` on the RMS static curve, the peak guard is completely transparent
//!   on steady signals and never modulates steady 50 Hz bass.
//! - RMS gain attack (pulling gain down toward RMS curve): `8 ms` in dB domain.
//! - Gain release (recovering gain after loud passage): `250 ms` in dB domain
//!   (prevents audible pumping and gain oscillation).
//! - Startup (`new()` and `reset()`): both initialize `gain_db = 0.0` (unity) so
//!   tracks starting loud never receive an initial +10 dB blast; quiet intros
//!   smoothly ramp up to target over the 250 ms release curve.
//! - Parameter smoother: `10 ms` one-pole smoother on `target_db` for click-free
//!   mid-stream slider adjustments.
//!
//! # Transcendental Caching
//! - Curve parameters (`threshold`, `knee`, `knee_start_power`, `target_linear`)
//!   are cached against `target_db_current`.
//! - Below the knee (`env_sq <= knee_start_power`) and below peak ceiling
//!   (`peak_env * target_linear <= 1.0`), `log10` is skipped completely.
//! - `gain_db -> linear` (`10^(gain_db/20)`) is cached within `GAIN_LINEAR_CACHE_EPS`
//!   (`1e-4 dB`), yielding zero `log10`/`powf` calls during settled quiet passages.
//!   During active above-knee compression, `env_sq` varies every frame so `log10`
//!   runs live on the RMS envelope to preserve exact detector dynamics.
//!
//! # Static Curve
//! For smoothed target gain `G_t = target_db` in `(0, 10] dB`:
//! - Reference ceiling `C = -4.0 dBFS` (RMS of a `-1 dBFS` peak sine).
//! - Compression ratio `R = 2.5` (`slope = 1 - 1/R = 0.6`).
//! - Threshold `T = C - G_t / slope` (e.g. `-20.67 dBFS` at `1000 mB`).
//! - Soft knee width `W = clamp(1.2 * G_t, 2.0, 12.0)` dB.
//! - Gain reduction `GR(L)`:
//!   - `L <= T - W/2`: `GR = 0` -> net gain `+G_t`
//!   - `L >= T + W/2`: `GR = slope * (L - T)` -> at `L = C`, net gain `0 dB`
//!   - inside knee: `GR = slope * (L - T + W/2)^2 / (2 * W)`
//! - Net target gain `G(L) = clamp(G_t - GR(L), -12.0, G_t)`.

/// Maximum supported loudness target in millibels (1000 mB = +10 dB).
pub const MAX_LOUDNESS_MB: f32 = 1000.0;
/// Reference RMS ceiling in dBFS (RMS of a -1.0 dBFS peak sine wave).
pub const REF_CEILING_DBFS: f64 = -4.0;
/// Compression ratio above threshold (`2.5:1`).
pub const COMPRESSION_RATIO: f64 = 2.5;
/// Linked peak-safety ceiling in dBFS (`0.0 dBFS` = linear `1.0`) capping transient boost.
pub const PEAK_CEILING_DBFS: f64 = 0.0;
const PEAK_CEILING_LINEAR: f64 = 1.0;

const COMPRESSION_SLOPE: f64 = 1.0 - 1.0 / COMPRESSION_RATIO; // 0.6
const MIN_KNEE_DB: f64 = 2.0;
const MAX_KNEE_DB: f64 = 12.0;
const MAX_ATTENUATION_DB: f64 = -12.0;

const PARAM_SMOOTH_TAU_S: f64 = 0.010;
const RMS_TAU_S: f64 = 0.025;
const PEAK_RELEASE_TAU_S: f64 = 0.080;
const ATTACK_TAU_S: f64 = 0.008;
const RELEASE_TAU_S: f64 = 0.250;

const DB_SNAP_EPS: f64 = 1.0e-4;
/// Minimum change in `gain_db` required to recompute `10^(gain_db / 20)`.
pub const GAIN_LINEAR_CACHE_EPS: f64 = 1.0e-4;
const ENV_DENORMAL_FLOOR: f64 = 1.0e-24;
const PEAK_DENORMAL_FLOOR: f64 = 1.0e-12;
const MIN_POWER_FOR_DB: f64 = 1.0e-12; // -120 dBFS

/// Per-frame linked-channel dynamic loudness processor.
///
/// Zero heap allocations, zero locks, strictly per-frame state (bit-exact
/// buffer-size invariant).
#[derive(Debug, Clone)]
pub struct DynamicLoudness {
    target_db_current: f64,
    target_db_target: f64,
    param_alpha: f64,
    rms_alpha: f64,
    peak_release_coeff: f64,
    attack_alpha: f64,
    release_alpha: f64,
    env_sq: f64,
    peak_env: f64,
    gain_db: f64,
    last_gain_db: f64,
    cached_target_db: f64,
    cached_threshold_db: f64,
    cached_knee_db: f64,
    cached_knee_start_power: f64,
    cached_target_linear: f64,
    cached_gain_db: f64,
    cached_gain_linear: f64,
    #[cfg(test)]
    transcendental_calls: u64,
}

impl DynamicLoudness {
    pub fn new(sample_rate: u32) -> Self {
        let fs = (sample_rate.max(1)) as f64;
        let mut proc = Self {
            target_db_current: 0.0,
            target_db_target: 0.0,
            param_alpha: one_pole_alpha(fs, PARAM_SMOOTH_TAU_S),
            rms_alpha: one_pole_alpha(fs, RMS_TAU_S),
            peak_release_coeff: (-1.0 / (fs * PEAK_RELEASE_TAU_S)).exp(),
            attack_alpha: one_pole_alpha(fs, ATTACK_TAU_S),
            release_alpha: one_pole_alpha(fs, RELEASE_TAU_S),
            env_sq: 0.0,
            peak_env: 0.0,
            gain_db: 0.0,
            last_gain_db: 0.0,
            cached_target_db: 0.0,
            cached_threshold_db: REF_CEILING_DBFS,
            cached_knee_db: MIN_KNEE_DB,
            cached_knee_start_power: 0.0,
            cached_target_linear: 1.0,
            cached_gain_db: 0.0,
            cached_gain_linear: 1.0,
            #[cfg(test)]
            transcendental_calls: 0,
        };
        proc.refresh_target_cache();
        proc
    }

    #[inline]
    fn refresh_target_cache(&mut self) {
        self.cached_target_db = self.target_db_current;
        if self.target_db_current <= 1.0e-6 {
            self.cached_threshold_db = REF_CEILING_DBFS;
            self.cached_knee_db = MIN_KNEE_DB;
            self.cached_knee_start_power = f64::INFINITY;
            self.cached_target_linear = 1.0;
        } else {
            let threshold = REF_CEILING_DBFS - self.target_db_current / COMPRESSION_SLOPE;
            let knee = (self.target_db_current * 1.2).clamp(MIN_KNEE_DB, MAX_KNEE_DB);
            let knee_start_db = threshold - 0.5 * knee;
            self.cached_threshold_db = threshold;
            self.cached_knee_db = knee;
            self.cached_knee_start_power = 10.0_f64.powf(knee_start_db / 10.0);
            self.cached_target_linear = 10.0_f64.powf(self.target_db_current / 20.0);
        }
    }

    /// Sets the target loudness boost in millibels (`0.0..=1000.0`).
    #[inline]
    pub fn set_target_mb(&mut self, loudness_mb: f32) {
        let clamped = if loudness_mb.is_finite() {
            (loudness_mb as f64).clamp(0.0, MAX_LOUDNESS_MB as f64)
        } else {
            0.0
        };
        let db = clamped * 0.01;
        self.target_db_target = if db < 1.0e-5 { 0.0 } else { db };
    }

    /// Resets detector envelopes and starts gain at unity (`0.0 dB`) for track
    /// boundaries/seeks so loud track starts never suffer an initial +10 dB blast,
    /// while quiet intros ramp smoothly up to target over the 250 ms release curve.
    #[inline]
    pub fn reset(&mut self) {
        self.env_sq = 0.0;
        self.peak_env = 0.0;
        self.target_db_current = self.target_db_target;
        self.gain_db = 0.0;
        self.last_gain_db = 0.0;
        self.refresh_target_cache();
        self.cached_gain_db = 0.0;
        self.cached_gain_linear = 1.0;
    }

    /// Returns `true` when completely settled at `0 mB` (bit-exact bypass).
    #[inline]
    pub fn is_settled_neutral(&self) -> bool {
        self.target_db_target == 0.0
            && self.target_db_current == 0.0
            && self.gain_db == 0.0
    }

    /// Most recently applied gain in dB (diagnostic helper for tests).
    #[inline]
    pub fn current_gain_db(&self) -> f64 {
        self.last_gain_db
    }

    /// Evaluates the static soft-knee gain curve in dB for a given RMS input
    /// level (`level_dbfs`) and target makeup (`target_db`).
    #[inline]
    pub fn static_gain_db(level_dbfs: f64, target_db: f64) -> f64 {
        if target_db <= 1.0e-6 {
            return 0.0;
        }
        let threshold = REF_CEILING_DBFS - target_db / COMPRESSION_SLOPE;
        let knee = (target_db * 1.2).clamp(MIN_KNEE_DB, MAX_KNEE_DB);
        Self::static_gain_db_with_params(level_dbfs, target_db, threshold, knee)
    }

    #[inline]
    fn static_gain_db_with_params(
        level_dbfs: f64,
        target_db: f64,
        threshold: f64,
        knee: f64,
    ) -> f64 {
        let half_knee = 0.5 * knee;
        let over = level_dbfs - threshold;

        let reduction = if over <= -half_knee {
            0.0
        } else if over >= half_knee {
            COMPRESSION_SLOPE * over
        } else {
            let x = over + half_knee;
            COMPRESSION_SLOPE * (x * x) / (2.0 * knee)
        };

        (target_db - reduction).clamp(MAX_ATTENUATION_DB, target_db)
    }

    /// Updates detector time constants when internal processing sample rate changes (e.g. 2x oversampling).
    pub fn set_sample_rate(&mut self, sample_rate: u32) {
        let fs = (sample_rate.max(1)) as f64;
        self.param_alpha = one_pole_alpha(fs, PARAM_SMOOTH_TAU_S);
        self.rms_alpha = one_pole_alpha(fs, RMS_TAU_S);
        self.peak_release_coeff = (-1.0 / (fs * PEAK_RELEASE_TAU_S)).exp();
        self.attack_alpha = one_pole_alpha(fs, ATTACK_TAU_S);
        self.release_alpha = one_pole_alpha(fs, RELEASE_TAU_S);
    }

    /// Processes a single interleaved `f64` frame in-place (linked across all channels).
    #[inline]
    pub fn process_frame_f64(&mut self, frame: &mut [f64]) {
        if frame.is_empty() || self.is_settled_neutral() {
            self.last_gain_db = 0.0;
            return;
        }

        // 1. Advance target parameter smoother (10 ms) & refresh curve cache if changed.
        let diff_param = self.target_db_target - self.target_db_current;
        if diff_param != 0.0 {
            if diff_param.abs() <= DB_SNAP_EPS {
                self.target_db_current = self.target_db_target;
            } else {
                self.target_db_current += diff_param * self.param_alpha;
            }
            if (self.target_db_current - self.cached_target_db).abs() > GAIN_LINEAR_CACHE_EPS
                || (self.target_db_current == self.target_db_target
                    && self.target_db_current != self.cached_target_db)
            {
                self.refresh_target_cache();
                #[cfg(test)]
                {
                    self.transcendental_calls += 2;
                }
            }
        }

        // 2. Linked-channel RMS power detector + linked instant-attack peak envelope.
        let mut power_sum = 0.0_f64;
        let mut frame_peak = 0.0_f64;
        for &d in frame.iter() {
            if d.is_finite() {
                power_sum += d * d;
                let a = d.abs();
                if a > frame_peak {
                    frame_peak = a;
                }
            }
        }
        let frame_power = power_sum / (frame.len() as f64);
        let mut next_env = self.env_sq + self.rms_alpha * (frame_power - self.env_sq);
        if !next_env.is_finite() || next_env < ENV_DENORMAL_FLOOR {
            next_env = 0.0;
        }
        self.env_sq = next_env;

        let mut next_peak = (self.peak_env * self.peak_release_coeff).max(frame_peak);
        if !next_peak.is_finite() || next_peak < PEAK_DENORMAL_FLOOR {
            next_peak = 0.0;
        }
        self.peak_env = next_peak;

        // 3. Static RMS gain computer (skips log10 cleanly when below knee).
        let desired_rms_gain_db = if self.target_db_current <= 1.0e-6 {
            0.0
        } else if self.env_sq <= self.cached_knee_start_power {
            self.target_db_current
        } else {
            #[cfg(test)]
            {
                self.transcendental_calls += 1;
            }
            let level_db = 10.0 * self.env_sq.max(MIN_POWER_FOR_DB).log10();
            Self::static_gain_db_with_params(
                level_db,
                self.target_db_current,
                self.cached_threshold_db,
                self.cached_knee_db,
            )
        };

        // 4. Peak-safety boost cap (skips log10 when peak * target_linear <= 0 dBFS).
        let desired_peak_gain_db = if self.target_db_current <= 1.0e-6 {
            0.0
        } else if self.peak_env * self.cached_target_linear <= PEAK_CEILING_LINEAR {
            self.target_db_current
        } else {
            #[cfg(test)]
            {
                self.transcendental_calls += 1;
            }
            let peak_db = 20.0 * self.peak_env.log10();
            (PEAK_CEILING_DBFS - peak_db).clamp(0.0, self.target_db_current)
        };

        let desired_gain_db = desired_rms_gain_db.min(desired_peak_gain_db);

        // 5. Gain follower: instant downward pull for peak-safety guard, smooth
        //    8 ms attack for RMS compression, smooth 250 ms release for recovery.
        let mut next_gain = if self.gain_db > desired_peak_gain_db {
            desired_peak_gain_db
        } else {
            let diff_gain = desired_gain_db - self.gain_db;
            if self.target_db_current == 0.0 && diff_gain.abs() <= DB_SNAP_EPS {
                self.gain_db = 0.0;
                self.env_sq = 0.0;
                self.peak_env = 0.0;
                self.last_gain_db = 0.0;
                self.cached_gain_db = 0.0;
                self.cached_gain_linear = 1.0;
                return;
            }
            if diff_gain.abs() <= DB_SNAP_EPS && desired_gain_db == self.target_db_current {
                desired_gain_db
            } else {
                let coeff = if diff_gain < 0.0 {
                    self.attack_alpha
                } else {
                    self.release_alpha
                };
                self.gain_db + diff_gain * coeff
            }
        };

        if !next_gain.is_finite() {
            next_gain = 0.0;
        } else {
            next_gain = next_gain.clamp(MAX_ATTENUATION_DB, MAX_LOUDNESS_MB as f64 * 0.01);
        }
        self.gain_db = next_gain;
        self.last_gain_db = self.gain_db;

        // 6. Apply identical linked linear gain to every channel (cached within 1e-4 dB).
        if self.gain_db == 0.0 {
            self.cached_gain_db = 0.0;
            self.cached_gain_linear = 1.0;
            return;
        }
        if (self.gain_db - self.cached_gain_db).abs() > GAIN_LINEAR_CACHE_EPS
            || (self.gain_db == self.target_db_current && self.gain_db != self.cached_gain_db)
        {
            self.cached_gain_db = self.gain_db;
            self.cached_gain_linear = 10.0_f64.powf(self.gain_db / 20.0);
            #[cfg(test)]
            {
                self.transcendental_calls += 1;
            }
        }
        let linear = self.cached_gain_linear;
        for sample in frame.iter_mut() {
            let s = *sample;
            if s.is_finite() {
                *sample = s * linear;
            } else {
                *sample = 0.0;
            }
        }
    }

    /// Processes a single interleaved frame in-place (linked across all channels).
    #[inline]
    pub fn process_frame(&mut self, frame: &mut [f32]) {
        if frame.is_empty() || self.is_settled_neutral() {
            self.last_gain_db = 0.0;
            return;
        }
        let n = frame.len().min(8);
        let mut buf = [0.0_f64; 8];
        for i in 0..n {
            buf[i] = frame[i] as f64;
        }
        self.process_frame_f64(&mut buf[..n]);
        for i in 0..n {
            frame[i] = buf[i] as f32;
        }
    }
}

#[inline]
fn one_pole_alpha(sample_rate: f64, tau_seconds: f64) -> f64 {
    1.0 - (-1.0 / (sample_rate * tau_seconds)).exp()
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::f64::consts::PI;

    fn run_sine_rms_db(
        loudness_mb: f32,
        input_rms_dbfs: f64,
        freq_hz: f64,
        fs: u32,
        settle_frames: usize,
        measure_frames: usize,
    ) -> (f64, f64) {
        let mut proc = DynamicLoudness::new(fs);
        proc.set_target_mb(loudness_mb);
        proc.reset();

        let rms_lin = 10.0_f64.powf(input_rms_dbfs / 20.0);
        let peak_amp = rms_lin * 2.0_f64.sqrt();
        let mut out_sq = 0.0_f64;
        let mut peak_out = 0.0_f64;

        for n in 0..(settle_frames + measure_frames) {
            let s = (peak_amp * (2.0 * PI * freq_hz * (n as f64) / (fs as f64)).sin()) as f32;
            let mut frame = [s, s];
            proc.process_frame(&mut frame);
            if n >= settle_frames {
                let y = frame[0] as f64;
                out_sq += y * y;
                if y.abs() > peak_out {
                    peak_out = y.abs();
                }
            }
        }
        let out_rms_db = 10.0 * (out_sq / (measure_frames as f64)).log10();
        let out_peak_db = 20.0 * peak_out.log10();
        (out_rms_db, out_peak_db)
    }

    #[test]
    fn zero_mb_is_bit_exact_including_neg_zero() {
        let mut proc = DynamicLoudness::new(48_000);
        proc.set_target_mb(0.0);
        assert!(proc.is_settled_neutral());

        let mut frame = [-0.0_f32, 0.42_f32];
        let before = [frame[0].to_bits(), frame[1].to_bits()];
        proc.process_frame(&mut frame);
        assert_eq!([frame[0].to_bits(), frame[1].to_bits()], before);
    }

    #[test]
    fn quiet_signal_rises_near_target_and_loud_signal_is_controlled_without_squashing() {
        let fs = 48_000;
        // Release tau is 250 ms from unity 0 dB after reset(); settle 1.25 s (5 * tau).
        let (quiet_out_1000, _) = run_sine_rms_db(1000.0, -30.0, 1_000.0, fs, 60_000, 9_600);
        let quiet_gain_1000 = quiet_out_1000 - (-30.0);
        assert!(
            (quiet_gain_1000 - 10.0).abs() < 0.15,
            "Expected quiet -30 dBFS gain ~+10.0 dB at 1000 mB, got {quiet_gain_1000:.3} dB"
        );

        // Quiet -30 dBFS RMS sine with 500 mB (+5 dB) target -> ~+5 dB.
        let (quiet_out_500, _) = run_sine_rms_db(500.0, -30.0, 1_000.0, fs, 60_000, 9_600);
        let quiet_gain_500 = quiet_out_500 - (-30.0);
        assert!(
            (quiet_gain_500 - 5.0).abs() < 0.15,
            "Expected quiet -30 dBFS gain ~+5.0 dB at 500 mB, got {quiet_gain_500:.3} dB"
        );

        // Loud -3 dBFS PEAK sine (RMS -6.01 dBFS) with 1000 mB target:
        // Must NOT exceed -1.0 dBFS peak and must NOT be over-compressed below -3.5 dBFS peak.
        let (loud_rms, loud_peak) = run_sine_rms_db(1000.0, -6.0103, 1_000.0, fs, 60_000, 9_600);
        assert!(
            loud_peak <= -1.0,
            "Loud -3 dBFS peak sine must stay below -1 dBFS ceiling, got peak {loud_peak:.2} dBFS (RMS {loud_rms:.2} dBFS)"
        );
        assert!(
            loud_peak >= -3.5,
            "Loud -3 dBFS peak sine must not be over-compressed, got peak {loud_peak:.2} dBFS"
        );
    }

    #[test]
    fn quiet_to_loud_to_quiet_transition_is_monotonic_without_pumping_oscillation() {
        let fs = 48_000_u32;
        let mut proc = DynamicLoudness::new(fs);
        proc.set_target_mb(1000.0);
        proc.reset();

        let quiet_amp = 10.0_f64.powf(-30.0 / 20.0) * 2.0_f64.sqrt(); // -30 dBFS RMS
        let loud_amp = 10.0_f64.powf(-3.0 / 20.0); // -3 dBFS peak (RMS -6.01 dBFS)

        // Settle quiet segment for 1.5 s (6 * tau_release) so gain genuinely reaches ~+10.0 dB
        // BEFORE the loud burst hits (true worst-case quiet->loud transient).
        let seg1 = 72_000; // 1500 ms quiet
        let seg2 = 24_000; // 500 ms loud
        let seg3 = 36_000; // 750 ms quiet recovery

        let mut gain_trace_loud = Vec::with_capacity(seg2);
        let mut gain_trace_recover = Vec::with_capacity(seg3);
        let mut pre_loud_gain = 0.0_f64;
        let mut max_overshoot_loud = 0.0_f32;

        for n in 0..(seg1 + seg2 + seg3) {
            let amp = if n < seg1 || n >= seg1 + seg2 {
                quiet_amp
            } else {
                loud_amp
            };
            let s = (amp * (2.0 * PI * 1_000.0 * (n as f64) / (fs as f64)).sin()) as f32;
            let mut frame = [s, s];
            proc.process_frame(&mut frame);

            if n + 1 == seg1 {
                pre_loud_gain = proc.current_gain_db();
            } else if n >= seg1 && n < seg1 + seg2 {
                gain_trace_loud.push(proc.current_gain_db());
                if frame[0].abs() > max_overshoot_loud {
                    max_overshoot_loud = frame[0].abs();
                }
            } else if n >= seg1 + seg2 {
                gain_trace_recover.push(proc.current_gain_db());
            }
        }
        assert!(
            pre_loud_gain > 9.95,
            "Quiet pre-segment must reach full ~+10 dB boost before loud burst, got {pre_loud_gain:+.3} dB"
        );

        // Measure oscillation (number of slope direction reversals > 0.05 dB over 5 ms windows)
        // during loud attack/hold and quiet release -> must be 0 (no pumping!).
        let count_reversals = |trace: &[f64]| -> usize {
            let step = 240; // 5 ms
            let mut prev_dir = 0i32;
            let mut reversals = 0usize;
            let mut i = step;
            while i < trace.len() {
                let delta = trace[i] - trace[i - step];
                let dir = if delta > 0.05 {
                    1
                } else if delta < -0.05 {
                    -1
                } else {
                    0
                };
                if dir != 0 && prev_dir != 0 && dir != prev_dir {
                    reversals += 1;
                }
                if dir != 0 {
                    prev_dir = dir;
                }
                i += step;
            }
            reversals
        };

        let rev_loud = count_reversals(&gain_trace_loud);
        let rev_rec = count_reversals(&gain_trace_recover);
        let final_gain = *gain_trace_recover.last().unwrap();
        let steady_loud_gain = *gain_trace_loud.last().unwrap();
        eprintln!(
            "[MEASURED LOUDNESS TRANSITION] pre_loud_gain={pre_loud_gain:+.2} dB, \
             quiet->loud reversals={rev_loud}, loud->quiet reversals={rev_rec}, \
             steady_loud_gain={steady_loud_gain:+.2} dB, max_transient_peak={max_overshoot_loud:.4}, \
             recovered_750ms_gain={final_gain:+.2} dB"
        );
        assert_eq!(rev_loud, 0, "Attack/hold phase must not oscillate/pump");
        assert_eq!(rev_rec, 0, "Release phase must not oscillate/pump");
        // Peak-aware transient guard bounds peak tightly at <= 1.001 (far below 1.3 target).
        assert!(
            max_overshoot_loud <= 1.05,
            "Transient peak overshoot too high: {max_overshoot_loud}"
        );
        // After 750 ms (~3 release time constants) of quiet signal, gain recovers within 0.6 dB of +10 dB.
        assert!(
            final_gain > 9.4 && final_gain <= 10.01,
            "Expected release recovery near +10 dB, got {final_gain:.3} dB"
        );
    }

    #[test]
    fn loud_50hz_bass_has_minimal_gain_ripple_without_rough_modulation() {
        let fs = 48_000_u32;
        for &(label, peak_dbfs) in &[("-3 dBFS peak", -3.0_f64), ("0 dBFS peak", 0.0_f64)] {
            let mut proc = DynamicLoudness::new(fs);
            proc.set_target_mb(1000.0);
            proc.reset();

            let amp = 10.0_f64.powf(peak_dbfs / 20.0);
            let settle = fs as usize; // 1.0 s
            let measure = (fs as usize) / 2; // 0.5 s (25 full 50 Hz cycles)
            let mut min_g = f64::INFINITY;
            let mut max_g = f64::NEG_INFINITY;

            for n in 0..(settle + measure) {
                let s = (amp * (2.0 * PI * 50.0 * (n as f64) / (fs as f64)).sin()) as f32;
                let mut frame = [s, s];
                proc.process_frame(&mut frame);
                if n >= settle {
                    let g = proc.current_gain_db();
                    if g < min_g {
                        min_g = g;
                    }
                    if g > max_g {
                        max_g = g;
                    }
                }
            }
            let ripple_pp_db = max_g - min_g;
            eprintln!(
                "[MEASURED LOUDNESS 50Hz RIPPLE] {label}: gain_range=[{min_g:+.4}, {max_g:+.4}] dB, p-p ripple={ripple_pp_db:.4} dB"
            );
            assert!(
                ripple_pp_db < 0.05,
                "50 Hz loud bass gain ripple too large ({label}): {ripple_pp_db:.4} dB"
            );
        }
    }

    #[test]
    fn reset_starts_at_unity_protecting_loud_track_starts_and_ramping_quiet_starts_smoothly() {
        let fs = 48_000_u32;

        // 1. Loud track starting immediately at t=0 after reset() at 1000 mB -> zero +10 dB blast!
        for &(label, peak_dbfs, max_allowed_peak) in &[
            ("-3 dBFS start", -3.0_f64, 0.85_f32),
            ("0 dBFS start", 0.0_f64, 1.005_f32),
        ] {
            let mut proc = DynamicLoudness::new(fs);
            proc.set_target_mb(1000.0);
            proc.reset();

            let amp = 10.0_f64.powf(peak_dbfs / 20.0);
            let mut max_peak = 0.0_f32;
            for n in 0..24_000 {
                let s = (amp * (2.0 * PI * 1_000.0 * (n as f64) / (fs as f64)).sin()) as f32;
                let mut frame = [s, s];
                proc.process_frame(&mut frame);
                max_peak = max_peak.max(frame[0].abs());
            }
            eprintln!(
                "[MEASURED LOUDNESS RESET LOUD START] {label}: max_peak={max_peak:.4} (limit {max_allowed_peak})"
            );
            assert!(
                max_peak <= max_allowed_peak,
                "Loud start after reset ({label}) overshot: {max_peak:.4}"
            );
        }

        // 2. Quiet track (-30 dBFS RMS) starting at t=0 after reset() at 1000 mB:
        //    Measure exact time to reach within 1.0 dB (+9.0 dB) and 0.5 dB (+9.5 dB) of target,
        //    and verify settled quiet passage executes 0 log10/powf calls per frame.
        let mut proc = DynamicLoudness::new(fs);
        proc.set_target_mb(1000.0);
        proc.reset();

        let quiet_amp = 10.0_f64.powf(-30.0 / 20.0) * 2.0_f64.sqrt();
        let mut t_9db_ms = None;
        let mut t_95db_ms = None;
        for n in 0..150_000 {
            let s = (quiet_amp * (2.0 * PI * 1_000.0 * (n as f64) / (fs as f64)).sin()) as f32;
            let mut frame = [s, s];
            proc.process_frame(&mut frame);
            let g = proc.current_gain_db();
            if t_9db_ms.is_none() && g >= 9.0 {
                t_9db_ms = Some((n as f64) * 1000.0 / (fs as f64));
            }
            if t_95db_ms.is_none() && g >= 9.5 {
                t_95db_ms = Some((n as f64) * 1000.0 / (fs as f64));
            }
        }
        let t9 = t_9db_ms.expect("Quiet start never reached +9.0 dB");
        let t95 = t_95db_ms.expect("Quiet start never reached +9.5 dB");
        eprintln!(
            "[MEASURED LOUDNESS RESET QUIET START] time_to_+9.0dB={t9:.1} ms, time_to_+9.5dB={t95:.1} ms"
        );
        assert!((500.0..=650.0).contains(&t9), "Unexpected +9 dB rise time: {t9:.1} ms");
        assert!((680.0..=830.0).contains(&t95), "Unexpected +9.5 dB rise time: {t95:.1} ms");

        // Once settled on quiet passage (+10 dB), verify 0 transcendental calls over 0.5 s.
        assert!((proc.current_gain_db() - 10.0).abs() < 1e-9);
        proc.transcendental_calls = 0;
        for n in 0..24_000 {
            let s = (quiet_amp * (2.0 * PI * 1_000.0 * (n as f64) / (fs as f64)).sin()) as f32;
            let mut frame = [s, s];
            proc.process_frame(&mut frame);
        }
        assert_eq!(
            proc.transcendental_calls, 0,
            "Settled below-knee quiet loudness should execute 0 log10/powf calls, did {}",
            proc.transcendental_calls
        );

        // Instant 1-sample step transient from full +10 dB quiet boost to -3 dBFS (0.708)
        // must also be caught cleanly at <= 1.0001 linear without clipping.
        let mut step_frame = [0.70795_f32, -0.70795_f32];
        proc.process_frame(&mut step_frame);
        assert!(
            step_frame[0].abs() <= 1.0001 && step_frame[1].abs() <= 1.0001,
            "1-sample step transient overshot 0 dBFS: {:?}",
            step_frame
        );
    }

    #[test]
    fn linked_stereo_preserves_exact_channel_ratio_on_lopsided_signal() {
        let mut proc = DynamicLoudness::new(48_000);
        proc.set_target_mb(1000.0);
        proc.reset();

        for n in 0..9_600 {
            let phase = (2.0 * PI * 440.0 * (n as f64) / 48_000.0).sin() as f32;
            let l_in = 0.6 * phase;
            let r_in = 0.15 * phase; // exact 4:1 ratio
            let mut frame = [l_in, r_in];
            proc.process_frame(&mut frame);
            if phase.abs() > 0.2 {
                let ratio = frame[0] / frame[1];
                assert!(
                    (ratio - 4.0).abs() < 1e-4,
                    "Linked stereo must preserve exact L/R ratio 4.0, got {ratio}"
                );
            }
        }
    }
}
