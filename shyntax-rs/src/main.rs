#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

mod audio;
mod dsp;
mod lan_remote;
mod lyrics;
mod os_integration;
mod playlist;
mod qr;
mod settings;
mod stretch;
#[cfg(windows)]
mod wasapi_exclusive;

use audio::{
    compute_spectrum_bars, is_supported_audio, scan_folder, track_from_path, Player, Track,
    VIS_SAMPLES,
};
use dsp::{
    combined_response_db_curve, compute_safe_preamp_db, expand_10_to_31, export_graphic_eq,
    export_parametric_eq, export_preset_bundle_json, export_profile_json,
    import_preset_bundle_json, parse_db_input, parse_graphic_eq, parse_parametric_eq, DspParams,
    PeqBand, BAND_COUNT, EQ_LABELS, PEQ_MAX_BANDS, PRESETS, TEN_BAND_INDICES, TEN_BAND_LABELS,
};
use eframe::egui::{
    self, Align, Color32, CornerRadius, Layout, Pos2, Rect, RichText, ScrollArea, Sense, Slider,
    Stroke, StrokeKind, Vec2,
};
use lan_remote::{LanRemoteServer, RemoteCommand, RemoteSnapshot};
use lyrics::LyricLine;
use os_integration::{OsBridge, OsEvent, SingleInstanceServer};
use settings::{sanitize_preset_name, AppSettings};
use std::collections::BTreeMap;
use std::path::PathBuf;
use std::time::{Duration, Instant};

const VIS_BARS: usize = 36;

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
enum VisualizerMode {
    Off,
    Waveform,
    Spectrum,
}

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
enum DesktopTab {
    Player,
    Equalizer,
    Settings,
}

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
enum NumericEditTarget {
    Band(usize),
    Preamp,
}

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
enum LibraryFilter {
    All,
    Favorites,
    Folders,
    Queue,
    Recent,
    MostPlayed,
    Playlists,
}

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
enum LibrarySort {
    TitleAsc,
    TitleDesc,
    Format,
    Folder,
}

impl LibrarySort {
    fn label(self) -> &'static str {
        match self {
            Self::TitleAsc => "A–Z",
            Self::TitleDesc => "Z–A",
            Self::Format => "Format",
            Self::Folder => "Folder",
        }
    }

    fn next(self) -> Self {
        match self {
            Self::TitleAsc => Self::TitleDesc,
            Self::TitleDesc => Self::Format,
            Self::Format => Self::Folder,
            Self::Folder => Self::TitleAsc,
        }
    }
}

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
enum EqCompareSlot {
    A,
    B,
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
    let cli_paths: Vec<PathBuf> = std::env::args_os()
        .skip(1)
        .map(PathBuf::from)
        .filter(|p| !p.as_os_str().is_empty())
        .collect();
    // Single-instance check: if an instance is already running, forward CLI paths (or RAISE) and exit.
    if os_integration::try_forward_args_to_existing(&cli_paths) {
        return Ok(());
    }

    let icon = egui::IconData {
        rgba: os_integration::build_app_icon_rgba(64),
        width: 64,
        height: 64,
    };
    let options = eframe::NativeOptions {
        viewport: egui::ViewportBuilder::default()
            .with_inner_size([1240.0, 780.0])
            .with_min_inner_size([860.0, 580.0])
            .with_icon(icon)
            .with_title("SHYNTAX AUDIO"),
        ..Default::default()
    };
    eframe::run_native(
        "SHYNTAX AUDIO",
        options,
        Box::new(move |cc| {
            apply_theme(&cc.egui_ctx);
            Ok(Box::new(ShyntaxApp::new_with_cc(cc, cli_paths)))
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
    mini_mode: bool,
    folder_input: String,
    search: String,
    tracks: Vec<Track>,
    current_index: Option<usize>,
    status: String,
    volume: f32,
    speed: f32,
    pitch_semitones: f32,
    replay_gain_mode: u8,
    crossfade_secs: f32,
    dsp: DspParams,
    band_view_31: bool,
    auto_preamp_guard: bool,
    selected_preset: String,
    custom_presets: Vec<(String, [f32; BAND_COUNT])>,
    custom_preset_name: String,
    vis_mode: VisualizerMode,
    vis_bars: [f32; VIS_BARS],
    vis_peaks: [f32; VIS_BARS],
    vu_l: f32,
    vu_r: f32,
    clip_hold_until: Option<Instant>,
    cover_tex: Option<egui::TextureHandle>,
    cover_track_path: Option<PathBuf>,
    pre_mute_volume: f32,
    lyrics_source: Option<String>,
    lyrics_lines: Vec<LyricLine>,
    lyrics_offset_secs: f64,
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
    recent_paths: Vec<String>,
    play_counts: Vec<(String, u32)>,
    named_playlists: Vec<String>,
    new_playlist_name: String,
    library_filter: LibraryFilter,
    library_sort: LibrarySort,
    selected_folder: Option<String>,
    queue: Vec<usize>,
    ab_a: Option<f64>,
    ab_b: Option<f64>,
    sleep_deadline: Option<Instant>,
    sleep_minutes: u32,
    last_window_title: String,
    // Per-bar numeric keyboard typing state for Equalizer
    numeric_edit_target: Option<NumericEditTarget>,
    numeric_edit_buffer: String,
    numeric_edit_just_opened: bool,
    focused_eq_band: usize,
    // Live A/B EQ comparison, Parametric EQ editor, & AutoEQ/JSON Profile I/O
    eq_slot: EqCompareSlot,
    eq_slot_a: ([f32; BAND_COUNT], f32),
    eq_slot_b: ([f32; BAND_COUNT], f32),
    show_peq_editor: bool,
    show_graphic_eq_io: bool,
    graphic_eq_text: String,
    // Windows OS integration, Single-Instance IPC, Gapless pre-decode, & LAN Remote Control server
    minimize_to_tray: bool,
    allow_close: bool,
    lan_remote_enabled: bool,
    lan_remote_port: u16,
    lan_remote: Option<LanRemoteServer>,
    single_instance: Option<SingleInstanceServer>,
    predecoded_for_path: Option<PathBuf>,
    os_bridge: OsBridge,
}

impl ShyntaxApp {
    fn new_with_cc(cc: &eframe::CreationContext<'_>, cli_paths: Vec<PathBuf>) -> Self {
        let os_bridge = OsBridge::new(cc);
        let mut app = Self::build(os_bridge);
        app.single_instance = SingleInstanceServer::start();
        if !cli_paths.is_empty() {
            app.open_paths_or_playlists(cli_paths);
        }
        app
    }

    fn build(os_bridge: OsBridge) -> Self {
        let loaded = settings::load();
        let output_devices = audio::list_output_devices();
        let player = Player::new();
        player.set_volume(loaded.volume);
        player.set_speed(loaded.speed);
        player.set_pitch_semitones(loaded.pitch_semitones);
        player.set_replay_gain_mode(loaded.replay_gain_mode);
        player.set_crossfade_secs(loaded.crossfade_secs);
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

        let mut lan_remote = None;
        let mut lan_remote_enabled = loaded.lan_remote_enabled;
        if lan_remote_enabled {
            match LanRemoteServer::start(loaded.lan_remote_port) {
                Ok(srv) => lan_remote = Some(srv),
                Err(_) => lan_remote_enabled = false,
            }
        }

        let named_playlists = playlist::list_named_playlists_in(&playlist::playlists_dir());

        let status = match (bp_err.or(dev_err), &player.output_error) {
            (Some(err), _) => format!("Audio setup warning: {err}"),
            (None, Some(err)) => format!("Audio output unavailable: {err}"),
            (None, None) if !tracks.is_empty() => format!("{} lagu siap diputar", tracks.len()),
            (None, None) => "Pilih folder musik lalu klik Pindai".to_string(),
        };

        let pre_mute_volume = loaded.volume.max(0.5);
        let init_slot = (loaded.dsp.bands_db, loaded.dsp.preamp_db);
        let graphic_eq_text = export_graphic_eq(&loaded.dsp.bands_db);
        Self {
            player,
            active_tab: DesktopTab::Player,
            mini_mode: false,
            folder_input: loaded.folder,
            search: String::new(),
            tracks,
            current_index: None,
            status,
            volume: loaded.volume,
            speed: loaded.speed,
            pitch_semitones: loaded.pitch_semitones,
            replay_gain_mode: loaded.replay_gain_mode,
            crossfade_secs: loaded.crossfade_secs,
            dsp: loaded.dsp,
            band_view_31: loaded.band_view_31,
            auto_preamp_guard: loaded.auto_preamp_guard,
            selected_preset: loaded.selected_preset,
            custom_presets: loaded.custom_presets,
            custom_preset_name: String::new(),
            vis_mode: VisualizerMode::Spectrum,
            vis_bars: [0.0; VIS_BARS],
            vis_peaks: [0.0; VIS_BARS],
            vu_l: 0.0,
            vu_r: 0.0,
            clip_hold_until: None,
            cover_tex: None,
            cover_track_path: None,
            pre_mute_volume,
            lyrics_source: None,
            lyrics_lines: Vec::new(),
            lyrics_offset_secs: 0.0,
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
            recent_paths: loaded.recent_paths,
            play_counts: loaded.play_counts,
            named_playlists,
            new_playlist_name: String::new(),
            library_filter: LibraryFilter::All,
            library_sort: LibrarySort::TitleAsc,
            selected_folder: None,
            queue: Vec::new(),
            ab_a: None,
            ab_b: None,
            sleep_deadline: None,
            sleep_minutes: 0,
            last_window_title: "SHYNTAX AUDIO".to_string(),
            numeric_edit_target: None,
            numeric_edit_buffer: String::new(),
            numeric_edit_just_opened: false,
            focused_eq_band: 0,
            eq_slot: EqCompareSlot::A,
            eq_slot_a: init_slot,
            eq_slot_b: ([0.0; BAND_COUNT], 0.0),
            show_peq_editor: false,
            show_graphic_eq_io: false,
            graphic_eq_text,
            minimize_to_tray: loaded.minimize_to_tray,
            allow_close: false,
            lan_remote_enabled,
            lan_remote_port: loaded.lan_remote_port,
            lan_remote,
            single_instance: None,
            predecoded_for_path: None,
            os_bridge,
        }
    }

    fn persist_settings(&self) {
        let s = AppSettings {
            folder: self.folder_input.clone(),
            volume: self.volume,
            speed: self.speed,
            pitch_semitones: self.pitch_semitones,
            band_view_31: self.band_view_31,
            auto_preamp_guard: self.auto_preamp_guard,
            bit_perfect: self.bit_perfect,
            output_device: self.output_device.clone(),
            shuffle: self.shuffle,
            repeat_mode: self.repeat_mode,
            replay_gain_mode: self.replay_gain_mode,
            crossfade_secs: self.crossfade_secs,
            minimize_to_tray: self.minimize_to_tray,
            lan_remote_enabled: self.lan_remote_enabled,
            lan_remote_port: self.lan_remote_port,
            favorites: self.favorites.clone(),
            recent_paths: self.recent_paths.clone(),
            play_counts: self.play_counts.clone(),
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
        self.queue.clear();
        self.selected_folder = None;
        self.cover_tex = None;
        self.cover_track_path = None;
        self.status = format!("Ditemukan {} lagu audio", self.tracks.len());
        self.persist_settings();
    }

    fn open_paths_or_playlists(&mut self, paths: Vec<PathBuf>) {
        let mut first_new: Option<usize> = None;
        let mut added = 0usize;
        for path in paths {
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
                self.tracks.push(track_from_path(path));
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
                self.status = format!("Menambahkan {added} lagu audio");
            }
        }
    }

    fn load_playlist_file(&mut self, path: &std::path::Path) {
        match playlist::load_m3u(path) {
            Ok(paths) => {
                let mut loaded_tracks = Vec::new();
                for p in paths {
                    if !is_supported_audio(&p) {
                        continue;
                    }
                    loaded_tracks.push(track_from_path(p));
                }
                if loaded_tracks.is_empty() {
                    self.status = format!("Playlist kosong: {}", path.display());
                    return;
                }
                let count = loaded_tracks.len();
                self.tracks = loaded_tracks;
                self.current_index = None;
                self.queue.clear();
                self.selected_folder = None;
                self.cover_tex = None;
                self.cover_track_path = None;
                self.ab_a = None;
                self.ab_b = None;
                self.status = format!("Memuat {count} lagu dari playlist");
            }
            Err(err) => {
                self.status = err;
            }
        }
    }

    fn record_track_played(&mut self, path_key: &str) {
        self.recent_paths.retain(|p| p != path_key);
        self.recent_paths.insert(0, path_key.to_string());
        self.recent_paths.truncate(40);
        if let Some(entry) = self.play_counts.iter_mut().find(|(p, _)| p == path_key) {
            entry.1 = entry.1.saturating_add(1);
        } else {
            self.play_counts.push((path_key.to_string(), 1));
        }
    }

    fn play_count_for(&self, path_key: &str) -> u32 {
        self.play_counts
            .iter()
            .find(|(p, _)| p == path_key)
            .map(|(_, c)| *c)
            .unwrap_or(0)
    }

    fn sync_cover_texture(&mut self, ctx: &egui::Context) {
        let cur_path = self
            .current_index
            .and_then(|i| self.tracks.get(i))
            .map(|t| t.path.clone());
        if cur_path == self.cover_track_path {
            return;
        }
        self.cover_track_path = cur_path;
        self.cover_tex = None;
        let Some(bytes) = self.player.current_artwork() else {
            return;
        };
        if let Some(color_image) = decode_cover_image(&bytes, 256) {
            self.cover_tex = Some(ctx.load_texture(
                "current_album_cover",
                color_image,
                egui::TextureOptions::LINEAR,
            ));
        }
    }

    fn folder_counts(&self) -> Vec<(String, usize)> {
        let mut counts: BTreeMap<String, usize> = BTreeMap::new();
        for t in &self.tracks {
            *counts.entry(t.folder.clone()).or_insert(0) += 1;
        }
        counts.into_iter().collect()
    }

    fn filtered_track_indices(&self) -> Vec<usize> {
        let needle = self.search.trim().to_lowercase();
        let matches_search = |t: &Track| -> bool {
            needle.is_empty()
                || t.title.to_lowercase().contains(&needle)
                || t.ext.to_lowercase().contains(&needle)
                || t.folder.to_lowercase().contains(&needle)
        };

        let mut indices: Vec<usize> = match self.library_filter {
            LibraryFilter::Queue => self
                .queue
                .iter()
                .copied()
                .filter(|&idx| idx < self.tracks.len() && matches_search(&self.tracks[idx]))
                .collect(),
            LibraryFilter::Recent => self
                .recent_paths
                .iter()
                .filter_map(|p| {
                    self.tracks
                        .iter()
                        .position(|t| t.path.to_string_lossy() == p.as_str())
                })
                .filter(|&idx| matches_search(&self.tracks[idx]))
                .collect(),
            LibraryFilter::MostPlayed => {
                let mut pairs: Vec<(usize, u32)> = self
                    .tracks
                    .iter()
                    .enumerate()
                    .filter_map(|(i, t)| {
                        let c = self.play_count_for(&t.path.to_string_lossy());
                        if c > 0 && matches_search(t) {
                            Some((i, c))
                        } else {
                            None
                        }
                    })
                    .collect();
                pairs.sort_by(|a, b| {
                    b.1.cmp(&a.1).then_with(|| {
                        self.tracks[a.0]
                            .title
                            .to_lowercase()
                            .cmp(&self.tracks[b.0].title.to_lowercase())
                    })
                });
                pairs.into_iter().map(|(i, _)| i).collect()
            }
            LibraryFilter::Playlists => Vec::new(),
            _ => self
                .tracks
                .iter()
                .enumerate()
                .filter(|(_, track)| {
                    if self.library_filter == LibraryFilter::Favorites {
                        let path_key = track.path.to_string_lossy();
                        if !self.favorites.iter().any(|f| f == path_key.as_ref()) {
                            return false;
                        }
                    }
                    if self.library_filter == LibraryFilter::Folders {
                        if let Some(sel) = &self.selected_folder {
                            if &track.folder != sel {
                                return false;
                            }
                        }
                    }
                    matches_search(track)
                })
                .map(|(i, _)| i)
                .collect(),
        };

        // Preserve explicit order for Queue, Recent, and MostPlayed; sort others.
        if matches!(
            self.library_filter,
            LibraryFilter::All | LibraryFilter::Favorites | LibraryFilter::Folders
        ) {
            indices.sort_by(|&a, &b| {
                let ta = &self.tracks[a];
                let tb = &self.tracks[b];
                match self.library_sort {
                    LibrarySort::TitleAsc => ta.title.to_lowercase().cmp(&tb.title.to_lowercase()),
                    LibrarySort::TitleDesc => tb.title.to_lowercase().cmp(&ta.title.to_lowercase()),
                    LibrarySort::Format => ta
                        .ext
                        .cmp(&tb.ext)
                        .then_with(|| ta.title.to_lowercase().cmp(&tb.title.to_lowercase())),
                    LibrarySort::Folder => ta
                        .folder
                        .to_lowercase()
                        .cmp(&tb.folder.to_lowercase())
                        .then_with(|| ta.title.to_lowercase().cmp(&tb.title.to_lowercase())),
                }
            });
        }
        indices
    }

    fn enqueue_track(&mut self, idx: usize) {
        if idx >= self.tracks.len() {
            return;
        }
        self.queue.push(idx);
        let title = self.tracks[idx].title.clone();
        self.status = format!("Ditambahkan ke antrean ({}): {}", self.queue.len(), title);
    }

    fn remove_from_queue(&mut self, qpos: usize) {
        if qpos < self.queue.len() {
            self.queue.remove(qpos);
        }
    }

    fn move_queue_item(&mut self, qpos: usize, delta: isize) {
        if qpos >= self.queue.len() {
            return;
        }
        let target = qpos as isize + delta;
        if target >= 0 && (target as usize) < self.queue.len() {
            self.queue.swap(qpos, target as usize);
        }
    }

    fn clear_queue(&mut self) {
        self.queue.clear();
        self.status = "Antrean dikosongkan".to_string();
    }

    fn switch_eq_slot(&mut self, target: EqCompareSlot) -> bool {
        if self.eq_slot == target {
            return false;
        }
        match self.eq_slot {
            EqCompareSlot::A => self.eq_slot_a = (self.dsp.bands_db, self.dsp.preamp_db),
            EqCompareSlot::B => self.eq_slot_b = (self.dsp.bands_db, self.dsp.preamp_db),
        }
        self.eq_slot = target;
        let (bands, preamp) = match target {
            EqCompareSlot::A => self.eq_slot_a,
            EqCompareSlot::B => self.eq_slot_b,
        };
        self.dsp.bands_db = bands;
        self.dsp.preamp_db = preamp;
        self.numeric_edit_target = None;
        self.sync_dsp();
        true
    }

    fn copy_eq_slot_to_other(&mut self) {
        let cur = (self.dsp.bands_db, self.dsp.preamp_db);
        match self.eq_slot {
            EqCompareSlot::A => {
                self.eq_slot_a = cur;
                self.eq_slot_b = cur;
                self.status = "Disalin: Profil EQ A → B".to_string();
            }
            EqCompareSlot::B => {
                self.eq_slot_b = cur;
                self.eq_slot_a = cur;
                self.status = "Disalin: Profil EQ B → A".to_string();
            }
        }
    }

    /// Unified smart importer: auto-detects `.shyntax-preset` multi-preset bundles, Shyntax JSON Profile, AutoEQ ParametricEQ, or GraphicEQ.
    fn apply_graphic_eq_import(&mut self) -> Result<(), String> {
        let raw = self.graphic_eq_text.trim();
        if raw.starts_with('{') {
            let list = import_preset_bundle_json(raw)?;
            if list.len() > 1 {
                for (pname, pparams) in &list {
                    let clean = settings::sanitize_preset_name(pname);
                    if !clean.is_empty() {
                        if let Some(existing) = self
                            .custom_presets
                            .iter_mut()
                            .find(|(n, _)| n.eq_ignore_ascii_case(&clean))
                        {
                            existing.1 = pparams.bands_db;
                        } else {
                            self.custom_presets.push((clean, pparams.bands_db));
                        }
                    }
                }
                let (first_name, first_dsp) = list[0].clone();
                self.dsp = first_dsp;
                self.selected_preset = first_name;
                self.numeric_edit_target = None;
                self.sync_dsp();
                self.status = format!(
                    "Bundel .shyntax-preset ({} profil, SHA-256 terverifikasi) diimpor",
                    list.len()
                );
                return Ok(());
            }
            let (name, imported) = list.into_iter().next().unwrap();
            self.dsp = imported;
            self.selected_preset = name.clone();
            self.numeric_edit_target = None;
            self.sync_dsp();
            self.status = format!("Profil JSON '{name}' diterapkan (Android ↔ Windows)");
            return Ok(());
        }
        if let Some((preamp, peq_bands)) = parse_parametric_eq(raw) {
            if let Some(p) = preamp {
                self.dsp.preamp_db = p;
            }
            if !peq_bands.is_empty() {
                self.dsp.peq_bands = peq_bands;
                self.dsp.peq_enabled = true;
                self.show_peq_editor = true;
            }
            self.dsp.eq_enabled = true;
            self.selected_preset = "AutoEQ PEQ".to_string();
            self.numeric_edit_target = None;
            self.sync_dsp();
            self.status = format!(
                "Profil ParametricEQ AutoEQ diterapkan ({} filter)",
                self.dsp.peq_bands.len()
            );
            return Ok(());
        }
        let Some(bands) = parse_graphic_eq(raw) else {
            return Err(
                "Format tidak dikenali. Gunakan GraphicEQ, ParametricEQ AutoEQ, atau JSON Profil Shyntax."
                    .to_string(),
            );
        };
        self.dsp.bands_db = bands;
        self.dsp.eq_enabled = true;
        self.selected_preset = "AutoEQ".to_string();
        self.numeric_edit_target = None;
        self.sync_dsp();
        self.status = "Profil AutoEQ / GraphicEQ diterapkan ke 31 band".to_string();
        Ok(())
    }

    fn apply_preset_by_name(&mut self, name: &str) -> bool {
        if let Some((pname, curve)) = PRESETS.iter().find(|(n, _)| n.eq_ignore_ascii_case(name)) {
            self.dsp.bands_db = expand_10_to_31(curve);
            self.selected_preset = (*pname).to_string();
            self.numeric_edit_target = None;
            self.sync_dsp();
            self.status = format!("Preset EQ: {pname}");
            return true;
        }
        if let Some((cname, bands)) = self
            .custom_presets
            .iter()
            .find(|(n, _)| n.eq_ignore_ascii_case(name))
            .cloned()
        {
            self.dsp.bands_db = bands;
            self.selected_preset = cname.clone();
            self.numeric_edit_target = None;
            self.sync_dsp();
            self.status = format!("Preset EQ: {cname}");
            return true;
        }
        false
    }

    fn toggle_lan_remote(&mut self, enable: bool) {
        if enable {
            match LanRemoteServer::start(self.lan_remote_port) {
                Ok(srv) => {
                    let url = srv.local_url.clone();
                    self.lan_remote = Some(srv);
                    self.lan_remote_enabled = true;
                    self.status = format!("Remote LAN aktif di {url}");
                }
                Err(err) => {
                    self.lan_remote = None;
                    self.lan_remote_enabled = false;
                    self.status = err;
                }
            }
        } else {
            self.lan_remote = None;
            self.lan_remote_enabled = false;
            self.status = "Remote Control LAN dimatikan".to_string();
        }
        self.persist_settings();
    }

    fn apply_remote_command(&mut self, cmd: RemoteCommand) {
        match cmd {
            RemoteCommand::TogglePlay => self.toggle_play(),
            RemoteCommand::Next => self.play_next(),
            RemoteCommand::Prev => self.play_prev(),
            RemoteCommand::SetVolume(v) => {
                self.volume = v.clamp(0.0, 1.0);
                self.player.set_volume(self.volume);
            }
            RemoteCommand::Seek(s) => {
                if self.current_index.is_some() {
                    self.player.seek_secs(s);
                }
            }
            RemoteCommand::SelectPreset(name) => {
                if self.apply_preset_by_name(&name) {
                    self.persist_settings();
                }
            }
            RemoteCommand::ToggleEq => {
                self.dsp.eq_enabled = !self.dsp.eq_enabled;
                self.sync_dsp();
                self.persist_settings();
            }
        }
    }

    fn apply_os_event(&mut self, ctx: &egui::Context, ev: OsEvent) {
        match ev {
            OsEvent::TogglePlay => self.toggle_play(),
            OsEvent::Play => {
                if self.current_index.is_none() && !self.tracks.is_empty() {
                    self.play_index(0);
                } else {
                    self.player.set_playing(true);
                }
            }
            OsEvent::Pause => self.player.set_playing(false),
            OsEvent::Stop => {
                self.player.set_playing(false);
                self.player.seek_secs(0.0);
            }
            OsEvent::Next => self.play_next(),
            OsEvent::Prev => self.play_prev(),
            OsEvent::ToggleMute => {
                if self.volume > 0.001 {
                    self.pre_mute_volume = self.volume;
                    self.volume = 0.0;
                } else {
                    self.volume = self.pre_mute_volume.max(0.5);
                }
                self.player.set_volume(self.volume);
            }
            OsEvent::ShowWindow => {
                ctx.send_viewport_cmd(egui::ViewportCommand::Visible(true));
                ctx.send_viewport_cmd(egui::ViewportCommand::Minimized(false));
                ctx.send_viewport_cmd(egui::ViewportCommand::Focus);
            }
            OsEvent::Quit => {
                self.allow_close = true;
                self.persist_settings();
                ctx.send_viewport_cmd(egui::ViewportCommand::Close);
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
                self.cover_track_path = None; // Force cover reload on next frame
                self.player.set_volume(self.volume);
                self.player.set_speed(self.speed);
                self.player.set_pitch_semitones(self.pitch_semitones);
                self.player.set_replay_gain_mode(self.replay_gain_mode);
                self.player.set_crossfade_secs(self.crossfade_secs);
                self.player.set_dsp(self.dsp.clone());
                let path_key = track.path.to_string_lossy().into_owned();
                self.record_track_played(&path_key);
                self.persist_settings();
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
                self.lyrics_offset_secs = 0.0;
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

    fn pop_next_index(&mut self) -> Option<usize> {
        while let Some(queued) = self.queue.first().copied() {
            self.queue.remove(0);
            if queued < self.tracks.len() {
                return Some(queued);
            }
        }
        self.pick_next_index()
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

    /// Deterministically peeks the upcoming track for background 0 ms gapless pre-decode.
    fn peek_deterministic_next_index(&self) -> Option<usize> {
        for &queued in &self.queue {
            if queued < self.tracks.len() {
                return Some(queued);
            }
        }
        if self.shuffle || self.repeat_mode == 2 {
            return None;
        }
        let len = self.tracks.len();
        match self.current_index {
            Some(i) if i + 1 < len => Some(i + 1),
            Some(_) if self.repeat_mode == 1 && len > 1 => Some(0),
            _ => None,
        }
    }

    /// Save a user-selected image as sidecar `cover.<ext>` beside the current track and reload artwork.
    fn replace_cover_art_from_path(&mut self, img_path: &std::path::Path) {
        let Some(track_path) = self
            .current_index
            .and_then(|i| self.tracks.get(i))
            .map(|t| t.path.clone())
        else {
            return;
        };
        let Ok(bytes) = std::fs::read(img_path) else {
            self.status = "Gagal membaca file gambar cover.".to_string();
            return;
        };
        let ext = img_path
            .extension()
            .and_then(|e| e.to_str())
            .map(|s| s.to_ascii_lowercase())
            .filter(|s| matches!(s.as_str(), "jpg" | "jpeg" | "png" | "webp"))
            .unwrap_or_else(|| "jpg".to_string());
        if let Some(parent) = track_path.parent() {
            let dest = parent.join(format!("cover.{ext}"));
            if let Err(err) = std::fs::write(&dest, &bytes) {
                self.status = format!("Cover dimuat sementara (gagal simpan ke folder): {err}");
            } else {
                self.status = format!("Cover album disimpan ke {}", dest.display());
            }
        }
        self.player
            .set_current_artwork(Some(std::sync::Arc::from(bytes)));
        self.cover_track_path = None; // Force immediate texture refresh on next frame
    }

    fn apply_restored_settings(&mut self, restored: AppSettings, pl_count: usize) {
        self.folder_input = restored.folder;
        self.volume = restored.volume;
        self.speed = restored.speed;
        self.pitch_semitones = restored.pitch_semitones;
        self.band_view_31 = restored.band_view_31;
        self.auto_preamp_guard = restored.auto_preamp_guard;
        self.shuffle = restored.shuffle;
        self.repeat_mode = restored.repeat_mode;
        self.replay_gain_mode = restored.replay_gain_mode;
        self.crossfade_secs = restored.crossfade_secs;
        self.minimize_to_tray = restored.minimize_to_tray;
        self.favorites = restored.favorites;
        self.recent_paths = restored.recent_paths;
        self.play_counts = restored.play_counts;
        self.selected_preset = restored.selected_preset;
        self.dsp = restored.dsp;
        self.custom_presets = restored.custom_presets;

        self.player.set_volume(self.volume);
        self.player.set_speed(self.speed);
        self.player.set_pitch_semitones(self.pitch_semitones);
        self.player.set_replay_gain_mode(self.replay_gain_mode);
        self.player.set_crossfade_secs(self.crossfade_secs);
        self.sync_dsp();
        self.named_playlists = playlist::list_named_playlists_in(&playlist::playlists_dir());
        self.persist_settings();
        self.status = format!(
            "Backup dipulihkan (konfigurasi, preset EQ, & {} playlist)",
            pl_count
        );
    }

    fn play_next(&mut self) {
        if let Some(next) = self.pop_next_index() {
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
        if let Some(next) = self.pop_next_index() {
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
                self.tracks.push(track_from_path(path));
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
                                    .stroke(Stroke::NONE)
                                    .corner_radius(CornerRadius::same(9))
                                    .min_size(Vec2::new(88.0, 28.0));
                                    if ui.add(btn).clicked() {
                                        self.active_tab = tab;
                                    }
                                }
                            });
                        });

                    ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                        // Compact Mini-Player sidebar toggle
                        let mini_btn = egui::Button::new(
                            RichText::new(if self.mini_mode { "◧ Penuh" } else { "▣ Mini" })
                                .size(11.0)
                                .strong()
                                .color(if self.mini_mode { ON_ICE } else { ICE_BLUE }),
                        )
                        .fill(if self.mini_mode { ICE_BLUE } else { CARD_BG })
                        .stroke(if self.mini_mode {
                            Stroke::NONE
                        } else {
                            border_glass()
                        })
                        .corner_radius(CornerRadius::same(99));
                        if ui
                            .add(mini_btn)
                            .on_hover_text("Sembunyikan/tampilkan sidebar Pustaka untuk mode fokus")
                            .clicked()
                        {
                            self.mini_mode = !self.mini_mode;
                        }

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
                        ui.add(
                            egui::Label::new(
                                RichText::new(&self.status).color(MUTED).size(11.5),
                            )
                            .truncate(),
                        );
                    });
                });
            });
    }

    fn render_library_sidebar(&mut self, ctx: &egui::Context) {
        if self.mini_mode {
            return;
        }
        egui::SidePanel::left("library")
            .default_width(325.0)
            .min_width(265.0)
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
                                "{} lagu • {} favorit • {} antrean",
                                self.tracks.len(),
                                self.favorites.len(),
                                self.queue.len()
                            ))
                            .color(MUTED)
                            .size(10.5),
                        );
                    });
                    ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                        if ui
                            .add(
                                egui::Button::new(
                                    RichText::new("↻").size(12.0).color(ICE_BLUE).strong(),
                                )
                                .fill(CARD_BG)
                                .stroke(border_glass())
                                .corner_radius(CornerRadius::same(99)),
                            )
                            .on_hover_text("Pindai ulang folder musik")
                            .clicked()
                        {
                            self.scan();
                        }
                        if ui
                            .add(
                                egui::Button::new(
                                    RichText::new("📂 Buka").size(10.5).color(ICE_BLUE).strong(),
                                )
                                .fill(CARD_BG)
                                .stroke(border_glass())
                                .corner_radius(CornerRadius::same(99)),
                            )
                            .on_hover_text("Buka file audio atau playlist .m3u/.m3u8")
                            .clicked()
                        {
                            if let Some(files) = os_integration::pick_audio_or_playlist_files() {
                                self.open_paths_or_playlists(files);
                            }
                        }
                        if ui
                            .add(
                                egui::Button::new(
                                    RichText::new("📁 Folder").size(10.5).color(ON_ICE).strong(),
                                )
                                .fill(ICE_BLUE)
                                .corner_radius(CornerRadius::same(99)),
                            )
                            .on_hover_text("Pilih folder musik dengan dialog Windows")
                            .clicked()
                        {
                            if let Some(dir) = os_integration::pick_music_folder() {
                                self.folder_input = dir.to_string_lossy().into_owned();
                                self.scan();
                            }
                        }
                    });
                });

                ui.add_space(8.0);

                // Frosted Search Box
                ui.add(
                    egui::TextEdit::singleline(&mut self.search)
                        .hint_text("🔍  Cari lagu, folder, format...")
                        .desired_width(f32::INFINITY)
                        .margin(egui::Margin::symmetric(10, 7)),
                );

                ui.add_space(7.0);

                // 7 Glowing Filter Pills: Semua, Favorit, Folder, Antrean, Riwayat, Top, Playlist
                ui.horizontal_wrapped(|ui| {
                    ui.spacing_mut().item_spacing = Vec2::new(4.0, 4.0);
                    let queue_label = if self.queue.is_empty() {
                        "Antrean".to_string()
                    } else {
                        format!("Antrean ({})", self.queue.len())
                    };
                    for (mode, label) in [
                        (LibraryFilter::All, "Semua".to_string()),
                        (LibraryFilter::Favorites, "★ Favorit".to_string()),
                        (LibraryFilter::Folders, "Folder".to_string()),
                        (LibraryFilter::Queue, queue_label),
                        (LibraryFilter::Recent, "Riwayat".to_string()),
                        (LibraryFilter::MostPlayed, "Top".to_string()),
                        (LibraryFilter::Playlists, "Playlist".to_string()),
                    ] {
                        let sel = self.library_filter == mode;
                        let btn = egui::Button::new(
                            RichText::new(label)
                                .size(10.5)
                                .strong()
                                .color(if sel { ON_ICE } else { Color32::WHITE }),
                        )
                        .fill(if sel { ICE_BLUE } else { CARD_BG })
                        .stroke(if sel { Stroke::NONE } else { border_glass() })
                        .corner_radius(CornerRadius::same(10));
                        if ui.add(btn).clicked() {
                            self.library_filter = mode;
                            if mode == LibraryFilter::Playlists {
                                self.named_playlists =
                                    playlist::list_named_playlists_in(&playlist::playlists_dir());
                            }
                        }
                    }
                });

                ui.add_space(6.0);

                // Multi-Playlist Manager panel when Playlists tab is active
                if self.library_filter == LibraryFilter::Playlists {
                    glass_card_frame(false, 10.0).show(ui, |ui| {
                        ui.label(
                            RichText::new("MULTI-PLAYLIST MANAGER")
                                .color(ICE_BLUE)
                                .strong()
                                .size(10.5),
                        );
                        ui.add_space(4.0);
                        ui.horizontal(|ui| {
                            ui.add(
                                egui::TextEdit::singleline(&mut self.new_playlist_name)
                                    .desired_width(145.0)
                                    .hint_text("Nama playlist baru…"),
                            );
                            if ui
                                .add_enabled(
                                    !self.tracks.is_empty() && !self.new_playlist_name.trim().is_empty(),
                                    egui::Button::new(
                                        RichText::new("+ Buat").color(ON_ICE).strong().size(10.5),
                                    )
                                    .fill(ICE_BLUE)
                                    .corner_radius(CornerRadius::same(8)),
                                )
                                .clicked()
                            {
                                let paths: Vec<PathBuf> =
                                    self.tracks.iter().map(|t| t.path.clone()).collect();
                                let dir = playlist::playlists_dir();
                                match playlist::save_named_playlist_in(
                                    &dir,
                                    &self.new_playlist_name,
                                    &paths,
                                ) {
                                    Ok(_) => {
                                        let saved = playlist::sanitize_playlist_name(
                                            &self.new_playlist_name,
                                        );
                                        self.status = format!(
                                            "Playlist '{saved}' dibuat ({} lagu)",
                                            paths.len()
                                        );
                                        self.new_playlist_name.clear();
                                        self.named_playlists =
                                            playlist::list_named_playlists_in(&dir);
                                    }
                                    Err(e) => self.status = e,
                                }
                            }
                        });
                    });
                    ui.add_space(6.0);
                    let mut load_pl: Option<String> = None;
                    let mut del_pl: Option<String> = None;
                    let mut append_cur_pl: Option<String> = None;
                    ScrollArea::vertical()
                        .id_salt("named_playlists_scroll")
                        .auto_shrink([false, false])
                        .show(ui, |ui| {
                            if self.named_playlists.is_empty() {
                                ui.label(
                                    RichText::new(
                                        "Belum ada playlist tersimpan. Ketik nama di atas lalu klik + Buat.",
                                    )
                                    .color(MUTED)
                                    .size(11.5),
                                );
                                return;
                            }
                            for name in &self.named_playlists {
                                glass_card_frame(false, 9.0).show(ui, |ui| {
                                    ui.horizontal(|ui| {
                                        ui.label(
                                            RichText::new(name)
                                                .color(Color32::WHITE)
                                                .strong()
                                                .size(12.5),
                                        );
                                        ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                                            if ui
                                                .add(
                                                    egui::Button::new(
                                                        RichText::new("×").color(DANGER).size(12.0),
                                                    )
                                                    .frame(false),
                                                )
                                                .on_hover_text("Hapus playlist")
                                                .clicked()
                                            {
                                                del_pl = Some(name.clone());
                                            }
                                            if self.current_index.is_some()
                                                && ui
                                                    .small_button("+Lagu")
                                                    .on_hover_text("Tambah lagu aktif ke playlist ini")
                                                    .clicked()
                                            {
                                                append_cur_pl = Some(name.clone());
                                            }
                                            if ui
                                                .add(
                                                    egui::Button::new(
                                                        RichText::new("Muat")
                                                            .color(ICE_BLUE)
                                                            .size(10.5)
                                                            .strong(),
                                                    )
                                                    .fill(CARD_RAISED)
                                                    .stroke(border_glass())
                                                    .corner_radius(CornerRadius::same(7)),
                                                )
                                                .clicked()
                                            {
                                                load_pl = Some(name.clone());
                                            }
                                        });
                                    });
                                });
                                ui.add_space(5.0);
                            }
                        });
                    let dir = playlist::playlists_dir();
                    if let Some(name) = load_pl {
                        match playlist::load_named_playlist_in(&dir, &name) {
                            Ok(paths) if !paths.is_empty() => {
                                self.tracks = paths
                                    .into_iter()
                                    .filter(|p| is_supported_audio(p))
                                    .map(track_from_path)
                                    .collect();
                                self.current_index = None;
                                self.queue.clear();
                                self.library_filter = LibraryFilter::All;
                                self.status = format!(
                                    "Memuat playlist '{name}' ({} lagu)",
                                    self.tracks.len()
                                );
                            }
                            Ok(_) => self.status = format!("Playlist '{name}' kosong"),
                            Err(e) => self.status = e,
                        }
                    }
                    if let Some(name) = append_cur_pl {
                        if let Some(track) = self.current_index.and_then(|i| self.tracks.get(i)) {
                            match playlist::append_to_named_playlist_in(&dir, &name, &track.path) {
                                Ok(n) => {
                                    self.status = format!(
                                        "Ditambahkan '{}' ke '{name}' ({n} lagu)",
                                        track.title
                                    );
                                }
                                Err(e) => self.status = e,
                            }
                        }
                    }
                    if let Some(name) = del_pl {
                        if let Err(e) = playlist::delete_named_playlist_in(&dir, &name) {
                            self.status = e;
                        } else {
                            self.named_playlists = playlist::list_named_playlists_in(&dir);
                            self.status = format!("Playlist '{name}' dihapus");
                        }
                    }
                    return;
                }

                // Sort & Playlist / Queue Action Strip
                ui.horizontal(|ui| {
                    if self.library_filter == LibraryFilter::Queue {
                        ui.label(
                            RichText::new("Urutan putar berikutnya")
                                .color(MUTED)
                                .size(10.5),
                        );
                        ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                            if !self.queue.is_empty()
                                && ui
                                    .add(
                                        egui::Button::new(
                                            RichText::new("Kosongkan").color(DANGER).size(10.5),
                                        )
                                        .fill(CARD_BG)
                                        .stroke(border_glass()),
                                    )
                                    .clicked()
                            {
                                self.clear_queue();
                            }
                        });
                    } else if self.library_filter == LibraryFilter::Recent {
                        ui.label(
                            RichText::new("Baru saja diputar")
                                .color(MUTED)
                                .size(10.5),
                        );
                    } else if self.library_filter == LibraryFilter::MostPlayed {
                        ui.label(
                            RichText::new("Paling sering diputar")
                                .color(MUTED)
                                .size(10.5),
                        );
                    } else {
                        if ui
                            .add(
                                egui::Button::new(
                                    RichText::new(format!("↕ {}", self.library_sort.label()))
                                        .color(ICE_BLUE)
                                        .size(10.5)
                                        .strong(),
                                )
                                .fill(CARD_BG)
                                .stroke(border_glass())
                                .corner_radius(CornerRadius::same(8)),
                            )
                            .on_hover_text("Ubah urutan daftar lagu")
                            .clicked()
                        {
                            self.library_sort = self.library_sort.next();
                        }

                        ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                            if ui
                                .add_enabled(
                                    !self.tracks.is_empty(),
                                    egui::Button::new(RichText::new("💾 Simpan M3U").size(10.0))
                                        .fill(CARD_BG)
                                        .stroke(border_glass()),
                                )
                                .on_hover_text("Simpan daftar lagu saat ini ke file .m3u8")
                                .clicked()
                            {
                                if let Some(dest) = os_integration::pick_save_file(
                                    "Simpan Playlist M3U8 — SHYNTAX AUDIO",
                                    "shyntax_playlist.m3u8",
                                    "Playlist M3U8",
                                    "m3u8",
                                ) {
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
                            }
                        });
                    }
                });

                // Folder Chips when in Folder mode
                if self.library_filter == LibraryFilter::Folders {
                    let folders = self.folder_counts();
                    if !folders.is_empty() {
                        ui.add_space(6.0);
                        ScrollArea::horizontal()
                            .id_salt("library_folders_strip")
                            .show(ui, |ui| {
                                ui.horizontal(|ui| {
                                    let all_sel = self.selected_folder.is_none();
                                    if ui
                                        .add(
                                            egui::Button::new(
                                                RichText::new("Semua Folder")
                                                    .size(10.5)
                                                    .color(if all_sel { ON_ICE } else { MUTED }),
                                            )
                                            .fill(if all_sel { ICE_BLUE } else { CARD_BG })
                                            .stroke(border_glass())
                                            .corner_radius(CornerRadius::same(8)),
                                        )
                                        .clicked()
                                    {
                                        self.selected_folder = None;
                                    }
                                    for (name, count) in folders {
                                        let sel = self.selected_folder.as_deref() == Some(&name);
                                        if ui
                                            .add(
                                                egui::Button::new(
                                                    RichText::new(format!("{name} ({count})"))
                                                        .size(10.5)
                                                        .color(if sel { ON_ICE } else { Color32::WHITE }),
                                                )
                                                .fill(if sel { ICE_BLUE } else { CARD_BG })
                                                .stroke(border_glass())
                                                .corner_radius(CornerRadius::same(8)),
                                            )
                                            .clicked()
                                        {
                                            self.selected_folder = Some(name);
                                        }
                                    }
                                });
                            });
                    }
                }

                ui.add_space(8.0);

                // Track list with luminous active track card + Queue / Favorite actions
                let visible_indices = self.filtered_track_indices();
                let mut clicked = None;
                let mut toggle_fav: Option<String> = None;
                let mut enqueue_idx: Option<usize> = None;
                let mut queue_remove_pos: Option<usize> = None;
                let mut queue_move: Option<(usize, isize)> = None;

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
                                        "Klik 📁 Folder di atas, seret folder/file audio ke jendela ini, atau atur folder musik di Pengaturan.",
                                    )
                                    .color(MUTED)
                                    .size(11.5),
                                );
                            });
                            return;
                        }

                        if visible_indices.is_empty() {
                            glass_card_frame(false, 12.0).show(ui, |ui| {
                                let msg = match self.library_filter {
                                    LibraryFilter::Queue => {
                                        "Antrean kosong. Klik tombol +Q pada lagu untuk menambahkan ke antrean."
                                    }
                                    LibraryFilter::Favorites => {
                                        "Belum ada lagu favorit. Klik bintang ☆ pada lagu untuk menandai."
                                    }
                                    LibraryFilter::Recent => {
                                        "Belum ada riwayat putar. Putar lagu untuk mencatat riwayat otomatis."
                                    }
                                    LibraryFilter::MostPlayed => {
                                        "Statistik putar masih kosong. Mulai dengarkan musikmu!"
                                    }
                                    _ => "Tidak ada lagu yang cocok dengan filter atau pencarian.",
                                };
                                ui.label(RichText::new(msg).color(MUTED).size(11.5));
                            });
                            return;
                        }

                        for (pos_in_list, i) in visible_indices.into_iter().enumerate() {
                            let track = &self.tracks[i];
                            let path_key = track.path.to_string_lossy().into_owned();
                            let play_cnt = self.play_count_for(&path_key);
                            let is_fav = self.favorites.iter().any(|f| f == &path_key);
                            let active = self.current_index == Some(i);
                            let is_queue_view = self.library_filter == LibraryFilter::Queue;

                            let card_resp = glass_card_frame(active, 8.0)
                                .show(ui, |ui| {
                                    ui.horizontal(|ui| {
                                        if is_queue_view {
                                            ui.label(
                                                RichText::new(format!("{}.", pos_in_list + 1))
                                                    .color(ICE_BLUE)
                                                    .monospace()
                                                    .strong()
                                                    .size(11.0),
                                            );
                                        } else {
                                            let star = if is_fav { "★" } else { "☆" };
                                            let star_color = if is_fav { ICE_BLUE } else { MUTED };
                                            if ui
                                                .add(
                                                    egui::Button::new(
                                                        RichText::new(star)
                                                            .color(star_color)
                                                            .size(13.0),
                                                    )
                                                    .frame(false),
                                                )
                                                .clicked()
                                            {
                                                toggle_fav = Some(path_key);
                                            }
                                        }

                                        ui.vertical(|ui| {
                                            ui.set_max_width((ui.available_width() - 56.0).max(90.0));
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
                                                        .size(12.5),
                                                )
                                                .truncate()
                                                .sense(Sense::click()),
                                            );
                                            if title_resp.clicked() {
                                                clicked = Some(i);
                                            }
                                            ui.horizontal(|ui| {
                                                let meta_sub = if self.library_filter == LibraryFilter::MostPlayed && play_cnt > 0 {
                                                    format!("×{play_cnt} diputar • {} • {}", track.ext, track.folder)
                                                } else {
                                                    format!("{} • {}", track.ext, track.folder)
                                                };
                                                ui.label(
                                                    RichText::new(meta_sub)
                                                        .color(if active { ICE_GLOW } else { MUTED })
                                                        .size(9.5),
                                                );
                                                if active {
                                                    ui.add_space(4.0);
                                                    draw_mini_eq_bars(ui);
                                                }
                                            });
                                        });

                                        ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                                            if is_queue_view {
                                                if ui
                                                    .add(
                                                        egui::Button::new(
                                                            RichText::new("×")
                                                                .color(DANGER)
                                                                .size(12.0),
                                                        )
                                                        .frame(false),
                                                    )
                                                    .on_hover_text("Hapus dari antrean")
                                                    .clicked()
                                                {
                                                    queue_remove_pos = Some(pos_in_list);
                                                }
                                                if ui
                                                    .add(
                                                        egui::Button::new(
                                                            RichText::new("↓")
                                                                .color(MUTED)
                                                                .size(11.0),
                                                        )
                                                        .frame(false),
                                                    )
                                                    .clicked()
                                                {
                                                    queue_move = Some((pos_in_list, 1));
                                                }
                                                if ui
                                                    .add(
                                                        egui::Button::new(
                                                            RichText::new("↑")
                                                                .color(MUTED)
                                                                .size(11.0),
                                                        )
                                                        .frame(false),
                                                    )
                                                    .clicked()
                                                {
                                                    queue_move = Some((pos_in_list, -1));
                                                }
                                            } else if ui
                                                .add(
                                                    egui::Button::new(
                                                        RichText::new("+Q")
                                                            .color(ICE_BLUE)
                                                            .size(10.0)
                                                            .strong(),
                                                    )
                                                    .fill(CARD_RAISED)
                                                    .stroke(border_glass())
                                                    .corner_radius(CornerRadius::same(6)),
                                                )
                                                .on_hover_text("Tambahkan ke antrean putar")
                                                .clicked()
                                            {
                                                enqueue_idx = Some(i);
                                            }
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
                if let Some(idx) = enqueue_idx {
                    self.enqueue_track(idx);
                }
                if let Some(qpos) = queue_remove_pos {
                    self.remove_from_queue(qpos);
                }
                if let Some((qpos, delta)) = queue_move {
                    self.move_queue_item(qpos, delta);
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
                // Full-width luminous top seek bar with A-B loop markers
                let mut pos = info.position_secs;
                let dur = info.duration_secs.max(0.001);
                if draw_glow_seekbar(ui, &mut pos, dur, self.ab_a, self.ab_b)
                    && self.current_index.is_some()
                {
                    self.player.seek_secs(pos);
                }

                ui.add_space(6.0);

                ui.horizontal(|ui| {
                    // Left: Real cover thumbnail (or SHYNTAX emblem) & track metadata
                    let (title, ext) = self
                        .current_index
                        .and_then(|i| self.tracks.get(i))
                        .map(|t| (t.title.clone(), t.ext.clone()))
                        .unwrap_or_else(|| ("Belum ada lagu".to_string(), "—".to_string()));
                    if let Some(tex) = &self.cover_tex {
                        draw_cover_thumb(ui, tex, 40.0);
                    } else {
                        draw_brand_mark(ui, 40.0);
                    }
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
                        ui.add(
                            egui::Label::new(RichText::new(sub).color(MUTED).size(11.0)).truncate(),
                        );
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
                // Luminous hero cover art tile (real album cover or glowing fallback)
                draw_hero_artwork_tile(ui, 124.0, self.player.is_playing(), self.cover_tex.as_ref());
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
                            if let Some(rg_db) = info.replay_gain_db {
                                egui::Frame::new()
                                    .fill(CARD_RAISED)
                                    .stroke(border_glass())
                                    .corner_radius(CornerRadius::same(8))
                                    .inner_margin(egui::Margin::symmetric(8, 3))
                                    .show(ui, |ui| {
                                        ui.label(
                                            RichText::new(format!("RG {:+.1} dB", rg_db))
                                                .color(ICE_GLOW)
                                                .strong()
                                                .size(9.5),
                                        );
                                    });
                            }
                            if ui
                                .add(
                                    egui::Button::new(
                                        RichText::new("🖼 Ganti Cover")
                                            .color(ICE_GLOW)
                                            .size(10.0),
                                    )
                                    .fill(CARD_RAISED)
                                    .stroke(border_glass())
                                    .corner_radius(CornerRadius::same(8)),
                                )
                                .on_hover_text("Pilih gambar (.jpg/.png/.webp) untuk mengganti cover album di folder lagu")
                                .clicked()
                            {
                                if let Some(img) = os_integration::pick_cover_image_file() {
                                    self.replace_cover_art_from_path(&img);
                                } else {
                                    self.status = "Pemilihan gambar cover dibatalkan.".to_string();
                                }
                            }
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

        // Live Glowing Visualizer + Stereo VU Meter Card
        glass_card_frame(false, 14.0).show(ui, |ui| {
            let clipping = self
                .clip_hold_until
                .map(|until| Instant::now() < until)
                .unwrap_or(false);
            ui.horizontal(|ui| {
                ui.label(
                    RichText::new("VISUALISASI AUDIO & LEVEL METER")
                        .color(ICE_BLUE)
                        .strong()
                        .size(11.5),
                );
                if clipping {
                    egui::Frame::new()
                        .fill(Color32::from_rgba_unmultiplied(0xFF, 0x6B, 0x7A, 45))
                        .stroke(Stroke::new(1.0_f32, DANGER))
                        .corner_radius(CornerRadius::same(6))
                        .inner_margin(egui::Margin::symmetric(6, 2))
                        .show(ui, |ui| {
                            ui.label(RichText::new("CLIP").color(DANGER).strong().size(9.5));
                        });
                }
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
            ui.add_space(6.0);
            draw_stereo_vu_meter(ui, self.vu_l, self.vu_r, clipping);
            if self.vis_mode != VisualizerMode::Off {
                ui.add_space(8.0);
                let samples = self.player.visualizer_samples();
                draw_visualizer(
                    ui,
                    self.vis_mode,
                    &samples,
                    &mut self.vis_bars,
                    &mut self.vis_peaks,
                );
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
                    let has_synced = self.lyrics_lines.iter().any(|l| l.time_secs.is_some());
                    if has_synced {
                        ui.horizontal_wrapped(|ui| {
                            ui.label(
                                RichText::new(format!(
                                    "Sinkronisasi Lirik: {:+.1} dtk",
                                    self.lyrics_offset_secs
                                ))
                                .color(if self.lyrics_offset_secs.abs() > 0.01 {
                                    ICE_BLUE
                                } else {
                                    MUTED
                                })
                                .size(10.5),
                            );
                            if ui.small_button("-0.5s").clicked() {
                                self.lyrics_offset_secs =
                                    (self.lyrics_offset_secs - 0.5).clamp(-15.0, 15.0);
                            }
                            if ui.small_button("+0.5s").clicked() {
                                self.lyrics_offset_secs =
                                    (self.lyrics_offset_secs + 0.5).clamp(-15.0, 15.0);
                            }
                            if self.lyrics_offset_secs.abs() > 0.01 && ui.small_button("0s").clicked() {
                                self.lyrics_offset_secs = 0.0;
                            }
                            if self.lyrics_offset_secs.abs() > 0.01
                                && ui
                                    .add(
                                        egui::Button::new(
                                            RichText::new("💾 Simpan Offset")
                                                .color(ICE_BLUE)
                                                .size(10.5),
                                        )
                                        .fill(CARD_RAISED)
                                        .stroke(border_glass()),
                                    )
                                    .clicked()
                            {
                                if let Some(track) =
                                    self.current_index.and_then(|i| self.tracks.get(i))
                                {
                                    // Positive lyrics_offset_secs means lyrics should appear earlier -> positive LRC [offset:ms]
                                    let delta_ms = (self.lyrics_offset_secs * 1000.0).round() as i64;
                                    match lyrics::save_lrc_offset(&track.path, delta_ms) {
                                        Ok(total_ms) => {
                                            if let Some((name, lines)) =
                                                lyrics::load_sidecar(&track.path)
                                            {
                                                self.lyrics_source = Some(name);
                                                self.lyrics_lines = lines;
                                            }
                                            self.lyrics_offset_secs = 0.0;
                                            self.lyrics_status = format!(
                                                "Offset lirik disimpan ke .lrc ([offset:{total_ms}])"
                                            );
                                        }
                                        Err(e) => self.lyrics_status = e,
                                    }
                                }
                            }
                        });
                        ui.add_space(4.0);
                    }

                    let eff_pos = (info.position_secs + self.lyrics_offset_secs).max(0.0);
                    let active = lyrics::active_line_index(&self.lyrics_lines, eff_pos);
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
                                        seek_to = Some((t - self.lyrics_offset_secs).max(0.0));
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

        let auto_preamp = compute_safe_preamp_db(&self.dsp, 48_000.0);
        let peak_boost = -auto_preamp;
        let est_peak = (if self.dsp.eq_enabled { peak_boost } else { 0.0 }) + self.dsp.preamp_db;
        let needs_auto_preamp = self.dsp.eq_enabled && peak_boost > 0.4 && est_peak > 0.5;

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

                // A / B Live Compare Switch
                egui::Frame::new()
                    .fill(CARD_BG)
                    .stroke(border_glass())
                    .corner_radius(CornerRadius::same(10))
                    .inner_margin(3.0)
                    .show(ui, |ui| {
                        ui.horizontal(|ui| {
                            ui.spacing_mut().item_spacing.x = 3.0;
                            for (slot, label) in [(EqCompareSlot::A, "A"), (EqCompareSlot::B, "B")] {
                                let sel = self.eq_slot == slot;
                                if ui
                                    .add(
                                        egui::Button::new(
                                            RichText::new(label)
                                                .size(11.5)
                                                .strong()
                                                .color(if sel { ON_ICE } else { MUTED }),
                                        )
                                        .fill(if sel { ICE_BLUE } else { Color32::TRANSPARENT })
                                        .corner_radius(CornerRadius::same(7))
                                        .min_size(Vec2::new(26.0, 22.0)),
                                    )
                                    .on_hover_text("Bandingkan profil EQ A dan B secara langsung")
                                    .clicked()
                                {
                                    if self.switch_eq_slot(slot) {
                                        save_now = true;
                                    }
                                }
                            }
                            if ui
                                .add(
                                    egui::Button::new(
                                        RichText::new("⇄").size(11.5).color(ICE_BLUE),
                                    )
                                    .fill(Color32::TRANSPARENT)
                                    .corner_radius(CornerRadius::same(7)),
                                )
                                .on_hover_text("Salin profil EQ aktif ke slot pembanding")
                                .clicked()
                            {
                                self.copy_eq_slot_to_other();
                            }
                        });
                    });

                // Parametric EQ (PEQ) Editor toggle
                if ui
                    .add(
                        egui::Button::new(
                            RichText::new(if self.dsp.peq_enabled { "PEQ ●" } else { "PEQ" })
                                .size(11.0)
                                .strong()
                                .color(if self.show_peq_editor { ON_ICE } else { ICE_BLUE }),
                        )
                        .fill(if self.show_peq_editor {
                            ICE_BLUE
                        } else {
                            CARD_BG
                        })
                        .stroke(if self.show_peq_editor {
                            Stroke::NONE
                        } else {
                            border_glass()
                        })
                        .corner_radius(CornerRadius::same(10)),
                    )
                    .on_hover_text("Buka editor True Parametric EQ (frekuensi, gain, Q-factor)")
                    .clicked()
                {
                    self.show_peq_editor = !self.show_peq_editor;
                }

                // AutoEQ / GraphicEQ / JSON Profile Import-Export toggle
                if ui
                    .add(
                        egui::Button::new(
                            RichText::new("AutoEQ / JSON")
                                .size(11.0)
                                .strong()
                                .color(if self.show_graphic_eq_io { ON_ICE } else { ICE_BLUE }),
                        )
                        .fill(if self.show_graphic_eq_io {
                            ICE_BLUE
                        } else {
                            CARD_BG
                        })
                        .stroke(if self.show_graphic_eq_io {
                            Stroke::NONE
                        } else {
                            border_glass()
                        })
                        .corner_radius(CornerRadius::same(10)),
                    )
                    .on_hover_text("Impor/ekspor AutoEQ (GraphicEQ / ParametricEQ) atau JSON Profil Android ↔ Windows")
                    .clicked()
                {
                    self.show_graphic_eq_io = !self.show_graphic_eq_io;
                    if self.show_graphic_eq_io {
                        self.graphic_eq_text = export_graphic_eq(&self.dsp.bands_db);
                    }
                }

                let guard_on = self.auto_preamp_guard;
                let guard_label = if guard_on {
                    format!("⚡ Auto-Preamp ON ({:+.1} dB)", auto_preamp)
                } else if needs_auto_preamp {
                    format!("⚡ Auto-Preamp ({:+.1} dB)", auto_preamp)
                } else {
                    "⚡ Auto-Preamp".to_string()
                };
                if ui
                    .add(
                        egui::Button::new(
                            RichText::new(guard_label)
                                .color(if guard_on {
                                    ICE_BLUE
                                } else if needs_auto_preamp {
                                    WARNING
                                } else {
                                    MUTED
                                })
                                .strong()
                                .size(11.5),
                        )
                        .fill(if guard_on {
                            Color32::from_rgba_unmultiplied(0x62, 0xD9, 0xFF, 32)
                        } else if needs_auto_preamp {
                            Color32::from_rgba_unmultiplied(0xFF, 0xBD, 0x59, 28)
                        } else {
                            CARD_BG
                        })
                        .stroke(if guard_on {
                            Stroke::new(1.0_f32, ICE_BLUE)
                        } else if needs_auto_preamp {
                            Stroke::new(1.0_f32, WARNING)
                        } else {
                            border_glass()
                        })
                        .corner_radius(CornerRadius::same(10)),
                    )
                    .on_hover_text("Pelindung Headroom EQ/PEQ otomatis: menahan puncak kurva biquad di ≤ 0 dB (Bass Boost dinamis beta.9 dikecualikan)")
                    .clicked()
                {
                    self.auto_preamp_guard = !self.auto_preamp_guard;
                    if self.auto_preamp_guard {
                        self.dsp.preamp_db = auto_preamp;
                        dsp_dirty = true;
                        self.status = format!("Auto-Preamp Guard aktif ({:+.1} dB)", auto_preamp);
                    } else {
                        self.status = "Auto-Preamp Guard nonaktif".to_string();
                    }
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

        if self.show_graphic_eq_io {
            glass_card_frame(true, 12.0).show(ui, |ui| {
                ui.horizontal_wrapped(|ui| {
                    ui.label(
                        RichText::new("AUTOEQ (GRAPHIC / PARAMETRIC) & PROFIL JSON (ANDROID ↔ WINDOWS)")
                            .color(ICE_BLUE)
                            .strong()
                            .size(10.5),
                    );
                    ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                        if ui
                            .add(
                                egui::Button::new(
                                    RichText::new("✓ Terapkan")
                                        .color(ON_ICE)
                                        .strong()
                                        .size(11.0),
                                )
                                .fill(ICE_BLUE)
                                .corner_radius(CornerRadius::same(8)),
                            )
                            .clicked()
                        {
                            match self.apply_graphic_eq_import() {
                                Ok(()) => {
                                    save_now = true;
                                }
                                Err(err) => {
                                    self.status = err;
                                }
                            }
                        }
                        if ui
                            .add(
                                egui::Button::new(
                                    RichText::new("📂 File").color(ICE_BLUE).size(10.5),
                                )
                                .fill(CARD_RAISED)
                                .stroke(border_glass())
                                .corner_radius(CornerRadius::same(8)),
                            )
                            .on_hover_text("Buka file AutoEQ .txt atau Profil .json")
                            .clicked()
                        {
                            if let Some(p) = os_integration::pick_profile_file() {
                                match std::fs::read_to_string(&p) {
                                    Ok(content) => {
                                        self.graphic_eq_text = content;
                                        match self.apply_graphic_eq_import() {
                                            Ok(()) => save_now = true,
                                            Err(e) => self.status = e,
                                        }
                                    }
                                    Err(e) => self.status = format!("Gagal membaca file: {e}"),
                                }
                            }
                        }
                        if ui
                            .add(
                                egui::Button::new(
                                    RichText::new("💾 JSON").color(ICE_BLUE).size(10.5),
                                )
                                .fill(CARD_RAISED)
                                .stroke(border_glass())
                                .corner_radius(CornerRadius::same(8)),
                            )
                            .on_hover_text("Simpan profil lengkap (.json) untuk dipindahkan ke Android/PC lain")
                            .clicked()
                        {
                            let json = export_profile_json(&self.selected_preset, &self.dsp);
                            self.graphic_eq_text = json.clone();
                            if let Some(dest) = os_integration::pick_save_file(
                                "Simpan Profil EQ JSON — SHYNTAX AUDIO",
                                "shyntax_eq_profile.json",
                                "Shyntax EQ JSON",
                                "json",
                            ) {
                                match std::fs::write(&dest, json) {
                                    Ok(()) => {
                                        self.status =
                                            format!("Profil JSON disimpan ke {}", dest.display());
                                    }
                                    Err(e) => self.status = format!("Gagal menyimpan JSON: {e}"),
                                }
                            }
                        }
                        if ui
                            .add(
                                egui::Button::new(
                                    RichText::new("📦 .shyntax-preset").color(ICE_BLUE).size(10.5),
                                )
                                .fill(CARD_RAISED)
                                .stroke(border_glass())
                                .corner_radius(CornerRadius::same(8)),
                            )
                            .on_hover_text("Simpan bundel multi-preset (.shyntax-preset + SHA-256) untuk Android ↔ Windows")
                            .clicked()
                        {
                            let mut owned: Vec<(String, DspParams)> = Vec::new();
                            owned.push((self.selected_preset.clone(), self.dsp.clone()));
                            for (cname, cbands) in &self.custom_presets {
                                if !cname.eq_ignore_ascii_case(&self.selected_preset) {
                                    let mut cp = self.dsp.clone();
                                    cp.eq_enabled = true;
                                    cp.peq_enabled = false;
                                    cp.bands_db = *cbands;
                                    owned.push((cname.clone(), cp));
                                }
                            }
                            let refs: Vec<(&str, &DspParams)> =
                                owned.iter().map(|(n, p)| (n.as_str(), p)).collect();
                            let bundle = export_preset_bundle_json(&refs);
                            self.graphic_eq_text = bundle.clone();
                            if let Some(dest) = os_integration::pick_save_file(
                                "Simpan Bundel Preset — SHYNTAX AUDIO",
                                "shyntax_presets.shyntax-preset",
                                "Shyntax Preset Bundle",
                                "shyntax-preset",
                            ) {
                                match std::fs::write(&dest, bundle) {
                                    Ok(()) => {
                                        self.status = format!(
                                            "Bundel .shyntax-preset ({} profil, SHA-256) disimpan ke {}",
                                            refs.len(),
                                            dest.display()
                                        );
                                    }
                                    Err(e) => self.status = format!("Gagal menyimpan bundel: {e}"),
                                }
                            }
                        }
                        if ui
                            .small_button("📋 Bundel")
                            .on_hover_text("Salin bundel .shyntax-preset (SHA-256) ke clipboard")
                            .clicked()
                        {
                            let mut owned: Vec<(String, DspParams)> = Vec::new();
                            owned.push((self.selected_preset.clone(), self.dsp.clone()));
                            for (cname, cbands) in &self.custom_presets {
                                if !cname.eq_ignore_ascii_case(&self.selected_preset) {
                                    let mut cp = self.dsp.clone();
                                    cp.eq_enabled = true;
                                    cp.peq_enabled = false;
                                    cp.bands_db = *cbands;
                                    owned.push((cname.clone(), cp));
                                }
                            }
                            let refs: Vec<(&str, &DspParams)> =
                                owned.iter().map(|(n, p)| (n.as_str(), p)).collect();
                            let bundle = export_preset_bundle_json(&refs);
                            self.graphic_eq_text = bundle.clone();
                            ui.ctx().copy_text(bundle);
                            self.status = format!(
                                "Bundel .shyntax-preset ({} profil, SHA-256) disalin ke clipboard",
                                refs.len()
                            );
                        }
                        if ui
                            .small_button("📋 JSON")
                            .on_hover_text("Salin JSON profil ke clipboard")
                            .clicked()
                        {
                            let json = export_profile_json(&self.selected_preset, &self.dsp);
                            self.graphic_eq_text = json.clone();
                            ui.ctx().copy_text(json);
                            self.status = "Profil JSON disalin ke clipboard".to_string();
                        }
                        if ui
                            .small_button("📋 PEQ")
                            .on_hover_text("Salin format AutoEQ ParametricEQ ke clipboard")
                            .clicked()
                        {
                            let peq = export_parametric_eq(self.dsp.preamp_db, &self.dsp.peq_bands);
                            self.graphic_eq_text = peq.clone();
                            ui.ctx().copy_text(peq);
                            self.status = "ParametricEQ disalin ke clipboard".to_string();
                        }
                        if ui
                            .small_button("📋 GraphicEQ")
                            .on_hover_text("Salin format Equalizer APO GraphicEQ ke clipboard")
                            .clicked()
                        {
                            let exported = export_graphic_eq(&self.dsp.bands_db);
                            self.graphic_eq_text = exported.clone();
                            ui.ctx().copy_text(exported);
                            self.status = "Profil GraphicEQ disalin ke clipboard".to_string();
                        }
                    });
                });
                ui.add_space(6.0);
                ui.add(
                    egui::TextEdit::multiline(&mut self.graphic_eq_text)
                        .desired_rows(3)
                        .desired_width(f32::INFINITY)
                        .font(egui::FontId::monospace(10.5))
                        .hint_text(
                            "Tempel GraphicEQ, ParametricEQ (AutoEQ/Squiglink), JSON Profil, atau Bundel .shyntax-preset...",
                        ),
                );
            });
            ui.add_space(10.0);
        }

        if self.show_peq_editor {
            glass_card_frame(self.dsp.peq_enabled, 12.0).show(ui, |ui| {
                ui.horizontal(|ui| {
                    ui.label(
                        RichText::new("TRUE PARAMETRIC EQ (PEQ)")
                            .color(ICE_BLUE)
                            .strong()
                            .size(11.0),
                    );
                    if ui
                        .checkbox(&mut self.dsp.peq_enabled, "Aktifkan PEQ")
                        .changed()
                    {
                        dsp_dirty = true;
                        save_now = true;
                    }
                    ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                        if self.dsp.peq_bands.len() < PEQ_MAX_BANDS
                            && ui
                                .add(
                                    egui::Button::new(
                                        RichText::new("+ Filter").color(ON_ICE).strong().size(10.5),
                                    )
                                    .fill(ICE_BLUE)
                                    .corner_radius(CornerRadius::same(8)),
                                )
                                .clicked()
                        {
                            self.dsp.peq_bands.push(PeqBand::default());
                            dsp_dirty = true;
                            save_now = true;
                        }
                    });
                });
                ui.add_space(6.0);
                let mut remove_peq: Option<usize> = None;
                let peq_count = self.dsp.peq_bands.len();
                for (idx, band) in self.dsp.peq_bands.iter_mut().enumerate() {
                    ui.horizontal_wrapped(|ui| {
                        if ui.checkbox(&mut band.enabled, format!("#{}", idx + 1)).changed() {
                            dsp_dirty = true;
                            save_now = true;
                        }
                        if ui
                            .add(
                                egui::Button::new(
                                    RichText::new(band.filter_type.short_code())
                                        .color(ICE_BLUE)
                                        .monospace()
                                        .strong()
                                        .size(10.5),
                                )
                                .fill(CARD_RAISED)
                                .stroke(border_glass())
                                .min_size(Vec2::new(40.0, 22.0)),
                            )
                            .on_hover_text("Klik untuk ganti tipe filter: PK (Peaking) / LSC (LowShelf) / HSC (HighShelf)")
                            .clicked()
                        {
                            band.filter_type = band.filter_type.next();
                            dsp_dirty = true;
                            save_now = true;
                        }
                        ui.label(RichText::new("Fc").color(MUTED).size(10.5));
                        if ui
                            .add(
                                egui::DragValue::new(&mut band.freq_hz)
                                    .range(20.0..=20_000.0)
                                    .speed(5.0)
                                    .suffix(" Hz")
                                    .fixed_decimals(0),
                            )
                            .changed()
                        {
                            dsp_dirty = true;
                            save_now = true;
                        }
                        ui.label(RichText::new("Gain").color(MUTED).size(10.5));
                        if ui
                            .add(
                                egui::DragValue::new(&mut band.gain_db)
                                    .range(-12.0..=12.0)
                                    .speed(0.1)
                                    .suffix(" dB")
                                    .fixed_decimals(1),
                            )
                            .changed()
                        {
                            dsp_dirty = true;
                            save_now = true;
                        }
                        ui.label(RichText::new("Q").color(MUTED).size(10.5));
                        if ui
                            .add(
                                egui::DragValue::new(&mut band.q)
                                    .range(0.1..=18.0)
                                    .speed(0.05)
                                    .fixed_decimals(2),
                            )
                            .changed()
                        {
                            dsp_dirty = true;
                            save_now = true;
                        }
                        if peq_count > 1
                            && ui
                                .add(
                                    egui::Button::new(RichText::new("×").color(DANGER).size(12.0))
                                        .frame(false),
                                )
                                .clicked()
                        {
                            remove_peq = Some(idx);
                        }
                    });
                }
                if let Some(rm) = remove_peq {
                    self.dsp.peq_bands.remove(rm);
                    dsp_dirty = true;
                    save_now = true;
                }
            });
            ui.add_space(10.0);
        }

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
            let sr = self.player.info().sample_rate.max(44_100) as f32;
            draw_eq_curve(ui, &self.dsp, sr);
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
                ui.add_space(4.0);
                ui.separator();
                ui.add_space(4.0);
                ui.horizontal(|ui| {
                    ui.label(RichText::new("Crossfeed (BS2B)").color(ICE_BLUE).size(11.5));
                    ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                        dsp_dirty |= ui
                            .add(
                                Slider::new(&mut self.dsp.crossfeed_pct, 0.0..=100.0)
                                    .suffix("%")
                                    .fixed_decimals(0)
                                    .trailing_fill(true),
                            )
                            .changed();
                    });
                });
                ui.horizontal_wrapped(|ui| {
                    for (lbl, pct) in [("Mati", 0.0), ("CMoy", 35.0), ("Default", 60.0), ("Meier", 85.0)] {
                        let sel = (self.dsp.crossfeed_pct - pct).abs() < 2.0;
                        if ui
                            .add(
                                egui::Button::new(
                                    RichText::new(lbl)
                                        .size(10.0)
                                        .color(if sel { ON_ICE } else { MUTED }),
                                )
                                .fill(if sel { ICE_BLUE } else { CARD_RAISED })
                                .corner_radius(CornerRadius::same(7)),
                            )
                            .clicked()
                        {
                            self.dsp.crossfeed_pct = pct;
                            dsp_dirty = true;
                            save_now = true;
                        }
                    }
                });
                ui.add_space(4.0);
                ui.horizontal(|ui| {
                    let bal_pct = (self.dsp.balance * 100.0).round() as i32;
                    let bal_lbl = if bal_pct == 0 {
                        "Balance (Tengah)".to_string()
                    } else if bal_pct < 0 {
                        format!("Balance (L {}%)", -bal_pct)
                    } else {
                        format!("Balance (R {}%)", bal_pct)
                    };
                    ui.label(RichText::new(bal_lbl).color(MUTED).size(11.5));
                    ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                        if ui.checkbox(&mut self.dsp.mono, "Mono").changed() {
                            dsp_dirty = true;
                            save_now = true;
                        }
                        let bal_resp = ui.add(
                            Slider::new(&mut self.dsp.balance, -1.0..=1.0)
                                .show_value(false)
                                .trailing_fill(false),
                        );
                        if bal_resp.changed() {
                            dsp_dirty = true;
                        }
                        if bal_resp.double_clicked() {
                            self.dsp.balance = 0.0;
                            dsp_dirty = true;
                            save_now = true;
                        }
                        if self.dsp.balance.abs() > 0.01 && ui.small_button("C").clicked() {
                            self.dsp.balance = 0.0;
                            dsp_dirty = true;
                            save_now = true;
                        }
                    });
                });
                ui.horizontal(|ui| {
                    ui.label(RichText::new("TPDF Dither").color(MUTED).size(11.5));
                    ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                        for (bits, lbl) in [(24u8, "24-bit"), (16u8, "16-bit"), (0u8, "Mati")] {
                            let sel = self.dsp.dither_bits == bits;
                            if ui
                                .add(
                                    egui::Button::new(
                                        RichText::new(lbl)
                                            .size(10.0)
                                            .color(if sel { ON_ICE } else { MUTED }),
                                    )
                                    .fill(if sel { ICE_BLUE } else { CARD_RAISED })
                                    .corner_radius(CornerRadius::same(7)),
                                )
                                .clicked()
                            {
                                self.dsp.dither_bits = bits;
                                dsp_dirty = true;
                                save_now = true;
                            }
                        }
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
            if self.auto_preamp_guard {
                let safe = compute_safe_preamp_db(&self.dsp, 48_000.0);
                if (self.dsp.preamp_db - safe).abs() >= 0.25 {
                    self.dsp.preamp_db = safe;
                }
            }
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

        // Card 2: Playback, ReplayGain & Crossfade / Gapless
        glass_card_frame(false, 16.0).show(ui, |ui| {
            ui.label(
                RichText::new("PEMUTARAN, REPLAYGAIN & TRANSISI TREK")
                    .color(ICE_BLUE)
                    .strong()
                    .size(11.0),
            );
            ui.add_space(8.0);
            ui.horizontal_wrapped(|ui| {
                ui.label(RichText::new("ReplayGain:").color(MUTED).size(12.5));
                for (mode, lbl) in [(0u8, "Mati"), (1u8, "Track Gain"), (2u8, "Album Gain")] {
                    let sel = self.replay_gain_mode == mode;
                    if ui
                        .add(
                            egui::Button::new(
                                RichText::new(lbl)
                                    .size(11.5)
                                    .strong()
                                    .color(if sel { ON_ICE } else { Color32::WHITE }),
                            )
                            .fill(if sel { ICE_BLUE } else { CARD_RAISED })
                            .stroke(if sel { Stroke::NONE } else { border_glass() })
                            .corner_radius(CornerRadius::same(9)),
                        )
                        .clicked()
                    {
                        self.replay_gain_mode = mode;
                        self.player.set_replay_gain_mode(mode);
                        self.persist_settings();
                    }
                }
            });
            ui.add_space(8.0);
            ui.horizontal(|ui| {
                let cf_lbl = if self.crossfade_secs < 0.05 {
                    "Transisi Trek: Gapless (0.0 dtk)".to_string()
                } else {
                    format!("Crossfade: {:.1} detik", self.crossfade_secs)
                };
                ui.label(RichText::new(cf_lbl).color(MUTED).size(12.5));
                if ui
                    .add(
                        Slider::new(&mut self.crossfade_secs, 0.0..=8.0)
                            .suffix(" dtk")
                            .fixed_decimals(1)
                            .trailing_fill(true),
                    )
                    .changed()
                {
                    self.player.set_crossfade_secs(self.crossfade_secs);
                    self.persist_settings();
                }
            });
        });

        ui.add_space(10.0);

        // Card 3: Folder Pustaka Musik + Native Windows Folder Picker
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
                        .desired_width(340.0)
                        .hint_text("C:\\Users\\Nama\\Music"),
                );
                if ui
                    .add(
                        egui::Button::new(
                            RichText::new("📁 Pilih Folder...").color(ICE_BLUE).strong(),
                        )
                        .fill(CARD_RAISED)
                        .stroke(border_glass())
                        .corner_radius(CornerRadius::same(9)),
                    )
                    .clicked()
                {
                    if let Some(dir) = os_integration::pick_music_folder() {
                        self.folder_input = dir.to_string_lossy().into_owned();
                        self.scan();
                    }
                }
                if (resp.lost_focus() && ui.input(|i| i.key_pressed(egui::Key::Enter)))
                    || ui
                        .add(
                            egui::Button::new(
                                RichText::new("Pindai").color(ON_ICE).strong(),
                            )
                            .fill(ICE_BLUE)
                            .corner_radius(CornerRadius::same(9)),
                        )
                        .clicked()
                {
                    self.scan();
                }
            });
            ui.add_space(6.0);
            if let Some(home) = std::env::var_os("USERPROFILE").or_else(|| std::env::var_os("HOME")) {
                let home_path = PathBuf::from(home);
                ui.horizontal_wrapped(|ui| {
                    ui.label(RichText::new("Folder Cepat:").color(MUTED).size(11.0));
                    for (label, sub) in [
                        ("📂 Musik", "Music"),
                        ("📂 Unduhan", "Downloads"),
                        ("📂 Desktop", "Desktop"),
                    ] {
                        let candidate = home_path.join(sub);
                        if candidate.is_dir()
                            && ui
                                .add(
                                    egui::Button::new(
                                        RichText::new(label).color(ICE_BLUE).size(11.0),
                                    )
                                    .fill(CARD_RAISED)
                                    .stroke(border_glass())
                                    .corner_radius(CornerRadius::same(8)),
                                )
                                .clicked()
                        {
                            self.folder_input = candidate.to_string_lossy().into_owned();
                            self.scan();
                        }
                    }
                });
                ui.add_space(4.0);
            }
            ui.label(
                RichText::new(
                    "Tips: Kamu juga bisa langsung seret & lepas (drag-and-drop) folder, lagu, atau playlist .m3u/.m3u8 ke jendela aplikasi.",
                )
                .color(MUTED)
                .size(11.5),
            );
        });

        ui.add_space(10.0);

        // Card 4: Integrasi OS Windows & Remote Control LAN (Kontrol dari HP Android)
        glass_card_frame(false, 16.0).show(ui, |ui| {
            ui.label(
                RichText::new("INTEGRASI WINDOWS & REMOTE CONTROL LAN")
                    .color(ICE_BLUE)
                    .strong()
                    .size(11.0),
            );
            ui.add_space(6.0);
            ui.label(
                RichText::new(self.os_bridge.status_summary())
                    .color(ICE_GLOW)
                    .size(11.5),
            );
            ui.add_space(4.0);
            if ui
                .checkbox(
                    &mut self.minimize_to_tray,
                    "Minimize ke System Tray saat menutup jendela (klik kanan ikon tray untuk Keluar)",
                )
                .changed()
            {
                self.persist_settings();
            }

            ui.add_space(8.0);
            ui.separator();
            ui.add_space(8.0);

            ui.horizontal_wrapped(|ui| {
                let mut want_lan = self.lan_remote_enabled;
                let lan_color = if want_lan { ICE_BLUE } else { Color32::WHITE };
                if ui
                    .checkbox(
                        &mut want_lan,
                        RichText::new("Aktifkan Remote Control LAN (Kontrol dari HP Android / Browser Wi-Fi)")
                            .color(lan_color)
                            .strong(),
                    )
                    .changed()
                {
                    self.toggle_lan_remote(want_lan);
                }
                ui.label(RichText::new("Port:").color(MUTED).size(11.5));
                if ui
                    .add_enabled(
                        !self.lan_remote_enabled,
                        egui::DragValue::new(&mut self.lan_remote_port)
                            .range(1024..=65535)
                            .speed(1.0),
                    )
                    .changed()
                {
                    self.persist_settings();
                }
            });

            if let Some(srv) = &self.lan_remote {
                let url = srv.local_url.clone();
                ui.add_space(8.0);
                ui.horizontal(|ui| {
                    if let Some(code) = qr::encode_qr(&url) {
                        draw_qr_code(ui, &code, 108.0);
                        ui.add_space(10.0);
                    }
                    ui.vertical(|ui| {
                        ui.label(
                            RichText::new("Scan QR ini dengan kamera HP Android (Wi-Fi yang sama)")
                                .color(Color32::WHITE)
                                .strong()
                                .size(12.0),
                        );
                        ui.add_space(3.0);
                        ui.label(
                            RichText::new(&url)
                                .monospace()
                                .color(ICE_BLUE)
                                .strong()
                                .size(13.0),
                        );
                        ui.add_space(6.0);
                        if ui.small_button("📋 Salin URL").clicked() {
                            ui.ctx().copy_text(url.clone());
                            self.status = format!("URL Remote LAN disalin: {url}");
                        }
                    });
                });
            }
        });

        ui.add_space(10.0);

        // Card 4b: Cadangan & Pemulihan Penuh (Konfigurasi + Preset EQ + Semua Playlist)
        glass_card_frame(false, 16.0).show(ui, |ui| {
            ui.label(
                RichText::new("BACKUP & RESTORE PENUH")
                    .color(ICE_BLUE)
                    .strong()
                    .size(11.0),
            );
            ui.add_space(4.0);
            ui.label(
                RichText::new("Ekspor atau pulihkan seluruh pengaturan, preset EQ kustom, riwayat, favorit, & seluruh playlist bernama dalam 1 file portabel.")
                    .color(MUTED)
                    .size(11.5),
            );
            ui.add_space(8.0);
            ui.horizontal_wrapped(|ui| {
                if ui.button("💾 Ekspor Backup Penuh (.shyntax-backup)").clicked() {
                    let current = AppSettings {
                        folder: self.folder_input.clone(),
                        volume: self.volume,
                        speed: self.speed,
                        pitch_semitones: self.pitch_semitones,
                        band_view_31: self.band_view_31,
                        auto_preamp_guard: self.auto_preamp_guard,
                        bit_perfect: self.bit_perfect,
                        output_device: self.output_device.clone(),
                        shuffle: self.shuffle,
                        repeat_mode: self.repeat_mode,
                        replay_gain_mode: self.replay_gain_mode,
                        crossfade_secs: self.crossfade_secs,
                        minimize_to_tray: self.minimize_to_tray,
                        lan_remote_enabled: self.lan_remote_enabled,
                        lan_remote_port: self.lan_remote_port,
                        favorites: self.favorites.clone(),
                        recent_paths: self.recent_paths.clone(),
                        play_counts: self.play_counts.clone(),
                        selected_preset: self.selected_preset.clone(),
                        dsp: self.dsp.clone(),
                        custom_presets: self.custom_presets.clone(),
                    };
                    let bundle = settings::export_full_backup(&current, &playlist::playlists_dir());
                    if let Some(dest) = os_integration::pick_save_file(
                        "Simpan Backup Penuh SHYNTAX AUDIO",
                        "shyntax-audio.shyntax-backup",
                        "SHYNTAX Backup",
                        "shyntax-backup",
                    ) {
                        match std::fs::write(&dest, bundle) {
                            Ok(()) => self.status = format!("Backup tersimpan: {}", dest.display()),
                            Err(e) => self.status = format!("Gagal menulis backup: {e}"),
                        }
                    } else {
                        ui.ctx().copy_text(bundle);
                        self.status = "Backup penuh disalin ke clipboard.".to_string();
                    }
                }
                if ui.button("📂 Pulihkan Backup").clicked() {
                    let picked = {
                        #[cfg(windows)]
                        {
                            rfd::FileDialog::new()
                                .set_title("Pulihkan Backup SHYNTAX AUDIO")
                                .add_filter("SHYNTAX Backup", &["shyntax-backup", "txt", "ini"])
                                .pick_file()
                        }
                        #[cfg(not(windows))]
                        {
                            None::<PathBuf>
                        }
                    };
                    if let Some(src) = picked {
                        match std::fs::read_to_string(&src)
                            .map_err(|e| format!("Gagal membaca file: {e}"))
                            .and_then(|raw| {
                                settings::import_full_backup(&raw, &playlist::playlists_dir())
                            }) {
                            Ok((restored, pl_count)) => {
                                self.apply_restored_settings(restored, pl_count);
                            }
                            Err(err) => self.status = err,
                        }
                    }
                }
            });
        });

        ui.add_space(10.0);

        // Card 5: Pintasan Keyboard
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
                ("Media Keys", "Global Play/Pause/Next/Prev bekerja saat aplikasi di latar"),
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
                RichText::new("Black Ice Blue  •  Pure-Rust DSP + WASAPI + SMTC + LAN Remote")
                    .color(Color32::from_rgba_unmultiplied(0x62, 0xD9, 0xFF, 175))
                    .size(10.5),
            );
        });
    }

    /// Renders one complete UI frame; separated from `eframe::App::update` so headless UI tests
    /// can drive every tab and interaction directly via `egui::Context::run`.
    fn render_frame(&mut self, ctx: &egui::Context) {
        // Intercept window close to minimize to System Tray on Windows when enabled
        #[cfg(windows)]
        if self.minimize_to_tray
            && !self.allow_close
            && ctx.input(|i| i.viewport().close_requested())
        {
            ctx.send_viewport_cmd(egui::ViewportCommand::CancelClose);
            ctx.send_viewport_cmd(egui::ViewportCommand::Visible(false));
        }

        // Poll Single-Instance IPC (CLI "Open With" from Windows Explorer)
        if let Some(ipc) = &self.single_instance {
            if let Some(paths) = ipc.poll() {
                ctx.send_viewport_cmd(egui::ViewportCommand::Visible(true));
                ctx.send_viewport_cmd(egui::ViewportCommand::Focus);
                if !paths.is_empty() {
                    self.open_paths_or_playlists(paths);
                }
            }
        }

        // Poll Windows SMTC, System Tray, and Global Media Hotkey events
        let os_events = self.os_bridge.poll_events();
        for ev in os_events {
            self.apply_os_event(ctx, ev);
        }

        // Poll incoming LAN Remote Control commands from phone/browser
        if let Some(srv) = &self.lan_remote {
            let cmds = srv.poll_commands();
            for cmd in cmds {
                self.apply_remote_command(cmd);
            }
        }

        let info = self.player.info();
        self.sync_cover_texture(ctx);

        // True Gapless Pre-Decode: warm up upcoming track in background when <= 10s remain
        if self.player.is_playing()
            && info.duration_secs > 1.0
            && (info.duration_secs - info.position_secs) <= 10.0
        {
            if let Some(next_idx) = self.peek_deterministic_next_index() {
                if let Some(next_track) = self.tracks.get(next_idx) {
                    if self.predecoded_for_path.as_ref() != Some(&next_track.path) {
                        self.predecoded_for_path = Some(next_track.path.clone());
                        self.player.predecode_next(next_track.path.clone());
                    }
                }
            }
        }

        // Push Now Playing state to Windows SMTC & LAN Remote snapshot
        let (cur_title, cur_ext) = self
            .current_index
            .and_then(|i| self.tracks.get(i))
            .map(|t| (t.title.clone(), t.ext.clone()))
            .unwrap_or_default();
        let is_playing = self.player.is_playing();
        self.os_bridge.sync_now_playing(
            &cur_title,
            &info.artist,
            &info.album,
            info.duration_secs,
            is_playing,
        );
        if let Some(srv) = &self.lan_remote {
            srv.update_snapshot(RemoteSnapshot {
                title: cur_title,
                artist: info.artist.clone(),
                format: cur_ext,
                playing: is_playing,
                position_secs: info.position_secs,
                duration_secs: info.duration_secs,
                volume: self.volume,
                preset: self.selected_preset.clone(),
                eq_enabled: self.dsp.eq_enabled,
                queue_len: self.queue.len(),
            });
            ctx.request_repaint_after(Duration::from_millis(250));
        }

        // Smooth VU meter ballistics (fast attack, gentle decay) + 1.5s clip indicator hold
        self.vu_l = if info.peak_l > self.vu_l {
            info.peak_l.min(1.0)
        } else {
            (self.vu_l * 0.84 + info.peak_l.min(1.0) * 0.16).max(0.0)
        };
        self.vu_r = if info.peak_r > self.vu_r {
            info.peak_r.min(1.0)
        } else {
            (self.vu_r * 0.84 + info.peak_r.min(1.0) * 0.16).max(0.0)
        };
        if info.peak_l >= 0.985 || info.peak_r >= 0.985 {
            self.clip_hold_until = Some(Instant::now() + Duration::from_millis(1500));
        }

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
            if Instant::now() >= deadline {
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
}

impl eframe::App for ShyntaxApp {
    fn update(&mut self, ctx: &egui::Context, _frame: &mut eframe::Frame) {
        self.render_frame(ctx);
    }

    fn on_exit(&mut self, _gl: Option<&eframe::glow::Context>) {
        self.persist_settings();
    }
}

/// Decode embedded or sidecar album cover bytes into an egui ColorImage capped at `max_dim`.
fn decode_cover_image(bytes: &[u8], max_dim: u32) -> Option<egui::ColorImage> {
    let img = image::load_from_memory(bytes).ok()?;
    let resized = if img.width() > max_dim || img.height() > max_dim {
        img.thumbnail(max_dim, max_dim)
    } else {
        img
    };
    let rgba = resized.to_rgba8();
    let size = [rgba.width() as usize, rgba.height() as usize];
    Some(egui::ColorImage::from_rgba_unmultiplied(size, rgba.as_raw()))
}

fn draw_cover_thumb(ui: &mut egui::Ui, tex: &egui::TextureHandle, size: f32) {
    let (rect, _) = ui.allocate_exact_size(Vec2::splat(size), Sense::hover());
    let p = ui.painter_at(rect);
    let r = (size * 0.24).round() as u8;
    p.image(
        tex.id(),
        rect,
        Rect::from_min_max(Pos2::ZERO, Pos2::new(1.0, 1.0)),
        Color32::WHITE,
    );
    p.rect_stroke(rect, CornerRadius::same(r), border_highlight(), StrokeKind::Inside);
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

fn draw_hero_artwork_tile(
    ui: &mut egui::Ui,
    size: f32,
    playing: bool,
    cover: Option<&egui::TextureHandle>,
) {
    let (rect, _) = ui.allocate_exact_size(Vec2::splat(size), Sense::hover());
    let p = ui.painter_at(rect);
    p.rect_filled(rect, CornerRadius::same(18), PANEL_BG);

    if let Some(tex) = cover {
        let art_rect = rect.shrink(3.0);
        p.image(
            tex.id(),
            art_rect,
            Rect::from_min_max(Pos2::ZERO, Pos2::new(1.0, 1.0)),
            Color32::WHITE,
        );
        if playing {
            p.rect_stroke(
                rect,
                CornerRadius::same(18),
                Stroke::new(2.2_f32, ICE_BLUE),
                StrokeKind::Inside,
            );
        } else {
            p.rect_stroke(rect, CornerRadius::same(18), border_highlight(), StrokeKind::Inside);
        }
        return;
    }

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

fn draw_stereo_vu_meter(ui: &mut egui::Ui, vu_l: f32, vu_r: f32, clipping: bool) {
    let desired = Vec2::new(ui.available_width().max(180.0), 22.0);
    let (rect, _) = ui.allocate_exact_size(desired, Sense::hover());
    let p = ui.painter_at(rect);
    p.rect_filled(rect, CornerRadius::same(7), PANEL_BG);
    p.rect_stroke(
        rect,
        CornerRadius::same(7),
        if clipping {
            Stroke::new(1.0_f32, DANGER)
        } else {
            border_glass()
        },
        StrokeKind::Inside,
    );

    let bar_left = rect.left() + 20.0;
    let bar_right = rect.right() - 8.0;
    let bar_w = (bar_right - bar_left).max(10.0);

    for (row, (label, val)) in [("L", vu_l), ("R", vu_r)].into_iter().enumerate() {
        let y = rect.top() + 6.0 + row as f32 * 9.0;
        p.text(
            Pos2::new(rect.left() + 10.0, y + 2.0),
            egui::Align2::CENTER_CENTER,
            label,
            egui::FontId::monospace(8.5),
            MUTED,
        );
        let bg = Rect::from_min_max(Pos2::new(bar_left, y), Pos2::new(bar_right, y + 4.0));
        p.rect_filled(bg, CornerRadius::same(2), TRACK_INACTIVE);

        let frac = val.clamp(0.0, 1.0);
        if frac > 0.005 {
            let fill_x = bar_left + bar_w * frac;
            let fill_color = if frac >= 0.95 {
                DANGER
            } else if frac >= 0.78 {
                WARNING
            } else {
                ICE_BLUE
            };
            p.rect_filled(
                Rect::from_min_max(Pos2::new(bar_left, y), Pos2::new(fill_x, y + 4.0)),
                CornerRadius::same(2),
                fill_color,
            );
        }
    }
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

fn draw_glow_seekbar(
    ui: &mut egui::Ui,
    pos_secs: &mut f64,
    dur_secs: f64,
    ab_a: Option<f64>,
    ab_b: Option<f64>,
) -> bool {
    let desired = Vec2::new(ui.available_width().max(120.0), 16.0);
    let (rect, resp) = ui.allocate_exact_size(desired, Sense::click_and_drag());
    let mut changed = false;
    if (resp.clicked() || resp.dragged()) && rect.width() > 1.0 {
        if let Some(pointer) = resp.interact_pointer_pos() {
            let frac = ((pointer.x - rect.left()) / rect.width()).clamp(0.0, 1.0) as f64;
            *pos_secs = frac * dur_secs;
            changed = true;
        }
    }
    let dur = dur_secs.max(0.001);
    let frac = (*pos_secs / dur).clamp(0.0, 1.0) as f32;
    let p = ui.painter_at(rect);
    let cy = rect.center().y;
    let x_end = rect.left() + rect.width() * frac;

    p.line_segment(
        [Pos2::new(rect.left(), cy), Pos2::new(rect.right(), cy)],
        Stroke::new(3.0_f32, TRACK_INACTIVE),
    );

    // Draw glowing A-B Loop span & markers directly on the timeline
    if let Some(a) = ab_a {
        let xa = rect.left() + rect.width() * (a / dur).clamp(0.0, 1.0) as f32;
        if let Some(b) = ab_b {
            let xb = rect.left() + rect.width() * (b / dur).clamp(0.0, 1.0) as f32;
            if xb > xa {
                p.rect_filled(
                    Rect::from_min_max(Pos2::new(xa, cy - 4.0), Pos2::new(xb, cy + 4.0)),
                    CornerRadius::same(2),
                    Color32::from_rgba_unmultiplied(0xFF, 0xBD, 0x59, 65),
                );
            }
            p.line_segment(
                [Pos2::new(xb, rect.top() + 1.0), Pos2::new(xb, rect.bottom() - 1.0)],
                Stroke::new(2.0_f32, WARNING),
            );
        }
        p.line_segment(
            [Pos2::new(xa, rect.top() + 1.0), Pos2::new(xa, rect.bottom() - 1.0)],
            Stroke::new(2.0_f32, WARNING),
        );
    }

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

fn draw_eq_curve(ui: &mut egui::Ui, dsp: &DspParams, sample_rate: f32) {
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

    // Logarithmic frequency ticks from 20 Hz to 20 kHz
    const F_MIN: f32 = 20.0;
    const F_MAX: f32 = 20_000.0;
    let log_min = F_MIN.ln();
    let log_span = (F_MAX / F_MIN).ln();
    let freq_ticks: [(f32, &str); 6] = [
        (20.0, "20"),
        (63.0, "63"),
        (250.0, "250"),
        (1_000.0, "1k"),
        (4_000.0, "4k"),
        (16_000.0, "16k Hz"),
    ];
    for (idx, (hz, tick)) in freq_ticks.iter().enumerate() {
        let frac = ((hz.ln() - log_min) / log_span).clamp(0.0, 1.0);
        let x = inner.left() + inner.width() * frac;
        if idx > 0 {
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

    // Evaluate true analytical combined biquad response (31-band GEQ + active PEQ + Bass/Treble)
    const SAMPLES: usize = 96;
    let freqs: Vec<f32> = (0..SAMPLES)
        .map(|i| {
            let t = i as f32 / (SAMPLES - 1) as f32;
            (log_min + t * log_span).exp()
        })
        .collect();
    let eq_enabled = dsp.eq_enabled;
    let responses = if eq_enabled {
        combined_response_db_curve(dsp, &freqs, sample_rate)
    } else {
        vec![0.0; SAMPLES]
    };

    let mut peak_pt = Pos2::new(inner.center().x, inner.center().y);
    let mut peak_abs = 0.0_f32;
    let pts: Vec<Pos2> = responses
        .iter()
        .enumerate()
        .map(|(i, &db)| {
            let total_db = if eq_enabled { db + dsp.preamp_db } else { 0.0 };
            let x = inner.left() + inner.width() * (i as f32 / (SAMPLES - 1) as f32);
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

    // Subtle analytical mode badge in top-right corner
    let badge = if eq_enabled && dsp.peq_enabled && dsp.peq_bands.iter().any(|b| b.enabled) {
        "ANALITIK: GEQ + PEQ"
    } else if eq_enabled {
        "ANALITIK: GEQ"
    } else {
        "BYPASS"
    };
    painter.text(
        Pos2::new(inner.right() - 4.0, inner.top() + 2.0),
        egui::Align2::RIGHT_TOP,
        badge,
        egui::FontId::proportional(9.0),
        if eq_enabled { ICE_BLUE } else { MUTED },
    );
}

fn draw_qr_code(ui: &mut egui::Ui, qr: &qr::QrMatrix, size_px: f32) {
    let (rect, _) = ui.allocate_exact_size(Vec2::splat(size_px), Sense::hover());
    let painter = ui.painter_at(rect);
    // Bright white quiet zone for reliable phone camera scanning
    painter.rect_filled(rect, CornerRadius::same(8), Color32::WHITE);
    painter.rect_stroke(rect, CornerRadius::same(8), border_highlight(), StrokeKind::Inside);

    let quiet = 2usize;
    let total_modules = qr.size + quiet * 2;
    let cell = rect.width() / total_modules as f32;
    let dark = Color32::from_rgb(0x04, 0x0A, 0x14);
    for y in 0..qr.size {
        for x in 0..qr.size {
            if qr.get(x, y) {
                let min = Pos2::new(
                    rect.left() + (x + quiet) as f32 * cell,
                    rect.top() + (y + quiet) as f32 * cell,
                );
                let max = Pos2::new(min.x + cell + 0.25, min.y + cell + 0.25);
                painter.rect_filled(Rect::from_min_max(min, max), CornerRadius::ZERO, dark);
            }
        }
    }
}

fn draw_visualizer(
    ui: &mut egui::Ui,
    mode: VisualizerMode,
    samples: &[f32; VIS_SAMPLES],
    smoothed_bars: &mut [f32; VIS_BARS],
    peak_caps: &mut [f32; VIS_BARS],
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

                // Falling peak-hold cap
                if v >= peak_caps[i] {
                    peak_caps[i] = v;
                } else {
                    peak_caps[i] = (peak_caps[i] - 0.018).max(v);
                }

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
                // Luminous peak-hold cap floating above the bar
                let cap_y = (inner.bottom() - (peak_caps[i] * inner.height()).max(3.0))
                    .clamp(inner.top(), inner.bottom() - 2.5);
                painter.rect_filled(
                    Rect::from_min_max(Pos2::new(x, cap_y), Pos2::new(x + bar_w, cap_y + 2.5)),
                    CornerRadius::same(2),
                    ICE_GLOW,
                );
            }
        }
    }
}

fn fmt_time(secs: f64) -> String {
    let s = secs.max(0.0).floor() as u64;
    format!("{:02}:{:02}", s / 60, s % 60)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sample_tracks() -> Vec<Track> {
        vec![
            Track {
                path: PathBuf::from("/music/Jazz/Midnight Blue.flac"),
                title: "Midnight Blue".to_string(),
                ext: "FLAC".to_string(),
                folder: "Jazz".to_string(),
            },
            Track {
                path: PathBuf::from("/music/Electronic/Neon Pulse.mp3"),
                title: "Neon Pulse".to_string(),
                ext: "MP3".to_string(),
                folder: "Electronic".to_string(),
            },
            Track {
                path: PathBuf::from("/music/Jazz/Autumn Leaves.wav"),
                title: "Autumn Leaves".to_string(),
                ext: "WAV".to_string(),
                folder: "Jazz".to_string(),
            },
        ]
    }

    fn make_test_app() -> ShyntaxApp {
        let dsp = DspParams::default();
        let graphic_eq_text = export_graphic_eq(&dsp.bands_db);
        ShyntaxApp {
            player: Player::new_headless(),
            active_tab: DesktopTab::Player,
            mini_mode: false,
            folder_input: String::new(),
            search: String::new(),
            tracks: sample_tracks(),
            current_index: Some(0),
            status: "Siap".to_string(),
            volume: 0.85,
            speed: 1.0,
            pitch_semitones: 0.0,
            replay_gain_mode: 0,
            crossfade_secs: 0.0,
            dsp: dsp.clone(),
            band_view_31: false,
            auto_preamp_guard: false,
            selected_preset: "Flat".to_string(),
            custom_presets: Vec::new(),
            custom_preset_name: String::new(),
            vis_mode: VisualizerMode::Spectrum,
            vis_bars: [0.0; VIS_BARS],
            vis_peaks: [0.0; VIS_BARS],
            vu_l: 0.0,
            vu_r: 0.0,
            clip_hold_until: None,
            cover_tex: None,
            cover_track_path: None,
            pre_mute_volume: 0.85,
            lyrics_source: None,
            lyrics_lines: Vec::new(),
            lyrics_offset_secs: 0.0,
            show_lyrics: true,
            last_active_lyric: None,
            lyrics_status: String::new(),
            lyrics_rx: None,
            lyrics_fetching: false,
            bit_perfect: false,
            output_device: String::new(),
            output_devices: Vec::new(),
            shuffle: false,
            repeat_mode: 0,
            favorites: Vec::new(),
            recent_paths: Vec::new(),
            play_counts: Vec::new(),
            named_playlists: vec!["Fokus Kerja".to_string()],
            new_playlist_name: String::new(),
            library_filter: LibraryFilter::All,
            library_sort: LibrarySort::TitleAsc,
            selected_folder: None,
            queue: Vec::new(),
            ab_a: None,
            ab_b: None,
            sleep_deadline: None,
            sleep_minutes: 0,
            last_window_title: "SHYNTAX AUDIO".to_string(),
            numeric_edit_target: None,
            numeric_edit_buffer: String::new(),
            numeric_edit_just_opened: false,
            focused_eq_band: 0,
            eq_slot: EqCompareSlot::A,
            eq_slot_a: (dsp.bands_db, dsp.preamp_db),
            eq_slot_b: ([0.0; BAND_COUNT], 0.0),
            show_peq_editor: false,
            show_graphic_eq_io: false,
            graphic_eq_text,
            minimize_to_tray: true,
            allow_close: false,
            lan_remote_enabled: false,
            lan_remote_port: 8765,
            lan_remote: None,
            single_instance: None,
            predecoded_for_path: None,
            os_bridge: OsBridge::headless(),
        }
    }

    #[test]
    fn library_filter_sort_folder_history_stats_and_queue_work_correctly() {
        let mut app = make_test_app();

        // TitleAsc: Autumn Leaves (2), Midnight Blue (0), Neon Pulse (1)
        assert_eq!(app.filtered_track_indices(), vec![2, 0, 1]);

        // TitleDesc
        app.library_sort = LibrarySort::TitleDesc;
        assert_eq!(app.filtered_track_indices(), vec![1, 0, 2]);

        // Format: FLAC (0), MP3 (1), WAV (2)
        app.library_sort = LibrarySort::Format;
        assert_eq!(app.filtered_track_indices(), vec![0, 1, 2]);

        // Folder filter + folder counts
        let folders = app.folder_counts();
        assert_eq!(
            folders,
            vec![("Electronic".to_string(), 1), ("Jazz".to_string(), 2)]
        );
        app.library_filter = LibraryFilter::Folders;
        app.selected_folder = Some("Jazz".to_string());
        app.library_sort = LibrarySort::TitleAsc;
        assert_eq!(app.filtered_track_indices(), vec![2, 0]);

        // Favorites filter
        app.favorites.push("/music/Electronic/Neon Pulse.mp3".to_string());
        app.library_filter = LibraryFilter::Favorites;
        assert_eq!(app.filtered_track_indices(), vec![1]);

        // Play history (Recent) and play counts (MostPlayed)
        app.record_track_played("/music/Jazz/Autumn Leaves.wav");
        app.record_track_played("/music/Electronic/Neon Pulse.mp3");
        app.record_track_played("/music/Electronic/Neon Pulse.mp3");
        app.library_filter = LibraryFilter::Recent;
        assert_eq!(app.filtered_track_indices(), vec![1, 2]);
        app.library_filter = LibraryFilter::MostPlayed;
        assert_eq!(app.filtered_track_indices(), vec![1, 2]);
        assert_eq!(app.play_count_for("/music/Electronic/Neon Pulse.mp3"), 2);

        // Queue enqueue, reorder, playback priority, remove & clear
        app.enqueue_track(2);
        app.enqueue_track(1);
        app.library_filter = LibraryFilter::Queue;
        assert_eq!(app.filtered_track_indices(), vec![2, 1]);
        app.move_queue_item(0, 1);
        assert_eq!(app.filtered_track_indices(), vec![1, 2]);

        // pop_next_index prioritizes queued tracks even when shuffle is enabled
        app.shuffle = true;
        assert_eq!(app.pop_next_index(), Some(1));
        assert_eq!(app.pop_next_index(), Some(2));
        assert!(app.queue.is_empty());

        app.enqueue_track(0);
        app.remove_from_queue(0);
        assert!(app.queue.is_empty());
    }

    #[test]
    fn numeric_eq_edit_commits_and_tabs_across_active_bands() {
        let mut app = make_test_app();
        app.band_view_31 = false; // 10-band view uses TEN_BAND_INDICES

        app.begin_numeric_edit(NumericEditTarget::Band(TEN_BAND_INDICES[0]));
        app.numeric_edit_buffer = "+4,5 dB".to_string();
        assert!(app.advance_numeric_band_edit(false));
        assert!((app.dsp.bands_db[TEN_BAND_INDICES[0]] - 4.5).abs() < 1e-4);
        assert_eq!(
            app.numeric_edit_target,
            Some(NumericEditTarget::Band(TEN_BAND_INDICES[1]))
        );

        // Shift+Tab wraps backwards
        app.numeric_edit_buffer = "-2.0".to_string();
        assert!(app.advance_numeric_band_edit(true));
        assert!((app.dsp.bands_db[TEN_BAND_INDICES[1]] - (-2.0)).abs() < 1e-4);
        assert_eq!(
            app.numeric_edit_target,
            Some(NumericEditTarget::Band(TEN_BAND_INDICES[0]))
        );

        // Preamp numeric edit
        app.begin_numeric_edit(NumericEditTarget::Preamp);
        app.numeric_edit_buffer = "-3.5".to_string();
        assert!(app.commit_numeric_edit());
        assert!((app.dsp.preamp_db - (-3.5)).abs() < 1e-4);
        assert_eq!(app.numeric_edit_target, None);
    }

    #[test]
    fn eq_ab_compare_autoeq_peq_and_json_profile_import_work_live() {
        let mut app = make_test_app();
        app.dsp.bands_db[0] = 5.0;
        app.dsp.preamp_db = -4.0;

        // Copy A -> B then switch to B and modify B independently
        app.copy_eq_slot_to_other();
        assert!(app.switch_eq_slot(EqCompareSlot::B));
        assert_eq!(app.dsp.bands_db[0], 5.0);
        app.dsp.bands_db[0] = -3.0;
        app.dsp.preamp_db = 0.0;

        // Switching back to A restores original A curve
        assert!(app.switch_eq_slot(EqCompareSlot::A));
        assert_eq!(app.dsp.bands_db[0], 5.0);
        assert_eq!(app.dsp.preamp_db, -4.0);

        // AutoEQ GraphicEQ import updates 31 bands cleanly
        app.graphic_eq_text = "GraphicEQ: 20 4.0; 1k 0.0; 20k 3.0".to_string();
        app.apply_graphic_eq_import().expect("valid GraphicEQ should apply");
        assert_eq!(app.selected_preset, "AutoEQ");
        assert_eq!(app.dsp.bands_db[0], 4.0);
        assert_eq!(app.dsp.bands_db[BAND_COUNT - 1], 3.0);

        // AutoEQ ParametricEQ import auto-enables PEQ
        app.graphic_eq_text = "Preamp: -3.0 dB\nFilter 1: ON PK Fc 2000 Hz Gain 3.5 dB Q 1.2\n".to_string();
        app.apply_graphic_eq_import().expect("valid PEQ should apply");
        assert!(app.dsp.peq_enabled);
        assert_eq!(app.dsp.peq_bands.len(), 1);
        assert!((app.dsp.preamp_db - (-3.0)).abs() < 1e-4);

        // Cross-platform JSON profile import restores full DSP state
        let mut exported_dsp = DspParams::default();
        exported_dsp.crossfeed_pct = 65.0;
        exported_dsp.balance = -0.2;
        exported_dsp.mono = true;
        exported_dsp.dither_bits = 16;
        exported_dsp.bands_db[0] = 2.5;
        app.graphic_eq_text = export_profile_json("Android IEM", &exported_dsp);
        app.apply_graphic_eq_import().expect("valid JSON profile should apply");
        assert_eq!(app.selected_preset, "Android IEM");
        assert!((app.dsp.crossfeed_pct - 65.0).abs() < 1e-3);
        assert!(app.dsp.mono);
        assert_eq!(app.dsp.dither_bits, 16);

        // Cross-platform .shyntax-preset multi-preset bundle imports all presets & rejects tamper
        let mut second_dsp = DspParams::default();
        second_dsp.bands_db[17] = 5.0;
        app.graphic_eq_text = export_preset_bundle_json(&[
            ("Bundle Warm", &exported_dsp),
            ("Bundle Vocal", &second_dsp),
        ]);
        app.apply_graphic_eq_import().expect("valid .shyntax-preset bundle should import");
        assert_eq!(app.selected_preset, "Bundle Warm");
        assert!(app.custom_presets.iter().any(|(n, _)| n == "Bundle Warm"));
        assert!(app.custom_presets.iter().any(|(n, _)| n == "Bundle Vocal"));

        let tampered_bundle = app.graphic_eq_text.replacen("2.50", "9.90", 1);
        app.graphic_eq_text = tampered_bundle;
        assert!(app.apply_graphic_eq_import().is_err());

        // Invalid text fails gracefully without overwriting bands
        app.graphic_eq_text = "invalid data".to_string();
        assert!(app.apply_graphic_eq_import().is_err());
        assert_eq!(app.dsp.bands_db[0], 2.5);
    }

    #[test]
    fn remote_commands_update_volume_eq_and_presets() {
        let mut app = make_test_app();
        app.apply_remote_command(RemoteCommand::SetVolume(0.42));
        assert!((app.volume - 0.42).abs() < 1e-4);
        app.apply_remote_command(RemoteCommand::ToggleEq);
        assert!(!app.dsp.eq_enabled);
        assert!(app.apply_preset_by_name("Electronic"));
        assert_eq!(app.selected_preset, "Electronic");
    }

    #[test]
    fn decode_cover_image_decodes_valid_png_and_rejects_corrupt_bytes() {
        let img = image::RgbaImage::from_pixel(16, 16, image::Rgba([0x62, 0xD9, 0xFF, 0xFF]));
        let mut encoded = std::io::Cursor::new(Vec::new());
        image::DynamicImage::ImageRgba8(img)
            .write_to(&mut encoded, image::ImageFormat::Png)
            .unwrap();

        let decoded = decode_cover_image(encoded.get_ref(), 256).expect("PNG should decode");
        assert_eq!(decoded.size, [16, 16]);
        assert!(decode_cover_image(b"not an image", 256).is_none());
    }

    #[test]
    fn headless_ui_renders_all_tabs_and_modes_without_panic() {
        let ctx = egui::Context::default();
        apply_theme(&ctx);
        let mut app = make_test_app();
        app.ab_a = Some(10.0);
        app.ab_b = Some(45.0);
        app.enqueue_track(1);
        app.record_track_played("/music/Jazz/Midnight Blue.flac");
        app.lyrics_lines = vec![
            LyricLine {
                time_secs: Some(1.0),
                text: "First synced line".to_string(),
            },
            LyricLine {
                time_secs: Some(5.0),
                text: "Second synced line".to_string(),
            },
        ];
        app.lyrics_offset_secs = 0.5;
        app.vu_l = 0.72;
        app.vu_r = 0.65;

        let scenarios: Vec<(&str, Box<dyn FnOnce(&mut ShyntaxApp)>)> = vec![
            ("player_spectrum", Box::new(|a| {
                a.active_tab = DesktopTab::Player;
                a.vis_mode = VisualizerMode::Spectrum;
                a.library_filter = LibraryFilter::All;
            })),
            ("player_waveform_folders", Box::new(|a| {
                a.active_tab = DesktopTab::Player;
                a.vis_mode = VisualizerMode::Waveform;
                a.library_filter = LibraryFilter::Folders;
                a.selected_folder = Some("Jazz".to_string());
            })),
            ("player_recent_mostplayed", Box::new(|a| {
                a.active_tab = DesktopTab::Player;
                a.library_filter = LibraryFilter::MostPlayed;
            })),
            ("player_playlists_manager", Box::new(|a| {
                a.active_tab = DesktopTab::Player;
                a.library_filter = LibraryFilter::Playlists;
            })),
            ("player_queue_mini", Box::new(|a| {
                a.active_tab = DesktopTab::Player;
                a.library_filter = LibraryFilter::Queue;
                a.mini_mode = true;
            })),
            ("equalizer_10band_peq_and_json_io", Box::new(|a| {
                a.mini_mode = false;
                a.active_tab = DesktopTab::Equalizer;
                a.band_view_31 = false;
                a.show_graphic_eq_io = true;
                a.show_peq_editor = true;
                a.dsp.peq_enabled = true;
                a.dsp.crossfeed_pct = 60.0;
                a.dsp.dither_bits = 24;
                a.begin_numeric_edit(NumericEditTarget::Band(TEN_BAND_INDICES[2]));
            })),
            ("equalizer_31band_preamp_edit", Box::new(|a| {
                a.active_tab = DesktopTab::Equalizer;
                a.band_view_31 = true;
                a.begin_numeric_edit(NumericEditTarget::Preamp);
            })),
            ("settings_tab_full_with_lan_qr", Box::new(|a| {
                a.active_tab = DesktopTab::Settings;
                a.replay_gain_mode = 1;
                a.crossfade_secs = 2.5;
                if let Ok(srv) = LanRemoteServer::start(0) {
                    a.lan_remote_enabled = true;
                    a.lan_remote = Some(srv);
                }
            })),
        ];

        for (name, configure) in scenarios {
            configure(&mut app);
            let raw = egui::RawInput {
                screen_rect: Some(Rect::from_min_size(Pos2::ZERO, Vec2::new(1280.0, 800.0))),
                ..Default::default()
            };
            let output = ctx.run(raw, |ctx| {
                app.render_frame(ctx);
            });
            assert!(
                !output.shapes.is_empty(),
                "scenario '{name}' should emit rendered shapes"
            );
        }
    }

    #[test]
    fn gapless_peek_and_cover_art_replacement_work_cleanly() {
        let tmp = std::env::temp_dir().join(format!("shyntax_cover_ui_{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&tmp);
        std::fs::create_dir_all(&tmp).unwrap();
        let song_path = tmp.join("demo.flac");
        let img_src = tmp.join("custom_art.png");
        let fake_png = vec![0x89, b'P', b'N', b'G', 0x0D, 0x0A, 0x1A, 0x0A];
        std::fs::write(&song_path, b"").unwrap();
        std::fs::write(&img_src, &fake_png).unwrap();

        let mut app = make_test_app();
        app.tracks[0].path = song_path;
        app.current_index = Some(0);
        assert_eq!(app.peek_deterministic_next_index(), Some(1));
        app.enqueue_track(2);
        assert_eq!(app.peek_deterministic_next_index(), Some(2));

        app.replace_cover_art_from_path(&img_src);
        assert_eq!(
            app.player.current_artwork().as_deref(),
            Some(fake_png.as_slice())
        );
        assert!(tmp.join("cover.png").is_file());
        let _ = std::fs::remove_dir_all(&tmp);
    }
}
