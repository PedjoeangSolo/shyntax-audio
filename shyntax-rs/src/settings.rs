//! Pure-std settings and custom EQ preset persistence (zero external crates).

use crate::dsp::{DspParams, PeqBand, PeqFilterType, BAND_COUNT, PEQ_MAX_BANDS};
use std::fs;
use std::path::{Path, PathBuf};

#[derive(Clone, Debug, PartialEq)]
pub struct AppSettings {
    pub folder: String,
    pub volume: f32,
    pub speed: f32,
    pub pitch_semitones: f32,
    pub band_view_31: bool,
    pub auto_preamp_guard: bool,
    pub bit_perfect: bool,
    pub output_device: String,
    pub shuffle: bool,
    pub repeat_mode: u8,       // 0=Off, 1=All, 2=One
    pub replay_gain_mode: u8,  // 0=Off, 1=Track, 2=Album
    pub crossfade_secs: f32,   // 0.0=Gapless, 1.0..=8.0=Crossfade
    pub minimize_to_tray: bool,
    pub lan_remote_enabled: bool,
    pub lan_remote_port: u16,
    pub favorites: Vec<String>,
    pub recent_paths: Vec<String>,
    pub play_counts: Vec<(String, u32)>,
    pub selected_preset: String,
    pub dsp: DspParams,
    pub custom_presets: Vec<(String, [f32; BAND_COUNT])>,
}

impl Default for AppSettings {
    fn default() -> Self {
        let folder = std::env::var("HOME")
            .or_else(|_| std::env::var("USERPROFILE"))
            .map(|h| {
                let p = Path::new(&h).join("Music");
                p.to_string_lossy().into_owned()
            })
            .unwrap_or_else(|_| ".".to_string());
        Self {
            folder,
            volume: 0.85,
            speed: 1.0,
            pitch_semitones: 0.0,
            band_view_31: true,
            auto_preamp_guard: false,
            bit_perfect: false,
            output_device: String::new(),
            shuffle: false,
            repeat_mode: 1, // All
            replay_gain_mode: 0,
            crossfade_secs: 0.0,
            minimize_to_tray: true,
            lan_remote_enabled: false,
            lan_remote_port: 8765,
            favorites: Vec::new(),
            recent_paths: Vec::new(),
            play_counts: Vec::new(),
            selected_preset: "Flat".to_string(),
            dsp: DspParams::default(),
            custom_presets: Vec::new(),
        }
    }
}

pub fn config_path() -> PathBuf {
    #[cfg(target_os = "windows")]
    if let Ok(appdata) = std::env::var("APPDATA") {
        return PathBuf::from(appdata)
            .join("shyntax-audio")
            .join("config.ini");
    }
    if let Ok(xdg) = std::env::var("XDG_CONFIG_HOME") {
        if !xdg.is_empty() {
            return PathBuf::from(xdg).join("shyntax-audio").join("config.ini");
        }
    }
    if let Ok(home) = std::env::var("HOME") {
        return PathBuf::from(home)
            .join(".config")
            .join("shyntax-audio")
            .join("config.ini");
    }
    PathBuf::from("shyntax-audio.ini")
}

pub fn sanitize_preset_name(raw: &str) -> String {
    raw.trim()
        .chars()
        .take(22)
        .map(|c| match c {
            '=' | '\r' | '\n' => '_',
            other => other,
        })
        .collect::<String>()
        .trim()
        .to_string()
}

pub fn load() -> AppSettings {
    load_from(&config_path())
}

pub fn save(settings: &AppSettings) -> Result<(), String> {
    save_to(&config_path(), settings)
}

pub fn load_from(path: &Path) -> AppSettings {
    let Ok(text) = fs::read_to_string(path) else {
        return AppSettings::default();
    };
    parse(&text)
}

pub fn save_to(path: &Path, settings: &AppSettings) -> Result<(), String> {
    if let Some(parent) = path.parent() {
        if !parent.as_os_str().is_empty() {
            fs::create_dir_all(parent)
                .map_err(|e| format!("Failed to create config dir: {e}"))?;
        }
    }
    fs::write(path, serialize(settings)).map_err(|e| format!("Failed to save config: {e}"))
}

fn format_bands(bands: &[f32; BAND_COUNT]) -> String {
    bands
        .iter()
        .map(|v| format!("{:.2}", v.clamp(-12.0, 12.0)))
        .collect::<Vec<_>>()
        .join(",")
}

fn parse_bands(s: &str) -> Option<[f32; BAND_COUNT]> {
    let vals: Vec<f32> = s
        .split(',')
        .filter_map(|p| p.trim().parse::<f32>().ok())
        .map(|v| if v.is_finite() { v.clamp(-12.0, 12.0) } else { 0.0 })
        .collect();
    if vals.len() != BAND_COUNT {
        return None;
    }
    let mut out = [0.0; BAND_COUNT];
    out.copy_from_slice(&vals);
    Some(out)
}

fn format_peq_band(b: &PeqBand) -> String {
    format!(
        "{},{},{:.1},{:.2},{:.2}",
        if b.enabled { 1 } else { 0 },
        b.filter_type.short_code(),
        b.freq_hz.clamp(20.0, 20_000.0),
        b.gain_db.clamp(-12.0, 12.0),
        b.q.clamp(0.1, 18.0)
    )
}

fn parse_peq_band(s: &str) -> Option<PeqBand> {
    let parts: Vec<&str> = s.split(',').map(str::trim).collect();
    if parts.len() != 5 {
        return None;
    }
    let enabled = parts[0] != "0";
    let filter_type = match parts[1] {
        "LSC" | "LS" => PeqFilterType::LowShelf,
        "HSC" | "HS" => PeqFilterType::HighShelf,
        _ => PeqFilterType::Peaking,
    };
    let freq_hz = parts[2].parse::<f32>().ok()?.clamp(20.0, 20_000.0);
    let gain_db = parts[3].parse::<f32>().ok()?.clamp(-12.0, 12.0);
    let q = parts[4].parse::<f32>().ok()?.clamp(0.1, 18.0);
    Some(PeqBand {
        enabled,
        filter_type,
        freq_hz,
        gain_db,
        q,
    })
}

pub fn serialize(s: &AppSettings) -> String {
    let mut out = String::new();
    let folder = s.folder.replace(['\r', '\n'], "");
    let preset = s.selected_preset.replace(['\r', '\n'], "");
    out.push_str(&format!("folder={folder}\n"));
    out.push_str(&format!("volume={:.4}\n", s.volume.clamp(0.0, 1.0)));
    out.push_str(&format!("speed={:.4}\n", s.speed.clamp(0.5, 2.0)));
    out.push_str(&format!(
        "pitch_semitones={:.2}\n",
        s.pitch_semitones.clamp(-12.0, 12.0)
    ));
    out.push_str(&format!("band_view_31={}\n", s.band_view_31));
    out.push_str(&format!("auto_preamp_guard={}\n", s.auto_preamp_guard));
    out.push_str(&format!("bit_perfect={}\n", s.bit_perfect));
    let dev = s.output_device.replace(['\r', '\n'], "");
    out.push_str(&format!("output_device={dev}\n"));
    out.push_str(&format!("shuffle={}\n", s.shuffle));
    out.push_str(&format!("repeat_mode={}\n", s.repeat_mode.min(2)));
    out.push_str(&format!("replay_gain_mode={}\n", s.replay_gain_mode.min(2)));
    out.push_str(&format!(
        "crossfade_secs={:.2}\n",
        s.crossfade_secs.clamp(0.0, 8.0)
    ));
    out.push_str(&format!("minimize_to_tray={}\n", s.minimize_to_tray));
    out.push_str(&format!("lan_remote_enabled={}\n", s.lan_remote_enabled));
    out.push_str(&format!("lan_remote_port={}\n", s.lan_remote_port));
    out.push_str(&format!("selected_preset={preset}\n"));
    out.push_str(&format!("eq_enabled={}\n", s.dsp.eq_enabled));
    out.push_str(&format!("limiter_enabled={}\n", s.dsp.limiter_enabled));
    out.push_str(&format!(
        "preamp_db={:.2}\n",
        s.dsp.preamp_db.clamp(-12.0, 12.0)
    ));
    out.push_str(&format!(
        "bass_boost_pct={:.2}\n",
        s.dsp.bass_boost_pct.clamp(0.0, 100.0)
    ));
    out.push_str(&format!(
        "treble_pct={:.2}\n",
        s.dsp.treble_pct.clamp(0.0, 100.0)
    ));
    out.push_str(&format!(
        "stereo_width_pct={:.2}\n",
        s.dsp.stereo_width_pct.clamp(0.0, 200.0)
    ));
    out.push_str(&format!(
        "crossfeed_pct={:.2}\n",
        s.dsp.crossfeed_pct.clamp(0.0, 100.0)
    ));
    out.push_str(&format!("balance={:.3}\n", s.dsp.balance.clamp(-1.0, 1.0)));
    out.push_str(&format!("mono={}\n", s.dsp.mono));
    out.push_str(&format!(
        "loudness_pct={:.2}\n",
        s.dsp.loudness_pct.clamp(0.0, 100.0)
    ));
    out.push_str(&format!("dither_bits={}\n", s.dsp.dither_bits));
    out.push_str(&format!("peq_enabled={}\n", s.dsp.peq_enabled));
    out.push_str(&format!("bands_db={}\n", format_bands(&s.dsp.bands_db)));
    for b in s.dsp.peq_bands.iter().take(PEQ_MAX_BANDS) {
        out.push_str(&format!("peq_band={}\n", format_peq_band(b)));
    }
    for fav in &s.favorites {
        let clean = fav.replace(['\r', '\n'], "");
        if !clean.is_empty() {
            out.push_str(&format!("favorite={clean}\n"));
        }
    }
    for rec in s.recent_paths.iter().take(40) {
        let clean = rec.replace(['\r', '\n'], "");
        if !clean.is_empty() {
            out.push_str(&format!("recent={clean}\n"));
        }
    }
    for (path, count) in s.play_counts.iter().take(200) {
        let clean = path.replace(['\r', '\n', '|'], "");
        if !clean.is_empty() && *count > 0 {
            out.push_str(&format!("play_count={count}|{clean}\n"));
        }
    }
    for (name, bands) in &s.custom_presets {
        let clean = sanitize_preset_name(name);
        if !clean.is_empty() {
            out.push_str(&format!("preset.{clean}={}\n", format_bands(bands)));
        }
    }
    out
}

pub fn parse(text: &str) -> AppSettings {
    let mut s = AppSettings::default();
    let mut saw_peq_band = false;
    for line in text.lines() {
        let line = line.trim();
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        let Some((key, val)) = line.split_once('=') else {
            continue;
        };
        let key = key.trim();
        let val = val.trim();
        if let Some(name) = key.strip_prefix("preset.") {
            let clean = sanitize_preset_name(name);
            if !clean.is_empty() {
                if let Some(bands) = parse_bands(val) {
                    if let Some(existing) = s.custom_presets.iter_mut().find(|(n, _)| n == &clean) {
                        existing.1 = bands;
                    } else {
                        s.custom_presets.push((clean, bands));
                    }
                }
            }
            continue;
        }
        match key {
            "folder" => s.folder = val.to_string(),
            "volume" => {
                if let Ok(v) = val.parse::<f32>() {
                    if v.is_finite() {
                        s.volume = v.clamp(0.0, 1.0);
                    }
                }
            }
            "speed" => {
                if let Ok(v) = val.parse::<f32>() {
                    if v.is_finite() {
                        s.speed = v.clamp(0.5, 2.0);
                    }
                }
            }
            "pitch_semitones" => {
                if let Ok(v) = val.parse::<f32>() {
                    if v.is_finite() {
                        s.pitch_semitones = v.clamp(-12.0, 12.0);
                    }
                }
            }
            "band_view_31" => {
                if let Ok(v) = val.parse::<bool>() {
                    s.band_view_31 = v;
                }
            }
            "auto_preamp_guard" => {
                if let Ok(v) = val.parse::<bool>() {
                    s.auto_preamp_guard = v;
                }
            }
            "bit_perfect" => {
                if let Ok(v) = val.parse::<bool>() {
                    s.bit_perfect = v;
                }
            }
            "output_device" => s.output_device = val.to_string(),
            "shuffle" => {
                if let Ok(v) = val.parse::<bool>() {
                    s.shuffle = v;
                }
            }
            "repeat_mode" => {
                if let Ok(v) = val.parse::<u8>() {
                    s.repeat_mode = v.min(2);
                }
            }
            "replay_gain_mode" => {
                if let Ok(v) = val.parse::<u8>() {
                    s.replay_gain_mode = v.min(2);
                }
            }
            "crossfade_secs" => {
                if let Ok(v) = val.parse::<f32>() {
                    if v.is_finite() {
                        s.crossfade_secs = v.clamp(0.0, 8.0);
                    }
                }
            }
            "minimize_to_tray" => {
                if let Ok(v) = val.parse::<bool>() {
                    s.minimize_to_tray = v;
                }
            }
            "lan_remote_enabled" => {
                if let Ok(v) = val.parse::<bool>() {
                    s.lan_remote_enabled = v;
                }
            }
            "lan_remote_port" => {
                if let Ok(v) = val.parse::<u16>() {
                    if v >= 1024 {
                        s.lan_remote_port = v;
                    }
                }
            }
            "favorite" => {
                if !val.is_empty() && !s.favorites.iter().any(|f| f == val) {
                    s.favorites.push(val.to_string());
                }
            }
            "recent" => {
                if !val.is_empty() && !s.recent_paths.iter().any(|r| r == val) {
                    s.recent_paths.push(val.to_string());
                }
            }
            "play_count" => {
                if let Some((cnt_s, path_s)) = val.split_once('|') {
                    if let Ok(cnt) = cnt_s.trim().parse::<u32>() {
                        if cnt > 0 && !path_s.is_empty() {
                            if let Some(existing) = s.play_counts.iter_mut().find(|(p, _)| p == path_s)
                            {
                                existing.1 = cnt;
                            } else {
                                s.play_counts.push((path_s.to_string(), cnt));
                            }
                        }
                    }
                }
            }
            "selected_preset" => {
                if !val.is_empty() {
                    s.selected_preset = val.to_string();
                }
            }
            "eq_enabled" => {
                if let Ok(v) = val.parse::<bool>() {
                    s.dsp.eq_enabled = v;
                }
            }
            "limiter_enabled" => {
                if let Ok(v) = val.parse::<bool>() {
                    s.dsp.limiter_enabled = v;
                }
            }
            "preamp_db" => {
                if let Ok(v) = val.parse::<f32>() {
                    if v.is_finite() {
                        s.dsp.preamp_db = v.clamp(-12.0, 12.0);
                    }
                }
            }
            "bass_boost_pct" => {
                if let Ok(v) = val.parse::<f32>() {
                    if v.is_finite() {
                        s.dsp.bass_boost_pct = v.clamp(0.0, 100.0);
                    }
                }
            }
            "treble_pct" => {
                if let Ok(v) = val.parse::<f32>() {
                    if v.is_finite() {
                        s.dsp.treble_pct = v.clamp(0.0, 100.0);
                    }
                }
            }
            "stereo_width_pct" => {
                if let Ok(v) = val.parse::<f32>() {
                    if v.is_finite() {
                        s.dsp.stereo_width_pct = v.clamp(0.0, 200.0);
                    }
                }
            }
            "crossfeed_pct" => {
                if let Ok(v) = val.parse::<f32>() {
                    if v.is_finite() {
                        s.dsp.crossfeed_pct = v.clamp(0.0, 100.0);
                    }
                }
            }
            "balance" => {
                if let Ok(v) = val.parse::<f32>() {
                    if v.is_finite() {
                        s.dsp.balance = v.clamp(-1.0, 1.0);
                    }
                }
            }
            "mono" => {
                if let Ok(v) = val.parse::<bool>() {
                    s.dsp.mono = v;
                }
            }
            "loudness_pct" => {
                if let Ok(v) = val.parse::<f32>() {
                    if v.is_finite() {
                        s.dsp.loudness_pct = v.clamp(0.0, 100.0);
                    }
                }
            }
            "dither_bits" => {
                if let Ok(v) = val.parse::<u8>() {
                    s.dsp.dither_bits = if matches!(v, 16 | 24) { v } else { 0 };
                }
            }
            "peq_enabled" => {
                if let Ok(v) = val.parse::<bool>() {
                    s.dsp.peq_enabled = v;
                }
            }
            "peq_band" => {
                if let Some(band) = parse_peq_band(val) {
                    if !saw_peq_band {
                        s.dsp.peq_bands.clear();
                        saw_peq_band = true;
                    }
                    if s.dsp.peq_bands.len() < PEQ_MAX_BANDS {
                        s.dsp.peq_bands.push(band);
                    }
                }
            }
            "bands_db" => {
                if let Some(bands) = parse_bands(val) {
                    s.dsp.bands_db = bands;
                }
            }
            _ => {}
        }
    }
    s.custom_presets
        .sort_by(|a, b| a.0.to_lowercase().cmp(&b.0.to_lowercase()));
    s
}

/// Export complete settings (`config.ini`) + all named playlists into a single portable text bundle.
pub fn export_full_backup(settings: &AppSettings, playlists_dir: &Path) -> String {
    let mut out = String::from("# SHYNTAX-AUDIO-BACKUP-V1\n[CONFIG]\n");
    out.push_str(&serialize(settings));
    if !out.ends_with('\n') {
        out.push('\n');
    }
    for name in crate::playlist::list_named_playlists_in(playlists_dir) {
        let clean = crate::playlist::sanitize_playlist_name(&name);
        let m3u8 = playlists_dir.join(format!("{clean}.m3u8"));
        let m3u = playlists_dir.join(format!("{clean}.m3u"));
        let src = if m3u8.is_file() {
            m3u8
        } else if m3u.is_file() {
            m3u
        } else {
            continue;
        };
        if let Ok(content) = fs::read_to_string(&src) {
            out.push_str(&format!("[PLAYLIST:{clean}]\n"));
            for line in content.lines() {
                let t = line.trim();
                if !t.is_empty() && !t.starts_with('#') {
                    out.push_str(t);
                    out.push('\n');
                }
            }
        }
    }
    out
}

/// Restore settings and named playlists from a `.shyntax-backup` bundle.
/// Returns `(restored_settings, restored_playlist_count)`.
pub fn import_full_backup(
    raw: &str,
    playlists_dir: &Path,
) -> Result<(AppSettings, usize), String> {
    if !raw.contains("[CONFIG]") && !raw.contains("folder=") && !raw.contains("bands_db=") {
        return Err("Format file backup SHYNTAX AUDIO tidak valid".to_string());
    }
    let mut config_buf = String::new();
    let mut playlists: Vec<(String, Vec<PathBuf>)> = Vec::new();
    enum Section {
        Config,
        Playlist(usize),
    }
    let mut section = Section::Config;

    for raw_line in raw.lines() {
        let line = raw_line.trim();
        if line == "[CONFIG]" {
            section = Section::Config;
            continue;
        }
        if let Some(rest) = line.strip_prefix("[PLAYLIST:") {
            if let Some(name) = rest.strip_suffix(']') {
                let clean = crate::playlist::sanitize_playlist_name(name);
                if !clean.is_empty() {
                    let idx = playlists.len();
                    playlists.push((clean, Vec::new()));
                    section = Section::Playlist(idx);
                    continue;
                }
            }
        }
        match section {
            Section::Config => {
                config_buf.push_str(raw_line);
                config_buf.push('\n');
            }
            Section::Playlist(idx) => {
                if !line.is_empty() && !line.starts_with('#') {
                    playlists[idx].1.push(PathBuf::from(line));
                }
            }
        }
    }

    let restored = parse(&config_buf);
    let mut pl_count = 0usize;
    for (name, paths) in playlists {
        crate::playlist::save_named_playlist_in(playlists_dir, &name, &paths)?;
        pl_count += 1;
    }
    Ok((restored, pl_count))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn roundtrip_preserves_settings_and_custom_presets() {
        let mut s = AppSettings::default();
        s.folder = "C:\\Users\\Demo\\Music".to_string();
        s.volume = 0.65;
        s.speed = 1.25;
        s.pitch_semitones = -3.0;
        s.band_view_31 = false;
        s.replay_gain_mode = 1;
        s.crossfade_secs = 3.5;
        s.lan_remote_enabled = true;
        s.lan_remote_port = 9001;
        s.recent_paths = vec!["/music/a.flac".to_string()];
        s.play_counts = vec![("/music/a.flac".to_string(), 7)];
        s.selected_preset = "Night".to_string();
        s.dsp.eq_enabled = true;
        s.dsp.limiter_enabled = true;
        s.dsp.preamp_db = -2.5;
        s.dsp.bass_boost_pct = 45.0;
        s.dsp.crossfeed_pct = 60.0;
        s.dsp.balance = -0.25;
        s.dsp.mono = true;
        s.dsp.dither_bits = 24;
        s.dsp.peq_enabled = true;
        s.dsp.peq_bands = vec![PeqBand {
            enabled: true,
            filter_type: PeqFilterType::Peaking,
            freq_hz: 1500.0,
            gain_db: 2.5,
            q: 1.4,
        }];
        s.dsp.bands_db[0] = 4.0;
        s.dsp.bands_db[30] = -3.5;

        let mut custom = [0.0; BAND_COUNT];
        custom[5] = 6.0;
        s.custom_presets.push(("Night".to_string(), custom));

        let parsed = parse(&serialize(&s));
        assert_eq!(parsed.folder, s.folder);
        assert!((parsed.volume - 0.65).abs() < 1e-3);
        assert!((parsed.speed - 1.25).abs() < 1e-3);
        assert!((parsed.pitch_semitones + 3.0).abs() < 1e-2);
        assert!(!parsed.band_view_31);
        assert_eq!(parsed.replay_gain_mode, 1);
        assert!((parsed.crossfade_secs - 3.5).abs() < 1e-2);
        assert!(parsed.lan_remote_enabled);
        assert_eq!(parsed.lan_remote_port, 9001);
        assert_eq!(parsed.recent_paths, vec!["/music/a.flac".to_string()]);
        assert_eq!(parsed.play_counts, vec![("/music/a.flac".to_string(), 7)]);
        assert_eq!(parsed.selected_preset, "Night");
        assert!(parsed.dsp.limiter_enabled);
        assert!((parsed.dsp.preamp_db + 2.5).abs() < 1e-2);
        assert!((parsed.dsp.bass_boost_pct - 45.0).abs() < 1e-2);
        assert!((parsed.dsp.crossfeed_pct - 60.0).abs() < 1e-2);
        assert!((parsed.dsp.balance + 0.25).abs() < 1e-2);
        assert!(parsed.dsp.mono);
        assert_eq!(parsed.dsp.dither_bits, 24);
        assert!(parsed.dsp.peq_enabled);
        assert_eq!(parsed.dsp.peq_bands.len(), 1);
        assert!((parsed.dsp.peq_bands[0].freq_hz - 1500.0).abs() < 1e-1);
        assert!((parsed.dsp.bands_db[0] - 4.0).abs() < 1e-2);
        assert!((parsed.dsp.bands_db[30] + 3.5).abs() < 1e-2);
        assert_eq!(parsed.custom_presets.len(), 1);
        assert_eq!(parsed.custom_presets[0].0, "Night");
        assert!((parsed.custom_presets[0].1[5] - 6.0).abs() < 1e-2);
    }

    #[test]
    fn parse_clamps_invalid_values_and_skips_corrupt_lines() {
        let input = "\
            # comment\n\
            broken line without equals\n\
            volume=99.0\n\
            speed=NaN\n\
            pitch_semitones=-40\n\
            preamp_db=25\n\
            bass_boost_pct=-10\n\
            crossfeed_pct=200\n\
            balance=9.0\n\
            crossfade_secs=99.0\n\
            dither_bits=32\n\
            bands_db=1,2,3\n\
            preset.Bad=1,2,3\n\
            ";
        let parsed = parse(input);
        assert_eq!(parsed.volume, 1.0);
        assert_eq!(parsed.speed, 1.0);
        assert_eq!(parsed.pitch_semitones, -12.0);
        assert_eq!(parsed.dsp.preamp_db, 12.0);
        assert_eq!(parsed.dsp.bass_boost_pct, 0.0);
        assert_eq!(parsed.dsp.crossfeed_pct, 100.0);
        assert_eq!(parsed.dsp.balance, 1.0);
        assert_eq!(parsed.crossfade_secs, 8.0);
        assert_eq!(parsed.dsp.dither_bits, 0);
        assert_eq!(parsed.dsp.bands_db, [0.0; BAND_COUNT]);
        assert!(parsed.custom_presets.is_empty());
    }

    #[test]
    fn save_and_load_from_temp_file() {
        let path = std::env::temp_dir().join(format!("shyntax_cfg_{}.ini", std::process::id()));
        let mut s = AppSettings::default();
        s.folder = "/tmp/music".to_string();
        s.volume = 0.42;
        save_to(&path, &s).unwrap();
        let loaded = load_from(&path);
        let _ = fs::remove_file(&path);
        assert_eq!(loaded.folder, "/tmp/music");
        assert!((loaded.volume - 0.42).abs() < 1e-3);
    }

    #[test]
    fn full_backup_roundtrips_config_and_named_playlists() {
        let tmp = std::env::temp_dir().join(format!("shyntax_backup_{}", std::process::id()));
        let _ = fs::remove_dir_all(&tmp);
        let pl_src = tmp.join("src_pl");
        let pl_dst = tmp.join("dst_pl");
        let song = tmp.join("demo.flac");
        fs::create_dir_all(&pl_src).unwrap();
        fs::write(&song, b"").unwrap();
        crate::playlist::save_named_playlist_in(&pl_src, "Audiophile Mix", &[song.clone()])
            .unwrap();

        let mut cfg = AppSettings::default();
        cfg.selected_preset = "Custom Pro".to_string();
        cfg.dsp.crossfeed_pct = 45.0;
        cfg.dsp.dither_bits = 24;

        let bundle = export_full_backup(&cfg, &pl_src);
        let (restored, pl_count) = import_full_backup(&bundle, &pl_dst).expect("restore backup");
        let restored_tracks =
            crate::playlist::load_named_playlist_in(&pl_dst, "Audiophile Mix").unwrap();
        let _ = fs::remove_dir_all(&tmp);

        assert_eq!(restored.selected_preset, "Custom Pro");
        assert!((restored.dsp.crossfeed_pct - 45.0).abs() < 1e-2);
        assert_eq!(restored.dsp.dither_bits, 24);
        assert_eq!(pl_count, 1);
        assert_eq!(restored_tracks, vec![song]);
    }
}
