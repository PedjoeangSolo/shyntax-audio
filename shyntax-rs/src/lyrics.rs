//! Pure-std sidecar lyrics loader and LRC timestamp parser (zero external crates).

use std::fs;
use std::path::Path;

#[derive(Clone, Debug, PartialEq)]
pub struct LyricLine {
    pub time_secs: Option<f64>,
    pub text: String,
}

/// Look for a matching .lrc or .txt file next to the audio file.
pub fn load_sidecar(audio_path: &Path) -> Option<(String, Vec<LyricLine>)> {
    for ext in ["lrc", "LRC", "txt", "TXT"] {
        let candidate = audio_path.with_extension(ext);
        if candidate.is_file() {
            let content = fs::read_to_string(&candidate).ok()?;
            let lines = parse_lyrics(&content);
            if !lines.is_empty() {
                let name = candidate
                    .file_name()
                    .and_then(|n| n.to_str())
                    .unwrap_or("lyrics")
                    .to_string();
                return Some((name, lines));
            }
        }
    }
    None
}

/// Parse LRC (time-synced) or plain TXT lyrics, honoring `[offset:ms]` when present.
pub fn parse_lyrics(content: &str) -> Vec<LyricLine> {
    let mut synced = Vec::new();
    let mut plain = Vec::new();
    let mut offset_ms: f64 = 0.0;

    for raw_line in content.lines() {
        let line = raw_line.trim();
        if line.is_empty() {
            continue;
        }
        let mut rest = line;
        let mut timestamps = Vec::new();
        while rest.starts_with('[') {
            let Some(end) = rest.find(']') else {
                break;
            };
            let tag = &rest[1..end];
            if let Some(secs) = parse_timestamp(tag) {
                timestamps.push(secs);
                rest = rest[end + 1..].trim_start();
            } else if let Some(ms) = parse_offset_tag(tag) {
                offset_ms = ms;
                rest = "";
                break;
            } else if is_metadata_tag(tag) {
                rest = "";
                break;
            } else {
                break;
            }
        }

        if !timestamps.is_empty() {
            let text = rest.trim().to_string();
            for t in timestamps {
                synced.push(LyricLine {
                    time_secs: Some(t),
                    text: text.clone(),
                });
            }
        } else if !rest.is_empty() {
            plain.push(LyricLine {
                time_secs: None,
                text: rest.to_string(),
            });
        }
    }

    if !synced.is_empty() {
        let offset_secs = offset_ms / 1000.0;
        if offset_secs.abs() > 1e-6 {
            for line in &mut synced {
                if let Some(t) = &mut line.time_secs {
                    // Per LRC spec, positive offset shifts lyrics earlier.
                    *t = (*t - offset_secs).max(0.0);
                }
            }
        }
        synced.sort_by(|a, b| a.time_secs.partial_cmp(&b.time_secs).unwrap_or(std::cmp::Ordering::Equal));
        synced
    } else {
        plain
    }
}

fn parse_offset_tag(tag: &str) -> Option<f64> {
    let (k, v) = tag.split_once(':')?;
    if !k.trim().eq_ignore_ascii_case("offset") {
        return None;
    }
    v.trim().parse::<f64>().ok().filter(|n| n.is_finite())
}

/// Return index of the last synced line with timestamp <= position_secs.
pub fn active_line_index(lines: &[LyricLine], position_secs: f64) -> Option<usize> {
    let mut active = None;
    for (i, line) in lines.iter().enumerate() {
        if let Some(t) = line.time_secs {
            if t <= position_secs {
                active = Some(i);
            } else {
                break;
            }
        }
    }
    active
}

fn parse_timestamp(tag: &str) -> Option<f64> {
    let (min_s, sec_s) = tag.split_once(':')?;
    let mins: f64 = min_s.trim().parse().ok()?;
    let secs: f64 = sec_s.trim().parse().ok()?;
    if mins < 0.0 || secs < 0.0 || secs >= 60.0 || !mins.is_finite() || !secs.is_finite() {
        return None;
    }
    Some(mins * 60.0 + secs)
}

fn is_metadata_tag(tag: &str) -> bool {
    matches!(
        tag.split_once(':').map(|(k, _)| k.trim().to_ascii_lowercase()).as_deref(),
        Some("ar" | "ti" | "al" | "au" | "length" | "by" | "offset" | "re" | "ve")
    )
}

fn clean_query(value: &str) -> String {
    let mut out = String::with_capacity(value.len());
    let mut paren_depth = 0usize;
    let mut bracket_depth = 0usize;
    for ch in value.chars() {
        match ch {
            '(' => paren_depth += 1,
            ')' => paren_depth = paren_depth.saturating_sub(1),
            '[' => bracket_depth += 1,
            ']' => bracket_depth = bracket_depth.saturating_sub(1),
            _ if paren_depth == 0 && bracket_depth == 0 => out.push(ch),
            _ => out.push(' '),
        }
    }
    out.split_whitespace().collect::<Vec<_>>().join(" ")
}

fn url_encode(s: &str) -> String {
    let mut out = String::with_capacity(s.len() * 2);
    for b in s.bytes() {
        match b {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => {
                out.push(b as char);
            }
            b' ' => out.push('+'),
            _ => out.push_str(&format!("%{b:02X}")),
        }
    }
    out
}

/// Extract and unescape a JSON string field value (e.g. "syncedLyrics") without a JSON crate.
pub fn extract_json_string(json: &str, key: &str) -> Option<String> {
    let needle = format!("\"{key}\"");
    let start = json.find(&needle)?;
    let rest = json[start + needle.len()..].trim_start();
    let rest = rest.strip_prefix(':')?.trim_start();
    let rest = rest.strip_prefix('"')?;

    let mut out = String::new();
    let mut chars = rest.chars();
    while let Some(c) = chars.next() {
        match c {
            '"' => return Some(out),
            '\\' => match chars.next()? {
                'n' => out.push('\n'),
                'r' => out.push('\r'),
                't' => out.push('\t'),
                '"' => out.push('"'),
                '\\' => out.push('\\'),
                '/' => out.push('/'),
                'u' => {
                    let hex: String = chars.by_ref().take(4).collect();
                    if let Ok(code) = u32::from_str_radix(&hex, 16) {
                        if let Some(ch) = char::from_u32(code) {
                            out.push(ch);
                        }
                    }
                }
                other => out.push(other),
            },
            other => out.push(other),
        }
    }
    None
}

fn http_get(url: &str) -> Option<String> {
    let mut cmd = std::process::Command::new("curl");
    cmd.args([
        "-s",
        "-f",
        "-L",
        "--max-time",
        "10",
        "-A",
        "ShyntaxAudio/1.6 (https://github.com/PedjoeangSolo/shyntax-audio)",
        url,
    ]);
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        const CREATE_NO_WINDOW: u32 = 0x0800_0000;
        cmd.creation_flags(CREATE_NO_WINDOW);
    }
    let output = cmd.output().ok()?;
    if !output.status.success() {
        return None;
    }
    String::from_utf8(output.stdout).ok()
}

/// Fetch lyrics from LRCLIB (free, no API key) and save as a sidecar .lrc / .txt file.
/// Matches Android MainActivity.kt behavior using built-in curl (zero TLS crates).
pub fn fetch_online_and_save(
    audio_path: &Path,
    title: &str,
    artist: &str,
    album: &str,
    duration_secs: f64,
) -> Result<(String, Vec<LyricLine>), String> {
    let title_q = clean_query(title);
    let artist_q = clean_query(artist);
    let album_q = clean_query(album);
    if title_q.is_empty() {
        return Err("Empty track title".to_string());
    }
    let dur = duration_secs.max(0.0).round() as u64;

    // 1) Exact lookup via /api/get
    let get_url = format!(
        "https://lrclib.net/api/get?artist_name={}&track_name={}&album_name={}&duration={dur}",
        url_encode(&artist_q),
        url_encode(&title_q),
        url_encode(&album_q),
    );
    let mut found: Option<(String, bool)> = None;
    if let Some(body) = http_get(&get_url) {
        if let Some(synced) = extract_json_string(&body, "syncedLyrics") {
            if !synced.trim().is_empty() {
                found = Some((synced, true));
            }
        }
        if found.is_none() {
            if let Some(plain) = extract_json_string(&body, "plainLyrics") {
                if !plain.trim().is_empty() {
                    found = Some((plain, false));
                }
            }
        }
    }

    // 2) Fallback: /api/search
    if found.is_none() {
        let search_url = format!(
            "https://lrclib.net/api/search?track_name={}&artist_name={}",
            url_encode(&title_q),
            url_encode(&artist_q),
        );
        if let Some(body) = http_get(&search_url) {
            if let Some(synced) = extract_json_string(&body, "syncedLyrics") {
                if !synced.trim().is_empty() {
                    found = Some((synced, true));
                }
            }
            if found.is_none() {
                if let Some(plain) = extract_json_string(&body, "plainLyrics") {
                    if !plain.trim().is_empty() {
                        found = Some((plain, false));
                    }
                }
            }
        }
    }

    let Some((raw_lyrics, is_synced)) = found else {
        return Err("Lirik online tidak ditemukan untuk lagu ini.".to_string());
    };
    let lines = parse_lyrics(&raw_lyrics);
    if lines.is_empty() {
        return Err("Lirik online kosong.".to_string());
    }

    let ext = if is_synced { "lrc" } else { "txt" };
    let sidecar = audio_path.with_extension(ext);
    let _ = fs::write(&sidecar, &raw_lyrics);
    let name = sidecar
        .file_name()
        .and_then(|n| n.to_str())
        .unwrap_or("online")
        .to_string();
    Ok((name, lines))
}

/// Update or insert `[offset:ms]` in the sidecar `.lrc` file beside `audio_path`.
pub fn save_lrc_offset(audio_path: &Path, delta_offset_ms: i64) -> Result<i64, String> {
    let lrc_path = ["lrc", "LRC"]
        .into_iter()
        .map(|ext| audio_path.with_extension(ext))
        .find(|p| p.is_file())
        .ok_or_else(|| "Tidak ada file .lrc di samping lagu untuk disimpan offset-nya".to_string())?;

    let content = fs::read_to_string(&lrc_path)
        .map_err(|e| format!("Gagal membaca file lirik: {e}"))?;

    let mut existing_offset: i64 = 0;
    let mut kept_lines: Vec<&str> = Vec::new();
    for line in content.lines() {
        let trimmed = line.trim();
        if trimmed.starts_with('[') && trimmed.ends_with(']') {
            let inner = &trimmed[1..trimmed.len() - 1];
            if let Some(ms) = parse_offset_tag(inner) {
                existing_offset = ms.round() as i64;
                continue;
            }
        }
        kept_lines.push(line);
    }

    let new_offset = existing_offset + delta_offset_ms;
    let mut out = String::new();
    if new_offset != 0 {
        out.push_str(&format!("[offset:{new_offset}]\n"));
    }
    for line in kept_lines {
        out.push_str(line);
        out.push('\n');
    }
    fs::write(&lrc_path, out).map_err(|e| format!("Gagal menyimpan offset lirik: {e}"))?;
    Ok(new_offset)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_lrc_timestamps_and_skips_metadata() {
        let lrc = "\
            [ti:Demo Song]\n\
            [ar:Shyntax]\n\
            [00:10.50]First line\n\
            [00:20.00][01:00.25]Chorus\n\
            [00:05]Intro\n\
            ";
        let lines = parse_lyrics(lrc);
        assert_eq!(lines.len(), 4);
        assert_eq!(lines[0].text, "Intro");
        assert!((lines[0].time_secs.unwrap() - 5.0).abs() < 1e-6);
        assert_eq!(lines[1].text, "First line");
        assert!((lines[1].time_secs.unwrap() - 10.5).abs() < 1e-6);
        assert_eq!(lines[2].text, "Chorus");
        assert!((lines[2].time_secs.unwrap() - 20.0).abs() < 1e-6);
        assert_eq!(lines[3].text, "Chorus");
        assert!((lines[3].time_secs.unwrap() - 60.25).abs() < 1e-6);

        assert_eq!(active_line_index(&lines, 2.0), None);
        assert_eq!(active_line_index(&lines, 5.0), Some(0));
        assert_eq!(active_line_index(&lines, 15.0), Some(1));
        assert_eq!(active_line_index(&lines, 90.0), Some(3));
    }

    #[test]
    fn parses_plain_text_lyrics() {
        let txt = "Line one\n\nLine two\n";
        let lines = parse_lyrics(txt);
        assert_eq!(lines.len(), 2);
        assert_eq!(lines[0].time_secs, None);
        assert_eq!(lines[0].text, "Line one");
        assert_eq!(lines[1].text, "Line two");
        assert_eq!(active_line_index(&lines, 10.0), None);
    }

    #[test]
    fn loads_sidecar_lrc_beside_audio() {
        let tmp = std::env::temp_dir().join(format!("shyntax_lrc_test_{}", std::process::id()));
        let _ = fs::remove_dir_all(&tmp);
        fs::create_dir_all(&tmp).unwrap();
        let audio = tmp.join("track.flac");
        fs::write(&audio, b"").unwrap();
        fs::write(tmp.join("track.lrc"), b"[00:01.00]Hello world\n").unwrap();

        let (name, lines) = load_sidecar(&audio).unwrap();
        let _ = fs::remove_dir_all(&tmp);
        assert_eq!(name, "track.lrc");
        assert_eq!(lines.len(), 1);
        assert_eq!(lines[0].text, "Hello world");
    }

    #[test]
    fn parses_lrc_offset_tag() {
        let lrc = "[offset:500]\n[00:10.00]Line A\n[00:00.20]Line B\n";
        let lines = parse_lyrics(lrc);
        assert_eq!(lines.len(), 2);
        assert_eq!(lines[0].text, "Line B");
        assert!((lines[0].time_secs.unwrap() - 0.0).abs() < 1e-6);
        assert_eq!(lines[1].text, "Line A");
        assert!((lines[1].time_secs.unwrap() - 9.5).abs() < 1e-6);
    }

    #[test]
    fn extracts_json_string_and_cleans_query() {
        let json = r#"{"id":1,"plainLyrics":null,"syncedLyrics":"[00:01.00]Hello \"world\"\n[00:02.00]Line 2"}"#;
        assert_eq!(extract_json_string(json, "plainLyrics"), None);
        assert_eq!(
            extract_json_string(json, "syncedLyrics").as_deref(),
            Some("[00:01.00]Hello \"world\"\n[00:02.00]Line 2")
        );
        assert_eq!(clean_query("My Song (Remastered) [FLAC]"), "My Song");
    }

    #[test]
    fn save_lrc_offset_updates_and_accumulates_offset_tag() {
        let tmp = std::env::temp_dir().join(format!("shyntax_lrc_off_{}", std::process::id()));
        let _ = fs::remove_dir_all(&tmp);
        fs::create_dir_all(&tmp).unwrap();
        let audio = tmp.join("demo.mp3");
        fs::write(&audio, b"").unwrap();
        fs::write(tmp.join("demo.lrc"), b"[00:10.00]Hello\n").unwrap();

        let total1 = save_lrc_offset(&audio, 500).unwrap();
        assert_eq!(total1, 500);
        let total2 = save_lrc_offset(&audio, -200).unwrap();
        assert_eq!(total2, 300);

        let (_, lines) = load_sidecar(&audio).unwrap();
        let _ = fs::remove_dir_all(&tmp);
        assert!((lines[0].time_secs.unwrap() - 9.7).abs() < 1e-4);
    }
}
