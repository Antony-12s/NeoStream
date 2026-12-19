# NeoStream — Developer Handoff Guide (`v1.0.2`)

> **Package Type:** Option A — Full Source Code + Prebuilt ARM64 Micro-Runtime (ready to build APK immediately without external runtime downloads).  
> **Version:** `1.0.2` (`versionCode = 10002`, `applicationId = com.neostream.app`)

---

## 1. Project Overview & Target Hardware

**NeoStream** เป็นแอป Android Streaming Hub & Fullscreen Player ที่ออกแบบมาเพื่อรันเว็บสตรีมมิ่ง DRM (**Netflix**, **Disney+**, **HBO Max**, **Prime Video**) ที่ความละเอียด **720p HD** โดยไม่พึ่งพา `android.media.MediaDrm`, `FLAG_SECURE`, `proot`, `Xvnc`, Debian chroot หรือสิทธิ์ `root` (`su`)

### Target Hardware หลัก
- **ยานยนต์เป้าหมาย:** **Geely EX5** (SoC ARM64 `antora1000`, จอ `2560×1440`, 60 Hz, Android 11 / API 30, **non-root `user 11`**, Flyme Auto)
- **อุปกรณ์รองรับเพิ่มเติม:** สมาร์ทโฟน Android ARM64 (`minSdk 26`, รองรับ `User 0`, `User 10` Work Profile และ `User 11` โดยสร้าง path แบบ dynamic 100% จาก `context.filesDir` และ `applicationInfo.nativeLibraryDir`)

---

## 2. Architecture Summary

NeoStream ใช้สถาปัตยกรรม **Micro-Runtime (Zero-Debian / Zero-proot / Zero-Xvnc / Zero-TCP Media)** โดยเรียกใช้ ARM64 glibc ELF binaries ผ่าน `libneostream_ld.so` + `LD_PRELOAD` จาก `nativeLibraryDir`:

```text
Android App (Kotlin)
 ├── MainActivity / PlayerActivity / DisplaySafeAreaHelper / ViewportSizing / VideoZoomTransform
 ├── TouchInputRouter ──────────(AF_UNIX: $NEOSTREAM_ROOT/tmp/neostream_input.sock)──┐
 ├── ShmFramePipeline ◄──(memfd "neostream_fb0" via SCM_RIGHTS, Zero-Copy mmap)──┐   │
 │     └─► Choreographer VSync (~30 fps) -> Display-0 SurfaceView + hw_scaler    │   │
 └── DirectAudioEngine ◄──(AF_UNIX PCM 48kHz stereo / FIFO fallback)──┐          │   │
                                                                       │          │   ▼
MicroRuntimeManager spawns via libneostream_ld.so + LD_PRELOAD (libneostream_sec.so : libneostream_shim.so):
 ├── 1. Xvfb (-fbdir SHM, -nolisten tcp; NEOSTREAM_XWD_MEMFD=1 -> RAM-only memfd)
 ├── 2. PulseAudio (module-simple-protocol-unix -> AF_UNIX PCM, Zero TCP) ────────┘
 ├── 3. libneostream_x11bridge.so (XDamage + XGrabServer tear-free copy -> memfd + XTest input) ──┘
 └── 4. Firefox ESR + Widevine CDM 4.10.3112.0 + neostream-enhancer@neostream.app.xpi
```

### โมดูลสำคัญในโปรเจกต์

1. **Android UI, Input, Zoom & Safe Area (`app/src/main/java/com/neostream/app/`)**
   - `ui/MainActivity.kt` — หน้า Hub หลัก (Dark Luxury Obsidian UI `#0D1017`, รองรับทั้ง Portrait/Landscape และ Continue Watching)
   - `ui/PlayerActivity.kt` — หน้าผู้เล่นหลัก ควบคุม lifecycle ของ engine, viewport sizing, zoom modes (`Fit` / `Fill` / `Cinema`), auto-zoom (`ui_scale`), quick settings, และ back navigation
   - `ui/ViewportSizing.kt` — คำนวณขนาด Firefox viewport แบบ **A1 Min-720p** (`AUTOMOTIVE_BASE_EDGE = 1440`, `AUTOMOTIVE_MIN_LANDSCAPE_HEIGHT = 720`)
   - `ui/DisplaySafeAreaHelper.kt` — คำนวณ Safe Area อัตโนมัติสำหรับมือถือและ Geely EX5 Flyme Auto (หลบ status bar / แถบแอร์ด้านล่าง / cutout)
   - `ui/ImeBridgeEditText.kt`, `engine/ComposingTextDiffer.kt` — สะพานคีย์บอร์ด Android IME ส่งข้อความเข้าช่องค้นหา/ล็อกอินใน Firefox
   - `ui/GearClamp.kt`, `ui/HubUpdateUi.kt`, `updater/{GitHubUpdater,SemVer,UpdateController,UpdateInstaller}.kt` — UI controls และระบบเช็กอัปเดตผ่าน GitHub Releases
   - `engine/TouchInputRouter.kt`, `engine/DoubleTapSeekDetector.kt`, `engine/SmartBackHandler.kt` — State machine (`IDLE`/`TAP`/`SCROLL`/`PLAYER_TIMELINE_DRAG`), X11 wheel scroll + fling, double-tap seek `-10s/+10s` และแยกโซนแตะหน้าเล่น
   - `engine/VideoZoomTransform.kt` — คำนวณ center-crop (`FIT` / `FILL` / `CINEMA`) และ inverse touch mapping กลับไปยังพิกัด framebuffer
   - `engine/ShmFramePipeline.kt` — รับ `memfd` `"neostream_fb0"` ผ่าน `SCM_RIGHTS`, `mmap` แบบ `READ_ONLY`, seqlock กันภาพฉีก, และวาดลง `SurfaceView` ด้วย `Choreographer` + hardware scaler (`SurfaceHolder.setFixedSize`)
   - `engine/DirectAudioEngine.kt` — อ่าน 48 kHz 16-bit stereo PCM จาก PulseAudio `AF_UNIX` socket ส่งตรงเข้า Android `AudioTrack` พร้อมจัดการ `AudioFocus` และ backlog controller (target 40–80 ms, trim สูงสุด ~5 ms/chunk พร้อม 1 ms fade)

2. **Runtime Orchestration (`app/src/main/java/com/neostream/app/runtime/`)**
   - `MicroRuntimeManager.kt` — จัดการสตาร์ท/หยุด process chain (`Xvfb` → `PulseAudio` → `libneostream_x11bridge.so` → `firefox-esr`), ตั้ง `nice = 5`, และ auto idle-shutdown หลังออกหน้า Player 10 นาที
   - `MicroRuntimeExtractor.kt` — แตก `assets/neostream_micro_runtime_arm64.tar.xz` ลง `filesDir` และตรวจสอบกับ `runtime_manifest.json`
   - `RuntimePathResolver.kt` — สร้าง path แบบ dynamic รองรับ multi-user (`User 0 / 10 / 11`) และอัปเดต `etc/resolv.conf`
   - `FirefoxProfileConfigBuilder.kt`, `HashedFileWriter.kt` — สร้าง profile config (`prefs.js`/`user.js`), แพ็ก `neostream-enhancer@neostream.app.xpi` และเขียน `policies.json`

3. **Native ARM64 glibc ELFs (`native/` และ prebuilt ใน `app/src/main/jniLibs/arm64-v8a/`)**
   - `libneostream_ld.so` (202,912 bytes) — glibc dynamic loader (`ld-linux-aarch64.so.1`) วางใน `jniLibs` เพื่อรันได้ภายใต้ SELinux
   - `libneostream_sec.so` (`native/seccomp/neostream_sec.c`) — freestanding interposer ดัก credential syscalls (`setuid`/`setgid`/`setgroups` ฯลฯ) และกันไม่ให้ Xorg ทับ `SIGSYS` handler บน Android seccomp-BPF
   - `libneostream_shim.so` (`native/shim/neostream_shim.c`) — `LD_PRELOAD` shim remap path มาตรฐาน Linux ไปยัง `$NEOSTREAM_ROOT`, virtualize `/proc/self/exe`, fallback `/proc/*` และ UDP DNS resolver, trampoline `execve`/`posix_spawn`, และเปลี่ยน `Xvfb_screen0` เป็น RAM-only `memfd` เมื่อ `NEOSTREAM_XWD_MEMFD=1`
   - `libneostream_x11bridge.so` (`native/bridge/neostream_x11bridge.c`) — เชื่อม `Xvfb` ผ่าน `AF_UNIX`, อ่าน XWD `memfd`, ทำ `XGrabServer` + `XDamage` tear-free blit (BGRX → ARGB_8888) ลง `memfd` `"neostream_fb0"`, ซ่อน cursor ด้วย `XFixes`, และรับคำสั่ง input JSON ผ่าน `neostream_input.sock` ยิงเข้า `XTest`

4. **WebExtension (`app/src/main/assets/extensions/neostream-enhancer/`)**
   - `manifest.json` (`neostream-enhancer@neostream.app`, v2.3.2), `background.js`, `content.js`, `fullscreen_guard.js`, `touch_friendly.css` — ปรับ UI เว็บให้เหมาะกับจอสัมผัสในรถ, ส่ง telemetry (`HTMLMediaElement` / `isPlayerActive`) และคุม fullscreen/Auto-IME

5. **Prebuilt Micro-Runtime Archive (`app/src/main/assets/`)**
   - `neostream_micro_runtime_arm64.tar.xz` — 134,803,184 bytes (~128.56 MB compressed; 470,324,697 bytes uncompressed; 825 files + 208 symlinks; SHA-256: `bf569d4ccddab39e31fa270f281de9a88d6cb004b2e0bb4315579a3101b22f70`)
   - `micro_runtime/runtime_manifest.json` — metadata ของ runtime (Debian Bookworm glibc `2.36`, Firefox ESR, Widevine CDM `4.10.3112.0`, Xvfb, PulseAudio)

### ผังโฟลเดอร์สำคัญ

```text
NeoStream/
├── HANDOFF.md
├── README.md
├── build.gradle.kts                  # AGP 8.5.2, Kotlin 1.9.25
├── settings.gradle.kts
├── gradle.properties
├── version.properties                # Single source of truth: v1.0.2 (code 10002)
├── gradlew / gradlew.bat
├── build-release.ps1 / build-release.bat
├── gradle/wrapper/                   # Gradle 8.8 wrapper
├── app/
│   ├── build.gradle.kts              # compileSdk 35, minSdk 26, targetSdk 28, arm64-v8a
│   ├── proguard-rules.pro
│   └── src/
│       ├── main/
│       │   ├── AndroidManifest.xml
│       │   ├── assets/
│       │   │   ├── neostream_micro_runtime_arm64.tar.xz
│       │   │   ├── micro_runtime/runtime_manifest.json
│       │   │   └── extensions/neostream-enhancer/
│       │   ├── jniLibs/arm64-v8a/
│       │   │   ├── libneostream_ld.so
│       │   │   ├── libneostream_sec.so
│       │   │   ├── libneostream_shim.so
│       │   │   └── libneostream_x11bridge.so
│       │   ├── java/com/neostream/app/
│       │   │   ├── data/             # KeyValueStorage, NeoStreamSettingsStore
│       │   │   ├── engine/           # ShmFramePipeline, DirectAudioEngine, TouchInputRouter, ...
│       │   │   ├── model/            # PlaybackTelemetry, PlayerConfig, StreamingService
│       │   │   ├── runtime/          # MicroRuntimeManager, Extractor, PathResolver, FirefoxProfile...
│       │   │   ├── ui/               # MainActivity, PlayerActivity, ViewportSizing, SafeArea...
│       │   │   └── updater/          # GitHubUpdater, SemVer, UpdateController, UpdateInstaller
│       │   └── res/
│       └── test/java/com/neostream/app/  # 12 JVM unit test suites
├── native/
│   ├── bridge/neostream_x11bridge.c
│   ├── seccomp/neostream_sec.c
│   └── shim/{CMakeLists.txt, neostream_shim.c, test_shim_host.c}
└── tools/
    ├── build_x11bridge.ps1           # Cross-compile x11bridge & shim on Windows (NDK clang + glibc sysroot)
    ├── build_shim.sh                 # Cross-compile shim on Linux (aarch64-linux-gnu-gcc)
    ├── extract_micro_runtime.py      # Re-extract micro-runtime from Debian arm64 rootfs
    ├── extract_micro_runtime.sh
    └── README_MICRO_RUNTIME.md
```

---

## 3. Build Instructions for New Developer

### ข้อกำหนดเครื่องมือ (อ้างอิงจากไฟล์ตั้งค่าจริง)
- **JDK:** **Java 17** (`JavaVersion.VERSION_17`, `jvmTarget = "17"` ใน `app/build.gradle.kts`)
- **Gradle:** **8.8** (ใช้ผ่าน `./gradlew` หรือ `.\gradlew.bat` ที่แนบมาในโปรเจกต์)
- **Android Gradle Plugin / Kotlin:** AGP `8.5.2`, Kotlin `1.9.25` (`build.gradle.kts`)
- **Android SDK:** ติดตั้ง `platforms;android-35` (`compileSdk = 35`) และ `build-tools` รุ่นล่าสุด
- **NDK / C Cross-Compiler (ไม่จำเป็นสำหรับ Build APK ทั่วไป):** ไฟล์ `.so` ทั้ง 4 ตัวใน `app/src/main/jniLibs/arm64-v8a/` ถูกคอมไพล์ไว้พร้อมแล้ว หากต้องการแก้โค้ด C ใน `native/` แล้วคอมไพล์ใหม่:
  - **Windows:** ใช้ `tools\build_x11bridge.ps1` ร่วมกับ Android NDK clang (ค่า default ในสคริปต์คือ `$env:ANDROID_HOME\ndk\28.2.13676358` สามารถ override ผ่านพารามิเตอร์ `-Ndk`) + Debian Bookworm arm64 glibc `2.36` sysroot
  - **Linux:** ใช้ `tools/build_shim.sh` ร่วมกับ `aarch64-linux-gnu-gcc` และ `SYSROOT` ของ glibc `2.36` (ห้ามคอมไพล์ shim/bridge ด้วย Android Bionic NDK ปกติ เพราะต้องรันใน glibc process)

### ขั้นตอนการสร้าง `local.properties`
สร้างไฟล์ `local.properties` ไว้ที่ Root ของโปรเจกต์ (ไฟล์นี้ถูกตัดออกจากแพ็กเกจส่งมอบ):

```properties
# ตัวอย่างบน Windows (ต้อง escape backslash และ colon)
sdk.dir=C\:\\Users\\<YourUsername>\\AppData\\Local\\Android\\Sdk

# ตัวอย่างบน macOS / Linux
# sdk.dir=/Users/<YourUsername>/Library/Android/sdk
```

### คำสั่ง Build และรัน Unit Tests
```powershell
# รัน Unit Tests ทั้ง 12 ชุด + Build Debug APK (Windows PowerShell)
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug

# หรือสร้างเฉพาะ Debug APK
.\gradlew.bat assembleDebug
```
- ไฟล์ผลลัพธ์ Debug APK: `app\build\outputs\apk\debug\NeoStream-v1.0.2-debug.apk`
- ไม่ต้องดาวน์โหลด Micro-Runtime เพิ่ม เนื่องจาก `app/src/main/assets/neostream_micro_runtime_arm64.tar.xz` ถูกแพ็กรวมมาแล้ว

### หมายเหตุเรื่อง Release Signing & In-App Updater
- **Release Signing:** โฟลเดอร์ `keystore/` และไฟล์ `keystore.properties` **ถูกตัดออกทั้งหมดเพื่อความปลอดภัย** หากสั่ง `.\gradlew.bat assembleRelease` โดยไม่มี `keystore.properties` Gradle จะสร้าง APK แบบ **UNSIGNED**
- หากผู้รับต้องการสร้าง Signed Release APK ให้สร้าง keystore ของตนเองด้วย `keytool` แล้วสร้างไฟล์ `keystore.properties` ที่ Root ของโปรเจกต์ตามรูปแบบที่ `app/build.gradle.kts` อ่าน:
  ```properties
  storeFile=keystore/your-release.jks
  storePassword=<your-store-password>
  keyAlias=<your-key-alias>
  keyPassword=<your-key-password>
  ```
  จากนั้นรัน `.\gradlew.bat :app:assembleRelease` หรือ `.\build-release.ps1` (รองรับ `-BumpPatch`, `-BumpMinor`, `-BumpMajor`)
- **GitHub In-App Updater:** ปัจจุบัน `app/build.gradle.kts` บรรทัด 43 กำหนด `UPDATE_GITHUB_REPO = "iearthmaster98/NeoStream-Releases"` (และ `build-release.ps1` บรรทัด 109 อ้างอิง repo เดียวกัน) หากผู้รับจะดูแลและปล่อย Release ผ่าน GitHub Repository ของตนเอง ให้เปลี่ยนค่านี้ก่อนปล่อยเวอร์ชันใหม่

---

## 4. Protected Invariants (ข้อห้ามสำคัญห้ามทำพัง)

1. **ห้ามอัป `targetSdk` เกิน `28` เด็ดขาด** (`app/build.gradle.kts:38`)
   - Android 10+ บังคับใช้ W^X (`execute_no_trans` บน `app_data_file`) สำหรับแอปที่ `targetSdk >= 29` การคง `targetSdk = 28` ควบคู่กับ `android:extractNativeLibs="true"` (`AndroidManifest.xml:18`), `useLegacyPackaging = true` และ `keepDebugSymbols += "**/libneostream_*.so"` (`app/build.gradle.kts:102-104`) เป็นเงื่อนไขจำเป็นเพื่อให้รัน `libneostream_ld.so` + Micro-Runtime บน Android 11 non-root (`user 11`) ได้โดยไม่โดน SELinux บล็อก
2. **ห้ามเปลี่ยนเอนจินหนี Firefox ESR + Linux Widevine CDM (`4.10.3112.0`)**
   - การสลับไปใช้ Android WebView / `android.media.MediaDrm` จะติดข้อจำกัด L3/SD หรือ `FLAG_SECURE` และเสียความสามารถการเล่น DRM 720p HD บนจอรถ
3. **คงสูตร Min-720p (`window.innerHeight >= 720px` ตอนเล่น)**
   - `ViewportSizing.kt` (`AUTOMOTIVE_MIN_LANDSCAPE_HEIGHT = 720`) รับประกันว่า viewport ของ Firefox บน Geely EX5 (`2560×1440` หลังหัก Safe Area) จะไม่ต่ำกว่า `720px` เพื่อให้ ABR ของ Netflix/สตรีมมิ่งจ่ายสตรีม 720p HD ได้
4. **คง `SurfaceView` + `hw_scaler` (Zero `FLAG_SECURE`)**
   - `ShmFramePipeline.kt` ใช้ `SurfaceHolder.setFixedSize` เมื่อสัดส่วนภาพตรงกันภายใน `HW_SCALER_ASPECT_TOLERANCE = 0.02f` เพื่อให้ฮาร์ดแวร์จอช่วยสเกลภาพ ลดโหลด CPU และห้ามใส่ `FLAG_SECURE`
5. **คง `A/V Sync 0 ms` (Zero-TCP PulseAudio + Backlog Controller)**
   - คงเส้นทาง `PulseAudio` (`module-simple-protocol-unix`) → `AF_UNIX` → `DirectAudioEngine.kt` + backlog trimmer (ห้ามกลับไปใช้ TCP audio)
6. **คง Display Safe Area และโหมดซูม `Fit / Fill / Cinema`**
   - คง `DisplaySafeAreaHelper.kt` เพื่อไม่ให้ UI ถูกแถบสถานะหรือแถบแอร์ด้านล่างของ Flyme Auto บัง และคง `VideoZoomTransform.kt` พร้อม inverse touch mapping ให้แตะควบคุมตรงจุดทุกโหมดซูม
7. **คงหลัก Zero-Debian / Zero-proot / Zero-Xvnc / Zero-su / Dynamic Multi-User Paths**
   - ห้าม hardcode `/data/user/0/` ในโค้ด runtime หรือ native shim (ต้องอิง `$NEOSTREAM_ROOT` จาก `context.filesDir` เสมอเพื่อรองรับ Geely EX5 `User 11`)

---

## 5. Current Status (`v1.0.2`) & Known Issues / Next Steps

### สถานะปัจจุบันที่ผ่านการทดสอบจริงบน Geely EX5 (`v1.0.2`)
- สตรีมมิ่ง DRM ทำงานได้ที่ความละเอียด **`1280×720`**
- เฟรมเรตสม่ำเสมอ **`28–29 fps`** (ภายใต้เพดาน VSync 30 fps)
- เวลาการส่ง/วาดเฟรม **`3.7–5.1 ms`**
- เสียงตรงภาพ **`A/V Sync 0 ms`** และ **ไม่มีภาพฉีก** (`XGrabServer` + `XDamage` + seqlock)

### บั๊กค้างที่ต้องแก้ก่อน (Phase 0 — Priority 1)
1. **ลากแถบเวลา (Timeline Scrub) ใกล้ขอบซ้ายแล้วเด้งออกจากหน้าเล่นกลับไปหน้า Detail:**
   - จุดต้องสงสัย: System Edge-Back gesture ของ Flyme Auto ขโมย touch event แล้วส่ง `MotionEvent.ACTION_CANCEL` กลางทาง หรือ state machine ใน `TouchInputRouter.kt` (`PLAYER_TIMELINE_DRAG` / `ACTION_CANCEL` ที่บรรทัด ~173–257) และ `PlayerActivity.kt` (`ACTION_CANCEL` บรรทัด ~1059 / `onBackPressedDispatcher` บรรทัด ~1391)
   - แนวทางตรวจสอบ: พิจารณา `ViewCompat.setSystemGestureExclusionRects` บริเวณโซนแถบเวลาด้านล่าง, ตรวจสอบพฤติกรรม `ACTION_CANCEL` ขณะอยู่ใน `PLAYER_TIMELINE_DRAG` (ปล่อย mouseup อย่างปลอดภัยโดยไม่เผลอยิง back/click ผิดตำแหน่ง)
2. **Auto-Zoom ค้างที่ `100%` หลังเด้งออกจากหน้าเล่นกลับมาหน้า Browse:**
   - จุดต้องสงสัย: การ transition state `isPlayerActive` และคำสั่งปรับ `ui_scale` ใน `PlayerActivity.kt` (แถวบรรทัด `734–744` และ `1421–1452`) เมื่อออกจากการเล่นแบบไม่ปกติ (เช่น โดน Back/Edge-Back เด้งออก) ทำให้หน้า Browse ไม่ถูกคืนค่าสเกลอัตโนมัติ

### Roadmap ระยะถัดไป (โดยย่อ)
- **Phase 0 (`v1.0.3`) — Touch & Zoom Reliability:** แก้บั๊กลากแถบเวลาใกล้ขอบซ้ายเด้งออก และแก้ Auto-Zoom ค้างที่ `100%` หลังกลับหน้า Browse
- **Phase 1 (`v1.0.4`) — Browse Performance:** แยก Input Thread, ปรับ Scroll Inertia, เพิ่ม Browse Lite CSS ใน `neostream-enhancer`, และปรับจูน `XDamage` capture ให้การเลื่อนหน้าแคตตาล็อกลื่นขึ้น
- **Phase 2 (`v1.1.0`) — Runtime Diet & Split Package:** ลดขนาดชุด Micro-Runtime และแยกแพ็กเกจ (Split / On-Demand) เพื่อลดขนาด APK
- **Phase 3 (`v1.2.0`) — Watchdog & Thermal Guard:** เพิ่มตัวเฝ้าระวังโปรเซสค้าง (Auto-recovery watchdog) และระบบคุมอุณหภูมิ/โหลด CPU สำหรับการใช้งานในรถระยะยาว

---

## 6. Excluded Files Notice

ไฟล์และโฟลเดอร์ต่อไปนี้ถูก **ตัดออกจากไฟล์ Zip ส่งมอบ** เพื่อความปลอดภัย (ป้องกันความลับ/ข้อมูลส่วนตัวหลุดรอด) และเพื่อลดขนาดไฟล์ที่สร้างใหม่ได้:

| รายการที่ตัดออก | เหตุผล |
|---|---|
| `keystore/`, `keystore.properties` | ไฟล์ Signing Key และรหัสผ่าน Release (ความลับ — ผู้รับต้องสร้างใหม่เองหากจะบิลด์ Release) |
| `local.properties` (หากมี) | Path เครื่องส่วนตัวของ Android SDK |
| `build/`, `app/build/`, `.gradle/` | Build artifacts และ Gradle cache (~1.05 GB) ที่สร้างใหม่ได้อัตโนมัติ |
| `releases/` | ไฟล์ APK/SHA-256 ที่บิลด์ไว้แล้ว (~405.85 MB) |
| `neostream_ex5_hub_verify.png`, `neostream_ex5_hub_verify_check.png`, `neostream_s20_hub_verify.png` | ภาพแคปหน้าจอทดสอบส่วนตัวจากเครื่อง EX5 และ S20 FE ที่ไม่ได้ใช้งานในซอร์สโค้ด |
| รูปแบบต้องห้ามอื่น ๆ ที่สแกนยืนยันแล้วว่า **0 รายการหลุดรอด** | `*.jks`, `*.keystore`, `*.p12`, `*.pem`, `.env*`, `google-services.json`, `.git/`, `.github/`, `.agent/`, `.gemini/`, `.claude/`, `cookies.sqlite`, `logins.json`, `.cxx/`, `.idea/`, `*.iml`, `*.apk`, `*.aab`, `*.apks`, `*.log`, `tmp/`, `temp/`, `__pycache__/`, `node_modules/`, `.DS_Store`, `Thumbs.db` |
