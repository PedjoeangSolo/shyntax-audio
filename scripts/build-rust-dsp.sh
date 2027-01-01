#!/usr/bin/env bash
set -euo pipefail

RUST_TOOLCHAIN="1.85.0"
ANDROID_API="26"
LIB_FILENAME="libshyntax_rust_dsp.so"

# Format: "ABI:RUST_TARGET:NDK_CLANG_PREFIX:CARGO_ENV_PREFIX:PAGE_16KB"
# - 64-bit ABIs (arm64-v8a, x86_64) enable 16KB ELF LOAD alignment for Android 15+.
# - 32-bit ARM (armeabi-v7a) uses 4KB pages; NDK clang wrapper uses the `armv7a` prefix.
# - 32-bit x86 is intentionally omitted; devices on any unbuilt ABI fall back safely to Legacy.
ABI_TARGETS=(
  "arm64-v8a:aarch64-linux-android:aarch64-linux-android:AARCH64_LINUX_ANDROID:1"
  "armeabi-v7a:armv7-linux-androideabi:armv7a-linux-androideabi:ARMV7_LINUX_ANDROIDEABI:0"
  "x86_64:x86_64-linux-android:x86_64-linux-android:X86_64_LINUX_ANDROID:1"
)

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
CRATE_DIR="${REPO_ROOT}/rust-dsp"

NDK_PATH="${1:-${NDK_PATH:-}}"
if [ -z "${NDK_PATH}" ]; then
  echo "ERROR: NDK_PATH is not set. Pass it via environment variable or as the first argument." >&2
  exit 1
fi
if [ ! -d "${NDK_PATH}" ]; then
  echo "ERROR: NDK_PATH does not exist: ${NDK_PATH}" >&2
  exit 1
fi

HOST_OS="$(uname -s)"
HOST_ARCH="$(uname -m)"
case "${HOST_OS}" in
  Linux)
    NDK_HOST_TAG="linux-x86_64"
    ;;
  Darwin)
    if [ -d "${NDK_PATH}/toolchains/llvm/prebuilt/darwin-arm64" ] && [ "${HOST_ARCH}" = "arm64" ]; then
      NDK_HOST_TAG="darwin-arm64"
    else
      NDK_HOST_TAG="darwin-x86_64"
    fi
    ;;
  *)
    echo "ERROR: Unsupported host OS for NDK prebuilt toolchain: ${HOST_OS}" >&2
    exit 1
    ;;
esac

TOOLCHAIN_BIN="${NDK_PATH}/toolchains/llvm/prebuilt/${NDK_HOST_TAG}/bin"
LLVM_NM="${TOOLCHAIN_BIN}/llvm-nm"
LLVM_READELF="${TOOLCHAIN_BIN}/llvm-readelf"

if [ ! -x "${LLVM_NM}" ] && [ ! -x "${LLVM_READELF}" ]; then
  echo "ERROR: Neither llvm-nm nor llvm-readelf found in ${TOOLCHAIN_BIN}" >&2
  exit 1
fi

# Validate all required NDK clang linkers upfront before installing Rust targets.
for spec in "${ABI_TARGETS[@]}"; do
  IFS=':' read -r _abi _target clang_prefix _env_prefix _page16 <<< "${spec}"
  clang_linker="${TOOLCHAIN_BIN}/${clang_prefix}${ANDROID_API}-clang"
  if [ ! -x "${clang_linker}" ]; then
    echo "ERROR: NDK clang linker not found or not executable: ${clang_linker}" >&2
    exit 1
  fi
done

if [ -d "${HOME}/.cargo/bin" ]; then
  export PATH="${HOME}/.cargo/bin:${PATH}"
fi

command -v rustup >/dev/null 2>&1 || { echo "ERROR: rustup not found in PATH" >&2; exit 1; }
command -v cargo >/dev/null 2>&1 || { echo "ERROR: cargo not found in PATH" >&2; exit 1; }

echo "==> Ensuring Rust toolchain ${RUST_TOOLCHAIN} and Android targets"
if ! rustup toolchain list | grep -q "^${RUST_TOOLCHAIN}"; then
  rustup toolchain install "${RUST_TOOLCHAIN}" --profile minimal --no-self-update
fi
for spec in "${ABI_TARGETS[@]}"; do
  IFS=':' read -r _abi rust_target _clang_prefix _env_prefix _page16 <<< "${spec}"
  rustup target add "${rust_target}" --toolchain "${RUST_TOOLCHAIN}"
done

rustc +"${RUST_TOOLCHAIN}" --version
cargo +"${RUST_TOOLCHAIN}" --version

echo "==> Running host Rust unit tests (rust-dsp)"
(
  cd "${CRATE_DIR}"
  cargo +"${RUST_TOOLCHAIN}" test --locked
)

echo "==> Running host Rust DSP benchmarks in release profile (ns/frame)"
(
  cd "${CRATE_DIR}"
  cargo +"${RUST_TOOLCHAIN}" test --release --locked bench_dsp -- --nocapture --test-threads=1
)

REQUIRED_JNI_SYMBOLS=(
  "Java_com_shyntax_audio_RustDspBridge_nativeCreate"
  "Java_com_shyntax_audio_RustDspBridge_nativeSetEnabled"
  "Java_com_shyntax_audio_RustDspBridge_nativeSetGain"
  "Java_com_shyntax_audio_RustDspBridge_nativeApplySnapshot"
  "Java_com_shyntax_audio_RustDspBridge_nativeReadMeter"
  "Java_com_shyntax_audio_RustDspBridge_nativeResetMeter"
  "Java_com_shyntax_audio_RustDspBridge_nativeResetState"
  "Java_com_shyntax_audio_RustDspBridge_nativeProcess"
  "Java_com_shyntax_audio_RustDspBridge_nativeDestroy"
  "Java_com_shyntax_audio_RustDspBridge_nativeResamplerCreate"
  "Java_com_shyntax_audio_RustDspBridge_nativeResamplerLatencyInputFrames"
  "Java_com_shyntax_audio_RustDspBridge_nativeResamplerMaxOutputFrames"
  "Java_com_shyntax_audio_RustDspBridge_nativeResamplerDrainOutputFrames"
  "Java_com_shyntax_audio_RustDspBridge_nativeResamplerReset"
  "Java_com_shyntax_audio_RustDspBridge_nativeResamplerProcess"
  "Java_com_shyntax_audio_RustDspBridge_nativeResamplerDrain"
  "Java_com_shyntax_audio_RustDspBridge_nativeResamplerDestroy"
)

for spec in "${ABI_TARGETS[@]}"; do
  IFS=':' read -r android_abi rust_target clang_prefix env_prefix page16 <<< "${spec}"
  clang_linker="${TOOLCHAIN_BIN}/${clang_prefix}${ANDROID_API}-clang"
  out_dir="${REPO_ROOT}/app/src/main/jniLibs/${android_abi}"

  build_env=("CARGO_TARGET_${env_prefix}_LINKER=${clang_linker}")
  if [ "${page16}" = "1" ]; then
    build_env+=("CARGO_TARGET_${env_prefix}_RUSTFLAGS=-C link-arg=-Wl,-z,max-page-size=16384")
    page_note="16KB page alignment"
  else
    page_note="4KB page alignment"
  fi

  echo "==> Building ${LIB_FILENAME} (${android_abi} / ${rust_target}, API ${ANDROID_API}, ${page_note})"
  (
    cd "${CRATE_DIR}"
    env "${build_env[@]}" \
      cargo +"${RUST_TOOLCHAIN}" build --release --target "${rust_target}" --locked
  )

  so_src="${CRATE_DIR}/target/${rust_target}/release/${LIB_FILENAME}"
  if [ ! -s "${so_src}" ]; then
    echo "ERROR: Built shared library not found or empty: ${so_src}" >&2
    exit 1
  fi

  mkdir -p "${out_dir}"
  so_dest="${out_dir}/${LIB_FILENAME}"
  cp -f "${so_src}" "${so_dest}"

  so_bytes="$(wc -c < "${so_dest}" | tr -d '[:space:]')"
  echo "==> Staged ${so_dest} (${so_bytes} bytes)"
  ls -lh "${so_dest}"

  echo "==> Exported JNI symbols in ${android_abi}/${LIB_FILENAME}"
  if [ -x "${LLVM_NM}" ]; then
    exported_syms="$("${LLVM_NM}" -D --defined-only "${so_dest}")"
  else
    exported_syms="$("${LLVM_READELF}" --dyn-syms --wide "${so_dest}")"
  fi

  printf '%s\n' "${exported_syms}" | grep "Java_com_shyntax_audio_RustDspBridge_" || true

  for sym in "${REQUIRED_JNI_SYMBOLS[@]}"; do
    if ! printf '%s\n' "${exported_syms}" | grep -Fq "${sym}"; then
      echo "ERROR: Required JNI symbol missing from ${so_dest}: ${sym}" >&2
      exit 1
    fi
  done
  echo "Verified all ${#REQUIRED_JNI_SYMBOLS[@]} required JNI symbols for ${android_abi}."

  if [ "${page16}" = "1" ] && [ -x "${LLVM_READELF}" ]; then
    echo "==> ELF LOAD program headers for ${android_abi} (checking 16KB / 0x4000 alignment)"
    "${LLVM_READELF}" -l --wide "${so_dest}" | grep -E "Type|LOAD" || true
  fi
done
