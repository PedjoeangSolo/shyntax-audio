//! Pure-Rust WSOLA (Waveform Similarity Overlap-Add) for independent speed and pitch control.
//! Zero external crates and zero heap allocations in the audio callback.

use std::f32::consts::PI;

const HOP: usize = 1024;
const WIN: usize = HOP * 2;
const SEARCH: isize = 256;

/// Sample an interleaved stereo buffer with linear interpolation.
#[inline]
fn sample_linear(samples: &[f32], total_frames: usize, pos: f64) -> (f32, f32) {
    if total_frames == 0 {
        return (0.0, 0.0);
    }
    let clamped = pos.clamp(0.0, (total_frames - 1) as f64);
    let idx = clamped.floor() as usize;
    let next = (idx + 1).min(total_frames - 1);
    let frac = (clamped - idx as f64) as f32;
    let l0 = samples[idx * 2];
    let r0 = samples[idx * 2 + 1];
    let l1 = samples[next * 2];
    let r1 = samples[next * 2 + 1];
    (l0 + (l1 - l0) * frac, r0 + (r1 - r0) * frac)
}

pub struct TimePitchShifter {
    hann: [f32; WIN],
    phase: usize,
    g0_start: f64,
    g1_start: f64,
    initialized: bool,
}

impl TimePitchShifter {
    pub fn new() -> Self {
        let mut hann = [0.0_f32; WIN];
        for (i, w) in hann.iter_mut().enumerate() {
            // Periodic Hann: w[i] + w[i + HOP] == 1.0 identically.
            *w = 0.5 * (1.0 - (2.0 * PI * i as f32 / WIN as f32).cos());
        }
        Self {
            hann,
            phase: 0,
            g0_start: 0.0,
            g1_start: 0.0,
            initialized: false,
        }
    }

    pub fn reset(&mut self) {
        self.phase = 0;
        self.g0_start = 0.0;
        self.g1_start = 0.0;
        self.initialized = false;
    }

    /// Generate one stereo output frame and advance `anchor_pos` strictly by `speed`.
    /// Returns `None` once `anchor_pos` reaches the end of the track.
    pub fn next_frame(
        &mut self,
        samples: &[f32],
        anchor_pos: &mut f64,
        src_rate: u32,
        out_rate: u32,
        speed: f32,
        pitch_semitones: f32,
    ) -> Option<(f32, f32)> {
        let total_frames = samples.len() / 2;
        if total_frames == 0 || *anchor_pos >= total_frames as f64 {
            return None;
        }

        let rate_ratio = src_rate as f64 / out_rate.max(1) as f64;
        let speed_f = speed.clamp(0.5, 2.0) as f64;
        let pitch_st = pitch_semitones.clamp(-12.0, 12.0);
        let pitch_ratio = 2.0_f64.powf(pitch_st as f64 / 12.0);

        let anchor_step = (rate_ratio * speed_f).max(0.05);
        let read_step = (rate_ratio * pitch_ratio).max(0.05);

        // Fast bypass when both speed and pitch are neutral.
        if (speed_f - 1.0).abs() < 0.005 && pitch_st.abs() < 0.01 {
            self.initialized = false;
            let frame = sample_linear(samples, total_frames, *anchor_pos);
            *anchor_pos += anchor_step;
            return Some(frame);
        }

        if !self.initialized || (*anchor_pos - self.g1_start).abs() > (WIN as f64 * 4.0) {
            self.g0_start = *anchor_pos;
            self.g1_start = *anchor_pos;
            self.phase = 0;
            self.initialized = true;
        }

        if self.phase >= HOP {
            // Shift previous incoming grain into outgoing slot and search for best phase match.
            let natural_next = self.g1_start + HOP as f64 * read_step;
            self.g0_start = self.g1_start;
            let target = *anchor_pos;
            let best_offset = find_best_offset(samples, total_frames, natural_next, target, read_step);
            self.g1_start = (target + best_offset as f64).clamp(0.0, (total_frames - 1) as f64);
            self.phase = 0;
        }

        let p = self.phase;
        let w0 = self.hann[HOP + p];
        let w1 = self.hann[p];

        let p0 = self.g0_start + (HOP + p) as f64 * read_step;
        let p1 = self.g1_start + p as f64 * read_step;
        let (l0, r0) = sample_linear(samples, total_frames, p0);
        let (l1, r1) = sample_linear(samples, total_frames, p1);

        self.phase += 1;
        *anchor_pos += anchor_step;

        Some((l0 * w0 + l1 * w1, r0 * w0 + r1 * w1))
    }
}

/// Find the small offset around `target` whose waveform best matches `reference`.
fn find_best_offset(
    samples: &[f32],
    total_frames: usize,
    reference: f64,
    target: f64,
    read_step: f64,
) -> isize {
    let mut best_offset = 0_isize;
    let mut best_score = f32::NEG_INFINITY;
    let step_probe = 16usize; // 64 correlation points across HOP keeps CPU low.

    let mut off = -SEARCH;
    while off <= SEARCH {
        let cand_base = target + off as f64;
        if cand_base >= 0.0 && cand_base + (HOP as f64 * read_step) < total_frames as f64 {
            let mut dot = 0.0_f32;
            let mut i = 0usize;
            while i < HOP {
                let (rl, rr) = sample_linear(samples, total_frames, reference + i as f64 * read_step);
                let (cl, cr) = sample_linear(samples, total_frames, cand_base + i as f64 * read_step);
                dot += (rl + rr) * (cl + cr);
                i += step_probe;
            }
            if dot > best_score {
                best_score = dot;
                best_offset = off;
            }
        }
        off += 8;
    }
    best_offset
}

#[cfg(test)]
mod tests {
    use super::*;

    fn make_stereo_sine(freq: f32, sr: u32, frames: usize) -> Vec<f32> {
        let mut out = Vec::with_capacity(frames * 2);
        for i in 0..frames {
            let s = (2.0 * PI * freq * i as f32 / sr as f32).sin() * 0.5;
            out.push(s);
            out.push(s);
        }
        out
    }

    fn estimate_freq_zero_crossings(mono: &[f32], sr: u32) -> f32 {
        let mut crossings = 0usize;
        for w in mono.windows(2) {
            if w[0] <= 0.0 && w[1] > 0.0 {
                crossings += 1;
            }
        }
        crossings as f32 * sr as f32 / mono.len() as f32
    }

    #[test]
    fn pitch_shift_keeps_speed_at_1x() {
        let sr = 44_100;
        let samples = make_stereo_sine(440.0, sr, sr as usize * 2);
        let n_out = 22_050usize; // 0.5s

        for pitch in [3.0_f32, -3.0_f32] {
            let mut shifter = TimePitchShifter::new();
            let mut anchor = 0.0_f64;
            let mut mono = Vec::with_capacity(n_out);
            for _ in 0..n_out {
                let (l, _) = shifter
                    .next_frame(&samples, &mut anchor, sr, sr, 1.0, pitch)
                    .unwrap();
                mono.push(l);
            }
            // Anchor position must advance by exact 1.0x speed regardless of pitch.
            assert!(
                (anchor - n_out as f64).abs() < 1.0,
                "pitch={pitch}: anchor={anchor}, expected {n_out}"
            );
            let est = estimate_freq_zero_crossings(&mono[2048..], sr);
            let expected = 440.0 * 2.0_f32.powf(pitch / 12.0);
            assert!(
                (est - expected).abs() < expected * 0.05,
                "pitch={pitch}: est={est:.1} Hz, expected {expected:.1} Hz"
            );
        }
    }

    #[test]
    fn speed_change_keeps_pitch_constant() {
        let sr = 44_100;
        let samples = make_stereo_sine(440.0, sr, sr as usize * 3);
        let n_out = 22_050usize;

        let mut shifter = TimePitchShifter::new();
        let mut anchor = 0.0_f64;
        let mut mono = Vec::with_capacity(n_out);
        for _ in 0..n_out {
            let (l, _) = shifter
                .next_frame(&samples, &mut anchor, sr, sr, 1.5, 0.0)
                .unwrap();
            mono.push(l);
        }
        assert!(
            (anchor - n_out as f64 * 1.5).abs() < 1.0,
            "anchor={anchor}, expected {}",
            n_out as f64 * 1.5
        );
        let est = estimate_freq_zero_crossings(&mono[2048..], sr);
        assert!(
            (est - 440.0).abs() < 25.0,
            "est={est:.1} Hz, expected ~440 Hz"
        );
    }
}
