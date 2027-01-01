#!/usr/bin/env bash
set -euo pipefail

# Shared Media3 1.5.1 + FFmpeg release/6.0 ALAC decoder setup script used by both
# `.github/workflows/android.yml` and `.github/workflows/release.yml` so both
# workflows stay in lockstep on the minSdkVersion 26 patch, retry logic, and
# cache marker validation.

MEDIA3_BRANCH="1.5.1"
FFMPEG_BRANCH="release/6.0"
NDK_VERSION="$(cat "$(dirname "${BASH_SOURCE[0]}")/ndk-version.txt")"
ANDROID_API="26"
FFMPEG_CODECS=(alac wavpack ape dsd_lsbf dsd_msbf dsd_lsbf_planar dsd_msbf_planar)

MEDIA3_SOURCE_DIR="${MEDIA3_SOURCE_DIR:-${RUNNER_TEMP:-/tmp}/androidx-media}"
NDK_PATH="${NDK_PATH:-${ANDROID_HOME:-}/ndk/${NDK_VERSION}}"
CACHE_HIT="${CACHE_HIT:-false}"
BUILT_MARKER="${MEDIA3_SOURCE_DIR}/.shyntax-ffmpeg-built"

if [ -z "${NDK_PATH}" ] || [ ! -d "${NDK_PATH}" ]; then
  echo "::error::NDK_PATH does not exist: ${NDK_PATH}" >&2
  exit 1
fi

CLANG_BIN="${NDK_PATH}/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android${ANDROID_API}-clang"
if [ ! -x "${CLANG_BIN}" ]; then
  echo "::error::Expected NDK clang binary not found or not executable: ${CLANG_BIN}" >&2
  exit 1
fi

# Clone with up to four attempts and exponential backoff.
# `timeout` caps stalled connections, low-speed limits abort stalled transfers,
# and the destination is wiped before every attempt so a half-finished clone
# cannot poison the next attempt.
clone_with_retry() {
  local branch="$1" url="$2" dest="$3"
  local attempt delay=15
  for attempt in 1 2 3 4; do
    rm -rf "${dest}"
    echo "Cloning ${url} (${branch}), attempt ${attempt} of 4"
    if timeout 240 git -c http.lowSpeedLimit=1000 -c http.lowSpeedTime=60 \
        clone --depth 1 --single-branch --no-tags --branch "${branch}" "${url}" "${dest}"; then
      return 0
    fi
    echo "::warning::Clone of ${url} failed on attempt ${attempt} of 4"
    if [ "${attempt}" -lt 4 ]; then
      sleep "${delay}"
      delay=$((delay * 2))
    fi
  done
  echo "::error::Clone of ${url} failed after 4 attempts" >&2
  return 1
}

patch_decoder_ffmpeg_min_sdk() {
  local gradle_file="${MEDIA3_SOURCE_DIR}/libraries/decoder_ffmpeg/build.gradle"
  # Match the NDK used for the static FFmpeg libraries, not the AGP default.
  if ! grep -Fq "android.ndkVersion = '${NDK_VERSION}'" "${gradle_file}"; then
    echo "android.ndkVersion = '${NDK_VERSION}'" >> "${gradle_file}"
  fi
  if ! grep -Fq "minSdkVersion ${ANDROID_API}" "${gradle_file}"; then
    # The app minSdk is 26. Match the Media3 FFmpeg native target to it;
    # API 21 can leave Android stdio symbols such as stderr unresolved.
    cat >> "${gradle_file}" <<GRADLE

android {
    defaultConfig {
        minSdkVersion ${ANDROID_API}
    }
}
GRADLE
  fi
}

# Media3 1.5.1 DefaultAudioSink drops the app AudioProcessorChain whenever a
# high-resolution source (24/32-bit int or Float32) goes out as float PCM, so
# the resampler, Rust DSP, limiter, and analyzer never saw those streams. The
# app's ShyntaxAudioProcessorChain guards Sonic/SilenceSkipping (the reason
# upstream excludes the chain), so append the chain after ToFloat too.
# Idempotent via the marker, runs on cache hits and fresh clones alike, and
# fails the build if the anchor is not found: a patch that silently does not
# apply would ship an app whose DSP is quietly skipped for hi-res audio.
DEFAULT_AUDIO_SINK_FLOAT_CHAIN_MARKER="// SHYNTAX: app AudioProcessorChain also runs on the float output path"

patch_default_audio_sink_float_chain() {
  local sink_file="${MEDIA3_SOURCE_DIR}/libraries/exoplayer/src/main/java/androidx/media3/exoplayer/audio/DefaultAudioSink.java"
  if [ ! -f "${sink_file}" ]; then
    echo "::error::DefaultAudioSink.java not found: ${sink_file}" >&2
    exit 1
  fi
  if grep -Fq "${DEFAULT_AUDIO_SINK_FLOAT_CHAIN_MARKER}" "${sink_file}"; then
    echo "DefaultAudioSink float chain patch already applied"
    return 0
  fi
  if ! SINK_FILE="${sink_file}" MARKER="${DEFAULT_AUDIO_SINK_FLOAT_CHAIN_MARKER}" python3 - <<'PY'
import os
import sys

path = os.environ["SINK_FILE"]
marker = os.environ["MARKER"]
anchor = (
    "      if (shouldUseFloatOutput(inputFormat.pcmEncoding)) {\n"
    "        pipelineProcessors.addAll(toFloatPcmAvailableAudioProcessors);\n"
    "      } else {\n"
    "        pipelineProcessors.addAll(toIntPcmAvailableAudioProcessors);\n"
    "        pipelineProcessors.add(audioProcessorChain.getAudioProcessors());\n"
    "      }\n"
)
replacement = (
    "      if (shouldUseFloatOutput(inputFormat.pcmEncoding)) {\n"
    "        pipelineProcessors.addAll(toFloatPcmAvailableAudioProcessors);\n"
    "        " + marker + ".\n"
    "        // Safe because the app chain wraps Sonic and SilenceSkipping in a PCM16-only guard;\n"
    "        // its own processors accept Float32. Speed/pitch stay off on this path as upstream.\n"
    "        pipelineProcessors.add(audioProcessorChain.getAudioProcessors());\n"
    "      } else {\n"
    "        pipelineProcessors.addAll(toIntPcmAvailableAudioProcessors);\n"
    "        pipelineProcessors.add(audioProcessorChain.getAudioProcessors());\n"
    "      }\n"
)

with open(path, "r", encoding="utf-8", newline="") as handle:
    source = handle.read()
count = source.count(anchor)
if count != 1:
    sys.stderr.write("anchor found %d times (expected exactly 1)\n" % count)
    sys.exit(1)
with open(path, "w", encoding="utf-8", newline="") as handle:
    handle.write(source.replace(anchor, replacement, 1))
PY
  then
    echo "::error::Could not patch DefaultAudioSink float path; the Media3 1.5.1 anchor block was not found exactly once in ${sink_file}" >&2
    exit 1
  fi
  if ! grep -Fq "${DEFAULT_AUDIO_SINK_FLOAT_CHAIN_MARKER}" "${sink_file}"; then
    echo "::error::DefaultAudioSink float chain patch marker missing after patching ${sink_file}" >&2
    exit 1
  fi
  echo "Patched DefaultAudioSink: app AudioProcessorChain now runs on the float output path"
}

FFMPEG_AUDIOPHILE_CODECS_MARKER="// SHYNTAX: audiophile lossless codecs (WavPack, APE, DSD)"

patch_ffmpeg_audiophile_codecs() {
  local lib_file="${MEDIA3_SOURCE_DIR}/libraries/decoder_ffmpeg/src/main/java/androidx/media3/decoder/ffmpeg/FfmpegLibrary.java"
  local dec_file="${MEDIA3_SOURCE_DIR}/libraries/decoder_ffmpeg/src/main/java/androidx/media3/decoder/ffmpeg/FfmpegAudioDecoder.java"
  if [ ! -f "${lib_file}" ] || [ ! -f "${dec_file}" ]; then
    echo "::error::FfmpegLibrary.java or FfmpegAudioDecoder.java not found" >&2
    exit 1
  fi
  if grep -Fq "${FFMPEG_AUDIOPHILE_CODECS_MARKER}" "${lib_file}" && grep -Fq "${FFMPEG_AUDIOPHILE_CODECS_MARKER}" "${dec_file}"; then
    echo "Media3 FFmpeg audiophile codec patch already applied"
    return 0
  fi
  LIB_FILE="${lib_file}" DEC_FILE="${dec_file}" MARKER="${FFMPEG_AUDIOPHILE_CODECS_MARKER}" python3 - <<'PY'
import os
import sys

marker = os.environ["MARKER"]

lib_path = os.environ["LIB_FILE"]
with open(lib_path, "r", encoding="utf-8", newline="") as f:
    src = f.read()
if marker not in src:
    anchor = "      case MimeTypes.AUDIO_ALAC:\n        return \"alac\";\n"
    replacement = (
        "      case MimeTypes.AUDIO_ALAC:\n"
        "        return \"alac\";\n"
        "      " + marker + "\n"
        "      case \"audio/x-wavpack\":\n"
        "        return \"wavpack\";\n"
        "      case \"audio/x-ape\":\n"
        "        return \"ape\";\n"
        "      case \"audio/x-dsd-lsbf\":\n"
        "        return \"dsd_lsbf\";\n"
        "      case \"audio/x-dsd-msbf\":\n"
        "        return \"dsd_msbf\";\n"
        "      case \"audio/x-dsd-lsbf-planar\":\n"
        "        return \"dsd_lsbf_planar\";\n"
        "      case \"audio/x-dsd-msbf-planar\":\n"
        "        return \"dsd_msbf_planar\";\n"
    )
    if src.count(anchor) != 1:
        sys.stderr.write("FfmpegLibrary anchor not found once\n")
        sys.exit(1)
    with open(lib_path, "w", encoding="utf-8", newline="") as f:
        f.write(src.replace(anchor, replacement, 1))

dec_path = os.environ["DEC_FILE"]
with open(dec_path, "r", encoding="utf-8", newline="") as f:
    dsrc = f.read()
if marker not in dsrc:
    danchor = (
        "      case MimeTypes.AUDIO_AAC:\n"
        "      case MimeTypes.AUDIO_OPUS:\n"
        "        return initializationData.get(0);\n"
    )
    drep = (
        "      case MimeTypes.AUDIO_AAC:\n"
        "      case MimeTypes.AUDIO_OPUS:\n"
        "        return initializationData.get(0);\n"
        "      " + marker + "\n"
        "      case \"audio/x-ape\":\n"
        "      case \"audio/x-wavpack\":\n"
        "        return initializationData.isEmpty() ? null : initializationData.get(0);\n"
    )
    if dsrc.count(danchor) != 1:
        sys.stderr.write("FfmpegAudioDecoder anchor not found once\n")
        sys.exit(1)
    with open(dec_path, "w", encoding="utf-8", newline="") as f:
        f.write(dsrc.replace(danchor, drep, 1))
PY
  echo "Patched Media3 FFmpeg decoder for WavPack, Monkey's Audio (APE), and DSD"
}

# The marker is only written after build_ffmpeg.sh succeeds and the cache is
# only saved after this script succeeds, so a hit with the marker and key paths
# in place means the whole tree is ready. Anything else rebuilds from scratch.
if [ "${CACHE_HIT}" = "true" ] && [ -f "${BUILT_MARKER}" ] \
    && grep -Fxq "ndk=${NDK_VERSION}" "${BUILT_MARKER}" \
    && grep -Fxq "codec=${FFMPEG_CODECS[*]}" "${BUILT_MARKER}" \
    && [ -f "${MEDIA3_SOURCE_DIR}/libraries/decoder_ffmpeg/build.gradle" ] \
    && [ -d "${MEDIA3_SOURCE_DIR}/libraries/decoder_ffmpeg/src/main/jni/ffmpeg" ]; then
  echo "Media3 FFmpeg cache hit; skipping clones and FFmpeg build"
  patch_decoder_ffmpeg_min_sdk
  patch_default_audio_sink_float_chain
  patch_ffmpeg_audiophile_codecs
else
  clone_with_retry "${MEDIA3_BRANCH}" https://github.com/androidx/media.git "${MEDIA3_SOURCE_DIR}"
  patch_decoder_ffmpeg_min_sdk
  patch_default_audio_sink_float_chain
  patch_ffmpeg_audiophile_codecs

  FFMPEG_DIR="${MEDIA3_SOURCE_DIR}/libraries/decoder_ffmpeg/src/main/jni/ffmpeg"
  clone_with_retry "${FFMPEG_BRANCH}" https://github.com/FFmpeg/FFmpeg.git "${FFMPEG_DIR}"

  FFMPEG_MODULE_PATH="${MEDIA3_SOURCE_DIR}/libraries/decoder_ffmpeg/src/main"
  (
    cd "${FFMPEG_MODULE_PATH}/jni"
    bash ./build_ffmpeg.sh "${FFMPEG_MODULE_PATH}" "${NDK_PATH}" linux-x86_64 "${ANDROID_API}" "${FFMPEG_CODECS[@]}"
  )

  printf '%s\n' \
    "media3=${MEDIA3_BRANCH}" \
    "ffmpeg=${FFMPEG_BRANCH}" \
    "ndk=${NDK_VERSION}" \
    "api=${ANDROID_API}" \
    "codec=${FFMPEG_CODECS[*]}" > "${BUILT_MARKER}"
fi

if [ -n "${GITHUB_ENV:-}" ]; then
  echo "MEDIA3_SOURCE_DIR=${MEDIA3_SOURCE_DIR}" >> "${GITHUB_ENV}"
fi
