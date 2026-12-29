//! OS integration layer:
//! - Native Folder / File / Save dialogs via `rfd` (Windows Explorer IFileDialog & Linux portal)
//! - Windows System Media Transport Controls (SMTC) via `souvlaki`
//! - Windows System Tray icon & context menu via `tray-icon`
//! - Windows Global Media Hotkeys via `global-hotkey`

use std::path::PathBuf;

#[allow(dead_code)]
#[derive(Clone, Debug, PartialEq)]
pub enum OsEvent {
    TogglePlay,
    Play,
    Pause,
    Next,
    Prev,
    Stop,
    ToggleMute,
    ShowWindow,
    Quit,
}

/// Generate a crisp 32x32 RGBA Black Ice Blue emblem icon (used for System Tray & window icon).
pub fn build_app_icon_rgba(size: u32) -> Vec<u8> {
    let mut rgba = vec![0u8; (size * size * 4) as usize];
    let s = size as f32;
    let r_corner = s * 0.25;
    for y in 0..size {
        for x in 0..size {
            let fx = x as f32 + 0.5;
            let fy = y as f32 + 0.5;
            // Rounded square mask
            let dx = (fx - s * 0.5).abs() - (s * 0.5 - r_corner);
            let dy = (fy - s * 0.5).abs() - (s * 0.5 - r_corner);
            let outside = (dx.max(0.0).hypot(dy.max(0.0))) - r_corner;
            let idx = ((y * size + x) * 4) as usize;
            if outside > 0.5 {
                continue;
            }
            // Background dark ice card + glowing cyan border
            let border = outside > -2.2;
            let nx = fx / s;
            let ny = fy / s;
            // Stylized geometric "S" glyph inside
            let in_s = (ny >= 0.20 && ny <= 0.33 && nx >= 0.24 && nx <= 0.78)
                || (ny >= 0.44 && ny <= 0.56 && nx >= 0.24 && nx <= 0.76)
                || (ny >= 0.67 && ny <= 0.80 && nx >= 0.22 && nx <= 0.76)
                || (nx >= 0.24 && nx <= 0.38 && ny >= 0.20 && ny <= 0.56)
                || (nx >= 0.62 && nx <= 0.76 && ny >= 0.44 && ny <= 0.80);

            let (r, g, b, a) = if in_s {
                (0xB8, 0xF2, 0xFF, 0xFF)
            } else if border {
                (0x62, 0xD9, 0xFF, 0xFF)
            } else {
                (0x0C, 0x22, 0x3A, 0xFF)
            };
            rgba[idx] = r;
            rgba[idx + 1] = g;
            rgba[idx + 2] = b;
            rgba[idx + 3] = a;
        }
    }
    rgba
}

/// Native folder picker dialog (Windows Explorer IFileDialog).
pub fn pick_music_folder() -> Option<PathBuf> {
    #[cfg(windows)]
    {
        rfd::FileDialog::new()
            .set_title("Pilih Folder Musik — SHYNTAX AUDIO")
            .pick_folder()
    }
    #[cfg(not(windows))]
    {
        None
    }
}

/// Native audio/playlist file picker dialog.
pub fn pick_audio_or_playlist_files() -> Option<Vec<PathBuf>> {
    #[cfg(windows)]
    {
        rfd::FileDialog::new()
            .set_title("Buka File Audio atau Playlist — SHYNTAX AUDIO")
            .add_filter(
                "Audio & Playlist",
                &[
                    "flac", "wav", "mp3", "m4a", "aac", "ogg", "opus", "aiff", "alac", "m3u",
                    "m3u8",
                ],
            )
            .pick_files()
    }
    #[cfg(not(windows))]
    {
        None
    }
}

/// Native save dialog for M3U8 playlist or EQ JSON profile.
pub fn pick_save_file(
    title: &str,
    default_name: &str,
    filter_name: &str,
    ext: &str,
) -> Option<PathBuf> {
    #[cfg(windows)]
    {
        rfd::FileDialog::new()
            .set_title(title)
            .set_file_name(default_name)
            .add_filter(filter_name, &[ext])
            .save_file()
    }
    #[cfg(not(windows))]
    {
        let _ = (title, default_name, filter_name, ext);
        None
    }
}

/// Native open dialog for EQ JSON/AutoEQ profile file.
pub fn pick_profile_file() -> Option<PathBuf> {
    #[cfg(windows)]
    {
        rfd::FileDialog::new()
            .set_title("Impor Profil EQ / Bundel (.shyntax-preset / .json / .txt) — SHYNTAX AUDIO")
            .add_filter("Shyntax EQ / Bundle", &["shyntax-preset", "json", "txt"])
            .pick_file()
    }
    #[cfg(not(windows))]
    {
        None
    }
}

/// Native open dialog for replacing album cover art image.
pub fn pick_cover_image_file() -> Option<PathBuf> {
    #[cfg(windows)]
    {
        rfd::FileDialog::new()
            .set_title("Pilih Gambar Cover Album — SHYNTAX AUDIO")
            .add_filter("Gambar", &["jpg", "jpeg", "png", "webp"])
            .pick_file()
    }
    #[cfg(not(windows))]
    {
        None
    }
}

/// Default loopback port for single-instance CLI "Open With" forwarding.
pub const SINGLE_INSTANCE_PORT: u16 = 47891;

/// If another SHYNTAX AUDIO instance is already listening on loopback, forward CLI paths
/// (or a RAISE wake-up command) to it and return `true` so the new process can exit cleanly.
pub fn try_forward_args_to_existing(paths: &[PathBuf]) -> bool {
    try_forward_args_on_port(SINGLE_INSTANCE_PORT, paths)
}

pub fn try_forward_args_on_port(port: u16, paths: &[PathBuf]) -> bool {
    use std::io::Write;
    use std::net::{SocketAddr, TcpStream};
    use std::time::Duration;

    let addr: SocketAddr = ([127, 0, 0, 1], port).into();
    let Ok(mut stream) = TcpStream::connect_timeout(&addr, Duration::from_millis(180)) else {
        return false;
    };
    let _ = stream.set_write_timeout(Some(Duration::from_millis(300)));
    let mut payload = String::from("SHYNTAX-IPC-V1\n");
    if paths.is_empty() {
        payload.push_str("RAISE\n");
    } else {
        for p in paths {
            let clean = p.to_string_lossy().replace(['\r', '\n'], "");
            if !clean.is_empty() {
                payload.push_str("OPEN:");
                payload.push_str(&clean);
                payload.push('\n');
            }
        }
    }
    stream.write_all(payload.as_bytes()).is_ok()
}

/// Background loopback listener that receives forwarded CLI audio/playlist paths
/// when the user double-clicks a file in Windows Explorer while SHYNTAX AUDIO is running.
pub struct SingleInstanceServer {
    rx: std::sync::mpsc::Receiver<Vec<PathBuf>>,
    stop: std::sync::Arc<std::sync::atomic::AtomicBool>,
}

impl SingleInstanceServer {
    pub fn start() -> Option<Self> {
        Self::start_on_port(SINGLE_INSTANCE_PORT).ok().map(|(srv, _)| srv)
    }

    pub fn start_on_port(port: u16) -> Result<(Self, u16), String> {
        use std::io::Read;
        use std::net::TcpListener;
        use std::sync::{
            atomic::{AtomicBool, Ordering},
            mpsc, Arc,
        };
        use std::time::Duration;

        let listener = TcpListener::bind(("127.0.0.1", port))
            .map_err(|e| format!("SingleInstance bind failed: {e}"))?;
        let bound_port = listener
            .local_addr()
            .map(|a| a.port())
            .unwrap_or(port);
        let _ = listener.set_nonblocking(true);

        let (tx, rx) = mpsc::channel();
        let stop = Arc::new(AtomicBool::new(false));
        let stop_bg = Arc::clone(&stop);

        std::thread::spawn(move || {
            while !stop_bg.load(Ordering::Relaxed) {
                match listener.accept() {
                    Ok((mut stream, _)) => {
                        let _ = stream.set_read_timeout(Some(Duration::from_millis(300)));
                        let mut buf = String::new();
                        let _ = stream.read_to_string(&mut buf);
                        let mut lines = buf.lines();
                        if lines.next().map(str::trim) != Some("SHYNTAX-IPC-V1") {
                            continue;
                        }
                        let mut batch = Vec::new();
                        let mut saw_raise = false;
                        for line in lines {
                            if let Some(p) = line.strip_prefix("OPEN:") {
                                let trimmed = p.trim();
                                if !trimmed.is_empty() {
                                    batch.push(PathBuf::from(trimmed));
                                }
                            } else if line.trim() == "RAISE" {
                                saw_raise = true;
                            }
                        }
                        if !batch.is_empty() || saw_raise {
                            let _ = tx.send(batch);
                        }
                    }
                    Err(ref e) if e.kind() == std::io::ErrorKind::WouldBlock => {
                        std::thread::sleep(Duration::from_millis(45));
                    }
                    Err(_) => break,
                }
            }
        });

        Ok((Self { rx, stop }, bound_port))
    }

    /// Returns `Some(paths)` when another instance sent a wake-up or open request.
    /// An empty `Vec` indicates a plain RAISE request.
    pub fn poll(&self) -> Option<Vec<PathBuf>> {
        let mut combined = Vec::new();
        let mut received_any = false;
        while let Ok(batch) = self.rx.try_recv() {
            received_any = true;
            combined.extend(batch);
        }
        if received_any {
            Some(combined)
        } else {
            None
        }
    }
}

impl Drop for SingleInstanceServer {
    fn drop(&mut self) {
        self.stop.store(true, std::sync::atomic::Ordering::Relaxed);
    }
}

#[cfg(windows)]
mod platform {
    use super::{build_app_icon_rgba, OsEvent};
    use global_hotkey::{
        hotkey::{Code, HotKey},
        GlobalHotKeyEvent, GlobalHotKeyManager, HotKeyState,
    };
    use raw_window_handle::{HasWindowHandle, RawWindowHandle};
    use souvlaki::{MediaControlEvent, MediaControls, MediaMetadata, MediaPlayback, PlatformConfig};
    use std::sync::mpsc;
    use std::time::Duration;
    use tray_icon::{
        menu::{Menu, MenuEvent, MenuItem, PredefinedMenuItem},
        Icon, MouseButton, MouseButtonState, TrayIcon, TrayIconBuilder, TrayIconEvent,
    };

    pub struct OsBridge {
        media: Option<MediaControls>,
        media_rx: Option<mpsc::Receiver<OsEvent>>,
        _tray: Option<TrayIcon>,
        _hotkeys: Option<GlobalHotKeyManager>,
        hk_play: Option<u32>,
        hk_next: Option<u32>,
        hk_prev: Option<u32>,
        hk_stop: Option<u32>,
        last_title: String,
        last_artist: String,
        last_playing: Option<bool>,
    }

    impl OsBridge {
        pub fn new(cc: &eframe::CreationContext<'_>) -> Self {
            // 1. Windows SMTC via souvlaki
            let (media, media_rx) = Self::init_smtc(cc);
            // 2. Windows System Tray via tray-icon
            let tray = Self::init_tray();
            // 3. Windows Global Media Hotkeys via global-hotkey
            let (hotkeys, hk_play, hk_next, hk_prev, hk_stop) = Self::init_hotkeys();

            Self {
                media,
                media_rx,
                _tray: tray,
                _hotkeys: hotkeys,
                hk_play,
                hk_next,
                hk_prev,
                hk_stop,
                last_title: String::new(),
                last_artist: String::new(),
                last_playing: None,
            }
        }

        fn init_smtc(
            cc: &eframe::CreationContext<'_>,
        ) -> (Option<MediaControls>, Option<mpsc::Receiver<OsEvent>>) {
            let hwnd = match cc.window_handle() {
                Ok(handle) => match handle.as_raw() {
                    RawWindowHandle::Win32(h) => Some(h.hwnd.get() as *mut std::ffi::c_void),
                    _ => None,
                },
                Err(_) => None,
            };
            let Some(hwnd_ptr) = hwnd else {
                return (None, None);
            };
            let config = PlatformConfig {
                display_name: "SHYNTAX AUDIO",
                dbus_name: "shyntax_audio",
                hwnd: Some(hwnd_ptr),
            };
            let Ok(mut controls) = MediaControls::new(config) else {
                return (None, None);
            };
            let (tx, rx) = mpsc::channel();
            if controls
                .attach(move |ev| {
                    let mapped = match ev {
                        MediaControlEvent::Play => Some(OsEvent::Play),
                        MediaControlEvent::Pause => Some(OsEvent::Pause),
                        MediaControlEvent::Toggle => Some(OsEvent::TogglePlay),
                        MediaControlEvent::Next => Some(OsEvent::Next),
                        MediaControlEvent::Previous => Some(OsEvent::Prev),
                        MediaControlEvent::Stop => Some(OsEvent::Stop),
                        MediaControlEvent::Raise => Some(OsEvent::ShowWindow),
                        MediaControlEvent::Quit => Some(OsEvent::Quit),
                        _ => None,
                    };
                    if let Some(m) = mapped {
                        let _ = tx.send(m);
                    }
                })
                .is_err()
            {
                return (None, None);
            }
            (Some(controls), Some(rx))
        }

        fn init_tray() -> Option<TrayIcon> {
            let menu = Menu::new();
            let show_item = MenuItem::with_id("tray_show", "Tampilkan SHYNTAX AUDIO", true, None);
            let play_item = MenuItem::with_id("tray_play", "Putar / Jeda", true, None);
            let next_item = MenuItem::with_id("tray_next", "Lagu Berikutnya", true, None);
            let prev_item = MenuItem::with_id("tray_prev", "Lagu Sebelumnya", true, None);
            let mute_item = MenuItem::with_id("tray_mute", "Bisu / Bunyikan", true, None);
            let quit_item = MenuItem::with_id("tray_quit", "Keluar", true, None);
            let _ = menu.append(&show_item);
            let _ = menu.append(&PredefinedMenuItem::separator());
            let _ = menu.append(&play_item);
            let _ = menu.append(&next_item);
            let _ = menu.append(&prev_item);
            let _ = menu.append(&mute_item);
            let _ = menu.append(&PredefinedMenuItem::separator());
            let _ = menu.append(&quit_item);

            let rgba = build_app_icon_rgba(32);
            let icon = Icon::from_rgba(rgba, 32, 32).ok()?;
            TrayIconBuilder::new()
                .with_menu(Box::new(menu))
                .with_tooltip("SHYNTAX AUDIO — Black Ice Blue")
                .with_icon(icon)
                .build()
                .ok()
        }

        fn init_hotkeys() -> (
            Option<GlobalHotKeyManager>,
            Option<u32>,
            Option<u32>,
            Option<u32>,
            Option<u32>,
        ) {
            let Ok(mgr) = GlobalHotKeyManager::new() else {
                return (None, None, None, None, None);
            };
            let play = HotKey::new(None, Code::MediaPlayPause);
            let next = HotKey::new(None, Code::MediaTrackNext);
            let prev = HotKey::new(None, Code::MediaTrackPrevious);
            let stop = HotKey::new(None, Code::MediaStop);
            let hk_play = mgr.register(play).ok().map(|_| play.id());
            let hk_next = mgr.register(next).ok().map(|_| next.id());
            let hk_prev = mgr.register(prev).ok().map(|_| prev.id());
            let hk_stop = mgr.register(stop).ok().map(|_| stop.id());
            (Some(mgr), hk_play, hk_next, hk_prev, hk_stop)
        }

        pub fn headless() -> Self {
            Self {
                media: None,
                media_rx: None,
                _tray: None,
                _hotkeys: None,
                hk_play: None,
                hk_next: None,
                hk_prev: None,
                hk_stop: None,
                last_title: String::new(),
                last_artist: String::new(),
                last_playing: None,
            }
        }

        pub fn sync_now_playing(
            &mut self,
            title: &str,
            artist: &str,
            album: &str,
            duration_secs: f64,
            playing: bool,
        ) {
            let Some(controls) = &mut self.media else {
                return;
            };
            if title != self.last_title || artist != self.last_artist {
                let dur = if duration_secs > 0.1 {
                    Some(Duration::from_secs_f64(duration_secs))
                } else {
                    None
                };
                let _ = controls.set_metadata(MediaMetadata {
                    title: if title.is_empty() { None } else { Some(title) },
                    artist: if artist.is_empty() { None } else { Some(artist) },
                    album: if album.is_empty() { None } else { Some(album) },
                    duration: dur,
                    cover_url: None,
                });
                self.last_title = title.to_string();
                self.last_artist = artist.to_string();
            }
            if self.last_playing != Some(playing) {
                let state = if title.is_empty() {
                    MediaPlayback::Stopped
                } else if playing {
                    MediaPlayback::Playing { progress: None }
                } else {
                    MediaPlayback::Paused { progress: None }
                };
                let _ = controls.set_playback(state);
                self.last_playing = Some(playing);
            }
        }

        pub fn poll_events(&self) -> Vec<OsEvent> {
            let mut out = Vec::new();
            if let Some(rx) = &self.media_rx {
                while let Ok(ev) = rx.try_recv() {
                    out.push(ev);
                }
            }
            while let Ok(ev) = TrayIconEvent::receiver().try_recv() {
                if let TrayIconEvent::Click {
                    button: MouseButton::Left,
                    button_state: MouseButtonState::Up,
                    ..
                }
                | TrayIconEvent::DoubleClick {
                    button: MouseButton::Left,
                    ..
                } = ev
                {
                    out.push(OsEvent::ShowWindow);
                }
            }
            while let Ok(ev) = MenuEvent::receiver().try_recv() {
                match ev.id.0.as_str() {
                    "tray_show" => out.push(OsEvent::ShowWindow),
                    "tray_play" => out.push(OsEvent::TogglePlay),
                    "tray_next" => out.push(OsEvent::Next),
                    "tray_prev" => out.push(OsEvent::Prev),
                    "tray_mute" => out.push(OsEvent::ToggleMute),
                    "tray_quit" => out.push(OsEvent::Quit),
                    _ => {}
                }
            }
            while let Ok(ev) = GlobalHotKeyEvent::receiver().try_recv() {
                if ev.state != HotKeyState::Pressed {
                    continue;
                }
                if Some(ev.id) == self.hk_play {
                    out.push(OsEvent::TogglePlay);
                } else if Some(ev.id) == self.hk_next {
                    out.push(OsEvent::Next);
                } else if Some(ev.id) == self.hk_prev {
                    out.push(OsEvent::Prev);
                } else if Some(ev.id) == self.hk_stop {
                    out.push(OsEvent::Stop);
                }
            }
            out
        }

        pub fn status_summary(&self) -> String {
            let mut parts = Vec::new();
            if self.media.is_some() {
                parts.push("SMTC Aktif");
            }
            if self._tray.is_some() {
                parts.push("System Tray Aktif");
            }
            if self._hotkeys.is_some() {
                parts.push("Global Media Keys Aktif");
            }
            if parts.is_empty() {
                "Integrasi OS Windows: Mode Standar".to_string()
            } else {
                parts.join(" • ")
            }
        }
    }
}

#[cfg(not(windows))]
mod platform {
    use super::OsEvent;

    pub struct OsBridge;

    impl OsBridge {
        pub fn new(_cc: &eframe::CreationContext<'_>) -> Self {
            Self
        }

        pub fn headless() -> Self {
            Self
        }

        pub fn sync_now_playing(
            &mut self,
            _title: &str,
            _artist: &str,
            _album: &str,
            _duration_secs: f64,
            _playing: bool,
        ) {
        }

        pub fn poll_events(&self) -> Vec<OsEvent> {
            Vec::new()
        }

        pub fn status_summary(&self) -> String {
            "Native Dialog aktif (SMTC & System Tray khusus Windows)".to_string()
        }
    }
}

pub use platform::OsBridge;

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn procedural_app_icon_has_expected_rgba_dimensions_and_ice_blue_pixels() {
        let rgba = build_app_icon_rgba(32);
        assert_eq!(rgba.len(), 32 * 32 * 4);
        let has_ice_pixel = rgba
            .chunks_exact(4)
            .any(|px| px[0] == 0xB8 && px[1] == 0xF2 && px[2] == 0xFF && px[3] == 0xFF);
        assert!(has_ice_pixel, "expected bright ice-blue 'S' pixels in tray icon");
    }

    #[test]
    fn single_instance_ipc_forwards_cli_paths_over_loopback() {
        let (srv, port) = SingleInstanceServer::start_on_port(0).expect("bind ephemeral port");
        let sent = vec![PathBuf::from("/music/track1.flac"), PathBuf::from("/music/track2.wav")];
        assert!(try_forward_args_on_port(port, &sent));

        let mut got = None;
        for _ in 0..30 {
            if let Some(paths) = srv.poll() {
                got = Some(paths);
                break;
            }
            std::thread::sleep(std::time::Duration::from_millis(15));
        }
        assert_eq!(got, Some(sent));
    }
}
