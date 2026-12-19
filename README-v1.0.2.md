# NeoStream (Phase 1 — Micro-Firefox Zero-Debian / Zero-proot / Zero-Xvnc)

Adaptive Android streaming hub & fullscreen player supporting **Netflix, Disney+, HBO Max, and Prime Video**, engineered for mobile phones and **Geely EX5 (`User 11`)**.

## Key Architecture Highlights
- **Approach 3 Micro-Runtime**: Zero Debian, Zero `proot`, Zero `Xvnc`, Zero TCP video/audio ports, Zero `FLAG_SECURE`, Zero `android.media.MediaDrm`, Zero `su`, Zero `Presentation` Display API.
- **100% Dynamic Paths**: All runtime paths derive from `context.filesDir` and `applicationInfo.nativeLibraryDir`, supporting `User 0`, `User 10` (Work Profile), and `User 11` (Geely EX5).
- **`LD_PRELOAD` Shim (`native/shim/neostream_shim.c`)**: Compiled ARM64 ELF (`app/src/main/jniLibs/arm64-v8a/libneostream_shim.so`) remapping Linux standard paths and trampolining glibc ELF execution with sandbox-disable env propagation.
- **Zero-TCP Shared Memory Video + Direct Touch + Direct Audio**: Display-0 `SurfaceView` without `FLAG_SECURE`, direct web timeline scrubbing (no native timeline overlay), Left/Right double-tap `-10s/+10s`, and direct PCM -> `AudioTrack` + `MediaSessionCompat` + Audio Focus.
- **Adaptive Dark Luxury Obsidian UI (`#0D1017`)**:
  - Portrait: Top header + Continue Watching (2.5-card peek) + `2×2` Full-Bleed Service Grid + Bottom Navigation Bar.
  - Landscape: Left Sidebar + red-bordered `Stop Engine` button + Continue Watching (4.5-card peek) + 4-Column Full-Bleed Service Row.
  - Continue Watching rules: save `> 15s` (or `> 1%`), show `< 90%`, auto-delete `>= 90%`, max 10 on Hub + "ดูทั้งหมด" card, max 50 in archive.

## Build & Test
```bash
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

## Plugging in Real Micro-Runtime at Home
See [`tools/README_MICRO_RUNTIME.md`](tools/README_MICRO_RUNTIME.md) and [`tools/extract_micro_runtime.sh`](tools/extract_micro_runtime.sh).
