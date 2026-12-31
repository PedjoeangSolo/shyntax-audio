//! Binary codec and parameter model for **Beta.12 Pro Extension V2** (56 bytes, LE).
//!
//! Keeps Snapshot V2 (276 bytes) and Pro DSP Extension V1 (292 bytes) 100%
//! backward-compatible while carrying beta.12 audiophile controls:
//! - Partitioned FFT Convolver FIR (enable, dry/wet mix `0..1`, trim gain `-18..+12 dB`)
//! - Per-band Pro PEQ Channel Routing (`Stereo / Left / Right / Mid / Side`) for all 10 bands
//! - Tube / Tape Harmonic Warmth (`Off / Tube / Tape`, drive `0..1`, mix `0..1`)
//! - Output Dither Mode (`Off / TPDF-16 / TPDF-24 / F-Weighted-16 / F-Weighted-24`)

use crate::convolver::{CONVOLVER_MAX_GAIN_DB, CONVOLVER_MIN_GAIN_DB};
use crate::dither::DitherMode;
use crate::engine::STATUS_INVALID_SNAPSHOT;
use crate::pro_ext::PRO_PARAMETRIC_BAND_COUNT;
use crate::warmth::WarmthMode;

pub const BETA12_EXT_VERSION: u32 = 1;
pub const BETA12_EXT_BYTE_SIZE: usize = 56;

pub const BETA12_FLAG_CONVOLVER_ENABLED: u32 = 1 << 0;
pub const BETA12_FLAGS_KNOWN_MASK: u32 = BETA12_FLAG_CONVOLVER_ENABLED;

/// Per-band channel routing for 10-band Pro Parametric EQ (Dual-Mono & Mid/Side EQ).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u8)]
pub enum PeqChannelMode {
    Stereo = 0,
    LeftOnly = 1,
    RightOnly = 2,
    MidOnly = 3,
    SideOnly = 4,
}

impl PeqChannelMode {
    #[inline]
    pub const fn from_u8(code: u8) -> Option<Self> {
        match code {
            0 => Some(Self::Stereo),
            1 => Some(Self::LeftOnly),
            2 => Some(Self::RightOnly),
            3 => Some(Self::MidOnly),
            4 => Some(Self::SideOnly),
            _ => None,
        }
    }
}

/// Complete Beta.12 Audiophile Extension payload (56 bytes, little-endian).
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct Beta12Extension {
    pub convolver_enabled: bool,
    pub convolver_mix: f32,
    pub convolver_gain_db: f32,
    pub warmth_mode: WarmthMode,
    pub warmth_drive: f32,
    pub warmth_mix: f32,
    pub dither_mode: DitherMode,
    pub peq_channel_modes: [PeqChannelMode; PRO_PARAMETRIC_BAND_COUNT],
}

impl Default for Beta12Extension {
    fn default() -> Self {
        Self {
            convolver_enabled: false,
            convolver_mix: 1.0,
            convolver_gain_db: 0.0,
            warmth_mode: WarmthMode::Off,
            warmth_drive: 0.35,
            warmth_mix: 0.5,
            dither_mode: DitherMode::Off,
            peq_channel_modes: [PeqChannelMode::Stereo; PRO_PARAMETRIC_BAND_COUNT],
        }
    }
}

impl Beta12Extension {
    pub fn to_le_bytes(&self) -> [u8; BETA12_EXT_BYTE_SIZE] {
        let mut out = [0u8; BETA12_EXT_BYTE_SIZE];
        write_u32(&mut out, 0, BETA12_EXT_VERSION);
        let mut flags = 0u32;
        if self.convolver_enabled {
            flags |= BETA12_FLAG_CONVOLVER_ENABLED;
        }
        write_u32(&mut out, 4, flags);
        write_f32(&mut out, 8, self.convolver_mix.clamp(0.0, 1.0));
        write_f32(
            &mut out,
            12,
            self.convolver_gain_db
                .clamp(CONVOLVER_MIN_GAIN_DB, CONVOLVER_MAX_GAIN_DB),
        );
        write_u32(&mut out, 16, self.warmth_mode as u32);
        write_f32(&mut out, 20, self.warmth_drive.clamp(0.0, 1.0));
        write_f32(&mut out, 24, self.warmth_mix.clamp(0.0, 1.0));
        write_u32(&mut out, 28, self.dither_mode as u32);
        for (i, &mode) in self.peq_channel_modes.iter().enumerate() {
            out[32 + i] = mode as u8;
        }
        // Bytes 42..56 reserved zero.
        out
    }

    pub fn from_le_bytes(bytes: &[u8]) -> Result<Self, i32> {
        if bytes.len() != BETA12_EXT_BYTE_SIZE {
            return Err(STATUS_INVALID_SNAPSHOT);
        }
        if read_u32(bytes, 0) != BETA12_EXT_VERSION {
            return Err(STATUS_INVALID_SNAPSHOT);
        }
        let flags = read_u32(bytes, 4);
        if (flags & !BETA12_FLAGS_KNOWN_MASK) != 0 {
            return Err(STATUS_INVALID_SNAPSHOT);
        }
        let convolver_mix = read_f32_in(bytes, 8, 0.0, 1.0)?;
        let convolver_gain_db =
            read_f32_in(bytes, 12, CONVOLVER_MIN_GAIN_DB, CONVOLVER_MAX_GAIN_DB)?;
        let warmth_mode =
            WarmthMode::from_u32(read_u32(bytes, 16)).ok_or(STATUS_INVALID_SNAPSHOT)?;
        let warmth_drive = read_f32_in(bytes, 20, 0.0, 1.0)?;
        let warmth_mix = read_f32_in(bytes, 24, 0.0, 1.0)?;
        let dither_mode =
            DitherMode::from_u32(read_u32(bytes, 28)).ok_or(STATUS_INVALID_SNAPSHOT)?;
        let mut peq_channel_modes = [PeqChannelMode::Stereo; PRO_PARAMETRIC_BAND_COUNT];
        for (i, slot) in peq_channel_modes.iter_mut().enumerate() {
            *slot = PeqChannelMode::from_u8(bytes[32 + i]).ok_or(STATUS_INVALID_SNAPSHOT)?;
        }

        Ok(Self {
            convolver_enabled: (flags & BETA12_FLAG_CONVOLVER_ENABLED) != 0,
            convolver_mix,
            convolver_gain_db,
            warmth_mode,
            warmth_drive,
            warmth_mix,
            dither_mode,
            peq_channel_modes,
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
    fn beta12_ext_roundtrip_and_strict_validation() {
        let mut ext = Beta12Extension::default();
        ext.convolver_enabled = true;
        ext.convolver_mix = 0.65;
        ext.convolver_gain_db = -3.5;
        ext.warmth_mode = WarmthMode::Tube;
        ext.warmth_drive = 0.45;
        ext.warmth_mix = 0.7;
        ext.dither_mode = DitherMode::FWeighted16;
        ext.peq_channel_modes[0] = PeqChannelMode::MidOnly;
        ext.peq_channel_modes[1] = PeqChannelMode::SideOnly;
        ext.peq_channel_modes[2] = PeqChannelMode::LeftOnly;
        ext.peq_channel_modes[3] = PeqChannelMode::RightOnly;

        let bytes = ext.to_le_bytes();
        assert_eq!(bytes.len(), BETA12_EXT_BYTE_SIZE);
        let decoded = Beta12Extension::from_le_bytes(&bytes).expect("valid Beta12Extension");
        assert_eq!(decoded, ext);

        let mut bad_ch = bytes;
        bad_ch[32] = 9;
        assert_eq!(
            Beta12Extension::from_le_bytes(&bad_ch).unwrap_err(),
            STATUS_INVALID_SNAPSHOT
        );

        let mut bad_warmth = bytes;
        write_u32(&mut bad_warmth, 16, 7);
        assert_eq!(
            Beta12Extension::from_le_bytes(&bad_warmth).unwrap_err(),
            STATUS_INVALID_SNAPSHOT
        );
    }
}
