#!/usr/bin/env bash
set -euo pipefail

# NeoStream Micro-Runtime Extractor Wrapper (Zero-Debian, Zero-proot, Zero-Xvnc)
# Delegates to tools/extract_micro_runtime.py for cross-platform recursive ELF64 DT_NEEDED
# tracing and deterministic LZMA2 (.tar.xz) packaging preserving Linux symlinks and modes.
#
# Usage:
#   ./tools/extract_micro_runtime.sh /path/to/drmview_rootfs_arm64_prebuilt.tar.gz [output.tar.xz]

if [[ $# -lt 1 ]]; then
    echo "Usage: $0 <drmview_rootfs_arm64_prebuilt.tar.gz> [output_tar_xz]"
    exit 1
fi

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PYTHON_BIN="${PYTHON:-python3}"
command -v "${PYTHON_BIN}" >/dev/null 2>&1 || PYTHON_BIN="python"

exec "${PYTHON_BIN}" "${SCRIPT_DIR}/extract_micro_runtime.py" "$@"
