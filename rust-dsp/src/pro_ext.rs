//! Binary codec and parameter model for **Pro DSP Extension V1** (292 bytes, little-endian).
//!
//! Keeps Snapshot V2 (276 bytes) 100% backward-compatible while carrying:
//! - 10-band Professional Parametric EQ (all 9 topologies `0..=8`, slopes `12/24/36/48 dB/oct`, Q `0.1..18.0`, Gain `-18..+18 dB`)
//! - 3-band Linkwitz-Riley 24 dB/oct Multiband Compressor (Bass / Mid / Treble)
//! - Crossfeed BS2B preset (`0=Bauer`, `1=Chu Moy`, `2=Jan Meier`)
//! - 2× Polyphase Half-Band Oversampling DSP toggle
//! - Full-chain Float64 Internal precision toggle

use crate::biquad::FilterType;
use crate::engine::STATUS_INVALID_SNAPSHOT;
use crate::multiband::{MultibandBandParams, MultibandParams, MULTIBAND_BAND_COUNT};

pub const PRO_EXT_VERSION: u32 = 1;
pub const PRO_EXT_BYTE_SIZE: usize = 292;
pub const PRO_PARAMETRIC_BAND_COUNT: usize = 10;

pub const PRO_FLAG_PEQ10_ENABLED: u32 = 1 << 0;
pub const PRO_FLAG_MULTIBAND_ENABLED: u32 = 1 << 1;
pub const PRO_FLAG_OVERSAMPLE_2X: u32 = 1 << 2;
pub const PRO_FLAG_FLOAT64_INTERNAL: u32 = 1 << 3;
pub const PRO_FLAG_SWAP_LR: u32 = 1 << 4;
pub const PRO_FLAG_INVERT_L: u32 = 1 << 5;
pub const PRO_FLAG_INVERT_R: u32 = 1 << 6;
pub const PRO_FLAG_FINE_VOLUME_ENABLED: u32 = 1 << 7;
pub const PRO_FLAGS_KNOWN_MASK: u32 = PRO_FLAG_PEQ10_ENABLED
    | PRO_FLAG_MULTIBAND_ENABLED
    | PRO_FLAG_OVERSAMPLE_2X
    | PRO_FLAG_FLOAT64_INTERNAL
    | PRO_FLAG_SWAP_LR
    | PRO_FLAG_INVERT_L
    | PRO_FLAG_INVERT_R
    | PRO_FLAG_FINE_VOLUME_ENABLED;

pub const DEFAULT_PRO_PEQ_FREQS_HZ: [f32; PRO_PARAMETRIC_BAND_COUNT] = [
    32.0, 64.0, 125.0, 250.0, 500.0, 1_000.0, 2_000.0, 4_000.0, 8_000.0, 16_000.0,
];

/// Mid/Side studio monitoring mode for stereo channels.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u32)]
pub enum MsMonitorMode {
    Normal = 0,
    MidOnly = 1,
    SideOnly = 2,
}

impl MsMonitorMode {
    #[inline]
    pub const fn from_u32(code: u32) -> Option<Self> {
        match code {
            0 => Some(Self::Normal),
            1 => Some(Self::MidOnly),
            2 => Some(Self::SideOnly),
            _ => None,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u32)]
pub enum CrossfeedPreset {
    /// Bauer stereophonic-to-binaural standard (700 Hz, 4.5 dB feed)
    Bauer = 0,
    /// Chu Moy headphone amp crossfeed (700 Hz, 6.0 dB feed)
    ChuMoy = 1,
    /// Jan Meier gentle long-listening crossfeed (650 Hz, 9.5 dB feed)
    JanMeier = 2,
}

impl CrossfeedPreset {
    #[inline]
    pub const fn from_u32(code: u32) -> Option<Self> {
        match code {
            0 => Some(Self::Bauer),
            1 => Some(Self::ChuMoy),
            2 => Some(Self::JanMeier),
            _ => None,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq)]
pub struct ProParametricBand {
    pub filter_type: FilterType,
    /// Cascade order `1..=4` corresponding to 12 / 24 / 36 / 48 dB/oct.
    pub slope_order: u8,
    pub freq_hz: f32,
    pub gain_db: f32,
    pub q: f32,
}

impl ProParametricBand {
    pub const fn flat(freq_hz: f32) -> Self {
        Self {
            filter_type: FilterType::Peaking,
            slope_order: 1,
            freq_hz,
            gain_db: 0.0,
            q: 1.0,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq)]
pub struct ProDspExtension {
    pub pro_peq_enabled: bool,
    pub multiband: MultibandParams,
    pub oversample_2x: bool,
    pub float64_internal: bool,
    pub crossfeed_preset: CrossfeedPreset,
    pub parametric_bands: [ProParametricBand; PRO_PARAMETRIC_BAND_COUNT],
    pub swap_lr: bool,
    pub invert_l: bool,
    pub invert_r: bool,
    pub ms_monitor_mode: MsMonitorMode,
    pub fine_volume_enabled: bool,
    /// Precision IEM attenuation in dB (`-60.0 ..= 0.0`; `<= -59.95` acts as full mute).
    pub fine_volume_db: f32,
}

impl Default for ProDspExtension {
    fn default() -> Self {
        Self {
            pro_peq_enabled: false,
            multiband: MultibandParams::default(),
            oversample_2x: false,
            float64_internal: false,
            crossfeed_preset: CrossfeedPreset::Bauer,
            parametric_bands: std::array::from_fn(|i| {
                ProParametricBand::flat(DEFAULT_PRO_PEQ_FREQS_HZ[i])
            }),
            swap_lr: false,
            invert_l: false,
            invert_r: false,
            ms_monitor_mode: MsMonitorMode::Normal,
            fine_volume_enabled: false,
            fine_volume_db: 0.0,
        }
    }
}

impl ProDspExtension {
    pub fn to_le_bytes(&self) -> [u8; PRO_EXT_BYTE_SIZE] {
        let mut out = [0u8; PRO_EXT_BYTE_SIZE];
        write_u32(&mut out, 0, PRO_EXT_VERSION);
        let mut flags = 0u32;
        if self.pro_peq_enabled {
            flags |= PRO_FLAG_PEQ10_ENABLED;
        }
        if self.multiband.enabled {
            flags |= PRO_FLAG_MULTIBAND_ENABLED;
        }
        if self.oversample_2x {
            flags |= PRO_FLAG_OVERSAMPLE_2X;
        }
        if self.float64_internal {
            flags |= PRO_FLAG_FLOAT64_INTERNAL;
        }
        if self.swap_lr {
            flags |= PRO_FLAG_SWAP_LR;
        }
        if self.invert_l {
            flags |= PRO_FLAG_INVERT_L;
        }
        if self.invert_r {
            flags |= PRO_FLAG_INVERT_R;
        }
        if self.fine_volume_enabled {
            flags |= PRO_FLAG_FINE_VOLUME_ENABLED;
        }
        write_u32(&mut out, 4, flags);
        write_u32(&mut out, 8, self.crossfeed_preset as u32);
        write_f32(&mut out, 12, self.multiband.low_xover_hz);
        write_f32(&mut out, 16, self.multiband.high_xover_hz);
        for (i, b) in self.multiband.bands.iter().enumerate() {
            let base = 20 + i * 20;
            write_f32(&mut out, base, b.threshold_db);
            write_f32(&mut out, base + 4, b.ratio);
            write_f32(&mut out, base + 8, b.attack_ms);
            write_f32(&mut out, base + 12, b.release_ms);
            write_f32(&mut out, base + 16, b.makeup_db);
        }
        for (i, p) in self.parametric_bands.iter().enumerate() {
            let base = 80 + i * 20;
            write_u32(&mut out, base, p.filter_type as u32);
            write_u32(&mut out, base + 4, p.slope_order.clamp(1, 4) as u32);
            write_f32(&mut out, base + 8, p.freq_hz);
            write_f32(&mut out, base + 12, p.gain_db);
            write_f32(&mut out, base + 16, p.q);
        }
        write_u32(&mut out, 280, self.ms_monitor_mode as u32);
        let fv_db = if self.fine_volume_db == 0.0 {
            0.0_f32
        } else {
            self.fine_volume_db.clamp(-60.0, 0.0)
        };
        write_f32(&mut out, 284, fv_db);
        // Offset 288..291 stays reserved zero
        out
    }

    pub fn from_le_bytes(bytes: &[u8]) -> Result<Self, i32> {
        if bytes.len() != PRO_EXT_BYTE_SIZE {
            return Err(STATUS_INVALID_SNAPSHOT);
        }
        let version = read_u32(bytes, 0);
        if version != PRO_EXT_VERSION {
            return Err(STATUS_INVALID_SNAPSHOT);
        }
        let flags = read_u32(bytes, 4);
        if (flags & !PRO_FLAGS_KNOWN_MASK) != 0 {
            return Err(STATUS_INVALID_SNAPSHOT);
        }
        let crossfeed_preset =
            CrossfeedPreset::from_u32(read_u32(bytes, 8)).ok_or(STATUS_INVALID_SNAPSHOT)?;

        let low_xover = read_f32_in(bytes, 12, 80.0, 600.0)?;
        let high_xover = read_f32_in(bytes, 16, 1_200.0, 8_000.0)?;
        if low_xover >= high_xover {
            return Err(STATUS_INVALID_SNAPSHOT);
        }

        let mut mb_bands = [MultibandBandParams::default(); MULTIBAND_BAND_COUNT];
        for (i, slot) in mb_bands.iter_mut().enumerate() {
            let base = 20 + i * 20;
            *slot = MultibandBandParams {
                threshold_db: read_f32_in(bytes, base, -36.0, 0.0)?,
                ratio: read_f32_in(bytes, base + 4, 1.0, 12.0)?,
                attack_ms: read_f32_in(bytes, base + 8, 1.0, 100.0)?,
                release_ms: read_f32_in(bytes, base + 12, 20.0, 600.0)?,
                makeup_db: read_f32_in(bytes, base + 16, -6.0, 12.0)?,
            };
        }

        let mut peq_bands = [ProParametricBand::flat(1_000.0); PRO_PARAMETRIC_BAND_COUNT];
        for (i, slot) in peq_bands.iter_mut().enumerate() {
            let base = 80 + i * 20;
            let ft = FilterType::from_u32_pro(read_u32(bytes, base))
                .ok_or(STATUS_INVALID_SNAPSHOT)?;
            let slope_u32 = read_u32(bytes, base + 4);
            if !(1..=4).contains(&slope_u32) {
                return Err(STATUS_INVALID_SNAPSHOT);
            }
            let freq_hz = read_f32_in(bytes, base + 8, 10.0, 20_000.0)?;
            let gain_db = read_f32_in(bytes, base + 12, -18.0, 18.0)?;
            let q = read_f32_in(bytes, base + 16, 0.1, 18.0)?;
            *slot = ProParametricBand {
                filter_type: ft,
                slope_order: slope_u32 as u8,
                freq_hz,
                gain_db,
                q,
            };
        }

        let ms_monitor_mode =
            MsMonitorMode::from_u32(read_u32(bytes, 280)).ok_or(STATUS_INVALID_SNAPSHOT)?;
        let fine_volume_db = read_f32_in(bytes, 284, -60.0, 0.0)?;

        Ok(Self {
            pro_peq_enabled: (flags & PRO_FLAG_PEQ10_ENABLED) != 0,
            multiband: MultibandParams {
                enabled: (flags & PRO_FLAG_MULTIBAND_ENABLED) != 0,
                low_xover_hz: low_xover,
                high_xover_hz: high_xover,
                bands: mb_bands,
            },
            oversample_2x: (flags & PRO_FLAG_OVERSAMPLE_2X) != 0,
            float64_internal: (flags & PRO_FLAG_FLOAT64_INTERNAL) != 0,
            crossfeed_preset,
            parametric_bands: peq_bands,
            swap_lr: (flags & PRO_FLAG_SWAP_LR) != 0,
            invert_l: (flags & PRO_FLAG_INVERT_L) != 0,
            invert_r: (flags & PRO_FLAG_INVERT_R) != 0,
            ms_monitor_mode,
            fine_volume_enabled: (flags & PRO_FLAG_FINE_VOLUME_ENABLED) != 0,
            fine_volume_db,
        })
    }
}

#[inline]
fn write_u32(buf: &mut [u8], off: usize, v: u32) {
    buf[off..off + 4].copy_from_slice(&v.to_le_bytes());
}

#[inline]
fn write_f32(buf: &mut [u8], off: usize, v: f32) {
    buf[off..off + 4].copy_from_slice(&v.to_le_bytes());
}

#[inline]
fn read_u32(buf: &[u8], off: usize) -> u32 {
    u32::from_le_bytes([buf[off], buf[off + 1], buf[off + 2], buf[off + 3]])
}

#[inline]
fn read_f32_in(buf: &[u8], off: usize, min: f32, max: f32) -> Result<f32, i32> {
    let v = f32::from_le_bytes([buf[off], buf[off + 1], buf[off + 2], buf[off + 3]]);
    if !v.is_finite() || v < min || v > max {
        Err(STATUS_INVALID_SNAPSHOT)
    } else {
        Ok(v)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn pro_ext_v1_roundtrip_and_strict_validation() {
        let mut ext = ProDspExtension::default();
        ext.pro_peq_enabled = true;
        ext.multiband.enabled = true;
        ext.oversample_2x = true;
        ext.float64_internal = true;
        ext.crossfeed_preset = CrossfeedPreset::JanMeier;
        ext.swap_lr = true;
        ext.invert_l = true;
        ext.invert_r = false;
        ext.ms_monitor_mode = MsMonitorMode::SideOnly;
        ext.fine_volume_enabled = true;
        ext.fine_volume_db = -18.5;
        ext.parametric_bands[0] = ProParametricBand {
            filter_type: FilterType::HighPass,
            slope_order: 4,
            freq_hz: 30.0,
            gain_db: 0.0,
            q: 0.707,
        };
        ext.parametric_bands[9] = ProParametricBand {
            filter_type: FilterType::Notch,
            slope_order: 2,
            freq_hz: 7_500.0,
            gain_db: 0.0,
            q: 8.0,
        };
        let bytes = ext.to_le_bytes();
        assert_eq!(bytes.len(), PRO_EXT_BYTE_SIZE);
        let decoded = ProDspExtension::from_le_bytes(&bytes).expect("valid ProDspExtension");
        assert_eq!(decoded, ext);

        // Reject corrupt version, out-of-range slope, invalid M/S mode, and positive fine_volume_db
        let mut bad = bytes;
        write_u32(&mut bad, 0, 99);
        assert_eq!(ProDspExtension::from_le_bytes(&bad).unwrap_err(), STATUS_INVALID_SNAPSHOT);

        let mut bad_slope = bytes;
        write_u32(&mut bad_slope, 84, 5);
        assert_eq!(ProDspExtension::from_le_bytes(&bad_slope).unwrap_err(), STATUS_INVALID_SNAPSHOT);

        let mut bad_ms = bytes;
        write_u32(&mut bad_ms, 280, 9);
        assert_eq!(ProDspExtension::from_le_bytes(&bad_ms).unwrap_err(), STATUS_INVALID_SNAPSHOT);

        let mut bad_fv = bytes;
        write_f32(&mut bad_fv, 284, 3.0);
        assert_eq!(ProDspExtension::from_le_bytes(&bad_fv).unwrap_err(), STATUS_INVALID_SNAPSHOT);
    }
}
