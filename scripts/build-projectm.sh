#!/usr/bin/env bash
set -euo pipefail

# Builds the projectM Milkdrop engine (libprojectM-4.so, LGPL-2.1) and the
# Shyntax JNI shim (libshyntax_milkdrop.so) for Android, staging both plus
# libc++_shared.so into app/src/main/jniLibs/<abi>/.
#
# libprojectM stays a separate, replaceable shared library: the shim links
# against it dynamically (DT_NEEDED libprojectM-4.so) and no projectM code
# is statically linked into Shyntax binaries. See docs/THIRD_PARTY.md.
#
# Finished libraries are cached in .projectm-cache/outputs (CI caches that
# directory keyed on this script + the JNI shim), so a warm run only copies
# files. Set PROJECTM_FORCE_REBUILD=1 to ignore the cache.

PROJECTM_VERSION="v4.1.8"
PROJECTM_REPO="https://github.com/projectM-visualizer/projectm.git"
ANDROID_API="26"
ABIS=("arm64-v8a" "armeabi-v7a" "x86_64")

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
CACHE_DIR="${PROJECTM_CACHE_DIR:-${REPO_ROOT}/.projectm-cache}"
OUTPUT_DIR="${CACHE_DIR}/outputs"
SOURCE_DIR="${CACHE_DIR}/projectm-src"
STAMP_FILE="${OUTPUT_DIR}/.stamp"

NDK_PATH="${1:-${NDK_PATH:-}}"
if [ -z "${NDK_PATH}" ] || [ ! -d "${NDK_PATH}" ]; then
  echo "ERROR: NDK_PATH is not set or does not exist: '${NDK_PATH}'" >&2
  exit 1
fi

NDK_VERSION="$(awk '/^Pkg.Revision/ {print $3}' "${NDK_PATH}/source.properties")"
# Bump when build flags below change in a way the file hash cannot see
# (the CI cache key already hashes this script and the JNI shim).
STAMP_CONTENT="projectm=${PROJECTM_VERSION} api=${ANDROID_API} abis=${ABIS[*]} ndk=${NDK_VERSION} flags=v2"
HOST_OS="$(uname -s)"
case "${HOST_OS}" in
  Linux) NDK_HOST_TAG="linux-x86_64" ;;
  Darwin) NDK_HOST_TAG="darwin-x86_64" ;;
  *) echo "ERROR: Unsupported host OS: ${HOST_OS}" >&2; exit 1 ;;
esac
TOOLCHAIN_BIN="${NDK_PATH}/toolchains/llvm/prebuilt/${NDK_HOST_TAG}/bin"
SYSROOT="${NDK_PATH}/toolchains/llvm/prebuilt/${NDK_HOST_TAG}/sysroot"
LLVM_READELF="${TOOLCHAIN_BIN}/llvm-readelf"
LLVM_STRIP="${TOOLCHAIN_BIN}/llvm-strip"

stage_outputs() {
  local abi
  for abi in "${ABIS[@]}"; do
    mkdir -p "${REPO_ROOT}/app/src/main/jniLibs/${abi}"
    cp -f "${OUTPUT_DIR}/${abi}/libprojectM-4.so" \
          "${OUTPUT_DIR}/${abi}/libshyntax_milkdrop.so" \
          "${OUTPUT_DIR}/${abi}/libc++_shared.so" \
          "${REPO_ROOT}/app/src/main/jniLibs/${abi}/"
    echo "==> Staged Milkdrop libraries for ${abi}:"
    ls -lh "${REPO_ROOT}/app/src/main/jniLibs/${abi}/" | grep -E "projectM|milkdrop|c\+\+" || true
  done
}

if [ "${PROJECTM_FORCE_REBUILD:-0}" != "1" ] \
   && [ -f "${STAMP_FILE}" ] \
   && [ "$(cat "${STAMP_FILE}")" = "${STAMP_CONTENT}" ]; then
  cache_ok=1
  for abi in "${ABIS[@]}"; do
    for lib in libprojectM-4.so libshyntax_milkdrop.so "libc++_shared.so"; do
      [ -s "${OUTPUT_DIR}/${abi}/${lib}" ] || cache_ok=0
    done
  done
  if [ "${cache_ok}" = "1" ]; then
    echo "==> projectM ${PROJECTM_VERSION} cache hit; skipping clone and build"
    stage_outputs
    exit 0
  fi
  echo "==> projectM cache incomplete; rebuilding"
fi

# CMake: prefer the SDK-bundled one (matches CI's cmake;3.22.1), fall back
# to PATH for local builds.
CMAKE_BIN=""
if [ -n "${ANDROID_HOME:-}" ]; then
  for candidate in "${ANDROID_HOME}"/cmake/*/bin/cmake; do
    [ -x "${candidate}" ] && CMAKE_BIN="${candidate}"
  done
fi
if [ -z "${CMAKE_BIN}" ]; then
  CMAKE_BIN="$(command -v cmake || true)"
fi
if [ -z "${CMAKE_BIN}" ]; then
  echo "ERROR: cmake not found (looked in \$ANDROID_HOME/cmake and PATH)" >&2
  exit 1
fi
echo "==> Using cmake: ${CMAKE_BIN} ($("${CMAKE_BIN}" --version | head -1))"

GENERATOR_ARGS=()
if command -v ninja >/dev/null 2>&1; then
  GENERATOR_ARGS=(-G Ninja)
elif [ -x "$(dirname "${CMAKE_BIN}")/ninja" ]; then
  GENERATOR_ARGS=(-G Ninja -DCMAKE_MAKE_PROGRAM="$(dirname "${CMAKE_BIN}")/ninja")
fi

clone_projectm() {
  local attempt delay=15
  for attempt in 1 2 3 4; do
    rm -rf "${SOURCE_DIR}"
    echo "Cloning ${PROJECTM_REPO} (${PROJECTM_VERSION}), attempt ${attempt} of 4"
    if timeout 300 git -c http.lowSpeedLimit=1000 -c http.lowSpeedTime=60 \
        clone --depth 1 --single-branch --branch "${PROJECTM_VERSION}" \
        --recurse-submodules --shallow-submodules \
        "${PROJECTM_REPO}" "${SOURCE_DIR}"; then
      return 0
    fi
    echo "::warning::projectM clone failed on attempt ${attempt} of 4"
    if [ "${attempt}" -lt 4 ]; then
      sleep "${delay}"
      delay=$((delay * 2))
    fi
  done
  echo "ERROR: projectM clone failed after 4 attempts" >&2
  return 1
}

mkdir -p "${CACHE_DIR}"
if [ -f "${SOURCE_DIR}/CMakeLists.txt" ] \
   && [ -f "${SOURCE_DIR}/vendor/projectm-eval/CMakeLists.txt" ]; then
  echo "==> Reusing existing projectM checkout in ${SOURCE_DIR}"
else
  clone_projectm
fi

# "ABI:NDK_TRIPLE:CLANG_PREFIX:PAGE_16KB"
ABI_SPECS=(
  "arm64-v8a:aarch64-linux-android:aarch64-linux-android:1"
  "armeabi-v7a:arm-linux-androideabi:armv7a-linux-androideabi:0"
  "x86_64:x86_64-linux-android:x86_64-linux-android:1"
)

rm -rf "${OUTPUT_DIR}"
mkdir -p "${OUTPUT_DIR}"

for spec in "${ABI_SPECS[@]}"; do
  IFS=':' read -r abi triple clang_prefix page16 <<< "${spec}"
  build_dir="${CACHE_DIR}/build-${abi}"
  out_dir="${OUTPUT_DIR}/${abi}"
  mkdir -p "${out_dir}"

  linker_flags="-Wl,-soname,libprojectM-4.so"
  if [ "${page16}" = "1" ]; then
    # 16KB ELF page alignment for Android 15+ 64-bit devices.
    linker_flags="${linker_flags} -Wl,-z,max-page-size=16384"
  fi

  echo "==> Configuring projectM ${PROJECTM_VERSION} for ${abi} (API ${ANDROID_API}, GLES, shared)"
  # ENABLE_GLES is forced ON for Android by projectM's dependent option;
  # it is passed explicitly so the intent is visible and checked.
  # The -soname flag makes the library's SONAME exactly libprojectM-4.so
  # (upstream's versioned SONAME libprojectM-4.so.4 cannot be packaged in
  # an APK), which is also what keeps it replaceable as a single file.
  "${CMAKE_BIN}" "${GENERATOR_ARGS[@]}" \
    -S "${SOURCE_DIR}" -B "${build_dir}" \
    -DCMAKE_TOOLCHAIN_FILE="${NDK_PATH}/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI="${abi}" \
    -DANDROID_PLATFORM="android-${ANDROID_API}" \
    -DANDROID_STL=c++_shared \
    -DCMAKE_BUILD_TYPE=Release \
    -DBUILD_SHARED_LIBS=ON \
    -DENABLE_GLES=ON \
    -DENABLE_PLAYLIST=OFF \
    -DENABLE_SYSTEM_GLM=OFF \
    -DENABLE_SYSTEM_PROJECTM_EVAL=OFF \
    -DENABLE_SDL_UI=OFF \
    -DBUILD_TESTING=OFF \
    -DBUILD_DOCS=OFF \
    -DCMAKE_SHARED_LINKER_FLAGS="${linker_flags}"

  echo "==> Building projectM for ${abi}"
  "${CMAKE_BIN}" --build "${build_dir}" --target projectM --parallel

  built_lib="$(find "${build_dir}" -name 'libprojectM-4.so*' -type f | head -1)"
  if [ -z "${built_lib}" ] || [ ! -s "${built_lib}" ]; then
    echo "ERROR: libprojectM-4.so not produced for ${abi}; build tree contains:" >&2
    find "${build_dir}" -name '*.so*' >&2 || true
    exit 1
  fi
  cp -f "${built_lib}" "${out_dir}/libprojectM-4.so"

  echo "==> Building JNI shim libshyntax_milkdrop.so for ${abi}"
  shim_flags=(-shared -fPIC -O2 -std=c++17 -Wall -Wextra
    -I"${SOURCE_DIR}/src/api/include"
    -I"${build_dir}/src/api/include"
    "-Wl,-soname,libshyntax_milkdrop.so")
  if [ "${page16}" = "1" ]; then
    shim_flags+=("-Wl,-z,max-page-size=16384")
  fi
  "${TOOLCHAIN_BIN}/${clang_prefix}${ANDROID_API}-clang++" \
    "${shim_flags[@]}" \
    "${REPO_ROOT}/app/src/main/cpp/milkdrop_jni.cpp" \
    -L"${out_dir}" -lprojectM-4 -llog \
    -o "${out_dir}/libshyntax_milkdrop.so"

  cp -f "${SYSROOT}/usr/lib/${triple}/libc++_shared.so" "${out_dir}/libc++_shared.so"

  # Strip: the APK packager would strip anyway, but the cached copies are
  # what gets staged, so keep them lean here too.
  for lib in libprojectM-4.so libshyntax_milkdrop.so "libc++_shared.so"; do
    "${LLVM_STRIP}" --strip-unneeded "${out_dir}/${lib}"
  done

  echo "==> Verifying ${abi} libraries (SONAME / DT_NEEDED / JNI symbols)"
  "${LLVM_READELF}" -d "${out_dir}/libprojectM-4.so" | grep -E "SONAME|NEEDED" || true
  "${LLVM_READELF}" -d "${out_dir}/libshyntax_milkdrop.so" | grep -E "SONAME|NEEDED" || true
  if ! "${LLVM_READELF}" -d "${out_dir}/libprojectM-4.so" | grep -Fq "Library soname: [libprojectM-4.so]"; then
    echo "ERROR: libprojectM-4.so SONAME is not libprojectM-4.so for ${abi}" >&2
    exit 1
  fi
  if ! "${LLVM_READELF}" -d "${out_dir}/libshyntax_milkdrop.so" | grep -Fq "Shared library: [libprojectM-4.so]"; then
    echo "ERROR: shim does not dynamically link libprojectM-4.so for ${abi}" >&2
    exit 1
  fi
  exported="$("${TOOLCHAIN_BIN}/llvm-nm" -D --defined-only "${out_dir}/libshyntax_milkdrop.so")"
  for sym in nativeCreate nativeDestroy nativeSetWindowSize nativeLoadPresetFile \
             nativeRenderFrame nativeAddPcmFloat nativeSetFps nativeSetPresetDuration; do
    if ! printf '%s\n' "${exported}" | grep -Fq "Java_com_shyntax_audio_MilkdropNative_${sym}"; then
      echo "ERROR: JNI symbol ${sym} missing from shim for ${abi}" >&2
      exit 1
    fi
  done
  if [ "${page16}" = "1" ]; then
    echo "==> ELF LOAD alignment for ${abi} (expect 0x4000):"
    "${LLVM_READELF}" -l --wide "${out_dir}/libprojectM-4.so" | grep -E "LOAD" || true
    "${LLVM_READELF}" -l --wide "${out_dir}/libshyntax_milkdrop.so" | grep -E "LOAD" || true
  fi
  ls -lh "${out_dir}"
done

printf '%s' "${STAMP_CONTENT}" > "${STAMP_FILE}"
stage_outputs
echo "==> projectM ${PROJECTM_VERSION} Milkdrop libraries ready"
