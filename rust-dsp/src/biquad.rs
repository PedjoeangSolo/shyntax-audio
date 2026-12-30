//! Second-order IIR (biquad) filter primitives using RBJ Audio EQ Cookbook
//! design equations in `f64` precision and Transposed Direct Form II state.
//!
//! # Nyquist & Stability Policy
//! - Standalone `BiquadCoeffs::design` clamps `freq_hz` into
//!   `[MIN_FILTER_FREQ_HZ, NYQUIST_SAFETY_RATIO * sample_rate]` (`10 Hz .. 0.48 * fs`)
//!   and `q` into `[MIN_FILTER_Q, MAX_FILTER_Q]` (`0.1 .. 20.0`).
//! - At 44.1 kHz, `0.48 * 44_100 = 21_168 Hz`, so the 20 kHz graphic band stays
//!   representable and well-conditioned.
//! - For fixed-frequency graphic EQ bands, callers check
//!   [`is_representable_frequency`] and skip bands above `0.48 * sample_rate`
//!   (instead of clamping multiple bands onto the same Nyquist ceiling, which
//!   would stack gain at low sample rates such as 8 kHz).
//! - Every computed coefficient set is verified with the Schur-Cohn stability
//!   criterion (`|a2| < 1.0` and `|a1| < 1.0 + a2`, all finite, `a0 > 0`); any
//!   degenerate configuration falls back safely to the identity filter.
//!
//! # Why Transposed Direct Form II (TDF-II)
//! - Better low-frequency numerical accuracy at high sample rates (e.g. 20 Hz at
//!   384 kHz) when computed in `f64`.
//! - For any unity/flat peaking or shelf filter (`b0 = 1, b1 = a1, b2 = a2`),
//!   the exact steady-state delay line values are `z1 = 0, z2 = 0` for *any*
//!   input signal. Consequently, skipping flat bands with zeroed state and
//!   ramping smoothly away from `0 dB` mid-stream produces zero discontinuity.

use std::f64::consts::PI;

/// Maximum representable filter frequency as a fraction of sample rate
/// (`0.48 * fs = 0.96 * Nyquist`).
pub const NYQUIST_SAFETY_RATIO: f64 = 0.48;
/// Minimum clamped filter corner/center frequency in Hz.
pub const MIN_FILTER_FREQ_HZ: f64 = 10.0;
/// Minimum clamped Q for standalone biquad design.
pub const MIN_FILTER_Q: f64 = 0.1;
/// Maximum clamped Q for standalone biquad design.
pub const MAX_FILTER_Q: f64 = 20.0;
/// Threshold below which TDF-II delay states are flushed to exact zero to avoid
/// subnormal arithmetic penalties (~-600 dB, completely inaudible).
const DENORMAL_FLUSH_THRESHOLD: f64 = 1.0e-30;

/// Supported second-order filter topologies.
///
/// Discriminants match the versioned binary snapshot contract (`params.rs` and
/// `RustDspBridge.kt`).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u32)]
pub enum FilterType {
    /// Unity pass-through (`H(z) = 1`).
    Bypass = 0,
    /// Peaking EQ (bell) filter.
    Peaking = 1,
    /// Low-shelving filter (`Q`-parameterized RBJ form).
    LowShelf = 2,
    /// High-shelving filter (`Q`-parameterized RBJ form).
    HighShelf = 3,
    /// Second-order low-pass filter.
    LowPass = 4,
    /// Second-order high-pass filter.
    HighPass = 5,
    /// Constant 0 dB peak-gain band-pass filter (Pro PEQ).
    BandPass = 6,
    /// Band-reject notch filter (Pro PEQ).
    Notch = 7,
    /// Phase-shift all-pass filter (Pro PEQ).
    AllPass = 8,
}

impl FilterType {
    /// Converts a Snapshot V2 wire discriminant (`0..=5`) into a [`FilterType`].
    #[inline]
    pub const fn from_u32(code: u32) -> Option<Self> {
        match code {
            0 => Some(Self::Bypass),
            1 => Some(Self::Peaking),
            2 => Some(Self::LowShelf),
            3 => Some(Self::HighShelf),
            4 => Some(Self::LowPass),
            5 => Some(Self::HighPass),
            _ => None,
        }
    }

    /// Converts a Pro DSP extension wire discriminant (`0..=8`) into a [`FilterType`].
    #[inline]
    pub const fn from_u32_pro(code: u32) -> Option<Self> {
        match code {
            0 => Some(Self::Bypass),
            1 => Some(Self::Peaking),
            2 => Some(Self::LowShelf),
            3 => Some(Self::HighShelf),
            4 => Some(Self::LowPass),
            5 => Some(Self::HighPass),
            6 => Some(Self::BandPass),
            7 => Some(Self::Notch),
            8 => Some(Self::AllPass),
            _ => None,
        }
    }

    /// Returns `true` if `0 dB` gain makes this filter mathematically unity.
    #[inline]
    pub const fn is_unity_at_zero_db(self) -> bool {
        matches!(self, Self::Bypass | Self::Peaking | Self::LowShelf | Self::HighShelf)
    }
}

/// Returns `true` when `freq_hz` lies safely within `[MIN_FILTER_FREQ_HZ, 0.48 * sample_rate]`.
#[inline]
pub fn is_representable_frequency(freq_hz: f64, sample_rate: u32) -> bool {
    if !freq_hz.is_finite() || sample_rate == 0 {
        return false;
    }
    let max_freq = (sample_rate as f64) * NYQUIST_SAFETY_RATIO;
    freq_hz >= MIN_FILTER_FREQ_HZ && freq_hz <= max_freq
}

/// Normalized biquad coefficients for
/// `H(z) = (b0 + b1*z^-1 + b2*z^-2) / (1 + a1*z^-1 + a2*z^-2)`.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct BiquadCoeffs {
    pub b0: f64,
    pub b1: f64,
    pub b2: f64,
    pub a1: f64,
    pub a2: f64,
}

impl BiquadCoeffs {
    /// Exact unity pass-through coefficients.
    pub const IDENTITY: Self = Self {
        b0: 1.0,
        b1: 0.0,
        b2: 0.0,
        a1: 0.0,
        a2: 0.0,
    };

    /// Returns `true` if the coefficients represent exact identity pass-through.
    #[inline]
    pub fn is_identity(&self) -> bool {
        self.b0 == 1.0 && self.b1 == 0.0 && self.b2 == 0.0 && self.a1 == 0.0 && self.a2 == 0.0
    }

    /// Verifies Schur-Cohn stability for the denominator `1 + a1*z^-1 + a2*z^-2`.
    #[inline]
    pub fn is_stable(&self) -> bool {
        self.b0.is_finite()
            && self.b1.is_finite()
            && self.b2.is_finite()
            && self.a1.is_finite()
            && self.a2.is_finite()
            && self.a2.abs() < 1.0
            && self.a1.abs() < 1.0 + self.a2
    }

    /// Designs a stable RBJ Audio EQ Cookbook biquad in `f64`.
    ///
    /// - `freq_hz` is clamped to `[MIN_FILTER_FREQ_HZ, NYQUIST_SAFETY_RATIO * sample_rate]`.
    /// - `q` is clamped to `[MIN_FILTER_Q, MAX_FILTER_Q]`.
    /// - Non-finite inputs or `FilterType::Bypass` yield [`Self::IDENTITY`].
    /// - Peaking/shelf filters with `|gain_db| < 1e-9` yield [`Self::IDENTITY`].
    pub fn design(
        filter_type: FilterType,
        sample_rate: u32,
        freq_hz: f64,
        q: f64,
        gain_db: f64,
    ) -> Self {
        if matches!(filter_type, FilterType::Bypass)
            || sample_rate == 0
            || !freq_hz.is_finite()
            || !q.is_finite()
            || !gain_db.is_finite()
        {
            return Self::IDENTITY;
        }

        if filter_type.is_unity_at_zero_db() && gain_db.abs() < 1.0e-9 {
            return Self::IDENTITY;
        }

        let fs = sample_rate as f64;
        let max_freq = (fs * NYQUIST_SAFETY_RATIO).max(MIN_FILTER_FREQ_HZ);
        let f0 = freq_hz.clamp(MIN_FILTER_FREQ_HZ, max_freq);
        let safe_q = q.clamp(MIN_FILTER_Q, MAX_FILTER_Q);

        let w0 = 2.0 * PI * f0 / fs;
        let (sin_w0, cos_w0) = w0.sin_cos();
        let alpha = sin_w0 / (2.0 * safe_q);

        let (raw_b0, raw_b1, raw_b2, raw_a0, raw_a1, raw_a2) = match filter_type {
            FilterType::Bypass => return Self::IDENTITY,
            FilterType::LowPass => {
                let one_minus_cos = 1.0 - cos_w0;
                (
                    one_minus_cos * 0.5,
                    one_minus_cos,
                    one_minus_cos * 0.5,
                    1.0 + alpha,
                    -2.0 * cos_w0,
                    1.0 - alpha,
                )
            }
            FilterType::HighPass => {
                let one_plus_cos = 1.0 + cos_w0;
                (
                    one_plus_cos * 0.5,
                    -one_plus_cos,
                    one_plus_cos * 0.5,
                    1.0 + alpha,
                    -2.0 * cos_w0,
                    1.0 - alpha,
                )
            }
            FilterType::BandPass => (
                alpha,
                0.0,
                -alpha,
                1.0 + alpha,
                -2.0 * cos_w0,
                1.0 - alpha,
            ),
            FilterType::Notch => (
                1.0,
                -2.0 * cos_w0,
                1.0,
                1.0 + alpha,
                -2.0 * cos_w0,
                1.0 - alpha,
            ),
            FilterType::AllPass => (
                1.0 - alpha,
                -2.0 * cos_w0,
                1.0 + alpha,
                1.0 + alpha,
                -2.0 * cos_w0,
                1.0 - alpha,
            ),
            FilterType::Peaking => {
                let a = 10.0_f64.powf(gain_db / 40.0);
                let alpha_mul_a = alpha * a;
                let alpha_div_a = alpha / a;
                (
                    1.0 + alpha_mul_a,
                    -2.0 * cos_w0,
                    1.0 - alpha_mul_a,
                    1.0 + alpha_div_a,
                    -2.0 * cos_w0,
                    1.0 - alpha_div_a,
                )
            }
            FilterType::LowShelf => {
                let a = 10.0_f64.powf(gain_db / 40.0);
                let beta = 2.0 * a.sqrt() * alpha;
                let a_plus_1 = a + 1.0;
                let a_minus_1 = a - 1.0;
                let a_minus_1_cos = a_minus_1 * cos_w0;
                let a_plus_1_cos = a_plus_1 * cos_w0;
                (
                    a * (a_plus_1 - a_minus_1_cos + beta),
                    2.0 * a * (a_minus_1 - a_plus_1_cos),
                    a * (a_plus_1 - a_minus_1_cos - beta),
                    a_plus_1 + a_minus_1_cos + beta,
                    -2.0 * (a_minus_1 + a_plus_1_cos),
                    a_plus_1 + a_minus_1_cos - beta,
                )
            }
            FilterType::HighShelf => {
                let a = 10.0_f64.powf(gain_db / 40.0);
                let beta = 2.0 * a.sqrt() * alpha;
                let a_plus_1 = a + 1.0;
                let a_minus_1 = a - 1.0;
                let a_minus_1_cos = a_minus_1 * cos_w0;
                let a_plus_1_cos = a_plus_1 * cos_w0;
                (
                    a * (a_plus_1 + a_minus_1_cos + beta),
                    -2.0 * a * (a_minus_1 + a_plus_1_cos),
                    a * (a_plus_1 + a_minus_1_cos - beta),
                    a_plus_1 - a_minus_1_cos + beta,
                    2.0 * (a_minus_1 - a_plus_1_cos),
                    a_plus_1 - a_minus_1_cos - beta,
                )
            }
        };

        if !raw_a0.is_finite() || raw_a0.abs() < 1.0e-12 {
            return Self::IDENTITY;
        }
        let inv_a0 = 1.0 / raw_a0;
        let coeffs = Self {
            b0: raw_b0 * inv_a0,
            b1: raw_b1 * inv_a0,
            b2: raw_b2 * inv_a0,
            a1: raw_a1 * inv_a0,
            a2: raw_a2 * inv_a0,
        };
        if coeffs.is_stable() {
            coeffs
        } else {
            Self::IDENTITY
        }
    }

    /// Designs a cascaded multi-stage biquad filter (`slope_order` in `1..=4`,
    /// corresponding to 12 / 24 / 36 / 48 dB/oct roll-off for LP/HP or steeper
    /// mastering shelves/bells). Returns `(stages, active_stage_count)`.
    pub fn design_cascade(
        filter_type: FilterType,
        sample_rate: u32,
        freq_hz: f64,
        q: f64,
        gain_db: f64,
        slope_order: u8,
    ) -> ([Self; 4], usize) {
        let mut stages = [Self::IDENTITY; 4];
        let count = (slope_order.clamp(1, 4)) as usize;
        if matches!(filter_type, FilterType::Bypass)
            || (filter_type.is_unity_at_zero_db() && gain_db.abs() < 1.0e-9)
        {
            return (stages, 0);
        }
        if count == 1 {
            stages[0] = Self::design(filter_type, sample_rate, freq_hz, q, gain_db);
            return (stages, if stages[0].is_identity() { 0 } else { 1 });
        }
        let bw_scale = (q / std::f64::consts::FRAC_1_SQRT_2).clamp(0.25, 4.0);
        let stage_gain = if filter_type.is_unity_at_zero_db() {
            gain_db / (count as f64)
        } else {
            0.0
        };
        for k in 0..count {
            let stage_q = match filter_type {
                FilterType::LowPass | FilterType::HighPass => {
                    // Butterworth N-stage pole Q distribution (2*count total poles)
                    let angle = (2.0 * (k as f64) + 1.0) * PI / (4.0 * (count as f64));
                    let butter_q = 1.0 / (2.0 * angle.cos().max(1.0e-4));
                    // Apply user resonance trim gently on the sharpest pole stage
                    if k + 1 == count {
                        (butter_q * bw_scale).clamp(MIN_FILTER_Q, MAX_FILTER_Q)
                    } else {
                        butter_q.clamp(MIN_FILTER_Q, MAX_FILTER_Q)
                    }
                }
                _ => q,
            };
            stages[k] = Self::design(filter_type, sample_rate, freq_hz, stage_q, stage_gain);
        }
        (stages, count)
    }
}

/// Per-channel Transposed Direct Form II delay state in `f64`.
#[derive(Debug, Clone, Copy, Default)]
pub struct BiquadState {
    pub z1: f64,
    pub z2: f64,
}

impl BiquadState {
    /// Clears delay states to exact zero.
    #[inline]
    pub fn reset(&mut self) {
        self.z1 = 0.0;
        self.z2 = 0.0;
    }

    /// Largest absolute delay-line magnitude (used to ensure ringing has
    /// decayed before entering flat-skip).
    #[inline]
    pub fn max_abs(&self) -> f64 {
        self.z1.abs().max(self.z2.abs())
    }

    /// Processes a single sample through `coeffs` in TDF-II.
    ///
    /// Guards against non-finite corruption by resetting state if an output
    /// ever becomes non-finite, and flushes tiny denormal states to `0.0`.
    #[inline]
    pub fn process_sample(&mut self, coeffs: &BiquadCoeffs, x: f64) -> f64 {
        let safe_x = if x.is_finite() { x } else { 0.0 };
        let y = coeffs.b0 * safe_x + self.z1;
        if !y.is_finite() {
            self.reset();
            return 0.0;
        }
        let mut next_z1 = coeffs.b1 * safe_x - coeffs.a1 * y + self.z2;
        let mut next_z2 = coeffs.b2 * safe_x - coeffs.a2 * y;
        if !next_z1.is_finite() || !next_z2.is_finite() {
            self.reset();
            return 0.0;
        }
        if next_z1.abs() < DENORMAL_FLUSH_THRESHOLD {
            next_z1 = 0.0;
        }
        if next_z2.abs() < DENORMAL_FLUSH_THRESHOLD {
            next_z2 = 0.0;
        }
        self.z1 = next_z1;
        self.z2 = next_z2;
        y
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::f64::consts::SQRT_2;

    /// Measures steady-state gain in dB by running a real sine wave through the
    /// time-domain biquad difference equation (NOT by evaluating H(e^jw)).
    fn measure_sine_gain_db(
        coeffs: &BiquadCoeffs,
        sample_rate: u32,
        freq_hz: f64,
        settle_frames: usize,
        measure_frames: usize,
    ) -> f64 {
        let mut state = BiquadState::default();
        let fs = sample_rate as f64;
        let mut in_sq = 0.0_f64;
        let mut out_sq = 0.0_f64;
        for n in 0..(settle_frames + measure_frames) {
            let x = 0.25 * (2.0 * PI * freq_hz * (n as f64) / fs).sin();
            let y = state.process_sample(coeffs, x);
            assert!(y.is_finite());
            if n >= settle_frames {
                in_sq += x * x;
                out_sq += y * y;
            }
        }
        10.0 * (out_sq / in_sq).log10()
    }

    #[test]
    fn peaking_filter_matches_requested_gain_at_center_and_is_flat_far_away() {
        let fs = 48_000;
        let boost = BiquadCoeffs::design(FilterType::Peaking, fs, 1_000.0, 2.0, 6.0);
        let cut = BiquadCoeffs::design(FilterType::Peaking, fs, 1_000.0, 2.0, -6.0);

        // Tolerance: +/-0.05 dB allows for finite measurement window non-integer cycle leakage.
        let boost_center = measure_sine_gain_db(&boost, fs, 1_000.0, 4_800, 4_800);
        let boost_far = measure_sine_gain_db(&boost, fs, 100.0, 4_800, 4_800);
        assert!(
            (boost_center - 6.0).abs() < 0.05,
            "peaking +6 dB at center was {boost_center} dB"
        );
        assert!(
            boost_far.abs() < 0.1,
            "peaking +6 dB far from center should be near 0 dB, got {boost_far} dB"
        );

        let cut_center = measure_sine_gain_db(&cut, fs, 1_000.0, 4_800, 4_800);
        assert!(
            (cut_center + 6.0).abs() < 0.05,
            "peaking -6 dB at center was {cut_center} dB"
        );
    }

    #[test]
    fn shelf_filters_boost_or_cut_only_on_the_target_side() {
        let fs = 48_000;
        let q_butterworth = 1.0 / SQRT_2;

        // LowShelf at 200 Hz, +6 dB: 50 Hz (~2 octaves below) gets ~+6 dB, 4 kHz stays ~0 dB.
        // Tolerance 0.25 dB at 50 Hz accounts for finite shelf slope 2 octaves below corner.
        let ls = BiquadCoeffs::design(FilterType::LowShelf, fs, 200.0, q_butterworth, 6.0);
        let ls_low = measure_sine_gain_db(&ls, fs, 50.0, 9_600, 9_600);
        let ls_high = measure_sine_gain_db(&ls, fs, 4_000.0, 4_800, 4_800);
        assert!(
            (ls_low - 6.0).abs() < 0.25,
            "low shelf +6 dB at 50 Hz was {ls_low} dB"
        );
        assert!(
            ls_high.abs() < 0.1,
            "low shelf +6 dB at 4 kHz should be ~0 dB, got {ls_high} dB"
        );

        // HighShelf at 4 kHz, -6 dB: 12 kHz gets ~-6 dB, 200 Hz stays ~0 dB.
        let hs = BiquadCoeffs::design(FilterType::HighShelf, fs, 4_000.0, q_butterworth, -6.0);
        let hs_high = measure_sine_gain_db(&hs, fs, 12_000.0, 4_800, 4_800);
        let hs_low = measure_sine_gain_db(&hs, fs, 200.0, 4_800, 4_800);
        assert!(
            (hs_high + 6.0).abs() < 0.25,
            "high shelf -6 dB at 12 kHz was {hs_high} dB"
        );
        assert!(
            hs_low.abs() < 0.1,
            "high shelf -6 dB at 200 Hz should be ~0 dB, got {hs_low} dB"
        );
    }

    #[test]
    fn low_pass_and_high_pass_attenuate_stopband_and_hit_minus_3db_at_cutoff() {
        let fs = 48_000;
        let q_butterworth = 1.0 / SQRT_2;

        // 2nd-order Butterworth LPF at 1 kHz: ~0 dB at 100 Hz, -3.01 dB at 1 kHz, <-30 dB at 8 kHz.
        let lpf = BiquadCoeffs::design(FilterType::LowPass, fs, 1_000.0, q_butterworth, 0.0);
        let lpf_pass = measure_sine_gain_db(&lpf, fs, 100.0, 4_800, 4_800);
        let lpf_cut = measure_sine_gain_db(&lpf, fs, 1_000.0, 4_800, 4_800);
        let lpf_stop = measure_sine_gain_db(&lpf, fs, 8_000.0, 4_800, 4_800);
        assert!(lpf_pass.abs() < 0.1, "LPF passband was {lpf_pass} dB");
        assert!(
            (lpf_cut + 3.01).abs() < 0.1,
            "LPF cutoff expected -3.01 dB, got {lpf_cut} dB"
        );
        assert!(
            lpf_stop < -30.0,
            "LPF stopband at 8 kHz expected < -30 dB, got {lpf_stop} dB"
        );

        // 2nd-order Butterworth HPF at 1 kHz: <-30 dB at 100 Hz, -3.01 dB at 1 kHz, ~0 dB at 8 kHz.
        let hpf = BiquadCoeffs::design(FilterType::HighPass, fs, 1_000.0, q_butterworth, 0.0);
        let hpf_stop = measure_sine_gain_db(&hpf, fs, 100.0, 4_800, 4_800);
        let hpf_cut = measure_sine_gain_db(&hpf, fs, 1_000.0, 4_800, 4_800);
        let hpf_pass = measure_sine_gain_db(&hpf, fs, 8_000.0, 4_800, 4_800);
        assert!(
            hpf_stop < -30.0,
            "HPF stopband at 100 Hz expected < -30 dB, got {hpf_stop} dB"
        );
        assert!(
            (hpf_cut + 3.01).abs() < 0.1,
            "HPF cutoff expected -3.01 dB, got {hpf_cut} dB"
        );
        assert!(hpf_pass.abs() < 0.1, "HPF passband was {hpf_pass} dB");
    }

    #[test]
    fn nyquist_clamping_and_extreme_sample_rates_remain_strictly_stable() {
        let all_types = [
            FilterType::Peaking,
            FilterType::LowShelf,
            FilterType::HighShelf,
            FilterType::LowPass,
            FilterType::HighPass,
        ];
        for &fs in &[8_000_u32, 44_100, 48_000, 96_000, 384_000] {
            for &ft in &all_types {
                for &freq in &[1.0, 20.0, 1_000.0, 20_000.0, 100_000.0, 1_000_000.0] {
                    for &q in &[0.05, 0.3, 1.0, 4.0, 10.0] {
                        for &gain in &[-12.0, 0.0, 12.0] {
                            let c = BiquadCoeffs::design(ft, fs, freq, q, gain);
                            assert!(
                                c.is_stable(),
                                "Unstable coeffs for {ft:?} fs={fs} f={freq} q={q} g={gain}: {c:?}"
                            );
                        }
                    }
                }
            }
        }

        // At 8 kHz, 4 kHz and above are NOT representable (0.48 * 8000 = 3840 Hz).
        assert!(is_representable_frequency(3_150.0, 8_000));
        assert!(!is_representable_frequency(4_000.0, 8_000));
        // At 44.1 kHz, 20 kHz IS representable (0.48 * 44100 = 21168 Hz).
        assert!(is_representable_frequency(20_000.0, 44_100));
    }

    #[test]
    fn biquad_state_recovers_from_non_finite_samples() {
        let c = BiquadCoeffs::design(FilterType::Peaking, 48_000, 1_000.0, 2.0, 6.0);
        let mut s = BiquadState::default();
        assert_eq!(s.process_sample(&c, f64::NAN), 0.0);
        assert_eq!(s.process_sample(&c, f64::INFINITY), 0.0);
        assert_eq!(s.process_sample(&c, f64::NEG_INFINITY), 0.0);
        let out = s.process_sample(&c, 0.5);
        assert!(out.is_finite() && out.abs() > 0.1);
    }

    #[test]
    fn measured_frequency_response_matches_rbj_analytic_magnitude_across_types_and_gains() {
        let fs = 48_000_u32;
        let q_bw = 1.0 / SQRT_2;
        let configs = [
            (FilterType::Peaking, 1_000.0, 1.4, 12.0),
            (FilterType::Peaking, 1_000.0, 2.0, 6.0),
            (FilterType::Peaking, 1_000.0, 2.0, -6.0),
            (FilterType::Peaking, 250.0, 0.8, -12.0),
            (FilterType::LowShelf, 250.0, q_bw, 6.0),
            (FilterType::LowShelf, 250.0, q_bw, -6.0),
            (FilterType::HighShelf, 4_000.0, q_bw, 6.0),
            (FilterType::HighShelf, 4_000.0, q_bw, -6.0),
            (FilterType::LowPass, 2_000.0, q_bw, 0.0),
            (FilterType::HighPass, 1_000.0, q_bw, 0.0),
        ];
        // All probe frequencies divide 48_000 Hz into an exact integer number of cycles
        // over 9_600 frames (0.2 s), keeping DFT/RMS spectral leakage negligible.
        let probe_freqs = [60.0, 200.0, 500.0, 1_000.0, 2_000.0, 4_000.0, 8_000.0, 12_000.0];

        for &(ft, f0, q, gain_db) in &configs {
            let coeffs = BiquadCoeffs::design(ft, fs, f0, q, gain_db);
            for &f in &probe_freqs {
                let analytic = coeffs.magnitude_db(fs, f);
                if analytic < -45.0 {
                    // Below -45 dB finite-window settling residuals dominate; already covered by stopband test.
                    continue;
                }
                let measured = measure_sine_gain_db(&coeffs, fs, f, 9_600, 9_600);
                let tol = if analytic > -25.0 { 0.05 } else { 0.20 };
                assert!(
                    (measured - analytic).abs() <= tol,
                    "RBJ mismatch for {ft:?} (f0={f0}, q={q:.3}, g={gain_db}) @ {f} Hz: measured={measured:.4} dB vs |H(e^jw)|={analytic:.4} dB"
                );
            }
        }
    }
}

#[cfg(test)]
impl BiquadCoeffs {
    /// Evaluates the exact analytic frequency response magnitude `20 * log10(|H(e^{jw})|)`
    /// for normalized RBJ coefficients `(b0, b1, b2, a1, a2)`.
    pub(crate) fn magnitude_db(&self, sample_rate: u32, freq_hz: f64) -> f64 {
        let w = 2.0 * PI * freq_hz / (sample_rate as f64);
        let c1 = w.cos();
        let s1 = w.sin();
        let c2 = (2.0 * w).cos();
        let s2 = (2.0 * w).sin();

        let num_re = self.b0 + self.b1 * c1 + self.b2 * c2;
        let num_im = -(self.b1 * s1 + self.b2 * s2);
        let den_re = 1.0 + self.a1 * c1 + self.a2 * c2;
        let den_im = -(self.a1 * s1 + self.a2 * s2);

        let num_sq = num_re * num_re + num_im * num_im;
        let den_sq = (den_re * den_re + den_im * den_im).max(1.0e-30);
        10.0 * (num_sq / den_sq).max(1.0e-30).log10()
    }
}
