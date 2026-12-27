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

/// Directory storing user-created named playlists beside config.ini.
pub fn playlists_dir() -> PathBuf {
    let cfg = crate::settings::config_path();
    cfg.parent()
        .map(|p| p.join("playlists"))
        .unwrap_or_else(|| PathBuf::from("playlists"))
}

pub fn sanitize_playlist_name(raw: &str) -> String {
    raw.trim()
        .chars()
        .take(36)
        .map(|c| match c {
            '/' | '\\' | ':' | '*' | '?' | '"' | '<' | '>' | '|' | '\r' | '\n' => '_',
            other => other,
        })
        .collect::<String>()
        .trim()
        .to_string()
}

pub fn list_named_playlists_in(dir: &Path) -> Vec<String> {
    let Ok(entries) = fs::read_dir(dir) else {
        return Vec::new();
    };
    let mut names: Vec<String> = entries
        .flatten()
        .map(|e| e.path())
        .filter(|p| {
            p.is_file()
                && matches!(
                    p.extension()
                        .and_then(|e| e.to_str())
                        .map(|s| s.to_ascii_lowercase())
                        .as_deref(),
                    Some("m3u" | "m3u8")
                )
        })
        .filter_map(|p| p.file_stem().and_then(|s| s.to_str()).map(String::from))
        .collect();
    names.sort_by_key(|n| n.to_lowercase());
    names
}

pub fn save_named_playlist_in(dir: &Path, name: &str, paths: &[PathBuf]) -> Result<PathBuf, String> {
    let clean = sanitize_playlist_name(name);
    if clean.is_empty() {
        return Err("Nama playlist tidak boleh kosong".to_string());
    }
    fs::create_dir_all(dir).map_err(|e| format!("Gagal membuat folder playlist: {e}"))?;
    let dest = dir.join(format!("{clean}.m3u8"));
    save_m3u(&dest, paths)?;
    Ok(dest)
}

pub fn load_named_playlist_in(dir: &Path, name: &str) -> Result<Vec<PathBuf>, String> {
    let clean = sanitize_playlist_name(name);
    let m3u8 = dir.join(format!("{clean}.m3u8"));
    if m3u8.is_file() {
        return load_m3u(&m3u8);
    }
    load_m3u(&dir.join(format!("{clean}.m3u")))
}

pub fn append_to_named_playlist_in(dir: &Path, name: &str, track_path: &Path) -> Result<usize, String> {
    let mut existing = load_named_playlist_in(dir, name).unwrap_or_default();
    if !existing.iter().any(|p| p == track_path) {
        existing.push(track_path.to_path_buf());
    }
    save_named_playlist_in(dir, name, &existing)?;
    Ok(existing.len())
}

pub fn delete_named_playlist_in(dir: &Path, name: &str) -> Result<(), String> {
    let clean = sanitize_playlist_name(name);
    let m3u8 = dir.join(format!("{clean}.m3u8"));
    let m3u = dir.join(format!("{clean}.m3u"));
    if m3u8.is_file() {
        fs::remove_file(&m3u8).map_err(|e| format!("Gagal menghapus playlist: {e}"))
    } else if m3u.is_file() {
        fs::remove_file(&m3u).map_err(|e| format!("Gagal menghapus playlist: {e}"))
    } else {
        Ok(())
    }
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

    #[test]
    fn multi_playlist_manager_saves_lists_appends_and_deletes() {
        let tmp = std::env::temp_dir().join(format!("shyntax_multipl_{}", std::process::id()));
        let _ = fs::remove_dir_all(&tmp);
        let pl_dir = tmp.join("playlists");
        fs::create_dir_all(&pl_dir).unwrap();
        let song1 = tmp.join("one.flac");
        let song2 = tmp.join("two.mp3");
        fs::write(&song1, b"").unwrap();
        fs::write(&song2, b"").unwrap();

        save_named_playlist_in(&pl_dir, "Chill Night", &[song1.clone()]).unwrap();
        let count = append_to_named_playlist_in(&pl_dir, "Chill Night", &song2).unwrap();
        assert_eq!(count, 2);
        assert_eq!(list_named_playlists_in(&pl_dir), vec!["Chill Night"]);
        assert_eq!(
            load_named_playlist_in(&pl_dir, "Chill Night").unwrap(),
            vec![song1, song2]
        );

        delete_named_playlist_in(&pl_dir, "Chill Night").unwrap();
        assert!(list_named_playlists_in(&pl_dir).is_empty());
        let _ = fs::remove_dir_all(&tmp);
    }
}
