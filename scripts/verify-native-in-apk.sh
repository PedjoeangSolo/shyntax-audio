#!/usr/bin/env bash
set -euo pipefail

EXPECTED_ENTRIES=()
for abi in arm64-v8a armeabi-v7a x86_64; do
  for lib in libshyntax_rust_dsp.so libprojectM-4.so libshyntax_milkdrop.so libc++_shared.so libffmpegJNI.so; do
    EXPECTED_ENTRIES+=("lib/$abi/$lib")
  done
done

if [ "$#" -lt 1 ]; then
  echo "Usage: $0 <apk-path> [<apk-path> ...]" >&2
  exit 1
fi

command -v python3 >/dev/null 2>&1 || { echo "ERROR: python3 is required to inspect APK archives" >&2; exit 1; }

EXPECTED_CSV="$(IFS=,; echo "${EXPECTED_ENTRIES[*]}")"

python3 - "${EXPECTED_CSV}" "$@" <<'PY'
import struct
import sys
import zipfile
from collections import defaultdict

expected_entries = [e for e in sys.argv[1].split(",") if e]
apk_paths = sys.argv[2:]
failed = False

PAGE_SIZE = 16384

def verify_alignment(archive, entry):
    # A directly mapped .so needs both a page-aligned ZIP payload and compatible
    # PT_LOAD segments. Inspect every 64-bit dependency, including libc++_shared.
    if entry.compress_type == zipfile.ZIP_STORED:
        archive.fp.seek(entry.header_offset + 26)
        name_len, extra_len = struct.unpack("<HH", archive.fp.read(4))
        if (entry.header_offset + 30 + name_len + extra_len) % PAGE_SIZE:
            raise ValueError("ZIP payload is not 16 KB aligned")
    with archive.open(entry) as stream:
        header = stream.read(64)
        if header[:6] != b"\x7fELF\x02\x01":
            raise ValueError("expected a little-endian ELF64 library")
        offset, = struct.unpack_from("<Q", header, 32)
        size, count = struct.unpack_from("<HH", header, 54)
        if size < 56 or offset + size * count > entry.file_size:
            raise ValueError("invalid ELF program headers")
        stream.seek(offset)
        loads = 0
        for _ in range(count):
            kind, _, file_offset, address, _, _, _, align = struct.unpack_from("<II6Q", stream.read(size))
            if kind == 1:  # PT_LOAD
                loads += 1
                if align < PAGE_SIZE or (address - file_offset) % PAGE_SIZE:
                    raise ValueError(f"PT_LOAD alignment {align:#x} incompatible with 16 KB pages")
        if not loads:
            raise ValueError("no PT_LOAD segments")

for apk_path in apk_paths:
    print(f"==> Inspecting APK: {apk_path}")
    try:
        zf = zipfile.ZipFile(apk_path, "r")
    except Exception as exc:
        print(f"ERROR: Could not open APK '{apk_path}': {exc}", file=sys.stderr)
        failed = True
        continue

    with zf:
        abi_entries = defaultdict(list)
        found_expected = {}
        for info in zf.infolist():
            if info.filename in expected_entries:
                found_expected[info.filename] = info
            if info.filename.startswith("lib/") and info.filename.endswith(".so"):
                parts = info.filename.split("/")
                abi = parts[1] if len(parts) >= 3 else "<unknown>"
                if abi in ("arm64-v8a", "x86_64"):
                    try:
                        verify_alignment(zf, info)
                    except (ValueError, struct.error, zipfile.BadZipFile) as exc:
                        print(f"ERROR: {info.filename}: {exc}", file=sys.stderr)
                        failed = True
                abi_entries[abi].append((info.filename, info.file_size, info.compress_size))

        if abi_entries:
            abis = sorted(abi_entries.keys())
            print(f"Native ABIs present ({len(abis)}): {', '.join(abis)}")
            for abi in abis:
                for name, raw_size, comp_size in sorted(abi_entries[abi]):
                    print(f"  {name}: {raw_size} bytes (compressed: {comp_size} bytes)")
        else:
            print("Native ABIs present (0): <none>")

        for entry in expected_entries:
            info = found_expected.get(entry)
            if info is None:
                print(f"ERROR: Missing required native library '{entry}' in {apk_path}", file=sys.stderr)
                failed = True
            elif info.file_size <= 0:
                print(f"ERROR: Native library '{entry}' in {apk_path} is empty (0 bytes)", file=sys.stderr)
                failed = True
            else:
                print(
                    f"OK: Found {entry} in {apk_path} "
                    f"({info.file_size} bytes, compressed {info.compress_size} bytes)"
                )

if failed:
    sys.exit(1)
print("OK: Required libraries present and 64-bit ZIP/ELF alignment supports 16 KB pages")
PY
