//! Pure-Rust audio decoding (symphonia), library scanning, and cpal playback engine.

use crate::dsp::{DspEngine, DspParams};
use crate::stretch::TimePitchShifter;
#[cfg(windows)]
use crate::wasapi_exclusive::ExclusiveHandle;
use cpal::traits::{DeviceTrait, HostTrait, StreamTrait};
use cpal::{SampleFormat, Stream, StreamConfig};
use std::fs::{self, File};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use symphonia::core::audio::{AudioBufferRef, SampleBuffer};
use symphonia::core::codecs::{Decoder, DecoderOptions, CODEC_TYPE_NULL};
use symphonia::core::errors::Error as SymphoniaError;
use symphonia::core::formats::{FormatOptions, FormatReader};
use symphonia::core::io::MediaSourceStream;
use symphonia::core::meta::{MetadataOptions, StandardTagKey};
use symphonia::core::probe::Hint;

const SUPPORTED_EXTS: &[&str] = &["mp3", "flac", "wav", "m4a", "aac", "ogg", "opus", "aif", "aiff"];

/// Interleaved stereo PCM preserving source integer bit depth for bit-perfect output.
#[derive(Clone, Debug)]
pub enum RawPcm {
    Int16(Vec<i16>),
    /// 24-bit signed samples stored left-aligned in i32 (lower byte 0).
    Int24(Vec<i32>),
    Int32(Vec<i32>),
    Float32(Vec<f32>),
}

impl RawPcm {
    pub fn total_frames(&self) -> usize {
        match self {
            RawPcm::Int16(v) => v.len() / 2,
            RawPcm::Int24(v) => v.len() / 2,
            RawPcm::Int32(v) => v.len() / 2,
            RawPcm::Float32(v) => v.len() / 2,
        }
    }

    pub fn bit_depth(&self) -> u16 {
        match self {
            RawPcm::Int16(_) => 16,
            RawPcm::Int24(_) => 24,
            RawPcm::Int32(_) | RawPcm::Float32(_) => 32,
        }
    }

    pub fn to_stereo_f32(&self) -> Vec<f32> {
        match self {
            RawPcm::Int16(v) => v.iter().map(|&s| s as f32 / 32768.0).collect(),
            RawPcm::Int24(v) | RawPcm::Int32(v) => {
                v.iter().map(|&s| s as f32 / 2_147_483_648.0).collect()
            }
            RawPcm::Float32(v) => v.clone(),
        }
    }
}

#[derive(Clone, Debug)]
pub struct Track {
    pub path: PathBuf,
    pub title: String,
    pub ext: String,
    pub folder: String,
}

#[derive(Clone, Debug, Default)]
pub struct TrackMeta {
    pub artist: String,
    pub album: String,
    pub artwork: Option<Arc<[u8]>>,
    pub replaygain_track_gain_db: Option<f32>,
    pub replaygain_album_gain_db: Option<f32>,
    pub replaygain_track_peak: Option<f32>,
}

/// Compute linear gain multiplier and active dB for ReplayGain (0=Off, 1=Track, 2=Album)
/// with peak headroom protection so ReplayGain never introduces digital clipping.
pub fn effective_replay_gain(meta: &TrackMeta, mode: u8) -> (f32, Option<f32>) {
    let gain_db = match mode {
        1 => meta.replaygain_track_gain_db.or(meta.replaygain_album_gain_db),
        2 => meta.replaygain_album_gain_db.or(meta.replaygain_track_gain_db),
        _ => None,
    };
    let Some(db) = gain_db else {
        return (1.0, None);
    };
    let clamped_db = db.clamp(-18.0, 12.0);
    let mut lin = 10.0_f32.powf(clamped_db / 20.0);
    if let Some(peak) = meta.replaygain_track_peak {
        if peak.is_finite() && peak > 0.01 && lin * peak > 0.99 {
            lin = 0.99 / peak;
        }
    }
    let eff_db = 20.0 * lin.max(1e-4).log10();
    (lin, Some(eff_db))
}

pub fn list_output_devices() -> Vec<String> {
    #[cfg(windows)]
    {
        crate::wasapi_exclusive::list_output_devices()
    }
    #[cfg(not(windows))]
    {
        let host = cpal::default_host();
        let Ok(devs) = host.output_devices() else {
            return Vec::new();
        };
        let mut names = Vec::new();
        for d in devs {
            if let Ok(name) = d.name() {
                if !name.is_empty() && !names.contains(&name) {
                    names.push(name);
                }
            }
        }
        names
    }
}

#[derive(Clone, Debug)]
pub struct PlaybackInfo {
    pub sample_rate: u32,
    pub bit_depth: u16,
    pub source_channels: usize,
    pub duration_secs: f64,
    pub position_secs: f64,
    pub finished: bool,
    pub output_mode: String,
    pub is_exclusive_active: bool,
    pub artist: String,
    pub album: String,
    pub peak_l: f32,
    pub peak_r: f32,
    pub replay_gain_db: Option<f32>,
}

pub const VIS_SAMPLES: usize = 256;

struct AudioState {
    /// Interleaved stereo f32 PCM for shared mode (cpal + DSP), filled progressively by streaming decoder.
    samples: Vec<f32>,
    /// Hint for total track frames while progressive streaming decoder is still appending packets.
    total_frames_hint: usize,
    /// True while a background streaming decoder thread is still appending samples for the active track.
    decoding_stream: bool,
    sample_rate: u32,
    bit_depth: u16,
    source_channels: usize,
    meta: TrackMeta,
    /// Current playback frame position (advances strictly by speed).
    frame_pos: f64,
    playing: bool,
    volume: f32,
    speed: f32,
    pitch_semitones: f32,
    replay_gain_mode: u8,
    crossfade_secs: f32,
    fade_out_tail: Vec<f32>,
    fade_out_pos: usize,
    fade_in_total: usize,
    fade_in_pos: usize,
    finished: bool,
    dsp_params: DspParams,
    vis_ring: [f32; VIS_SAMPLES],
    vis_write: usize,
    peak_l: f32,
    peak_r: f32,
}

impl Default for AudioState {
    fn default() -> Self {
        Self {
            samples: Vec::new(),
            total_frames_hint: 0,
            decoding_stream: false,
            sample_rate: 44_100,
            bit_depth: 16,
            source_channels: 2,
            meta: TrackMeta::default(),
            frame_pos: 0.0,
            playing: false,
            volume: 0.85,
            speed: 1.0,
            pitch_semitones: 0.0,
            replay_gain_mode: 0,
            crossfade_secs: 0.0,
            fade_out_tail: Vec::new(),
            fade_out_pos: 0,
            fade_in_total: 0,
            fade_in_pos: 0,
            finished: false,
            dsp_params: DspParams::default(),
            vis_ring: [0.0; VIS_SAMPLES],
            vis_write: 0,
            peak_l: 0.0,
            peak_r: 0.0,
        }
    }
}

type DecodedTrackCache = (PathBuf, RawPcm, u32, usize, TrackMeta);

pub struct Player {
    state: Arc<Mutex<AudioState>>,
    stream: Mutex<Option<Stream>>,
    has_output: AtomicBool,
    pub output_error: Option<String>,
    selected_device: Mutex<Option<String>>,
    bit_perfect: Mutex<bool>,
    raw_pcm: Mutex<Option<Arc<RawPcm>>>,
    current_path: Mutex<Option<PathBuf>>,
    track_gen: Arc<AtomicU64>,
    predecoded_next: Arc<Mutex<Option<DecodedTrackCache>>>,
    predecoding_path: Arc<Mutex<Option<PathBuf>>>,
    exclusive_error: Arc<Mutex<Option<String>>>,
    #[cfg(windows)]
    exclusive: Mutex<Option<ExclusiveHandle>>,
    #[cfg(windows)]
    exclusive_vis: Arc<Mutex<[f32; VIS_SAMPLES]>>,
}

impl Player {
    pub fn new() -> Self {
        let state = Arc::new(Mutex::new(AudioState::default()));
        let (stream, output_error) = match Self::build_stream(Arc::clone(&state), None) {
            Ok(s) => (Some(s), None),
            Err(e) => (None, Some(e)),
        };
        let has_output = AtomicBool::new(stream.is_some());
        Self {
            state,
            stream: Mutex::new(stream),
            has_output,
            output_error,
            selected_device: Mutex::new(None),
            bit_perfect: Mutex::new(false),
            raw_pcm: Mutex::new(None),
            current_path: Mutex::new(None),
            track_gen: Arc::new(AtomicU64::new(0)),
            predecoded_next: Arc::new(Mutex::new(None)),
            predecoding_path: Arc::new(Mutex::new(None)),
            exclusive_error: Arc::new(Mutex::new(None)),
            #[cfg(windows)]
            exclusive: Mutex::new(None),
            #[cfg(windows)]
            exclusive_vis: Arc::new(Mutex::new([0.0; VIS_SAMPLES])),
        }
    }

    #[cfg(test)]
    pub fn new_headless() -> Self {
        Self {
            state: Arc::new(Mutex::new(AudioState::default())),
            stream: Mutex::new(None),
            has_output: AtomicBool::new(false),
            output_error: None,
            selected_device: Mutex::new(None),
            bit_perfect: Mutex::new(false),
            raw_pcm: Mutex::new(None),
            current_path: Mutex::new(None),
            track_gen: Arc::new(AtomicU64::new(0)),
            predecoded_next: Arc::new(Mutex::new(None)),
            predecoding_path: Arc::new(Mutex::new(None)),
            exclusive_error: Arc::new(Mutex::new(None)),
            #[cfg(windows)]
            exclusive: Mutex::new(None),
            #[cfg(windows)]
            exclusive_vis: Arc::new(Mutex::new([0.0; VIS_SAMPLES])),
        }
    }

    pub fn has_output(&self) -> bool {
        self.has_output.load(Ordering::Relaxed)
    }

    pub fn set_output_device(&self, name: Option<String>) -> Result<(), String> {
        let clean = name.filter(|s| !s.trim().is_empty());
        *self.selected_device.lock().unwrap() = clean.clone();

        match Self::build_stream(Arc::clone(&self.state), clean.as_deref()) {
            Ok(s) => {
                *self.stream.lock().unwrap() = Some(s);
                self.has_output.store(true, Ordering::Relaxed);
            }
            Err(e) => {
                *self.stream.lock().unwrap() = None;
                self.has_output.store(false, Ordering::Relaxed);
                return Err(e);
            }
        }

        // If Bit-Perfect is active, reopen the exclusive stream on the new device.
        let bp = *self.bit_perfect.lock().unwrap();
        if bp {
            self.set_bit_perfect(true)?;
        }
        Ok(())
    }

    fn build_stream(
        state: Arc<Mutex<AudioState>>,
        device_name: Option<&str>,
    ) -> Result<Stream, String> {
        let host = cpal::default_host();
        let device = device_name
            .and_then(|target| {
                host.output_devices()
                    .ok()?
                    .find(|d| d.name().ok().as_deref() == Some(target))
            })
            .or_else(|| host.default_output_device())
            .ok_or_else(|| "No audio output device found".to_string())?;
        let supported = device
            .default_output_config()
            .map_err(|e| format!("Failed to get output config: {e}"))?;
        let sample_format = supported.sample_format();
        let config: StreamConfig = supported.into();
        let out_rate = config.sample_rate.0;
        let out_channels = config.channels as usize;

        let mut dsp = DspEngine::new(out_rate);
        let mut shifter = TimePitchShifter::new();

        let err_fn = |err| eprintln!("SHYNTAX audio output error: {err}");
        let stream = match sample_format {
            SampleFormat::F32 => device.build_output_stream(
                &config,
                move |data: &mut [f32], _| {
                    fill_buffer(data, out_channels, out_rate, &state, &mut dsp, &mut shifter)
                },
                err_fn,
                None,
            ),
            SampleFormat::I16 => device.build_output_stream(
                &config,
                move |data: &mut [i16], _| {
                    let mut tmp = vec![0.0_f32; data.len()];
                    fill_buffer(&mut tmp, out_channels, out_rate, &state, &mut dsp, &mut shifter);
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
                    fill_buffer(&mut tmp, out_channels, out_rate, &state, &mut dsp, &mut shifter);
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

    pub fn set_bit_perfect(&self, enabled: bool) -> Result<(), String> {
        *self.bit_perfect.lock().unwrap() = enabled;
        *self.exclusive_error.lock().unwrap() = None;

        #[cfg(windows)]
        {
            if enabled {
                let mut raw = self.raw_pcm.lock().unwrap().clone();
                if raw.is_none() {
                    if let Some(path) = self.current_path.lock().unwrap().clone() {
                        if let Ok((pcm, _, _, _)) = decode_track(&path) {
                            let arc = Arc::new(pcm);
                            *self.raw_pcm.lock().unwrap() = Some(Arc::clone(&arc));
                            raw = Some(arc);
                        }
                    }
                }
                if let Some(pcm) = raw {
                    let (sr, pos_frame, was_playing) = {
                        let mut st = self.state.lock().unwrap();
                        let sr = st.sample_rate;
                        let pos = st.frame_pos.max(0.0) as u64;
                        let was_playing = st.playing;
                        st.playing = false;
                        (sr, pos, was_playing)
                    };
                    // Drop any previous exclusive handle before opening a new one.
                    *self.exclusive.lock().unwrap() = None;
                    let dev_name = self.selected_device.lock().unwrap().clone();
                    let handle = ExclusiveHandle::start(
                        pcm,
                        sr,
                        dev_name,
                        Arc::clone(&self.exclusive_vis),
                        Arc::clone(&self.exclusive_error),
                    )?;
                    handle.seek_frame(pos_frame);
                    handle.set_playing(was_playing);
                    *self.exclusive.lock().unwrap() = Some(handle);
                }
                Ok(())
            } else {
                let resume_pos = {
                    let mut ex = self.exclusive.lock().unwrap();
                    let pos = ex.as_ref().map(|h| h.position_frame());
                    *ex = None;
                    pos
                };
                if let Some(pos) = resume_pos {
                    let mut st = self.state.lock().unwrap();
                    st.frame_pos = pos as f64;
                }
                Ok(())
            }
        }

        #[cfg(not(windows))]
        {
            if enabled {
                Err("WASAPI Exclusive Bit-Perfect is only available on Windows".to_string())
            } else {
                Ok(())
            }
        }
    }

    /// Background pre-decoder for the upcoming track so transitions are instant (0 ms gapless).
    pub fn predecode_next(&self, path: PathBuf) {
        if let Some((cached, ..)) = self.predecoded_next.lock().unwrap().as_ref() {
            if cached == &path {
                return;
            }
        }
        {
            let mut in_flight = self.predecoding_path.lock().unwrap();
            if in_flight.as_ref() == Some(&path) {
                return;
            }
            *in_flight = Some(path.clone());
        }
        let cache = Arc::clone(&self.predecoded_next);
        let in_flight = Arc::clone(&self.predecoding_path);
        std::thread::spawn(move || {
            let res = decode_track(&path);
            if let Ok((raw, sr, ch, meta)) = res {
                let still_wanted = in_flight.lock().unwrap().as_ref() == Some(&path);
                if still_wanted {
                    *cache.lock().unwrap() = Some((path.clone(), raw, sr, ch, meta));
                }
            }
            let mut guard = in_flight.lock().unwrap();
            if guard.as_ref() == Some(&path) {
                *guard = None;
            }
        });
    }

    /// Returns true if `path` is already pre-decoded in memory for 0 ms gapless switch.
    pub fn is_predecoded(&self, path: &Path) -> bool {
        self.predecoded_next
            .lock()
            .unwrap()
            .as_ref()
            .is_some_and(|(p, ..)| p == path)
    }

    /// Reload artwork for the currently loaded track (e.g. after user replaces cover art).
    pub fn set_current_artwork(&self, bytes: Option<Arc<[u8]>>) {
        self.state.lock().unwrap().meta.artwork = bytes;
    }

    fn apply_loaded_shared_state(
        st: &mut AudioState,
        f32_samples: Vec<f32>,
        total_frames_hint: usize,
        decoding_stream: bool,
        sample_rate: u32,
        bit_depth: u16,
        source_channels: usize,
        meta: TrackMeta,
    ) {
        // Capture smooth crossfade tail from outgoing track when crossfade is enabled
        st.fade_out_tail.clear();
        st.fade_out_pos = 0;
        st.fade_in_total = 0;
        st.fade_in_pos = 0;
        let expected_frames = (f32_samples.len() / 2).max(total_frames_hint);
        if st.crossfade_secs > 0.05 && st.playing && !st.samples.is_empty() {
            let fade_frames = ((st.crossfade_secs * st.sample_rate as f32) as usize)
                .min(st.sample_rate as usize * 8);
            let cur_frame = (st.frame_pos.max(0.0) as usize).min(st.samples.len() / 2);
            let avail = (st.samples.len() / 2).saturating_sub(cur_frame);
            let take_frames = fade_frames.min(avail);
            if take_frames > 64 {
                let (old_rg, _) = effective_replay_gain(&st.meta, st.replay_gain_mode);
                let old_vol = st.volume * old_rg;
                st.fade_out_tail.reserve(take_frames * 2);
                for f in 0..take_frames {
                    let idx = (cur_frame + f) * 2;
                    let t = f as f32 / take_frames as f32;
                    let gain = (1.0 - t).sqrt() * old_vol; // Equal-power fade-out
                    let sl = st.samples[idx] * gain;
                    let sr = st.samples[idx + 1] * gain;
                    st.fade_out_tail.push(sl);
                    st.fade_out_tail.push(sr);
                }
                st.fade_in_total =
                    ((st.crossfade_secs * sample_rate as f32) as usize).min(expected_frames);
            }
        }

        st.samples = f32_samples;
        st.total_frames_hint = total_frames_hint;
        st.decoding_stream = decoding_stream;
        st.sample_rate = sample_rate;
        st.bit_depth = bit_depth;
        st.source_channels = source_channels;
        st.meta = meta;
        st.frame_pos = 0.0;
        st.finished = false;
        st.playing = true;
    }

    pub fn load_file(&self, path: &Path) -> Result<(), String> {
        let my_gen = self.track_gen.fetch_add(1, Ordering::SeqCst) + 1;
        *self.current_path.lock().unwrap() = Some(path.to_path_buf());
        *self.exclusive_error.lock().unwrap() = None;

        // 1. Check 0 ms True Gapless pre-decoded cache first
        let cached = {
            let mut guard = self.predecoded_next.lock().unwrap();
            if guard.as_ref().is_some_and(|(p, ..)| p == path) {
                guard.take()
            } else {
                None
            }
        };

        let want_exclusive = *self.bit_perfect.lock().unwrap();

        if let Some((_, raw, sample_rate, source_channels, meta)) = cached {
            let bit_depth = raw.bit_depth();
            let f32_samples = raw.to_stereo_f32();
            let total_frames = f32_samples.len() / 2;
            let raw_arc = Arc::new(raw);
            *self.raw_pcm.lock().unwrap() = Some(Arc::clone(&raw_arc));

            #[cfg(windows)]
            {
                *self.exclusive.lock().unwrap() = None;
                if want_exclusive {
                    let mut st = self.state.lock().unwrap();
                    st.samples = f32_samples;
                    st.total_frames_hint = total_frames;
                    st.decoding_stream = false;
                    st.sample_rate = sample_rate;
                    st.bit_depth = bit_depth;
                    st.source_channels = source_channels;
                    st.meta = meta;
                    st.frame_pos = 0.0;
                    st.finished = false;
                    st.playing = false;
                    drop(st);

                    let dev_name = self.selected_device.lock().unwrap().clone();
                    let handle = ExclusiveHandle::start(
                        raw_arc,
                        sample_rate,
                        dev_name,
                        Arc::clone(&self.exclusive_vis),
                        Arc::clone(&self.exclusive_error),
                    )?;
                    *self.exclusive.lock().unwrap() = Some(handle);
                    return Ok(());
                }
            }

            let mut st = self.state.lock().unwrap();
            Self::apply_loaded_shared_state(
                &mut st,
                f32_samples,
                total_frames,
                false,
                sample_rate,
                bit_depth,
                source_channels,
                meta,
            );
            return Ok(());
        }

        // 2. Exclusive Bit-Perfect mode requires full intact integer PCM buffer upfront
        if want_exclusive {
            let (raw, sample_rate, source_channels, meta) = decode_track(path)?;
            let bit_depth = raw.bit_depth();
            let f32_samples = raw.to_stereo_f32();
            let total_frames = f32_samples.len() / 2;
            let raw_arc = Arc::new(raw);
            *self.raw_pcm.lock().unwrap() = Some(Arc::clone(&raw_arc));

            #[cfg(windows)]
            {
                *self.exclusive.lock().unwrap() = None;
                let mut st = self.state.lock().unwrap();
                st.samples = f32_samples;
                st.total_frames_hint = total_frames;
                st.decoding_stream = false;
                st.sample_rate = sample_rate;
                st.bit_depth = bit_depth;
                st.source_channels = source_channels;
                st.meta = meta;
                st.frame_pos = 0.0;
                st.finished = false;
                st.playing = false;
                drop(st);

                let dev_name = self.selected_device.lock().unwrap().clone();
                let handle = ExclusiveHandle::start(
                    raw_arc,
                    sample_rate,
                    dev_name,
                    Arc::clone(&self.exclusive_vis),
                    Arc::clone(&self.exclusive_error),
                )?;
                *self.exclusive.lock().unwrap() = Some(handle);
                return Ok(());
            }

            #[cfg(not(windows))]
            {
                let mut st = self.state.lock().unwrap();
                Self::apply_loaded_shared_state(
                    &mut st,
                    f32_samples,
                    total_frames,
                    false,
                    sample_rate,
                    bit_depth,
                    source_channels,
                    meta,
                );
                return Ok(());
            }
        }

        // 3. Shared mode: Progressive Streaming Decode (first ~1.5s instant, remainder streams in background)
        #[cfg(windows)]
        {
            *self.exclusive.lock().unwrap() = None;
        }
        *self.raw_pcm.lock().unwrap() = None;

        let mut opened = open_track_stream(path)?;
        let initial_target_frames = (opened.sample_rate as usize * 3 / 2).max(16_384);
        let mut initial_f32 = Vec::with_capacity(initial_target_frames * 2);
        let mut buf_f32: Option<SampleBuffer<f32>> = None;
        let mut bit_depth = opened.bits_hint.unwrap_or(16).clamp(16, 32) as u16;
        let mut eof_reached = false;

        while initial_f32.len() / 2 < initial_target_frames {
            match decode_next_f32_packet(
                &mut *opened.format,
                &mut *opened.decoder,
                opened.track_id,
                opened.bits_hint,
                &mut buf_f32,
                &mut initial_f32,
            )? {
                PacketStep::Decoded(bits) => bit_depth = bits,
                PacketStep::Eof => {
                    eof_reached = true;
                    break;
                }
            }
        }
        if initial_f32.is_empty() {
            return Err("File decoded to zero audio samples".to_string());
        }

        let total_hint = opened
            .n_frames
            .map(|n| n as usize)
            .unwrap_or(initial_f32.len() / 2)
            .max(initial_f32.len() / 2);

        {
            let mut st = self.state.lock().unwrap();
            Self::apply_loaded_shared_state(
                &mut st,
                initial_f32,
                total_hint,
                !eof_reached,
                opened.sample_rate,
                bit_depth,
                opened.source_channels,
                opened.meta,
            );
        }

        if !eof_reached {
            let state_bg = Arc::clone(&self.state);
            let gen_bg = Arc::clone(&self.track_gen);
            let track_id = opened.track_id;
            let bits_hint = opened.bits_hint;
            let batch_target = (opened.sample_rate as usize / 2).max(16_384) * 2;
            std::thread::spawn(move || {
                let mut format = opened.format;
                let mut decoder = opened.decoder;
                let mut batch = Vec::with_capacity(batch_target);
                loop {
                    if gen_bg.load(Ordering::SeqCst) != my_gen {
                        return;
                    }
                    match decode_next_f32_packet(
                        &mut *format,
                        &mut *decoder,
                        track_id,
                        bits_hint,
                        &mut buf_f32,
                        &mut batch,
                    ) {
                        Ok(PacketStep::Decoded(_)) => {
                            if batch.len() >= batch_target {
                                if gen_bg.load(Ordering::SeqCst) != my_gen {
                                    return;
                                }
                                let mut st = state_bg.lock().unwrap();
                                if gen_bg.load(Ordering::SeqCst) != my_gen {
                                    return;
                                }
                                st.samples.extend_from_slice(&batch);
                                batch.clear();
                            }
                        }
                        Ok(PacketStep::Eof) | Err(_) => {
                            let mut st = state_bg.lock().unwrap();
                            if gen_bg.load(Ordering::SeqCst) == my_gen {
                                if !batch.is_empty() {
                                    st.samples.extend_from_slice(&batch);
                                }
                                st.decoding_stream = false;
                                st.total_frames_hint = st.samples.len() / 2;
                            }
                            return;
                        }
                    }
                }
            });
        }
        Ok(())
    }

    pub fn set_playing(&self, playing: bool) {
        #[cfg(windows)]
        if let Some(ex) = self.exclusive.lock().unwrap().as_ref() {
            if playing && ex.is_finished() {
                ex.seek_frame(0);
            }
            ex.set_playing(playing);
            self.state.lock().unwrap().playing = playing;
            return;
        }

        let mut st = self.state.lock().unwrap();
        if playing && st.finished {
            st.frame_pos = 0.0;
            st.finished = false;
        }
        st.playing = playing;
    }

    pub fn is_playing(&self) -> bool {
        #[cfg(windows)]
        if let Some(ex) = self.exclusive.lock().unwrap().as_ref() {
            if ex.is_finished() {
                return false;
            }
        }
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

    pub fn set_replay_gain_mode(&self, mode: u8) {
        self.state.lock().unwrap().replay_gain_mode = mode.min(2);
    }

    pub fn set_crossfade_secs(&self, secs: f32) {
        self.state.lock().unwrap().crossfade_secs = secs.clamp(0.0, 8.0);
    }

    pub fn set_dsp(&self, params: DspParams) {
        self.state.lock().unwrap().dsp_params = params;
    }

    pub fn seek_secs(&self, secs: f64) {
        let mut st = self.state.lock().unwrap();
        let avail_frames = st.samples.len() / 2;
        if avail_frames == 0 || st.sample_rate == 0 {
            return;
        }
        let target = (secs * st.sample_rate as f64).clamp(0.0, avail_frames.saturating_sub(1) as f64);
        st.frame_pos = target;
        st.fade_out_tail.clear();
        st.fade_out_pos = 0;
        st.fade_in_total = 0;
        st.fade_in_pos = 0;
        st.finished = false;

        #[cfg(windows)]
        if let Some(ex) = self.exclusive.lock().unwrap().as_ref() {
            ex.seek_frame(target as u64);
        }
    }

    pub fn info(&self) -> PlaybackInfo {
        let st = self.state.lock().unwrap();
        let total_frames = (st.samples.len() / 2).max(st.total_frames_hint);
        let sr = st.sample_rate.max(1) as f64;
        let mut position_secs = (st.frame_pos / sr).min(total_frames as f64 / sr);
        let mut finished = st.finished;
        let mut output_mode = "Shared mode (cpal)".to_string();
        let mut is_exclusive_active = false;
        let (_, replay_gain_db) = effective_replay_gain(&st.meta, st.replay_gain_mode);

        let mut peak_l = st.peak_l;
        let mut peak_r = st.peak_r;

        #[cfg(windows)]
        if let Some(ex) = self.exclusive.lock().unwrap().as_ref() {
            position_secs = (ex.position_frame() as f64 / sr).min(total_frames as f64 / sr);
            finished = ex.is_finished();
            output_mode = ex.active_format.clone();
            is_exclusive_active = true;
            let vis = *self.exclusive_vis.lock().unwrap();
            let mono_peak = vis.iter().map(|s| s.abs()).fold(0.0_f32, f32::max);
            peak_l = mono_peak;
            peak_r = mono_peak;
        }

        if let Some(err) = self.exclusive_error.lock().unwrap().as_ref() {
            output_mode = format!("Exclusive error: {err}");
        }

        PlaybackInfo {
            sample_rate: st.sample_rate,
            bit_depth: st.bit_depth,
            source_channels: st.source_channels,
            duration_secs: total_frames as f64 / sr,
            position_secs,
            finished,
            output_mode,
            is_exclusive_active,
            artist: st.meta.artist.clone(),
            album: st.meta.album.clone(),
            peak_l,
            peak_r,
            replay_gain_db,
        }
    }

    pub fn current_artwork(&self) -> Option<Arc<[u8]>> {
        self.state.lock().unwrap().meta.artwork.clone()
    }

    pub fn visualizer_samples(&self) -> [f32; VIS_SAMPLES] {
        #[cfg(windows)]
        if self.exclusive.lock().unwrap().is_some() {
            return *self.exclusive_vis.lock().unwrap();
        }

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

fn fill_buffer(
    output: &mut [f32],
    out_channels: usize,
    out_rate: u32,
    state: &Arc<Mutex<AudioState>>,
    dsp: &mut DspEngine,
    shifter: &mut TimePitchShifter,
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
        shifter.reset();
        st.vis_ring.fill(0.0);
        st.peak_l = 0.0;
        st.peak_r = 0.0;
        return;
    }

    dsp.set_sample_rate(out_rate);
    dsp.update(&st.dsp_params);

    let src_rate = st.sample_rate;
    let speed = st.speed;
    let pitch = st.pitch_semitones;
    let (rg_lin, _) = effective_replay_gain(&st.meta, st.replay_gain_mode);
    let volume = st.volume * rg_lin;
    let mut pos = st.frame_pos;
    let mut vis_write = st.vis_write;
    let mut fade_out_pos = st.fade_out_pos;
    let mut fade_in_pos = st.fade_in_pos;
    let fade_in_total = st.fade_in_total;
    let mut block_peak_l = 0.0_f32;
    let mut block_peak_r = 0.0_f32;
    let mut ended = false;

    for frame in output.chunks_mut(out_channels) {
        let Some((raw_l, raw_r)) =
            shifter.next_frame(&st.samples, &mut pos, src_rate, out_rate, speed, pitch)
        else {
            ended = true;
            break;
        };

        let in_gain = if fade_in_total > 0 && fade_in_pos < fade_in_total {
            let t = fade_in_pos as f32 / fade_in_total as f32;
            fade_in_pos += 1;
            t.sqrt() // Equal-power fade-in
        } else {
            1.0
        };
        let mut mix_l = raw_l * volume * in_gain;
        let mut mix_r = raw_r * volume * in_gain;
        if fade_out_pos + 1 < st.fade_out_tail.len() {
            mix_l += st.fade_out_tail[fade_out_pos];
            mix_r += st.fade_out_tail[fade_out_pos + 1];
            fade_out_pos += 2;
        }

        let (dl, dr) = dsp.process_frame(mix_l, mix_r);
        block_peak_l = block_peak_l.max(dl.abs());
        block_peak_r = block_peak_r.max(dr.abs());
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
    }

    st.frame_pos = pos;
    st.vis_write = vis_write;
    st.fade_out_pos = fade_out_pos;
    st.fade_in_pos = fade_in_pos;
    if fade_out_pos >= st.fade_out_tail.len() {
        st.fade_out_tail.clear();
        st.fade_out_pos = 0;
    }
    st.peak_l = block_peak_l;
    st.peak_r = block_peak_r;
    if ended && !st.decoding_stream {
        st.playing = false;
        st.finished = true;
        st.vis_ring.fill(0.0);
        st.peak_l = 0.0;
        st.peak_r = 0.0;
        shifter.reset();
    }
}

/// Parse ReplayGain tag values like `-6.42 dB` or `0.987123`.
fn parse_rg_f32(raw: &str) -> Option<f32> {
    let cleaned = raw
        .trim()
        .trim_end_matches("dB")
        .trim_end_matches("db")
        .trim_end_matches("DB")
        .trim()
        .replace(',', ".");
    cleaned.parse::<f32>().ok().filter(|v| v.is_finite())
}

/// Look for common album cover image files beside an audio file.
pub fn find_sidecar_artwork(audio_path: &Path) -> Option<Vec<u8>> {
    let parent = audio_path.parent()?;
    const NAMES: [&str; 6] = ["cover", "folder", "front", "album", "artwork", "thumb"];
    const EXTS: [&str; 4] = ["jpg", "jpeg", "png", "webp"];
    const MAX_ART_BYTES: u64 = 12 * 1024 * 1024;

    // Fast path: check canonical filenames directly first.
    for name in NAMES {
        for ext in EXTS {
            let candidate = parent.join(format!("{name}.{ext}"));
            if let Ok(meta) = fs::metadata(&candidate) {
                if meta.is_file() && meta.len() > 0 && meta.len() <= MAX_ART_BYTES {
                    if let Ok(bytes) = fs::read(&candidate) {
                        return Some(bytes);
                    }
                }
            }
        }
    }
    // Case-insensitive fallback scan in the immediate directory (e.g. Cover.JPG).
    let entries = fs::read_dir(parent).ok()?;
    for entry in entries.flatten() {
        let p = entry.path();
        if !p.is_file() {
            continue;
        }
        let stem = p
            .file_stem()
            .and_then(|s| s.to_str())
            .unwrap_or("")
            .to_lowercase();
        let ext = p
            .extension()
            .and_then(|s| s.to_str())
            .unwrap_or("")
            .to_lowercase();
        if NAMES.contains(&stem.as_str()) && EXTS.contains(&ext.as_str()) {
            if let Ok(meta) = fs::metadata(&p) {
                if meta.len() > 0 && meta.len() <= MAX_ART_BYTES {
                    if let Ok(bytes) = fs::read(&p) {
                        return Some(bytes);
                    }
                }
            }
        }
    }
    None
}

struct OpenedTrackStream {
    format: Box<dyn FormatReader>,
    decoder: Box<dyn Decoder>,
    track_id: u32,
    sample_rate: u32,
    source_channels: usize,
    bits_hint: Option<u32>,
    n_frames: Option<u64>,
    meta: TrackMeta,
}

enum PacketStep {
    Decoded(u16),
    Eof,
}

fn open_track_stream(path: &Path) -> Result<OpenedTrackStream, String> {
    let file = File::open(path).map_err(|e| format!("Cannot open {}: {e}", path.display()))?;
    let mss = MediaSourceStream::new(Box::new(file), Default::default());

    let mut hint = Hint::new();
    if let Some(ext) = path.extension().and_then(|e| e.to_str()) {
        hint.with_extension(ext);
    }

    let mut probed = symphonia::default::get_probe()
        .format(&hint, mss, &FormatOptions::default(), &MetadataOptions::default())
        .map_err(|e| format!("Unsupported format: {e}"))?;

    let mut meta = TrackMeta::default();
    let mut apply_rev = |rev: &symphonia::core::meta::MetadataRevision| {
        for tag in rev.tags() {
            match tag.std_key {
                Some(StandardTagKey::Artist) if meta.artist.is_empty() => {
                    meta.artist = tag.value.to_string();
                }
                Some(StandardTagKey::Album) if meta.album.is_empty() => {
                    meta.album = tag.value.to_string();
                }
                _ => {
                    let key_up = tag.key.to_ascii_uppercase();
                    if key_up.contains("REPLAYGAIN_TRACK_GAIN") && meta.replaygain_track_gain_db.is_none() {
                        meta.replaygain_track_gain_db = parse_rg_f32(&tag.value.to_string());
                    } else if key_up.contains("REPLAYGAIN_ALBUM_GAIN") && meta.replaygain_album_gain_db.is_none() {
                        meta.replaygain_album_gain_db = parse_rg_f32(&tag.value.to_string());
                    } else if key_up.contains("REPLAYGAIN_TRACK_PEAK") && meta.replaygain_track_peak.is_none() {
                        meta.replaygain_track_peak = parse_rg_f32(&tag.value.to_string());
                    }
                }
            }
        }
        if meta.artwork.is_none() {
            if let Some(vis) = rev.visuals().iter().find(|v| !v.data.is_empty()) {
                meta.artwork = Some(Arc::from(vis.data.as_ref()));
            }
        }
    };
    if let Some(m) = probed.metadata.get() {
        if let Some(rev) = m.current() {
            apply_rev(rev);
        }
    }
    if let Some(rev) = probed.format.metadata().current() {
        apply_rev(rev);
    }
    if meta.artwork.is_none() {
        if let Some(sidecar) = find_sidecar_artwork(path) {
            meta.artwork = Some(Arc::from(sidecar));
        }
    }
    let format = probed.format;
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
    let bits_hint = track.codec_params.bits_per_sample;
    let n_frames = track.codec_params.n_frames;

    let decoder = symphonia::default::get_codecs()
        .make(&track.codec_params, &DecoderOptions::default())
        .map_err(|e| format!("Failed to create decoder: {e}"))?;

    Ok(OpenedTrackStream {
        format,
        decoder,
        track_id,
        sample_rate,
        source_channels,
        bits_hint,
        n_frames,
        meta,
    })
}

fn decode_next_f32_packet(
    format: &mut dyn FormatReader,
    decoder: &mut dyn Decoder,
    track_id: u32,
    bits_hint: Option<u32>,
    buf_f32: &mut Option<SampleBuffer<f32>>,
    out: &mut Vec<f32>,
) -> Result<PacketStep, String> {
    loop {
        let packet = match format.next_packet() {
            Ok(p) => p,
            Err(SymphoniaError::IoError(err)) if err.kind() == std::io::ErrorKind::UnexpectedEof => {
                return Ok(PacketStep::Eof);
            }
            Err(SymphoniaError::ResetRequired) => return Ok(PacketStep::Eof),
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
        let bits = match &decoded {
            AudioBufferRef::S16(_) | AudioBufferRef::U8(_) | AudioBufferRef::S8(_) => 16,
            AudioBufferRef::S24(_) | AudioBufferRef::U24(_) => 24,
            AudioBufferRef::S32(_) | AudioBufferRef::U32(_) => {
                if bits_hint == Some(24) {
                    24
                } else {
                    32
                }
            }
            AudioBufferRef::F32(_) | AudioBufferRef::F64(_) | AudioBufferRef::U16(_) => 32,
        };
        let spec = *decoded.spec();
        let ch_count = spec.channels.count().max(1);
        let buf = buf_f32.get_or_insert_with(|| {
            SampleBuffer::<f32>::new(decoded.capacity() as u64, spec)
        });
        buf.copy_interleaved_ref(decoded);
        for frame in buf.samples().chunks_exact(ch_count) {
            let l = frame[0];
            let r = if ch_count > 1 { frame[1] } else { l };
            out.push(l);
            out.push(r);
        }
        return Ok(PacketStep::Decoded(bits));
    }
}

pub fn decode_track(path: &Path) -> Result<(RawPcm, u32, usize, TrackMeta), String> {
    let opened = open_track_stream(path)?;
    let mut format = opened.format;
    let mut decoder = opened.decoder;
    let track_id = opened.track_id;
    let sample_rate = opened.sample_rate;
    let source_channels = opened.source_channels;
    let bits_hint = opened.bits_hint;
    let meta = opened.meta;

    let mut out_pcm: Option<RawPcm> = None;
    let mut buf_i16: Option<SampleBuffer<i16>> = None;
    let mut buf_i32: Option<SampleBuffer<i32>> = None;
    let mut buf_f32: Option<SampleBuffer<f32>> = None;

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

        if out_pcm.is_none() {
            out_pcm = Some(match &decoded {
                AudioBufferRef::S16(_) | AudioBufferRef::U8(_) | AudioBufferRef::S8(_) => {
                    RawPcm::Int16(Vec::new())
                }
                AudioBufferRef::S24(_) | AudioBufferRef::U24(_) => RawPcm::Int24(Vec::new()),
                AudioBufferRef::S32(_) | AudioBufferRef::U32(_) => {
                    if bits_hint == Some(24) {
                        RawPcm::Int24(Vec::new())
                    } else {
                        RawPcm::Int32(Vec::new())
                    }
                }
                AudioBufferRef::F32(_) | AudioBufferRef::F64(_) | AudioBufferRef::U16(_) => {
                    RawPcm::Float32(Vec::new())
                }
            });
        }

        match out_pcm.as_mut().unwrap() {
            RawPcm::Int16(out) => {
                let buf = buf_i16.get_or_insert_with(|| {
                    SampleBuffer::<i16>::new(decoded.capacity() as u64, spec)
                });
                buf.copy_interleaved_ref(decoded);
                for frame in buf.samples().chunks_exact(ch_count) {
                    let l = frame[0];
                    let r = if ch_count > 1 { frame[1] } else { l };
                    out.push(l);
                    out.push(r);
                }
            }
            RawPcm::Int24(out) | RawPcm::Int32(out) => {
                let buf = buf_i32.get_or_insert_with(|| {
                    SampleBuffer::<i32>::new(decoded.capacity() as u64, spec)
                });
                buf.copy_interleaved_ref(decoded);
                for frame in buf.samples().chunks_exact(ch_count) {
                    let l = frame[0];
                    let r = if ch_count > 1 { frame[1] } else { l };
                    out.push(l);
                    out.push(r);
                }
            }
            RawPcm::Float32(out) => {
                let buf = buf_f32.get_or_insert_with(|| {
                    SampleBuffer::<f32>::new(decoded.capacity() as u64, spec)
                });
                buf.copy_interleaved_ref(decoded);
                for frame in buf.samples().chunks_exact(ch_count) {
                    let l = frame[0];
                    let r = if ch_count > 1 { frame[1] } else { l };
                    out.push(l);
                    out.push(r);
                }
            }
        }
    }

    let pcm = out_pcm.ok_or_else(|| "File decoded to zero audio samples".to_string())?;
    if pcm.total_frames() == 0 {
        return Err("File decoded to zero audio samples".to_string());
    }
    Ok((pcm, sample_rate, source_channels, meta))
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

pub fn track_from_path(path: PathBuf) -> Track {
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
    let folder = path
        .parent()
        .and_then(|p| p.file_name())
        .and_then(|n| n.to_str())
        .unwrap_or("Musik")
        .to_string();
    Track {
        path,
        title,
        ext,
        folder,
    }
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
        out.push(track_from_path(path));
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn write_test_wav_16bit_stereo(path: &Path, sample_rate: u32, frames: &[(i16, i16)]) {
        let data_bytes = (frames.len() * 4) as u32;
        let riff_size = 36 + data_bytes;
        let byte_rate = sample_rate * 4;
        let mut buf = Vec::with_capacity(44 + data_bytes as usize);
        buf.extend_from_slice(b"RIFF");
        buf.extend_from_slice(&riff_size.to_le_bytes());
        buf.extend_from_slice(b"WAVE");
        buf.extend_from_slice(b"fmt ");
        buf.extend_from_slice(&16u32.to_le_bytes()); // PCM chunk size
        buf.extend_from_slice(&1u16.to_le_bytes()); // PCM format
        buf.extend_from_slice(&2u16.to_le_bytes()); // Stereo
        buf.extend_from_slice(&sample_rate.to_le_bytes());
        buf.extend_from_slice(&byte_rate.to_le_bytes());
        buf.extend_from_slice(&4u16.to_le_bytes()); // Block align
        buf.extend_from_slice(&16u16.to_le_bytes()); // Bits per sample
        buf.extend_from_slice(b"data");
        buf.extend_from_slice(&data_bytes.to_le_bytes());
        for &(l, r) in frames {
            buf.extend_from_slice(&l.to_le_bytes());
            buf.extend_from_slice(&r.to_le_bytes());
        }
        fs::write(path, buf).unwrap();
    }

    #[test]
    fn scan_folder_filters_supported_audio_extensions() {
        let tmp = std::env::temp_dir().join(format!("shyntax_scan_test_{}", std::process::id()));
        let _ = fs::remove_dir_all(&tmp);
        let sub = tmp.join("AlbumA");
        fs::create_dir_all(&sub).unwrap();
        fs::write(sub.join("song.flac"), b"").unwrap();
        fs::write(sub.join("notes.txt"), b"").unwrap();
        fs::write(tmp.join("track.MP3"), b"").unwrap();

        let found = scan_folder(&tmp);
        let _ = fs::remove_dir_all(&tmp);

        assert_eq!(found.len(), 2);
        assert_eq!(found[0].title, "song");
        assert_eq!(found[0].ext, "FLAC");
        assert_eq!(found[0].folder, "AlbumA");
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

    #[test]
    fn find_sidecar_artwork_discovers_cover_images() {
        let tmp = std::env::temp_dir().join(format!("shyntax_art_test_{}", std::process::id()));
        let _ = fs::remove_dir_all(&tmp);
        fs::create_dir_all(&tmp).unwrap();
        let audio_file = tmp.join("demo.wav");
        fs::write(&audio_file, b"stub").unwrap();
        assert!(find_sidecar_artwork(&audio_file).is_none());

        let fake_png = vec![0x89, b'P', b'N', b'G', 0x0D, 0x0A, 0x1A, 0x0A];
        fs::write(tmp.join("Cover.PNG"), &fake_png).unwrap();
        let found = find_sidecar_artwork(&audio_file);
        let _ = fs::remove_dir_all(&tmp);

        assert_eq!(found.as_deref(), Some(fake_png.as_slice()));
    }

    #[test]
    fn decode_track_decodes_valid_pcm_wav_and_sidecar_artwork() {
        let tmp = std::env::temp_dir().join(format!("shyntax_wav_test_{}", std::process::id()));
        let _ = fs::remove_dir_all(&tmp);
        fs::create_dir_all(&tmp).unwrap();
        let wav_path = tmp.join("sine.wav");
        let frames: Vec<(i16, i16)> = (0..1024)
            .map(|i| {
                let s = ((2.0 * std::f32::consts::PI * 440.0 * i as f32 / 48_000.0).sin() * 16_000.0)
                    as i16;
                (s, s / 2)
            })
            .collect();
        write_test_wav_16bit_stereo(&wav_path, 48_000, &frames);
        let art_stub = vec![0xFF, 0xD8, 0xFF, 0xE0];
        fs::write(tmp.join("folder.jpg"), &art_stub).unwrap();

        let (pcm, sr, ch, meta) = decode_track(&wav_path).expect("WAV should decode");
        let _ = fs::remove_dir_all(&tmp);

        assert_eq!(sr, 48_000);
        assert_eq!(ch, 2);
        assert_eq!(pcm.bit_depth(), 16);
        assert_eq!(pcm.total_frames(), 1024);
        assert_eq!(meta.artwork.as_deref(), Some(art_stub.as_slice()));
    }

    #[test]
    fn fill_buffer_updates_stereo_peaks_and_detects_asymmetry() {
        let mut st = AudioState::default();
        st.sample_rate = 48_000;
        st.playing = true;
        st.volume = 1.0;
        st.dsp_params.eq_enabled = false;
        st.dsp_params.limiter_enabled = false;
        // Left channel loud (0.8), right channel quieter (0.25)
        st.samples = Vec::with_capacity(512 * 2);
        for _ in 0..512 {
            st.samples.push(0.8);
            st.samples.push(0.25);
        }
        let state = Arc::new(Mutex::new(st));
        let mut dsp = DspEngine::new(48_000);
        let mut shifter = TimePitchShifter::new();
        let mut out = vec![0.0_f32; 256 * 2];

        fill_buffer(&mut out, 2, 48_000, &state, &mut dsp, &mut shifter);
        let guard = state.lock().unwrap();
        assert!(guard.peak_l > 0.7, "expected high left peak, got {}", guard.peak_l);
        assert!(
            guard.peak_r > 0.2 && guard.peak_r < 0.35,
            "expected moderate right peak, got {}",
            guard.peak_r
        );
        assert!(guard.peak_l > guard.peak_r * 2.0);
    }

    #[test]
    fn replay_gain_parses_and_guards_headroom() {
        assert_eq!(parse_rg_f32("-6.0 dB"), Some(-6.0));
        assert_eq!(parse_rg_f32("+3,5 DB"), Some(3.5));

        let meta = TrackMeta {
            replaygain_track_gain_db: Some(6.0),
            replaygain_album_gain_db: Some(-6.0),
            replaygain_track_peak: Some(0.90),
            ..Default::default()
        };
        // Off returns unity
        assert_eq!(effective_replay_gain(&meta, 0), (1.0, None));
        // Track +6 dB (~2.0x) with peak 0.90 is guarded to 0.99 / 0.90 = 1.1x to prevent clipping
        let (lin_track, db_track) = effective_replay_gain(&meta, 1);
        assert!((lin_track - (0.99 / 0.90)).abs() < 1e-4);
        assert!(db_track.unwrap() < 1.5);
        // Album -6 dB (~0.501x)
        let (lin_album, _) = effective_replay_gain(&meta, 2);
        assert!((lin_album - 10.0_f32.powf(-6.0 / 20.0)).abs() < 1e-4);
    }

    #[test]
    fn crossfade_blends_fade_out_tail_with_new_track() {
        let mut st = AudioState::default();
        st.sample_rate = 48_000;
        st.playing = true;
        st.volume = 1.0;
        st.dsp_params.eq_enabled = false;
        st.samples = vec![0.4; 256 * 2];
        st.fade_out_tail = vec![0.3; 128 * 2];
        st.fade_in_total = 128;

        let state = Arc::new(Mutex::new(st));
        let mut dsp = DspEngine::new(48_000);
        let mut shifter = TimePitchShifter::new();
        let mut out = vec![0.0_f32; 128 * 2];

        fill_buffer(&mut out, 2, 48_000, &state, &mut dsp, &mut shifter);
        // First sample should start with outgoing tail (0.3) + 0 fade-in
        assert!((out[0] - 0.3).abs() < 0.05, "got {}", out[0]);
        // Midpoint blends both incoming and outgoing cleanly
        assert!(out[128] > 0.45 && out[128] <= 0.75, "got {}", out[128]);
        assert!(state.lock().unwrap().fade_out_tail.is_empty());
    }

    #[test]
    fn predecode_next_caches_track_for_instant_gapless_load() {
        let tmp = std::env::temp_dir().join(format!("shyntax_predec_{}", std::process::id()));
        let _ = fs::remove_dir_all(&tmp);
        fs::create_dir_all(&tmp).unwrap();
        let wav = tmp.join("next_gapless.wav");
        let frames: Vec<(i16, i16)> = (0..2048).map(|i| ((i as i16) * 4, (i as i16) * 2)).collect();
        write_test_wav_16bit_stereo(&wav, 44_100, &frames);

        let player = Player::new_headless();
        player.predecode_next(wav.clone());
        for _ in 0..40 {
            if player.is_predecoded(&wav) {
                break;
            }
            std::thread::sleep(std::time::Duration::from_millis(15));
        }
        assert!(player.is_predecoded(&wav), "track should be predecoded in cache");

        // Remove file from disk to prove load_file consumes the in-memory predecoded cache!
        let _ = fs::remove_file(&wav);
        player.load_file(&wav).expect("load from gapless cache");
        let info = player.info();
        assert_eq!(info.sample_rate, 44_100);
        assert!(info.duration_secs > 0.04);
        assert!(!player.is_predecoded(&wav), "cache should be consumed after load");
        let _ = fs::remove_dir_all(&tmp);
    }

    #[test]
    fn streaming_load_file_decodes_long_wav_progressively_to_completion() {
        let tmp = std::env::temp_dir().join(format!("shyntax_stream_{}", std::process::id()));
        let _ = fs::remove_dir_all(&tmp);
        fs::create_dir_all(&tmp).unwrap();
        let wav = tmp.join("long_3s.wav");
        // 3 seconds at 48 kHz (> 1.5s initial synchronous chunk)
        let total_frames = 48_000 * 3;
        let frames: Vec<(i16, i16)> = (0..total_frames).map(|_| (1200, -1200)).collect();
        write_test_wav_16bit_stereo(&wav, 48_000, &frames);

        let player = Player::new_headless();
        player.load_file(&wav).expect("streaming load should start immediately");
        let info_initial = player.info();
        assert!((info_initial.duration_secs - 3.0).abs() < 0.05);

        // Wait for background streaming decoder to finish appending remaining samples
        for _ in 0..60 {
            if !player.state.lock().unwrap().decoding_stream {
                break;
            }
            std::thread::sleep(std::time::Duration::from_millis(15));
        }
        let st = player.state.lock().unwrap();
        assert!(!st.decoding_stream, "background stream should finish cleanly");
        assert_eq!(st.samples.len() / 2, total_frames);
        let _ = fs::remove_dir_all(&tmp);
    }
}
