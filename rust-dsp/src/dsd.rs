//! Audiophile 64-tap Kaiser FIR DSD-to-PCM Decimator (DSD64 / DSD128 / DSD256).
//!
//! Converts 1-bit PDM DSD bitstreams (both Sony `.dsf` LSB-first and Philips
//! `.dff` MSB-first) to clean Float32 PCM using an 8-byte precomputed lookup
//! table (LUT) over a symmetric 64-tap Kaiser (`beta = 8.5`) low-pass FIR kernel.
//!
//! Decimation factors supported:
//! - `32:1` (DSD64 2.8224 MHz -> 88.2 kHz PCM; DSD128 5.6448 MHz -> 176.4 kHz)
//! - `64:1` (DSD64 2.8224 MHz -> 44.1 kHz PCM; DSD128 5.6448 MHz -> 88.2 kHz)

use std::f64::consts::PI;

const MAX_CH: usize = 8;
const FIR_TAPS: usize = 64;
const FIR_BYTES: usize = FIR_TAPS / 8; // 8 bytes = 64 bits

/// Stateful multi-channel DSD-to-PCM FIR decimator with 8-byte LUT acceleration.
#[derive(Debug, Clone)]
pub struct DsdDecimator {
    channels: usize,
    decimation_bytes: usize, // 4 bytes = 32:1, 8 bytes = 64:1
    lsb_first: bool,
    /// `lut[byte_pos][byte_val]` = weighted contribution of 8 DSD bits at `byte_pos`.
    lut: [[f32; 256]; FIR_BYTES],
    /// Rolling 8-byte history per channel (`hist[ch][0]` is oldest, `hist[ch][7]` is newest).
    hist: [[u8; FIR_BYTES]; MAX_CH],
}

impl DsdDecimator {
    /// Creates a new decimator for `channels` (`1..=8`), `decimation_factor` (`32` or `64`),
    /// and bit ordering (`lsb_first = true` for `.dsf`, `false` for `.dff`).
    pub fn new(channels: usize, decimation_factor: usize, lsb_first: bool) -> Result<Self, ()> {
        if !(1..=MAX_CH).contains(&channels) {
            return Err(());
        }
        let decimation_bytes = match decimation_factor {
            32 => 4,
            64 => 8,
            _ => return Err(()),
        };
        let taps = design_kaiser_lowpass(decimation_factor);
        let mut lut = [[0.0_f32; 256]; FIR_BYTES];
        for byte_pos in 0..FIR_BYTES {
            for val in 0..256usize {
                let mut sum = 0.0_f64;
                for bit in 0..8usize {
                    let tap_idx = byte_pos * 8 + bit;
                    let is_one = if lsb_first {
                        ((val >> bit) & 1) != 0
                    } else {
                        ((val >> (7 - bit)) & 1) != 0
                    };
                    let s = if is_one { 1.0 } else { -1.0 };
                    sum += s * taps[tap_idx];
                }
                // +6 dB headroom compensation (SACD 0 dB SACD = -6 dBFS PCM standard -> 0.5x linear
                // or unity scale: keep full dynamic range at 0.92 safety margin against 0 dB DSD).
                lut[byte_pos][val] = (sum * 0.92) as f32;
            }
        }
        Ok(Self {
            channels,
            decimation_bytes,
            lsb_first,
            lut,
            hist: [[0x69; FIR_BYTES]; MAX_CH], // 0x69 = DSD silence pattern (alternating 0/1)
        })
    }

    pub fn reset(&mut self) {
        self.hist = [[0x69; FIR_BYTES]; MAX_CH];
    }

    #[inline]
    pub fn channels(&self) -> usize {
        self.channels
    }

    #[inline]
    pub fn decimation_bytes(&self) -> usize {
        self.decimation_bytes
    }

    #[inline]
    pub fn is_lsb_first(&self) -> bool {
        self.lsb_first
    }

    /// Decodes planar channel blocks (`.dsf` layout: `[ch0_block][ch1_block]...`)
    /// into interleaved Float32 PCM frames.
    ///
    /// `bytes_per_channel` must be a multiple of `self.decimation_bytes`.
    pub fn decode_planar(&mut self, planar_bytes: &[u8], bytes_per_channel: usize, out_pcm: &mut [f32]) -> usize {
        if bytes_per_channel < self.decimation_bytes
            || planar_bytes.len() < bytes_per_channel * self.channels
        {
            return 0;
        }
        let step = self.decimation_bytes;
        let frames = (bytes_per_channel / step).min(out_pcm.len() / self.channels);
        for f in 0..frames {
            let byte_off = f * step;
            for ch in 0..self.channels {
                let ch_base = ch * bytes_per_channel + byte_off;
                let sample = self.push_and_filter(ch, &planar_bytes[ch_base..ch_base + step]);
                out_pcm[f * self.channels + ch] = sample;
            }
        }
        frames
    }

    /// Decodes byte-interleaved DSD stream (`.dff` DSDIFF layout: `[L0, R0, L1, R1, ...]`)
    /// into interleaved Float32 PCM frames.
    pub fn decode_interleaved(&mut self, interleaved_bytes: &[u8], out_pcm: &mut [f32]) -> usize {
        let step = self.decimation_bytes;
        let bytes_per_pcm_frame = step * self.channels;
        if bytes_per_pcm_frame == 0 {
            return 0;
        }
        let frames = (interleaved_bytes.len() / bytes_per_pcm_frame)
            .min(out_pcm.len() / self.channels);
        let mut chunk = [0u8; 8];
        for f in 0..frames {
            let frame_base = f * bytes_per_pcm_frame;
            for ch in 0..self.channels {
                for b in 0..step {
                    chunk[b] = interleaved_bytes[frame_base + b * self.channels + ch];
                }
                let sample = self.push_and_filter(ch, &chunk[..step]);
                out_pcm[f * self.channels + ch] = sample;
            }
        }
        frames
    }

    #[inline]
    fn push_and_filter(&mut self, ch: usize, new_bytes: &[u8]) -> f32 {
        let step = new_bytes.len();
        let h = &mut self.hist[ch];
        if step == FIR_BYTES {
            h.copy_from_slice(new_bytes);
        } else {
            h.copy_within(step..FIR_BYTES, 0);
            h[FIR_BYTES - step..FIR_BYTES].copy_from_slice(new_bytes);
        }
        let mut acc = 0.0_f32;
        for pos in 0..FIR_BYTES {
            acc += self.lut[pos][h[pos] as usize];
        }
        acc.clamp(-1.0, 1.0)
    }
}

fn design_kaiser_lowpass(decimation_factor: usize) -> [f64; FIR_TAPS] {
    let mut taps = [0.0_f64; FIR_TAPS];
    // Cutoff slightly below output Nyquist to reject DSD ultrasonic noise shaping (>50 kHz).
    let fc = 0.42 / (decimation_factor as f64);
    let m = (FIR_TAPS - 1) as f64;
    let half = m * 0.5;
    let beta = 8.5_f64;
    let i0_beta = bessel_i0(beta);

    let mut sum = 0.0_f64;
    for (n, slot) in taps.iter_mut().enumerate() {
        let x = (n as f64) - half;
        let sinc = if x.abs() < 1e-12 {
            2.0 * fc
        } else {
            (2.0 * PI * fc * x).sin() / (PI * x)
        };
        let r = (2.0 * (n as f64) / m) - 1.0;
        let win = bessel_i0(beta * (1.0 - r * r).max(0.0).sqrt()) / i0_beta;
        let v = sinc * win;
        *slot = v;
        sum += v;
    }
    if sum.abs() > 1e-12 {
        for slot in &mut taps {
            *slot /= sum;
        }
    }
    taps
}

fn bessel_i0(x: f64) -> f64 {
    let mut sum = 1.0_f64;
    let mut term = 1.0_f64;
    let half_x = x * 0.5;
    for k in 1..=20 {
        let kf = k as f64;
        term *= (half_x / kf) * (half_x / kf);
        sum += term;
        if term < 1e-15 * sum {
            break;
        }
    }
    sum
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn dsd_silence_pattern_decodes_to_near_zero() {
        let mut dec = DsdDecimator::new(2, 64, true).expect("create decimator");
        // 0x69 = 0b01101001 has equal 1s and 0s (standard SACD silence byte)
        let planar = vec![0x69u8; 64 * 2];
        let mut pcm = vec![0.0_f32; 16 * 2];
        let frames = dec.decode_planar(&planar, 64, &mut pcm);
        assert_eq!(frames, 8);
        for &s in &pcm[..frames * 2] {
            assert!(s.abs() < 0.03, "DSD silence should decode near 0, got {s}");
        }
    }

    #[test]
    fn dsd_all_ones_and_zeros_produce_positive_and_negative_dc() {
        let mut dec = DsdDecimator::new(1, 32, false).expect("create decimator");
        let ones = vec![0xFFu8; 32];
        let mut pcm = vec![0.0_f32; 8];
        let frames = dec.decode_interleaved(&ones, &mut pcm);
        assert_eq!(frames, 8);
        assert!(pcm[frames - 1] > 0.85, "all-1s DSD must decode positive: {}", pcm[frames - 1]);

        let zeros = vec![0x00u8; 32];
        let frames2 = dec.decode_interleaved(&zeros, &mut pcm);
        assert_eq!(frames2, 8);
        assert!(pcm[frames2 - 1] < -0.85, "all-0s DSD must decode negative: {}", pcm[frames2 - 1]);
    }
}
