# LumaPlay v1.4.0

<img src="branding/LumaPlay.png" width="100" alt="LumaPlay">

[ดาวน์โหลด APK ทดสอบ](https://github.com/Antony-12s/NeoStream/releases/download/v1.4.0/LumaPlay-v1.4.0.apk) · [Release v1.4.0](https://github.com/Antony-12s/NeoStream/releases/tag/v1.4.0) · [รายงานผลทดสอบ](PERFORMANCE-1.4.0.md) · [รันชุดทดสอบ](tools/ex5lab/README.md)

LumaPlay รวม Netflix, Disney+, HBO Max และ Prime Video ไว้ในแอป Android ARM64 สำหรับ Geely EX5 และอุปกรณ์ Android ที่รองรับ เมื่อแตะการ์ด แอปจะเปิดเว็บของบริการผ่าน Firefox ESR บน Linux ผู้ใช้เข้าสู่ระบบด้วยบัญชีของตนเอง การเล่นและความละเอียดขึ้นกับบริการ บัญชี และอุปกรณ์ ใช้จอรถขณะจอดเท่านั้น

รุ่นทดสอบ Android ARM64 สำหรับ Android 8 ขึ้นไป ใช้แพ็กเกจ `com.neostream.app.test` รหัสรุ่น `10400` ลงทับรุ่นทดสอบเดิมได้เมื่อใช้คีย์เซ็นเดียวกัน

### สิ่งที่เปลี่ยน

- ส่งเฉพาะส่วนที่เปลี่ยนเข้า GPU เมื่อเฟรมต่อเนื่องกัน หากข้ามเฟรมหรือเปลี่ยนขนาด จะส่งภาพเต็มอีกครั้ง
- ใช้บัฟเฟอร์ภาพ 3 ช่อง เลือกเฟรมล่าสุด และจัดจังหวะด้วย Choreographer ตามอัตราเฟรมของวิดีโอ บัฟเฟอร์ที่เพิ่มใช้ RAM ราว 3.52 MiB ที่ 1280×720
- แยกโหมดภาพและความคม GPU ตามบริการ เพิ่มประวัติ CPU, RAM, FPS และบัฟเฟอร์ในเมนูข้อมูลการเล่น
- เพิ่มฟอนต์ Noto Sans Thai และ Inter พร้อมชุดทดสอบอัตโนมัติ

### ผลทดสอบและข้อจำกัด

เทียบกับ 1.3.6 บนอีมูเลเตอร์ Android 11 เมื่อภาพจำลองเปลี่ยน 25% ที่ 24 fps เวลา CPU ของเธรดวาดลด 58.1% เมื่อภาพเปลี่ยนทั้งจอที่ 24 fps เวลาเพิ่ม 3.9% และที่ 60 fps เวลาลด 2.7% ตัวเลขนี้ใช้ประเมินงานวาดภาพเท่านั้น

ทดสอบแอปผ่าน 75 เคส และตรวจโค้ด ARM64 จำลองผ่าน 460 เคส การเปิดทั้งสี่บริการบนอีมูเลเตอร์หยุดที่ Xvfb เพราะตัวแปล x86_64 โหลดไลบรารี ARM64 ไม่ได้ ติดตั้ง APK บน EX5 ได้แล้ว ยังไม่ได้ยืนยันการเล่นจริงครบทั้งสี่บริการหรือการคง 720p บนรถในรุ่นนี้

SHA-256 ของ `LumaPlay-v1.4.0.apk`

```text
1cf247013ac5ea235336aa89476843234836dd6139980de922c505a4e47f8d9e
```

## หลักการทำงาน

```mermaid
flowchart TD
    A["เลือกบริการใน Android"] --> B["Firefox ESR บน Linux"]
    B --> C["Xvfb และ XDamage"]
    C --> D["X11 Bridge และบัฟเฟอร์ภาพ 3 ช่อง"]
    D --> E["OpenGL ES 3 หรือ Canvas"]
    E --> F["SurfaceView บนจอรถ"]
    F --> G["TouchInputRouter"]
    G --> C
    B --> H["PulseAudio"] --> I["AudioTrack"]
    B --> J["ส่วนขยาย Firefox"] --> K["สถานะการเล่นและสถิติ"]
```

ความละเอียดสตรีมดูได้จากขนาดวิดีโอที่เบราว์เซอร์รายงาน การขยายภาพที่ GPU ไม่ได้เพิ่มความละเอียดต้นทาง บัฟเฟอร์สามช่องเก็บภาพหลังถอดรหัส ส่วนปริมาณวิดีโอที่โหลดล่วงหน้าขึ้นกับเว็บไซต์

## บิลด์จากซอร์ส

ใช้ JDK 17, Android SDK Platform 35, Build Tools 35.0.0, Git LFS และ Node.js สำหรับเทสต์ส่วนขยาย ตั้ง `ANDROID_HOME` ให้ชี้ไปที่ SDK หรือระบุ `sdk.dir` ใน `local.properties`

```powershell
git lfs install
git clone --branch v1.4.0 https://github.com/Antony-12s/NeoStream.git
cd NeoStream
git lfs pull
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug
node tools/test_resume.cjs
node tools/test_buffer.cjs
```

ตรวจว่า `app/src/main/assets/neostream_micro_runtime_arm64.tar.xz` มีขนาด 132,972,792 ไบต์ก่อนบิลด์ หากได้ไฟล์ข้อความขนาดเล็ก ให้ตรวจ Git LFS บน Linux หรือ macOS ใช้ `./gradlew` ผลลัพธ์อยู่ใน `app/build/outputs/apk/debug/`

[ซอร์ส Android](app/src/main/java/com/neostream/app) · [ส่วนขยาย Firefox](app/src/main/assets/extensions/neostream-enhancer) · [ผลวัดสองชุด](tools/ex5lab)

## เอกสารและข้อจำกัด

- [คู่มือโครงสร้างเดิม v1.0.2](HANDOFF.md) และ [README เดิม](README-v1.0.2.md) เก็บไว้เป็นประวัติ ผลทดสอบในเอกสารเหล่านี้เป็นของรุ่นเดิม
- [โค้ด Native](native) และ [เครื่องมือจัดเตรียม Runtime](tools) มีไบนารี ARM64 ที่บิลด์ไว้แล้วในโปรเจกต์
- ก่อนเผยแพร่รุ่น release ให้ตรวจปลายทาง GitHub ใน `app/build.gradle.kts` และ `build-release.ps1` ซึ่งยังอ้างถึงรีโปเดิม จัดเตรียมคีย์เซ็นของตนเองและเก็บไว้นอก Git
- โปรเจกต์อิสระนี้ใช้ซอฟต์แวร์และเครื่องหมายการค้าของบุคคลที่สาม ซึ่งอยู่ภายใต้เงื่อนไขของเจ้าของแต่ละราย
