#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

mod audio;
mod dsp;

use audio::{scan_folder, Player, Track};
use dsp::{expand_10_to_31, DspParams, BAND_COUNT, EQ_LABELS, PRESETS, TEN_BAND_INDICES, TEN_BAND_LABELS};
use eframe::egui::{
    self, Align, Color32, CornerRadius, Layout, Pos2, Rect, RichText, ScrollArea, Sense, Slider,
    Stroke, Vec2,
};
use std::path::PathBuf;
use std::time::Duration;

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
    visuals.selection.stroke = Stroke::new(1.0, ICE_BLUE);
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
}

impl ShyntaxApp {
    fn new() -> Self {
        let player = Player::new();
        let status = match &player.output_error {
            Some(err) => format!("Audio output unavailable: {err}"),
            None => "Enter a music folder path and click Scan".to_string(),
        };
        let default_folder = std::env::var("HOME")
            .map(|h| format!("{h}/Music"))
            .unwrap_or_else(|_| ".".to_string());
        Self {
            player,
            folder_input: default_folder,
            search: String::new(),
            tracks: Vec::new(),
            current_index: None,
            status,
            volume: 0.85,
            speed: 1.0,
            pitch_semitones: 0.0,
            dsp: DspParams::default(),
            band_view_31: true,
            selected_preset: "Flat".to_string(),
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

    fn play_next(&mut self) {
        if self.tracks.is_empty() {
            return;
        }
        let next = match self.current_index {
            Some(i) => (i + 1) % self.tracks.len(),
            None => 0,
        };
        self.play_index(next);
    }

    fn sync_dsp(&self) {
        self.player.set_dsp(self.dsp.clone());
    }
}

impl eframe::App for ShyntaxApp {
    fn update(&mut self, ctx: &egui::Context, _frame: &mut eframe::Frame) {
        let info = self.player.info();
        if info.finished && self.current_index.is_some() && self.tracks.len() > 1 {
            self.play_next();
        }
        if self.player.is_playing() {
            ctx.request_repaint_after(Duration::from_millis(100));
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
                });
                ui.add_space(4.0);
                ui.add(
                    egui::TextEdit::singleline(&mut self.search)
                        .hint_text("Search tracks...")
                        .desired_width(f32::INFINITY),
                );
                ui.add_space(6.0);

                let needle = self.search.to_lowercase();
                let mut clicked = None;
                ScrollArea::vertical().show(ui, |ui| {
                    for (i, track) in self.tracks.iter().enumerate() {
                        if !needle.is_empty() && !track.title.to_lowercase().contains(&needle) {
                            continue;
                        }
                        let active = self.current_index == Some(i);
                        let label = format!("{}  [{}]", track.title, track.ext);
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
                    }
                });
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
                                .map(|t| (t.title.as_str(), t.ext.as_str()))
                                .unwrap_or(("No track loaded", "—"));
                            ui.horizontal(|ui| {
                                ui.vertical(|ui| {
                                    ui.label(
                                        RichText::new("NOW PLAYING")
                                            .color(ICE_BLUE)
                                            .strong()
                                            .size(10.0),
                                    );
                                    ui.label(
                                        RichText::new(title)
                                            .color(Color32::WHITE)
                                            .strong()
                                            .size(20.0),
                                    );
                                    let fmt_info = if self.current_index.is_some() {
                                        format!(
                                            "{ext} • {} Hz • {} ch",
                                            info.sample_rate, info.source_channels
                                        )
                                    } else {
                                        "Select a track from the library".to_string()
                                    };
                                    ui.label(RichText::new(fmt_info).color(MUTED).size(12.0));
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
                                    if self.current_index.is_none() && !self.tracks.is_empty() {
                                        self.play_index(0);
                                    } else {
                                        self.player.set_playing(!playing);
                                    }
                                }
                                if ui.button("Next ⏭").clicked() {
                                    self.play_next();
                                }
                                ui.separator();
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

                            ui.add_space(8.0);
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
                                ui.label(RichText::new("Pitch (varispeed)").color(MUTED));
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

                            ui.add_space(6.0);
                            ui.horizontal_wrapped(|ui| {
                                ui.label(RichText::new("Presets:").color(MUTED));
                                for (name, curve) in PRESETS {
                                    let sel = self.selected_preset == *name;
                                    if ui.selectable_label(sel, *name).clicked() {
                                        self.dsp.bands_db = expand_10_to_31(curve);
                                        self.selected_preset = (*name).to_string();
                                        dsp_dirty = true;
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

                            if dsp_dirty {
                                self.sync_dsp();
                            }
                        });
                });
            });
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
            Stroke::new(1.0, Color32::from_white_alpha(20)),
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
    painter.add(egui::Shape::line(pts, Stroke::new(2.2, ICE_BLUE)));
}

fn fmt_time(secs: f64) -> String {
    let s = secs.max(0.0).floor() as u64;
    format!("{:02}:{:02}", s / 60, s % 60)
}
