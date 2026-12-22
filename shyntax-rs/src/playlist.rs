//! Pure-std M3U / M3U8 playlist loader and saver (zero external crates).

use std::fs;
use std::path::{Path, PathBuf};

/// Save a list of audio file paths to an M3U8 playlist file.
pub fn save_m3u(dest: &Path, paths: &[PathBuf]) -> Result<(), String> {
    let mut out = String::from("#EXTM3U\n");
    for p in paths {
        out.push_str(&p.to_string_lossy());
        out.push('\n');
    }
    fs::write(dest, out).map_err(|e| format!("Failed to write playlist: {e}"))
}

/// Parse an M3U / M3U8 playlist and resolve relative entries against the playlist directory.
/// Only keeps entries that exist on disk.
pub fn load_m3u(src: &Path) -> Result<Vec<PathBuf>, String> {
    let content = fs::read_to_string(src).map_err(|e| format!("Failed to read playlist: {e}"))?;
    let base_dir = src.parent().unwrap_or_else(|| Path::new("."));
    Ok(parse_m3u_paths(&content, base_dir)
        .into_iter()
        .filter(|p| p.is_file())
        .collect())
}

pub fn parse_m3u_paths(content: &str, base_dir: &Path) -> Vec<PathBuf> {
    let mut out = Vec::new();
    for raw in content.lines() {
        let line = raw.trim().trim_start_matches('\u{feff}');
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        let candidate = Path::new(line);
        let resolved = if candidate.is_absolute() {
            candidate.to_path_buf()
        } else {
            base_dir.join(candidate)
        };
        out.push(resolved);
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_m3u_ignoring_comments_and_resolving_relative_paths() {
        let content = "\u{feff}#EXTM3U\n#EXTINF:123,Artist - Song\nsong1.flac\n\n/abs/path/song2.mp3\n";
        let base = Path::new("/music");
        let parsed = parse_m3u_paths(content, base);
        assert_eq!(
            parsed,
            vec![
                PathBuf::from("/music/song1.flac"),
                PathBuf::from("/abs/path/song2.mp3"),
            ]
        );
    }

    #[test]
    fn roundtrips_m3u_file() {
        let tmp = std::env::temp_dir().join(format!("shyntax_m3u_test_{}", std::process::id()));
        let _ = fs::remove_dir_all(&tmp);
        fs::create_dir_all(&tmp).unwrap();
        let a = tmp.join("a.flac");
        let b = tmp.join("b.mp3");
        fs::write(&a, b"").unwrap();
        fs::write(&b, b"").unwrap();
        let pl = tmp.join("test.m3u8");
        save_m3u(&pl, &[a.clone(), b.clone(), tmp.join("missing.wav")]).unwrap();

        let loaded = load_m3u(&pl).unwrap();
        let _ = fs::remove_dir_all(&tmp);
        assert_eq!(loaded, vec![a, b]);
    }
}
