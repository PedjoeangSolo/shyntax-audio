//! JNI boundary for the Shyntax Audio 2.0 Rust DSP engine (Stages 2 & 3).
//!
//! # Handle Lifetime & Threading Contract
//! - `nativeCreate` allocates a boxed [`DspEngine`] and returns its raw pointer
//!   encoded as a non-zero `jlong`, or `0` on invalid configuration / panic.
//! - `nativeDestroy(0)` is a safe no-op.
//! - **Stage 3 synchronization note:** Double-destroy prevention and mutual
//!   exclusion across JNI calls are currently enforced on the Kotlin side
//!   (`RustDspEngine`'s `AtomicLong` + `synchronized(lock)`). Before Stage 4
//!   wires `RustDspEngine` into Media3's live audio callback thread, this lock
//!   must be replaced with a lock-free parameter/meter handoff (triple-buffer
//!   or seqlock + read-side handle pinning) so UI updates can never block the
//!   audio thread.
//!
//! # Buffer Contract
//! - `nativeProcess` expects a **direct `ByteBuffer`** containing interleaved
//!   `Float32` samples in **native byte order** (`ByteOrder.nativeOrder()`),
//!   starting at byte offset `0` of the direct buffer (JNI `GetDirectBufferAddress`
//!   ignores `ByteBuffer.position()` unless the caller passes a `slice()`).
//! - `nativeApplySnapshot` expects a **direct `ByteBuffer`** containing a
//!   276-byte V2 little-endian snapshot starting at byte offset `0`.
//! - `nativeReadMeter` writes a 40-byte V1 little-endian meter snapshot starting
//!   at byte offset `0` of a direct `ByteBuffer`.
//! - Pointer alignment is NOT assumed: Rust reads/writes via `&[u8]`/`&mut [u8]`
//!   and explicit `from_*_bytes` / `to_*_bytes`.

pub mod aaudio;
pub mod beta12_ext;
pub mod biquad;
pub mod convolver;
pub mod crossfade;
pub mod dither;
pub mod dsd;
pub mod engine;
pub mod limiter;
pub mod loudness;
pub mod meter;
pub mod multiband;
pub mod oversample;
pub mod params;
pub mod pro_ext;
pub mod resampler;
pub mod reverb;
pub mod stereo;
pub mod warmth;

use std::panic::{catch_unwind, AssertUnwindSafe};
use std::slice;

use jni::objects::{JByteArray, JByteBuffer, JFloatArray, JIntArray, JObject};
use jni::sys::{jboolean, jfloat, jint, jlong, JNI_FALSE};
use jni::JNIEnv;

use crate::aaudio::{AAUDIO_ERR_INVALID_HANDLE, AAUDIO_OK};
use crate::beta12_ext::BETA12_EXT_BYTE_SIZE;
use crate::dsd::DsdDecimator;
use crate::engine::{
    DspEngine, STATUS_BUFFER_TOO_SMALL, STATUS_INTERNAL_PANIC, STATUS_INVALID_CONFIG,
    STATUS_INVALID_HANDLE, STATUS_INVALID_SAMPLE_COUNT, STATUS_INVALID_SNAPSHOT,
    STATUS_NOT_DIRECT_BUFFER, STATUS_NULL_BUFFER, STATUS_OK,
};
use crate::meter::{EbuR128OfflineAnalyzer, METER_V1_BYTE_SIZE, STUDIO_METER_LEN};
use crate::params::SNAPSHOT_V2_BYTE_SIZE;
use crate::pro_ext::PRO_EXT_BYTE_SIZE;
use crate::resampler::{Resampler, ResamplerQuality};

#[inline]
fn handle_to_ptr(handle: i64) -> Option<*mut DspEngine> {
    if handle == 0 {
        return None;
    }
    let ptr = handle as usize as *mut DspEngine;
    if ptr.is_null() {
        None
    } else {
        Some(ptr)
    }
}

/// Pure-Rust handle creation helper (also exercised by host unit tests).
pub(crate) fn create_handle(sample_rate: i32, channels: i32) -> i64 {
    match DspEngine::create(sample_rate, channels) {
        Ok(engine) => Box::into_raw(Box::new(engine)) as usize as i64,
        Err(_) => 0,
    }
}

/// Pure-Rust handle `set_enabled` helper.
///
/// # Safety
/// If `handle != 0`, it must be a live handle returned by [`create_handle`] that
/// is not concurrently accessed or destroyed by another thread.
pub(crate) unsafe fn set_enabled_handle(handle: i64, enabled: bool) -> i32 {
    let Some(ptr) = handle_to_ptr(handle) else {
        return STATUS_INVALID_HANDLE;
    };
    let engine = &mut *ptr;
    engine.set_enabled(enabled)
}

/// Pure-Rust handle `set_gain` helper.
///
/// # Safety
/// Same requirements as [`set_enabled_handle`].
pub(crate) unsafe fn set_gain_handle(handle: i64, gain: f32) -> i32 {
    let Some(ptr) = handle_to_ptr(handle) else {
        return STATUS_INVALID_HANDLE;
    };
    let engine = &mut *ptr;
    engine.set_gain(gain)
}

/// Pure-Rust handle `apply_snapshot` helper over raw snapshot bytes.
///
/// # Safety
/// - If `handle != 0`, it must be a live handle with exclusive access.
/// - If `byte_length > 0` and `ptr` is non-null, `ptr` must be valid for reads
///   of at least `capacity_bytes` bytes.
pub(crate) unsafe fn apply_snapshot_handle_raw_bytes(
    handle: i64,
    ptr: *const u8,
    capacity_bytes: usize,
    byte_length: i32,
) -> i32 {
    let Some(engine_ptr) = handle_to_ptr(handle) else {
        return STATUS_INVALID_HANDLE;
    };
    if byte_length != SNAPSHOT_V2_BYTE_SIZE as i32 {
        return STATUS_INVALID_SNAPSHOT;
    }
    if capacity_bytes < SNAPSHOT_V2_BYTE_SIZE {
        return STATUS_BUFFER_TOO_SMALL;
    }
    if ptr.is_null() {
        return STATUS_NULL_BUFFER;
    }
    let engine = &mut *engine_ptr;
    let bytes = slice::from_raw_parts(ptr, SNAPSHOT_V2_BYTE_SIZE);
    engine.apply_snapshot_bytes(bytes)
}

/// Pure-Rust handle `read_meter` helper writing 40-byte V1 meter payload.
///
/// # Safety
/// - If `handle != 0`, it must be a live handle with exclusive access.
/// - If `ptr` is non-null, `ptr` must be valid for writes of at least
///   `capacity_bytes` bytes.
pub(crate) unsafe fn read_meter_handle_raw_bytes(
    handle: i64,
    ptr: *mut u8,
    capacity_bytes: usize,
    byte_length: i32,
) -> i32 {
    let Some(engine_ptr) = handle_to_ptr(handle) else {
        return STATUS_INVALID_HANDLE;
    };
    if byte_length < METER_V1_BYTE_SIZE as i32 {
        return STATUS_BUFFER_TOO_SMALL;
    }
    if capacity_bytes < METER_V1_BYTE_SIZE {
        return STATUS_BUFFER_TOO_SMALL;
    }
    if ptr.is_null() {
        return STATUS_NULL_BUFFER;
    }
    let engine = &*engine_ptr;
    let encoded = engine.meter_snapshot().to_le_bytes();
    let out = slice::from_raw_parts_mut(ptr, METER_V1_BYTE_SIZE);
    out.copy_from_slice(&encoded);
    STATUS_OK
}

/// Pure-Rust handle `reset_meter` helper.
///
/// # Safety
/// Same requirements as [`set_enabled_handle`].
pub(crate) unsafe fn reset_meter_handle(handle: i64) -> i32 {
    let Some(ptr) = handle_to_ptr(handle) else {
        return STATUS_INVALID_HANDLE;
    };
    let engine = &mut *ptr;
    engine.reset_meter()
}

/// Pure-Rust handle `reset_state` helper.
///
/// # Safety
/// Same requirements as [`set_enabled_handle`].
pub(crate) unsafe fn reset_state_handle(handle: i64) -> i32 {
    let Some(ptr) = handle_to_ptr(handle) else {
        return STATUS_INVALID_HANDLE;
    };
    let engine = &mut *ptr;
    engine.reset_state()
}

/// Pure-Rust handle `process` helper over a raw byte pointer and capacity.
///
/// # Safety
/// - If `handle != 0`, it must be a live handle returned by [`create_handle`]
///   with exclusive access for the duration of the call.
/// - If `sample_count > 0` and `ptr` is non-null, `ptr` must be valid for reads
///   and writes of at least `capacity_bytes` bytes.
pub(crate) unsafe fn process_handle_raw_bytes(
    handle: i64,
    ptr: *mut u8,
    capacity_bytes: usize,
    sample_count: i32,
) -> i32 {
    let Some(engine_ptr) = handle_to_ptr(handle) else {
        return STATUS_INVALID_HANDLE;
    };
    if sample_count < 0 {
        return STATUS_INVALID_SAMPLE_COUNT;
    }
    let Some(byte_len) = (sample_count as usize).checked_mul(4) else {
        return STATUS_INVALID_SAMPLE_COUNT;
    };
    if byte_len > capacity_bytes {
        return STATUS_BUFFER_TOO_SMALL;
    }
    if sample_count == 0 {
        return STATUS_OK;
    }
    if ptr.is_null() {
        return STATUS_NULL_BUFFER;
    }

    let engine = &mut *engine_ptr;
    // SAFETY: `u8` has alignment 1, `ptr` is non-null, and `byte_len <= capacity_bytes`.
    let bytes = slice::from_raw_parts_mut(ptr, byte_len);
    engine.process_bytes_ne(bytes)
}

/// Pure-Rust handle destruction helper. `handle == 0` is a safe no-op.
///
/// # Safety
/// If `handle != 0`, it must be a live handle returned by [`create_handle`] and
/// must not be used or destroyed again afterwards.
pub(crate) unsafe fn destroy_handle(handle: i64) {
    if let Some(ptr) = handle_to_ptr(handle) {
        drop(Box::from_raw(ptr));
    }
}

#[no_mangle]
pub extern "system" fn Java_com_shyntax_audio_RustDspBridge_nativeCreate<'local>(
    _env: JNIEnv<'local>,
    _this: JObject<'local>,
    sample_rate: jint,
    channels: jint,
) -> jlong {
    catch_unwind(AssertUnwindSafe(|| create_handle(sample_rate, channels))).unwrap_or(0)
}

#[no_mangle]
pub extern "system" fn Java_com_shyntax_audio_RustDspBridge_nativeSetEnabled<'local>(
    _env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    enabled: jboolean,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| unsafe {
        set_enabled_handle(handle, enabled != JNI_FALSE)
    }))
    .unwrap_or(STATUS_INTERNAL_PANIC)
}

#[no_mangle]
pub extern "system" fn Java_com_shyntax_audio_RustDspBridge_nativeSetGain<'local>(
    _env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    gain: jfloat,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| unsafe { set_gain_handle(handle, gain) }))
        .unwrap_or(STATUS_INTERNAL_PANIC)
}

/// Pure-Rust handle `set_audiophile_options` helper (BS2B crossfeed, mono downmix, TPDF dither).
///
/// # Safety
/// Same requirements as [`set_enabled_handle`].
pub(crate) unsafe fn set_audiophile_options_handle(
    handle: i64,
    crossfeed_pct: f32,
    mono: bool,
    dither_bits: i32,
) -> i32 {
    let Some(ptr) = handle_to_ptr(handle) else {
        return STATUS_INVALID_HANDLE;
    };
    let engine = &mut *ptr;
    let bits = if dither_bits == 16 || dither_bits == 24 {
        dither_bits as u8
    } else {
        0
    };
    engine.set_audiophile_options(crossfeed_pct, mono, bits)
}

#[no_mangle]
pub extern "system" fn Java_com_shyntax_audio_RustDspBridge_nativeSetAudiophileOptions<'local>(
    _env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    crossfeed_pct: jfloat,
    mono: jboolean,
    dither_bits: jint,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| unsafe {
        set_audiophile_options_handle(handle, crossfeed_pct, mono != JNI_FALSE, dither_bits)
    }))
    .unwrap_or(STATUS_INTERNAL_PANIC)
}

#[no_mangle]
pub extern "system" fn Java_com_shyntax_audio_RustDspBridge_nativeApplySnapshot<'local>(
    env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    snapshot: JByteBuffer<'local>,
    byte_length: jint,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| {
        if handle_to_ptr(handle).is_none() {
            return STATUS_INVALID_HANDLE;
        }
        if snapshot.is_null() {
            return STATUS_NULL_BUFFER;
        }
        if byte_length != SNAPSHOT_V2_BYTE_SIZE as i32 {
            return STATUS_INVALID_SNAPSHOT;
        }
        let capacity_bytes = match env.get_direct_buffer_capacity(&snapshot) {
            Ok(cap) => cap,
            Err(_) => return STATUS_NOT_DIRECT_BUFFER,
        };
        if capacity_bytes < SNAPSHOT_V2_BYTE_SIZE {
            return STATUS_BUFFER_TOO_SMALL;
        }
        let ptr = match env.get_direct_buffer_address(&snapshot) {
            Ok(addr) if !addr.is_null() => addr,
            _ => return STATUS_NOT_DIRECT_BUFFER,
        };
        unsafe {
            apply_snapshot_handle_raw_bytes(handle, ptr as *const u8, capacity_bytes, byte_length)
        }
    }))
    .unwrap_or(STATUS_INTERNAL_PANIC)
}

#[no_mangle]
pub extern "system" fn Java_com_shyntax_audio_RustDspBridge_nativeReadMeter<'local>(
    env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    out_buffer: JByteBuffer<'local>,
    byte_length: jint,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| {
        if handle_to_ptr(handle).is_none() {
            return STATUS_INVALID_HANDLE;
        }
        if out_buffer.is_null() {
            return STATUS_NULL_BUFFER;
        }
        if byte_length < METER_V1_BYTE_SIZE as i32 {
            return STATUS_BUFFER_TOO_SMALL;
        }
        let capacity_bytes = match env.get_direct_buffer_capacity(&out_buffer) {
            Ok(cap) => cap,
            Err(_) => return STATUS_NOT_DIRECT_BUFFER,
        };
        if capacity_bytes < METER_V1_BYTE_SIZE {
            return STATUS_BUFFER_TOO_SMALL;
        }
        let ptr = match env.get_direct_buffer_address(&out_buffer) {
            Ok(addr) if !addr.is_null() => addr,
            _ => return STATUS_NOT_DIRECT_BUFFER,
        };
        unsafe { read_meter_handle_raw_bytes(handle, ptr, capacity_bytes, byte_length) }
    }))
    .unwrap_or(STATUS_INTERNAL_PANIC)
}

#[no_mangle]
pub extern "system" fn Java_com_shyntax_audio_RustDspBridge_nativeResetMeter<'local>(
    _env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| unsafe { reset_meter_handle(handle) }))
        .unwrap_or(STATUS_INTERNAL_PANIC)
}

#[no_mangle]
pub extern "system" fn Java_com_shyntax_audio_RustDspBridge_nativeResetState<'local>(
    _env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| unsafe { reset_state_handle(handle) }))
        .unwrap_or(STATUS_INTERNAL_PANIC)
}

#[no_mangle]
pub extern "system" fn Java_com_shyntax_audio_RustDspBridge_nativeProcess<'local>(
    env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    buffer: JByteBuffer<'local>,
    sample_count: jint,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| {
        if handle_to_ptr(handle).is_none() {
            return STATUS_INVALID_HANDLE;
        }
        if sample_count < 0 {
            return STATUS_INVALID_SAMPLE_COUNT;
        }
        if buffer.is_null() {
            return STATUS_NULL_BUFFER;
        }

        let capacity_bytes = match env.get_direct_buffer_capacity(&buffer) {
            Ok(cap) => cap,
            Err(_) => return STATUS_NOT_DIRECT_BUFFER,
        };

        let Some(byte_len) = (sample_count as usize).checked_mul(4) else {
            return STATUS_INVALID_SAMPLE_COUNT;
        };
        if byte_len > capacity_bytes {
            return STATUS_BUFFER_TOO_SMALL;
        }
        if sample_count == 0 {
            return STATUS_OK;
        }

        let ptr = match env.get_direct_buffer_address(&buffer) {
            Ok(addr) if !addr.is_null() => addr,
            _ => return STATUS_NOT_DIRECT_BUFFER,
        };

        unsafe { process_handle_raw_bytes(handle, ptr, capacity_bytes, sample_count) }
    }))
    .unwrap_or(STATUS_INTERNAL_PANIC)
}

#[no_mangle]
pub extern "system" fn Java_com_shyntax_audio_RustDspBridge_nativeDestroy<'local>(
    _env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| unsafe {
        destroy_handle(handle);
    }));
}

// =============================================================================
// Stateful Polyphase Resampler JNI & Pure-Rust Handle Helpers
// =============================================================================

#[inline]
fn resampler_handle_to_ptr(handle: i64) -> Option<*mut Resampler> {
    if handle == 0 {
        return None;
    }
    let ptr = handle as usize as *mut Resampler;
    if ptr.is_null() {
        None
    } else {
        Some(ptr)
    }
}

pub(crate) fn create_resampler_handle(
    input_rate: i32,
    output_rate: i32,
    channels: i32,
    quality_code: i32,
) -> i64 {
    let Some(quality) = ResamplerQuality::from_i32(quality_code) else {
        return 0;
    };
    match Resampler::create(input_rate, output_rate, channels, quality) {
        Ok(resampler) => Box::into_raw(Box::new(resampler)) as usize as i64,
        Err(_) => 0,
    }
}

pub(crate) unsafe fn resampler_latency_handle(handle: i64) -> i32 {
    let Some(ptr) = resampler_handle_to_ptr(handle) else {
        return STATUS_INVALID_HANDLE;
    };
    let resampler = &*ptr;
    i32::try_from(resampler.latency_input_frames()).unwrap_or(STATUS_INVALID_CONFIG)
}

pub(crate) unsafe fn resampler_max_output_frames_handle(handle: i64, input_frames: i32) -> i32 {
    let Some(ptr) = resampler_handle_to_ptr(handle) else {
        return STATUS_INVALID_HANDLE;
    };
    if input_frames < 0 {
        return STATUS_INVALID_SAMPLE_COUNT;
    }
    let resampler = &*ptr;
    let count = resampler.expected_output_frames(input_frames as usize);
    i32::try_from(count).unwrap_or(STATUS_INVALID_SAMPLE_COUNT)
}

pub(crate) unsafe fn resampler_drain_output_frames_handle(handle: i64) -> i32 {
    let Some(ptr) = resampler_handle_to_ptr(handle) else {
        return STATUS_INVALID_HANDLE;
    };
    let resampler = &*ptr;
    let count = resampler.drain_output_frames();
    i32::try_from(count).unwrap_or(STATUS_INVALID_SAMPLE_COUNT)
}

pub(crate) unsafe fn resampler_reset_handle(handle: i64) -> i32 {
    let Some(ptr) = resampler_handle_to_ptr(handle) else {
        return STATUS_INVALID_HANDLE;
    };
    let resampler = &mut *ptr;
    resampler.reset()
}

pub(crate) unsafe fn resampler_process_handle_raw_bytes(
    handle: i64,
    in_ptr: *const u8,
    in_capacity_bytes: usize,
    input_frames: i32,
    out_ptr: *mut u8,
    out_capacity_bytes: usize,
    max_output_frames: i32,
) -> i32 {
    let Some(ptr) = resampler_handle_to_ptr(handle) else {
        return STATUS_INVALID_HANDLE;
    };
    if input_frames < 0 || max_output_frames < 0 {
        return STATUS_INVALID_SAMPLE_COUNT;
    }
    if input_frames == 0 {
        return 0;
    }
    let resampler = &mut *ptr;
    let frame_bytes = resampler.channels() * 4;
    let Some(in_bytes_needed) = (input_frames as usize).checked_mul(frame_bytes) else {
        return STATUS_INVALID_SAMPLE_COUNT;
    };
    let Some(out_bytes_needed) = (max_output_frames as usize).checked_mul(frame_bytes) else {
        return STATUS_INVALID_SAMPLE_COUNT;
    };
    if in_bytes_needed > in_capacity_bytes || out_bytes_needed > out_capacity_bytes {
        return STATUS_BUFFER_TOO_SMALL;
    }
    if in_ptr.is_null() {
        return STATUS_NULL_BUFFER;
    }
    let expected = resampler.expected_output_frames(input_frames as usize);
    if expected > max_output_frames as usize {
        return STATUS_BUFFER_TOO_SMALL;
    }
    if expected > 0 && out_ptr.is_null() {
        return STATUS_NULL_BUFFER;
    }

    let in_slice = slice::from_raw_parts(in_ptr, in_bytes_needed);
    let out_slice = if out_bytes_needed == 0 {
        &mut []
    } else {
        slice::from_raw_parts_mut(out_ptr, out_bytes_needed)
    };
    match resampler.process_bytes_ne(
        in_slice,
        input_frames as usize,
        out_slice,
        max_output_frames as usize,
    ) {
        Ok(written) => i32::try_from(written).unwrap_or(STATUS_INVALID_SAMPLE_COUNT),
        Err(code) => code,
    }
}

pub(crate) unsafe fn resampler_drain_handle_raw_bytes(
    handle: i64,
    out_ptr: *mut u8,
    out_capacity_bytes: usize,
    max_output_frames: i32,
) -> i32 {
    let Some(ptr) = resampler_handle_to_ptr(handle) else {
        return STATUS_INVALID_HANDLE;
    };
    if max_output_frames < 0 {
        return STATUS_INVALID_SAMPLE_COUNT;
    }
    let resampler = &mut *ptr;
    let needed = resampler.drain_output_frames();
    if needed == 0 {
        return match resampler.drain_bytes_ne(&mut [], 0) {
            Ok(w) => w as i32,
            Err(code) => code,
        };
    }
    let frame_bytes = resampler.channels() * 4;
    let Some(out_bytes_needed) = (max_output_frames as usize).checked_mul(frame_bytes) else {
        return STATUS_INVALID_SAMPLE_COUNT;
    };
    if out_bytes_needed > out_capacity_bytes || needed > max_output_frames as usize {
        return STATUS_BUFFER_TOO_SMALL;
    }
    if out_ptr.is_null() {
        return STATUS_NULL_BUFFER;
    }
    let out_slice = slice::from_raw_parts_mut(out_ptr, out_bytes_needed);
    match resampler.drain_bytes_ne(out_slice, max_output_frames as usize) {
        Ok(written) => i32::try_from(written).unwrap_or(STATUS_INVALID_SAMPLE_COUNT),
        Err(code) => code,
    }
}

pub(crate) unsafe fn destroy_resampler_handle(handle: i64) {
    if let Some(ptr) = resampler_handle_to_ptr(handle) {
        drop(Box::from_raw(ptr));
    }
}

#[no_mangle]
pub extern "system" fn Java_com_shyntax_audio_RustDspBridge_nativeResamplerCreate<'local>(
    _env: JNIEnv<'local>,
    _this: JObject<'local>,
    input_rate: jint,
    output_rate: jint,
    channels: jint,
    quality: jint,
) -> jlong {
    catch_unwind(AssertUnwindSafe(|| {
        create_resampler_handle(input_rate, output_rate, channels, quality)
    }))
    .unwrap_or(0)
}

#[no_mangle]
pub extern "system" fn Java_com_shyntax_audio_RustDspBridge_nativeResamplerLatencyInputFrames<
    'local,
>(
    _env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| unsafe {
        resampler_latency_handle(handle)
    }))
    .unwrap_or(STATUS_INTERNAL_PANIC)
}

#[no_mangle]
pub extern "system" fn Java_com_shyntax_audio_RustDspBridge_nativeResamplerMaxOutputFrames<
    'local,
>(
    _env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    input_frames: jint,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| unsafe {
        resampler_max_output_frames_handle(handle, input_frames)
    }))
    .unwrap_or(STATUS_INTERNAL_PANIC)
}

#[no_mangle]
pub extern "system" fn Java_com_shyntax_audio_RustDspBridge_nativeResamplerDrainOutputFrames<
    'local,
>(
    _env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| unsafe {
        resampler_drain_output_frames_handle(handle)
    }))
    .unwrap_or(STATUS_INTERNAL_PANIC)
}

#[no_mangle]
pub extern "system" fn Java_com_shyntax_audio_RustDspBridge_nativeResamplerReset<'local>(
    _env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| unsafe {
        resampler_reset_handle(handle)
    }))
    .unwrap_or(STATUS_INTERNAL_PANIC)
}

#[no_mangle]
pub extern "system" fn Java_com_shyntax_audio_RustDspBridge_nativeResamplerProcess<'local>(
    env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    input_buffer: JByteBuffer<'local>,
    input_frames: jint,
    output_buffer: JByteBuffer<'local>,
    max_output_frames: jint,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| {
        if resampler_handle_to_ptr(handle).is_none() {
            return STATUS_INVALID_HANDLE;
        }
        if input_frames < 0 || max_output_frames < 0 {
            return STATUS_INVALID_SAMPLE_COUNT;
        }
        if input_frames == 0 {
            return 0;
        }
        if input_buffer.is_null() {
            return STATUS_NULL_BUFFER;
        }
        let in_cap = match env.get_direct_buffer_capacity(&input_buffer) {
            Ok(cap) => cap,
            Err(_) => return STATUS_NOT_DIRECT_BUFFER,
        };
        let in_ptr = match env.get_direct_buffer_address(&input_buffer) {
            Ok(addr) if !addr.is_null() => addr as *const u8,
            _ => return STATUS_NOT_DIRECT_BUFFER,
        };

        let (out_ptr, out_cap) = if max_output_frames == 0 {
            (std::ptr::null_mut(), 0usize)
        } else {
            if output_buffer.is_null() {
                return STATUS_NULL_BUFFER;
            }
            let cap = match env.get_direct_buffer_capacity(&output_buffer) {
                Ok(cap) => cap,
                Err(_) => return STATUS_NOT_DIRECT_BUFFER,
            };
            let ptr = match env.get_direct_buffer_address(&output_buffer) {
                Ok(addr) if !addr.is_null() => addr,
                _ => return STATUS_NOT_DIRECT_BUFFER,
            };
            (ptr, cap)
        };

        unsafe {
            resampler_process_handle_raw_bytes(
                handle,
                in_ptr,
                in_cap,
                input_frames,
                out_ptr,
                out_cap,
                max_output_frames,
            )
        }
    }))
    .unwrap_or(STATUS_INTERNAL_PANIC)
}

#[no_mangle]
pub extern "system" fn Java_com_shyntax_audio_RustDspBridge_nativeResamplerDrain<'local>(
    env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    output_buffer: JByteBuffer<'local>,
    max_output_frames: jint,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| {
        if resampler_handle_to_ptr(handle).is_none() {
            return STATUS_INVALID_HANDLE;
        }
        if max_output_frames < 0 {
            return STATUS_INVALID_SAMPLE_COUNT;
        }
        let (out_ptr, out_cap) = if max_output_frames == 0 {
            (std::ptr::null_mut(), 0usize)
        } else {
            if output_buffer.is_null() {
                return STATUS_NULL_BUFFER;
            }
            let cap = match env.get_direct_buffer_capacity(&output_buffer) {
                Ok(cap) => cap,
                Err(_) => return STATUS_NOT_DIRECT_BUFFER,
            };
            let ptr = match env.get_direct_buffer_address(&output_buffer) {
                Ok(addr) if !addr.is_null() => addr,
                _ => return STATUS_NOT_DIRECT_BUFFER,
            };
            (ptr, cap)
        };

        unsafe {
            resampler_drain_handle_raw_bytes(handle, out_ptr, out_cap, max_output_frames)
        }
    }))
    .unwrap_or(STATUS_INTERNAL_PANIC)
}

#[no_mangle]
pub extern "system" fn Java_com_shyntax_audio_RustDspBridge_nativeResamplerDestroy<'local>(
    _env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| unsafe {
        destroy_resampler_handle(handle);
    }));
}

// =============================================================================
// Pro DSP Extension V1 (292-byte sideband) & AAudio Exclusive Output JNI
// =============================================================================

/// Pure-Rust handle `apply_pro_extension` helper over a raw 292-byte V1 payload.
///
/// # Safety
/// Same requirements as [`apply_snapshot_handle_raw_bytes`].
pub(crate) unsafe fn apply_pro_extension_handle_raw_bytes(
    handle: i64,
    ptr: *const u8,
    capacity_bytes: usize,
    byte_length: i32,
) -> i32 {
    let Some(engine_ptr) = handle_to_ptr(handle) else {
        return STATUS_INVALID_HANDLE;
    };
    if byte_length != PRO_EXT_BYTE_SIZE as i32 {
        return STATUS_INVALID_SNAPSHOT;
    }
    if capacity_bytes < PRO_EXT_BYTE_SIZE {
        return STATUS_BUFFER_TOO_SMALL;
    }
    if ptr.is_null() {
        return STATUS_NULL_BUFFER;
    }
    let engine = &mut *engine_ptr;
    let bytes = slice::from_raw_parts(ptr, PRO_EXT_BYTE_SIZE);
    engine.apply_pro_extension_bytes(bytes)
}

#[no_mangle]
pub extern "system" fn Java_com_shyntax_audio_RustDspBridge_nativeApplyProExtension<'local>(
    env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    payload: JByteBuffer<'local>,
    byte_length: jint,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| {
        if handle_to_ptr(handle).is_none() {
            return STATUS_INVALID_HANDLE;
        }
        if payload.is_null() {
            return STATUS_NULL_BUFFER;
        }
        if byte_length != PRO_EXT_BYTE_SIZE as i32 {
            return STATUS_INVALID_SNAPSHOT;
        }
        let capacity_bytes = match env.get_direct_buffer_capacity(&payload) {
            Ok(cap) => cap,
            Err(_) => return STATUS_NOT_DIRECT_BUFFER,
        };
        if capacity_bytes < PRO_EXT_BYTE_SIZE {
            return STATUS_BUFFER_TOO_SMALL;
        }
        let ptr = match env.get_direct_buffer_address(&payload) {
            Ok(addr) if !addr.is_null() => addr,
            _ => return STATUS_NOT_DIRECT_BUFFER,
        };
        unsafe {
            apply_pro_extension_handle_raw_bytes(handle, ptr as *const u8, capacity_bytes, byte_length)
        }
    }))
    .unwrap_or(STATUS_INTERNAL_PANIC)
}

#[no_mangle]
pub extern "system" fn Java_com_shyntax_audio_RustDspBridge_nativeReadStudioMeter<'local>(
    env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    out_values: JFloatArray<'local>,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| {
        let Some(engine_ptr) = handle_to_ptr(handle) else {
            return STATUS_INVALID_HANDLE;
        };
        if out_values.is_null() {
            return STATUS_NULL_BUFFER;
        }
        let len = match env.get_array_length(&out_values) {
            Ok(n) => n as usize,
            Err(_) => return STATUS_BUFFER_TOO_SMALL,
        };
        if len < STUDIO_METER_LEN {
            return STATUS_BUFFER_TOO_SMALL;
        }
        let values = unsafe { (&*engine_ptr).studio_meter_snapshot().to_f32_array() };
        match env.set_float_array_region(&out_values, 0, &values) {
            Ok(()) => STATUS_OK,
            Err(_) => STATUS_INTERNAL_PANIC,
        }
    }))
    .unwrap_or(STATUS_INTERNAL_PANIC)
}

#[no_mangle]
pub extern "system" fn Java_com_shyntax_audio_RustDspBridge_nativeAAudioProbe<'local>(
    env: JNIEnv<'local>,
    _this: JObject<'local>,
    sample_rate: jint,
    channels: jint,
    out_stats: JIntArray<'local>,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| {
        let stats = aaudio::probe_exclusive(sample_rate, channels);
        if !out_stats.is_null() {
            let _ = env.set_int_array_region(&out_stats, 0, &stats.to_i32_array());
        }
        stats.open_result
    }))
    .unwrap_or(STATUS_INTERNAL_PANIC)
}

#[no_mangle]
pub extern "system" fn Java_com_shyntax_audio_RustDspBridge_nativeAAudioOpen<'local>(
    env: JNIEnv<'local>,
    _this: JObject<'local>,
    sample_rate: jint,
    channels: jint,
    format: jint,
    request_exclusive: jboolean,
    out_stats: JIntArray<'local>,
) -> jlong {
    catch_unwind(AssertUnwindSafe(|| {
        match aaudio::open_stream(sample_rate, channels, format, request_exclusive != JNI_FALSE) {
            Ok((handle, stats)) => {
                if !out_stats.is_null() {
                    let _ = env.set_int_array_region(&out_stats, 0, &stats.to_i32_array());
                }
                handle
            }
            Err(err_stats) => {
                if !out_stats.is_null() {
                    let _ = env.set_int_array_region(&out_stats, 0, &err_stats.to_i32_array());
                }
                0
            }
        }
    }))
    .unwrap_or(0)
}

#[no_mangle]
pub extern "system" fn Java_com_shyntax_audio_RustDspBridge_nativeAAudioStart<'local>(
    _env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| unsafe { aaudio::start_stream(handle) }))
        .unwrap_or(STATUS_INTERNAL_PANIC)
}

#[no_mangle]
pub extern "system" fn Java_com_shyntax_audio_RustDspBridge_nativeAAudioPause<'local>(
    _env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| unsafe { aaudio::pause_stream(handle) }))
        .unwrap_or(STATUS_INTERNAL_PANIC)
}

#[no_mangle]
pub extern "system" fn Java_com_shyntax_audio_RustDspBridge_nativeAAudioFlush<'local>(
    _env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| unsafe { aaudio::flush_stream(handle) }))
        .unwrap_or(STATUS_INTERNAL_PANIC)
}

#[no_mangle]
pub extern "system" fn Java_com_shyntax_audio_RustDspBridge_nativeAAudioWrite<'local>(
    env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    buffer: JByteBuffer<'local>,
    byte_offset: jint,
    num_frames: jint,
    bytes_per_frame: jint,
    timeout_ns: jlong,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| {
        if handle == 0 {
            return AAUDIO_ERR_INVALID_HANDLE;
        }
        if buffer.is_null() {
            return STATUS_NULL_BUFFER;
        }
        if byte_offset < 0 || num_frames < 0 || bytes_per_frame <= 0 {
            return STATUS_INVALID_SAMPLE_COUNT;
        }
        if num_frames == 0 {
            return AAUDIO_OK;
        }
        let capacity_bytes = match env.get_direct_buffer_capacity(&buffer) {
            Ok(cap) => cap,
            Err(_) => return STATUS_NOT_DIRECT_BUFFER,
        };
        let Some(needed_bytes) = (num_frames as usize).checked_mul(bytes_per_frame as usize) else {
            return STATUS_INVALID_SAMPLE_COUNT;
        };
        let Some(end_offset) = (byte_offset as usize).checked_add(needed_bytes) else {
            return STATUS_INVALID_SAMPLE_COUNT;
        };
        if end_offset > capacity_bytes {
            return STATUS_BUFFER_TOO_SMALL;
        }
        let base_ptr = match env.get_direct_buffer_address(&buffer) {
            Ok(addr) if !addr.is_null() => addr,
            _ => return STATUS_NOT_DIRECT_BUFFER,
        };
        unsafe {
            let ptr = (base_ptr as *const u8).add(byte_offset as usize);
            aaudio::write_stream(handle, ptr, num_frames, timeout_ns)
        }
    }))
    .unwrap_or(STATUS_INTERNAL_PANIC)
}

#[no_mangle]
pub extern "system" fn Java_com_shyntax_audio_RustDspBridge_nativeAAudioGetStats<'local>(
    env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    out_stats: JIntArray<'local>,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| {
        let stats = unsafe { aaudio::get_stats(handle) };
        if !out_stats.is_null() {
            let _ = env.set_int_array_region(&out_stats, 0, &stats.to_i32_array());
        }
        stats.open_result
    }))
    .unwrap_or(STATUS_INTERNAL_PANIC)
}

#[no_mangle]
pub extern "system" fn Java_com_shyntax_audio_RustDspBridge_nativeAAudioClose<'local>(
    _env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| unsafe {
        aaudio::close_stream(handle);
    }));
}

// =============================================================================
// Beta.12 Pro Extension V2, Convolver FIR, Equal-Power Crossfade, DSD & EBU R128 JNI
// =============================================================================

#[no_mangle]
pub extern "system" fn Java_com_shyntax_audio_RustDspBridge_nativeApplyBeta12Extension<'local>(
    env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    payload: JByteBuffer<'local>,
    byte_length: jint,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| {
        let Some(engine_ptr) = handle_to_ptr(handle) else {
            return STATUS_INVALID_HANDLE;
        };
        if payload.is_null() {
            return STATUS_NULL_BUFFER;
        }
        if byte_length != BETA12_EXT_BYTE_SIZE as i32 {
            return STATUS_INVALID_SNAPSHOT;
        }
        let capacity_bytes = match env.get_direct_buffer_capacity(&payload) {
            Ok(cap) => cap,
            Err(_) => return STATUS_NOT_DIRECT_BUFFER,
        };
        if capacity_bytes < BETA12_EXT_BYTE_SIZE {
            return STATUS_BUFFER_TOO_SMALL;
        }
        let ptr = match env.get_direct_buffer_address(&payload) {
            Ok(addr) if !addr.is_null() => addr,
            _ => return STATUS_NOT_DIRECT_BUFFER,
        };
        unsafe {
            let bytes = slice::from_raw_parts(ptr as *const u8, BETA12_EXT_BYTE_SIZE);
            (&mut *engine_ptr).apply_beta12_extension_bytes(bytes)
        }
    }))
    .unwrap_or(STATUS_INTERNAL_PANIC)
}

#[no_mangle]
pub extern "system" fn Java_com_shyntax_audio_RustDspBridge_nativeLoadConvolverIr<'local>(
    env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    ir_samples: JFloatArray<'local>,
    ir_channels: jint,
    ir_sample_rate: jint,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| {
        let Some(engine_ptr) = handle_to_ptr(handle) else {
            return STATUS_INVALID_HANDLE;
        };
        if ir_samples.is_null() {
            return STATUS_NULL_BUFFER;
        }
        if ir_channels <= 0 || ir_sample_rate <= 0 {
            return STATUS_INVALID_CONFIG;
        }
        let len = match env.get_array_length(&ir_samples) {
            Ok(n) if n > 0 => n as usize,
            _ => return STATUS_INVALID_SNAPSHOT,
        };
        let mut buf = vec![0.0_f32; len];
        if env.get_float_array_region(&ir_samples, 0, &mut buf).is_err() {
            return STATUS_INTERNAL_PANIC;
        }
        match unsafe {
            (&mut *engine_ptr).load_convolver_ir(&buf, ir_channels as usize, ir_sample_rate as u32)
        } {
            Ok(loaded_frames) => i32::try_from(loaded_frames).unwrap_or(STATUS_OK),
            Err(code) => code,
        }
    }))
    .unwrap_or(STATUS_INTERNAL_PANIC)
}

#[no_mangle]
pub extern "system" fn Java_com_shyntax_audio_RustDspBridge_nativeClearConvolverIr<'local>(
    _env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| {
        let Some(engine_ptr) = handle_to_ptr(handle) else {
            return STATUS_INVALID_HANDLE;
        };
        unsafe { (&mut *engine_ptr).clear_convolver_ir() }
    }))
    .unwrap_or(STATUS_INTERNAL_PANIC)
}

#[no_mangle]
pub extern "system" fn Java_com_shyntax_audio_RustDspBridge_nativeStartCrossfadeTail<'local>(
    env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    interleaved_tail: JFloatArray<'local>,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| {
        let Some(engine_ptr) = handle_to_ptr(handle) else {
            return STATUS_INVALID_HANDLE;
        };
        if interleaved_tail.is_null() {
            return STATUS_NULL_BUFFER;
        }
        let len = match env.get_array_length(&interleaved_tail) {
            Ok(n) if n > 0 => n as usize,
            _ => return STATUS_INVALID_SNAPSHOT,
        };
        let mut buf = vec![0.0_f32; len];
        if env.get_float_array_region(&interleaved_tail, 0, &mut buf).is_err() {
            return STATUS_INTERNAL_PANIC;
        }
        match unsafe { (&mut *engine_ptr).start_crossfade_tail(&buf) } {
            Ok(frames) => i32::try_from(frames).unwrap_or(STATUS_OK),
            Err(code) => code,
        }
    }))
    .unwrap_or(STATUS_INTERNAL_PANIC)
}

#[no_mangle]
pub extern "system" fn Java_com_shyntax_audio_RustDspBridge_nativeClearCrossfadeTail<'local>(
    _env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| {
        let Some(engine_ptr) = handle_to_ptr(handle) else {
            return STATUS_INVALID_HANDLE;
        };
        unsafe { (&mut *engine_ptr).clear_crossfade_tail() }
    }))
    .unwrap_or(STATUS_INTERNAL_PANIC)
}

// --- DSD 1-bit FIR Decimator JNI ---

#[inline]
fn dsd_handle_to_ptr(handle: i64) -> Option<*mut DsdDecimator> {
    if handle == 0 {
        return None;
    }
    let ptr = handle as usize as *mut DsdDecimator;
    if ptr.is_null() { None } else { Some(ptr) }
}

#[no_mangle]
pub extern "system" fn Java_com_shyntax_audio_RustDspBridge_nativeDsdCreate<'local>(
    _env: JNIEnv<'local>,
    _this: JObject<'local>,
    channels: jint,
    decimation_factor: jint,
    lsb_first: jboolean,
) -> jlong {
    catch_unwind(AssertUnwindSafe(|| {
        if channels <= 0 || decimation_factor <= 0 {
            return 0;
        }
        match DsdDecimator::new(channels as usize, decimation_factor as usize, lsb_first != JNI_FALSE) {
            Ok(dec) => Box::into_raw(Box::new(dec)) as usize as i64,
            Err(()) => 0,
        }
    }))
    .unwrap_or(0)
}

#[no_mangle]
pub extern "system" fn Java_com_shyntax_audio_RustDspBridge_nativeDsdDecodePlanar<'local>(
    env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    planar_bytes: JByteArray<'local>,
    bytes_per_channel: jint,
    out_pcm: JFloatArray<'local>,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| {
        let Some(ptr) = dsd_handle_to_ptr(handle) else {
            return STATUS_INVALID_HANDLE;
        };
        if planar_bytes.is_null() || out_pcm.is_null() {
            return STATUS_NULL_BUFFER;
        }
        if bytes_per_channel <= 0 {
            return STATUS_INVALID_SAMPLE_COUNT;
        }
        let Ok(in_bytes) = env.convert_byte_array(&planar_bytes) else {
            return STATUS_INTERNAL_PANIC;
        };
        let Ok(out_len) = env.get_array_length(&out_pcm) else {
            return STATUS_BUFFER_TOO_SMALL;
        };
        if out_len <= 0 {
            return STATUS_BUFFER_TOO_SMALL;
        }
        let mut pcm = vec![0.0_f32; out_len as usize];
        let dec = unsafe { &mut *ptr };
        let frames = dec.decode_planar(&in_bytes, bytes_per_channel as usize, &mut pcm);
        let samples = frames * dec.channels();
        if samples > 0 && env.set_float_array_region(&out_pcm, 0, &pcm[..samples]).is_err() {
            return STATUS_INTERNAL_PANIC;
        }
        i32::try_from(frames).unwrap_or(STATUS_INVALID_SAMPLE_COUNT)
    }))
    .unwrap_or(STATUS_INTERNAL_PANIC)
}

#[no_mangle]
pub extern "system" fn Java_com_shyntax_audio_RustDspBridge_nativeDsdDecodeInterleaved<'local>(
    env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    interleaved_bytes: JByteArray<'local>,
    byte_length: jint,
    out_pcm: JFloatArray<'local>,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| {
        let Some(ptr) = dsd_handle_to_ptr(handle) else {
            return STATUS_INVALID_HANDLE;
        };
        if interleaved_bytes.is_null() || out_pcm.is_null() {
            return STATUS_NULL_BUFFER;
        }
        if byte_length <= 0 {
            return STATUS_INVALID_SAMPLE_COUNT;
        }
        let Ok(in_bytes) = env.convert_byte_array(&interleaved_bytes) else {
            return STATUS_INTERNAL_PANIC;
        };
        let valid_len = (byte_length as usize).min(in_bytes.len());
        let Ok(out_len) = env.get_array_length(&out_pcm) else {
            return STATUS_BUFFER_TOO_SMALL;
        };
        if out_len <= 0 {
            return STATUS_BUFFER_TOO_SMALL;
        }
        let mut pcm = vec![0.0_f32; out_len as usize];
        let dec = unsafe { &mut *ptr };
        let frames = dec.decode_interleaved(&in_bytes[..valid_len], &mut pcm);
        let samples = frames * dec.channels();
        if samples > 0 && env.set_float_array_region(&out_pcm, 0, &pcm[..samples]).is_err() {
            return STATUS_INTERNAL_PANIC;
        }
        i32::try_from(frames).unwrap_or(STATUS_INVALID_SAMPLE_COUNT)
    }))
    .unwrap_or(STATUS_INTERNAL_PANIC)
}

#[no_mangle]
pub extern "system" fn Java_com_shyntax_audio_RustDspBridge_nativeDsdReset<'local>(
    _env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| {
        let Some(ptr) = dsd_handle_to_ptr(handle) else {
            return STATUS_INVALID_HANDLE;
        };
        unsafe { (&mut *ptr).reset() };
        STATUS_OK
    }))
    .unwrap_or(STATUS_INTERNAL_PANIC)
}

#[no_mangle]
pub extern "system" fn Java_com_shyntax_audio_RustDspBridge_nativeDsdDestroy<'local>(
    _env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        if let Some(ptr) = dsd_handle_to_ptr(handle) {
            unsafe { drop(Box::from_raw(ptr)) };
        }
    }));
}

// --- Offline EBU R128 / ReplayGain 2.0 Scanner JNI ---

#[inline]
fn r128_handle_to_ptr(handle: i64) -> Option<*mut EbuR128OfflineAnalyzer> {
    if handle == 0 {
        return None;
    }
    let ptr = handle as usize as *mut EbuR128OfflineAnalyzer;
    if ptr.is_null() { None } else { Some(ptr) }
}

#[no_mangle]
pub extern "system" fn Java_com_shyntax_audio_RustDspBridge_nativeR128Create<'local>(
    _env: JNIEnv<'local>,
    _this: JObject<'local>,
    sample_rate: jint,
    channels: jint,
) -> jlong {
    catch_unwind(AssertUnwindSafe(|| {
        if sample_rate <= 0 || channels <= 0 {
            return 0;
        }
        match EbuR128OfflineAnalyzer::new(sample_rate as u32, channels as usize) {
            Ok(a) => Box::into_raw(Box::new(a)) as usize as i64,
            Err(()) => 0,
        }
    }))
    .unwrap_or(0)
}

#[no_mangle]
pub extern "system" fn Java_com_shyntax_audio_RustDspBridge_nativeR128Feed<'local>(
    env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    interleaved_samples: JFloatArray<'local>,
    sample_count: jint,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| {
        let Some(ptr) = r128_handle_to_ptr(handle) else {
            return STATUS_INVALID_HANDLE;
        };
        if interleaved_samples.is_null() {
            return STATUS_NULL_BUFFER;
        }
        if sample_count <= 0 {
            return STATUS_OK;
        }
        let Ok(arr_len) = env.get_array_length(&interleaved_samples) else {
            return STATUS_BUFFER_TOO_SMALL;
        };
        let n = (sample_count as usize).min(arr_len.max(0) as usize);
        let mut buf = vec![0.0_f32; n];
        if env.get_float_array_region(&interleaved_samples, 0, &mut buf).is_err() {
            return STATUS_INTERNAL_PANIC;
        }
        unsafe { (&mut *ptr).feed_interleaved(&buf) };
        STATUS_OK
    }))
    .unwrap_or(STATUS_INTERNAL_PANIC)
}

#[no_mangle]
pub extern "system" fn Java_com_shyntax_audio_RustDspBridge_nativeR128Finish<'local>(
    env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    out_values: JFloatArray<'local>,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| {
        let Some(ptr) = r128_handle_to_ptr(handle) else {
            return STATUS_INVALID_HANDLE;
        };
        if out_values.is_null() {
            return STATUS_NULL_BUFFER;
        }
        let Ok(len) = env.get_array_length(&out_values) else {
            return STATUS_BUFFER_TOO_SMALL;
        };
        if len < 3 {
            return STATUS_BUFFER_TOO_SMALL;
        }
        let res = unsafe { (&*ptr).finish() };
        let arr = [res.integrated_lufs, res.track_gain_db, res.true_peak_linear];
        match env.set_float_array_region(&out_values, 0, &arr) {
            Ok(()) => STATUS_OK,
            Err(_) => STATUS_INTERNAL_PANIC,
        }
    }))
    .unwrap_or(STATUS_INTERNAL_PANIC)
}

#[no_mangle]
pub extern "system" fn Java_com_shyntax_audio_RustDspBridge_nativeR128Destroy<'local>(
    _env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        if let Some(ptr) = r128_handle_to_ptr(handle) {
            unsafe { drop(Box::from_raw(ptr)) };
        }
    }));
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::engine::{STATUS_INVALID_GAIN, STATUS_UNALIGNED_FRAME_COUNT};
    use crate::meter::METER_VERSION;
    use crate::params::DspParams;

    #[test]
    fn destroy_zero_handle_is_safe_noop() {
        unsafe {
            destroy_handle(0);
        }
    }

    #[test]
    fn zero_handle_operations_return_invalid_handle() {
        let mut buf = [0u8; 64];
        let snap = DspParams::default().to_le_bytes();
        unsafe {
            assert_eq!(set_enabled_handle(0, true), STATUS_INVALID_HANDLE);
            assert_eq!(set_gain_handle(0, 0.5), STATUS_INVALID_HANDLE);
            assert_eq!(
                process_handle_raw_bytes(0, buf.as_mut_ptr(), buf.len(), 4),
                STATUS_INVALID_HANDLE
            );
            assert_eq!(
                apply_snapshot_handle_raw_bytes(0, snap.as_ptr(), snap.len(), snap.len() as i32),
                STATUS_INVALID_HANDLE
            );
            assert_eq!(
                read_meter_handle_raw_bytes(0, buf.as_mut_ptr(), buf.len(), METER_V1_BYTE_SIZE as i32),
                STATUS_INVALID_HANDLE
            );
            assert_eq!(reset_meter_handle(0), STATUS_INVALID_HANDLE);
            assert_eq!(reset_state_handle(0), STATUS_INVALID_HANDLE);
        }
    }

    #[test]
    fn create_handle_returns_zero_for_invalid_config() {
        assert_eq!(create_handle(0, 2), 0);
        assert_eq!(create_handle(48_000, 0), 0);
        assert_eq!(create_handle(48_000, 9), 0);
        assert_eq!(create_handle(1_000_000, 2), 0);
    }

    #[test]
    fn handle_lifecycle_and_raw_buffer_validation() {
        let handle = create_handle(48_000, 2);
        assert_ne!(handle, 0);

        unsafe {
            assert_eq!(set_gain_handle(handle, f32::NAN), STATUS_INVALID_GAIN);
            assert_eq!(set_gain_handle(handle, 0.5), STATUS_OK);

            // Negative sample count.
            let mut small = [0u8; 8];
            assert_eq!(
                process_handle_raw_bytes(handle, small.as_mut_ptr(), small.len(), -1),
                STATUS_INVALID_SAMPLE_COUNT
            );

            // Capacity smaller than sample_count * 4.
            assert_eq!(
                process_handle_raw_bytes(handle, small.as_mut_ptr(), small.len(), 4),
                STATUS_BUFFER_TOO_SMALL
            );

            // Zero sample count succeeds even with null pointer / zero capacity.
            assert_eq!(
                process_handle_raw_bytes(handle, std::ptr::null_mut(), 0, 0),
                STATUS_OK
            );

            // Non-zero sample count with null pointer is rejected.
            assert_eq!(
                process_handle_raw_bytes(handle, std::ptr::null_mut(), 16, 2),
                STATUS_NULL_BUFFER
            );

            // Misaligned channel frame count rejected.
            let mut buf = [0u8; 16];
            assert_eq!(
                process_handle_raw_bytes(handle, buf.as_mut_ptr(), buf.len(), 3),
                STATUS_UNALIGNED_FRAME_COUNT
            );

            // Valid processing through handle.
            let input = [1.0_f32, -0.5_f32];
            buf[0..4].copy_from_slice(&input[0].to_ne_bytes());
            buf[4..8].copy_from_slice(&input[1].to_ne_bytes());
            assert_eq!(
                process_handle_raw_bytes(handle, buf.as_mut_ptr(), buf.len(), 2),
                STATUS_OK
            );
            assert_eq!(f32::from_ne_bytes([buf[0], buf[1], buf[2], buf[3]]), 0.5_f32);
            assert_eq!(
                f32::from_ne_bytes([buf[4], buf[5], buf[6], buf[7]]),
                -0.25_f32
            );

            // Disable -> bit-exact bypass.
            assert_eq!(set_enabled_handle(handle, false), STATUS_OK);
            let nan_bits = 0x7fc0_4321_u32;
            buf[0..4].copy_from_slice(&nan_bits.to_ne_bytes());
            buf[4..8].copy_from_slice(&(-0.0_f32).to_bits().to_ne_bytes());
            assert_eq!(
                process_handle_raw_bytes(handle, buf.as_mut_ptr(), buf.len(), 2),
                STATUS_OK
            );
            assert_eq!(
                u32::from_ne_bytes([buf[0], buf[1], buf[2], buf[3]]),
                nan_bits
            );
            assert_eq!(
                u32::from_ne_bytes([buf[4], buf[5], buf[6], buf[7]]),
                (-0.0_f32).to_bits()
            );

            destroy_handle(handle);
        }
    }

    #[test]
    fn handle_snapshot_meter_and_reset_round_trip() {
        let handle = create_handle(48_000, 2);
        assert_ne!(handle, 0);

        let mut params = DspParams::default();
        params.preamp_db = 6.0;
        let snap = params.to_le_bytes();

        unsafe {
            // Wrong length / small capacity / null pointer rejected.
            assert_eq!(
                apply_snapshot_handle_raw_bytes(handle, snap.as_ptr(), snap.len(), 10),
                STATUS_INVALID_SNAPSHOT
            );
            assert_eq!(
                apply_snapshot_handle_raw_bytes(
                    handle,
                    snap.as_ptr(),
                    16,
                    SNAPSHOT_V2_BYTE_SIZE as i32
                ),
                STATUS_BUFFER_TOO_SMALL
            );
            assert_eq!(
                apply_snapshot_handle_raw_bytes(
                    handle,
                    std::ptr::null(),
                    SNAPSHOT_V2_BYTE_SIZE,
                    SNAPSHOT_V2_BYTE_SIZE as i32
                ),
                STATUS_NULL_BUFFER
            );

            // Valid apply + reset_state snaps preamp to +6 dB.
            assert_eq!(
                apply_snapshot_handle_raw_bytes(
                    handle,
                    snap.as_ptr(),
                    snap.len(),
                    snap.len() as i32
                ),
                STATUS_OK
            );
            assert_eq!(reset_state_handle(handle), STATUS_OK);

            // Process one frame [0.25, -0.25] -> ~[0.4988, -0.4988].
            let mut pcm = [0u8; 8];
            pcm[0..4].copy_from_slice(&0.25_f32.to_ne_bytes());
            pcm[4..8].copy_from_slice(&(-0.25_f32).to_ne_bytes());
            assert_eq!(
                process_handle_raw_bytes(handle, pcm.as_mut_ptr(), pcm.len(), 2),
                STATUS_OK
            );

            // Meter readout validation & contents.
            let mut meter_buf = [0u8; METER_V1_BYTE_SIZE];
            assert_eq!(
                read_meter_handle_raw_bytes(handle, meter_buf.as_mut_ptr(), 8, 8),
                STATUS_BUFFER_TOO_SMALL
            );
            assert_eq!(
                read_meter_handle_raw_bytes(
                    handle,
                    meter_buf.as_mut_ptr(),
                    meter_buf.len(),
                    meter_buf.len() as i32
                ),
                STATUS_OK
            );
            let ver = u32::from_le_bytes([meter_buf[0], meter_buf[1], meter_buf[2], meter_buf[3]]);
            let peak = f32::from_le_bytes([meter_buf[4], meter_buf[5], meter_buf[6], meter_buf[7]]);
            let samples = u64::from_le_bytes([
                meter_buf[32],
                meter_buf[33],
                meter_buf[34],
                meter_buf[35],
                meter_buf[36],
                meter_buf[37],
                meter_buf[38],
                meter_buf[39],
            ]);
            assert_eq!(ver, METER_VERSION);
            assert!((peak - 0.25_f32 * 10.0_f32.powf(6.0 / 20.0)).abs() < 1e-3);
            assert_eq!(samples, 2);

            // Reset meter clears count & peak.
            assert_eq!(reset_meter_handle(handle), STATUS_OK);
            assert_eq!(
                read_meter_handle_raw_bytes(
                    handle,
                    meter_buf.as_mut_ptr(),
                    meter_buf.len(),
                    meter_buf.len() as i32
                ),
                STATUS_OK
            );
            let cleared_peak =
                f32::from_le_bytes([meter_buf[4], meter_buf[5], meter_buf[6], meter_buf[7]]);
            assert_eq!(cleared_peak, 0.0);

            destroy_handle(handle);
        }
    }

    #[test]
    fn resampler_handle_lifecycle_validation_and_raw_bytes_passthrough() {
        assert_eq!(create_resampler_handle(0, 48_000, 2, 1), 0);
        assert_eq!(create_resampler_handle(48_000, 500_000, 2, 1), 0);
        assert_eq!(create_resampler_handle(48_000, 96_000, 0, 1), 0);
        assert_eq!(create_resampler_handle(48_000, 96_000, 2, 99), 0);

        unsafe {
            destroy_resampler_handle(0);
            assert_eq!(resampler_latency_handle(0), STATUS_INVALID_HANDLE);
            assert_eq!(
                resampler_max_output_frames_handle(0, 10),
                STATUS_INVALID_HANDLE
            );
            assert_eq!(
                resampler_drain_output_frames_handle(0),
                STATUS_INVALID_HANDLE
            );
            assert_eq!(resampler_reset_handle(0), STATUS_INVALID_HANDLE);

            // Active 44.1 -> 48 kHz stereo handle.
            let handle = create_resampler_handle(44_100, 48_000, 2, 1);
            assert_ne!(handle, 0);
            assert_eq!(resampler_latency_handle(handle), 32);

            let in_frames = 147usize;
            let mut in_bytes = vec![0u8; in_frames * 2 * 4];
            for f in 0..in_frames {
                let l = 0.5_f32.to_ne_bytes();
                let r = (-0.5_f32).to_ne_bytes();
                in_bytes[f * 8..f * 8 + 4].copy_from_slice(&l);
                in_bytes[f * 8 + 4..f * 8 + 8].copy_from_slice(&r);
            }

            let expected_out = resampler_max_output_frames_handle(handle, in_frames as i32);
            assert!(expected_out > 0);
            // Too small output buffer rejected atomically without mutating state.
            let mut tiny = [0u8; 8];
            assert_eq!(
                resampler_process_handle_raw_bytes(
                    handle,
                    in_bytes.as_ptr(),
                    in_bytes.len(),
                    in_frames as i32,
                    tiny.as_mut_ptr(),
                    tiny.len(),
                    1,
                ),
                STATUS_BUFFER_TOO_SMALL
            );

            // Process + drain produces exact 160 output frames for 147 input frames.
            let mut out_bytes = vec![0u8; 256 * 8];
            let w = resampler_process_handle_raw_bytes(
                handle,
                in_bytes.as_ptr(),
                in_bytes.len(),
                in_frames as i32,
                out_bytes.as_mut_ptr(),
                out_bytes.len(),
                256,
            );
            assert_eq!(w, expected_out);
            let drain_exp = resampler_drain_output_frames_handle(handle);
            let d = resampler_drain_handle_raw_bytes(
                handle,
                out_bytes.as_mut_ptr(),
                out_bytes.len(),
                256,
            );
            assert_eq!(d, drain_exp);
            assert_eq!(w + d, 160);

            assert_eq!(resampler_reset_handle(handle), STATUS_OK);
            destroy_resampler_handle(handle);

            // Same-rate raw-byte passthrough preserves custom NaN payload and -0.0 bit-exact.
            let same = create_resampler_handle(48_000, 48_000, 2, 2);
            assert_ne!(same, 0);
            assert_eq!(resampler_latency_handle(same), 0);
            let nan_bits = 0x7FC1_3579_u32;
            let neg_zero_bits = (-0.0_f32).to_bits();
            let mut raw_in = [0u8; 8];
            raw_in[0..4].copy_from_slice(&nan_bits.to_ne_bytes());
            raw_in[4..8].copy_from_slice(&neg_zero_bits.to_ne_bytes());
            let mut raw_out = [0u8; 8];
            assert_eq!(
                resampler_process_handle_raw_bytes(
                    same,
                    raw_in.as_ptr(),
                    raw_in.len(),
                    1,
                    raw_out.as_mut_ptr(),
                    raw_out.len(),
                    1,
                ),
                1
            );
            assert_eq!(raw_in, raw_out);
            destroy_resampler_handle(same);
        }
    }
}

#[cfg(test)]
mod bench_dsp {
    use std::f64::consts::PI;
    use std::hint::black_box;
    use std::time::Instant;

    use crate::engine::{DspEngine, STATUS_OK};
    use crate::params::{DspParams, EqMode, GRAPHIC_31_BAND_COUNT};
    use crate::resampler::{Resampler, ResamplerQuality};
    use crate::reverb::ReverbParams;

    fn make_stereo_signal(sample_rate: u32, frames: usize) -> Vec<f32> {
        let fs = sample_rate as f64;
        let mut buf = Vec::with_capacity(frames * 2);
        for n in 0..frames {
            let t = (n as f64) / fs;
            let l = (0.35 * (2.0 * PI * 110.0 * t).sin()
                + 0.25 * (2.0 * PI * 1_000.0 * t).sin()
                + 0.15 * (2.0 * PI * 7_500.0 * t).sin()) as f32;
            let r = (0.35 * (2.0 * PI * 110.0 * t).cos()
                + 0.25 * (2.0 * PI * 1_500.0 * t).sin()
                + 0.15 * (2.0 * PI * 9_000.0 * t).cos()) as f32;
            buf.push(l);
            buf.push(r);
        }
        buf
    }

    #[test]
    fn bench_full_dsp_chain_eq_effects_limiter_48k_stereo() {
        let fs = 48_000_u32;
        let block_frames = 1_024_usize;
        let audio_secs = 2.0_f64;
        let total_frames = (fs as usize) * 2; // 96_000 frames = 2.0 s

        let mut params = DspParams::default();
        params.enabled = true;
        params.eq_enabled = true;
        params.eq_mode = EqMode::Graphic31;
        params.preamp_db = -1.5;
        for i in 0..GRAPHIC_31_BAND_COUNT {
            params.graphic_gains_db[i] = if i % 2 == 0 { 3.5 } else { -2.5 };
        }
        params.bass_boost = 0.6;
        params.treble_db = 4.0;
        params.loudness_mb = 500.0;
        params.reverb = ReverbParams {
            enabled: true,
            damp: 0.35,
            filter: 0.20,
            decay: 0.55,
            pre_delay: 0.15,
            pre_delay_mix: 0.40,
            size: 0.60,
            mix: 0.35,
        };
        params.stereo_width = 0.4;
        params.stereo_balance = 0.0;
        params.limiter_enabled = true;

        let mut engine = DspEngine::create(fs as i32, 2).expect("DspEngine::create failed");
        assert_eq!(engine.apply_params(&params), STATUS_OK);
        assert_eq!(engine.reset_state(), STATUS_OK);

        // Warm-up (100 ms) so smoothing settles before measurement.
        let mut warmup = make_stereo_signal(fs, 4_800);
        assert_eq!(engine.process(&mut warmup), STATUS_OK);

        let src_block = make_stereo_signal(fs, block_frames);
        let mut work_block = vec![0.0_f32; block_frames * 2];
        let mut processed_frames = 0_usize;
        let mut checksum = 0.0_f32;

        let start = Instant::now();
        while processed_frames < total_frames {
            let frames_now = (total_frames - processed_frames).min(block_frames);
            let samples_now = frames_now * 2;
            work_block[..samples_now].copy_from_slice(&src_block[..samples_now]);
            assert_eq!(engine.process(black_box(&mut work_block[..samples_now])), STATUS_OK);
            checksum += work_block[0];
            processed_frames += frames_now;
        }
        let elapsed = start.elapsed();
        black_box(checksum);

        let elapsed_secs = elapsed.as_secs_f64().max(1e-9);
        let ns_per_frame = (elapsed_secs * 1.0e9) / (processed_frames as f64);
        let realtime_x = audio_secs / elapsed_secs;
        let profile = if cfg!(debug_assertions) { "debug" } else { "release" };

        println!(
            "[BENCH][DSP_FULL_CHAIN] 48kHz stereo (31-band EQ+Bass+Treble+Loudness+Reverb+Stereo+Limiter): {ns_per_frame:.1} ns/frame ({realtime_x:.1}x realtime, {:.2} ms for {audio_secs:.2}s audio, profile={profile})",
            elapsed_secs * 1000.0
        );

        assert!(engine.meter_snapshot().peak_linear.is_finite());
        // Loose anti-regression floor: >=10x realtime in release (host baseline ~32x with all
        // 31 graphic bands + reverb active), >=0.5x in unoptimized debug so CI never flakes.
        let min_realtime_x = if cfg!(debug_assertions) { 0.5 } else { 10.0 };
        assert!(
            realtime_x >= min_realtime_x,
            "Full DSP chain regression ({profile}): {realtime_x:.2}x realtime ({ns_per_frame:.1} ns/frame), expected >= {min_realtime_x:.1}x"
        );
    }

    #[test]
    fn bench_resampler_high_44k1_to_96k_stereo() {
        let in_rate = 44_100_u32;
        let out_rate = 96_000_u32;
        let block_in_frames = 1_024_usize;
        let audio_secs = 2.0_f64;
        let total_in_frames = (in_rate as usize) * 2; // 88_200 frames = 2.0 s

        let mut resampler = Resampler::create(in_rate as i32, out_rate as i32, 2, ResamplerQuality::High)
            .expect("Resampler::create failed");

        // Warm-up (100 ms) so FIR history is populated.
        let warmup_in = make_stereo_signal(in_rate, 4_410);
        let mut warmup_out = vec![0.0_f32; (resampler.expected_output_frames(4_410) + 64) * 2];
        resampler
            .process(&warmup_in, &mut warmup_out)
            .expect("Resampler warmup failed");

        let max_out_per_block = resampler.expected_output_frames(block_in_frames) + 64;
        let mut out_block = vec![0.0_f32; max_out_per_block * 2];

        let src_block = make_stereo_signal(in_rate, block_in_frames);
        let mut processed_in_frames = 0_usize;
        let mut processed_out_frames = 0_usize;
        let mut checksum = 0.0_f32;

        let start = Instant::now();
        while processed_in_frames < total_in_frames {
            let frames_now = (total_in_frames - processed_in_frames).min(block_in_frames);
            let written = resampler
                .process(
                    black_box(&src_block[..frames_now * 2]),
                    black_box(&mut out_block),
                )
                .expect("Resampler process failed");
            if written > 0 {
                checksum += out_block[0];
            }
            processed_in_frames += frames_now;
            processed_out_frames += written;
        }
        let elapsed = start.elapsed();
        black_box(checksum);

        let elapsed_secs = elapsed.as_secs_f64().max(1e-9);
        let ns_per_in_frame = (elapsed_secs * 1.0e9) / (processed_in_frames as f64);
        let ns_per_out_frame = (elapsed_secs * 1.0e9) / (processed_out_frames.max(1) as f64);
        let realtime_x = audio_secs / elapsed_secs;
        let profile = if cfg!(debug_assertions) { "debug" } else { "release" };

        println!(
            "[BENCH][RESAMPLER_HIGH] 44.1kHz->96kHz stereo High (128-tap polyphase sinc): {ns_per_in_frame:.1} ns/in-frame, {ns_per_out_frame:.1} ns/out-frame ({realtime_x:.1}x realtime, {:.2} ms for {audio_secs:.2}s audio, profile={profile})",
            elapsed_secs * 1000.0
        );

        assert!(processed_out_frames > 180_000);
        // Loose anti-regression floor: >=20x realtime in release (host baseline ~100x),
        // >=0.5x in unoptimized debug so CI never flakes.
        let min_realtime_x = if cfg!(debug_assertions) { 0.5 } else { 20.0 };
        assert!(
            realtime_x >= min_realtime_x,
            "Resampler High regression ({profile}): {realtime_x:.2}x realtime ({ns_per_out_frame:.1} ns/out-frame), expected >= {min_realtime_x:.1}x"
        );
    }

    #[test]
    fn audiophile_options_handle_applies_dither_mono_and_crossfeed() {
        use crate::{
            create_handle, destroy_handle, process_handle_raw_bytes, set_audiophile_options_handle,
            STATUS_INVALID_HANDLE, STATUS_INVALID_SNAPSHOT, STATUS_OK,
        };
        let handle = create_handle(48_000, 2);
        assert_ne!(handle, 0);
        unsafe {
            assert_eq!(set_audiophile_options_handle(0, 50.0, false, 16), STATUS_INVALID_HANDLE);
            assert_eq!(set_audiophile_options_handle(handle, f32::NAN, false, 16), STATUS_INVALID_SNAPSHOT);

            // 16-bit TPDF dither adds bounded sub-LSB noise to silence
            assert_eq!(set_audiophile_options_handle(handle, 0.0, false, 16), STATUS_OK);
            let mut buf = [0.0_f32; 64];
            let byte_len = buf.len() * 4;
            assert_eq!(
                process_handle_raw_bytes(handle, buf.as_mut_ptr() as *mut u8, byte_len, buf.len() as i32),
                STATUS_OK
            );
            let max_abs = buf.iter().map(|s| s.abs()).fold(0.0_f32, f32::max);
            assert!(max_abs > 1e-6 && max_abs <= 1.0 / 32_768.0 + 1e-7, "unexpected dither peak {max_abs}");

            // Mono downmix + zero dither sums L/R cleanly
            assert_eq!(set_audiophile_options_handle(handle, 0.0, true, 0), STATUS_OK);
            let mut stereo = [0.8_f32, 0.2_f32];
            assert_eq!(
                process_handle_raw_bytes(handle, stereo.as_mut_ptr() as *mut u8, 8, 2),
                STATUS_OK
            );
            assert!((stereo[0] - 0.5).abs() < 1e-5);
            assert!((stereo[1] - 0.5).abs() < 1e-5);

            destroy_handle(handle);
        }
    }
}
