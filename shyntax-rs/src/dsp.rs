//! Pure-Rust DSP chain: preamp -> 31-band RBJ peaking EQ -> low-shelf bass boost -> linked peak limiter.

use std::f32::consts::PI;

pub const BAND_COUNT: usize = 31;
pub const TEN_BAND_INDICES: [usize; 10] = [2, 5, 8, 11, 14, 17, 20, 23, 26, 29];
pub const TEN_BAND_LABELS: [&str; 10] = ["31", "63", "125", "250", "500", "1k", "2k", "4k", "8k", "16k"];

/// 31 ISO 1/3-octave center frequencies matching EqualizerDialog.kt.
pub const EQ_FREQS: [f32; BAND_COUNT] = [
    20.0, 25.0, 31.5, 40.0, 50.0, 63.0, 80.0, 100.0, 125.0, 160.0, 200.0, 250.0, 315.0, 400.0,
    500.0, 630.0, 800.0, 1000.0, 1250.0, 1600.0, 2000.0, 2500.0, 3150.0, 4000.0, 5000.0, 6300.0,
    8000.0, 10000.0, 12500.0, 16000.0, 20000.0,
];

pub const EQ_LABELS: [&str; BAND_COUNT] = [
    "20", "25", "31", "40", "50", "63", "80", "100", "125", "160", "200", "250", "315", "400",
    "500", "630", "800", "1k", "1.25k", "1.6k", "2k", "2.5k", "3.15k", "4k", "5k", "6.3k", "8k",
    "10k", "12.5k", "16k", "20k",
];

pub const PRESETS: &[(&str, [f32; 10])] = &[
    ("Flat", [0.0; 10]),
    ("Bass", [6.0, 5.0, 3.5, 1.5, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0]),
    ("Treble", [0.0, 0.0, 0.0, 0.0, 0.0, 1.0, 2.5, 4.0, 5.5, 6.0]),
    ("Vocal", [-2.0, -1.5, -0.5, 1.0, 3.0, 4.0, 3.0, 1.0, -0.5, -1.5]),
    ("Rock", [4.5, 3.5, 2.0, -0.5, -1.5, -0.5, 2.0, 3.5, 4.5, 4.5]),
    ("Jazz", [3.0, 2.5, 1.5, 1.0, -1.0, -1.0, 0.0, 1.5, 2.5, 3.0]),
    ("Pop", [-1.0, 1.5, 3.0, 3.5, 1.5, -0.5, -1.0, 1.0, 2.5, 3.0]),
    ("Classical", [3.5, 2.5, 1.5, 0.0, -1.0, -1.0, 0.0, 1.5, 2.5, 3.5]),
    ("Electronic", [5.0, 4.0, 1.0, -1.0, -2.0, 0.0, 2.0, 4.0, 5.0, 4.0]),
    ("Acoustic", [3.0, 2.0, 1.0, 1.0, 2.0, 2.0, 3.0, 3.0, 2.0, 1.0]),
];

/// Parse a user-typed dB string (accepts both '.' and ',' decimals, optional '+' or 'dB' suffix)
/// and clamp cleanly to `[-12.0, 12.0]`.
pub fn parse_db_input(raw: &str) -> Option<f32> {
    let cleaned = raw
        .trim()
        .trim_end_matches("dB")
        .trim_end_matches("db")
        .trim_end_matches("DB")
        .trim()
        .replace(',', ".");
    let parsed: f32 = cleaned.parse().ok()?;
    if !parsed.is_finite() {
        return None;
    }
    let clamped = parsed.clamp(-12.0, 12.0);
    let rounded = (clamped * 10.0).round() / 10.0;
    Some(if rounded.abs() < 0.05 { 0.0 } else { rounded })
}

/// Compute recommended negative preamp dB to prevent digital clipping for the active bands.
pub fn recommended_auto_preamp_db(bands: &[f32; BAND_COUNT], view_31: bool) -> f32 {
    let max_boost = if view_31 {
        bands.iter().copied().fold(0.0_f32, f32::max)
    } else {
        TEN_BAND_INDICES
            .iter()
            .map(|&idx| bands[idx])
            .fold(0.0_f32, f32::max)
    };
    let target = (-max_boost).clamp(-12.0, 0.0);
    ((target * 2.0).round() / 2.0).clamp(-12.0, 0.0)
}

/// Interpolate a 10-band preset curve smoothly across all 31 bands.
pub fn expand_10_to_31(curve: &[f32; 10]) -> [f32; BAND_COUNT] {
    let mut out = [0.0; BAND_COUNT];
    for (i, slot) in out.iter_mut().enumerate() {
        let pos = (i as f32 / (BAND_COUNT - 1) as f32) * 9.0;
        let lo = pos.floor() as usize;
        let hi = (lo + 1).min(9);
        let t = pos - lo as f32;
        *slot = curve[lo] * (1.0 - t) + curve[hi] * t;
    }
    out
}

/// Export the 31-band EQ curve into standard Equalizer APO / AutoEQ `GraphicEQ:` format.
pub fn export_graphic_eq(bands: &[f32; BAND_COUNT]) -> String {
    let pairs: Vec<String> = EQ_FREQS
        .iter()
        .zip(bands.iter())
        .map(|(&freq, &db)| {
            let f_str = if (freq - freq.round()).abs() < 1e-3 {
                format!("{}", freq.round() as i32)
            } else {
                format!("{freq:.1}")
            };
            let db_clean = if db.abs() < 0.05 { 0.0 } else { db };
            format!("{f_str} {db_clean:.1}")
        })
        .collect();
    format!("GraphicEQ: {}", pairs.join("; "))
}

/// Parse an AutoEQ / Equalizer APO `GraphicEQ:` string (or `freq gain; ...` / `freq:gain` pairs)
/// and log-frequency interpolate it onto the 31 ISO graphic EQ bands.
pub fn parse_graphic_eq(raw: &str) -> Option<[f32; BAND_COUNT]> {
    let body = raw
        .trim()
        .strip_prefix("GraphicEQ:")
        .or_else(|| raw.trim().strip_prefix("graphiceq:"))
        .unwrap_or(raw.trim());

    let mut points: Vec<(f32, f32)> = Vec::new();
    for entry in body.split([';', '\n', ',']) {
        let cleaned = entry.trim();
        if cleaned.is_empty() {
            continue;
        }
        let tokens: Vec<&str> = cleaned
            .split(|c: char| c.is_whitespace() || c == ':')
            .filter(|s| !s.is_empty())
            .collect();
        if tokens.len() < 2 {
            continue;
        }
        let freq_raw = tokens[0].trim_end_matches("Hz").trim_end_matches("hz");
        let freq = if let Some(khz) = freq_raw
            .strip_suffix('k')
            .or_else(|| freq_raw.strip_suffix('K'))
        {
            khz.replace(',', ".").parse::<f32>().ok().map(|v| v * 1000.0)
        } else {
            freq_raw.replace(',', ".").parse::<f32>().ok()
        };
        let gain = parse_db_input(tokens[1]);
        if let (Some(f), Some(g)) = (freq, gain) {
            if f.is_finite() && f >= 5.0 && f <= 40_000.0 {
                points.push((f, g));
            }
        }
    }

    if points.is_empty() {
        return None;
    }
    points.sort_by(|a, b| a.0.total_cmp(&b.0));

    let mut out = [0.0_f32; BAND_COUNT];
    for (i, &target_f) in EQ_FREQS.iter().enumerate() {
        let log_t = target_f.ln();
        let val = if target_f <= points[0].0 {
            points[0].1
        } else if target_f >= points[points.len() - 1].0 {
            points[points.len() - 1].1
        } else {
            let mut interp = 0.0_f32;
            for win in points.windows(2) {
                let (f0, g0) = win[0];
                let (f1, g1) = win[1];
                if target_f >= f0 && target_f <= f1 {
                    let denom = (f1.ln() - f0.ln()).max(1e-6);
                    let alpha = ((log_t - f0.ln()) / denom).clamp(0.0, 1.0);
                    interp = g0 + (g1 - g0) * alpha;
                    break;
                }
            }
            interp
        };
        let rounded = (val.clamp(-12.0, 12.0) * 10.0).round() / 10.0;
        out[i] = if rounded.abs() < 0.05 { 0.0 } else { rounded };
    }
    Some(out)
}

#[derive(Clone, Debug, PartialEq)]
pub struct DspParams {
    pub eq_enabled: bool,
    pub limiter_enabled: bool,
    pub preamp_db: f32,
    pub bass_boost_pct: f32,
    pub treble_pct: f32,
    pub stereo_width_pct: f32,
    pub loudness_pct: f32,
    pub bands_db: [f32; BAND_COUNT],
}

impl Default for DspParams {
    fn default() -> Self {
        Self {
            eq_enabled: true,
            limiter_enabled: false,
            preamp_db: 0.0,
            bass_boost_pct: 0.0,
            treble_pct: 0.0,
            stereo_width_pct: 100.0,
            loudness_pct: 0.0,
            bands_db: [0.0; BAND_COUNT],
        }
    }
}

#[derive(Clone, Copy)]
struct Biquad {
    b0: f32,
    b1: f32,
    b2: f32,
    a1: f32,
    a2: f32,
    z1: [f32; 2],
    z2: [f32; 2],
}

impl Default for Biquad {
    fn default() -> Self {
        Self {
            b0: 1.0,
            b1: 0.0,
            b2: 0.0,
            a1: 0.0,
            a2: 0.0,
            z1: [0.0; 2],
            z2: [0.0; 2],
        }
    }
}

impl Biquad {
    fn set_peaking(&mut self, freq: f32, sample_rate: f32, q: f32, gain_db: f32) {
        if gain_db.abs() < 0.01 || freq >= sample_rate * 0.49 {
            self.b0 = 1.0;
            self.b1 = 0.0;
            self.b2 = 0.0;
            self.a1 = 0.0;
            self.a2 = 0.0;
            return;
        }
        let a = 10.0_f32.powf(gain_db / 40.0);
        let w0 = 2.0 * PI * freq / sample_rate;
        let alpha = w0.sin() / (2.0 * q);
        let cos_w0 = w0.cos();

        let b0 = 1.0 + alpha * a;
        let b1 = -2.0 * cos_w0;
        let b2 = 1.0 - alpha * a;
        let a0 = 1.0 + alpha / a;
        let a1 = -2.0 * cos_w0;
        let a2 = 1.0 - alpha / a;

        self.b0 = b0 / a0;
        self.b1 = b1 / a0;
        self.b2 = b2 / a0;
        self.a1 = a1 / a0;
        self.a2 = a2 / a0;
    }

    fn set_low_shelf(&mut self, freq: f32, sample_rate: f32, gain_db: f32) {
        if gain_db.abs() < 0.01 || freq >= sample_rate * 0.49 {
            self.b0 = 1.0;
            self.b1 = 0.0;
            self.b2 = 0.0;
            self.a1 = 0.0;
            self.a2 = 0.0;
            return;
        }
        let a = 10.0_f32.powf(gain_db / 40.0);
        let w0 = 2.0 * PI * freq / sample_rate;
        let cos_w0 = w0.cos();
        let sin_w0 = w0.sin();
        let alpha = sin_w0 / 2.0 * 2.0_f32.sqrt();
        let two_sqrt_a_alpha = 2.0 * a.sqrt() * alpha;

        let b0 = a * ((a + 1.0) - (a - 1.0) * cos_w0 + two_sqrt_a_alpha);
        let b1 = 2.0 * a * ((a - 1.0) - (a + 1.0) * cos_w0);
        let b2 = a * ((a + 1.0) - (a - 1.0) * cos_w0 - two_sqrt_a_alpha);
        let a0 = (a + 1.0) + (a - 1.0) * cos_w0 + two_sqrt_a_alpha;
        let a1 = -2.0 * ((a - 1.0) + (a + 1.0) * cos_w0);
        let a2 = (a + 1.0) + (a - 1.0) * cos_w0 - two_sqrt_a_alpha;

        self.b0 = b0 / a0;
        self.b1 = b1 / a0;
        self.b2 = b2 / a0;
        self.a1 = a1 / a0;
        self.a2 = a2 / a0;
    }

    fn set_high_shelf(&mut self, freq: f32, sample_rate: f32, gain_db: f32) {
        if gain_db.abs() < 0.01 || freq >= sample_rate * 0.49 {
            self.b0 = 1.0;
            self.b1 = 0.0;
            self.b2 = 0.0;
            self.a1 = 0.0;
            self.a2 = 0.0;
            return;
        }
        let a = 10.0_f32.powf(gain_db / 40.0);
        let w0 = 2.0 * PI * freq / sample_rate;
        let cos_w0 = w0.cos();
        let sin_w0 = w0.sin();
        let alpha = sin_w0 / 2.0 * 2.0_f32.sqrt();
        let two_sqrt_a_alpha = 2.0 * a.sqrt() * alpha;

        let b0 = a * ((a + 1.0) + (a - 1.0) * cos_w0 + two_sqrt_a_alpha);
        let b1 = -2.0 * a * ((a - 1.0) + (a + 1.0) * cos_w0);
        let b2 = a * ((a + 1.0) + (a - 1.0) * cos_w0 - two_sqrt_a_alpha);
        let a0 = (a + 1.0) - (a - 1.0) * cos_w0 + two_sqrt_a_alpha;
        let a1 = 2.0 * ((a - 1.0) - (a + 1.0) * cos_w0);
        let a2 = (a + 1.0) - (a - 1.0) * cos_w0 - two_sqrt_a_alpha;

        self.b0 = b0 / a0;
        self.b1 = b1 / a0;
        self.b2 = b2 / a0;
        self.a1 = a1 / a0;
        self.a2 = a2 / a0;
    }

    #[inline]
    fn process(&mut self, x: f32, ch: usize) -> f32 {
        let y = self.b0 * x + self.z1[ch];
        self.z1[ch] = self.b1 * x - self.a1 * y + self.z2[ch];
        self.z2[ch] = self.b2 * x - self.a2 * y;
        y
    }

    fn reset(&mut self) {
        self.z1 = [0.0; 2];
        self.z2 = [0.0; 2];
    }
}

pub struct DspEngine {
    sample_rate: f32,
    bands: [Biquad; BAND_COUNT],
    bass_shelf: Biquad,
    treble_shelf: Biquad,
    preamp_lin: f32,
    stereo_width: f32,
    loudness_lin: f32,
    eq_enabled: bool,
    limiter_enabled: bool,
    limiter_gain: f32,
    release_coeff: f32,
    last_params: DspParams,
}

impl DspEngine {
    pub fn new(sample_rate: u32) -> Self {
        let sr = sample_rate.max(8000) as f32;
        Self {
            sample_rate: sr,
            bands: [Biquad::default(); BAND_COUNT],
            bass_shelf: Biquad::default(),
            treble_shelf: Biquad::default(),
            preamp_lin: 1.0,
            stereo_width: 1.0,
            loudness_lin: 1.0,
            eq_enabled: true,
            limiter_enabled: false,
            limiter_gain: 1.0,
            release_coeff: (-1.0 / (sr * 0.050)).exp(),
            last_params: DspParams::default(),
        }
    }

    pub fn set_sample_rate(&mut self, sample_rate: u32) {
        let sr = sample_rate.max(8000) as f32;
        if (sr - self.sample_rate).abs() < 1.0 {
            return;
        }
        self.sample_rate = sr;
        self.release_coeff = (-1.0 / (sr * 0.050)).exp();
        self.recompute(&self.last_params.clone());
    }

    pub fn update(&mut self, params: &DspParams) {
        if *params == self.last_params {
            return;
        }
        self.recompute(params);
    }

    fn recompute(&mut self, params: &DspParams) {
        self.eq_enabled = params.eq_enabled;
        self.limiter_enabled = params.limiter_enabled;
        self.preamp_lin = 10.0_f32.powf(params.preamp_db.clamp(-12.0, 12.0) / 20.0);
        // Q ~ 4.32 approximates 1/3-octave band width.
        for i in 0..BAND_COUNT {
            self.bands[i].set_peaking(
                EQ_FREQS[i],
                self.sample_rate,
                4.32,
                params.bands_db[i].clamp(-12.0, 12.0),
            );
        }
        let bass_db = (params.bass_boost_pct.clamp(0.0, 100.0) / 100.0) * 12.0;
        self.bass_shelf.set_low_shelf(80.0, self.sample_rate, bass_db);
        let treble_db = (params.treble_pct.clamp(0.0, 100.0) / 100.0) * 10.0;
        self.treble_shelf
            .set_high_shelf(4000.0, self.sample_rate, treble_db);
        self.stereo_width = (params.stereo_width_pct.clamp(0.0, 200.0)) / 100.0;
        let loudness_db = (params.loudness_pct.clamp(0.0, 100.0) / 100.0) * 6.0;
        self.loudness_lin = 10.0_f32.powf(loudness_db / 20.0);
        self.last_params = params.clone();
    }

    pub fn reset(&mut self) {
        for b in &mut self.bands {
            b.reset();
        }
        self.bass_shelf.reset();
        self.treble_shelf.reset();
        self.limiter_gain = 1.0;
    }

    #[inline]
    pub fn process_frame(&mut self, left: f32, right: f32) -> (f32, f32) {
        let mut l = left;
        let mut r = right;

        if self.eq_enabled {
            l *= self.preamp_lin;
            r *= self.preamp_lin;
            for b in &mut self.bands {
                l = b.process(l, 0);
                r = b.process(r, 1);
            }
            l = self.bass_shelf.process(l, 0);
            r = self.bass_shelf.process(r, 1);
            l = self.treble_shelf.process(l, 0);
            r = self.treble_shelf.process(r, 1);
        }

        if (self.stereo_width - 1.0).abs() > 1e-4 {
            let mid = (l + r) * 0.5;
            let side = (l - r) * 0.5 * self.stereo_width;
            l = mid + side;
            r = mid - side;
        }

        if (self.loudness_lin - 1.0).abs() > 1e-4 {
            l *= self.loudness_lin;
            r *= self.loudness_lin;
        }

        if self.limiter_enabled {
            // Match ShyntaxLimiterProcessor.kt: -1 dBFS threshold, instant attack, 50ms release.
            const THRESHOLD: f32 = 0.891_250_9;
            let peak = l.abs().max(r.abs());
            let target = if peak > THRESHOLD {
                THRESHOLD / peak
            } else {
                1.0
            };
            self.limiter_gain = if target < self.limiter_gain {
                target
            } else {
                1.0 - (1.0 - self.limiter_gain) * self.release_coeff
            };
            l *= self.limiter_gain;
            r *= self.limiter_gain;
        } else {
            self.limiter_gain = 1.0;
        }

        (l.clamp(-1.0, 1.0), r.clamp(-1.0, 1.0))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn rms(samples: &[f32]) -> f32 {
        (samples.iter().map(|s| s * s).sum::<f32>() / samples.len() as f32).sqrt()
    }

    fn sine_wave(freq: f32, sr: u32, n: usize, amp: f32) -> Vec<f32> {
        (0..n)
            .map(|i| (2.0 * PI * freq * i as f32 / sr as f32).sin() * amp)
            .collect()
    }

    #[test]
    fn flat_eq_preserves_signal() {
        let mut dsp = DspEngine::new(48_000);
        dsp.update(&DspParams::default());
        let (l, r) = dsp.process_frame(0.5, -0.25);
        assert!((l - 0.5).abs() < 1e-5);
        assert!((r + 0.25).abs() < 1e-5);
    }

    #[test]
    fn peaking_band_boosts_target_frequency() {
        let sr = 48_000;
        let input = sine_wave(1000.0, sr, 4800, 0.2);

        let mut flat = DspEngine::new(sr);
        let mut boosted = DspEngine::new(sr);
        let mut params = DspParams::default();
        params.bands_db[17] = 6.0; // 1 kHz
        boosted.update(&params);

        let flat_out: Vec<f32> = input.iter().map(|&s| flat.process_frame(s, s).0).collect();
        let boost_out: Vec<f32> = input.iter().map(|&s| boosted.process_frame(s, s).0).collect();

        assert!(rms(&boost_out[1000..]) > rms(&flat_out[1000..]) * 1.7);
    }

    #[test]
    fn bass_boost_increases_low_frequency_energy() {
        let sr = 48_000;
        let input = sine_wave(60.0, sr, 9600, 0.2);
        let mut dsp = DspEngine::new(sr);
        let mut params = DspParams::default();
        params.bass_boost_pct = 100.0;
        dsp.update(&params);

        let out: Vec<f32> = input.iter().map(|&s| dsp.process_frame(s, s).0).collect();
        assert!(rms(&out[2000..]) > rms(&input[2000..]) * 2.0);
    }

    #[test]
    fn limiter_clamps_peaks_above_minus_1_dbfs() {
        let mut dsp = DspEngine::new(48_000);
        let params = DspParams {
            eq_enabled: false,
            limiter_enabled: true,
            ..Default::default()
        };
        dsp.update(&params);

        let (l, r) = dsp.process_frame(2.0, -1.5);
        assert!(l.abs() <= 0.892);
        assert!(r.abs() <= 0.892);
        assert!(l.is_finite() && r.is_finite());
    }

    #[test]
    fn treble_boost_increases_high_frequency_energy() {
        let sr = 48_000;
        let input = sine_wave(10_000.0, sr, 4800, 0.2);
        let mut dsp = DspEngine::new(sr);
        let mut params = DspParams::default();
        params.treble_pct = 100.0;
        dsp.update(&params);

        let out: Vec<f32> = input.iter().map(|&s| dsp.process_frame(s, s).0).collect();
        assert!(rms(&out[1000..]) > rms(&input[1000..]) * 2.0);
    }

    #[test]
    fn stereo_width_collapses_to_mono_and_widens() {
        let mut mono = DspEngine::new(48_000);
        let mut p = DspParams {
            eq_enabled: false,
            stereo_width_pct: 0.0,
            ..Default::default()
        };
        mono.update(&p);
        let (ml, mr) = mono.process_frame(0.6, 0.2);
        assert!((ml - 0.4).abs() < 1e-5 && (mr - 0.4).abs() < 1e-5);

        let mut wide = DspEngine::new(48_000);
        p.stereo_width_pct = 200.0;
        wide.update(&p);
        let (wl, wr) = wide.process_frame(0.6, 0.2);
        assert!((wl - 0.8).abs() < 1e-5 && (wr - 0.0).abs() < 1e-5);
    }

    #[test]
    fn loudness_applies_makeup_gain() {
        let mut dsp = DspEngine::new(48_000);
        dsp.update(&DspParams {
            eq_enabled: false,
            loudness_pct: 100.0,
            ..Default::default()
        });
        let (l, _) = dsp.process_frame(0.2, 0.2);
        // +6 dB is ~1.995x
        assert!((l - 0.2 * 10.0_f32.powf(6.0 / 20.0)).abs() < 1e-4);
    }

    #[test]
    fn parse_db_input_handles_decimals_commas_suffixes_and_clamping() {
        assert_eq!(parse_db_input("4.5"), Some(4.5));
        assert_eq!(parse_db_input("-3,2 dB"), Some(-3.2));
        assert_eq!(parse_db_input("+7.3"), Some(7.3));
        assert_eq!(parse_db_input("25"), Some(12.0));
        assert_eq!(parse_db_input("-99"), Some(-12.0));
        assert_eq!(parse_db_input("-0.01"), Some(0.0));
        assert_eq!(parse_db_input("abc"), None);
        assert_eq!(parse_db_input("NaN"), None);
    }

    #[test]
    fn recommended_auto_preamp_offsets_peak_boost() {
        let mut bands = [0.0; BAND_COUNT];
        bands[5] = 6.0;
        bands[17] = -3.0;
        assert!((recommended_auto_preamp_db(&bands, true) - (-6.0)).abs() < 1e-4);
        assert!((recommended_auto_preamp_db(&bands, false) - (-6.0)).abs() < 1e-4);
        assert_eq!(recommended_auto_preamp_db(&[0.0; BAND_COUNT], true), 0.0);
    }

    #[test]
    fn graphic_eq_roundtrip_and_autoeq_interpolation() {
        let mut original = [0.0_f32; BAND_COUNT];
        original[0] = 3.5;
        original[15] = -2.4;
        original[30] = 4.2;

        let exported = export_graphic_eq(&original);
        assert!(exported.starts_with("GraphicEQ: 20 3.5;"));
        let reparsed = parse_graphic_eq(&exported).expect("exported GraphicEQ should parse");
        for i in 0..BAND_COUNT {
            assert!(
                (reparsed[i] - original[i]).abs() < 0.11,
                "band {i} mismatch: got {} vs {}",
                reparsed[i],
                original[i]
            );
        }

        // Test sparse AutoEQ string with kHz suffix and colon pairs
        let sparse = "GraphicEQ: 20 6.0; 1k 0.0; 20k -6.0";
        let curve = parse_graphic_eq(sparse).expect("sparse GraphicEQ should parse");
        assert_eq!(curve[0], 6.0);
        assert!(curve[17].abs() < 0.5, "1 kHz band should be near 0 dB, got {}", curve[17]);
        assert_eq!(curve[30], -6.0);
        assert!(parse_graphic_eq("not valid eq text").is_none());
    }
}
