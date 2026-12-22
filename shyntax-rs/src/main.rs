#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

mod audio;
mod dsp;
mod lyrics;
mod playlist;
mod settings;
mod stretch;
#[cfg(windows)]
mod wasapi_exclusive;

use audio::{compute_spectrum_bars, is_supported_audio, scan_folder, Player, Track, VIS_SAMPLES};
use dsp::{
    expand_10_to_31, DspParams, BAND_COUNT, EQ_LABELS, PRESETS, TEN_BAND_INDICES, TEN_BAND_LABELS,
};
use lyrics::LyricLine;
use eframe::egui::{
    self, Align, Color32, CornerRadius, Layout, Pos2, Rect, RichText, ScrollArea, Sense, Slider,
    Stroke, Vec2,
};
use settings::{sanitize_preset_name, AppSettings};
use std::path::PathBuf;
use std::time::Duration;

const VIS_BARS: usize = 32;

#[derive(Clone, Copy, PartialEq, Eq)]
enum VisualizerMode {
    Off,
    Waveform,
    Spectrum,
}

const BG_DARK: Color32 = Color32::from_rgb(0x06, 0x09, 0x0E);
const PANEL_BG: Color32 = Color32::from_rgb(0x0C, 0x11, 0x18);
const CARD_BG: Color32 = Color32::from_rgb(0x11, 0x18, 0x22);
const ICE_BLUE: Color32 = Color32::from_rgb(0x62, 0xD9, 0xFF);
const MUTED: Color32 = Color32::from_rgb(0x93, 0xA8, 0xBC);

fn main() -> eframe::Result<()> {
    let options = eframe::NativeOptions {
        viewport: egui::ViewportBuilder::default()
            .with_inner_size([1080.0, 680.0])
            .with_min_inner_size([780.0, 520.0])
            .with_title("SHYNTAX AUDIO"),
        ..Default::default()
    };
    eframe::run_native(
        "SHYNTAX AUDIO",
        options,
        Box::new(|cc| {
            apply_theme(&cc.egui_ctx);
            Ok(Box::new(ShyntaxApp::new()))
        }),
    )
}

fn apply_theme(ctx: &egui::Context) {
    let mut visuals = egui::Visuals::dark();
    visuals.window_fill = BG_DARK;
    visuals.panel_fill = BG_DARK;
    visuals.extreme_bg_color = PANEL_BG;
    visuals.widgets.inactive.bg_fill = CARD_BG;
    visuals.widgets.hovered.bg_fill = Color32::from_rgb(0x18, 0x24, 0x33);
    visuals.widgets.active.bg_fill = ICE_BLUE;
    visuals.selection.bg_fill = Color32::from_rgb(0x18, 0x4A, 0x62);
    visuals.selection.stroke = Stroke::new(1.0_f32, ICE_BLUE);
    ctx.set_visuals(visuals);
}

struct ShyntaxApp {
    player: Player,
    folder_input: String,
    search: String,
    tracks: Vec<Track>,
    current_index: Option<usize>,
    status: String,
    volume: f32,
    speed: f32,
    pitch_semitones: f32,
    dsp: DspParams,
    band_view_31: bool,
    selected_preset: String,
    custom_presets: Vec<(String, [f32; BAND_COUNT])>,
    custom_preset_name: String,
    vis_mode: VisualizerMode,
    vis_bars: [f32; VIS_BARS],
    pre_mute_volume: f32,
    lyrics_source: Option<String>,
    lyrics_lines: Vec<LyricLine>,
    show_lyrics: bool,
    last_active_lyric: Option<usize>,
    lyrics_status: String,
    lyrics_rx: Option<std::sync::mpsc::Receiver<Result<(String, Vec<LyricLine>), String>>>,
    lyrics_fetching: bool,
    bit_perfect: bool,
    output_device: String,
    output_devices: Vec<String>,
    shuffle: bool,
    repeat_mode: u8, // 0=Off, 1=All, 2=One
    favorites: Vec<String>,
    show_favorites_only: bool,
    ab_a: Option<f64>,
    ab_b: Option<f64>,
    sleep_deadline: Option<std::time::Instant>,
    sleep_minutes: u32,
    last_window_title: String,
}

impl ShyntaxApp {
    fn new() -> Self {
        let loaded = settings::load();
        let output_devices = audio::list_output_devices();
        let player = Player::new();
        player.set_volume(loaded.volume);
        player.set_speed(loaded.speed);
        player.set_pitch_semitones(loaded.pitch_semitones);
        player.set_dsp(loaded.dsp.clone());
        let mut dev_err = None;
        if !loaded.output_device.is_empty() {
            if let Err(err) = player.set_output_device(Some(loaded.output_device.clone())) {
                dev_err = Some(err);
            }
        }
        let mut bit_perfect = loaded.bit_perfect;
        let mut bp_err = None;
        if bit_perfect {
            if let Err(err) = player.set_bit_perfect(true) {
                bp_err = Some(err);
                bit_perfect = false;
            }
        }

        let folder_path = PathBuf::from(loaded.folder.trim());
        let tracks = if folder_path.is_dir() {
            scan_folder(&folder_path)
        } else {
            Vec::new()
        };

        let status = match (bp_err.or(dev_err), &player.output_error) {
            (Some(err), _) => format!("Audio setup warning: {err}"),
            (None, Some(err)) => format!("Audio output unavailable: {err}"),
            (None, None) if !tracks.is_empty() => format!("Loaded {} audio tracks", tracks.len()),
            (None, None) => "Enter a music folder path and click Scan".to_string(),
        };

        let pre_mute_volume = loaded.volume.max(0.5);
        Self {
            player,
            folder_input: loaded.folder,
            search: String::new(),
            tracks,
            current_index: None,
            status,
            volume: loaded.volume,
            speed: loaded.speed,
            pitch_semitones: loaded.pitch_semitones,
            dsp: loaded.dsp,
            band_view_31: loaded.band_view_31,
            selected_preset: loaded.selected_preset,
            custom_presets: loaded.custom_presets,
            custom_preset_name: String::new(),
            vis_mode: VisualizerMode::Spectrum,
            vis_bars: [0.0; VIS_BARS],
            pre_mute_volume,
            lyrics_source: None,
            lyrics_lines: Vec::new(),
            show_lyrics: false,
            last_active_lyric: None,
            lyrics_status: String::new(),
            lyrics_rx: None,
            lyrics_fetching: false,
            bit_perfect,
            output_device: loaded.output_device,
            output_devices,
            shuffle: loaded.shuffle,
            repeat_mode: loaded.repeat_mode,
            favorites: loaded.favorites,
            show_favorites_only: false,
            ab_a: None,
            ab_b: None,
            sleep_deadline: None,
            sleep_minutes: 0,
            last_window_title: "SHYNTAX AUDIO".to_string(),
        }
    }

    fn persist_settings(&self) {
        let s = AppSettings {
            folder: self.folder_input.clone(),
            volume: self.volume,
            speed: self.speed,
            pitch_semitones: self.pitch_semitones,
            band_view_31: self.band_view_31,
            bit_perfect: self.bit_perfect,
            output_device: self.output_device.clone(),
            shuffle: self.shuffle,
            repeat_mode: self.repeat_mode,
            favorites: self.favorites.clone(),
            selected_preset: self.selected_preset.clone(),
            dsp: self.dsp.clone(),
            custom_presets: self.custom_presets.clone(),
        };
        if let Err(err) = settings::save(&s) {
            eprintln!("SHYNTAX settings save error: {err}");
        }
    }

    fn scan(&mut self) {
        let path = PathBuf::from(self.folder_input.trim());
        if !path.is_dir() {
            self.status = format!("Folder not found: {}", path.display());
            return;
        }
        self.tracks = scan_folder(&path);
        self.current_index = None;
        self.status = format!("Found {} audio tracks", self.tracks.len());
        self.persist_settings();
    }

    fn load_playlist_file(&mut self, path: &std::path::Path) {
        match playlist::load_m3u(path) {
            Ok(paths) => {
                let mut loaded_tracks = Vec::new();
                for p in paths {
                    if !is_supported_audio(&p) {
                        continue;
                    }
                    let ext = p
                        .extension()
                        .and_then(|e| e.to_str())
                        .unwrap_or("")
                        .to_uppercase();
                    let title = p
                        .file_stem()
                        .and_then(|s| s.to_str())
                        .unwrap_or("Unknown")
                        .to_string();
                    loaded_tracks.push(Track { path: p, title, ext });
                }
                if loaded_tracks.is_empty() {
                    self.status = format!("Playlist has no valid audio tracks: {}", path.display());
                    return;
                }
                let count = loaded_tracks.len();
                self.tracks = loaded_tracks;
                self.current_index = None;
                self.ab_a = None;
                self.ab_b = None;
                self.status = format!("Loaded {count} tracks from playlist");
            }
            Err(err) => {
                self.status = err;
            }
        }
    }

    fn play_index(&mut self, idx: usize) {
        let Some(track) = self.tracks.get(idx).cloned() else {
            return;
        };
        match self.player.load_file(&track.path) {
            Ok(()) => {
                self.current_index = Some(idx);
                self.player.set_volume(self.volume);
                self.player.set_speed(self.speed);
                self.player.set_pitch_semitones(self.pitch_semitones);
                self.player.set_dsp(self.dsp.clone());
                match lyrics::load_sidecar(&track.path) {
                    Some((name, lines)) => {
                        self.lyrics_source = Some(name);
                        self.lyrics_lines = lines;
                    }
                    None => {
                        self.lyrics_source = None;
                        self.lyrics_lines.clear();
                    }
                }
                self.last_active_lyric = None;
                self.lyrics_status.clear();
                self.lyrics_rx = None;
                self.lyrics_fetching = false;
                self.ab_a = None;
                self.ab_b = None;
                self.status = format!("Playing {}", track.title);
            }
            Err(err) => {
                self.status = format!("Failed to play {}: {err}", track.title);
            }
        }
    }

    fn play_prev(&mut self) {
        if self.tracks.is_empty() {
            return;
        }
        let prev = match self.current_index {
            Some(0) | None => self.tracks.len() - 1,
            Some(i) => i - 1,
        };
        self.play_index(prev);
    }

    fn pick_next_index(&self) -> Option<usize> {
        let len = self.tracks.len();
        if len == 0 {
            return None;
        }
        if self.shuffle && len > 1 {
            let nanos = std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .map(|d| d.subsec_nanos() as usize)
                .unwrap_or(1);
            let cur = self.current_index.unwrap_or(0);
            let offset = 1 + (nanos % (len - 1));
            return Some((cur + offset) % len);
        }
        match self.current_index {
            Some(i) if i + 1 < len => Some(i + 1),
            Some(_) if self.repeat_mode == 1 => Some(0), // Repeat All
            None => Some(0),
            Some(_) => None, // Repeat Off at end
        }
    }

    fn play_next(&mut self) {
        if let Some(next) = self.pick_next_index() {
            self.play_index(next);
        }
    }

    fn handle_track_finished(&mut self) {
        let Some(cur) = self.current_index else {
            return;
        };
        if self.repeat_mode == 2 {
            // Repeat One
            self.player.seek_secs(0.0);
            self.player.set_playing(true);
            return;
        }
        if let Some(next) = self.pick_next_index() {
            if next != cur || self.repeat_mode == 1 {
                self.play_index(next);
            }
        }
    }

    fn sync_dsp(&self) {
        self.player.set_dsp(self.dsp.clone());
    }

    fn toggle_play(&mut self) {
        let playing = self.player.is_playing();
        if self.current_index.is_none() && !self.tracks.is_empty() {
            self.play_index(0);
        } else {
            self.player.set_playing(!playing);
        }
    }

    fn handle_shortcuts(&mut self, ctx: &egui::Context, pos_secs: f64, dur_secs: f64) {
        if ctx.wants_keyboard_input() {
            return;
        }
        let (space, left, right, up, down, next, prev, mute) = ctx.input(|i| {
            (
                i.key_pressed(egui::Key::Space),
                i.key_pressed(egui::Key::ArrowLeft),
                i.key_pressed(egui::Key::ArrowRight),
                i.key_pressed(egui::Key::ArrowUp),
                i.key_pressed(egui::Key::ArrowDown),
                i.key_pressed(egui::Key::N),
                i.key_pressed(egui::Key::P),
                i.key_pressed(egui::Key::M),
            )
        });
        if space {
            self.toggle_play();
        }
        if left && self.current_index.is_some() {
            self.player.seek_secs((pos_secs - 5.0).max(0.0));
        }
        if right && self.current_index.is_some() {
            self.player.seek_secs((pos_secs + 5.0).min(dur_secs));
        }
        if up {
            self.volume = (self.volume + 0.05).clamp(0.0, 1.0);
            self.player.set_volume(self.volume);
        }
        if down {
            self.volume = (self.volume - 0.05).clamp(0.0, 1.0);
            self.player.set_volume(self.volume);
        }
        if next {
            self.play_next();
        }
        if prev {
            self.play_prev();
        }
        if mute {
            if self.volume > 0.0 {
                self.pre_mute_volume = self.volume;
                self.volume = 0.0;
            } else {
                self.volume = self.pre_mute_volume.max(0.05);
            }
            self.player.set_volume(self.volume);
        }
    }

    fn handle_dropped_files(&mut self, ctx: &egui::Context) {
        let dropped = ctx.input(|i| i.raw.dropped_files.clone());
        if dropped.is_empty() {
            return;
        }
        let mut first_new: Option<usize> = None;
        let mut added = 0usize;
        for file in dropped {
            let Some(path) = file.path else {
                continue;
            };
            if path.is_dir() {
                self.folder_input = path.to_string_lossy().into_owned();
                self.scan();
                return;
            }
            if matches!(
                path.extension()
                    .and_then(|e| e.to_str())
                    .map(|s| s.to_ascii_lowercase())
                    .as_deref(),
                Some("m3u" | "m3u8")
            ) {
                self.load_playlist_file(&path);
                return;
            }
            if !is_supported_audio(&path) {
                continue;
            }
            let idx = if let Some(existing) = self.tracks.iter().position(|t| t.path == path) {
                existing
            } else {
                let ext = path
                    .extension()
                    .and_then(|e| e.to_str())
                    .unwrap_or("")
                    .to_uppercase();
                let title = path
                    .file_stem()
                    .and_then(|s| s.to_str())
                    .unwrap_or("Unknown")
                    .to_string();
                self.tracks.push(Track { path, title, ext });
                added += 1;
                self.tracks.len() - 1
            };
            if first_new.is_none() {
                first_new = Some(idx);
            }
        }
        if let Some(idx) = first_new {
            self.play_index(idx);
            if added > 1 {
                self.status = format!("Added {added} dropped tracks");
            }
        }
    }
}

impl eframe::App for ShyntaxApp {
    fn update(&mut self, ctx: &egui::Context, _frame: &mut eframe::Frame) {
        let info = self.player.info();
        if let Some(rx) = &self.lyrics_rx {
            match rx.try_recv() {
                Ok(Ok((name, lines))) => {
                    self.lyrics_source = Some(name);
                    self.lyrics_lines = lines;
                    self.last_active_lyric = None;
                    self.show_lyrics = true;
                    self.lyrics_status = "Lirik online ditemukan & disimpan.".to_string();
                    self.lyrics_rx = None;
                    self.lyrics_fetching = false;
                }
                Ok(Err(msg)) => {
                    self.lyrics_status = msg;
                    self.lyrics_rx = None;
                    self.lyrics_fetching = false;
                }
                Err(std::sync::mpsc::TryRecvError::Disconnected) => {
                    self.lyrics_status = "Gagal mengambil lirik online.".to_string();
                    self.lyrics_rx = None;
                    self.lyrics_fetching = false;
                }
                Err(std::sync::mpsc::TryRecvError::Empty) => {
                    ctx.request_repaint_after(Duration::from_millis(100));
                }
            }
        }
        if info.finished && self.current_index.is_some() {
            self.handle_track_finished();
        }
        // Sleep timer countdown
        if let Some(deadline) = self.sleep_deadline {
            if std::time::Instant::now() >= deadline {
                self.player.set_playing(false);
                self.sleep_deadline = None;
                self.sleep_minutes = 0;
                self.status = "Sleep timer finished — playback paused".to_string();
            } else {
                ctx.request_repaint_after(Duration::from_secs(1));
            }
        }
        // A-B loop seek
        if self.player.is_playing() {
            if let (Some(a), Some(b)) = (self.ab_a, self.ab_b) {
                if b > a + 0.1 && info.position_secs >= b {
                    self.player.seek_secs(a);
                }
            }
        }
        // Dynamic window title
        let desired_title = if let Some(track) = self.current_index.and_then(|i| self.tracks.get(i))
        {
            if !info.artist.is_empty() {
                format!("{} — {} | SHYNTAX AUDIO", track.title, info.artist)
            } else {
                format!("{} | SHYNTAX AUDIO", track.title)
            }
        } else {
            "SHYNTAX AUDIO".to_string()
        };
        if desired_title != self.last_window_title {
            ctx.send_viewport_cmd(egui::ViewportCommand::Title(desired_title.clone()));
            self.last_window_title = desired_title;
        }
        self.handle_shortcuts(ctx, info.position_secs, info.duration_secs);
        self.handle_dropped_files(ctx);
        if self.player.is_playing() {
            let ms = if self.vis_mode == VisualizerMode::Off {
                100
            } else {
                33
            };
            ctx.request_repaint_after(Duration::from_millis(ms));
        }

        if ctx.input(|i| !i.raw.hovered_files.is_empty()) {
            let painter = ctx.layer_painter(egui::LayerId::new(
                egui::Order::Foreground,
                egui::Id::new("drop_overlay"),
            ));
            let screen = ctx.screen_rect();
            painter.rect_filled(screen, CornerRadius::ZERO, Color32::from_black_alpha(170));
            painter.text(
                screen.center(),
                egui::Align2::CENTER_CENTER,
                "Drop folder or audio files to play",
                egui::FontId::proportional(24.0),
                ICE_BLUE,
            );
        }

        // Top bar: brand + folder scan
        egui::TopBottomPanel::top("top_bar")
            .frame(egui::Frame::new().fill(PANEL_BG).inner_margin(12.0))
            .show(ctx, |ui| {
                ui.horizontal(|ui| {
                    ui.label(RichText::new("SHYNTAX").color(ICE_BLUE).strong().size(18.0));
                    ui.label(RichText::new("AUDIO").color(Color32::WHITE).strong().size(18.0));
                    ui.separator();
                    ui.label(RichText::new("Music folder:").color(MUTED));
                    let resp = ui.add(
                        egui::TextEdit::singleline(&mut self.folder_input)
                            .desired_width(340.0)
                            .hint_text("/path/to/music"),
                    );
                    if (resp.lost_focus() && ui.input(|i| i.key_pressed(egui::Key::Enter)))
                        || ui.button("Scan").clicked()
                    {
                        self.scan();
                    }
                    ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                        ui.label(RichText::new(&self.status).color(MUTED).size(12.0));
                    });
                });
            });

        // Left panel: Library
        egui::SidePanel::left("library")
            .default_width(280.0)
            .resizable(true)
            .frame(egui::Frame::new().fill(PANEL_BG).inner_margin(10.0))
            .show(ctx, |ui| {
                ui.horizontal(|ui| {
                    ui.label(RichText::new("LIBRARY").color(ICE_BLUE).strong().size(11.0));
                    ui.label(
                        RichText::new(format!("({})", self.tracks.len()))
                            .color(MUTED)
                            .size(11.0),
                    );
                    ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                        if ui
                            .selectable_label(self.show_favorites_only, "★ Favs")
                            .clicked()
                        {
                            self.show_favorites_only = true;
                        }
                        if ui
                            .selectable_label(!self.show_favorites_only, "All")
                            .clicked()
                        {
                            self.show_favorites_only = false;
                        }
                    });
                });
                ui.add_space(4.0);
                ui.add(
                    egui::TextEdit::singleline(&mut self.search)
                        .hint_text("Search tracks...")
                        .desired_width(f32::INFINITY),
                );
                ui.add_space(4.0);
                ui.horizontal(|ui| {
                    if ui
                        .add_enabled(
                            !self.tracks.is_empty() && !self.folder_input.trim().is_empty(),
                            egui::Button::new("Save M3U").small(),
                        )
                        .clicked()
                    {
                        let dest = PathBuf::from(self.folder_input.trim())
                            .join("shyntax_playlist.m3u8");
                        let paths: Vec<PathBuf> =
                            self.tracks.iter().map(|t| t.path.clone()).collect();
                        match playlist::save_m3u(&dest, &paths) {
                            Ok(()) => {
                                self.status = format!("Saved {} tracks to {}", paths.len(), dest.display());
                            }
                            Err(err) => self.status = err,
                        }
                    }
                    if ui
                        .add_enabled(
                            !self.folder_input.trim().is_empty(),
                            egui::Button::new("Load M3U").small(),
                        )
                        .clicked()
                    {
                        let src = PathBuf::from(self.folder_input.trim())
                            .join("shyntax_playlist.m3u8");
                        self.load_playlist_file(&src);
                    }
                });
                ui.add_space(6.0);

                let needle = self.search.to_lowercase();
                let mut clicked = None;
                let mut toggle_fav: Option<String> = None;
                ScrollArea::vertical().show(ui, |ui| {
                    for (i, track) in self.tracks.iter().enumerate() {
                        let path_key = track.path.to_string_lossy().into_owned();
                        let is_fav = self.favorites.iter().any(|f| f == &path_key);
                        if self.show_favorites_only && !is_fav {
                            continue;
                        }
                        if !needle.is_empty() && !track.title.to_lowercase().contains(&needle) {
                            continue;
                        }
                        let active = self.current_index == Some(i);
                        let label = format!("{}  [{}]", track.title, track.ext);
                        ui.horizontal(|ui| {
                            let star = if is_fav { "★" } else { "☆" };
                            let star_color = if is_fav { ICE_BLUE } else { MUTED };
                            if ui
                                .small_button(RichText::new(star).color(star_color))
                                .clicked()
                            {
                                toggle_fav = Some(path_key);
                            }
                            if ui
                                .selectable_label(
                                    active,
                                    RichText::new(label).color(if active {
                                        ICE_BLUE
                                    } else {
                                        Color32::WHITE
                                    }),
                                )
                                .clicked()
                            {
                                clicked = Some(i);
                            }
                        });
                    }
                });
                if let Some(fav_path) = toggle_fav {
                    if let Some(pos) = self.favorites.iter().position(|f| f == &fav_path) {
                        self.favorites.remove(pos);
                    } else {
                        self.favorites.push(fav_path);
                    }
                    self.persist_settings();
                }
                if let Some(i) = clicked {
                    self.play_index(i);
                }
            });

        // Center panel: Now Playing + EQ / DSP
        egui::CentralPanel::default()
            .frame(egui::Frame::new().fill(BG_DARK).inner_margin(14.0))
            .show(ctx, |ui| {
                ScrollArea::vertical().show(ui, |ui| {
                    // Now Playing Card
                    egui::Frame::new()
                        .fill(CARD_BG)
                        .corner_radius(CornerRadius::same(12))
                        .inner_margin(14.0)
                        .show(ui, |ui| {
                            let (title, ext) = self
                                .current_index
                                .and_then(|i| self.tracks.get(i))
                                .map(|t| (t.title.clone(), t.ext.clone()))
                                .unwrap_or_else(|| ("No track loaded".to_string(), "—".to_string()));
                            ui.horizontal(|ui| {
                                ui.vertical(|ui| {
                                    ui.label(
                                        RichText::new("NOW PLAYING")
                                            .color(ICE_BLUE)
                                            .strong()
                                            .size(10.0),
                                    );
                                    ui.label(
                                        RichText::new(&title)
                                            .color(Color32::WHITE)
                                            .strong()
                                            .size(20.0),
                                    );
                                    if self.current_index.is_some()
                                        && (!info.artist.is_empty() || !info.album.is_empty())
                                    {
                                        let meta_line = match (info.artist.is_empty(), info.album.is_empty()) {
                                            (false, false) => format!("{} • {}", info.artist, info.album),
                                            (false, true) => info.artist.clone(),
                                            _ => info.album.clone(),
                                        };
                                        ui.label(RichText::new(meta_line).color(ICE_BLUE).size(12.5));
                                    }
                                    let fmt_info = if self.current_index.is_some() {
                                        format!(
                                            "{ext} • {} Hz • {}-bit • {} ch",
                                            info.sample_rate, info.bit_depth, info.source_channels
                                        )
                                    } else {
                                        "Select a track from the library".to_string()
                                    };
                                    ui.label(RichText::new(fmt_info).color(MUTED).size(12.0));
                                });
                                ui.with_layout(Layout::right_to_left(Align::TOP), |ui| {
                                    ui.vertical(|ui| {
                                        let prev = self.bit_perfect;
                                        let bp_label =
                                            RichText::new("Bit-Perfect (WASAPI Exclusive)")
                                                .color(if prev { ICE_BLUE } else { MUTED })
                                                .strong();
                                        if ui.checkbox(&mut self.bit_perfect, bp_label).changed()
                                            && self.bit_perfect != prev
                                        {
                                            match self.player.set_bit_perfect(self.bit_perfect) {
                                                Ok(()) => {
                                                    self.status = if self.bit_perfect {
                                                        "Bit-Perfect enabled (bypasses volume, speed, pitch & DSP)".to_string()
                                                    } else {
                                                        "Switched to Shared mode (cpal + DSP)".to_string()
                                                    };
                                                }
                                                Err(err) => {
                                                    self.bit_perfect = false;
                                                    self.status = format!("Bit-Perfect failed: {err}");
                                                }
                                            }
                                            self.persist_settings();
                                        }
                                        let badge_color = if info.is_exclusive_active {
                                            ICE_BLUE
                                        } else {
                                            MUTED
                                        };
                                        ui.label(
                                            RichText::new(&info.output_mode)
                                                .color(badge_color)
                                                .size(11.0),
                                        );
                                        ui.horizontal(|ui| {
                                            let current_label = if self.output_device.is_empty() {
                                                "System default".to_string()
                                            } else {
                                                self.output_device.clone()
                                            };
                                            let mut next_dev: Option<String> = None;
                                            egui::ComboBox::from_id_salt("output_device_picker")
                                                .selected_text(current_label)
                                                .width(190.0)
                                                .show_ui(ui, |ui| {
                                                    if ui
                                                        .selectable_label(
                                                            self.output_device.is_empty(),
                                                            "System default",
                                                        )
                                                        .clicked()
                                                    {
                                                        next_dev = Some(String::new());
                                                    }
                                                    for name in &self.output_devices {
                                                        if ui
                                                            .selectable_label(
                                                                &self.output_device == name,
                                                                name,
                                                            )
                                                            .clicked()
                                                        {
                                                            next_dev = Some(name.clone());
                                                        }
                                                    }
                                                });
                                            if ui.small_button("↻").on_hover_text("Refresh output devices").clicked() {
                                                self.output_devices = audio::list_output_devices();
                                            }
                                            if let Some(chosen) = next_dev {
                                                self.output_device = chosen.clone();
                                                let arg = if chosen.is_empty() {
                                                    None
                                                } else {
                                                    Some(chosen.clone())
                                                };
                                                match self.player.set_output_device(arg) {
                                                    Ok(()) => {
                                                        self.status = if chosen.is_empty() {
                                                            "Output: System default".to_string()
                                                        } else {
                                                            format!("Output: {chosen}")
                                                        };
                                                    }
                                                    Err(err) => {
                                                        self.status = format!("Output switch failed: {err}");
                                                    }
                                                }
                                                self.persist_settings();
                                            }
                                        });
                                    });
                                });
                            });

                            ui.add_space(10.0);
                            let mut pos = info.position_secs;
                            let dur = info.duration_secs.max(0.001);
                            ui.horizontal(|ui| {
                                ui.label(
                                    RichText::new(fmt_time(pos)).color(MUTED).monospace(),
                                );
                                let seek = ui.add(
                                    Slider::new(&mut pos, 0.0..=dur).show_value(false),
                                );
                                if seek.changed() {
                                    self.player.seek_secs(pos);
                                }
                                ui.label(
                                    RichText::new(fmt_time(info.duration_secs))
                                        .color(MUTED)
                                        .monospace(),
                                );
                            });

                            ui.add_space(8.0);
                            ui.horizontal(|ui| {
                                if ui.button("⏮ Prev").clicked() {
                                    self.play_prev();
                                }
                                let playing = self.player.is_playing();
                                let play_label = if playing { "⏸ Pause" } else { "▶ Play" };
                                if ui
                                    .add(
                                        egui::Button::new(
                                            RichText::new(play_label).strong().color(BG_DARK),
                                        )
                                        .fill(ICE_BLUE),
                                    )
                                    .clicked()
                                {
                                    self.toggle_play();
                                }
                                if ui.button("Next ⏭").clicked() {
                                    self.play_next();
                                }
                                ui.separator();
                                let shuf_text = if self.shuffle {
                                    RichText::new("Shuffle ON").color(ICE_BLUE).strong()
                                } else {
                                    RichText::new("Shuffle").color(MUTED)
                                };
                                if ui.selectable_label(self.shuffle, shuf_text).clicked() {
                                    self.shuffle = !self.shuffle;
                                    self.persist_settings();
                                }
                                let rep_label = match self.repeat_mode {
                                    0 => "Repeat: Off",
                                    1 => "Repeat: All",
                                    _ => "Repeat: One",
                                };
                                if ui.button(rep_label).clicked() {
                                    self.repeat_mode = (self.repeat_mode + 1) % 3;
                                    self.persist_settings();
                                }
                                ui.separator();
                                ui.add_enabled_ui(!self.bit_perfect, |ui| {
                                    ui.label(RichText::new("Vol").color(MUTED));
                                    if ui
                                        .add(
                                            Slider::new(&mut self.volume, 0.0..=1.0)
                                                .fixed_decimals(2),
                                        )
                                        .changed()
                                    {
                                        self.player.set_volume(self.volume);
                                    }
                                });
                                if self.bit_perfect {
                                    ui.label(
                                        RichText::new("(HW vol / DAC)")
                                            .color(ICE_BLUE)
                                            .size(11.0),
                                    );
                                }
                            });

                            ui.add_space(8.0);
                            ui.add_enabled_ui(!self.bit_perfect, |ui| {
                                ui.horizontal(|ui| {
                                    ui.label(RichText::new("Speed").color(MUTED));
                                    if ui
                                        .add(
                                            Slider::new(&mut self.speed, 0.5..=2.0)
                                                .suffix("×")
                                                .fixed_decimals(2),
                                        )
                                        .changed()
                                    {
                                        self.player.set_speed(self.speed);
                                    }
                                    ui.separator();
                                    ui.label(RichText::new("Pitch").color(MUTED));
                                    if ui
                                        .add(
                                            Slider::new(&mut self.pitch_semitones, -12.0..=12.0)
                                                .suffix(" st")
                                                .step_by(1.0),
                                        )
                                        .changed()
                                    {
                                        self.player.set_pitch_semitones(self.pitch_semitones);
                                    }
                                    if ui.button("Reset").clicked() {
                                        self.speed = 1.0;
                                        self.pitch_semitones = 0.0;
                                        self.player.set_speed(1.0);
                                        self.player.set_pitch_semitones(0.0);
                                    }
                                });
                            });

                            ui.add_space(6.0);
                            ui.horizontal(|ui| {
                                ui.label(RichText::new("Loop").color(MUTED).size(11.0));
                                let a_label = match self.ab_a {
                                    Some(a) => format!("A: {}", fmt_time(a)),
                                    None => "Set A".to_string(),
                                };
                                if ui
                                    .add_enabled(
                                        self.current_index.is_some(),
                                        egui::Button::new(a_label).small(),
                                    )
                                    .clicked()
                                {
                                    self.ab_a = Some(info.position_secs);
                                    if let Some(b) = self.ab_b {
                                        if b <= info.position_secs + 0.1 {
                                            self.ab_b = None;
                                        }
                                    }
                                }
                                let b_label = match self.ab_b {
                                    Some(b) => format!("B: {}", fmt_time(b)),
                                    None => "Set B".to_string(),
                                };
                                if ui
                                    .add_enabled(
                                        self.current_index.is_some() && self.ab_a.is_some(),
                                        egui::Button::new(b_label).small(),
                                    )
                                    .clicked()
                                {
                                    if let Some(a) = self.ab_a {
                                        if info.position_secs > a + 0.1 {
                                            self.ab_b = Some(info.position_secs);
                                        }
                                    }
                                }
                                if (self.ab_a.is_some() || self.ab_b.is_some())
                                    && ui.small_button("Clear").clicked()
                                {
                                    self.ab_a = None;
                                    self.ab_b = None;
                                }
                                ui.separator();
                                let sleep_label = match self.sleep_deadline {
                                    Some(deadline) => {
                                        let rem = deadline
                                            .saturating_duration_since(std::time::Instant::now())
                                            .as_secs();
                                        format!("Sleep: {:02}:{:02}", rem / 60, rem % 60)
                                    }
                                    None => "Sleep: Off".to_string(),
                                };
                                let sleep_text = if self.sleep_deadline.is_some() {
                                    RichText::new(sleep_label).color(ICE_BLUE).size(11.0)
                                } else {
                                    RichText::new(sleep_label).color(MUTED).size(11.0)
                                };
                                if ui.small_button(sleep_text).clicked() {
                                    self.sleep_minutes = match self.sleep_minutes {
                                        0 => 15,
                                        15 => 30,
                                        30 => 60,
                                        _ => 0,
                                    };
                                    self.sleep_deadline = if self.sleep_minutes > 0 {
                                        Some(
                                            std::time::Instant::now()
                                                + Duration::from_secs(
                                                    u64::from(self.sleep_minutes) * 60,
                                                ),
                                        )
                                    } else {
                                        None
                                    };
                                }
                            });
                        });

                    ui.add_space(12.0);

                    // Visualizer Card
                    egui::Frame::new()
                        .fill(CARD_BG)
                        .corner_radius(CornerRadius::same(12))
                        .inner_margin(12.0)
                        .show(ui, |ui| {
                            ui.horizontal(|ui| {
                                ui.label(
                                    RichText::new("VISUALIZER")
                                        .color(ICE_BLUE)
                                        .strong()
                                        .size(12.0),
                                );
                                ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                                    for (mode, label) in [
                                        (VisualizerMode::Off, "Off"),
                                        (VisualizerMode::Waveform, "Waveform"),
                                        (VisualizerMode::Spectrum, "Spectrum"),
                                    ] {
                                        if ui.selectable_label(self.vis_mode == mode, label).clicked()
                                        {
                                            self.vis_mode = mode;
                                        }
                                    }
                                });
                            });
                            if self.vis_mode != VisualizerMode::Off {
                                ui.add_space(6.0);
                                let samples = self.player.visualizer_samples();
                                draw_visualizer(ui, self.vis_mode, &samples, &mut self.vis_bars);
                            }
                        });

                    ui.add_space(12.0);

                    // Lyrics Card
                    egui::Frame::new()
                        .fill(CARD_BG)
                        .corner_radius(CornerRadius::same(12))
                        .inner_margin(12.0)
                        .show(ui, |ui| {
                            ui.horizontal(|ui| {
                                ui.label(
                                    RichText::new("LYRICS")
                                        .color(ICE_BLUE)
                                        .strong()
                                        .size(12.0),
                                );
                                if let Some(src) = &self.lyrics_source {
                                    ui.label(RichText::new(src).color(MUTED).size(11.0));
                                }
                                ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                                    let label = if self.show_lyrics { "Hide" } else { "Show" };
                                    if ui.small_button(label).clicked() {
                                        self.show_lyrics = !self.show_lyrics;
                                    }
                                    let fetch_label = if self.lyrics_fetching {
                                        "Mencari…"
                                    } else {
                                        "Cari Online"
                                    };
                                    let can_fetch =
                                        self.current_index.is_some() && !self.lyrics_fetching;
                                    if ui
                                        .add_enabled(can_fetch, egui::Button::new(fetch_label).small())
                                        .clicked()
                                    {
                                        if let Some(idx) = self.current_index {
                                            if let Some(track) = self.tracks.get(idx).cloned() {
                                                let artist = info.artist.clone();
                                                let album = info.album.clone();
                                                let duration_secs = info.duration_secs;
                                                let (tx, rx) = std::sync::mpsc::channel();
                                                std::thread::spawn(move || {
                                                    let res = lyrics::fetch_online_and_save(
                                                        &track.path,
                                                        &track.title,
                                                        &artist,
                                                        &album,
                                                        duration_secs,
                                                    );
                                                    let _ = tx.send(res);
                                                });
                                                self.lyrics_rx = Some(rx);
                                                self.lyrics_fetching = true;
                                                self.show_lyrics = true;
                                                self.lyrics_status =
                                                    "Mencari lirik online…".to_string();
                                            }
                                        }
                                    }
                                });
                            });
                            if !self.lyrics_status.is_empty() {
                                ui.add_space(4.0);
                                ui.label(
                                    RichText::new(&self.lyrics_status).color(MUTED).size(11.0),
                                );
                            }
                            if self.show_lyrics {
                                ui.add_space(6.0);
                                if self.lyrics_lines.is_empty() {
                                    ui.label(
                                        RichText::new(
                                            "Place a matching .lrc or .txt file next to the song.",
                                        )
                                        .color(MUTED)
                                        .size(12.0),
                                    );
                                } else {
                                    let active = lyrics::active_line_index(
                                        &self.lyrics_lines,
                                        info.position_secs,
                                    );
                                    let should_scroll = active != self.last_active_lyric;
                                    self.last_active_lyric = active;
                                    let mut seek_to = None;
                                    ScrollArea::vertical()
                                        .id_salt("lyrics_scroll")
                                        .max_height(160.0)
                                        .show(ui, |ui| {
                                            for (i, line) in self.lyrics_lines.iter().enumerate() {
                                                let is_active = active == Some(i);
                                                let text = if line.text.is_empty() {
                                                    "♪"
                                                } else {
                                                    line.text.as_str()
                                                };
                                                let rich = if is_active {
                                                    RichText::new(text).color(ICE_BLUE).strong()
                                                } else {
                                                    RichText::new(text).color(MUTED)
                                                };
                                                if let Some(t) = line.time_secs {
                                                    let resp = ui.selectable_label(is_active, rich);
                                                    if is_active && should_scroll {
                                                        resp.scroll_to_me(Some(Align::Center));
                                                    }
                                                    if resp.clicked() {
                                                        seek_to = Some(t);
                                                    }
                                                } else {
                                                    ui.label(rich);
                                                }
                                            }
                                        });
                                    if let Some(t) = seek_to {
                                        self.player.seek_secs(t);
                                    }
                                }
                            }
                        });

                    ui.add_space(12.0);

                    // Equalizer & DSP Card
                    egui::Frame::new()
                        .fill(CARD_BG)
                        .corner_radius(CornerRadius::same(12))
                        .inner_margin(14.0)
                        .show(ui, |ui| {
                            let mut dsp_dirty = false;
                            ui.horizontal(|ui| {
                                ui.label(
                                    RichText::new("EQUALIZER & DSP")
                                        .color(ICE_BLUE)
                                        .strong()
                                        .size(12.0),
                                );
                                ui.separator();
                                dsp_dirty |= ui
                                    .checkbox(&mut self.dsp.eq_enabled, "EQ Active")
                                    .changed();
                                dsp_dirty |= ui
                                    .checkbox(&mut self.dsp.limiter_enabled, "Limiter (-1 dBFS)")
                                    .changed();
                                ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                                    if ui.selectable_label(self.band_view_31, "31-band").clicked() {
                                        self.band_view_31 = true;
                                    }
                                    if ui.selectable_label(!self.band_view_31, "10-band").clicked() {
                                        self.band_view_31 = false;
                                    }
                                });
                            });

                            ui.add_space(6.0);
                            draw_eq_curve(ui, &self.dsp.bands_db, self.band_view_31);

                            ui.add_space(8.0);
                            ui.horizontal(|ui| {
                                ui.label(RichText::new("Preamp").color(MUTED));
                                dsp_dirty |= ui
                                    .add(
                                        Slider::new(&mut self.dsp.preamp_db, -12.0..=12.0)
                                            .suffix(" dB")
                                            .fixed_decimals(1),
                                    )
                                    .changed();
                                ui.separator();
                                ui.label(RichText::new("Bass Boost").color(MUTED));
                                dsp_dirty |= ui
                                    .add(
                                        Slider::new(&mut self.dsp.bass_boost_pct, 0.0..=100.0)
                                            .suffix("%")
                                            .fixed_decimals(0),
                                    )
                                    .changed();
                            });

                            ui.add_space(4.0);
                            ui.horizontal_wrapped(|ui| {
                                ui.label(RichText::new("Treble").color(MUTED));
                                dsp_dirty |= ui
                                    .add(
                                        Slider::new(&mut self.dsp.treble_pct, 0.0..=100.0)
                                            .suffix("%")
                                            .fixed_decimals(0),
                                    )
                                    .changed();
                                ui.separator();
                                ui.label(RichText::new("Width").color(MUTED));
                                dsp_dirty |= ui
                                    .add(
                                        Slider::new(&mut self.dsp.stereo_width_pct, 0.0..=200.0)
                                            .suffix("%")
                                            .fixed_decimals(0),
                                    )
                                    .changed();
                                ui.separator();
                                ui.label(RichText::new("Loudness").color(MUTED));
                                dsp_dirty |= ui
                                    .add(
                                        Slider::new(&mut self.dsp.loudness_pct, 0.0..=100.0)
                                            .suffix("%")
                                            .fixed_decimals(0),
                                    )
                                    .changed();
                            });

                            ui.add_space(6.0);
                            let mut save_now = false;
                            ui.horizontal_wrapped(|ui| {
                                ui.label(RichText::new("Presets:").color(MUTED));
                                for (name, curve) in PRESETS {
                                    let sel = self.selected_preset == *name;
                                    if ui.selectable_label(sel, *name).clicked() {
                                        self.dsp.bands_db = expand_10_to_31(curve);
                                        self.selected_preset = (*name).to_string();
                                        dsp_dirty = true;
                                        save_now = true;
                                    }
                                }
                                let mut apply_custom = None;
                                for (i, (name, _)) in self.custom_presets.iter().enumerate() {
                                    let sel = self.selected_preset == *name;
                                    if ui.selectable_label(sel, RichText::new(name).color(ICE_BLUE)).clicked() {
                                        apply_custom = Some(i);
                                    }
                                }
                                if let Some(i) = apply_custom {
                                    let (name, bands) = self.custom_presets[i].clone();
                                    self.dsp.bands_db = bands;
                                    self.selected_preset = name;
                                    dsp_dirty = true;
                                    save_now = true;
                                }
                                if let Some(del_idx) = self
                                    .custom_presets
                                    .iter()
                                    .position(|(n, _)| n == &self.selected_preset)
                                {
                                    if ui.small_button("× Hapus").clicked() {
                                        let removed = self.custom_presets.remove(del_idx).0;
                                        self.selected_preset = "Custom".to_string();
                                        self.status = format!("Deleted preset '{removed}'");
                                        save_now = true;
                                    }
                                }
                            });

                            ui.add_space(8.0);
                            ScrollArea::horizontal().show(ui, |ui| {
                                ui.horizontal(|ui| {
                                    if self.band_view_31 {
                                        for i in 0..BAND_COUNT {
                                            ui.vertical(|ui| {
                                                let changed = ui
                                                    .add(
                                                        Slider::new(
                                                            &mut self.dsp.bands_db[i],
                                                            -12.0..=12.0,
                                                        )
                                                        .vertical()
                                                        .show_value(false),
                                                    )
                                                    .changed();
                                                if changed {
                                                    self.selected_preset = "Custom".to_string();
                                                    dsp_dirty = true;
                                                }
                                                ui.label(
                                                    RichText::new(EQ_LABELS[i])
                                                        .color(MUTED)
                                                        .size(9.5),
                                                );
                                            });
                                        }
                                    } else {
                                        for (pos, &idx) in TEN_BAND_INDICES.iter().enumerate() {
                                            ui.vertical(|ui| {
                                                let changed = ui
                                                    .add(
                                                        Slider::new(
                                                            &mut self.dsp.bands_db[idx],
                                                            -12.0..=12.0,
                                                        )
                                                        .vertical()
                                                        .show_value(false),
                                                    )
                                                    .changed();
                                                if changed {
                                                    self.selected_preset = "Custom".to_string();
                                                    dsp_dirty = true;
                                                }
                                                ui.label(
                                                    RichText::new(TEN_BAND_LABELS[pos])
                                                        .color(MUTED)
                                                        .size(10.5),
                                                );
                                            });
                                        }
                                    }
                                });
                            });

                            ui.add_space(8.0);
                            ui.horizontal(|ui| {
                                ui.add(
                                    egui::TextEdit::singleline(&mut self.custom_preset_name)
                                        .desired_width(180.0)
                                        .hint_text("Nama preset"),
                                );
                                let clean = sanitize_preset_name(&self.custom_preset_name);
                                if ui
                                    .add_enabled(!clean.is_empty(), egui::Button::new("Simpan"))
                                    .clicked()
                                {
                                    let bands = self.dsp.bands_db;
                                    if let Some(existing) =
                                        self.custom_presets.iter_mut().find(|(n, _)| n == &clean)
                                    {
                                        existing.1 = bands;
                                    } else {
                                        self.custom_presets.push((clean.clone(), bands));
                                        self.custom_presets.sort_by(|a, b| {
                                            a.0.to_lowercase().cmp(&b.0.to_lowercase())
                                        });
                                    }
                                    self.selected_preset = clean.clone();
                                    self.custom_preset_name.clear();
                                    self.status = format!("Saved preset '{clean}'");
                                    save_now = true;
                                }
                            });

                            if dsp_dirty {
                                self.sync_dsp();
                            }
                            if save_now {
                                self.persist_settings();
                            }
                        });
                });
            });
    }

    fn on_exit(&mut self, _gl: Option<&eframe::glow::Context>) {
        self.persist_settings();
    }
}

fn draw_eq_curve(ui: &mut egui::Ui, bands: &[f32; BAND_COUNT], view_31: bool) {
    let desired = Vec2::new(ui.available_width().max(200.0), 68.0);
    let (rect, _) = ui.allocate_exact_size(desired, Sense::hover());
    let painter = ui.painter_at(rect);
    painter.rect_filled(rect, CornerRadius::same(8), PANEL_BG);

    for i in 0..=4 {
        let y = rect.top() + rect.height() * (i as f32 / 4.0);
        painter.line_segment(
            [Pos2::new(rect.left(), y), Pos2::new(rect.right(), y)],
            Stroke::new(1.0_f32, Color32::from_white_alpha(20)),
        );
    }

    let values: Vec<f32> = if view_31 {
        bands.to_vec()
    } else {
        TEN_BAND_INDICES.iter().map(|&i| bands[i]).collect()
    };
    if values.len() < 2 {
        return;
    }

    let pad = 8.0;
    let inner = Rect::from_min_max(
        Pos2::new(rect.left() + pad, rect.top() + pad),
        Pos2::new(rect.right() - pad, rect.bottom() - pad),
    );
    let pts: Vec<Pos2> = values
        .iter()
        .enumerate()
        .map(|(i, &db)| {
            let x = inner.left() + inner.width() * (i as f32 / (values.len() - 1) as f32);
            let norm = db.clamp(-12.0, 12.0) / 12.0;
            let y = inner.center().y - norm * (inner.height() * 0.5);
            Pos2::new(x, y)
        })
        .collect();
    painter.add(egui::Shape::line(pts, Stroke::new(2.2_f32, ICE_BLUE)));
}

fn draw_visualizer(
    ui: &mut egui::Ui,
    mode: VisualizerMode,
    samples: &[f32; VIS_SAMPLES],
    smoothed_bars: &mut [f32; VIS_BARS],
) {
    let desired = Vec2::new(ui.available_width().max(200.0), 82.0);
    let (rect, _) = ui.allocate_exact_size(desired, Sense::hover());
    let painter = ui.painter_at(rect);
    painter.rect_filled(rect, CornerRadius::same(8), PANEL_BG);

    let pad = 6.0;
    let inner = Rect::from_min_max(
        Pos2::new(rect.left() + pad, rect.top() + pad),
        Pos2::new(rect.right() - pad, rect.bottom() - pad),
    );

    match mode {
        VisualizerMode::Off => {}
        VisualizerMode::Waveform => {
            painter.line_segment(
                [
                    Pos2::new(inner.left(), inner.center().y),
                    Pos2::new(inner.right(), inner.center().y),
                ],
                Stroke::new(1.0_f32, Color32::from_white_alpha(20)),
            );
            let pts: Vec<Pos2> = samples
                .iter()
                .enumerate()
                .map(|(i, &s)| {
                    let x = inner.left() + inner.width() * (i as f32 / (VIS_SAMPLES - 1) as f32);
                    let y = inner.center().y - s.clamp(-1.0, 1.0) * (inner.height() * 0.48);
                    Pos2::new(x, y)
                })
                .collect();
            painter.add(egui::Shape::line(pts, Stroke::new(1.8_f32, ICE_BLUE)));
        }
        VisualizerMode::Spectrum => {
            let mut target = [0.0_f32; VIS_BARS];
            compute_spectrum_bars(samples, &mut target);
            let gap = 3.0;
            let bar_w = ((inner.width() - gap * (VIS_BARS - 1) as f32) / VIS_BARS as f32).max(2.0);
            for i in 0..VIS_BARS {
                // Fast attack, smooth decay for readable bar movement.
                let v = if target[i] > smoothed_bars[i] {
                    target[i]
                } else {
                    smoothed_bars[i] * 0.82 + target[i] * 0.18
                };
                smoothed_bars[i] = v;
                let h = (v * inner.height()).max(2.0);
                let x = inner.left() + i as f32 * (bar_w + gap);
                let bar = Rect::from_min_max(
                    Pos2::new(x, inner.bottom() - h),
                    Pos2::new(x + bar_w, inner.bottom()),
                );
                let alpha = (110.0 + v * 145.0).clamp(0.0, 255.0) as u8;
                painter.rect_filled(
                    bar,
                    CornerRadius::same(2),
                    Color32::from_rgba_unmultiplied(0x62, 0xD9, 0xFF, alpha),
                );
            }
        }
    }
}

fn fmt_time(secs: f64) -> String {
    let s = secs.max(0.0).floor() as u64;
    format!("{:02}:{:02}", s / 60, s % 60)
}
