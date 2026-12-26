// JNI shim for the projectM Milkdrop engine (libprojectM-4.so, LGPL-2.1).
//
// This shim is Shyntax code; it links dynamically against libprojectM-4.so,
// which is bundled as a separate, replaceable shared library. See
// docs/THIRD_PARTY.md for the license and replacement notes.
//
// Threading contract: every function here must be called on the
// GLSurfaceView GL thread with a current GLES3 context, because projectM
// creates and uses OpenGL resources in all of them. The Kotlin side
// (MilkdropView) enforces this by only calling from its Renderer and via
// GLSurfaceView.queueEvent.

#include <jni.h>

#include <atomic>
#include <cstdint>
#include <string>

#include "projectM-4/projectM.h"

namespace {

// Set by the preset-switch-failed callback during projectm_load_preset_file.
// projectM reports load failures only through this callback (the load call
// itself returns void), and it fires synchronously on the calling thread,
// so a plain flag read right after the call is enough to know the result.
// Atomic anyway so a future async callback cannot race the reader.
std::atomic<bool> g_preset_load_failed{false};
std::string g_preset_load_error;

void on_preset_switch_failed(const char* /*preset_filename*/, const char* message,
                             void* /*user_data*/) {
    g_preset_load_error = message != nullptr ? message : "preset gagal dimuat";
    g_preset_load_failed.store(true);
}

projectm_handle to_handle(jlong handle) {
    return reinterpret_cast<projectm_handle>(static_cast<intptr_t>(handle));
}

}  // namespace

extern "C" {

// Creates a projectM instance. Returns 0 when creation fails (for example
// no usable GL context); the Kotlin side then shows an honest unavailable
// state instead of crashing.
JNIEXPORT jlong JNICALL
Java_com_shyntax_audio_MilkdropNative_nativeCreate(JNIEnv* /*env*/, jobject /*thiz*/) {
    projectm_handle handle = projectm_create();
    if (handle == nullptr) {
        return 0;
    }
    projectm_set_preset_switch_failed_event_callback(handle, &on_preset_switch_failed, nullptr);
    // Shyntax manages preset switching itself (prev/next/random/list), so
    // projectM must not auto-switch on its own timer or hard cuts.
    projectm_set_preset_locked(handle, true);
    projectm_set_hard_cut_enabled(handle, false);
    return static_cast<jlong>(reinterpret_cast<intptr_t>(handle));
}

JNIEXPORT void JNICALL
Java_com_shyntax_audio_MilkdropNative_nativeDestroy(JNIEnv* /*env*/, jobject /*thiz*/,
                                                    jlong handle) {
    if (handle != 0) {
        projectm_destroy(to_handle(handle));
    }
}

JNIEXPORT void JNICALL
Java_com_shyntax_audio_MilkdropNative_nativeSetWindowSize(JNIEnv* /*env*/, jobject /*thiz*/,
                                                          jlong handle, jint width, jint height) {
    if (handle != 0 && width > 0 && height > 0) {
        projectm_set_window_size(to_handle(handle), static_cast<size_t>(width),
                                 static_cast<size_t>(height));
    }
}

// Loads a .milk preset file. Returns false (without crashing and leaving
// the previous preset running, per projectM semantics) when the file is
// missing or cannot be parsed.
JNIEXPORT jboolean JNICALL
Java_com_shyntax_audio_MilkdropNative_nativeLoadPresetFile(JNIEnv* env, jobject /*thiz*/,
                                                           jlong handle, jstring path,
                                                           jboolean smooth) {
    if (handle == 0 || path == nullptr) {
        return JNI_FALSE;
    }
    const char* chars = env->GetStringUTFChars(path, nullptr);
    if (chars == nullptr) {
        return JNI_FALSE;
    }
    g_preset_load_failed.store(false);
    g_preset_load_error.clear();
    projectm_load_preset_file(to_handle(handle), chars, smooth == JNI_TRUE);
    env->ReleaseStringUTFChars(path, chars);
    return g_preset_load_failed.load() ? JNI_FALSE : JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_com_shyntax_audio_MilkdropNative_nativeRenderFrame(JNIEnv* /*env*/, jobject /*thiz*/,
                                                        jlong handle) {
    if (handle != 0) {
        projectm_opengl_render_frame(to_handle(handle));
    }
}

// Feeds mono float PCM (-1..1) from the internal visualizer feed.
JNIEXPORT void JNICALL
Java_com_shyntax_audio_MilkdropNative_nativeAddPcmFloat(JNIEnv* env, jobject /*thiz*/,
                                                        jlong handle, jfloatArray samples) {
    if (handle == 0 || samples == nullptr) {
        return;
    }
    const jsize count = env->GetArrayLength(samples);
    if (count <= 0) {
        return;
    }
    jfloat* data = env->GetFloatArrayElements(samples, nullptr);
    if (data == nullptr) {
        return;
    }
    const unsigned int max_samples = projectm_pcm_get_max_samples();
    const unsigned int feed = static_cast<unsigned int>(count) < max_samples
                                  ? static_cast<unsigned int>(count)
                                  : max_samples;
    projectm_pcm_add_float(to_handle(handle), data, feed, PROJECTM_MONO);
    env->ReleaseFloatArrayElements(samples, data, JNI_ABORT);
}

JNIEXPORT void JNICALL
Java_com_shyntax_audio_MilkdropNative_nativeSetFps(JNIEnv* /*env*/, jobject /*thiz*/,
                                                   jlong handle, jint fps) {
    if (handle != 0 && fps > 0) {
        projectm_set_fps(to_handle(handle), static_cast<int32_t>(fps));
    }
}

JNIEXPORT void JNICALL
Java_com_shyntax_audio_MilkdropNative_nativeSetPresetDuration(JNIEnv* /*env*/, jobject /*thiz*/,
                                                              jlong handle, jdouble seconds) {
    if (handle != 0 && seconds > 0) {
        projectm_set_preset_duration(to_handle(handle), seconds);
    }
}

}  // extern "C"
