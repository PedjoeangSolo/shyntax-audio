#!/usr/bin/env bash
set -euo pipefail

EXPECTED_ENTRY="lib/arm64-v8a/libshyntax_rust_dsp.so"

if [ "$#" -lt 1 ]; then
  echo "Usage: $0 <apk-path> [<apk-path> ...]" >&2
  exit 1
fi

command -v python3 >/dev/null 2>&1 || { echo "ERROR: python3 is required to inspect APK archives" >&2; exit 1; }

python3 - "${EXPECTED_ENTRY}" "$@" <<'PY'
import sys
import zipfile
from collections import defaultdict

expected_entry = sys.argv[1]
apk_paths = sys.argv[2:]
failed = False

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
        target_info = None
        for info in zf.infolist():
            if info.filename == expected_entry:
                target_info = info
            if info.filename.startswith("lib/") and info.filename.endswith(".so"):
                parts = info.filename.split("/")
                abi = parts[1] if len(parts) >= 3 else "<unknown>"
                abi_entries[abi].append((info.filename, info.file_size, info.compress_size))

        if abi_entries:
            abis = sorted(abi_entries.keys())
            print(f"Native ABIs present ({len(abis)}): {', '.join(abis)}")
            for abi in abis:
                for name, raw_size, comp_size in sorted(abi_entries[abi]):
                    print(f"  {name}: {raw_size} bytes (compressed: {comp_size} bytes)")
        else:
            print("Native ABIs present (0): <none>")

        if target_info is None:
            print(f"ERROR: Missing required native library '{expected_entry}' in {apk_path}", file=sys.stderr)
            failed = True
        elif target_info.file_size <= 0:
            print(f"ERROR: Native library '{expected_entry}' in {apk_path} is empty (0 bytes)", file=sys.stderr)
            failed = True
        else:
            print(
                f"OK: Found {expected_entry} in {apk_path} "
                f"({target_info.file_size} bytes, compressed {target_info.compress_size} bytes)"
            )

if failed:
    sys.exit(1)
PY
