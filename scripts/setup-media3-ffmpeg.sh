#!/usr/bin/env bash
set -euo pipefail

# Shared Media3 1.5.1 + FFmpeg release/6.0 ALAC decoder setup script used by both
# `.github/workflows/android.yml` and `.github/workflows/release.yml` so both
# workflows stay in lockstep on the minSdkVersion 26 patch, retry logic, and
# cache marker validation.

MEDIA3_BRANCH="1.5.1"
FFMPEG_BRANCH="release/6.0"
NDK_VERSION="26.1.10909125"
ANDROID_API="26"
FFMPEG_CODECS="alac"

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

# The marker is only written after build_ffmpeg.sh succeeds and the cache is
# only saved after this script succeeds, so a hit with the marker and key paths
# in place means the whole tree is ready. Anything else rebuilds from scratch.
if [ "${CACHE_HIT}" = "true" ] && [ -f "${BUILT_MARKER}" ] \
    && [ -f "${MEDIA3_SOURCE_DIR}/libraries/decoder_ffmpeg/build.gradle" ] \
    && [ -d "${MEDIA3_SOURCE_DIR}/libraries/decoder_ffmpeg/src/main/jni/ffmpeg" ]; then
  echo "Media3 FFmpeg cache hit; skipping clones and FFmpeg build"
  patch_decoder_ffmpeg_min_sdk
else
  clone_with_retry "${MEDIA3_BRANCH}" https://github.com/androidx/media.git "${MEDIA3_SOURCE_DIR}"
  patch_decoder_ffmpeg_min_sdk

  FFMPEG_DIR="${MEDIA3_SOURCE_DIR}/libraries/decoder_ffmpeg/src/main/jni/ffmpeg"
  clone_with_retry "${FFMPEG_BRANCH}" https://github.com/FFmpeg/FFmpeg.git "${FFMPEG_DIR}"

  FFMPEG_MODULE_PATH="${MEDIA3_SOURCE_DIR}/libraries/decoder_ffmpeg/src/main"
  (
    cd "${FFMPEG_MODULE_PATH}/jni"
    bash ./build_ffmpeg.sh "${FFMPEG_MODULE_PATH}" "${NDK_PATH}" linux-x86_64 "${ANDROID_API}" "${FFMPEG_CODECS}"
  )

  printf '%s\n' \
    "media3=${MEDIA3_BRANCH}" \
    "ffmpeg=${FFMPEG_BRANCH}" \
    "ndk=${NDK_VERSION}" \
    "api=${ANDROID_API}" \
    "codec=${FFMPEG_CODECS}" > "${BUILT_MARKER}"
fi

if [ -n "${GITHUB_ENV:-}" ]; then
  echo "MEDIA3_SOURCE_DIR=${MEDIA3_SOURCE_DIR}" >> "${GITHUB_ENV}"
fi
