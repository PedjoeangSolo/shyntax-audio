#!/usr/bin/env bash
set -euo pipefail

RUST_TOOLCHAIN="1.85.0"
ANDROID_TARGET="aarch64-linux-android"
ANDROID_ABI="arm64-v8a"
ANDROID_API="26"
LIB_FILENAME="libshyntax_rust_dsp.so"

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
CRATE_DIR="${REPO_ROOT}/rust-dsp"
OUT_DIR="${REPO_ROOT}/app/src/main/jniLibs/${ANDROID_ABI}"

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
CLANG_LINKER="${TOOLCHAIN_BIN}/aarch64-linux-android${ANDROID_API}-clang"
LLVM_NM="${TOOLCHAIN_BIN}/llvm-nm"
LLVM_READELF="${TOOLCHAIN_BIN}/llvm-readelf"

if [ ! -x "${CLANG_LINKER}" ]; then
  echo "ERROR: NDK clang linker not found or not executable: ${CLANG_LINKER}" >&2
  exit 1
fi

if [ -d "${HOME}/.cargo/bin" ]; then
  export PATH="${HOME}/.cargo/bin:${PATH}"
fi

command -v rustup >/dev/null 2>&1 || { echo "ERROR: rustup not found in PATH" >&2; exit 1; }
command -v cargo >/dev/null 2>&1 || { echo "ERROR: cargo not found in PATH" >&2; exit 1; }

echo "==> Ensuring Rust toolchain ${RUST_TOOLCHAIN} and target ${ANDROID_TARGET}"
if ! rustup toolchain list | grep -q "^${RUST_TOOLCHAIN}"; then
  rustup toolchain install "${RUST_TOOLCHAIN}" --profile minimal --no-self-update
fi
rustup target add "${ANDROID_TARGET}" --toolchain "${RUST_TOOLCHAIN}"

rustc +"${RUST_TOOLCHAIN}" --version
cargo +"${RUST_TOOLCHAIN}" --version

echo "==> Running host Rust unit tests (rust-dsp)"
(
  cd "${CRATE_DIR}"
  cargo +"${RUST_TOOLCHAIN}" test --locked
)

echo "==> Building ${LIB_FILENAME} (${ANDROID_TARGET}, API ${ANDROID_API}, 16KB page alignment)"
(
  cd "${CRATE_DIR}"
  CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="${CLANG_LINKER}" \
  CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS="-C link-arg=-Wl,-z,max-page-size=16384" \
    cargo +"${RUST_TOOLCHAIN}" build --release --target "${ANDROID_TARGET}" --locked
)

SO_SRC="${CRATE_DIR}/target/${ANDROID_TARGET}/release/${LIB_FILENAME}"
if [ ! -s "${SO_SRC}" ]; then
  echo "ERROR: Built shared library not found or empty: ${SO_SRC}" >&2
  exit 1
fi

mkdir -p "${OUT_DIR}"
SO_DEST="${OUT_DIR}/${LIB_FILENAME}"
cp -f "${SO_SRC}" "${SO_DEST}"

SO_BYTES="$(wc -c < "${SO_DEST}" | tr -d '[:space:]')"
echo "==> Staged ${SO_DEST} (${SO_BYTES} bytes)"
ls -lh "${SO_DEST}"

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

echo "==> Exported JNI symbols in ${LIB_FILENAME}"
if [ -x "${LLVM_NM}" ]; then
  EXPORTED_SYMS="$("${LLVM_NM}" -D --defined-only "${SO_DEST}")"
elif [ -x "${LLVM_READELF}" ]; then
  EXPORTED_SYMS="$("${LLVM_READELF}" --dyn-syms --wide "${SO_DEST}")"
else
  echo "ERROR: Neither llvm-nm nor llvm-readelf found in ${TOOLCHAIN_BIN}" >&2
  exit 1
fi

printf '%s\n' "${EXPORTED_SYMS}" | grep "Java_com_shyntax_audio_RustDspBridge_" || true

for sym in "${REQUIRED_JNI_SYMBOLS[@]}"; do
  if ! printf '%s\n' "${EXPORTED_SYMS}" | grep -Fq "${sym}"; then
    echo "ERROR: Required JNI symbol missing from ${SO_DEST}: ${sym}" >&2
    exit 1
  fi
done
echo "Verified all ${#REQUIRED_JNI_SYMBOLS[@]} required JNI symbols."

if [ -x "${LLVM_READELF}" ]; then
  echo "==> ELF LOAD program headers (checking 16KB / 0x4000 alignment)"
  "${LLVM_READELF}" -l --wide "${SO_DEST}" | grep -E "Type|LOAD" || true
fi
