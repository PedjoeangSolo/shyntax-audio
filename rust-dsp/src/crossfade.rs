//! Equal-Power Crossfade Overlap Blender (`cos` fade-out + `sin` fade-in).
//!
//! Blends a pre-buffered outgoing track tail directly on top of the live incoming
//! stream inside `DspEngine`, enabling seamless true overlapping crossfades on a
//! single ExoPlayer + single AudioSink (fully compatible with AAudio Exclusive,
//! Bit-Perfect, Convolver, Multiband, and StudioMeter).

use std::f64::consts::FRAC_PI_2;

/// Maximum crossfade duration supported (12 seconds @ up to 192 kHz = 2.3M frames,
/// capped strictly in total sample count to bound RAM cleanly).
pub const MAX_CROSSFADE_SAMPLES: usize = 4_800_000; // ~19 MB worst-case cap (12s @ 96kHz stereo = 2.3M)

#[derive(Debug, Clone, Default)]
pub struct CrossfadeBlender {
    channels: usize,
    tail: Vec<f32>,
    total_frames: usize,
    cursor_frame: usize,
    active: bool,
}

impl CrossfadeBlender {
    pub fn new(channels: usize) -> Self {
        Self {
            channels: channels.max(1),
            tail: Vec::new(),
            total_frames: 0,
            cursor_frame: 0,
            active: false,
        }
    }

    /// Loads an interleaved Float32 outgoing tail buffer (`interleaved.len() == frames * channels`)
    /// and starts an equal-power crossfade from frame `0`.
    pub fn start_tail(&mut self, interleaved: &[f32]) -> Result<usize, ()> {
        if interleaved.is_empty()
            || interleaved.len() > MAX_CROSSFADE_SAMPLES
            || interleaved.len() % self.channels != 0
        {
            return Err(());
        }
        self.tail.clear();
        self.tail.reserve(interleaved.len());
        for &s in interleaved {
            self.tail.push(if s.is_finite() { s } else { 0.0 });
        }
        self.total_frames = interleaved.len() / self.channels;
        self.cursor_frame = 0;
        self.active = self.total_frames > 0;
        Ok(self.total_frames)
    }

    #[inline]
    pub fn clear(&mut self) {
        self.active = false;
        self.cursor_frame = 0;
        self.total_frames = 0;
        self.tail.clear();
    }

    #[inline]
    pub fn is_active(&self) -> bool {
        self.active && self.cursor_frame < self.total_frames
    }

    /// Blends one live incoming frame (`f64`) with the outgoing tail using exact
    /// equal-power cosine/sine crossfade curves.
    #[inline]
    pub fn process_frame_f64(&mut self, frame: &mut [f64]) {
        if !self.active || self.cursor_frame >= self.total_frames {
            self.active = false;
            return;
        }
        let progress = (self.cursor_frame as f64) / (self.total_frames as f64);
        let angle = progress * FRAC_PI_2;
        let (gain_in, gain_out) = angle.sin_cos();

        let base = self.cursor_frame * self.channels;
        let ch_count = frame.len().min(self.channels);
        for ch in 0..ch_count {
            let outgoing = self.tail[base + ch] as f64;
            frame[ch] = outgoing * gain_out + frame[ch] * gain_in;
        }

        self.cursor_frame += 1;
        if self.cursor_frame >= self.total_frames {
            self.active = false;
            self.tail.clear();
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn equal_power_crossfade_preserves_constant_power_at_midpoint() {
        let mut xf = CrossfadeBlender::new(2);
        // 100 stereo frames of constant outgoing signal = 1.0
        let tail = vec![1.0_f32; 200];
        assert_eq!(xf.start_tail(&tail), Ok(100));
        assert!(xf.is_active());

        let mut mid_out = 0.0;
        for i in 0..100 {
            let mut fr = [1.0_f64, 1.0_f64];
            xf.process_frame_f64(&mut fr);
            if i == 0 {
                // Start: 100% outgoing, 0% incoming -> 1.0
                assert!((fr[0] - 1.0).abs() < 1e-6);
            }
            if i == 50 {
                mid_out = fr[0];
            }
        }
        assert!(!xf.is_active());
        // At 50% equal-power: cos(pi/4) + sin(pi/4) = sqrt(2) ~= 1.4142 for correlated signals
        // (and 0.5 + 0.5 = 1.0 power for uncorrelated tracks).
        assert!(
            (mid_out - std::f64::consts::SQRT_2).abs() < 0.02,
            "midpoint equal-power sum mismatch: {mid_out}"
        );
    }
}
