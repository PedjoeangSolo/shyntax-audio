//! Pure-Rust audio decoding (symphonia), library scanning, and cpal playback engine.

use crate::dsp::{DspEngine, DspParams};
use cpal::traits::{DeviceTrait, HostTrait, StreamTrait};
use cpal::{SampleFormat, Stream, StreamConfig};
use std::fs::{self, File};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use symphonia::core::audio::SampleBuffer;
use symphonia::core::codecs::{DecoderOptions, CODEC_TYPE_NULL};
use symphonia::core::errors::Error as SymphoniaError;
use symphonia::core::formats::FormatOptions;
use symphonia::core::io::MediaSourceStream;
use symphonia::core::meta::MetadataOptions;
use symphonia::core::probe::Hint;

const SUPPORTED_EXTS: &[&str] = &["mp3", "flac", "wav", "m4a", "aac", "ogg", "opus", "aif", "aiff"];

#[derive(Clone, Debug)]
pub struct Track {
    pub path: PathBuf,
    pub title: String,
    pub ext: String,
}

#[derive(Clone, Debug)]
pub struct PlaybackInfo {
    pub sample_rate: u32,
    pub source_channels: usize,
    pub duration_secs: f64,
    pub position_secs: f64,
    pub finished: bool,
}

pub const VIS_SAMPLES: usize = 256;

struct AudioState {
    /// Interleaved stereo f32 PCM.
    /// shortcut: decodes whole track into memory, stream via ring buffer when playing huge lossless files.
    samples: Vec<f32>,
    sample_rate: u32,
    source_channels: usize,
    /// Current playback frame position (fractional for varispeed resampling).
    frame_pos: f64,
    playing: bool,
    volume: f32,
    /// shortcut: varispeed links speed and pitch together, add WSOLA/phase vocoder for independent control.
    speed: f32,
    pitch_semitones: f32,
    finished: bool,
    dsp_params: DspParams,
    vis_ring: [f32; VIS_SAMPLES],
    vis_write: usize,
}

impl Default for AudioState {
    fn default() -> Self {
        Self {
            samples: Vec::new(),
            sample_rate: 44_100,
            source_channels: 2,
            frame_pos: 0.0,
            playing: false,
            volume: 0.85,
            speed: 1.0,
            pitch_semitones: 0.0,
            finished: false,
            dsp_params: DspParams::default(),
            vis_ring: [0.0; VIS_SAMPLES],
            vis_write: 0,
        }
    }
}

pub struct Player {
    state: Arc<Mutex<AudioState>>,
    _stream: Option<Stream>,
    has_output: AtomicBool,
    pub output_error: Option<String>,
}

impl Player {
    pub fn new() -> Self {
        let state = Arc::new(Mutex::new(AudioState::default()));
        let (stream, output_error) = match Self::build_stream(Arc::clone(&state)) {
            Ok(s) => (Some(s), None),
            Err(e) => (None, Some(e)),
        };
        let has_output = AtomicBool::new(stream.is_some());
        Self {
            state,
            _stream: stream,
            has_output,
            output_error,
        }
    }

    pub fn has_output(&self) -> bool {
        self.has_output.load(Ordering::Relaxed)
    }

    fn build_stream(state: Arc<Mutex<AudioState>>) -> Result<Stream, String> {
        let host = cpal::default_host();
        let device = host
            .default_output_device()
            .ok_or_else(|| "No default audio output device found".to_string())?;
        let supported = device
            .default_output_config()
            .map_err(|e| format!("Failed to get output config: {e}"))?;
        let sample_format = supported.sample_format();
        let config: StreamConfig = supported.into();
        let out_rate = config.sample_rate.0;
        let out_channels = config.channels as usize;

        let mut dsp = DspEngine::new(out_rate);

        let err_fn = |err| eprintln!("SHYNTAX audio output error: {err}");
        let stream = match sample_format {
            SampleFormat::F32 => device.build_output_stream(
                &config,
                move |data: &mut [f32], _| fill_buffer(data, out_channels, out_rate, &state, &mut dsp),
                err_fn,
                None,
            ),
            SampleFormat::I16 => device.build_output_stream(
                &config,
                move |data: &mut [i16], _| {
                    let mut tmp = vec![0.0_f32; data.len()];
                    fill_buffer(&mut tmp, out_channels, out_rate, &state, &mut dsp);
                    for (dst, src) in data.iter_mut().zip(tmp.iter()) {
                        *dst = (src.clamp(-1.0, 1.0) * i16::MAX as f32) as i16;
                    }
                },
                err_fn,
                None,
            ),
            SampleFormat::U16 => device.build_output_stream(
                &config,
                move |data: &mut [u16], _| {
                    let mut tmp = vec![0.0_f32; data.len()];
                    fill_buffer(&mut tmp, out_channels, out_rate, &state, &mut dsp);
                    for (dst, src) in data.iter_mut().zip(tmp.iter()) {
                        *dst = ((src.clamp(-1.0, 1.0) * 0.5 + 0.5) * u16::MAX as f32) as u16;
                    }
                },
                err_fn,
                None,
            ),
            other => return Err(format!("Unsupported output sample format: {other:?}")),
        }
        .map_err(|e| format!("Failed to build output stream: {e}"))?;

        stream
            .play()
            .map_err(|e| format!("Failed to start output stream: {e}"))?;
        Ok(stream)
    }

    pub fn load_file(&self, path: &Path) -> Result<(), String> {
        let (samples, sample_rate, source_channels) = decode_to_stereo_f32(path)?;
        let mut st = self.state.lock().unwrap();
        st.samples = samples;
        st.sample_rate = sample_rate;
        st.source_channels = source_channels;
        st.frame_pos = 0.0;
        st.finished = false;
        st.playing = true;
        Ok(())
    }

    pub fn set_playing(&self, playing: bool) {
        let mut st = self.state.lock().unwrap();
        if playing && st.finished {
            st.frame_pos = 0.0;
            st.finished = false;
        }
        st.playing = playing;
    }

    pub fn is_playing(&self) -> bool {
        self.state.lock().unwrap().playing
    }

    pub fn set_volume(&self, volume: f32) {
        self.state.lock().unwrap().volume = volume.clamp(0.0, 1.0);
    }

    pub fn set_speed(&self, speed: f32) {
        self.state.lock().unwrap().speed = speed.clamp(0.5, 2.0);
    }

    pub fn set_pitch_semitones(&self, semitones: f32) {
        self.state.lock().unwrap().pitch_semitones = semitones.clamp(-12.0, 12.0);
    }

    pub fn set_dsp(&self, params: DspParams) {
        self.state.lock().unwrap().dsp_params = params;
    }

    pub fn seek_secs(&self, secs: f64) {
        let mut st = self.state.lock().unwrap();
        let total_frames = st.samples.len() / 2;
        if total_frames == 0 || st.sample_rate == 0 {
            return;
        }
        let target = (secs * st.sample_rate as f64).clamp(0.0, total_frames.saturating_sub(1) as f64);
        st.frame_pos = target;
        st.finished = false;
    }

    pub fn info(&self) -> PlaybackInfo {
        let st = self.state.lock().unwrap();
        let total_frames = st.samples.len() / 2;
        let sr = st.sample_rate.max(1) as f64;
        PlaybackInfo {
            sample_rate: st.sample_rate,
            source_channels: st.source_channels,
            duration_secs: total_frames as f64 / sr,
            position_secs: (st.frame_pos / sr).min(total_frames as f64 / sr),
            finished: st.finished,
        }
    }

    pub fn visualizer_samples(&self) -> [f32; VIS_SAMPLES] {
        let st = self.state.lock().unwrap();
        let mut out = [0.0; VIS_SAMPLES];
        let start = st.vis_write;
        for (i, slot) in out.iter_mut().enumerate() {
            *slot = st.vis_ring[(start + i) % VIS_SAMPLES];
        }
        out
    }
}

/// Compute normalized spectrum bar heights (0.0..=1.0) using a Hann-windowed DFT.
pub fn compute_spectrum_bars(samples: &[f32; VIS_SAMPLES], out: &mut [f32]) {
    let bars = out.len();
    if bars == 0 {
        return;
    }
    let n = VIS_SAMPLES as f32;
    let max_bin = (VIS_SAMPLES / 2) as f32;
    for (b, slot) in out.iter_mut().enumerate() {
        let t = b as f32 / bars as f32;
        // Exponential spacing gives bass/midrange more visual resolution than linear bins.
        let bin = (1.0 + t * t * (max_bin - 2.0)).clamp(1.0, max_bin - 1.0);
        let w = 2.0 * std::f32::consts::PI * bin / n;
        let (mut re, mut im) = (0.0_f32, 0.0_f32);
        for (i, &s) in samples.iter().enumerate() {
            let i_f = i as f32;
            let hann = 0.5 * (1.0 - (2.0 * std::f32::consts::PI * i_f / (n - 1.0)).cos());
            let x = s * hann;
            let angle = w * i_f;
            re += x * angle.cos();
            im -= x * angle.sin();
        }
        let mag = (re * re + im * im).sqrt() / (n * 0.25);
        // Gentle dB-like compression for readable peaks.
        *slot = (mag.max(1e-5).log10() * 0.5 + 1.0).clamp(0.0, 1.0);
    }
}

pub fn varispeed_step(src_rate: u32, out_rate: u32, speed: f32, pitch_semitones: f32) -> f64 {
    let pitch_ratio = 2.0_f64.powf(pitch_semitones.clamp(-12.0, 12.0) as f64 / 12.0);
    let rate_ratio = src_rate as f64 / out_rate.max(1) as f64;
    (rate_ratio * speed.clamp(0.5, 2.0) as f64 * pitch_ratio).max(0.05)
}

fn fill_buffer(
    output: &mut [f32],
    out_channels: usize,
    out_rate: u32,
    state: &Arc<Mutex<AudioState>>,
    dsp: &mut DspEngine,
) {
    output.fill(0.0);
    if out_channels == 0 {
        return;
    }

    let mut st = match state.try_lock() {
        Ok(guard) => guard,
        Err(_) => return,
    };

    if !st.playing || st.samples.is_empty() {
        dsp.reset();
        st.vis_ring.fill(0.0);
        return;
    }

    dsp.set_sample_rate(out_rate);
    dsp.update(&st.dsp_params);

    let step = varispeed_step(st.sample_rate, out_rate, st.speed, st.pitch_semitones);
    let volume = st.volume;
    let total_frames = st.samples.len() / 2;
    let mut pos = st.frame_pos;
    let mut vis_write = st.vis_write;
    let mut ended = false;

    for frame in output.chunks_mut(out_channels) {
        let idx = pos.floor() as usize;
        if idx >= total_frames {
            ended = true;
            break;
        }
        let next = (idx + 1).min(total_frames - 1);
        let frac = (pos - idx as f64) as f32;

        let l0 = st.samples[idx * 2];
        let r0 = st.samples[idx * 2 + 1];
        let l1 = st.samples[next * 2];
        let r1 = st.samples[next * 2 + 1];

        let l = (l0 + (l1 - l0) * frac) * volume;
        let r = (r0 + (r1 - r0) * frac) * volume;
        let (dl, dr) = dsp.process_frame(l, r);
        let mono = (dl + dr) * 0.5;
        st.vis_ring[vis_write] = mono;
        vis_write = (vis_write + 1) % VIS_SAMPLES;

        if out_channels == 1 {
            frame[0] = mono;
        } else {
            frame[0] = dl;
            frame[1] = dr;
            for ch in &mut frame[2..] {
                *ch = 0.0;
            }
        }
        pos += step;
    }

    st.frame_pos = pos;
    st.vis_write = vis_write;
    if ended {
        st.playing = false;
        st.finished = true;
        st.vis_ring.fill(0.0);
    }
}

pub fn decode_to_stereo_f32(path: &Path) -> Result<(Vec<f32>, u32, usize), String> {
    let file = File::open(path).map_err(|e| format!("Cannot open {}: {e}", path.display()))?;
    let mss = MediaSourceStream::new(Box::new(file), Default::default());

    let mut hint = Hint::new();
    if let Some(ext) = path.extension().and_then(|e| e.to_str()) {
        hint.with_extension(ext);
    }

    let probed = symphonia::default::get_probe()
        .format(&hint, mss, &FormatOptions::default(), &MetadataOptions::default())
        .map_err(|e| format!("Unsupported format: {e}"))?;

    let mut format = probed.format;
    let track = format
        .tracks()
        .iter()
        .find(|t| t.codec_params.codec != CODEC_TYPE_NULL)
        .ok_or_else(|| "No supported audio track found".to_string())?;
    let track_id = track.id;
    let sample_rate = track.codec_params.sample_rate.unwrap_or(44_100);
    let source_channels = track
        .codec_params
        .channels
        .map(|c| c.count())
        .unwrap_or(2);

    let mut decoder = symphonia::default::get_codecs()
        .make(&track.codec_params, &DecoderOptions::default())
        .map_err(|e| format!("Failed to create decoder: {e}"))?;

    let mut out: Vec<f32> = Vec::new();
    let mut sample_buf: Option<SampleBuffer<f32>> = None;

    loop {
        let packet = match format.next_packet() {
            Ok(p) => p,
            Err(SymphoniaError::IoError(err)) if err.kind() == std::io::ErrorKind::UnexpectedEof => {
                break;
            }
            Err(SymphoniaError::ResetRequired) => break,
            Err(e) => return Err(format!("Read error: {e}")),
        };
        if packet.track_id() != track_id {
            continue;
        }
        let decoded = match decoder.decode(&packet) {
            Ok(d) => d,
            Err(SymphoniaError::DecodeError(_)) => continue,
            Err(e) => return Err(format!("Decode error: {e}")),
        };

        let spec = *decoded.spec();
        let ch_count = spec.channels.count().max(1);
        let buf = sample_buf.get_or_insert_with(|| {
            SampleBuffer::<f32>::new(decoded.capacity() as u64, spec)
        });
        buf.copy_interleaved_ref(decoded);
        let samples = buf.samples();
        for frame in samples.chunks_exact(ch_count) {
            let l = frame[0];
            let r = if ch_count > 1 { frame[1] } else { l };
            out.push(l);
            out.push(r);
        }
    }

    if out.is_empty() {
        return Err("File decoded to zero audio samples".to_string());
    }
    Ok((out, sample_rate, source_channels))
}

pub fn scan_folder(root: &Path) -> Vec<Track> {
    let mut tracks = Vec::new();
    scan_dir(root, 0, &mut tracks);
    tracks.sort_by(|a, b| a.title.to_lowercase().cmp(&b.title.to_lowercase()));
    tracks
}

pub fn is_supported_audio(path: &Path) -> bool {
    path.extension()
        .and_then(|e| e.to_str())
        .map(|ext| SUPPORTED_EXTS.contains(&ext.to_lowercase().as_str()))
        .unwrap_or(false)
}

fn scan_dir(dir: &Path, depth: usize, out: &mut Vec<Track>) {
    if depth > 6 {
        return;
    }
    let Ok(entries) = fs::read_dir(dir) else {
        return;
    };
    for entry in entries.flatten() {
        let path = entry.path();
        if path.is_dir() {
            scan_dir(&path, depth + 1, out);
            continue;
        }
        if !is_supported_audio(&path) {
            continue;
        }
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
        out.push(Track { path, title, ext });
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn varispeed_step_scales_with_speed_and_pitch() {
        let base = varispeed_step(44_100, 44_100, 1.0, 0.0);
        assert!((base - 1.0).abs() < 1e-6);

        let double_speed = varispeed_step(44_100, 44_100, 2.0, 0.0);
        assert!((double_speed - 2.0).abs() < 1e-6);

        let octave_up = varispeed_step(44_100, 44_100, 1.0, 12.0);
        assert!((octave_up - 2.0).abs() < 1e-6);

        let octave_down = varispeed_step(44_100, 44_100, 1.0, -12.0);
        assert!((octave_down - 0.5).abs() < 1e-6);
    }

    #[test]
    fn scan_folder_filters_supported_audio_extensions() {
        let tmp = std::env::temp_dir().join(format!("shyntax_scan_test_{}", std::process::id()));
        let _ = fs::remove_dir_all(&tmp);
        fs::create_dir_all(&tmp).unwrap();
        fs::write(tmp.join("song.flac"), b"").unwrap();
        fs::write(tmp.join("notes.txt"), b"").unwrap();
        fs::write(tmp.join("track.MP3"), b"").unwrap();

        let found = scan_folder(&tmp);
        let _ = fs::remove_dir_all(&tmp);

        assert_eq!(found.len(), 2);
        assert_eq!(found[0].title, "song");
        assert_eq!(found[0].ext, "FLAC");
        assert_eq!(found[1].title, "track");
        assert_eq!(found[1].ext, "MP3");
    }

    #[test]
    fn spectrum_bars_detects_signal_and_stays_bounded() {
        let silence = [0.0_f32; VIS_SAMPLES];
        let mut quiet_bars = [0.0_f32; 32];
        compute_spectrum_bars(&silence, &mut quiet_bars);
        assert!(quiet_bars.iter().all(|&v| v == 0.0));

        let mut tone = [0.0_f32; VIS_SAMPLES];
        for (i, slot) in tone.iter_mut().enumerate() {
            *slot = (2.0 * std::f32::consts::PI * 16.0 * i as f32 / VIS_SAMPLES as f32).sin() * 0.8;
        }
        let mut bars = [0.0_f32; 32];
        compute_spectrum_bars(&tone, &mut bars);
        let peak = bars.iter().copied().fold(0.0_f32, f32::max);
        assert!(peak > 0.5, "expected visible peak, got {peak}");
        assert!(bars.iter().all(|&v| v.is_finite() && (0.0..=1.0).contains(&v)));
    }
}
