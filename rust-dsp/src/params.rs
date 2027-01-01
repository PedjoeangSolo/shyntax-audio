//! Versioned parameter snapshot model, UI constants, and strict binary codec.
//!
//! # Snapshot V2 Binary Layout (276 bytes, little-endian)
//! Shared identically with `RustDspSnapshotCodec` in `RustDspBridge.kt`:
//!
//! | Byte Offset | Size | Type | Field | Valid Range |
//! |---:|---:|---|---|---|
//! | `0..4` | 4 | `u32` | `version` | Must be `2` ([`SNAPSHOT_VERSION`]) |
//! | `4..8` | 4 | `u32` | `flags` | Bit 0: `enabled`, Bit 1: `eq_enabled`, Bit 2: `limiter_enabled`, Bit 3: `reverb_enabled`; bits 4..31 must be `0` |
//! | `8..12` | 4 | `u32` | `eq_mode` | `0` = Graphic31, `1` = Graphic10, `2` = Parametric |
//! | `12..16` | 4 | `f32` | `preamp_db` | `-12.0..=12.0` |
//! | `16..20` | 4 | `f32` | `stereo_width` | `0.0..=1.0` (UI `0..100` divided by `100`) |
//! | `20..24` | 4 | `f32` | `stereo_balance` | `-1.0..=1.0` (default `0.0`) |
//! | `24..28` | 4 | `f32` | `limiter_ceiling` | `0.1..=1.0` (default `0.8912509`, -1 dBFS) |
//! | `28..32` | 4 | `f32` | `limiter_release_ms` | `5.0..=500.0` (default `50.0` ms) |
//! | `32..156` | 124 | `31 × f32` | `graphic_gains_db` | Each `-12.0..=12.0` |
//! | `156..236` | 80 | `5 × (u32, f32, f32, f32)` | `parametric[0..5]` | `filter_type` `0..=5`, `freq_hz` `20..=20000`, `gain_db` `-12..=12`, `q` `0.3..=4.0` |
//! | `236..240` | 4 | `f32` | `bass_boost` | `0.0..=1.0` (UI `0..100%` divided by `100`) |
//! | `240..244` | 4 | `f32` | `treble_db` | `-12.0..=12.0` (UI `-12..+12 dB`) |
//! | `244..248` | 4 | `f32` | `loudness_mb` | `0.0..=1000.0` (UI `0..1000 mB`) |
//! | `248..252` | 4 | `f32` | `reverb_damp` | `0.0..=1.0` |
//! | `252..256` | 4 | `f32` | `reverb_filter` | `0.0..=1.0` |
//! | `256..260` | 4 | `f32` | `reverb_decay` | `0.0..=1.0` |
//! | `260..264` | 4 | `f32` | `reverb_pre_delay` | `0.0..=1.0` |
//! | `264..268` | 4 | `f32` | `reverb_pre_delay_mix` | `0.0..=1.0` |
//! | `268..272` | 4 | `f32` | `reverb_size` | `0.0..=1.0` |
//! | `272..276` | 4 | `f32` | `reverb_mix` | `0.0..=1.0` |
//!
//! # V1 Snapshot Rejection Policy
//! Legacy V1 snapshots (236 bytes, `version == 1`) are **strictly rejected** with
//! [`STATUS_INVALID_SNAPSHOT`]. Binary DSP snapshots are never persisted to disk
//! (they are encoded live from `SharedPreferences` by Kotlin bundled in the same
//! APK as `libshyntax_rust_dsp.so`), so strict rejection guarantees fast, honest
//! fallback to Legacy if a mismatched `.so` and APK were ever paired, instead of
//! silently zeroing Bass/Treble/Loudness/Reverb.
//!
//! Any snapshot with wrong byte length, unknown version/flags/mode/filter_type,
//! non-finite float (`NaN`/`±Infinity`), or out-of-range value is strictly
//! rejected with [`STATUS_INVALID_SNAPSHOT`] without mutating engine state.

use std::f64::consts::SQRT_2;

use crate::biquad::FilterType;
use crate::engine::STATUS_INVALID_SNAPSHOT;
use crate::reverb::ReverbParams;

/// Current binary snapshot format version (V2: adds Bass, Treble, Loudness, Reverb).
pub const SNAPSHOT_VERSION: u32 = 2;
/// Exact byte length of a V2 snapshot.
pub const SNAPSHOT_V2_BYTE_SIZE: usize = 276;
/// Historical V1 snapshot byte size (strictly rejected in V2).
pub const SNAPSHOT_V1_BYTE_SIZE: usize = 236;

/// Master DSP enable bit (`0` = total bit-exact bypass).
pub const FLAG_ENABLED: u32 = 1 << 0;
/// Equalizer enable bit.
pub const FLAG_EQ_ENABLED: u32 = 1 << 1;
/// Peak limiter enable bit.
pub const FLAG_LIMITER_ENABLED: u32 = 1 << 2;
/// Stereo reverb enable bit (V2).
pub const FLAG_REVERB_ENABLED: u32 = 1 << 3;
/// Mask of all defined flag bits in V2.
pub const FLAGS_KNOWN_MASK: u32 =
    FLAG_ENABLED | FLAG_EQ_ENABLED | FLAG_LIMITER_ENABLED | FLAG_REVERB_ENABLED;

/// Number of bands in 31-band graphic EQ.
pub const GRAPHIC_31_BAND_COUNT: usize = 31;
/// Number of bands in 10-band graphic EQ.
pub const GRAPHIC_10_BAND_COUNT: usize = 10;
/// Number of parametric EQ bands.
pub const PARAMETRIC_BAND_COUNT: usize = 5;

/// ISO 1/3-octave center frequencies (Hz), matching `NativeEqEngine.kt`.
pub const GRAPHIC_31_FREQS_HZ: [f64; GRAPHIC_31_BAND_COUNT] = [
    20.0, 25.0, 31.5, 40.0, 50.0, 63.0, 80.0, 100.0, 125.0, 160.0, 200.0, 250.0, 315.0, 400.0,
    500.0, 630.0, 800.0, 1_000.0, 1_250.0, 1_600.0, 2_000.0, 2_500.0, 3_150.0, 4_000.0, 5_000.0,
    6_300.0, 8_000.0, 10_000.0, 12_500.0, 16_000.0, 20_000.0,
];

/// 1-octave center frequencies (Hz), matching `NativeEqEngine.kt`.
pub const GRAPHIC_10_FREQS_HZ: [f64; GRAPHIC_10_BAND_COUNT] = [
    31.0, 62.0, 125.0, 250.0, 500.0, 1_000.0, 2_000.0, 4_000.0, 8_000.0, 16_000.0,
];

/// Constant-Q for 1/3-octave graphic bands: `Q = 2^(1/6) / (2^(1/3) - 1) ≈ 4.3185`.
/// Adjacent 1/3-octave bands intersect near their geometric midpoint (-3 dB
/// relative bandwidth equals 1/3 octave).
pub const GRAPHIC_31_Q: f64 = 4.318_473_171_369_986;

/// Constant-Q for 1-octave graphic bands: `Q = sqrt(2) / (2 - 1) = sqrt(2) ≈ 1.4142`.
/// Matches 1-octave spacing between adjacent bands (`31..16000 Hz`).
pub const GRAPHIC_10_Q: f64 = SQRT_2;

/// Default 5-band parametric center frequencies (Hz), matching `AudioEffectSettings`.
pub const DEFAULT_PARAMETRIC_FREQS_HZ: [f32; PARAMETRIC_BAND_COUNT] =
    [60.0, 250.0, 1_000.0, 4_000.0, 12_000.0];

pub const MIN_GAIN_DB: f32 = -12.0;
pub const MAX_GAIN_DB: f32 = 12.0;
pub const MIN_PARAM_FREQ_HZ: f32 = 20.0;
pub const MAX_PARAM_FREQ_HZ: f32 = 20_000.0;
pub const MIN_PARAM_Q: f32 = 0.3;
pub const MAX_PARAM_Q: f32 = 4.0;
pub const MIN_STEREO_WIDTH: f32 = 0.0;
pub const MAX_STEREO_WIDTH: f32 = 1.0;
pub const MIN_STEREO_BALANCE: f32 = -1.0;
pub const MAX_STEREO_BALANCE: f32 = 1.0;
pub const MIN_BASS_BOOST: f32 = 0.0;
pub const MAX_BASS_BOOST: f32 = 1.0;
pub const MIN_TREBLE_DB: f32 = -12.0;
pub const MAX_TREBLE_DB: f32 = 12.0;
pub const MIN_LOUDNESS_MB: f32 = 0.0;
pub const MAX_LOUDNESS_MB: f32 = 1_000.0;
pub const MIN_REVERB_KNOB: f32 = 0.0;
pub const MAX_REVERB_KNOB: f32 = 1.0;

/// Default limiter ceiling (-1.0 dBFS), matching `ShyntaxLimiterProcessor.kt`.
pub const DEFAULT_LIMITER_CEILING: f32 = 0.8912509;
pub const MIN_LIMITER_CEILING: f32 = 0.1;
pub const MAX_LIMITER_CEILING: f32 = 1.0;
/// Default limiter exponential release time constant (50 ms), matching `ShyntaxLimiterProcessor.kt`.
pub const DEFAULT_LIMITER_RELEASE_MS: f32 = 50.0;
pub const MIN_LIMITER_RELEASE_MS: f32 = 5.0;
pub const MAX_LIMITER_RELEASE_MS: f32 = 500.0;

/// Equalizer operating mode.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u32)]
pub enum EqMode {
    Graphic31 = 0,
    Graphic10 = 1,
    Parametric = 2,
}

impl EqMode {
    #[inline]
    pub const fn from_u32(code: u32) -> Option<Self> {
        match code {
            0 => Some(Self::Graphic31),
            1 => Some(Self::Graphic10),
            2 => Some(Self::Parametric),
            _ => None,
        }
    }
}

/// Configuration for a single parametric EQ band.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct ParametricBandParams {
    pub filter_type: FilterType,
    pub freq_hz: f32,
    pub gain_db: f32,
    pub q: f32,
}

impl ParametricBandParams {
    pub const fn peaking(freq_hz: f32, gain_db: f32, q: f32) -> Self {
        Self {
            filter_type: FilterType::Peaking,
            freq_hz,
            gain_db,
            q,
        }
    }
}

/// Complete immutable parameter snapshot applied atomically to [`crate::engine::DspEngine`].
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct DspParams {
    pub enabled: bool,
    pub eq_enabled: bool,
    pub eq_mode: EqMode,
    pub preamp_db: f32,
    pub stereo_width: f32,
    pub stereo_balance: f32,
    pub limiter_enabled: bool,
    pub limiter_ceiling: f32,
    pub limiter_release_ms: f32,
    pub graphic_gains_db: [f32; GRAPHIC_31_BAND_COUNT],
    pub parametric_bands: [ParametricBandParams; PARAMETRIC_BAND_COUNT],
    /// Bass boost normalized `0.0..=1.0` (UI `0..100%`).
    pub bass_boost: f32,
    /// Treble shelf gain `-12.0..=12.0` dB (UI `-12..+12 dB`).
    pub treble_db: f32,
    /// Dynamic loudness target `0.0..=1000.0` mB (`0..10 dB`).
    pub loudness_mb: f32,
    /// Stereo reverb controls (`enabled` + 7 UI knobs `0.0..=1.0`).
    pub reverb: ReverbParams,
}

impl Default for DspParams {
    fn default() -> Self {
        Self {
            enabled: true,
            eq_enabled: false,
            eq_mode: EqMode::Graphic31,
            preamp_db: 0.0,
            stereo_width: 0.0,
            stereo_balance: 0.0,
            limiter_enabled: false,
            limiter_ceiling: DEFAULT_LIMITER_CEILING,
            limiter_release_ms: DEFAULT_LIMITER_RELEASE_MS,
            graphic_gains_db: [0.0; GRAPHIC_31_BAND_COUNT],
            parametric_bands: [
                ParametricBandParams::peaking(DEFAULT_PARAMETRIC_FREQS_HZ[0], 0.0, 1.0),
                ParametricBandParams::peaking(DEFAULT_PARAMETRIC_FREQS_HZ[1], 0.0, 1.0),
                ParametricBandParams::peaking(DEFAULT_PARAMETRIC_FREQS_HZ[2], 0.0, 1.0),
                ParametricBandParams::peaking(DEFAULT_PARAMETRIC_FREQS_HZ[3], 0.0, 1.0),
                ParametricBandParams::peaking(DEFAULT_PARAMETRIC_FREQS_HZ[4], 0.0, 1.0),
            ],
            bass_boost: 0.0,
            treble_db: 0.0,
            loudness_mb: 0.0,
            reverb: ReverbParams::default(),
        }
    }
}

impl DspParams {
    /// Validates every scalar and band field strictly against UI/engine bounds.
    pub fn validate(&self) -> Result<(), i32> {
        check_range(self.preamp_db, MIN_GAIN_DB, MAX_GAIN_DB)?;
        check_range(self.stereo_width, MIN_STEREO_WIDTH, MAX_STEREO_WIDTH)?;
        check_range(self.stereo_balance, MIN_STEREO_BALANCE, MAX_STEREO_BALANCE)?;
        check_range(
            self.limiter_ceiling,
            MIN_LIMITER_CEILING,
            MAX_LIMITER_CEILING,
        )?;
        check_range(
            self.limiter_release_ms,
            MIN_LIMITER_RELEASE_MS,
            MAX_LIMITER_RELEASE_MS,
        )?;
        for &g in &self.graphic_gains_db {
            check_range(g, MIN_GAIN_DB, MAX_GAIN_DB)?;
        }
        for band in &self.parametric_bands {
            check_range(band.freq_hz, MIN_PARAM_FREQ_HZ, MAX_PARAM_FREQ_HZ)?;
            check_range(band.gain_db, MIN_GAIN_DB, MAX_GAIN_DB)?;
            check_range(band.q, MIN_PARAM_Q, MAX_PARAM_Q)?;
        }
        check_range(self.bass_boost, MIN_BASS_BOOST, MAX_BASS_BOOST)?;
        check_range(self.treble_db, MIN_TREBLE_DB, MAX_TREBLE_DB)?;
        check_range(self.loudness_mb, MIN_LOUDNESS_MB, MAX_LOUDNESS_MB)?;
        check_range(self.reverb.damp, MIN_REVERB_KNOB, MAX_REVERB_KNOB)?;
        check_range(self.reverb.filter, MIN_REVERB_KNOB, MAX_REVERB_KNOB)?;
        check_range(self.reverb.decay, MIN_REVERB_KNOB, MAX_REVERB_KNOB)?;
        check_range(self.reverb.pre_delay, MIN_REVERB_KNOB, MAX_REVERB_KNOB)?;
        check_range(self.reverb.pre_delay_mix, MIN_REVERB_KNOB, MAX_REVERB_KNOB)?;
        check_range(self.reverb.size, MIN_REVERB_KNOB, MAX_REVERB_KNOB)?;
        check_range(self.reverb.mix, MIN_REVERB_KNOB, MAX_REVERB_KNOB)?;
        Ok(())
    }

    /// Decodes and validates a V2 little-endian snapshot byte slice without heap allocation.
    pub fn from_le_bytes(bytes: &[u8]) -> Result<Self, i32> {
        if bytes.len() != SNAPSHOT_V2_BYTE_SIZE {
            return Err(STATUS_INVALID_SNAPSHOT);
        }

        let version = read_u32_le(bytes, 0);
        if version != SNAPSHOT_VERSION {
            return Err(STATUS_INVALID_SNAPSHOT);
        }

        let flags = read_u32_le(bytes, 4);
        if (flags & !FLAGS_KNOWN_MASK) != 0 {
            return Err(STATUS_INVALID_SNAPSHOT);
        }

        let eq_mode = EqMode::from_u32(read_u32_le(bytes, 8)).ok_or(STATUS_INVALID_SNAPSHOT)?;

        let preamp_db = normalize_zero(read_f32_le(bytes, 12));
        let stereo_width = normalize_zero(read_f32_le(bytes, 16));
        let stereo_balance = normalize_zero(read_f32_le(bytes, 20));
        let limiter_ceiling = read_f32_le(bytes, 24);
        let limiter_release_ms = read_f32_le(bytes, 28);

        let mut graphic_gains_db = [0.0_f32; GRAPHIC_31_BAND_COUNT];
        for (i, slot) in graphic_gains_db.iter_mut().enumerate() {
            *slot = normalize_zero(read_f32_le(bytes, 32 + i * 4));
        }

        let mut parametric_bands = [ParametricBandParams::peaking(1_000.0, 0.0, 1.0); PARAMETRIC_BAND_COUNT];
        for (i, slot) in parametric_bands.iter_mut().enumerate() {
            let base = 156 + i * 16;
            let filter_type =
                FilterType::from_u32(read_u32_le(bytes, base)).ok_or(STATUS_INVALID_SNAPSHOT)?;
            let freq_hz = read_f32_le(bytes, base + 4);
            let gain_db = normalize_zero(read_f32_le(bytes, base + 8));
            let q = read_f32_le(bytes, base + 12);
            *slot = ParametricBandParams {
                filter_type,
                freq_hz,
                gain_db,
                q,
            };
        }

        let bass_boost = normalize_zero(read_f32_le(bytes, 236));
        let treble_db = normalize_zero(read_f32_le(bytes, 240));
        let loudness_mb = normalize_zero(read_f32_le(bytes, 244));
        let reverb = ReverbParams {
            enabled: (flags & FLAG_REVERB_ENABLED) != 0,
            damp: normalize_zero(read_f32_le(bytes, 248)),
            filter: normalize_zero(read_f32_le(bytes, 252)),
            decay: normalize_zero(read_f32_le(bytes, 256)),
            pre_delay: normalize_zero(read_f32_le(bytes, 260)),
            pre_delay_mix: normalize_zero(read_f32_le(bytes, 264)),
            size: normalize_zero(read_f32_le(bytes, 268)),
            mix: normalize_zero(read_f32_le(bytes, 272)),
        };

        let params = Self {
            enabled: (flags & FLAG_ENABLED) != 0,
            eq_enabled: (flags & FLAG_EQ_ENABLED) != 0,
            eq_mode,
            preamp_db,
            stereo_width,
            stereo_balance,
            limiter_enabled: (flags & FLAG_LIMITER_ENABLED) != 0,
            limiter_ceiling,
            limiter_release_ms,
            graphic_gains_db,
            parametric_bands,
            bass_boost,
            treble_db,
            loudness_mb,
            reverb,
        };
        params.validate()?;
        Ok(params)
    }

    /// Encodes this snapshot into the exact 276-byte V2 little-endian layout.
    pub fn to_le_bytes(&self) -> [u8; SNAPSHOT_V2_BYTE_SIZE] {
        let mut out = [0u8; SNAPSHOT_V2_BYTE_SIZE];
        let mut flags = 0u32;
        if self.enabled {
            flags |= FLAG_ENABLED;
        }
        if self.eq_enabled {
            flags |= FLAG_EQ_ENABLED;
        }
        if self.limiter_enabled {
            flags |= FLAG_LIMITER_ENABLED;
        }
        if self.reverb.enabled {
            flags |= FLAG_REVERB_ENABLED;
        }

        write_u32_le(&mut out, 0, SNAPSHOT_VERSION);
        write_u32_le(&mut out, 4, flags);
        write_u32_le(&mut out, 8, self.eq_mode as u32);
        write_f32_le(&mut out, 12, self.preamp_db);
        write_f32_le(&mut out, 16, self.stereo_width);
        write_f32_le(&mut out, 20, self.stereo_balance);
        write_f32_le(&mut out, 24, self.limiter_ceiling);
        write_f32_le(&mut out, 28, self.limiter_release_ms);

        for (i, &g) in self.graphic_gains_db.iter().enumerate() {
            write_f32_le(&mut out, 32 + i * 4, g);
        }
        for (i, band) in self.parametric_bands.iter().enumerate() {
            let base = 156 + i * 16;
            write_u32_le(&mut out, base, band.filter_type as u32);
            write_f32_le(&mut out, base + 4, band.freq_hz);
            write_f32_le(&mut out, base + 8, band.gain_db);
            write_f32_le(&mut out, base + 12, band.q);
        }

        write_f32_le(&mut out, 236, self.bass_boost);
        write_f32_le(&mut out, 240, self.treble_db);
        write_f32_le(&mut out, 244, self.loudness_mb);
        write_f32_le(&mut out, 248, self.reverb.damp);
        write_f32_le(&mut out, 252, self.reverb.filter);
        write_f32_le(&mut out, 256, self.reverb.decay);
        write_f32_le(&mut out, 260, self.reverb.pre_delay);
        write_f32_le(&mut out, 264, self.reverb.pre_delay_mix);
        write_f32_le(&mut out, 268, self.reverb.size);
        write_f32_le(&mut out, 272, self.reverb.mix);
        out
    }
}

#[inline]
fn check_range(value: f32, min: f32, max: f32) -> Result<(), i32> {
    if !value.is_finite() || value < min || value > max {
        Err(STATUS_INVALID_SNAPSHOT)
    } else {
        Ok(())
    }
}

#[inline]
fn normalize_zero(value: f32) -> f32 {
    if value == 0.0 {
        0.0
    } else {
        value
    }
}

#[inline]
fn read_u32_le(bytes: &[u8], offset: usize) -> u32 {
    u32::from_le_bytes([
        bytes[offset],
        bytes[offset + 1],
        bytes[offset + 2],
        bytes[offset + 3],
    ])
}

#[inline]
fn read_f32_le(bytes: &[u8], offset: usize) -> f32 {
    f32::from_le_bytes([
        bytes[offset],
        bytes[offset + 1],
        bytes[offset + 2],
        bytes[offset + 3],
    ])
}

#[inline]
fn write_u32_le(bytes: &mut [u8], offset: usize, value: u32) {
    bytes[offset..offset + 4].copy_from_slice(&value.to_le_bytes());
}

#[inline]
fn write_f32_le(bytes: &mut [u8], offset: usize, value: f32) {
    bytes[offset..offset + 4].copy_from_slice(&value.to_le_bytes());
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn snapshot_v2_round_trip_and_exact_byte_size() {
        let mut params = DspParams::default();
        params.eq_enabled = true;
        params.eq_mode = EqMode::Parametric;
        params.preamp_db = -3.5;
        params.stereo_width = 0.65;
        params.stereo_balance = -0.25;
        params.limiter_enabled = true;
        params.graphic_gains_db[17] = 4.5;
        params.parametric_bands[0] = ParametricBandParams {
            filter_type: FilterType::LowShelf,
            freq_hz: 80.0,
            gain_db: 5.0,
            q: 0.707,
        };
        params.parametric_bands[4] = ParametricBandParams {
            filter_type: FilterType::HighPass,
            freq_hz: 30.0,
            gain_db: 0.0,
            q: 0.707,
        };
        params.bass_boost = 0.75;
        params.treble_db = -4.0;
        params.loudness_mb = 650.0;
        params.reverb = ReverbParams {
            enabled: true,
            damp: 0.45,
            filter: 0.30,
            decay: 0.70,
            pre_delay: 0.15,
            pre_delay_mix: 0.35,
            size: 0.80,
            mix: 0.50,
        };

        let bytes = params.to_le_bytes();
        assert_eq!(bytes.len(), SNAPSHOT_V2_BYTE_SIZE);
        let decoded = DspParams::from_le_bytes(&bytes).unwrap();
        assert_eq!(decoded, params);
    }

    #[test]
    fn snapshot_rejects_v1_wrong_length_version_flags_enums_and_corrupt_floats() {
        let valid = DspParams::default().to_le_bytes();

        // Legacy V1 236-byte snapshot (with version=1) must be strictly rejected.
        let mut legacy_v1 = [0u8; SNAPSHOT_V1_BYTE_SIZE];
        legacy_v1.copy_from_slice(&valid[..SNAPSHOT_V1_BYTE_SIZE]);
        write_u32_le(&mut legacy_v1, 0, 1);
        assert_eq!(
            DspParams::from_le_bytes(&legacy_v1).unwrap_err(),
            STATUS_INVALID_SNAPSHOT
        );

        // Wrong length
        assert_eq!(
            DspParams::from_le_bytes(&valid[..SNAPSHOT_V2_BYTE_SIZE - 1]).unwrap_err(),
            STATUS_INVALID_SNAPSHOT
        );
        let mut too_long = valid.to_vec();
        too_long.push(0);
        assert_eq!(
            DspParams::from_le_bytes(&too_long).unwrap_err(),
            STATUS_INVALID_SNAPSHOT
        );

        // Wrong version (1 or 3)
        let mut bad_ver = valid;
        write_u32_le(&mut bad_ver, 0, 1);
        assert_eq!(
            DspParams::from_le_bytes(&bad_ver).unwrap_err(),
            STATUS_INVALID_SNAPSHOT
        );
        write_u32_le(&mut bad_ver, 0, 3);
        assert_eq!(
            DspParams::from_le_bytes(&bad_ver).unwrap_err(),
            STATUS_INVALID_SNAPSHOT
        );

        // Unknown flag bit (bit 4 and above)
        let mut bad_flag = valid;
        write_u32_le(&mut bad_flag, 4, 1 << 4);
        assert_eq!(
            DspParams::from_le_bytes(&bad_flag).unwrap_err(),
            STATUS_INVALID_SNAPSHOT
        );

        // Invalid eq_mode
        let mut bad_mode = valid;
        write_u32_le(&mut bad_mode, 8, 99);
        assert_eq!(
            DspParams::from_le_bytes(&bad_mode).unwrap_err(),
            STATUS_INVALID_SNAPSHOT
        );

        // NaN preamp
        let mut nan_preamp = valid;
        write_f32_le(&mut nan_preamp, 12, f32::NAN);
        assert_eq!(
            DspParams::from_le_bytes(&nan_preamp).unwrap_err(),
            STATUS_INVALID_SNAPSHOT
        );

        // Out-of-range graphic band
        let mut oob_band = valid;
        write_f32_le(&mut oob_band, 32 + 10 * 4, 12.5);
        assert_eq!(
            DspParams::from_le_bytes(&oob_band).unwrap_err(),
            STATUS_INVALID_SNAPSHOT
        );

        // Invalid parametric filter type
        let mut bad_ft = valid;
        write_u32_le(&mut bad_ft, 156, 6);
        assert_eq!(
            DspParams::from_le_bytes(&bad_ft).unwrap_err(),
            STATUS_INVALID_SNAPSHOT
        );

        // Out-of-range parametric Q
        let mut bad_q = valid;
        write_f32_le(&mut bad_q, 156 + 12, 0.2);
        assert_eq!(
            DspParams::from_le_bytes(&bad_q).unwrap_err(),
            STATUS_INVALID_SNAPSHOT
        );

        // V2 new field bounds & NaN rejection: bass_boost, treble_db, loudness_mb, reverb knobs.
        for &(offset, bad_val) in &[
            (236usize, -0.01_f32),
            (236, 1.01),
            (236, f32::NAN),
            (240, -12.1),
            (240, 12.1),
            (240, f32::INFINITY),
            (244, -1.0),
            (244, 1_000.1),
            (244, f32::NAN),
            (248, 1.5),
            (252, -0.1),
            (256, f32::NAN),
            (260, 1.1),
            (264, -0.5),
            (268, f32::NEG_INFINITY),
            (272, 1.01),
        ] {
            let mut bad = valid;
            write_f32_le(&mut bad, offset, bad_val);
            assert_eq!(
                DspParams::from_le_bytes(&bad).unwrap_err(),
                STATUS_INVALID_SNAPSHOT,
                "Expected rejection at offset {offset} for {bad_val}"
            );
        }
    }

    #[test]
    fn snapshot_v2_golden_byte_vector_for_kotlin_parity() {
        let mut p = DspParams::default();
        p.enabled = true;
        p.eq_enabled = true;
        p.eq_mode = EqMode::Parametric;
        p.preamp_db = -3.0;
        p.stereo_width = 0.5;
        p.stereo_balance = 0.25;
        p.limiter_enabled = true;
        p.graphic_gains_db[17] = 5.5;
        p.parametric_bands[0] = ParametricBandParams {
            filter_type: FilterType::LowShelf,
            freq_hz: 90.0,
            gain_db: 4.0,
            q: 0.707,
        };
        p.parametric_bands[4] = ParametricBandParams {
            filter_type: FilterType::HighPass,
            freq_hz: 40.0,
            gain_db: 0.0,
            q: 0.707,
        };
        p.bass_boost = 0.75;
        p.treble_db = -6.0;
        p.loudness_mb = 500.0;
        p.reverb = ReverbParams {
            enabled: true,
            damp: 0.50,
            filter: 0.35,
            decay: 0.70,
            pre_delay: 0.15,
            pre_delay_mix: 0.30,
            size: 0.70,
            mix: 0.50,
        };

        let bytes = p.to_le_bytes();
        assert_eq!(bytes.len(), SNAPSHOT_V2_BYTE_SIZE);
        // Compute FNV-1a 64-bit hash over all 276 bytes for byte-for-byte parity with Kotlin test.
        let mut fnv: u64 = 0xcbf2_9ce4_8422_2325;
        for &b in &bytes {
            fnv ^= b as u64;
            fnv = fnv.wrapping_mul(0x0000_0100_0000_01b3);
        }
        eprintln!("[GOLDEN V2 FNV64] 0x{fnv:016x}");
        assert_eq!(fnv, 0xab2f_17cb_fce8_d1f6);
        assert_eq!(read_u32_le(&bytes, 0), 2);
        assert_eq!(read_u32_le(&bytes, 4), 0x0f);
        assert_eq!(read_f32_le(&bytes, 236), 0.75);
        assert_eq!(read_f32_le(&bytes, 240), -6.0);
        assert_eq!(read_f32_le(&bytes, 244), 500.0);
        assert_eq!(read_f32_le(&bytes, 248), 0.50);
        assert_eq!(read_f32_le(&bytes, 252), 0.35);
        assert_eq!(read_f32_le(&bytes, 256), 0.70);
        assert_eq!(read_f32_le(&bytes, 260), 0.15);
        assert_eq!(read_f32_le(&bytes, 264), 0.30);
        assert_eq!(read_f32_le(&bytes, 268), 0.70);
        assert_eq!(read_f32_le(&bytes, 272), 0.50);
    }
}
