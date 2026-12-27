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

pub const PEQ_MAX_BANDS: usize = 10;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum PeqFilterType {
    Peaking,
    LowShelf,
    HighShelf,
}

impl PeqFilterType {
    pub fn short_code(self) -> &'static str {
        match self {
            Self::Peaking => "PK",
            Self::LowShelf => "LSC",
            Self::HighShelf => "HSC",
        }
    }

    pub fn next(self) -> Self {
        match self {
            Self::Peaking => Self::LowShelf,
            Self::LowShelf => Self::HighShelf,
            Self::HighShelf => Self::Peaking,
        }
    }
}

#[derive(Clone, Debug, PartialEq)]
pub struct PeqBand {
    pub enabled: bool,
    pub filter_type: PeqFilterType,
    pub freq_hz: f32,
    pub gain_db: f32,
    pub q: f32,
}

impl Default for PeqBand {
    fn default() -> Self {
        Self {
            enabled: true,
            filter_type: PeqFilterType::Peaking,
            freq_hz: 1000.0,
            gain_db: 0.0,
            q: 1.0,
        }
    }
}

/// Parse AutoEQ / Squiglink / Equalizer APO ParametricEQ text format:
/// `Preamp: -4.2 dB`
/// `Filter 1: ON PK Fc 105 Hz Gain 3.4 dB Q 0.71`
pub fn parse_parametric_eq(raw: &str) -> Option<(Option<f32>, Vec<PeqBand>)> {
    let mut preamp: Option<f32> = None;
    let mut bands = Vec::new();

    for line in raw.lines() {
        let trimmed = line.trim();
        if trimmed.is_empty() || trimmed.starts_with('#') {
            continue;
        }
        let lower = trimmed.to_ascii_lowercase();
        if lower.starts_with("preamp:") {
            if let Some(rest) = trimmed.split_once(':').map(|(_, v)| v) {
                preamp = parse_db_input(rest);
            }
            continue;
        }
        if !lower.starts_with("filter") {
            continue;
        }
        let Some((_, body)) = trimmed.split_once(':') else {
            continue;
        };
        let tokens: Vec<&str> = body.split_whitespace().collect();
        if tokens.len() < 6 {
            continue;
        }
        let enabled = !tokens[0].eq_ignore_ascii_case("OFF");
        let ftype = match tokens[1].to_ascii_uppercase().as_str() {
            "PK" | "PEQ" | "PEAKING" => PeqFilterType::Peaking,
            "LS" | "LSC" | "LSQ" | "LOWSHELF" => PeqFilterType::LowShelf,
            "HS" | "HSC" | "HSQ" | "HIGHSHELF" => PeqFilterType::HighShelf,
            _ => continue,
        };
        let mut freq: Option<f32> = None;
        let mut gain: Option<f32> = None;
        let mut q: Option<f32> = None;
        let mut i = 2;
        while i + 1 < tokens.len() {
            let key = tokens[i].to_ascii_lowercase();
            let val_tok = tokens[i + 1];
            if key == "fc" {
                let cleaned = val_tok.trim_end_matches("Hz").trim_end_matches("hz");
                freq = cleaned.replace(',', ".").parse::<f32>().ok();
                i += 2;
            } else if key == "gain" {
                gain = parse_db_input(val_tok);
                i += 2;
            } else if key == "q" {
                q = val_tok.replace(',', ".").parse::<f32>().ok();
                i += 2;
            } else {
                i += 1;
            }
        }
        if let (Some(f), Some(g)) = (freq, gain) {
            if f.is_finite() && f >= 10.0 && f <= 24_000.0 && bands.len() < PEQ_MAX_BANDS {
                bands.push(PeqBand {
                    enabled,
                    filter_type: ftype,
                    freq_hz: f.clamp(20.0, 20_000.0),
                    gain_db: g.clamp(-12.0, 12.0),
                    q: q.unwrap_or(1.0).clamp(0.1, 18.0),
                });
            }
        }
    }

    if bands.is_empty() && preamp.is_none() {
        None
    } else {
        Some((preamp, bands))
    }
}

/// Export Parametric EQ bands to standard AutoEQ / Equalizer APO ParametricEQ format.
pub fn export_parametric_eq(preamp_db: f32, bands: &[PeqBand]) -> String {
    let mut out = format!("Preamp: {:.1} dB\n", preamp_db);
    for (idx, b) in bands.iter().enumerate() {
        let state = if b.enabled { "ON" } else { "OFF" };
        out.push_str(&format!(
            "Filter {}: {} {} Fc {:.0} Hz Gain {:.1} dB Q {:.2}\n",
            idx + 1,
            state,
            b.filter_type.short_code(),
            b.freq_hz,
            b.gain_db,
            b.q
        ));
    }
    out
}

/// Export a complete cross-platform Shyntax Audio EQ/DSP profile JSON (Android ↔ Windows).
pub fn export_profile_json(name: &str, p: &DspParams) -> String {
    let safe_name = name.replace('\\', "\\\\").replace('"', "\\\"");
    let bands_str: Vec<String> = p.bands_db.iter().map(|v| format!("{v:.1}")).collect();
    let peq_str: Vec<String> = p
        .peq_bands
        .iter()
        .map(|b| {
            format!(
                "{{\"enabled\":{},\"type\":\"{}\",\"freq\":{:.1},\"gain\":{:.1},\"q\":{:.2}}}",
                b.enabled,
                b.filter_type.short_code(),
                b.freq_hz,
                b.gain_db,
                b.q
            )
        })
        .collect();
    format!(
        "{{\n  \"schema\": \"shyntax-eq-v2\",\n  \"name\": \"{safe_name}\",\n  \"eq_enabled\": {},\n  \"preamp_db\": {:.1},\n  \"bass_boost_pct\": {:.1},\n  \"treble_pct\": {:.1},\n  \"stereo_width_pct\": {:.1},\n  \"crossfeed_pct\": {:.1},\n  \"balance\": {:.2},\n  \"mono\": {},\n  \"loudness_pct\": {:.1},\n  \"limiter_enabled\": {},\n  \"dither_bits\": {},\n  \"peq_enabled\": {},\n  \"bands_db\": [{}],\n  \"peq_bands\": [{}]\n}}",
        p.eq_enabled,
        p.preamp_db,
        p.bass_boost_pct,
        p.treble_pct,
        p.stereo_width_pct,
        p.crossfeed_pct,
        p.balance,
        p.mono,
        p.loudness_pct,
        p.limiter_enabled,
        p.dither_bits,
        p.peq_enabled,
        bands_str.join(", "),
        peq_str.join(", ")
    )
}

/// Import a Shyntax Audio cross-platform EQ/DSP profile JSON string.
pub fn import_profile_json(raw: &str) -> Result<(String, DspParams), String> {
    if !raw.contains("bands_db") && !raw.contains("preamp_db") {
        return Err("JSON bukan profil EQ Shyntax Audio yang valid".to_string());
    }
    let mut p = DspParams::default();
    let mut name = "Imported Profile".to_string();

    if let Some(n) = extract_json_str(raw, "name") {
        if !n.trim().is_empty() {
            name = n;
        }
    }
    if let Some(v) = extract_json_bool(raw, "eq_enabled") {
        p.eq_enabled = v;
    }
    if let Some(v) = extract_json_f32(raw, "preamp_db") {
        p.preamp_db = v.clamp(-12.0, 12.0);
    }
    if let Some(v) = extract_json_f32(raw, "bass_boost_pct") {
        p.bass_boost_pct = v.clamp(0.0, 100.0);
    }
    if let Some(v) = extract_json_f32(raw, "treble_pct") {
        p.treble_pct = v.clamp(0.0, 100.0);
    }
    if let Some(v) = extract_json_f32(raw, "stereo_width_pct") {
        p.stereo_width_pct = v.clamp(0.0, 200.0);
    }
    if let Some(v) = extract_json_f32(raw, "crossfeed_pct") {
        p.crossfeed_pct = v.clamp(0.0, 100.0);
    }
    if let Some(v) = extract_json_f32(raw, "balance") {
        p.balance = v.clamp(-1.0, 1.0);
    }
    if let Some(v) = extract_json_bool(raw, "mono") {
        p.mono = v;
    }
    if let Some(v) = extract_json_f32(raw, "loudness_pct") {
        p.loudness_pct = v.clamp(0.0, 100.0);
    }
    if let Some(v) = extract_json_bool(raw, "limiter_enabled") {
        p.limiter_enabled = v;
    }
    if let Some(v) = extract_json_f32(raw, "dither_bits") {
        let bits = v.round() as u8;
        p.dither_bits = if matches!(bits, 16 | 24) { bits } else { 0 };
    }
    if let Some(v) = extract_json_bool(raw, "peq_enabled") {
        p.peq_enabled = v;
    }

    if let Some(arr) = extract_json_array(raw, "bands_db") {
        let vals: Vec<f32> = arr
            .split(',')
            .filter_map(|s| s.trim().parse::<f32>().ok())
            .collect();
        if vals.len() == 10 {
            let mut ten = [0.0_f32; 10];
            for (dst, src) in ten.iter_mut().zip(vals.iter()) {
                *dst = src.clamp(-12.0, 12.0);
            }
            p.bands_db = expand_10_to_31(&ten);
        } else {
            for (dst, src) in p.bands_db.iter_mut().zip(vals.iter()) {
                *dst = src.clamp(-12.0, 12.0);
            }
        }
    }

    if let Some(peq_arr) = extract_json_array(raw, "peq_bands") {
        p.peq_bands.clear();
        for obj in peq_arr.split('}') {
            let Some((_, body)) = obj.split_once('{') else {
                continue;
            };
            let enabled = extract_json_bool(body, "enabled").unwrap_or(true);
            let ftype = match extract_json_str(body, "type").as_deref() {
                Some("LSC") | Some("LS") => PeqFilterType::LowShelf,
                Some("HSC") | Some("HS") => PeqFilterType::HighShelf,
                _ => PeqFilterType::Peaking,
            };
            let freq = extract_json_f32(body, "freq").unwrap_or(1000.0).clamp(20.0, 20_000.0);
            let gain = extract_json_f32(body, "gain").unwrap_or(0.0).clamp(-12.0, 12.0);
            let q = extract_json_f32(body, "q").unwrap_or(1.0).clamp(0.1, 18.0);
            if p.peq_bands.len() < PEQ_MAX_BANDS {
                p.peq_bands.push(PeqBand {
                    enabled,
                    filter_type: ftype,
                    freq_hz: freq,
                    gain_db: gain,
                    q,
                });
            }
        }
    }

    Ok((name, p))
}

fn find_json_value_start<'a>(json: &'a str, key: &str) -> Option<&'a str> {
    let needle = format!("\"{key}\"");
    let pos = json.find(&needle)?;
    let rest = &json[pos + needle.len()..];
    let colon = rest.find(':')?;
    Some(rest[colon + 1..].trim_start())
}

fn extract_json_str(json: &str, key: &str) -> Option<String> {
    let rest = find_json_value_start(json, key)?;
    let mut chars = rest.chars();
    if chars.next()? != '"' {
        return None;
    }
    let mut out = String::new();
    let mut esc = false;
    for ch in chars {
        if esc {
            out.push(ch);
            esc = false;
        } else if ch == '\\' {
            esc = true;
        } else if ch == '"' {
            return Some(out);
        } else {
            out.push(ch);
        }
    }
    None
}

fn extract_json_bool(json: &str, key: &str) -> Option<bool> {
    let rest = find_json_value_start(json, key)?;
    if rest.starts_with("true") {
        Some(true)
    } else if rest.starts_with("false") {
        Some(false)
    } else {
        None
    }
}

fn extract_json_f32(json: &str, key: &str) -> Option<f32> {
    let rest = find_json_value_start(json, key)?;
    let end = rest
        .find(|c: char| !matches!(c, '0'..='9' | '.' | '-' | '+' | 'e' | 'E'))
        .unwrap_or(rest.len());
    rest[..end].parse::<f32>().ok().filter(|v| v.is_finite())
}

fn extract_json_array<'a>(json: &'a str, key: &str) -> Option<&'a str> {
    let rest = find_json_value_start(json, key)?;
    if !rest.starts_with('[') {
        return None;
    }
    let mut depth = 0usize;
    for (idx, ch) in rest.char_indices() {
        match ch {
            '[' => depth += 1,
            ']' => {
                depth = depth.saturating_sub(1);
                if depth == 0 {
                    return Some(&rest[1..idx]);
                }
            }
            _ => {}
        }
    }
    None
}

#[derive(Clone, Debug, PartialEq)]
pub struct DspParams {
    pub eq_enabled: bool,
    pub limiter_enabled: bool,
    pub preamp_db: f32,
    pub bass_boost_pct: f32,
    pub treble_pct: f32,
    pub stereo_width_pct: f32,
    pub crossfeed_pct: f32,
    pub balance: f32,
    pub mono: bool,
    pub loudness_pct: f32,
    pub dither_bits: u8,
    pub peq_enabled: bool,
    pub peq_bands: Vec<PeqBand>,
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
            crossfeed_pct: 0.0,
            balance: 0.0,
            mono: false,
            loudness_pct: 0.0,
            dither_bits: 0,
            peq_enabled: false,
            peq_bands: vec![
                PeqBand {
                    enabled: true,
                    filter_type: PeqFilterType::LowShelf,
                    freq_hz: 105.0,
                    gain_db: 0.0,
                    q: 0.71,
                },
                PeqBand {
                    enabled: true,
                    filter_type: PeqFilterType::Peaking,
                    freq_hz: 1000.0,
                    gain_db: 0.0,
                    q: 1.0,
                },
                PeqBand {
                    enabled: true,
                    filter_type: PeqFilterType::HighShelf,
                    freq_hz: 8000.0,
                    gain_db: 0.0,
                    q: 0.71,
                },
            ],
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
    fn set_identity(&mut self) {
        self.b0 = 1.0;
        self.b1 = 0.0;
        self.b2 = 0.0;
        self.a1 = 0.0;
        self.a2 = 0.0;
    }

    fn set_peaking(&mut self, freq: f32, sample_rate: f32, q: f32, gain_db: f32) {
        if gain_db.abs() < 0.01 || freq >= sample_rate * 0.49 {
            self.set_identity();
            return;
        }
        let a = 10.0_f32.powf(gain_db / 40.0);
        let w0 = 2.0 * PI * freq / sample_rate;
        let alpha = w0.sin() / (2.0 * q.max(0.1));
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

    fn set_low_shelf_q(&mut self, freq: f32, sample_rate: f32, q: f32, gain_db: f32) {
        if gain_db.abs() < 0.01 || freq >= sample_rate * 0.49 {
            self.set_identity();
            return;
        }
        let a = 10.0_f32.powf(gain_db / 40.0);
        let w0 = 2.0 * PI * freq / sample_rate;
        let cos_w0 = w0.cos();
        let sin_w0 = w0.sin();
        let alpha = sin_w0 / (2.0 * q.max(0.1));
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

    fn set_high_shelf_q(&mut self, freq: f32, sample_rate: f32, q: f32, gain_db: f32) {
        if gain_db.abs() < 0.01 || freq >= sample_rate * 0.49 {
            self.set_identity();
            return;
        }
        let a = 10.0_f32.powf(gain_db / 40.0);
        let w0 = 2.0 * PI * freq / sample_rate;
        let cos_w0 = w0.cos();
        let sin_w0 = w0.sin();
        let alpha = sin_w0 / (2.0 * q.max(0.1));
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

    fn set_low_shelf(&mut self, freq: f32, sample_rate: f32, gain_db: f32) {
        self.set_low_shelf_q(freq, sample_rate, std::f32::consts::FRAC_1_SQRT_2, gain_db);
    }

    fn set_high_shelf(&mut self, freq: f32, sample_rate: f32, gain_db: f32) {
        self.set_high_shelf_q(freq, sample_rate, std::f32::consts::FRAC_1_SQRT_2, gain_db);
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

    /// Analytical magnitude response in dB at frequency `freq_hz` for this biquad transfer function:
    /// H(z) = (b0 + b1*z^-1 + b2*z^-2) / (1 + a1*z^-1 + a2*z^-2).
    fn magnitude_db(&self, freq_hz: f32, sample_rate: f32) -> f32 {
        let w = 2.0 * PI * (freq_hz / sample_rate.max(8000.0));
        let cos1 = w.cos();
        let sin1 = w.sin();
        let cos2 = (2.0 * w).cos();
        let sin2 = (2.0 * w).sin();
        let num_re = self.b0 + self.b1 * cos1 + self.b2 * cos2;
        let num_im = -self.b1 * sin1 - self.b2 * sin2;
        let den_re = 1.0 + self.a1 * cos1 + self.a2 * cos2;
        let den_im = -self.a1 * sin1 - self.a2 * sin2;
        let mag_sq = (num_re * num_re + num_im * num_im) / (den_re * den_re + den_im * den_im).max(1e-12);
        10.0 * mag_sq.max(1e-12).log10()
    }
}

/// Evaluate the exact combined frequency response (dB) of 31-band GraphicEQ + active Parametric EQ
/// + Bass/Treble shelves across `freqs` (without preamp offset, so curves stay centered on 0 dB).
pub fn combined_response_db_curve(params: &DspParams, freqs: &[f32], sample_rate: f32) -> Vec<f32> {
    let sr = sample_rate.max(8000.0);
    let mut active_filters: Vec<Biquad> = Vec::new();

    for i in 0..BAND_COUNT {
        let g = params.bands_db[i].clamp(-12.0, 12.0);
        if g.abs() >= 0.05 {
            let mut b = Biquad::default();
            b.set_peaking(EQ_FREQS[i], sr, 4.32, g);
            active_filters.push(b);
        }
    }
    if params.peq_enabled {
        for band in params.peq_bands.iter().take(PEQ_MAX_BANDS) {
            if band.enabled && band.gain_db.abs() >= 0.05 {
                let mut b = Biquad::default();
                match band.filter_type {
                    PeqFilterType::Peaking => {
                        b.set_peaking(band.freq_hz.clamp(20.0, 20_000.0), sr, band.q.clamp(0.1, 18.0), band.gain_db.clamp(-12.0, 12.0));
                    }
                    PeqFilterType::LowShelf => {
                        b.set_low_shelf_q(band.freq_hz.clamp(20.0, 20_000.0), sr, band.q.clamp(0.1, 18.0), band.gain_db.clamp(-12.0, 12.0));
                    }
                    PeqFilterType::HighShelf => {
                        b.set_high_shelf_q(band.freq_hz.clamp(20.0, 20_000.0), sr, band.q.clamp(0.1, 18.0), band.gain_db.clamp(-12.0, 12.0));
                    }
                }
                active_filters.push(b);
            }
        }
    }
    let bass_db = (params.bass_boost_pct.clamp(0.0, 100.0) / 100.0) * 12.0;
    if bass_db >= 0.05 {
        let mut b = Biquad::default();
        b.set_low_shelf(80.0, sr, bass_db);
        active_filters.push(b);
    }
    let treble_db = (params.treble_pct.clamp(0.0, 100.0) / 100.0) * 10.0;
    if treble_db >= 0.05 {
        let mut b = Biquad::default();
        b.set_high_shelf(4000.0, sr, treble_db);
        active_filters.push(b);
    }

    freqs
        .iter()
        .map(|&f| {
            let mut sum = 0.0_f32;
            for flt in &active_filters {
                sum += flt.magnitude_db(f, sr);
            }
            sum.clamp(-18.0, 18.0)
        })
        .collect()
}

pub struct DspEngine {
    sample_rate: f32,
    bands: [Biquad; BAND_COUNT],
    peq_filters: [Biquad; PEQ_MAX_BANDS],
    peq_active_count: usize,
    peq_enabled: bool,
    bass_shelf: Biquad,
    treble_shelf: Biquad,
    preamp_lin: f32,
    stereo_width: f32,
    crossfeed_amount: f32,
    crossfeed_lp_alpha: f32,
    crossfeed_lp_l: f32,
    crossfeed_lp_r: f32,
    balance_l: f32,
    balance_r: f32,
    mono: bool,
    loudness_lin: f32,
    eq_enabled: bool,
    limiter_enabled: bool,
    limiter_gain: f32,
    release_coeff: f32,
    dither_bits: u8,
    rng_state: u64,
    last_params: DspParams,
}

impl DspEngine {
    pub fn new(sample_rate: u32) -> Self {
        let sr = sample_rate.max(8000) as f32;
        let cf_alpha = 1.0 - (-2.0 * PI * 700.0 / sr).exp();
        Self {
            sample_rate: sr,
            bands: [Biquad::default(); BAND_COUNT],
            peq_filters: [Biquad::default(); PEQ_MAX_BANDS],
            peq_active_count: 0,
            peq_enabled: false,
            bass_shelf: Biquad::default(),
            treble_shelf: Biquad::default(),
            preamp_lin: 1.0,
            stereo_width: 1.0,
            crossfeed_amount: 0.0,
            crossfeed_lp_alpha: cf_alpha,
            crossfeed_lp_l: 0.0,
            crossfeed_lp_r: 0.0,
            balance_l: 1.0,
            balance_r: 1.0,
            mono: false,
            loudness_lin: 1.0,
            eq_enabled: true,
            limiter_enabled: false,
            limiter_gain: 1.0,
            release_coeff: (-1.0 / (sr * 0.050)).exp(),
            dither_bits: 0,
            rng_state: 0x9E37_79B9_7F4A_7C15,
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
        self.crossfeed_lp_alpha = 1.0 - (-2.0 * PI * 700.0 / sr).exp();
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

        // Parametric EQ chain
        self.peq_enabled = params.peq_enabled;
        self.peq_active_count = params.peq_bands.len().min(PEQ_MAX_BANDS);
        for (i, slot) in self.peq_filters.iter_mut().enumerate() {
            if let Some(band) = params.peq_bands.get(i) {
                if band.enabled && band.gain_db.abs() >= 0.01 {
                    match band.filter_type {
                        PeqFilterType::Peaking => slot.set_peaking(
                            band.freq_hz.clamp(20.0, 20_000.0),
                            self.sample_rate,
                            band.q.clamp(0.1, 18.0),
                            band.gain_db.clamp(-12.0, 12.0),
                        ),
                        PeqFilterType::LowShelf => slot.set_low_shelf_q(
                            band.freq_hz.clamp(20.0, 20_000.0),
                            self.sample_rate,
                            band.q.clamp(0.1, 18.0),
                            band.gain_db.clamp(-12.0, 12.0),
                        ),
                        PeqFilterType::HighShelf => slot.set_high_shelf_q(
                            band.freq_hz.clamp(20.0, 20_000.0),
                            self.sample_rate,
                            band.q.clamp(0.1, 18.0),
                            band.gain_db.clamp(-12.0, 12.0),
                        ),
                    }
                } else {
                    slot.set_identity();
                }
            } else {
                slot.set_identity();
            }
        }

        let bass_db = (params.bass_boost_pct.clamp(0.0, 100.0) / 100.0) * 12.0;
        self.bass_shelf.set_low_shelf(80.0, self.sample_rate, bass_db);
        let treble_db = (params.treble_pct.clamp(0.0, 100.0) / 100.0) * 10.0;
        self.treble_shelf
            .set_high_shelf(4000.0, self.sample_rate, treble_db);
        self.stereo_width = (params.stereo_width_pct.clamp(0.0, 200.0)) / 100.0;
        // BS2B crossfeed intensity scaled to 0.0..=0.45 cross-bleed ratio
        self.crossfeed_amount = (params.crossfeed_pct.clamp(0.0, 100.0) / 100.0) * 0.45;
        let bal = params.balance.clamp(-1.0, 1.0);
        self.balance_l = if bal > 0.0 { 1.0 - bal } else { 1.0 };
        self.balance_r = if bal < 0.0 { 1.0 + bal } else { 1.0 };
        self.mono = params.mono;
        let loudness_db = (params.loudness_pct.clamp(0.0, 100.0) / 100.0) * 6.0;
        self.loudness_lin = 10.0_f32.powf(loudness_db / 20.0);
        self.dither_bits = params.dither_bits;
        self.last_params = params.clone();
    }

    pub fn reset(&mut self) {
        for b in &mut self.bands {
            b.reset();
        }
        for b in &mut self.peq_filters {
            b.reset();
        }
        self.bass_shelf.reset();
        self.treble_shelf.reset();
        self.crossfeed_lp_l = 0.0;
        self.crossfeed_lp_r = 0.0;
        self.limiter_gain = 1.0;
    }

    #[inline]
    fn next_uniform(&mut self) -> f32 {
        let mut x = self.rng_state;
        x ^= x << 13;
        x ^= x >> 7;
        x ^= x << 17;
        self.rng_state = x;
        ((x >> 40) as f32) * (1.0 / 16_777_216.0)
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
            if self.peq_enabled {
                for b in &mut self.peq_filters[..self.peq_active_count] {
                    l = b.process(l, 0);
                    r = b.process(r, 1);
                }
            }
            l = self.bass_shelf.process(l, 0);
            r = self.bass_shelf.process(r, 1);
            l = self.treble_shelf.process(l, 0);
            r = self.treble_shelf.process(r, 1);
        }

        // BS2B headphone crossfeed: low-pass cross-bleed with energy-preserving normalization
        if self.crossfeed_amount > 1e-4 {
            self.crossfeed_lp_l += self.crossfeed_lp_alpha * (l - self.crossfeed_lp_l);
            self.crossfeed_lp_r += self.crossfeed_lp_alpha * (r - self.crossfeed_lp_r);
            let k = self.crossfeed_amount;
            let norm = 1.0 / (1.0 + k);
            let new_l = (l + k * self.crossfeed_lp_r) * norm;
            let new_r = (r + k * self.crossfeed_lp_l) * norm;
            l = new_l;
            r = new_r;
        }

        if (self.stereo_width - 1.0).abs() > 1e-4 {
            let mid = (l + r) * 0.5;
            let side = (l - r) * 0.5 * self.stereo_width;
            l = mid + side;
            r = mid - side;
        }

        if self.mono {
            let m = (l + r) * 0.5;
            l = m;
            r = m;
        }

        l *= self.balance_l;
        r *= self.balance_r;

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

        // TPDF Dithering for shared-mode 16-bit or 24-bit output cleanliness
        if self.dither_bits == 16 || self.dither_bits == 24 {
            let lsb = if self.dither_bits == 16 {
                1.0_f32 / 32_768.0
            } else {
                1.0_f32 / 8_388_608.0
            };
            let dl = (self.next_uniform() - self.next_uniform()) * lsb;
            let dr = (self.next_uniform() - self.next_uniform()) * lsb;
            l += dl;
            r += dr;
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

    #[test]
    fn bs2b_crossfeed_bleeds_low_frequencies_into_opposite_channel() {
        let sr = 48_000;
        let bass = sine_wave(150.0, sr, 2400, 0.6);
        let mut dsp = DspEngine::new(sr);
        dsp.update(&DspParams {
            eq_enabled: false,
            crossfeed_pct: 100.0,
            ..Default::default()
        });
        let right_out: Vec<f32> = bass.iter().map(|&l| dsp.process_frame(l, 0.0).1).collect();
        assert!(
            rms(&right_out[600..]) > 0.05,
            "expected low-freq crossfeed bleed into right channel"
        );
    }

    #[test]
    fn balance_and_mono_shape_stereo_channels() {
        let mut dsp = DspEngine::new(48_000);
        dsp.update(&DspParams {
            eq_enabled: false,
            balance: -0.5, // Attenuate right by 50%
            ..Default::default()
        });
        let (l, r) = dsp.process_frame(0.8, 0.8);
        assert!((l - 0.8).abs() < 1e-5);
        assert!((r - 0.4).abs() < 1e-5);

        dsp.update(&DspParams {
            eq_enabled: false,
            mono: true,
            balance: 0.0,
            ..Default::default()
        });
        let (ml, mr) = dsp.process_frame(0.8, 0.2);
        assert!((ml - 0.5).abs() < 1e-5 && (mr - 0.5).abs() < 1e-5);
    }

    #[test]
    fn parametric_eq_boosts_target_and_parses_autoeq_format() {
        let text = "\
Preamp: -3.6 dB
Filter 1: ON LSC Fc 105 Hz Gain 4.5 dB Q 0.71
Filter 2: ON PK Fc 1000 Hz Gain 6.0 dB Q 1.41
Filter 3: OFF HSC Fc 8000 Hz Gain -2.0 dB Q 0.70
";
        let (preamp, bands) = parse_parametric_eq(text).expect("AutoEQ PEQ should parse");
        assert_eq!(preamp, Some(-3.6));
        assert_eq!(bands.len(), 3);
        assert_eq!(bands[0].filter_type, PeqFilterType::LowShelf);
        assert_eq!(bands[1].filter_type, PeqFilterType::Peaking);
        assert!(!bands[2].enabled);

        let exported = export_parametric_eq(-3.6, &bands);
        let (preamp2, bands2) = parse_parametric_eq(&exported).expect("exported PEQ should reparse");
        assert_eq!(preamp2, Some(-3.6));
        assert_eq!(bands2.len(), 3);

        let sr = 48_000;
        let tone = sine_wave(1000.0, sr, 4800, 0.2);
        let mut dsp = DspEngine::new(sr);
        dsp.update(&DspParams {
            eq_enabled: true,
            peq_enabled: true,
            peq_bands: vec![PeqBand {
                enabled: true,
                filter_type: PeqFilterType::Peaking,
                freq_hz: 1000.0,
                gain_db: 6.0,
                q: 1.41,
            }],
            ..Default::default()
        });
        let out: Vec<f32> = tone.iter().map(|&s| dsp.process_frame(s, s).0).collect();
        assert!(rms(&out[1000..]) > rms(&tone[1000..]) * 1.7);
    }

    #[test]
    fn tpdf_dither_adds_sub_lsb_noise_only_when_enabled() {
        let mut dsp = DspEngine::new(48_000);
        dsp.update(&DspParams {
            eq_enabled: false,
            dither_bits: 16,
            ..Default::default()
        });
        let mut max_abs = 0.0_f32;
        for _ in 0..1024 {
            let (l, r) = dsp.process_frame(0.0, 0.0);
            max_abs = max_abs.max(l.abs()).max(r.abs());
        }
        assert!(max_abs > 0.0 && max_abs <= 1.0 / 32_768.0 + 1e-7);
    }

    #[test]
    fn profile_json_roundtrip_preserves_all_dsp_fields() {
        let mut p = DspParams::default();
        p.preamp_db = -2.5;
        p.crossfeed_pct = 55.0;
        p.balance = 0.25;
        p.mono = true;
        p.dither_bits = 24;
        p.peq_enabled = true;
        p.bands_db[0] = 4.0;
        p.bands_db[17] = -1.5;
        p.peq_bands = vec![PeqBand {
            enabled: true,
            filter_type: PeqFilterType::Peaking,
            freq_hz: 2500.0,
            gain_db: 3.2,
            q: 1.8,
        }];

        let json = export_profile_json("IEM Harman", &p);
        let (name, loaded) = import_profile_json(&json).expect("profile JSON should roundtrip");
        assert_eq!(name, "IEM Harman");
        assert!((loaded.preamp_db - (-2.5)).abs() < 1e-4);
        assert!((loaded.crossfeed_pct - 55.0).abs() < 1e-4);
        assert!((loaded.balance - 0.25).abs() < 1e-4);
        assert!(loaded.mono);
        assert_eq!(loaded.dither_bits, 24);
        assert!(loaded.peq_enabled);
        assert_eq!(loaded.bands_db[0], 4.0);
        assert_eq!(loaded.peq_bands.len(), 1);
        assert!((loaded.peq_bands[0].freq_hz - 2500.0).abs() < 1e-3);
    }

    #[test]
    fn combined_response_db_curve_matches_geq_and_peq_filters() {
        let mut p = DspParams::default();
        p.bands_db[17] = 3.0; // 1000 Hz +3 dB
        p.peq_enabled = true;
        p.peq_bands = vec![PeqBand {
            enabled: true,
            filter_type: PeqFilterType::Peaking,
            freq_hz: 1000.0,
            gain_db: 4.0,
            q: 1.5,
        }];
        let curve = combined_response_db_curve(&p, &[30.0, 1000.0, 18_000.0], 48_000.0);
        assert!(curve[0].abs() < 0.3, "30 Hz should stay near 0 dB, got {}", curve[0]);
        assert!((curve[1] - 7.0).abs() < 0.25, "1 kHz should sum to ~+7 dB, got {}", curve[1]);
        assert!(curve[2].abs() < 0.3, "18 kHz should stay near 0 dB, got {}", curve[2]);
    }
}
