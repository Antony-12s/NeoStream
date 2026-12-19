#!/usr/bin/env bash
set -euo pipefail

# Builds libneostream_shim.so for ARM64 glibc (aarch64-linux-gnu)
# and installs it into app/src/main/jniLibs/arm64-v8a/libneostream_shim.so.
#
# Optional SYSROOT=<path> can be passed at home to link against the exact
# glibc version extracted from drmview_rootfs_arm64_prebuilt.tar.gz.

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
SHIM_SRC="${PROJECT_ROOT}/native/shim/neostream_shim.c"
OUT_DIR="${PROJECT_ROOT}/app/src/main/jniLibs/arm64-v8a"
OUT_SO="${OUT_DIR}/libneostream_shim.so"

CC="${AARCH64_CC:-aarch64-linux-gnu-gcc}"
STRIP="${AARCH64_STRIP:-aarch64-linux-gnu-strip}"

mkdir -p "${OUT_DIR}"

SYSROOT_FLAGS=()
if [[ -n "${SYSROOT:-}" ]]; then
    SYSROOT_FLAGS+=("--sysroot=${SYSROOT}")
fi

echo "[NeoStream] Compiling libneostream_shim.so with ${CC}..."
"${CC}" -std=gnu11 -D_GNU_SOURCE -O2 -Wall -Wextra -shared -fPIC \
    "${SYSROOT_FLAGS[@]}" \
    -o "${OUT_SO}" "${SHIM_SRC}" -ldl

"${STRIP}" --strip-unneeded "${OUT_SO}" || true
chmod 0755 "${OUT_SO}"

echo "[NeoStream] Built: ${OUT_SO}"
file "${OUT_SO}" || true
aarch64-linux-gnu-readelf -d "${OUT_SO}" | grep -E "NEEDED|SONAME" || true
aarch64-linux-gnu-readelf -V "${OUT_SO}" | grep -E "Name: GLIBC_" || true
