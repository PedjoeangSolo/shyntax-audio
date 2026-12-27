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
    expand_10_to_31, parse_db_input, recommended_auto_preamp_db, DspParams, BAND_COUNT, EQ_LABELS,
    PRESETS, TEN_BAND_INDICES, TEN_BAND_LABELS,
};
use eframe::egui::{
    self, Align, Color32, CornerRadius, Layout, Pos2, Rect, RichText, ScrollArea, Sense, Slider,
    Stroke, StrokeKind, Vec2,
};
use lyrics::LyricLine;
use settings::{sanitize_preset_name, AppSettings};
use std::path::PathBuf;
use std::time::Duration;

const VIS_BARS: usize = 36;

#[derive(Clone, Copy, PartialEq, Eq)]
enum VisualizerMode {
    Off,
    Waveform,
    Spectrum,
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum DesktopTab {
    Player,
    Equalizer,
    Settings,
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum NumericEditTarget {
    Band(usize),
    Preamp,
}

// Black Ice Blue desktop palette matching the Shyntax Audio design language
const BG_DARK: Color32 = Color32::from_rgb(0x04, 0x0A, 0x14);
const PANEL_BG: Color32 = Color32::from_rgb(0x07, 0x11, 0x1F);
const CARD_BG: Color32 = Color32::from_rgb(0x0C, 0x1A, 0x2C);
const CARD_RAISED: Color32 = Color32::from_rgb(0x11, 0x24, 0x3B);
const CARD_HI: Color32 = Color32::from_rgb(0x14, 0x35, 0x56);
const DOCK_BG: Color32 = Color32::from_rgb(0x06, 0x0F, 0x1D);
const ICE_BLUE: Color32 = Color32::from_rgb(0x62, 0xD9, 0xFF);
const ICE_GLOW: Color32 = Color32::from_rgb(0xB8, 0xF2, 0xFF);
const ON_ICE: Color32 = Color32::from_rgb(0x03, 0x10, 0x1C);
const MUTED: Color32 = Color32::from_rgb(0x8E, 0xA8, 0xC2);
const WARNING: Color32 = Color32::from_rgb(0xFF, 0xBD, 0x59);
const DANGER: Color32 = Color32::from_rgb(0xFF, 0x6B, 0x7A);
const TRACK_INACTIVE: Color32 = Color32::from_rgb(0x1B, 0x2D, 0x42);

fn border_glass() -> Stroke {
    Stroke::new(1.0_f32, Color32::from_rgba_unmultiplied(0x62, 0xD9, 0xFF, 48))
}

fn border_highlight() -> Stroke {
    Stroke::new(1.2_f32, Color32::from_rgba_unmultiplied(0x62, 0xD9, 0xFF, 165))
}

fn glass_card_frame(highlighted: bool, margin: f32) -> egui::Frame {
    egui::Frame::new()
        .fill(if highlighted { CARD_HI } else { CARD_BG })
        .stroke(if highlighted {
            border_highlight()
        } else {
            border_glass()
        })
        .corner_radius(CornerRadius::same(14))
        .inner_margin(margin)
}

fn main() -> eframe::Result<()> {
    let options = eframe::NativeOptions {
        viewport: egui::ViewportBuilder::default()
            .with_inner_size([1160.0, 740.0])
            .with_min_inner_size([840.0, 560.0])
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
    visuals.widgets.noninteractive.bg_fill = CARD_BG;
    visuals.widgets.noninteractive.bg_stroke = border_glass();
    visuals.widgets.inactive.bg_fill = CARD_RAISED;
    visuals.widgets.inactive.bg_stroke = border_glass();
    visuals.widgets.inactive.corner_radius = CornerRadius::same(10);
    visuals.widgets.hovered.bg_fill = Color32::from_rgb(0x18, 0x33, 0x50);
    visuals.widgets.hovered.bg_stroke = Stroke::new(1.0_f32, ICE_BLUE);
    visuals.widgets.hovered.corner_radius = CornerRadius::same(10);
    visuals.widgets.active.bg_fill = ICE_BLUE;
    visuals.widgets.active.fg_stroke = Stroke::new(1.5_f32, ON_ICE);
    visuals.widgets.active.corner_radius = CornerRadius::same(10);
    visuals.selection.bg_fill = Color32::from_rgb(0x16, 0x45, 0x69);
    visuals.selection.stroke = Stroke::new(1.0_f32, ICE_BLUE);
    ctx.set_visuals(visuals);
}

struct ShyntaxApp {
    player: Player,
    active_tab: DesktopTab,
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
    // Per-bar numeric keyboard typing state for Equalizer
    numeric_edit_target: Option<NumericEditTarget>,
    numeric_edit_buffer: String,
    numeric_edit_just_opened: bool,
    focused_eq_band: usize,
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
            (None, None) if !tracks.is_empty() => format!("{} lagu siap diputar", tracks.len()),
            (None, None) => "Pilih folder musik lalu klik Pindai".to_string(),
        };

        let pre_mute_volume = loaded.volume.max(0.5);
        Self {
            player,
            active_tab: DesktopTab::Player,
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
            show_lyrics: true,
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
            numeric_edit_target: None,
            numeric_edit_buffer: String::new(),
            numeric_edit_just_opened: false,
            focused_eq_band: 0,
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
            self.status = format!("Folder tidak ditemukan: {}", path.display());
            return;
        }
        self.tracks = scan_folder(&path);
        self.current_index = None;
        self.status = format!("Ditemukan {} lagu audio", self.tracks.len());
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
                    loaded_tracks.push(Track {
                        path: p,
                        title,
                        ext,
                    });
                }
                if loaded_tracks.is_empty() {
                    self.status = format!("Playlist kosong: {}", path.display());
                    return;
                }
                let count = loaded_tracks.len();
                self.tracks = loaded_tracks;
                self.current_index = None;
                self.ab_a = None;
                self.ab_b = None;
                self.status = format!("Memuat {count} lagu dari playlist");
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
                self.status = format!("Memutar {}", track.title);
            }
            Err(err) => {
                self.status = format!("Gagal memutar {}: {err}", track.title);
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
            Some(_) if self.repeat_mode == 1 => Some(0),
            None => Some(0),
            Some(_) => None,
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

    fn begin_numeric_edit(&mut self, target: NumericEditTarget) {
        let current = match target {
            NumericEditTarget::Band(idx) => {
                self.focused_eq_band = idx;
                self.dsp.bands_db[idx]
            }
            NumericEditTarget::Preamp => self.dsp.preamp_db,
        };
        self.numeric_edit_target = Some(target);
        self.numeric_edit_buffer = format!("{:.1}", current);
        self.numeric_edit_just_opened = true;
    }

    fn commit_numeric_edit(&mut self) -> bool {
        let Some(target) = self.numeric_edit_target else {
            return false;
        };
        let mut changed = false;
        if let Some(val) = parse_db_input(&self.numeric_edit_buffer) {
            match target {
                NumericEditTarget::Band(idx) => {
                    self.dsp.bands_db[idx] = val;
                    self.selected_preset = "Custom".to_string();
                    changed = true;
                }
                NumericEditTarget::Preamp => {
                    self.dsp.preamp_db = val;
                    changed = true;
                }
            }
        }
        self.numeric_edit_target = None;
        self.numeric_edit_just_opened = false;
        changed
    }

    fn advance_numeric_band_edit(&mut self, backwards: bool) -> bool {
        let cur_target = self.numeric_edit_target;
        let changed = self.commit_numeric_edit();
        if let Some(NumericEditTarget::Band(cur_idx)) = cur_target {
            let active_indices: Vec<usize> = if self.band_view_31 {
                (0..BAND_COUNT).collect()
            } else {
                TEN_BAND_INDICES.to_vec()
            };
            if let Some(pos) = active_indices.iter().position(|&idx| idx == cur_idx) {
                let next_pos = if backwards {
                    if pos == 0 {
                        active_indices.len() - 1
                    } else {
                        pos - 1
                    }
                } else {
                    (pos + 1) % active_indices.len()
                };
                self.begin_numeric_edit(NumericEditTarget::Band(active_indices[next_pos]));
            }
        }
        changed
    }

    fn handle_shortcuts(&mut self, ctx: &egui::Context, pos_secs: f64, dur_secs: f64) {
        if ctx.wants_keyboard_input() {
            return;
        }
        let (space, left, right, up, down, next, prev, mute, k1, k2, k3) = ctx.input(|i| {
            (
                i.key_pressed(egui::Key::Space),
                i.key_pressed(egui::Key::ArrowLeft),
                i.key_pressed(egui::Key::ArrowRight),
                i.key_pressed(egui::Key::ArrowUp),
                i.key_pressed(egui::Key::ArrowDown),
                i.key_pressed(egui::Key::N),
                i.key_pressed(egui::Key::P),
                i.key_pressed(egui::Key::M),
                i.key_pressed(egui::Key::Num1),
                i.key_pressed(egui::Key::Num2),
                i.key_pressed(egui::Key::Num3),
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
        if k1 {
            self.active_tab = DesktopTab::Player;
        }
        if k2 {
            self.active_tab = DesktopTab::Equalizer;
        }
        if k3 {
            self.active_tab = DesktopTab::Settings;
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
                self.status = format!("Menambahkan {added} lagu dari drag & drop");
            }
        }
    }

    fn render_top_bar(&mut self, ctx: &egui::Context, info: &audio::PlaybackInfo) {
        egui::TopBottomPanel::top("top_bar")
            .frame(
                egui::Frame::new()
                    .fill(PANEL_BG)
                    .stroke(Stroke::new(
                        1.0_f32,
                        Color32::from_rgba_unmultiplied(0x62, 0xD9, 0xFF, 36),
                    ))
                    .inner_margin(egui::Margin::symmetric(14, 10)),
            )
            .show(ctx, |ui| {
                ui.horizontal(|ui| {
                    draw_brand_mark(ui, 30.0);
                    ui.add_space(4.0);
                    ui.vertical(|ui| {
                        ui.spacing_mut().item_spacing.y = 0.0;
                        ui.horizontal(|ui| {
                            ui.spacing_mut().item_spacing.x = 4.0;
                            ui.label(
                                RichText::new("SHYNTAX")
                                    .color(Color32::WHITE)
                                    .strong()
                                    .size(15.5),
                            );
                            ui.label(
                                RichText::new("AUDIO")
                                    .color(ICE_BLUE)
                                    .strong()
                                    .size(15.5),
                            );
                        });
                        ui.label(
                            RichText::new("WINDOWS DESKTOP • BLACK ICE BLUE")
                                .color(MUTED)
                                .size(9.0),
                        );
                    });

                    ui.add_space(16.0);

                    // Segmented navigation tabs
                    egui::Frame::new()
                        .fill(CARD_BG)
                        .stroke(border_glass())
                        .corner_radius(CornerRadius::same(12))
                        .inner_margin(3.0)
                        .show(ui, |ui| {
                            ui.horizontal(|ui| {
                                ui.spacing_mut().item_spacing.x = 4.0;
                                for (tab, label) in [
                                    (DesktopTab::Player, "Pemutar"),
                                    (DesktopTab::Equalizer, "Equalizer"),
                                    (DesktopTab::Settings, "Pengaturan"),
                                ] {
                                    let active = self.active_tab == tab;
                                    let btn = egui::Button::new(
                                        RichText::new(label)
                                            .size(12.5)
                                            .strong()
                                            .color(if active { ON_ICE } else { Color32::WHITE }),
                                    )
                                    .fill(if active { ICE_BLUE } else { Color32::TRANSPARENT })
                                    .stroke(if active {
                                        Stroke::NONE
                                    } else {
                                        Stroke::NONE
                                    })
                                    .corner_radius(CornerRadius::same(9))
                                    .min_size(Vec2::new(88.0, 28.0));
                                    if ui.add(btn).clicked() {
                                        self.active_tab = tab;
                                    }
                                }
                            });
                        });

                    ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                        // Output mode pill
                        let mode_color = if info.is_exclusive_active {
                            ICE_BLUE
                        } else {
                            MUTED
                        };
                        egui::Frame::new()
                            .fill(CARD_BG)
                            .stroke(if info.is_exclusive_active {
                                border_highlight()
                            } else {
                                border_glass()
                            })
                            .corner_radius(CornerRadius::same(99))
                            .inner_margin(egui::Margin::symmetric(10, 4))
                            .show(ui, |ui| {
                                let label = if info.is_exclusive_active {
                                    "BIT-PERFECT"
                                } else if self.dsp.eq_enabled {
                                    "RUST DSP AKTIF"
                                } else {
                                    "SHARED MODE"
                                };
                                ui.label(RichText::new(label).color(mode_color).strong().size(10.0));
                            });
                        ui.add_space(6.0);
                        ui.label(
                            RichText::new(&self.status)
                                .color(MUTED)
                                .size(11.5),
                        );
                    });
                });
            });
    }

    fn render_library_sidebar(&mut self, ctx: &egui::Context) {
        egui::SidePanel::left("library")
            .default_width(305.0)
            .min_width(250.0)
            .resizable(true)
            .frame(
                egui::Frame::new()
                    .fill(PANEL_BG)
                    .stroke(Stroke::new(
                        1.0_f32,
                        Color32::from_rgba_unmultiplied(0x62, 0xD9, 0xFF, 28),
                    ))
                    .inner_margin(12.0),
            )
            .show(ctx, |ui| {
                // Header
                ui.horizontal(|ui| {
                    ui.vertical(|ui| {
                        ui.spacing_mut().item_spacing.y = 1.0;
                        ui.label(
                            RichText::new("Pustaka Musik")
                                .color(Color32::WHITE)
                                .strong()
                                .size(17.0),
                        );
                        ui.label(
                            RichText::new(format!(
                                "{} lagu • {} favorit",
                                self.tracks.len(),
                                self.favorites.len()
                            ))
                            .color(MUTED)
                            .size(11.0),
                        );
                    });
                    ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                        if ui
                            .add(
                                egui::Button::new(
                                    RichText::new("↻ Pindai").size(11.0).color(ICE_BLUE).strong(),
                                )
                                .fill(CARD_BG)
                                .stroke(border_glass())
                                .corner_radius(CornerRadius::same(99)),
                            )
                            .clicked()
                        {
                            self.scan();
                        }
                    });
                });

                ui.add_space(8.0);

                // Frosted Search Box
                ui.add(
                    egui::TextEdit::singleline(&mut self.search)
                        .hint_text("🔍  Cari lagu, format...")
                        .desired_width(f32::INFINITY)
                        .margin(egui::Margin::symmetric(10, 7)),
                );

                ui.add_space(8.0);

                // Glowing Filter Pills (Semua / Favorit) + M3U quick actions
                ui.horizontal(|ui| {
                    for (fav_only, label) in [(false, "Semua"), (true, "★ Favorit")] {
                        let sel = self.show_favorites_only == fav_only;
                        let btn = egui::Button::new(
                            RichText::new(label)
                                .size(11.5)
                                .strong()
                                .color(if sel { ON_ICE } else { Color32::WHITE }),
                        )
                        .fill(if sel { ICE_BLUE } else { CARD_BG })
                        .stroke(if sel { Stroke::NONE } else { border_glass() })
                        .corner_radius(CornerRadius::same(10));
                        if ui.add(btn).clicked() {
                            self.show_favorites_only = fav_only;
                        }
                    }

                    ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                        if ui
                            .add_enabled(
                                !self.folder_input.trim().is_empty(),
                                egui::Button::new(RichText::new("Muat M3U").size(10.5))
                                    .fill(CARD_BG)
                                    .stroke(border_glass()),
                            )
                            .clicked()
                        {
                            let src = PathBuf::from(self.folder_input.trim())
                                .join("shyntax_playlist.m3u8");
                            self.load_playlist_file(&src);
                        }
                        if ui
                            .add_enabled(
                                !self.tracks.is_empty() && !self.folder_input.trim().is_empty(),
                                egui::Button::new(RichText::new("Simpan M3U").size(10.5))
                                    .fill(CARD_BG)
                                    .stroke(border_glass()),
                            )
                            .clicked()
                        {
                            let dest = PathBuf::from(self.folder_input.trim())
                                .join("shyntax_playlist.m3u8");
                            let paths: Vec<PathBuf> =
                                self.tracks.iter().map(|t| t.path.clone()).collect();
                            match playlist::save_m3u(&dest, &paths) {
                                Ok(()) => {
                                    self.status = format!(
                                        "Menyimpan {} lagu ke {}",
                                        paths.len(),
                                        dest.display()
                                    );
                                }
                                Err(err) => self.status = err,
                            }
                        }
                    });
                });

                ui.add_space(8.0);

                // Track list with luminous active track card
                let needle = self.search.to_lowercase();
                let mut clicked = None;
                let mut toggle_fav: Option<String> = None;

                ScrollArea::vertical()
                    .id_salt("library_tracks_scroll")
                    .auto_shrink([false, false])
                    .show(ui, |ui| {
                        if self.tracks.is_empty() {
                            glass_card_frame(false, 14.0).show(ui, |ui| {
                                ui.label(
                                    RichText::new("Pustaka masih kosong")
                                        .color(Color32::WHITE)
                                        .strong()
                                        .size(13.0),
                                );
                                ui.add_space(4.0);
                                ui.label(
                                    RichText::new(
                                        "Seret folder/file audio ke jendela ini, atau atur folder musik di tab Pengaturan.",
                                    )
                                    .color(MUTED)
                                    .size(11.5),
                                );
                            });
                            return;
                        }

                        for (i, track) in self.tracks.iter().enumerate() {
                            let path_key = track.path.to_string_lossy().into_owned();
                            let is_fav = self.favorites.iter().any(|f| f == &path_key);
                            if self.show_favorites_only && !is_fav {
                                continue;
                            }
                            if !needle.is_empty()
                                && !track.title.to_lowercase().contains(&needle)
                                && !track.ext.to_lowercase().contains(&needle)
                            {
                                continue;
                            }
                            let active = self.current_index == Some(i);
                            let card_resp = glass_card_frame(active, 9.0)
                                .show(ui, |ui| {
                                    ui.horizontal(|ui| {
                                        let star = if is_fav { "★" } else { "☆" };
                                        let star_color = if is_fav { ICE_BLUE } else { MUTED };
                                        if ui
                                            .add(
                                                egui::Button::new(
                                                    RichText::new(star).color(star_color).size(13.0),
                                                )
                                                .frame(false),
                                            )
                                            .clicked()
                                        {
                                            toggle_fav = Some(path_key);
                                        }

                                        ui.vertical(|ui| {
                                            ui.spacing_mut().item_spacing.y = 2.0;
                                            let title_resp = ui.add(
                                                egui::Label::new(
                                                    RichText::new(&track.title)
                                                        .color(if active {
                                                            ICE_BLUE
                                                        } else {
                                                            Color32::WHITE
                                                        })
                                                        .strong()
                                                        .size(13.0),
                                                )
                                                .truncate()
                                                .sense(Sense::click()),
                                            );
                                            if title_resp.clicked() {
                                                clicked = Some(i);
                                            }
                                            ui.horizontal(|ui| {
                                                ui.label(
                                                    RichText::new(&track.ext)
                                                        .color(if active {
                                                            ICE_GLOW
                                                        } else {
                                                            MUTED
                                                        })
                                                        .size(10.0)
                                                        .strong(),
                                                );
                                                if active {
                                                    ui.add_space(4.0);
                                                    draw_mini_eq_bars(ui);
                                                }
                                            });
                                        });
                                    });
                                })
                                .response;
                            if card_resp.interact(Sense::click()).clicked() {
                                clicked = Some(i);
                            }
                            ui.add_space(5.0);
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
    }

    fn render_bottom_dock(&mut self, ctx: &egui::Context, info: &audio::PlaybackInfo) {
        egui::TopBottomPanel::bottom("bottom_dock")
            .frame(
                egui::Frame::new()
                    .fill(DOCK_BG)
                    .stroke(Stroke::new(
                        1.0_f32,
                        Color32::from_rgba_unmultiplied(0x62, 0xD9, 0xFF, 60),
                    ))
                    .inner_margin(egui::Margin::symmetric(16, 10)),
            )
            .show(ctx, |ui| {
                // Full-width luminous top seek bar
                let mut pos = info.position_secs;
                let dur = info.duration_secs.max(0.001);
                if draw_glow_seekbar(ui, &mut pos, dur) && self.current_index.is_some() {
                    self.player.seek_secs(pos);
                }

                ui.add_space(6.0);

                ui.horizontal(|ui| {
                    // Left: Current track badge & timestamps
                    let (title, ext) = self
                        .current_index
                        .and_then(|i| self.tracks.get(i))
                        .map(|t| (t.title.clone(), t.ext.clone()))
                        .unwrap_or_else(|| ("Belum ada lagu".to_string(), "—".to_string()));
                    draw_brand_mark(ui, 38.0);
                    ui.add_space(6.0);
                    ui.vertical(|ui| {
                        ui.set_max_width(240.0);
                        ui.spacing_mut().item_spacing.y = 1.0;
                        ui.add(
                            egui::Label::new(
                                RichText::new(&title)
                                    .color(Color32::WHITE)
                                    .strong()
                                    .size(13.5),
                            )
                            .truncate(),
                        );
                        let sub = if self.current_index.is_some() {
                            let artist = if info.artist.is_empty() {
                                ext
                            } else {
                                info.artist.clone()
                            };
                            format!(
                                "{artist}  •  {} / {}",
                                fmt_time(info.position_secs),
                                fmt_time(info.duration_secs)
                            )
                        } else {
                            "Pilih lagu dari pustaka".to_string()
                        };
                        ui.add(egui::Label::new(RichText::new(sub).color(MUTED).size(11.0)).truncate());
                    });

                    ui.add_space(16.0);

                    // Center: Iconic Transport Controls with glowing Play/Pause orb
                    let shuf_color = if self.shuffle { ICE_BLUE } else { MUTED };
                    if ui
                        .add(
                            egui::Button::new(RichText::new("🔀").color(shuf_color).size(14.0))
                                .fill(if self.shuffle {
                                    CARD_HI
                                } else {
                                    Color32::TRANSPARENT
                                })
                                .corner_radius(CornerRadius::same(99)),
                        )
                        .on_hover_text("Acak (Shuffle)")
                        .clicked()
                    {
                        self.shuffle = !self.shuffle;
                        self.persist_settings();
                    }
                    if ui
                        .add(
                            egui::Button::new(RichText::new("⏮").color(Color32::WHITE).size(16.0))
                                .fill(CARD_BG)
                                .stroke(border_glass())
                                .corner_radius(CornerRadius::same(99))
                                .min_size(Vec2::splat(34.0)),
                        )
                        .on_hover_text("Sebelumnya (P)")
                        .clicked()
                    {
                        self.play_prev();
                    }

                    let playing = self.player.is_playing();
                    if draw_play_orb(ui, playing, 44.0).clicked() {
                        self.toggle_play();
                    }

                    if ui
                        .add(
                            egui::Button::new(RichText::new("⏭").color(Color32::WHITE).size(16.0))
                                .fill(CARD_BG)
                                .stroke(border_glass())
                                .corner_radius(CornerRadius::same(99))
                                .min_size(Vec2::splat(34.0)),
                        )
                        .on_hover_text("Berikutnya (N)")
                        .clicked()
                    {
                        self.play_next();
                    }

                    let (rep_icon, rep_tip) = match self.repeat_mode {
                        1 => ("🔁", "Ulang Semua"),
                        2 => ("🔂", "Ulang Satu Lagu"),
                        _ => ("🔁", "Ulang Nonaktif"),
                    };
                    let rep_active = self.repeat_mode != 0;
                    if ui
                        .add(
                            egui::Button::new(
                                RichText::new(rep_icon)
                                    .color(if rep_active { ICE_BLUE } else { MUTED })
                                    .size(14.0),
                            )
                            .fill(if rep_active {
                                CARD_HI
                            } else {
                                Color32::TRANSPARENT
                            })
                            .corner_radius(CornerRadius::same(99)),
                        )
                        .on_hover_text(rep_tip)
                        .clicked()
                    {
                        self.repeat_mode = (self.repeat_mode + 1) % 3;
                        self.persist_settings();
                    }

                    // Right: Volume & quick tab shortcut
                    ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                        let eq_active = self.active_tab == DesktopTab::Equalizer;
                        if ui
                            .add(
                                egui::Button::new(
                                    RichText::new("EQ")
                                        .size(11.5)
                                        .strong()
                                        .color(if eq_active { ON_ICE } else { ICE_BLUE }),
                                )
                                .fill(if eq_active { ICE_BLUE } else { CARD_BG })
                                .stroke(border_glass())
                                .corner_radius(CornerRadius::same(9)),
                            )
                            .on_hover_text("Buka Equalizer (Tombol 2)")
                            .clicked()
                        {
                            self.active_tab = if eq_active {
                                DesktopTab::Player
                            } else {
                                DesktopTab::Equalizer
                            };
                        }
                        ui.add_space(6.0);
                        ui.add_enabled_ui(!self.bit_perfect, |ui| {
                            let vol_resp = ui.add(
                                Slider::new(&mut self.volume, 0.0..=1.0)
                                    .show_value(false)
                                    .trailing_fill(true),
                            );
                            if vol_resp.changed() {
                                self.player.set_volume(self.volume);
                            }
                            ui.label(
                                RichText::new(format!("🔊 {}%", (self.volume * 100.0).round() as i32))
                                    .color(MUTED)
                                    .size(11.0),
                            );
                        });
                        if self.bit_perfect {
                            ui.label(RichText::new("HW VOL").color(ICE_BLUE).strong().size(10.5));
                        }
                    });
                });
            });
    }

    fn render_player_tab(&mut self, ui: &mut egui::Ui, info: &audio::PlaybackInfo) {
        let (title, ext) = self
            .current_index
            .and_then(|i| self.tracks.get(i))
            .map(|t| (t.title.clone(), t.ext.clone()))
            .unwrap_or_else(|| ("Belum ada lagu diputar".to_string(), "—".to_string()));
        let is_lossless = matches!(ext.as_str(), "FLAC" | "ALAC" | "WAV" | "AIFF" | "PCM");

        // Hero Now Playing Glass Card
        glass_card_frame(self.current_index.is_some(), 18.0).show(ui, |ui| {
            ui.horizontal(|ui| {
                // Luminous hero emblem art tile
                draw_hero_artwork_tile(ui, 118.0, self.player.is_playing());
                ui.add_space(14.0);

                ui.vertical(|ui| {
                    ui.horizontal(|ui| {
                        egui::Frame::new()
                            .fill(CARD_RAISED)
                            .stroke(border_highlight())
                            .corner_radius(CornerRadius::same(99))
                            .inner_margin(egui::Margin::symmetric(9, 3))
                            .show(ui, |ui| {
                                ui.horizontal(|ui| {
                                    draw_mini_eq_bars(ui);
                                    ui.label(
                                        RichText::new("SEDANG DIPUTAR")
                                            .color(ICE_BLUE)
                                            .strong()
                                            .size(9.5),
                                    );
                                });
                            });
                        if self.current_index.is_some() {
                            egui::Frame::new()
                                .fill(if is_lossless { CARD_HI } else { CARD_RAISED })
                                .stroke(if is_lossless {
                                    border_highlight()
                                } else {
                                    border_glass()
                                })
                                .corner_radius(CornerRadius::same(8))
                                .inner_margin(egui::Margin::symmetric(8, 3))
                                .show(ui, |ui| {
                                    ui.label(
                                        RichText::new(if is_lossless { "LOSSLESS" } else { &ext })
                                            .color(ICE_BLUE)
                                            .strong()
                                            .size(9.5),
                                    );
                                });
                        }
                    });

                    ui.add_space(6.0);
                    ui.label(
                        RichText::new(&title)
                            .color(Color32::WHITE)
                            .strong()
                            .size(23.0),
                    );
                    if self.current_index.is_some()
                        && (!info.artist.is_empty() || !info.album.is_empty())
                    {
                        let meta_line = match (info.artist.is_empty(), info.album.is_empty()) {
                            (false, false) => format!("{}  •  {}", info.artist, info.album),
                            (false, true) => info.artist.clone(),
                            _ => info.album.clone(),
                        };
                        ui.label(RichText::new(meta_line).color(ICE_BLUE).size(13.5));
                    }
                    let fmt_info = if self.current_index.is_some() {
                        format!(
                            "{ext} • {} Hz • {}-bit • {} ch • {}",
                            info.sample_rate,
                            info.bit_depth,
                            info.source_channels,
                            info.output_mode
                        )
                    } else {
                        "Pilih lagu dari Pustaka Musik di sisi kiri atau seret file audio ke sini."
                            .to_string()
                    };
                    ui.label(RichText::new(fmt_info).color(MUTED).size(12.0));

                    ui.add_space(10.0);

                    // A-B Loop & Sleep Timer quick strip
                    ui.horizontal_wrapped(|ui| {
                        let a_label = match self.ab_a {
                            Some(a) => format!("A: {}", fmt_time(a)),
                            None => "Set A".to_string(),
                        };
                        if ui
                            .add_enabled(
                                self.current_index.is_some(),
                                egui::Button::new(RichText::new(a_label).size(11.0))
                                    .fill(if self.ab_a.is_some() { CARD_HI } else { CARD_BG })
                                    .stroke(border_glass()),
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
                                egui::Button::new(RichText::new(b_label).size(11.0))
                                    .fill(if self.ab_b.is_some() { CARD_HI } else { CARD_BG })
                                    .stroke(border_glass()),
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
                            && ui
                                .add(
                                    egui::Button::new(
                                        RichText::new("Reset A–B").color(DANGER).size(11.0),
                                    )
                                    .fill(CARD_BG)
                                    .stroke(border_glass()),
                                )
                                .clicked()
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
                                format!("⏱ Timer {:02}:{:02}", rem / 60, rem % 60)
                            }
                            None => "⏱ Timer: Mati".to_string(),
                        };
                        if ui
                            .add(
                                egui::Button::new(
                                    RichText::new(sleep_label)
                                        .color(if self.sleep_deadline.is_some() {
                                            ICE_BLUE
                                        } else {
                                            MUTED
                                        })
                                        .size(11.0),
                                )
                                .fill(if self.sleep_deadline.is_some() {
                                    CARD_HI
                                } else {
                                    CARD_BG
                                })
                                .stroke(border_glass()),
                            )
                            .clicked()
                        {
                            self.sleep_minutes = match self.sleep_minutes {
                                0 => 15,
                                15 => 30,
                                30 => 60,
                                _ => 0,
                            };
                            self.sleep_deadline = if self.sleep_minutes > 0 {
                                Some(
                                    std::time::Instant::now()
                                        + Duration::from_secs(u64::from(self.sleep_minutes) * 60),
                                )
                            } else {
                                None
                            };
                        }

                        if ui
                            .add(
                                egui::Button::new(
                                    RichText::new("🎛 Buka Equalizer")
                                        .color(ICE_BLUE)
                                        .strong()
                                        .size(11.0),
                                )
                                .fill(CARD_RAISED)
                                .stroke(border_glass()),
                            )
                            .clicked()
                        {
                            self.active_tab = DesktopTab::Equalizer;
                        }
                    });
                });
            });
        });

        ui.add_space(12.0);

        // Live Glowing Visualizer Card
        glass_card_frame(false, 14.0).show(ui, |ui| {
            ui.horizontal(|ui| {
                ui.label(
                    RichText::new("VISUALISASI AUDIO")
                        .color(ICE_BLUE)
                        .strong()
                        .size(11.5),
                );
                ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                    for (mode, label) in [
                        (VisualizerMode::Off, "Mati"),
                        (VisualizerMode::Waveform, "Waveform"),
                        (VisualizerMode::Spectrum, "Spektrum"),
                    ] {
                        let sel = self.vis_mode == mode;
                        if ui
                            .add(
                                egui::Button::new(
                                    RichText::new(label)
                                        .size(11.0)
                                        .color(if sel { ON_ICE } else { MUTED }),
                                )
                                .fill(if sel { ICE_BLUE } else { CARD_RAISED })
                                .corner_radius(CornerRadius::same(8)),
                            )
                            .clicked()
                        {
                            self.vis_mode = mode;
                        }
                    }
                });
            });
            if self.vis_mode != VisualizerMode::Off {
                ui.add_space(8.0);
                let samples = self.player.visualizer_samples();
                draw_visualizer(ui, self.vis_mode, &samples, &mut self.vis_bars);
            }
        });

        ui.add_space(12.0);

        // Synchronized Lyrics Card
        glass_card_frame(false, 14.0).show(ui, |ui| {
            ui.horizontal(|ui| {
                ui.label(
                    RichText::new("LIRIK LAGU")
                        .color(ICE_BLUE)
                        .strong()
                        .size(11.5),
                );
                if let Some(src) = &self.lyrics_source {
                    ui.label(RichText::new(src).color(MUTED).size(11.0));
                }
                ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                    let toggle_lbl = if self.show_lyrics {
                        "Sembunyikan"
                    } else {
                        "Tampilkan"
                    };
                    if ui.small_button(toggle_lbl).clicked() {
                        self.show_lyrics = !self.show_lyrics;
                    }
                    let fetch_label = if self.lyrics_fetching {
                        "Mencari…"
                    } else {
                        "Cari Online"
                    };
                    let can_fetch = self.current_index.is_some() && !self.lyrics_fetching;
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
                                self.lyrics_status = "Mencari lirik online…".to_string();
                            }
                        }
                    }
                });
            });
            if !self.lyrics_status.is_empty() {
                ui.add_space(4.0);
                ui.label(RichText::new(&self.lyrics_status).color(MUTED).size(11.0));
            }
            if self.show_lyrics {
                ui.add_space(6.0);
                if self.lyrics_lines.is_empty() {
                    ui.label(
                        RichText::new(
                            "Letakkan file .lrc atau .txt di samping lagu, atau klik Cari Online.",
                        )
                        .color(MUTED)
                        .size(12.0),
                    );
                } else {
                    let active = lyrics::active_line_index(&self.lyrics_lines, info.position_secs);
                    let should_scroll = active != self.last_active_lyric;
                    self.last_active_lyric = active;
                    let mut seek_to = None;
                    ScrollArea::vertical()
                        .id_salt("lyrics_scroll")
                        .max_height(190.0)
                        .show(ui, |ui| {
                            for (i, line) in self.lyrics_lines.iter().enumerate() {
                                let is_active = active == Some(i);
                                let text = if line.text.is_empty() {
                                    "♪"
                                } else {
                                    line.text.as_str()
                                };
                                let rich = if is_active {
                                    RichText::new(text).color(ICE_BLUE).strong().size(14.0)
                                } else {
                                    RichText::new(text).color(MUTED).size(13.0)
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
    }

    fn render_equalizer_tab(&mut self, ui: &mut egui::Ui) {
        let mut dsp_dirty = false;
        let mut save_now = false;

        let auto_preamp = recommended_auto_preamp_db(&self.dsp.bands_db, self.band_view_31);
        let peak_boost = -auto_preamp;
        let est_peak = (if self.dsp.eq_enabled { peak_boost } else { 0.0 }) + self.dsp.preamp_db;
        let needs_auto_preamp = self.dsp.eq_enabled && peak_boost > 0.5 && est_peak > 0.5;

        // Equalizer Hero Header Row
        ui.horizontal(|ui| {
            ui.vertical(|ui| {
                ui.spacing_mut().item_spacing.y = 2.0;
                ui.horizontal(|ui| {
                    ui.label(
                        RichText::new("Equalizer")
                            .color(Color32::WHITE)
                            .strong()
                            .size(24.0),
                    );
                    egui::Frame::new()
                        .fill(CARD_HI)
                        .stroke(border_highlight())
                        .corner_radius(CornerRadius::same(8))
                        .inner_margin(egui::Margin::symmetric(8, 3))
                        .show(ui, |ui| {
                            ui.label(
                                RichText::new(if self.band_view_31 {
                                    "31 Band"
                                } else {
                                    "10 Band"
                                })
                                .color(ICE_BLUE)
                                .strong()
                                .size(11.0),
                            );
                        });
                });
                ui.label(
                    RichText::new(
                        "Penyesuaian presisi • Klik angka di atas tiap bar untuk mengetik dB (Tab ke bar berikutnya)",
                    )
                    .color(MUTED)
                    .size(11.5),
                );
            });

            ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                // Master EQ Power Pill
                let eq_on = self.dsp.eq_enabled;
                if ui
                    .add(
                        egui::Button::new(
                            RichText::new(if eq_on { "● AKTIF" } else { "○ MATI" })
                                .strong()
                                .size(12.0)
                                .color(if eq_on { ON_ICE } else { MUTED }),
                        )
                        .fill(if eq_on { ICE_BLUE } else { CARD_BG })
                        .stroke(if eq_on {
                            Stroke::NONE
                        } else {
                            border_glass()
                        })
                        .corner_radius(CornerRadius::same(99))
                        .min_size(Vec2::new(88.0, 32.0)),
                    )
                    .clicked()
                {
                    self.dsp.eq_enabled = !self.dsp.eq_enabled;
                    dsp_dirty = true;
                    save_now = true;
                }

                // 10-band / 31-band segmented switch
                egui::Frame::new()
                    .fill(CARD_BG)
                    .stroke(border_glass())
                    .corner_radius(CornerRadius::same(10))
                    .inner_margin(3.0)
                    .show(ui, |ui| {
                        ui.horizontal(|ui| {
                            ui.spacing_mut().item_spacing.x = 3.0;
                            for (is_31, label) in [(false, "10-band"), (true, "31-band")] {
                                let sel = self.band_view_31 == is_31;
                                if ui
                                    .add(
                                        egui::Button::new(
                                            RichText::new(label)
                                                .size(11.5)
                                                .strong()
                                                .color(if sel { ICE_BLUE } else { MUTED }),
                                        )
                                        .fill(if sel { CARD_HI } else { Color32::TRANSPARENT })
                                        .corner_radius(CornerRadius::same(8)),
                                    )
                                    .clicked()
                                {
                                    self.band_view_31 = is_31;
                                    self.numeric_edit_target = None;
                                    save_now = true;
                                }
                            }
                        });
                    });

                if needs_auto_preamp
                    && ui
                        .add(
                            egui::Button::new(
                                RichText::new(format!("⚡ Auto-Preamp ({:+.1} dB)", auto_preamp))
                                    .color(WARNING)
                                    .strong()
                                    .size(11.5),
                            )
                            .fill(Color32::from_rgba_unmultiplied(0xFF, 0xBD, 0x59, 28))
                            .stroke(Stroke::new(1.0_f32, WARNING))
                            .corner_radius(CornerRadius::same(10)),
                        )
                        .clicked()
                {
                    self.dsp.preamp_db = auto_preamp;
                    dsp_dirty = true;
                    save_now = true;
                }
            });
        });

        ui.add_space(8.0);

        // Glowing Preset Strip
        ui.horizontal_wrapped(|ui| {
            ui.label(RichText::new("Preset").color(Color32::WHITE).strong().size(12.5));
            ui.add_space(4.0);
            for (name, curve) in PRESETS {
                let sel = self.selected_preset == *name;
                if ui
                    .add(
                        egui::Button::new(
                            RichText::new(*name)
                                .size(12.0)
                                .strong()
                                .color(if sel { ON_ICE } else { Color32::WHITE }),
                        )
                        .fill(if sel { ICE_BLUE } else { CARD_BG })
                        .stroke(if sel { Stroke::NONE } else { border_glass() })
                        .corner_radius(CornerRadius::same(11))
                        .min_size(Vec2::new(56.0, 28.0)),
                    )
                    .clicked()
                {
                    self.dsp.bands_db = expand_10_to_31(curve);
                    self.selected_preset = (*name).to_string();
                    self.numeric_edit_target = None;
                    dsp_dirty = true;
                    save_now = true;
                }
            }
            let mut apply_custom = None;
            for (i, (name, _)) in self.custom_presets.iter().enumerate() {
                let sel = self.selected_preset == *name;
                if ui
                    .add(
                        egui::Button::new(
                            RichText::new(name)
                                .size(12.0)
                                .strong()
                                .color(if sel { ON_ICE } else { ICE_BLUE }),
                        )
                        .fill(if sel { ICE_BLUE } else { CARD_RAISED })
                        .stroke(border_highlight())
                        .corner_radius(CornerRadius::same(11))
                        .min_size(Vec2::new(56.0, 28.0)),
                    )
                    .clicked()
                {
                    apply_custom = Some(i);
                }
            }
            if let Some(i) = apply_custom {
                let (name, bands) = self.custom_presets[i].clone();
                self.dsp.bands_db = bands;
                self.selected_preset = name;
                self.numeric_edit_target = None;
                dsp_dirty = true;
                save_now = true;
            }
            if let Some(del_idx) = self
                .custom_presets
                .iter()
                .position(|(n, _)| n == &self.selected_preset)
            {
                if ui
                    .add(
                        egui::Button::new(RichText::new("× Hapus").color(DANGER).size(11.5))
                            .fill(CARD_BG)
                            .stroke(Stroke::new(1.0_f32, DANGER))
                            .corner_radius(CornerRadius::same(10)),
                    )
                    .clicked()
                {
                    let removed = self.custom_presets.remove(del_idx).0;
                    self.selected_preset = "Custom".to_string();
                    self.status = format!("Menghapus preset '{removed}'");
                    save_now = true;
                }
            }
        });

        ui.add_space(10.0);

        // Glowing Frequency Response Curve Card with tappable Preamp numeric pill
        glass_card_frame(false, 14.0).show(ui, |ui| {
            ui.horizontal(|ui| {
                ui.vertical(|ui| {
                    ui.spacing_mut().item_spacing.y = 1.0;
                    ui.label(
                        RichText::new("Kurva Frekuensi")
                            .color(Color32::WHITE)
                            .strong()
                            .size(13.5),
                    );
                    ui.label(
                        RichText::new(if self.dsp.eq_enabled {
                            "20 Hz — 20 kHz • RBJ Biquad Rust DSP"
                        } else {
                            "20 Hz — 20 kHz • Equalizer dinonaktifkan"
                        })
                        .color(if self.dsp.eq_enabled { ICE_BLUE } else { MUTED })
                        .size(10.5),
                    );
                });
                ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                    // Editable Preamp numeric pill right inside Kurva Frekuensi header
                    if self.numeric_edit_target == Some(NumericEditTarget::Preamp) {
                        ui.horizontal(|ui| {
                            ui.label(RichText::new("dB").color(ICE_BLUE).size(11.0));
                            let mut output = egui::TextEdit::singleline(&mut self.numeric_edit_buffer)
                                .desired_width(54.0)
                                .horizontal_align(Align::Center)
                                .show(ui);
                            let just_opened = self.numeric_edit_just_opened;
                            if just_opened {
                                output.response.request_focus();
                                let len = self.numeric_edit_buffer.chars().count();
                                output.state.cursor.set_char_range(Some(
                                    egui::text::CCursorRange::two(
                                        egui::text::CCursor::new(0),
                                        egui::text::CCursor::new(len),
                                    ),
                                ));
                                output.state.store(ui.ctx(), output.response.id);
                                self.numeric_edit_just_opened = false;
                            } else {
                                let enter = ui.input(|i| i.key_pressed(egui::Key::Enter));
                                let esc = ui.input(|i| i.key_pressed(egui::Key::Escape));
                                if esc {
                                    self.numeric_edit_target = None;
                                } else if enter || output.response.lost_focus() {
                                    if self.commit_numeric_edit() {
                                        dsp_dirty = true;
                                        save_now = true;
                                    }
                                }
                            }
                            ui.label(RichText::new("Preamp").color(MUTED).size(11.0));
                        });
                    } else {
                        let preamp_btn = egui::Button::new(
                            RichText::new(format!("≡ Preamp {:+.1} dB", self.dsp.preamp_db))
                                .color(ICE_BLUE)
                                .strong()
                                .size(11.5),
                        )
                        .fill(if self.dsp.preamp_db.abs() >= 0.05 {
                            CARD_HI
                        } else {
                            CARD_RAISED
                        })
                        .stroke(border_highlight())
                        .corner_radius(CornerRadius::same(10));
                        if ui
                            .add(preamp_btn)
                            .on_hover_text("Klik untuk mengetik angka Preamp (dB)")
                            .clicked()
                        {
                            self.begin_numeric_edit(NumericEditTarget::Preamp);
                        }
                    }
                });
            });

            ui.add_space(8.0);
            draw_eq_curve(
                ui,
                &self.dsp.bands_db,
                self.band_view_31,
                self.dsp.eq_enabled,
                self.dsp.preamp_db,
            );
        });

        ui.add_space(10.0);

        // Glowing Graphic Equalizer Fader Console with per-bar numeric typing
        glass_card_frame(false, 14.0).show(ui, |ui| {
            // Precision numeric bar status + quick nudge buttons for the focused band
            let focused_idx = self.focused_eq_band.min(BAND_COUNT - 1);
            let focused_label = EQ_LABELS[focused_idx];
            ui.horizontal_wrapped(|ui| {
                ui.label(
                    RichText::new(format!(
                        "GRAPHIC EQUALIZER • {} BAND",
                        if self.band_view_31 { 31 } else { 10 }
                    ))
                    .color(Color32::WHITE)
                    .strong()
                    .size(11.0),
                );
                ui.separator();
                ui.label(
                    RichText::new(format!(
                        "Band terpilih: {} Hz ({:+.1} dB)",
                        focused_label, self.dsp.bands_db[focused_idx]
                    ))
                    .color(ICE_BLUE)
                    .size(11.0)
                    .strong(),
                );
                for (delta, text) in [(-2.0, "-2"), (-0.5, "-0.5"), (0.5, "+0.5"), (2.0, "+2")] {
                    if ui
                        .add(
                            egui::Button::new(RichText::new(text).size(10.5))
                                .fill(CARD_RAISED)
                                .stroke(border_glass())
                                .corner_radius(CornerRadius::same(7)),
                        )
                        .clicked()
                    {
                        let next = (self.dsp.bands_db[focused_idx] + delta).clamp(-12.0, 12.0);
                        self.dsp.bands_db[focused_idx] = (next * 10.0).round() / 10.0;
                        self.selected_preset = "Custom".to_string();
                        if self.numeric_edit_target == Some(NumericEditTarget::Band(focused_idx)) {
                            self.numeric_edit_buffer =
                                format!("{:.1}", self.dsp.bands_db[focused_idx]);
                        }
                        dsp_dirty = true;
                    }
                }
                if ui
                    .add(
                        egui::Button::new(RichText::new("0 dB").color(ICE_BLUE).size(10.5).strong())
                            .fill(CARD_HI)
                            .stroke(border_highlight())
                            .corner_radius(CornerRadius::same(7)),
                    )
                    .clicked()
                {
                    self.dsp.bands_db[focused_idx] = 0.0;
                    self.selected_preset = "Custom".to_string();
                    if self.numeric_edit_target == Some(NumericEditTarget::Band(focused_idx)) {
                        self.numeric_edit_buffer = "0.0".to_string();
                    }
                    dsp_dirty = true;
                }
                ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                    ui.label(
                        RichText::new("Klik angka = ketik dB • 2× klik bar = 0 dB • Shift = presisi 0.1")
                            .color(MUTED)
                            .size(10.0),
                    );
                });
            });

            ui.add_space(10.0);

            let active_bands: Vec<(usize, &str)> = if self.band_view_31 {
                (0..BAND_COUNT).map(|i| (i, EQ_LABELS[i])).collect()
            } else {
                TEN_BAND_INDICES
                    .iter()
                    .enumerate()
                    .map(|(pos, &idx)| (idx, TEN_BAND_LABELS[pos]))
                    .collect()
            };

            let avail_w = ui.available_width();
            let col_w = if self.band_view_31 {
                ((avail_w - 16.0) / BAND_COUNT as f32).clamp(44.0, 56.0)
            } else {
                ((avail_w - 24.0) / 10.0).clamp(62.0, 96.0)
            };

            ScrollArea::horizontal()
                .id_salt("eq_faders_scroll")
                .show(ui, |ui| {
                    ui.horizontal(|ui| {
                        ui.spacing_mut().item_spacing.x = 3.0;
                        for (band_idx, label) in active_bands {
                            let is_editing =
                                self.numeric_edit_target == Some(NumericEditTarget::Band(band_idx));
                            let is_focused = self.focused_eq_band == band_idx;
                            let val = self.dsp.bands_db[band_idx];

                            ui.vertical(|ui| {
                                ui.set_width(col_w);
                                ui.with_layout(Layout::top_down(Align::Center), |ui| {
                                    // 1. Top clickable / editable numeric dB field for EVERY bar
                                    if is_editing {
                                        let mut output = egui::TextEdit::singleline(
                                            &mut self.numeric_edit_buffer,
                                        )
                                        .desired_width((col_w - 6.0).max(36.0))
                                        .font(egui::FontId::monospace(10.5))
                                        .horizontal_align(Align::Center)
                                        .show(ui);
                                        let just_opened = self.numeric_edit_just_opened;
                                        if just_opened {
                                            output.response.request_focus();
                                            let len = self.numeric_edit_buffer.chars().count();
                                            output.state.cursor.set_char_range(Some(
                                                egui::text::CCursorRange::two(
                                                    egui::text::CCursor::new(0),
                                                    egui::text::CCursor::new(len),
                                                ),
                                            ));
                                            output.state.store(ui.ctx(), output.response.id);
                                            self.numeric_edit_just_opened = false;
                                        } else {
                                            let (enter, esc, tab_key, shift) = ui.input(|i| {
                                                (
                                                    i.key_pressed(egui::Key::Enter),
                                                    i.key_pressed(egui::Key::Escape),
                                                    i.key_pressed(egui::Key::Tab),
                                                    i.modifiers.shift,
                                                )
                                            });
                                            if esc {
                                                self.numeric_edit_target = None;
                                            } else if tab_key {
                                                if self.advance_numeric_band_edit(shift) {
                                                    dsp_dirty = true;
                                                    save_now = true;
                                                }
                                            } else if enter || output.response.lost_focus() {
                                                if self.commit_numeric_edit() {
                                                    dsp_dirty = true;
                                                    save_now = true;
                                                }
                                            }
                                        }
                                    } else {
                                        let non_zero = val.abs() >= 0.05;
                                        let val_text = if !non_zero {
                                            "0.0".to_string()
                                        } else {
                                            format!("{:+.1}", val)
                                        };
                                        let pill = egui::Button::new(
                                            RichText::new(val_text)
                                                .monospace()
                                                .size(10.0)
                                                .strong()
                                                .color(if non_zero || is_focused {
                                                    ICE_BLUE
                                                } else {
                                                    MUTED
                                                }),
                                        )
                                        .fill(if is_focused {
                                            CARD_HI
                                        } else if non_zero {
                                            CARD_RAISED
                                        } else {
                                            PANEL_BG
                                        })
                                        .stroke(if is_focused || non_zero {
                                            border_highlight()
                                        } else {
                                            border_glass()
                                        })
                                        .corner_radius(CornerRadius::same(6))
                                        .min_size(Vec2::new((col_w - 4.0).max(36.0), 22.0));

                                        if ui
                                            .add(pill)
                                            .on_hover_text(format!(
                                                "Klik untuk ketik angka dB pada {} Hz",
                                                label
                                            ))
                                            .clicked()
                                        {
                                            self.begin_numeric_edit(NumericEditTarget::Band(
                                                band_idx,
                                            ));
                                        }
                                    }

                                    ui.add_space(4.0);

                                    // 2. Luminous custom vertical EQ fader rail
                                    let fader_changed = draw_eq_fader(
                                        ui,
                                        &mut self.dsp.bands_db[band_idx],
                                        col_w,
                                        154.0,
                                        self.dsp.eq_enabled,
                                        is_focused,
                                    );
                                    if fader_changed {
                                        self.focused_eq_band = band_idx;
                                        self.selected_preset = "Custom".to_string();
                                        if self.numeric_edit_target
                                            == Some(NumericEditTarget::Band(band_idx))
                                        {
                                            self.numeric_edit_buffer =
                                                format!("{:.1}", self.dsp.bands_db[band_idx]);
                                        }
                                        dsp_dirty = true;
                                    }

                                    ui.add_space(4.0);

                                    // 3. Frequency label
                                    ui.label(
                                        RichText::new(label)
                                            .color(if val.abs() >= 0.05 || is_focused {
                                                Color32::WHITE
                                            } else {
                                                MUTED
                                            })
                                            .strong()
                                            .size(10.0),
                                    );
                                });
                            });
                        }
                    });
                });

            ui.add_space(12.0);

            // Bottom Action Row matching mockup #3: "Atur Ulang" + Preset Name + Glowing "✓ Simpan"
            ui.horizontal(|ui| {
                if ui
                    .add(
                        egui::Button::new(
                            RichText::new("↻ Atur Ulang")
                                .color(Color32::WHITE)
                                .strong()
                                .size(12.5),
                        )
                        .fill(CARD_RAISED)
                        .stroke(border_glass())
                        .corner_radius(CornerRadius::same(11))
                        .min_size(Vec2::new(126.0, 36.0)),
                    )
                    .clicked()
                {
                    self.dsp.bands_db = [0.0; BAND_COUNT];
                    self.dsp.preamp_db = 0.0;
                    self.selected_preset = "Flat".to_string();
                    self.numeric_edit_target = None;
                    dsp_dirty = true;
                    save_now = true;
                }

                ui.add_space(8.0);
                ui.add(
                    egui::TextEdit::singleline(&mut self.custom_preset_name)
                        .desired_width(210.0)
                        .hint_text("Nama preset kustom baru…")
                        .margin(egui::Margin::symmetric(10, 8)),
                );
                let clean = sanitize_preset_name(&self.custom_preset_name);
                if ui
                    .add_enabled(
                        !clean.is_empty(),
                        egui::Button::new(
                            RichText::new("✓ Simpan")
                                .color(ON_ICE)
                                .strong()
                                .size(12.5),
                        )
                        .fill(ICE_BLUE)
                        .corner_radius(CornerRadius::same(11))
                        .min_size(Vec2::new(118.0, 36.0)),
                    )
                    .clicked()
                {
                    let bands = self.dsp.bands_db;
                    if let Some(existing) =
                        self.custom_presets.iter_mut().find(|(n, _)| n == &clean)
                    {
                        existing.1 = bands;
                    } else {
                        self.custom_presets.push((clean.clone(), bands));
                        self.custom_presets
                            .sort_by(|a, b| a.0.to_lowercase().cmp(&b.0.to_lowercase()));
                    }
                    self.selected_preset = clean.clone();
                    self.custom_preset_name.clear();
                    self.status = format!("Menyimpan preset '{clean}'");
                    save_now = true;
                }
            });
        });

        ui.add_space(10.0);

        // Dynamics, Tone & Tempo/Pitch Studio Cards side by side
        ui.columns(2, |cols| {
            // Left column: Preamp, Limiter & Tone DSP
            glass_card_frame(false, 14.0).show(&mut cols[0], |ui| {
                ui.horizontal(|ui| {
                    ui.label(
                        RichText::new("TONE & DINAMIKA DSP")
                            .color(ICE_BLUE)
                            .strong()
                            .size(11.0),
                    );
                    ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                        dsp_dirty |= ui
                            .checkbox(&mut self.dsp.limiter_enabled, "Limiter -1 dBFS")
                            .changed();
                    });
                });
                ui.add_space(8.0);
                ui.horizontal(|ui| {
                    ui.label(RichText::new("Preamp").color(MUTED).size(12.0));
                    ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                        dsp_dirty |= ui
                            .add(
                                Slider::new(&mut self.dsp.preamp_db, -12.0..=12.0)
                                    .suffix(" dB")
                                    .fixed_decimals(1)
                                    .trailing_fill(true),
                            )
                            .changed();
                    });
                });
                ui.horizontal(|ui| {
                    ui.label(RichText::new("Bass Boost").color(MUTED).size(12.0));
                    ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                        dsp_dirty |= ui
                            .add(
                                Slider::new(&mut self.dsp.bass_boost_pct, 0.0..=100.0)
                                    .suffix("%")
                                    .fixed_decimals(0)
                                    .trailing_fill(true),
                            )
                            .changed();
                    });
                });
                ui.horizontal(|ui| {
                    ui.label(RichText::new("Treble").color(MUTED).size(12.0));
                    ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                        dsp_dirty |= ui
                            .add(
                                Slider::new(&mut self.dsp.treble_pct, 0.0..=100.0)
                                    .suffix("%")
                                    .fixed_decimals(0)
                                    .trailing_fill(true),
                            )
                            .changed();
                    });
                });
                ui.horizontal(|ui| {
                    ui.label(RichText::new("Stereo Width").color(MUTED).size(12.0));
                    ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                        dsp_dirty |= ui
                            .add(
                                Slider::new(&mut self.dsp.stereo_width_pct, 0.0..=200.0)
                                    .suffix("%")
                                    .fixed_decimals(0)
                                    .trailing_fill(true),
                            )
                            .changed();
                    });
                });
                ui.horizontal(|ui| {
                    ui.label(RichText::new("Loudness").color(MUTED).size(12.0));
                    ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                        dsp_dirty |= ui
                            .add(
                                Slider::new(&mut self.dsp.loudness_pct, 0.0..=100.0)
                                    .suffix("%")
                                    .fixed_decimals(0)
                                    .trailing_fill(true),
                            )
                            .changed();
                    });
                });
            });

            // Right column: Tempo & Pitch
            glass_card_frame(false, 14.0).show(&mut cols[1], |ui| {
                ui.horizontal(|ui| {
                    ui.label(
                        RichText::new("TEMPO & PITCH (WSOLA)")
                            .color(ICE_BLUE)
                            .strong()
                            .size(11.0),
                    );
                    ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                        if ui.small_button("Reset").clicked() {
                            self.speed = 1.0;
                            self.pitch_semitones = 0.0;
                            self.player.set_speed(1.0);
                            self.player.set_pitch_semitones(0.0);
                            save_now = true;
                        }
                    });
                });
                ui.add_space(8.0);
                ui.add_enabled_ui(!self.bit_perfect, |ui| {
                    ui.horizontal(|ui| {
                        ui.label(RichText::new("Kecepatan").color(MUTED).size(12.0));
                        ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                            if ui
                                .add(
                                    Slider::new(&mut self.speed, 0.5..=2.0)
                                        .suffix("×")
                                        .fixed_decimals(2)
                                        .trailing_fill(true),
                                )
                                .changed()
                            {
                                self.player.set_speed(self.speed);
                            }
                        });
                    });
                    ui.horizontal_wrapped(|ui| {
                        for preset_spd in [0.75_f32, 0.85, 1.0, 1.15, 1.25, 1.5] {
                            let sel = (self.speed - preset_spd).abs() < 0.02;
                            if ui
                                .add(
                                    egui::Button::new(
                                        RichText::new(format!("{preset_spd:.2}×"))
                                            .size(10.5)
                                            .color(if sel { ON_ICE } else { Color32::WHITE }),
                                    )
                                    .fill(if sel { ICE_BLUE } else { CARD_RAISED })
                                    .corner_radius(CornerRadius::same(8)),
                                )
                                .clicked()
                            {
                                self.speed = preset_spd;
                                self.player.set_speed(preset_spd);
                            }
                        }
                    });
                    ui.add_space(8.0);
                    ui.horizontal(|ui| {
                        ui.label(RichText::new("Pitch").color(MUTED).size(12.0));
                        ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                            if ui
                                .add(
                                    Slider::new(&mut self.pitch_semitones, -12.0..=12.0)
                                        .suffix(" st")
                                        .step_by(1.0)
                                        .trailing_fill(true),
                                )
                                .changed()
                            {
                                self.player.set_pitch_semitones(self.pitch_semitones);
                            }
                        });
                    });
                    ui.horizontal(|ui| {
                        for semi in [-2_i32, -1, 0, 1, 2] {
                            let sel = (self.pitch_semitones - semi as f32).abs() < 0.1;
                            let lbl = if semi > 0 {
                                format!("+{semi}")
                            } else {
                                format!("{semi}")
                            };
                            if ui
                                .add(
                                    egui::Button::new(
                                        RichText::new(lbl)
                                            .size(10.5)
                                            .color(if sel { ON_ICE } else { Color32::WHITE }),
                                    )
                                    .fill(if sel { ICE_BLUE } else { CARD_RAISED })
                                    .corner_radius(CornerRadius::same(8)),
                                )
                                .clicked()
                            {
                                self.pitch_semitones = semi as f32;
                                self.player.set_pitch_semitones(self.pitch_semitones);
                            }
                        }
                    });
                });
                if self.bit_perfect {
                    ui.add_space(6.0);
                    ui.label(
                        RichText::new("Mode Bit-Perfect aktif — Tempo & Pitch dilewati.")
                            .color(WARNING)
                            .size(11.0),
                    );
                }
            });
        });

        if dsp_dirty {
            self.sync_dsp();
        }
        if save_now {
            self.persist_settings();
        }
    }

    fn render_settings_tab(&mut self, ui: &mut egui::Ui, info: &audio::PlaybackInfo) {
        ui.label(
            RichText::new("Pengaturan")
                .color(Color32::WHITE)
                .strong()
                .size(24.0),
        );
        ui.label(
            RichText::new("Sesuaikan output DAC, folder pustaka, dan pengalaman mendengarmu")
                .color(MUTED)
                .size(12.0),
        );
        ui.add_space(10.0);

        // Card 1: Audio Output & DAC / WASAPI Exclusive
        glass_card_frame(false, 16.0).show(ui, |ui| {
            ui.label(
                RichText::new("SUARA & PERANGKAT OUTPUT (DAC / WASAPI)")
                    .color(ICE_BLUE)
                    .strong()
                    .size(11.0),
            );
            ui.add_space(8.0);
            let prev = self.bit_perfect;
            let bp_label = RichText::new("Mode Bit-Perfect (WASAPI Exclusive Windows)")
                .color(if prev { ICE_BLUE } else { Color32::WHITE })
                .strong();
            if ui.checkbox(&mut self.bit_perfect, bp_label).changed() && self.bit_perfect != prev {
                match self.player.set_bit_perfect(self.bit_perfect) {
                    Ok(()) => {
                        self.status = if self.bit_perfect {
                            "Bit-Perfect aktif (melewati volume, tempo, pitch & DSP)".to_string()
                        } else {
                            "Kembali ke Shared mode (cpal + Rust DSP)".to_string()
                        };
                    }
                    Err(err) => {
                        self.bit_perfect = false;
                        self.status = format!("Bit-Perfect gagal: {err}");
                    }
                }
                self.persist_settings();
            }
            ui.label(
                RichText::new(format!("Status output aktif: {}", info.output_mode))
                    .color(if info.is_exclusive_active {
                        ICE_BLUE
                    } else {
                        MUTED
                    })
                    .size(11.5),
            );
            ui.add_space(8.0);
            ui.horizontal(|ui| {
                ui.label(RichText::new("Perangkat Audio:").color(MUTED).size(12.5));
                let current_label = if self.output_device.is_empty() {
                    "System default".to_string()
                } else {
                    self.output_device.clone()
                };
                let mut next_dev: Option<String> = None;
                egui::ComboBox::from_id_salt("output_device_picker")
                    .selected_text(current_label)
                    .width(280.0)
                    .show_ui(ui, |ui| {
                        if ui
                            .selectable_label(self.output_device.is_empty(), "System default")
                            .clicked()
                        {
                            next_dev = Some(String::new());
                        }
                        for name in &self.output_devices {
                            if ui
                                .selectable_label(&self.output_device == name, name)
                                .clicked()
                            {
                                next_dev = Some(name.clone());
                            }
                        }
                    });
                if ui
                    .button("↻ Segarkan")
                    .on_hover_text("Segarkan daftar perangkat audio / USB DAC")
                    .clicked()
                {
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
                            self.status = format!("Gagal ganti output: {err}");
                        }
                    }
                    self.persist_settings();
                }
            });
        });

        ui.add_space(10.0);

        // Card 2: Folder Pustaka Musik
        glass_card_frame(false, 16.0).show(ui, |ui| {
            ui.label(
                RichText::new("PUSTAKA MUSIK")
                    .color(ICE_BLUE)
                    .strong()
                    .size(11.0),
            );
            ui.add_space(8.0);
            ui.horizontal(|ui| {
                ui.label(RichText::new("Folder Musik:").color(MUTED).size(12.5));
                let resp = ui.add(
                    egui::TextEdit::singleline(&mut self.folder_input)
                        .desired_width(380.0)
                        .hint_text("C:\\Users\\Nama\\Music"),
                );
                if (resp.lost_focus() && ui.input(|i| i.key_pressed(egui::Key::Enter)))
                    || ui
                        .add(
                            egui::Button::new(
                                RichText::new("Pindai Folder").color(ON_ICE).strong(),
                            )
                            .fill(ICE_BLUE)
                            .corner_radius(CornerRadius::same(9)),
                        )
                        .clicked()
                {
                    self.scan();
                }
            });
            ui.add_space(4.0);
            ui.label(
                RichText::new(
                    "Tips: Kamu juga bisa langsung seret & lepas (drag-and-drop) folder, lagu, atau playlist .m3u/.m3u8 ke jendela aplikasi.",
                )
                .color(MUTED)
                .size(11.5),
            );
        });

        ui.add_space(10.0);

        // Card 3: Pintasan Keyboard
        glass_card_frame(false, 16.0).show(ui, |ui| {
            ui.label(
                RichText::new("PINTASAN KEYBOARD")
                    .color(ICE_BLUE)
                    .strong()
                    .size(11.0),
            );
            ui.add_space(6.0);
            for (keys, desc) in [
                ("Space", "Putar / Jeda"),
                ("← / →", "Mundur / Maju 5 detik"),
                ("↑ / ↓ / M", "Volume naik / turun / Bisu"),
                ("N / P", "Lagu berikutnya / sebelumnya"),
                ("1 / 2 / 3", "Pindah tab Pemutar / Equalizer / Pengaturan"),
                ("Tab (di EQ)", "Lanjut mengetik angka dB ke bar frekuensi berikutnya"),
            ] {
                ui.horizontal(|ui| {
                    ui.label(
                        RichText::new(format!("{:<14}", keys))
                            .monospace()
                            .color(ICE_BLUE)
                            .strong()
                            .size(11.5),
                    );
                    ui.label(RichText::new(desc).color(MUTED).size(12.0));
                });
            }
        });

        ui.add_space(14.0);
        ui.vertical_centered(|ui| {
            ui.label(
                RichText::new(format!("SHYNTAX AUDIO  •  Windows v{}", env!("CARGO_PKG_VERSION")))
                    .color(MUTED)
                    .strong()
                    .size(11.5),
            );
            ui.label(
                RichText::new("Black Ice Blue  •  Pure-Rust DSP Engine")
                    .color(Color32::from_rgba_unmultiplied(0x62, 0xD9, 0xFF, 175))
                    .size(10.5),
            );
        });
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
        if let Some(deadline) = self.sleep_deadline {
            if std::time::Instant::now() >= deadline {
                self.player.set_playing(false);
                self.sleep_deadline = None;
                self.sleep_minutes = 0;
                self.status = "Timer tidur selesai — pemutaran dijeda".to_string();
            } else {
                ctx.request_repaint_after(Duration::from_secs(1));
            }
        }
        if self.player.is_playing() {
            if let (Some(a), Some(b)) = (self.ab_a, self.ab_b) {
                if b > a + 0.1 && info.position_secs >= b {
                    self.player.seek_secs(a);
                }
            }
        }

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
            painter.rect_filled(screen, CornerRadius::ZERO, Color32::from_black_alpha(185));
            painter.text(
                screen.center(),
                egui::Align2::CENTER_CENTER,
                "Lepaskan folder atau file audio untuk diputar",
                egui::FontId::proportional(24.0),
                ICE_BLUE,
            );
        }

        self.render_top_bar(ctx, &info);
        self.render_bottom_dock(ctx, &info);
        self.render_library_sidebar(ctx);

        egui::CentralPanel::default()
            .frame(egui::Frame::new().fill(BG_DARK).inner_margin(16.0))
            .show(ctx, |ui| {
                ScrollArea::vertical()
                    .id_salt("main_workspace_scroll")
                    .auto_shrink([false, false])
                    .show(ui, |ui| match self.active_tab {
                        DesktopTab::Player => self.render_player_tab(ui, &info),
                        DesktopTab::Equalizer => self.render_equalizer_tab(ui),
                        DesktopTab::Settings => self.render_settings_tab(ui, &info),
                    });
            });
    }

    fn on_exit(&mut self, _gl: Option<&eframe::glow::Context>) {
        self.persist_settings();
    }
}

/// Custom-painted SHYNTAX geometric "S" emblem matching the Android Black Ice Blue brand mark.
fn draw_brand_mark(ui: &mut egui::Ui, size: f32) {
    let (rect, _) = ui.allocate_exact_size(Vec2::splat(size), Sense::hover());
    let p = ui.painter_at(rect);
    let r = (size * 0.28).round() as u8;
    p.rect_filled(rect, CornerRadius::same(r), CARD_HI);
    p.rect_stroke(rect, CornerRadius::same(r), border_highlight(), StrokeKind::Inside);

    let pad = size * 0.22;
    let inner = rect.shrink(pad);
    let pt = |fx: f32, fy: f32| Pos2::new(inner.left() + inner.width() * fx, inner.top() + inner.height() * fy);
    let pts = vec![
        pt(0.84, 0.14),
        pt(0.30, 0.14),
        pt(0.14, 0.42),
        pt(0.70, 0.50),
        pt(0.86, 0.64),
        pt(0.70, 0.86),
        pt(0.16, 0.86),
    ];
    p.add(egui::Shape::line(
        pts.clone(),
        Stroke::new((size * 0.16).max(3.0), Color32::from_rgba_unmultiplied(0x62, 0xD9, 0xFF, 70)),
    ));
    p.add(egui::Shape::line(
        pts,
        Stroke::new((size * 0.095).max(2.0), ICE_GLOW),
    ));
}

fn draw_hero_artwork_tile(ui: &mut egui::Ui, size: f32, playing: bool) {
    let (rect, _) = ui.allocate_exact_size(Vec2::splat(size), Sense::hover());
    let p = ui.painter_at(rect);
    p.rect_filled(rect, CornerRadius::same(18), PANEL_BG);
    p.circle_filled(
        rect.center(),
        size * 0.42,
        Color32::from_rgba_unmultiplied(0x62, 0xD9, 0xFF, if playing { 42 } else { 24 }),
    );
    p.circle_filled(
        rect.center(),
        size * 0.26,
        Color32::from_rgba_unmultiplied(0x62, 0xD9, 0xFF, if playing { 64 } else { 36 }),
    );
    p.rect_stroke(rect, CornerRadius::same(18), border_highlight(), StrokeKind::Inside);
    p.text(
        rect.center(),
        egui::Align2::CENTER_CENTER,
        "♪",
        egui::FontId::proportional(size * 0.44),
        ICE_BLUE,
    );
}

fn draw_mini_eq_bars(ui: &mut egui::Ui) {
    let (rect, _) = ui.allocate_exact_size(Vec2::new(16.0, 12.0), Sense::hover());
    let p = ui.painter_at(rect);
    let heights = [0.45_f32, 0.95, 0.65, 1.0];
    let gap = 2.0;
    let bar_w = ((rect.width() - gap * 3.0) / 4.0).max(2.0);
    for (idx, h_frac) in heights.iter().enumerate() {
        let h = rect.height() * h_frac;
        let x = rect.left() + idx as f32 * (bar_w + gap);
        p.rect_filled(
            Rect::from_min_max(Pos2::new(x, rect.bottom() - h), Pos2::new(x + bar_w, rect.bottom())),
            CornerRadius::same(1),
            ICE_BLUE,
        );
    }
}

fn draw_play_orb(ui: &mut egui::Ui, playing: bool, size: f32) -> egui::Response {
    let (rect, resp) = ui.allocate_exact_size(Vec2::splat(size), Sense::click());
    let p = ui.painter_at(rect);
    let c = rect.center();
    let r = size * 0.5;
    p.circle_filled(
        c,
        r,
        Color32::from_rgba_unmultiplied(0x62, 0xD9, 0xFF, if resp.hovered() { 65 } else { 40 }),
    );
    let inner_r = r - 4.0;
    p.circle_filled(c, inner_r, if resp.hovered() { ICE_GLOW } else { ICE_BLUE });
    p.circle_stroke(
        c,
        inner_r,
        Stroke::new(1.2_f32, Color32::from_rgba_unmultiplied(255, 255, 255, 130)),
    );
    p.text(
        Pos2::new(c.x + if playing { 0.0 } else { 1.5 }, c.y),
        egui::Align2::CENTER_CENTER,
        if playing { "⏸" } else { "▶" },
        egui::FontId::proportional(size * 0.42),
        ON_ICE,
    );
    resp
}

fn draw_glow_seekbar(ui: &mut egui::Ui, pos_secs: &mut f64, dur_secs: f64) -> bool {
    let desired = Vec2::new(ui.available_width().max(120.0), 14.0);
    let (rect, resp) = ui.allocate_exact_size(desired, Sense::click_and_drag());
    let mut changed = false;
    if (resp.clicked() || resp.dragged()) && rect.width() > 1.0 {
        if let Some(pointer) = resp.interact_pointer_pos() {
            let frac = ((pointer.x - rect.left()) / rect.width()).clamp(0.0, 1.0) as f64;
            *pos_secs = frac * dur_secs;
            changed = true;
        }
    }
    let frac = (*pos_secs / dur_secs.max(0.001)).clamp(0.0, 1.0) as f32;
    let p = ui.painter_at(rect);
    let cy = rect.center().y;
    let x_end = rect.left() + rect.width() * frac;

    p.line_segment(
        [Pos2::new(rect.left(), cy), Pos2::new(rect.right(), cy)],
        Stroke::new(3.0_f32, TRACK_INACTIVE),
    );
    if frac > 0.001 {
        p.line_segment(
            [Pos2::new(rect.left(), cy), Pos2::new(x_end, cy)],
            Stroke::new(6.5_f32, Color32::from_rgba_unmultiplied(0x62, 0xD9, 0xFF, 55)),
        );
        p.line_segment(
            [Pos2::new(rect.left(), cy), Pos2::new(x_end, cy)],
            Stroke::new(3.0_f32, ICE_BLUE),
        );
    }
    p.circle_filled(
        Pos2::new(x_end, cy),
        6.5,
        Color32::from_rgba_unmultiplied(0x62, 0xD9, 0xFF, 65),
    );
    p.circle_filled(Pos2::new(x_end, cy), 4.0, ICE_GLOW);
    changed
}

/// Custom luminous vertical EQ fader rail: drag to tune (Shift = 0.1 dB fine), double-click to reset 0 dB.
fn draw_eq_fader(
    ui: &mut egui::Ui,
    value: &mut f32,
    width: f32,
    height: f32,
    enabled: bool,
    focused: bool,
) -> bool {
    let (rect, resp) = ui.allocate_exact_size(Vec2::new(width.max(32.0), height), Sense::click_and_drag());
    let pad_y = 10.0;
    let top = rect.top() + pad_y;
    let bottom = rect.bottom() - pad_y;
    let span = (bottom - top).max(1.0);
    let mut changed = false;

    if resp.double_clicked() {
        *value = 0.0;
        changed = true;
    } else if resp.clicked() || resp.dragged() {
        if let Some(pointer) = resp.interact_pointer_pos() {
            let norm = 1.0 - ((pointer.y - top) / span).clamp(0.0, 1.0);
            let raw = (norm * 24.0 - 12.0).clamp(-12.0, 12.0);
            let fine = ui.input(|i| i.modifiers.shift);
            let snapped = if fine {
                (raw * 10.0).round() / 10.0
            } else {
                (raw * 2.0).round() / 2.0
            };
            let clean = if snapped.abs() < 0.05 { 0.0 } else { snapped };
            if (clean - *value).abs() > 1e-4 {
                *value = clean;
                changed = true;
            }
        }
    }

    let p = ui.painter_at(rect);
    let cx = rect.center().x;
    let zero_y = (top + bottom) * 0.5;
    let thumb_y = top + ((12.0 - value.clamp(-12.0, 12.0)) / 24.0) * span;
    let non_zero = value.abs() >= 0.05;
    let alpha_scale = if enabled { 1.0 } else { 0.45 };

    // Center 0 dB hairline tick
    p.line_segment(
        [Pos2::new(cx - 8.0, zero_y), Pos2::new(cx + 8.0, zero_y)],
        Stroke::new(1.0_f32, Color32::from_white_alpha(65)),
    );

    // Inactive background rail
    p.line_segment(
        [Pos2::new(cx, top), Pos2::new(cx, bottom)],
        Stroke::new(4.0_f32, TRACK_INACTIVE),
    );

    // Luminous vertical bar fill from bottom to thumb (Black Ice Blue equalizer bar style)
    let bar_alpha = ((if non_zero { 185.0 } else { 72.0 }) * alpha_scale) as u8;
    p.line_segment(
        [Pos2::new(cx, thumb_y), Pos2::new(cx, bottom)],
        Stroke::new(4.5_f32, Color32::from_rgba_unmultiplied(0x62, 0xD9, 0xFF, bar_alpha)),
    );

    // Glowing radial halo + bright ice thumb dot
    let halo_alpha = ((if focused || resp.hovered() {
        115.0
    } else if non_zero {
        80.0
    } else {
        42.0
    }) * alpha_scale) as u8;
    p.circle_filled(
        Pos2::new(cx, thumb_y),
        10.5,
        Color32::from_rgba_unmultiplied(0x62, 0xD9, 0xFF, halo_alpha),
    );
    p.circle_filled(
        Pos2::new(cx, thumb_y),
        6.2,
        if enabled { ICE_GLOW } else { MUTED },
    );
    p.circle_filled(
        Pos2::new(cx, thumb_y),
        3.6,
        if enabled { ICE_BLUE } else { CARD_RAISED },
    );

    changed
}

fn draw_eq_curve(
    ui: &mut egui::Ui,
    bands: &[f32; BAND_COUNT],
    view_31: bool,
    eq_enabled: bool,
    preamp_db: f32,
) {
    let desired = Vec2::new(ui.available_width().max(240.0), 132.0);
    let (rect, _) = ui.allocate_exact_size(desired, Sense::hover());
    let painter = ui.painter_at(rect);
    painter.rect_filled(rect, CornerRadius::same(12), PANEL_BG);
    painter.rect_stroke(rect, CornerRadius::same(12), border_glass(), StrokeKind::Inside);

    let pad_l = 32.0;
    let pad_r = 12.0;
    let pad_t = 12.0;
    let pad_b = 20.0;
    let inner = Rect::from_min_max(
        Pos2::new(rect.left() + pad_l, rect.top() + pad_t),
        Pos2::new(rect.right() - pad_r, rect.bottom() - pad_b),
    );

    // Horizontal grid lines + dB axis labels
    for (i, label) in [(0, "+12"), (1, ""), (2, "0"), (3, ""), (4, "-12")] {
        let y = inner.top() + inner.height() * (i as f32 / 4.0);
        let is_zero = i == 2;
        painter.line_segment(
            [Pos2::new(inner.left(), y), Pos2::new(inner.right(), y)],
            Stroke::new(
                1.0_f32,
                if is_zero {
                    Color32::from_rgba_unmultiplied(0x62, 0xD9, 0xFF, 60)
                } else {
                    Color32::from_white_alpha(18)
                },
            ),
        );
        if !label.is_empty() {
            painter.text(
                Pos2::new(inner.left() - 6.0, y),
                egui::Align2::RIGHT_CENTER,
                label,
                egui::FontId::proportional(9.5),
                if is_zero { Color32::WHITE } else { MUTED },
            );
        }
    }

    // Frequency ticks along bottom
    let freq_ticks = ["20", "62", "250", "1k", "4k", "16k Hz"];
    for (idx, tick) in freq_ticks.iter().enumerate() {
        let frac = idx as f32 / (freq_ticks.len() - 1) as f32;
        let x = inner.left() + inner.width() * frac;
        if idx > 0 && idx + 1 < freq_ticks.len() {
            painter.line_segment(
                [Pos2::new(x, inner.top()), Pos2::new(x, inner.bottom())],
                Stroke::new(1.0_f32, Color32::from_white_alpha(14)),
            );
        }
        painter.text(
            Pos2::new(x, inner.bottom() + 10.0),
            egui::Align2::CENTER_CENTER,
            *tick,
            egui::FontId::proportional(9.5),
            MUTED,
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

    let mut peak_pt = Pos2::new(inner.center().x, inner.center().y);
    let mut peak_abs = 0.0_f32;
    let pts: Vec<Pos2> = values
        .iter()
        .enumerate()
        .map(|(i, &db)| {
            let total_db = if eq_enabled { db + preamp_db } else { 0.0 };
            let x = inner.left() + inner.width() * (i as f32 / (values.len() - 1) as f32);
            let norm = total_db.clamp(-12.0, 12.0) / 12.0;
            let y = inner.center().y - norm * (inner.height() * 0.5);
            let pt = Pos2::new(x, y);
            if total_db.abs() > peak_abs {
                peak_abs = total_db.abs();
                peak_pt = pt;
            }
            pt
        })
        .collect();

    // Vertical luminous ice-blue gradient area fill under curve using hardware egui Mesh
    let mut mesh = egui::epaint::Mesh::default();
    let top_color = Color32::from_rgba_unmultiplied(0x62, 0xD9, 0xFF, if eq_enabled { 72 } else { 26 });
    let bot_color = Color32::from_rgba_unmultiplied(0x62, 0xD9, 0xFF, 4);
    for w in pts.windows(2) {
        let p0 = w[0];
        let p1 = w[1];
        let b0 = Pos2::new(p0.x, inner.bottom());
        let b1 = Pos2::new(p1.x, inner.bottom());
        let base = mesh.vertices.len() as u32;
        mesh.colored_vertex(p0, top_color);
        mesh.colored_vertex(p1, top_color);
        mesh.colored_vertex(b1, bot_color);
        mesh.colored_vertex(b0, bot_color);
        mesh.add_triangle(base, base + 1, base + 2);
        mesh.add_triangle(base, base + 2, base + 3);
    }
    painter.add(egui::Shape::mesh(mesh));

    // Soft outer neon glow + crisp ice-white core stroke
    painter.add(egui::Shape::line(
        pts.clone(),
        Stroke::new(
            6.5_f32,
            Color32::from_rgba_unmultiplied(0x62, 0xD9, 0xFF, if eq_enabled { 68 } else { 28 }),
        ),
    ));
    painter.add(egui::Shape::line(
        pts,
        Stroke::new(2.4_f32, if eq_enabled { ICE_GLOW } else { MUTED }),
    ));

    if eq_enabled && peak_abs > 0.25 {
        painter.circle_filled(
            peak_pt,
            8.0,
            Color32::from_rgba_unmultiplied(0x62, 0xD9, 0xFF, 75),
        );
        painter.circle_filled(peak_pt, 3.2, Color32::WHITE);
    }
}

fn draw_visualizer(
    ui: &mut egui::Ui,
    mode: VisualizerMode,
    samples: &[f32; VIS_SAMPLES],
    smoothed_bars: &mut [f32; VIS_BARS],
) {
    let desired = Vec2::new(ui.available_width().max(200.0), 92.0);
    let (rect, _) = ui.allocate_exact_size(desired, Sense::hover());
    let painter = ui.painter_at(rect);
    painter.rect_filled(rect, CornerRadius::same(10), PANEL_BG);
    painter.rect_stroke(rect, CornerRadius::same(10), border_glass(), StrokeKind::Inside);

    let pad = 8.0;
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
            painter.add(egui::Shape::line(
                pts.clone(),
                Stroke::new(5.0_f32, Color32::from_rgba_unmultiplied(0x62, 0xD9, 0xFF, 55)),
            ));
            painter.add(egui::Shape::line(pts, Stroke::new(1.9_f32, ICE_GLOW)));
        }
        VisualizerMode::Spectrum => {
            let mut target = [0.0_f32; VIS_BARS];
            compute_spectrum_bars(samples, &mut target);
            let gap = 3.5;
            let bar_w =
                ((inner.width() - gap * (VIS_BARS - 1) as f32) / VIS_BARS as f32).max(2.5);
            for i in 0..VIS_BARS {
                let v = if target[i] > smoothed_bars[i] {
                    target[i]
                } else {
                    smoothed_bars[i] * 0.82 + target[i] * 0.18
                };
                smoothed_bars[i] = v;
                let h = (v * inner.height()).max(3.0);
                let x = inner.left() + i as f32 * (bar_w + gap);
                let bar = Rect::from_min_max(
                    Pos2::new(x, inner.bottom() - h),
                    Pos2::new(x + bar_w, inner.bottom()),
                );
                let alpha = (115.0 + v * 140.0).clamp(0.0, 255.0) as u8;
                painter.rect_filled(
                    bar,
                    CornerRadius::same(3),
                    Color32::from_rgba_unmultiplied(0x62, 0xD9, 0xFF, alpha),
                );
                // Bright ice cap on top of active bars
                if h > 6.0 {
                    painter.rect_filled(
                        Rect::from_min_max(
                            Pos2::new(x, inner.bottom() - h),
                            Pos2::new(x + bar_w, inner.bottom() - h + 2.5),
                        ),
                        CornerRadius::same(2),
                        ICE_GLOW,
                    );
                }
            }
        }
    }
}

fn fmt_time(secs: f64) -> String {
    let s = secs.max(0.0).floor() as u64;
    format!("{:02}:{:02}", s / 60, s % 60)
}
