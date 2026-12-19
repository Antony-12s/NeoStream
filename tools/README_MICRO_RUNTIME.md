# NeoStream Micro-Runtime & Home Integration Guide

## 1. Architecture Summary (Approach 3: Zero-Debian, Zero-proot, Zero-Xvnc)
- **No Debian / No apt / No dpkg / No proot / No Xvnc / No FLAG_SECURE / No android.media.MediaDrm / No su.**
- All paths are resolved dynamically from Android `context.filesDir` and `context.applicationInfo.nativeLibraryDir`, ensuring identical execution across:
  - Standard single-user phones (`/data/user/0/com.neostream.app/files`)
  - Android Work Profile (`/data/user/10/com.neostream.app/files`)
  - **Geely EX5 Multi-User 11** (`/data/user/11/com.neostream.app/files`)

## 2. Plugging in Real Micro-Runtime at Home
Because `drmview_rootfs_arm64_prebuilt.tar.gz` was not attached in the Cloud workspace, Phase 1 ships with:
1. A valid placeholder archive in `app/src/main/assets/micro_runtime/neostream-runtime-placeholder.tar.xz`
2. Runtime metadata in `app/src/main/assets/micro_runtime/runtime_manifest.json`
3. A real ARM64 ELF `LD_PRELOAD` shim in `app/src/main/jniLibs/arm64-v8a/libneostream_shim.so`
4. Preview/Demo UI Mode in `PlayerActivity` so the full UI/UX can be inspected immediately on a phone.

When back home with `drmview_rootfs_arm64_prebuilt.tar.gz`:
```bash
# 1. Extract only Firefox ESR + Widevine CDM (4.10.3112.0) + recursive DT_NEEDED glibc/GTK/NSS/Thai fonts/CA certs
chmod +x tools/extract_micro_runtime.sh tools/build_shim.sh
./tools/extract_micro_runtime.sh /path/to/drmview_rootfs_arm64_prebuilt.tar.gz

# 2. (Recommended) Recompile libneostream_shim.so against the rootfs glibc sysroot
#    to guarantee symbol version alignment (e.g., Debian Bookworm glibc 2.36 vs Ubuntu 24.04 glibc 2.39)
SYSROOT=/path/to/extracted/rootfs ./tools/build_shim.sh

# 3. Update app/src/main/assets/micro_runtime/runtime_manifest.json:
#    set "mode": "production" and "archiveName": "neostream-micro-runtime-arm64.tar.xz"

# 4. Build & install on device
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

## 3. Real-Device Verification Checklist (Android 11 / Android 13 / User 11)
1. **glibc Symbol Version Alignment:** Verify `ld-linux-aarch64.so.1` inside `drmview_rootfs_arm64_prebuilt.tar.gz` satisfies the max `GLIBC_2.xx` version required by `libneostream_shim.so` (`readelf -V`). Recompile with `SYSROOT=... ./tools/build_shim.sh` if the rootfs glibc is older than 2.39.
2. **SELinux / W^X Execution (`targetSdk = 28`):** Confirm `execve()` of `$NEOSTREAM_LD_SO` from `filesDir` (Android 11 Geely EX5 & Android 13 S20 FE). If OEM SELinux denies `app_data_file` execute on a hardened ROM, place `ld-linux-aarch64.so.1` as `libneostream_ld.so` inside `jniLibs/arm64-v8a/` so `nativeLibraryDir` (`apk_data_file` / `system_file`) executes cleanly.
3. **Shared Memory (`SHM` / `memfd`) & `AF_UNIX` Socket Path Length:** Under `/data/user/11/com.neostream.app/files/micro_runtime/tmp/neostream_input.sock`, `sun_path` is 74 bytes (well within Linux's 108-byte `UNIX_PATH_MAX`, leaving 34 bytes of headroom). Verify `mmap(MAP_SHARED)` on `$NEOSTREAM_ROOT/dev/shm/neostream_fb0.shm` on both Android 11 and Android 13 kernels.
4. **Widevine CDM (`4.10.3112.0`) EME & DRM Isolation:** Verify Firefox loads `libwidevinecdm.so` via GMP with `MOZ_DISABLE_GMP_SANDBOX=1` and zero calls to Android `MediaDrm`, rendering clear frames to Display 0 `SurfaceView` without `FLAG_SECURE`.
5. **User 11 DNS & CA Certs:** Ensure `RuntimePathResolver` writes active Android DNS servers into `$NEOSTREAM_ROOT/etc/resolv.conf` at engine startup so glibc `libnss_dns.so.2` resolves streaming domains cleanly on Geely EX5 User 11.
