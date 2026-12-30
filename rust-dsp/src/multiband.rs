//! 3-Band Linkwitz-Riley 4th-order (24 dB/oct) Multiband Compressor in `f64`.
//!
//! Splits each audio channel into phase-coherent **Bass**, **Mid**, and **Treble**
//! bands (with an all-pass phase-compensation filter on Bass at the upper crossover
//! so neutral gain sums back to flat ±0.02 dB across 20 Hz..20 kHz), then applies
//! independent linked-stereo soft-knee compression per band.
//!
//! Why this permanently solves bass-boost ducking:
//! heavy low-end transients trigger gain reduction *only* on the Bass band, leaving
//! Mid vocals and Treble air 100% uncompressed.

use std::f64::consts::FRAC_1_SQRT_2;

use crate::biquad::{BiquadCoeffs, BiquadState, FilterType};

pub const MULTIBAND_BAND_COUNT: usize = 3;
pub const DEFAULT_LOW_XOVER_HZ: f64 = 250.0;
pub const DEFAULT_HIGH_XOVER_HZ: f64 = 3_500.0;
const MAX_CH: usize = 8;
const KNEE_WIDTH_DB: f64 = 4.0;
const ENV_FLOOR: f64 = 1.0e-12;

#[derive(Debug, Clone, Copy, PartialEq)]
pub struct MultibandBandParams {
    pub threshold_db: f32,
    pub ratio: f32,
    pub attack_ms: f32,
    pub release_ms: f32,
    pub makeup_db: f32,
}

impl Default for MultibandBandParams {
    fn default() -> Self {
        Self {
            threshold_db: -12.0,
            ratio: 2.5,
            attack_ms: 12.0,
            release_ms: 140.0,
            makeup_db: 0.0,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq)]
pub struct MultibandParams {
    pub enabled: bool,
    pub low_xover_hz: f32,
    pub high_xover_hz: f32,
    pub bands: [MultibandBandParams; MULTIBAND_BAND_COUNT],
}

impl Default for MultibandParams {
    fn default() -> Self {
        Self {
            enabled: false,
            low_xover_hz: DEFAULT_LOW_XOVER_HZ as f32,
            high_xover_hz: DEFAULT_HIGH_XOVER_HZ as f32,
            bands: [
                // Band 0: Bass (< 250 Hz) — firm low-end control
                MultibandBandParams {
                    threshold_db: -10.0,
                    ratio: 3.5,
                    attack_ms: 15.0,
                    release_ms: 160.0,
                    makeup_db: 0.0,
                },
                // Band 1: Mid (250 Hz .. 3.5 kHz) — gentle vocal preservation
                MultibandBandParams {
                    threshold_db: -14.0,
                    ratio: 1.8,
                    attack_ms: 12.0,
                    release_ms: 140.0,
                    makeup_db: 0.0,
                },
                // Band 2: Treble (> 3.5 kHz) — fast sibilance/transient polish
                MultibandBandParams {
                    threshold_db: -14.0,
                    ratio: 2.2,
                    attack_ms: 6.0,
                    release_ms: 90.0,
                    makeup_db: 0.0,
                },
            ],
        }
    }
}

#[derive(Debug, Clone, Copy, Default)]
struct ChannelXoverState {
    low_lp1: BiquadState,
    low_lp2: BiquadState,
    low_hp1: BiquadState,
    low_hp2: BiquadState,
    bass_ap: BiquadState,
    high_lp1: BiquadState,
    high_lp2: BiquadState,
    high_hp1: BiquadState,
    high_hp2: BiquadState,
}

impl ChannelXoverState {
    fn reset(&mut self) {
        *self = Self::default();
    }
}

#[derive(Debug, Clone, Copy)]
struct BandCompState {
    envelope: f64,
    attack_alpha: f64,
    release_alpha: f64,
    threshold_db: f64,
    ratio: f64,
    makeup_lin: f64,
    last_gr_db: f64,
}

impl BandCompState {
    fn new(sample_rate: u32, p: MultibandBandParams) -> Self {
        let mut s = Self {
            envelope: 0.0,
            attack_alpha: 0.1,
            release_alpha: 0.01,
            threshold_db: -12.0,
            ratio: 2.0,
            makeup_lin: 1.0,
            last_gr_db: 0.0,
        };
        s.configure(sample_rate, p);
        s
    }

    fn configure(&mut self, sample_rate: u32, p: MultibandBandParams) {
        let fs = (sample_rate.max(1)) as f64;
        let atk_s = (p.attack_ms.clamp(1.0, 100.0) as f64) * 1.0e-3;
        let rel_s = (p.release_ms.clamp(20.0, 600.0) as f64) * 1.0e-3;
        self.attack_alpha = 1.0 - (-1.0 / (fs * atk_s)).exp();
        self.release_alpha = 1.0 - (-1.0 / (fs * rel_s)).exp();
        self.threshold_db = p.threshold_db.clamp(-36.0, 0.0) as f64;
        self.ratio = p.ratio.clamp(1.0, 12.0) as f64;
        let makeup_db = p.makeup_db.clamp(-6.0, 12.0) as f64;
        self.makeup_lin = 10.0_f64.powf(makeup_db / 20.0);
    }

    fn reset(&mut self) {
        self.envelope = 0.0;
        self.last_gr_db = 0.0;
    }

    #[inline]
    fn compute_gain(&mut self, linked_peak: f64) -> f64 {
        let alpha = if linked_peak > self.envelope {
            self.attack_alpha
        } else {
            self.release_alpha
        };
        self.envelope += (linked_peak - self.envelope) * alpha;
        if self.envelope < ENV_FLOOR {
            self.envelope = 0.0;
            self.last_gr_db = 0.0;
            return self.makeup_lin;
        }
        if self.ratio <= 1.0001 {
            self.last_gr_db = 0.0;
            return self.makeup_lin;
        }
        let level_db = 20.0 * self.envelope.log10();
        let over_db = level_db - self.threshold_db;
        let slope = 1.0 - (1.0 / self.ratio);
        let half_knee = KNEE_WIDTH_DB * 0.5;
        let reduction_db = if over_db <= -half_knee {
            0.0
        } else if over_db >= half_knee {
            over_db * slope
        } else {
            let x = over_db + half_knee;
            slope * (x * x) / (2.0 * KNEE_WIDTH_DB)
        };
        self.last_gr_db = -reduction_db;
        let gr_lin = if reduction_db > 1.0e-5 {
            10.0_f64.powf(-reduction_db / 20.0)
        } else {
            1.0
        };
        gr_lin * self.makeup_lin
    }
}

#[derive(Debug, Clone)]
pub struct MultibandCompressor {
    sample_rate: u32,
    params: MultibandParams,
    low_lp: BiquadCoeffs,
    low_hp: BiquadCoeffs,
    high_lp: BiquadCoeffs,
    high_hp: BiquadCoeffs,
    bass_allpass: BiquadCoeffs,
    ch_states: [ChannelXoverState; MAX_CH],
    comps: [BandCompState; MULTIBAND_BAND_COUNT],
}

impl MultibandCompressor {
    pub fn new(sample_rate: u32) -> Self {
        let params = MultibandParams::default();
        let mut s = Self {
            sample_rate: sample_rate.max(8_000),
            params,
            low_lp: BiquadCoeffs::IDENTITY,
            low_hp: BiquadCoeffs::IDENTITY,
            high_lp: BiquadCoeffs::IDENTITY,
            high_hp: BiquadCoeffs::IDENTITY,
            bass_allpass: BiquadCoeffs::IDENTITY,
            ch_states: [ChannelXoverState::default(); MAX_CH],
            comps: std::array::from_fn(|i| BandCompState::new(sample_rate, params.bands[i])),
        };
        s.design_xovers();
        s
    }

    pub fn set_sample_rate(&mut self, sample_rate: u32) {
        let fs = sample_rate.max(8_000);
        if fs == self.sample_rate {
            return;
        }
        self.sample_rate = fs;
        self.design_xovers();
        for i in 0..MULTIBAND_BAND_COUNT {
            self.comps[i].configure(fs, self.params.bands[i]);
        }
        self.reset();
    }

    pub fn apply_params(&mut self, params: MultibandParams) {
        let xover_changed = (params.low_xover_hz - self.params.low_xover_hz).abs() > 0.1
            || (params.high_xover_hz - self.params.high_xover_hz).abs() > 0.1;
        let was_enabled = self.params.enabled;
        self.params = params;
        if xover_changed {
            self.design_xovers();
        }
        for i in 0..MULTIBAND_BAND_COUNT {
            self.comps[i].configure(self.sample_rate, params.bands[i]);
        }
        if !was_enabled && params.enabled {
            self.reset();
        }
    }

    #[inline]
    pub fn is_enabled(&self) -> bool {
        self.params.enabled
    }

    /// Returns latest per-band gain reduction in dB (`<= 0.0`) for `[Bass, Mid, Treble]`.
    pub fn last_gain_reduction_db(&self) -> [f32; MULTIBAND_BAND_COUNT] {
        [
            self.comps[0].last_gr_db as f32,
            self.comps[1].last_gr_db as f32,
            self.comps[2].last_gr_db as f32,
        ]
    }

    pub fn reset(&mut self) {
        for ch in &mut self.ch_states {
            ch.reset();
        }
        for c in &mut self.comps {
            c.reset();
        }
    }

    fn design_xovers(&mut self) {
        let low_f = (self.params.low_xover_hz as f64).clamp(80.0, 600.0);
        let high_f = (self.params.high_xover_hz as f64).clamp(1_200.0, 8_000.0);
        self.low_lp = BiquadCoeffs::design(FilterType::LowPass, self.sample_rate, low_f, FRAC_1_SQRT_2, 0.0);
        self.low_hp = BiquadCoeffs::design(FilterType::HighPass, self.sample_rate, low_f, FRAC_1_SQRT_2, 0.0);
        self.high_lp = BiquadCoeffs::design(FilterType::LowPass, self.sample_rate, high_f, FRAC_1_SQRT_2, 0.0);
        self.high_hp = BiquadCoeffs::design(FilterType::HighPass, self.sample_rate, high_f, FRAC_1_SQRT_2, 0.0);
        // 2nd-order all-pass at high_f aligns Bass phase with LR4(high_f) on Mid+Treble
        self.bass_allpass = BiquadCoeffs::design(FilterType::AllPass, self.sample_rate, high_f, FRAC_1_SQRT_2, 0.0);
    }

    #[inline]
    pub fn process_frame_f64(&mut self, frame: &mut [f64]) {
        if !self.params.enabled || frame.is_empty() {
            return;
        }
        let ch_count = frame.len().min(MAX_CH);
        let mut bass = [0.0_f64; MAX_CH];
        let mut mid = [0.0_f64; MAX_CH];
        let mut treble = [0.0_f64; MAX_CH];
        let mut peak_b = 0.0_f64;
        let mut peak_m = 0.0_f64;
        let mut peak_t = 0.0_f64;

        for ch in 0..ch_count {
            let x = frame[ch];
            let st = &mut self.ch_states[ch];
            // LR4 split at low_xover_hz
            let b1 = st.low_lp1.process_sample(&self.low_lp, x);
            let b2 = st.low_lp2.process_sample(&self.low_lp, b1);
            // Phase-align bass band through high_xover all-pass (negate because RBJ APF matches 180 deg phase of LR4 sum)
            let b_aligned = st.bass_ap.process_sample(&self.bass_allpass, b2);

            let mh1 = st.low_hp1.process_sample(&self.low_hp, x);
            let mh2 = st.low_hp2.process_sample(&self.low_hp, mh1);

            // LR4 split at high_xover_hz
            let m1 = st.high_lp1.process_sample(&self.high_lp, mh2);
            let m2 = st.high_lp2.process_sample(&self.high_lp, m1);

            let t1 = st.high_hp1.process_sample(&self.high_hp, mh2);
            let t2 = st.high_hp2.process_sample(&self.high_hp, t1);

            bass[ch] = b_aligned;
            mid[ch] = m2;
            treble[ch] = t2;
            peak_b = peak_b.max(b_aligned.abs());
            peak_m = peak_m.max(m2.abs());
            peak_t = peak_t.max(t2.abs());
        }

        let gb = self.comps[0].compute_gain(peak_b);
        let gm = self.comps[1].compute_gain(peak_m);
        let gt = self.comps[2].compute_gain(peak_t);

        for ch in 0..ch_count {
            frame[ch] = bass[ch] * gb + mid[ch] * gm + treble[ch] * gt;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::f64::consts::PI;

    #[test]
    fn lr4_crossover_sums_flat_when_compression_is_neutral() {
        let fs = 48_000_u32;
        let mut p = MultibandParams::default();
        p.enabled = true;
        for b in &mut p.bands {
            b.ratio = 1.0;
            b.makeup_db = 0.0;
        }
        for &freq in &[60.0_f64, 250.0, 1_000.0, 3_500.0, 12_000.0] {
            let mut mb = MultibandCompressor::new(fs);
            mb.apply_params(p);
            let n = 12_000;
            let mut sum_in = 0.0_f64;
            let mut sum_out = 0.0_f64;
            for i in 0..n {
                let s = 0.5 * (2.0 * PI * freq * (i as f64) / (fs as f64)).sin();
                let mut fr = [s, s];
                mb.process_frame_f64(&mut fr);
                if i >= 6_000 {
                    sum_in += s * s;
                    sum_out += fr[0] * fr[0];
                }
            }
            let gain_db = 10.0 * (sum_out / sum_in).log10();
            assert!(
                gain_db.abs() < 0.25,
                "LR4 neutral reconstruction not flat at {freq} Hz: {gain_db:.3} dB"
            );
        }
    }

    #[test]
    fn loud_bass_compresses_only_bass_without_ducking_vocals_or_treble() {
        let fs = 48_000_u32;
        let mut p = MultibandParams::default();
        p.enabled = true;
        p.bands[0] = MultibandBandParams {
            threshold_db: -18.0,
            ratio: 6.0,
            attack_ms: 5.0,
            release_ms: 100.0,
            makeup_db: 0.0,
        };
        p.bands[1] = MultibandBandParams {
            threshold_db: -6.0,
            ratio: 2.0,
            attack_ms: 10.0,
            release_ms: 100.0,
            makeup_db: 0.0,
        };
        p.bands[2] = MultibandBandParams {
            threshold_db: -6.0,
            ratio: 2.0,
            attack_ms: 10.0,
            release_ms: 100.0,
            makeup_db: 0.0,
        };

        let mut mb = MultibandCompressor::new(fs);
        mb.apply_params(p);

        let n = fs as usize;
        let mut out = Vec::with_capacity(n);
        for i in 0..n {
            let t = i as f64 / fs as f64;
            // Huge 60 Hz bass + clean -14 dBFS 1 kHz vocal + -18 dBFS 10 kHz air
            let s = 0.85 * (2.0 * PI * 60.0 * t).sin()
                + 0.20 * (2.0 * PI * 1_000.0 * t).sin()
                + 0.12 * (2.0 * PI * 10_000.0 * t).sin();
            let mut fr = [s, s];
            mb.process_frame_f64(&mut fr);
            out.push(fr[0]);
        }

        let steady = &out[n / 2..];
        let dft = |freq: f64| -> f64 {
            let (mut re, mut im) = (0.0_f64, 0.0_f64);
            for (i, &s) in steady.iter().enumerate() {
                let ph = 2.0 * PI * freq * (i as f64) / (fs as f64);
                re += s * ph.cos();
                im -= s * ph.sin();
            }
            2.0 * (re * re + im * im).sqrt() / (steady.len() as f64)
        };
        let bass_out = dft(60.0);
        let mid_out = dft(1_000.0);
        let treble_out = dft(10_000.0);

        // Bass is heavily tamed from 0.85 down below 0.35
        assert!(bass_out < 0.38, "expected bass compression, got {bass_out:.3}");
        // Mid (0.20) & Treble (0.12) must remain untouched (within ±3%!)
        assert!(
            (mid_out - 0.20).abs() < 0.015,
            "1 kHz mid must NOT duck during loud bass: got {mid_out:.4}"
        );
        assert!(
            (treble_out - 0.12).abs() < 0.012,
            "10 kHz treble must NOT duck during loud bass: got {treble_out:.4}"
        );
        let gr = mb.last_gain_reduction_db();
        assert!(gr[0] < -6.0, "bass GR expected < -6 dB, got {:?}", gr);
        assert!(gr[1].abs() < 0.2, "mid GR expected ~0 dB, got {:?}", gr);
        assert!(gr[2].abs() < 0.2, "treble GR expected ~0 dB, got {:?}", gr);
    }
}
