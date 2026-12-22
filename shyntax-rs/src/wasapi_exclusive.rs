//! Windows WASAPI Exclusive Mode output for bit-perfect playback.
//! Bypasses the Windows Audio Engine mixer, software volume, resampling, EQ, DSP, and limiter.

use crate::audio::{RawPcm, VIS_SAMPLES};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::thread::{self, JoinHandle};
use std::time::Duration;
use wasapi::{
    initialize_mta, Device, DeviceEnumerator, DeviceState, Direction, SampleType, StreamMode,
    WaveFormat,
};

pub fn list_output_devices() -> Vec<String> {
    let _ = initialize_mta();
    let Ok(enumerator) = DeviceEnumerator::new() else {
        return Vec::new();
    };
    let Ok(coll) = enumerator.get_device_collection(Direction::Render) else {
        return Vec::new();
    };
    let mut names = Vec::new();
    let count = coll.get_nbr_devices().unwrap_or(0);
    for i in 0..count {
        if let Ok(dev) = coll.get_device_at_index(i) {
            if matches!(dev.get_state(), Ok(DeviceState::Active)) {
                if let Ok(name) = dev.get_friendlyname() {
                    if !name.is_empty() && !names.contains(&name) {
                        names.push(name);
                    }
                }
            }
        }
    }
    names
}

fn find_render_device(enumerator: &DeviceEnumerator, name: Option<&str>) -> Result<Device, String> {
    if let Some(target) = name.filter(|s| !s.is_empty()) {
        if let Ok(coll) = enumerator.get_device_collection(Direction::Render) {
            let count = coll.get_nbr_devices().unwrap_or(0);
            for i in 0..count {
                if let Ok(dev) = coll.get_device_at_index(i) {
                    if dev.get_friendlyname().ok().as_deref() == Some(target) {
                        return Ok(dev);
                    }
                }
            }
        }
    }
    enumerator
        .get_default_device(Direction::Render)
        .map_err(|e| format!("WASAPI default device: {e}"))
}

pub struct ExclusiveHandle {
    stop: Arc<AtomicBool>,
    playing: Arc<AtomicBool>,
    seek_frame: Arc<AtomicU64>,
    finished: Arc<AtomicBool>,
    pos_frame: Arc<AtomicU64>,
    thread: Option<JoinHandle<()>>,
    pub active_format: String,
}

impl ExclusiveHandle {
    pub fn start(
        pcm: Arc<RawPcm>,
        sample_rate: u32,
        device_name: Option<String>,
        vis_ring: Arc<Mutex<[f32; VIS_SAMPLES]>>,
        error_out: Arc<Mutex<Option<String>>>,
    ) -> Result<Self, String> {
        let stop = Arc::new(AtomicBool::new(false));
        let playing = Arc::new(AtomicBool::new(true));
        let seek_frame = Arc::new(AtomicU64::new(u64::MAX));
        let finished = Arc::new(AtomicBool::new(false));
        let pos_frame = Arc::new(AtomicU64::new(0));

        let (init_tx, init_rx) = std::sync::mpsc::channel::<Result<String, String>>();

        let stop_t = Arc::clone(&stop);
        let playing_t = Arc::clone(&playing);
        let seek_t = Arc::clone(&seek_frame);
        let finished_t = Arc::clone(&finished);
        let pos_t = Arc::clone(&pos_frame);

        let handle = thread::spawn(move || {
            let _ = initialize_mta();
            if let Err(e) = run_exclusive(
                pcm,
                sample_rate,
                device_name,
                vis_ring,
                stop_t,
                playing_t,
                seek_t,
                finished_t,
                pos_t,
                init_tx,
            ) {
                *error_out.lock().unwrap() = Some(e);
            }
        });

        let active_format = init_rx
            .recv_timeout(Duration::from_secs(3))
            .map_err(|_| "Timed out initializing WASAPI Exclusive device".to_string())??;

        Ok(Self {
            stop,
            playing,
            seek_frame,
            finished,
            pos_frame,
            thread: Some(handle),
            active_format,
        })
    }

    pub fn set_playing(&self, is_playing: bool) {
        self.playing.store(is_playing, Ordering::Relaxed);
    }

    pub fn seek_frame(&self, frame: u64) {
        self.finished.store(false, Ordering::Relaxed);
        self.seek_frame.store(frame, Ordering::Relaxed);
    }

    pub fn position_frame(&self) -> u64 {
        self.pos_frame.load(Ordering::Relaxed)
    }

    pub fn is_finished(&self) -> bool {
        self.finished.load(Ordering::Relaxed)
    }
}

impl Drop for ExclusiveHandle {
    fn drop(&mut self) {
        self.stop.store(true, Ordering::Relaxed);
        if let Some(t) = self.thread.take() {
            let _ = t.join();
        }
    }
}

fn candidate_formats(pcm: &RawPcm, sample_rate: u32) -> Vec<(WaveFormat, u16, u16, bool)> {
    let sr = sample_rate as usize;
    match pcm {
        // (WaveFormat, store_bits, valid_bits, is_float)
        RawPcm::Int16(_) => vec![(
            WaveFormat::new(16, 16, SampleType::Int, sr, 2, None),
            16,
            16,
            false,
        )],
        RawPcm::Int24(_) => vec![
            (
                WaveFormat::new(24, 24, SampleType::Int, sr, 2, None),
                24,
                24,
                false,
            ),
            (
                WaveFormat::new(32, 24, SampleType::Int, sr, 2, None),
                32,
                24,
                false,
            ),
            (
                WaveFormat::new(32, 32, SampleType::Int, sr, 2, None),
                32,
                32,
                false,
            ),
        ],
        RawPcm::Int32(_) => vec![(
            WaveFormat::new(32, 32, SampleType::Int, sr, 2, None),
            32,
            32,
            false,
        )],
        RawPcm::Float32(_) => vec![
            (
                WaveFormat::new(32, 32, SampleType::Float, sr, 2, None),
                32,
                32,
                true,
            ),
            (
                WaveFormat::new(32, 32, SampleType::Int, sr, 2, None),
                32,
                32,
                false,
            ),
        ],
    }
}

#[allow(clippy::too_many_arguments)]
fn run_exclusive(
    pcm: Arc<RawPcm>,
    sample_rate: u32,
    device_name: Option<String>,
    vis_ring: Arc<Mutex<[f32; VIS_SAMPLES]>>,
    stop: Arc<AtomicBool>,
    playing: Arc<AtomicBool>,
    seek_frame: Arc<AtomicU64>,
    finished: Arc<AtomicBool>,
    pos_frame: Arc<AtomicU64>,
    init_tx: std::sync::mpsc::Sender<Result<String, String>>,
) -> Result<(), String> {
    let enumerator = DeviceEnumerator::new().map_err(|e| format!("WASAPI enumerator: {e}"))?;
    let device = find_render_device(&enumerator, device_name.as_deref())?;
    let mut audio_client = device
        .get_iaudioclient()
        .map_err(|e| format!("WASAPI IAudioClient: {e}"))?;

    let mut chosen: Option<(WaveFormat, u16, u16, bool)> = None;
    for (desired, store_bits, valid_bits, is_float) in candidate_formats(&pcm, sample_rate) {
        if let Ok(supported) = audio_client.is_supported_exclusive_with_quirks(&desired) {
            chosen = Some((supported, store_bits, valid_bits, is_float));
            break;
        }
    }

    let Some((fmt, store_bits, valid_bits, is_float)) = chosen else {
        let msg = format!(
            "Device rejected exclusive mode for {sample_rate} Hz stereo (try another DAC/sample rate)"
        );
        let _ = init_tx.send(Err(msg.clone()));
        return Err(msg);
    };

    let period_hns = audio_client
        .calculate_aligned_period_near(200_000, Some(128), &fmt)
        .map_err(|e| format!("WASAPI period: {e}"))?;

    let mut use_events = true;
    if audio_client
        .initialize_client(
            &fmt,
            Direction::Render,
            StreamMode::EventsExclusive { period_hns },
            None,
        )
        .is_err()
    {
        use_events = false;
        audio_client = device
            .get_iaudioclient()
            .map_err(|e| format!("WASAPI reopen client: {e}"))?;
        audio_client
            .initialize_client(
                &fmt,
                Direction::Render,
                StreamMode::PollingExclusive {
                    period_hns,
                    buffer_duration_hns: period_hns,
                },
                None,
            )
            .map_err(|e| format!("WASAPI exclusive init failed: {e}"))?;
    }

    let event = if use_events {
        Some(
            audio_client
                .set_get_eventhandle()
                .map_err(|e| format!("WASAPI event handle: {e}"))?,
        )
    } else {
        None
    };

    let render_client = audio_client
        .get_audiorenderclient()
        .map_err(|e| format!("WASAPI render client: {e}"))?;
    let buffer_frames = audio_client
        .get_buffer_size()
        .map_err(|e| format!("WASAPI buffer size: {e}"))? as usize;

    let label = format!(
        "WASAPI Exclusive ({}) • {} Hz • {}-bit",
        if use_events { "Event" } else { "Poll" },
        sample_rate,
        valid_bits
    );

    let total_frames = pcm.total_frames();
    let mut frame_idx: usize = 0;
    let bytes_per_frame = (store_bits as usize / 8) * 2;
    let mut byte_buf = vec![0u8; buffer_frames * bytes_per_frame];

    // Pre-fill initial buffer before starting stream.
    let init_frames = buffer_frames.min(total_frames.saturating_sub(frame_idx));
    fill_raw_bytes(
        &pcm,
        frame_idx,
        init_frames,
        store_bits,
        is_float,
        &mut byte_buf,
        &vis_ring,
    );
    frame_idx += init_frames;
    if buffer_frames > 0 {
        let _ = render_client.write_to_device(
            &byte_buf[..buffer_frames * bytes_per_frame],
            None,
        );
    }

    if let Err(e) = audio_client.start_stream() {
        let msg = format!("WASAPI start_stream failed: {e}");
        let _ = init_tx.send(Err(msg.clone()));
        return Err(msg);
    }

    let _ = init_tx.send(Ok(label));

    while !stop.load(Ordering::Relaxed) {
        let req_seek = seek_frame.swap(u64::MAX, Ordering::Relaxed);
        if req_seek != u64::MAX {
            frame_idx = (req_seek as usize).min(total_frames.saturating_sub(1));
        }

        if let Some(ev) = &event {
            let _ = ev.wait_for_event(500);
        } else {
            thread::sleep(Duration::from_millis(5));
        }

        let avail = match audio_client.get_available_space_in_frames() {
            Ok(a) => a as usize,
            Err(_) => continue,
        };
        if avail == 0 {
            continue;
        }
        let chunk_bytes = avail * bytes_per_frame;
        if byte_buf.len() < chunk_bytes {
            byte_buf.resize(chunk_bytes, 0);
        }

        if playing.load(Ordering::Relaxed) && frame_idx < total_frames {
            let n = avail.min(total_frames - frame_idx);
            fill_raw_bytes(
                &pcm,
                frame_idx,
                n,
                store_bits,
                is_float,
                &mut byte_buf[..chunk_bytes],
                &vis_ring,
            );
            frame_idx += n;
            pos_frame.store(frame_idx as u64, Ordering::Relaxed);
            if frame_idx >= total_frames {
                finished.store(true, Ordering::Relaxed);
                playing.store(false, Ordering::Relaxed);
            }
        } else {
            byte_buf[..chunk_bytes].fill(0);
            if let Ok(mut v) = vis_ring.try_lock() {
                v.fill(0.0);
            }
        }

        let _ = render_client.write_to_device(&byte_buf[..chunk_bytes], None);
    }

    let _ = audio_client.stop_stream();
    Ok(())
}

/// Write exact, unmodified PCM bytes (no volume, no EQ, no resampling) and update read-only visualizer snapshot.
fn fill_raw_bytes(
    pcm: &RawPcm,
    start_frame: usize,
    frames: usize,
    store_bits: u16,
    is_float: bool,
    out: &mut [u8],
    vis_ring: &Arc<Mutex<[f32; VIS_SAMPLES]>>,
) {
    out.fill(0);
    let mut cursor = 0usize;
    let mut vis_tmp = [0.0_f32; VIS_SAMPLES];
    let mut vis_count = 0usize;

    for i in 0..frames {
        let f = start_frame + i;
        let (l_f32, r_f32) = match pcm {
            RawPcm::Int16(s) => {
                let l = s[f * 2];
                let r = s[f * 2 + 1];
                match store_bits {
                    16 => {
                        out[cursor..cursor + 2].copy_from_slice(&l.to_le_bytes());
                        out[cursor + 2..cursor + 4].copy_from_slice(&r.to_le_bytes());
                        cursor += 4;
                    }
                    _ => {
                        let l32 = (l as i32) << 16;
                        let r32 = (r as i32) << 16;
                        out[cursor..cursor + 4].copy_from_slice(&l32.to_le_bytes());
                        out[cursor + 4..cursor + 8].copy_from_slice(&r32.to_le_bytes());
                        cursor += 8;
                    }
                }
                (l as f32 / 32768.0, r as f32 / 32768.0)
            }
            RawPcm::Int24(s) => {
                // Samples are stored as signed 32-bit left-aligned 24-bit integers.
                let l32 = s[f * 2];
                let r32 = s[f * 2 + 1];
                match store_bits {
                    24 => {
                        let lb = l32.to_le_bytes();
                        let rb = r32.to_le_bytes();
                        out[cursor..cursor + 3].copy_from_slice(&lb[1..4]);
                        out[cursor + 3..cursor + 6].copy_from_slice(&rb[1..4]);
                        cursor += 6;
                    }
                    _ => {
                        out[cursor..cursor + 4].copy_from_slice(&l32.to_le_bytes());
                        out[cursor + 4..cursor + 8].copy_from_slice(&r32.to_le_bytes());
                        cursor += 8;
                    }
                }
                (l32 as f32 / 2_147_483_648.0, r32 as f32 / 2_147_483_648.0)
            }
            RawPcm::Int32(s) => {
                let l32 = s[f * 2];
                let r32 = s[f * 2 + 1];
                out[cursor..cursor + 4].copy_from_slice(&l32.to_le_bytes());
                out[cursor + 4..cursor + 8].copy_from_slice(&r32.to_le_bytes());
                cursor += 8;
                (l32 as f32 / 2_147_483_648.0, r32 as f32 / 2_147_483_648.0)
            }
            RawPcm::Float32(s) => {
                let lf = s[f * 2];
                let rf = s[f * 2 + 1];
                if is_float {
                    out[cursor..cursor + 4].copy_from_slice(&lf.to_le_bytes());
                    out[cursor + 4..cursor + 8].copy_from_slice(&rf.to_le_bytes());
                } else {
                    let l32 = (lf.clamp(-1.0, 1.0) * i32::MAX as f32) as i32;
                    let r32 = (rf.clamp(-1.0, 1.0) * i32::MAX as f32) as i32;
                    out[cursor..cursor + 4].copy_from_slice(&l32.to_le_bytes());
                    out[cursor + 4..cursor + 8].copy_from_slice(&r32.to_le_bytes());
                }
                cursor += 8;
                (lf, rf)
            }
        };

        if frames <= VIS_SAMPLES || i >= frames - VIS_SAMPLES {
            vis_tmp[vis_count % VIS_SAMPLES] = (l_f32 + r_f32) * 0.5;
            vis_count += 1;
        }
    }

    if vis_count > 0 {
        if let Ok(mut ring) = vis_ring.try_lock() {
            let take = vis_count.min(VIS_SAMPLES);
            for i in 0..take {
                ring[i] = vis_tmp[i];
            }
        }
    }
}
