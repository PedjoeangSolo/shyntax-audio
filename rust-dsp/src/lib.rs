//! JNI boundary for the Stage 2 Shyntax Audio 2.0 Rust DSP prototype.
//!
//! # Handle Lifetime & Threading Contract
//! - `nativeCreate` allocates a boxed [`DspEngine`] and returns its raw pointer
//!   encoded as a non-zero `jlong`, or `0` on invalid configuration / panic.
//! - `nativeDestroy(0)` is a safe no-op.
//! - **Double-destroy and concurrent use-after-free prevention are enforced by
//!   the Kotlin wrapper (`RustDspEngine`)**, which guards the handle with an
//!   `AtomicLong` and serializes access per handle instance. Rust cannot safely
//!   validate an arbitrary non-zero dangling pointer after it has been freed.
//!
//! # Buffer Contract
//! - `nativeProcess` expects a **direct `ByteBuffer`** containing interleaved
//!   `Float32` samples in **native byte order** (`ByteOrder.nativeOrder()`),
//!   starting at byte offset `0` of the direct buffer (JNI `GetDirectBufferAddress`
//!   ignores `ByteBuffer.position()` unless the caller passes a `slice()`).
//! - Pointer alignment is NOT assumed: Rust reads/writes via `&mut [u8]` and
//!   `f32::from_ne_bytes` / `to_ne_bytes`, never constructing `&mut [f32]` from
//!   an unverified address.

pub mod engine;

use std::panic::{catch_unwind, AssertUnwindSafe};
use std::slice;

use jni::objects::{JByteBuffer, JObject};
use jni::sys::{jboolean, jfloat, jint, jlong, JNI_FALSE};
use jni::JNIEnv;

use crate::engine::{
    DspEngine, STATUS_BUFFER_TOO_SMALL, STATUS_INTERNAL_PANIC, STATUS_INVALID_HANDLE,
    STATUS_INVALID_SAMPLE_COUNT, STATUS_NOT_DIRECT_BUFFER, STATUS_NULL_BUFFER, STATUS_OK,
};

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
/// is not concurrently mutated or destroyed by another thread.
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

    let engine = &*engine_ptr;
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

#[cfg(test)]
mod tests {
    use super::*;
    use crate::engine::{STATUS_INVALID_GAIN, STATUS_UNALIGNED_FRAME_COUNT};

    #[test]
    fn destroy_zero_handle_is_safe_noop() {
        unsafe {
            destroy_handle(0);
        }
    }

    #[test]
    fn zero_handle_operations_return_invalid_handle() {
        let mut buf = [0u8; 16];
        unsafe {
            assert_eq!(set_enabled_handle(0, true), STATUS_INVALID_HANDLE);
            assert_eq!(set_gain_handle(0, 0.5), STATUS_INVALID_HANDLE);
            assert_eq!(
                process_handle_raw_bytes(0, buf.as_mut_ptr(), buf.len(), 4),
                STATUS_INVALID_HANDLE
            );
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
}
