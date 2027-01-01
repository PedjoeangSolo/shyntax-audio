//! Dynamic Android NDK **AAudio Exclusive** output backend (`libaaudio.so` via `dlopen`).
//!
//! - Uses POSIX `dlopen("libaaudio.so", RTLD_NOW)` on Android (API 26+) so there is
//!   zero hard link dependency and clean graceful fallback on older devices, emulators,
//!   or host JVM test environments.
//! - Requests `AAUDIO_SHARING_MODE_EXCLUSIVE` + `AAUDIO_PERFORMANCE_MODE_LOW_LATENCY`,
//!   and honestly reports back the *actual* granted sharing mode (`AAudioStream_getSharingMode`)
//!   along with sample rate, burst frames, buffer capacity, and XRun count.

#![allow(non_camel_case_types)]

pub const AAUDIO_OK: i32 = 0;
pub const AAUDIO_ERR_UNAVAILABLE: i32 = -900;
pub const AAUDIO_ERR_INVALID_HANDLE: i32 = -901;

pub const AAUDIO_DIRECTION_OUTPUT: i32 = 0;
pub const AAUDIO_SHARING_MODE_EXCLUSIVE: i32 = 0;
pub const AAUDIO_SHARING_MODE_SHARED: i32 = 1;
pub const AAUDIO_PERFORMANCE_MODE_NONE: i32 = 10;
pub const AAUDIO_PERFORMANCE_MODE_LOW_LATENCY: i32 = 12;
pub const AAUDIO_FORMAT_PCM_I16: i32 = 1;
pub const AAUDIO_FORMAT_PCM_FLOAT: i32 = 2;
pub const AAUDIO_USAGE_MEDIA: i32 = 1;
pub const AAUDIO_CONTENT_TYPE_MUSIC: i32 = 2;

/// Runtime telemetry returned to Kotlin for honest Audio Diagnostics & Media3 clock tracking.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct AAudioStreamStats {
    pub open_result: i32,
    pub sharing_mode: i32,
    pub performance_mode: i32,
    pub sample_rate: i32,
    pub channel_count: i32,
    pub format: i32,
    pub frames_per_burst: i32,
    pub buffer_capacity_frames: i32,
    pub xrun_count: i32,
    pub state: i32,
}

impl AAudioStreamStats {
    pub fn to_i32_array(self) -> [i32; 10] {
        [
            self.open_result,
            self.sharing_mode,
            self.performance_mode,
            self.sample_rate,
            self.channel_count,
            self.format,
            self.frames_per_burst,
            self.buffer_capacity_frames,
            self.xrun_count,
            self.state,
        ]
    }
}

#[cfg(target_os = "android")]
mod android_impl {
    use super::*;
    use std::ffi::{c_char, c_void};
    use std::ptr;
    use std::sync::OnceLock;

    const RTLD_NOW: i32 = 2;

    #[link(name = "dl")]
    extern "C" {
        fn dlopen(filename: *const c_char, flags: i32) -> *mut c_void;
        fn dlsym(handle: *mut c_void, symbol: *const c_char) -> *mut c_void;
    }

    type AAudioStreamBuilder = c_void;
    type AAudioStream = c_void;

    struct AAudioApi {
        create_builder: unsafe extern "C" fn(*mut *mut AAudioStreamBuilder) -> i32,
        delete_builder: unsafe extern "C" fn(*mut AAudioStreamBuilder) -> i32,
        set_direction: unsafe extern "C" fn(*mut AAudioStreamBuilder, i32),
        set_sharing_mode: unsafe extern "C" fn(*mut AAudioStreamBuilder, i32),
        set_performance_mode: unsafe extern "C" fn(*mut AAudioStreamBuilder, i32),
        set_sample_rate: unsafe extern "C" fn(*mut AAudioStreamBuilder, i32),
        set_channel_count: unsafe extern "C" fn(*mut AAudioStreamBuilder, i32),
        set_format: unsafe extern "C" fn(*mut AAudioStreamBuilder, i32),
        set_usage: Option<unsafe extern "C" fn(*mut AAudioStreamBuilder, i32)>,
        set_content_type: Option<unsafe extern "C" fn(*mut AAudioStreamBuilder, i32)>,
        open_stream: unsafe extern "C" fn(*mut AAudioStreamBuilder, *mut *mut AAudioStream) -> i32,
        request_start: unsafe extern "C" fn(*mut AAudioStream) -> i32,
        request_pause: unsafe extern "C" fn(*mut AAudioStream) -> i32,
        request_flush: unsafe extern "C" fn(*mut AAudioStream) -> i32,
        request_stop: unsafe extern "C" fn(*mut AAudioStream) -> i32,
        close_stream: unsafe extern "C" fn(*mut AAudioStream) -> i32,
        write: unsafe extern "C" fn(*mut AAudioStream, *const c_void, i32, i64) -> i32,
        get_sharing_mode: unsafe extern "C" fn(*mut AAudioStream) -> i32,
        get_performance_mode: unsafe extern "C" fn(*mut AAudioStream) -> i32,
        get_sample_rate: unsafe extern "C" fn(*mut AAudioStream) -> i32,
        get_channel_count: unsafe extern "C" fn(*mut AAudioStream) -> i32,
        get_format: unsafe extern "C" fn(*mut AAudioStream) -> i32,
        get_frames_per_burst: unsafe extern "C" fn(*mut AAudioStream) -> i32,
        get_buffer_capacity: unsafe extern "C" fn(*mut AAudioStream) -> i32,
        set_buffer_size: unsafe extern "C" fn(*mut AAudioStream, i32) -> i32,
        get_xrun_count: unsafe extern "C" fn(*mut AAudioStream) -> i32,
        get_state: unsafe extern "C" fn(*mut AAudioStream) -> i32,
    }

    unsafe impl Send for AAudioApi {}
    unsafe impl Sync for AAudioApi {}

    static API: OnceLock<Option<AAudioApi>> = OnceLock::new();

    unsafe fn sym<T>(lib: *mut c_void, name: &[u8]) -> Option<T> {
        let ptr = dlsym(lib, name.as_ptr() as *const c_char);
        if ptr.is_null() {
            None
        } else {
            Some(std::mem::transmute_copy(&ptr))
        }
    }

    fn load_api() -> Option<&'static AAudioApi> {
        API.get_or_init(|| unsafe {
            let lib = dlopen(b"libaaudio.so\0".as_ptr() as *const c_char, RTLD_NOW);
            if lib.is_null() {
                return None;
            }
            Some(AAudioApi {
                create_builder: sym(lib, b"AAudio_createStreamBuilder\0")?,
                delete_builder: sym(lib, b"AAudioStreamBuilder_delete\0")?,
                set_direction: sym(lib, b"AAudioStreamBuilder_setDirection\0")?,
                set_sharing_mode: sym(lib, b"AAudioStreamBuilder_setSharingMode\0")?,
                set_performance_mode: sym(lib, b"AAudioStreamBuilder_setPerformanceMode\0")?,
                set_sample_rate: sym(lib, b"AAudioStreamBuilder_setSampleRate\0")?,
                set_channel_count: sym(lib, b"AAudioStreamBuilder_setChannelCount\0")?,
                set_format: sym(lib, b"AAudioStreamBuilder_setFormat\0")?,
                set_usage: sym(lib, b"AAudioStreamBuilder_setUsage\0"),
                set_content_type: sym(lib, b"AAudioStreamBuilder_setContentType\0"),
                open_stream: sym(lib, b"AAudioStreamBuilder_openStream\0")?,
                request_start: sym(lib, b"AAudioStream_requestStart\0")?,
                request_pause: sym(lib, b"AAudioStream_requestPause\0")?,
                request_flush: sym(lib, b"AAudioStream_requestFlush\0")?,
                request_stop: sym(lib, b"AAudioStream_requestStop\0")?,
                close_stream: sym(lib, b"AAudioStream_close\0")?,
                write: sym(lib, b"AAudioStream_write\0")?,
                get_sharing_mode: sym(lib, b"AAudioStream_getSharingMode\0")?,
                get_performance_mode: sym(lib, b"AAudioStream_getPerformanceMode\0")?,
                get_sample_rate: sym(lib, b"AAudioStream_getSampleRate\0")?,
                get_channel_count: sym(lib, b"AAudioStream_getChannelCount\0")?,
                get_format: sym(lib, b"AAudioStream_getFormat\0")?,
                get_frames_per_burst: sym(lib, b"AAudioStream_getFramesPerBurst\0")?,
                get_buffer_capacity: sym(lib, b"AAudioStream_getBufferCapacityInFrames\0")?,
                set_buffer_size: sym(lib, b"AAudioStream_setBufferSizeInFrames\0")?,
                get_xrun_count: sym(lib, b"AAudioStream_getXRunCount\0")?,
                get_state: sym(lib, b"AAudioStream_getState\0")?,
            })
        })
        .as_ref()
    }

    pub struct NativeAAudioStream {
        stream: *mut AAudioStream,
    }

    unsafe impl Send for NativeAAudioStream {}

    pub fn open_stream(
        sample_rate: i32,
        channels: i32,
        format: i32,
        request_exclusive: bool,
    ) -> Result<(i64, AAudioStreamStats), AAudioStreamStats> {
        let Some(api) = load_api() else {
            return Err(AAudioStreamStats {
                open_result: AAUDIO_ERR_UNAVAILABLE,
                ..Default::default()
            });
        };
        unsafe {
            let mut builder: *mut AAudioStreamBuilder = ptr::null_mut();
            let rc = (api.create_builder)(&mut builder);
            if rc != AAUDIO_OK || builder.is_null() {
                return Err(AAudioStreamStats {
                    open_result: rc,
                    ..Default::default()
                });
            }
            (api.set_direction)(builder, AAUDIO_DIRECTION_OUTPUT);
            (api.set_sharing_mode)(
                builder,
                if request_exclusive {
                    AAUDIO_SHARING_MODE_EXCLUSIVE
                } else {
                    AAUDIO_SHARING_MODE_SHARED
                },
            );
            (api.set_performance_mode)(builder, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
            if sample_rate > 0 {
                (api.set_sample_rate)(builder, sample_rate);
            }
            if channels > 0 {
                (api.set_channel_count)(builder, channels);
            }
            (api.set_format)(
                builder,
                if format == AAUDIO_FORMAT_PCM_I16 {
                    AAUDIO_FORMAT_PCM_I16
                } else {
                    AAUDIO_FORMAT_PCM_FLOAT
                },
            );
            if let Some(f) = api.set_usage {
                f(builder, AAUDIO_USAGE_MEDIA);
            }
            if let Some(f) = api.set_content_type {
                f(builder, AAUDIO_CONTENT_TYPE_MUSIC);
            }

            let mut stream: *mut AAudioStream = ptr::null_mut();
            let open_rc = (api.open_stream)(builder, &mut stream);
            (api.delete_builder)(builder);
            if open_rc != AAUDIO_OK || stream.is_null() {
                return Err(AAudioStreamStats {
                    open_result: open_rc,
                    ..Default::default()
                });
            }

            // Tune low-latency buffer to up to 4 bursts (bounded by hardware capacity) so large
            // decoded PCM chunks (e.g. 96 kHz FLAC) avoid spurious backpressure timeouts.
            let burst = (api.get_frames_per_burst)(stream).max(64);
            let cap = (api.get_buffer_capacity)(stream).max(burst);
            let desired_buf = (burst * 4).min(cap);
            let _ = (api.set_buffer_size)(stream, desired_buf);

            let stats = query_stats_raw(api, stream, AAUDIO_OK);
            let boxed = Box::new(NativeAAudioStream { stream });
            let handle = Box::into_raw(boxed) as usize as i64;
            Ok((handle, stats))
        }
    }

    unsafe fn query_stats_raw(
        api: &AAudioApi,
        stream: *mut AAudioStream,
        open_result: i32,
    ) -> AAudioStreamStats {
        AAudioStreamStats {
            open_result,
            sharing_mode: (api.get_sharing_mode)(stream),
            performance_mode: (api.get_performance_mode)(stream),
            sample_rate: (api.get_sample_rate)(stream),
            channel_count: (api.get_channel_count)(stream),
            format: (api.get_format)(stream),
            frames_per_burst: (api.get_frames_per_burst)(stream),
            buffer_capacity_frames: (api.get_buffer_capacity)(stream),
            xrun_count: (api.get_xrun_count)(stream),
            state: (api.get_state)(stream),
        }
    }

    pub unsafe fn start_stream(handle: i64) -> i32 {
        let Some(api) = load_api() else {
            return AAUDIO_ERR_UNAVAILABLE;
        };
        if handle == 0 {
            return AAUDIO_ERR_INVALID_HANDLE;
        }
        let s = &*(handle as usize as *const NativeAAudioStream);
        (api.request_start)(s.stream)
    }

    pub unsafe fn pause_stream(handle: i64) -> i32 {
        let Some(api) = load_api() else {
            return AAUDIO_ERR_UNAVAILABLE;
        };
        if handle == 0 {
            return AAUDIO_ERR_INVALID_HANDLE;
        }
        let s = &*(handle as usize as *const NativeAAudioStream);
        (api.request_pause)(s.stream)
    }

    pub unsafe fn flush_stream(handle: i64) -> i32 {
        let Some(api) = load_api() else {
            return AAUDIO_ERR_UNAVAILABLE;
        };
        if handle == 0 {
            return AAUDIO_ERR_INVALID_HANDLE;
        }
        let s = &*(handle as usize as *const NativeAAudioStream);
        // Android NDK AAudio only permits requestFlush from a paused state (STARTING=3, STARTED=4).
        let state = (api.get_state)(s.stream);
        if state == 3 || state == 4 {
            let _ = (api.request_pause)(s.stream);
        }
        (api.request_flush)(s.stream)
    }

    pub unsafe fn write_stream(
        handle: i64,
        ptr: *const u8,
        num_frames: i32,
        timeout_ns: i64,
    ) -> i32 {
        let Some(api) = load_api() else {
            return AAUDIO_ERR_UNAVAILABLE;
        };
        if handle == 0 || ptr.is_null() {
            return AAUDIO_ERR_INVALID_HANDLE;
        }
        let s = &*(handle as usize as *const NativeAAudioStream);
        (api.write)(s.stream, ptr as *const c_void, num_frames, timeout_ns)
    }

    pub unsafe fn get_stats(handle: i64) -> AAudioStreamStats {
        let Some(api) = load_api() else {
            return AAudioStreamStats {
                open_result: AAUDIO_ERR_UNAVAILABLE,
                ..Default::default()
            };
        };
        if handle == 0 {
            return AAudioStreamStats {
                open_result: AAUDIO_ERR_INVALID_HANDLE,
                ..Default::default()
            };
        }
        let s = &*(handle as usize as *const NativeAAudioStream);
        query_stats_raw(api, s.stream, AAUDIO_OK)
    }

    pub unsafe fn close_stream(handle: i64) {
        if handle == 0 {
            return;
        }
        let boxed = Box::from_raw(handle as usize as *mut NativeAAudioStream);
        if let Some(api) = load_api() {
            let _ = (api.request_stop)(boxed.stream);
            let _ = (api.close_stream)(boxed.stream);
        }
    }
}

#[cfg(not(target_os = "android"))]
mod host_stub {
    use super::*;

    pub fn open_stream(
        _sample_rate: i32,
        _channels: i32,
        _format: i32,
        _request_exclusive: bool,
    ) -> Result<(i64, AAudioStreamStats), AAudioStreamStats> {
        Err(AAudioStreamStats {
            open_result: AAUDIO_ERR_UNAVAILABLE,
            ..Default::default()
        })
    }

    pub unsafe fn start_stream(_handle: i64) -> i32 {
        AAUDIO_ERR_UNAVAILABLE
    }
    pub unsafe fn pause_stream(_handle: i64) -> i32 {
        AAUDIO_ERR_UNAVAILABLE
    }
    pub unsafe fn flush_stream(_handle: i64) -> i32 {
        AAUDIO_ERR_UNAVAILABLE
    }
    pub unsafe fn write_stream(
        _handle: i64,
        _ptr: *const u8,
        _num_frames: i32,
        _timeout_ns: i64,
    ) -> i32 {
        AAUDIO_ERR_UNAVAILABLE
    }
    pub unsafe fn get_stats(_handle: i64) -> AAudioStreamStats {
        AAudioStreamStats {
            open_result: AAUDIO_ERR_UNAVAILABLE,
            ..Default::default()
        }
    }
    pub unsafe fn close_stream(_handle: i64) {}
}

#[cfg(target_os = "android")]
use android_impl as backend;
#[cfg(not(target_os = "android"))]
use host_stub as backend;

/// Probes AAudio capability by opening & immediately closing a test stream.
pub fn probe_exclusive(sample_rate: i32, channels: i32) -> AAudioStreamStats {
    match backend::open_stream(sample_rate, channels, AAUDIO_FORMAT_PCM_FLOAT, true) {
        Ok((handle, stats)) => {
            unsafe { backend::close_stream(handle) };
            stats
        }
        Err(err_stats) => err_stats,
    }
}

pub fn open_stream(
    sample_rate: i32,
    channels: i32,
    format: i32,
    request_exclusive: bool,
) -> Result<(i64, AAudioStreamStats), AAudioStreamStats> {
    backend::open_stream(sample_rate, channels, format, request_exclusive)
}

pub unsafe fn start_stream(handle: i64) -> i32 {
    backend::start_stream(handle)
}

pub unsafe fn pause_stream(handle: i64) -> i32 {
    backend::pause_stream(handle)
}

pub unsafe fn flush_stream(handle: i64) -> i32 {
    backend::flush_stream(handle)
}

pub unsafe fn write_stream(
    handle: i64,
    ptr: *const u8,
    num_frames: i32,
    timeout_ns: i64,
) -> i32 {
    backend::write_stream(handle, ptr, num_frames, timeout_ns)
}

pub unsafe fn get_stats(handle: i64) -> AAudioStreamStats {
    backend::get_stats(handle)
}

pub unsafe fn close_stream(handle: i64) {
    backend::close_stream(handle)
}
