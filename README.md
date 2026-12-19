# NeoStream

**Streaming Hub สำหรับ Geely EX5 และมือถือ Android ARM64** · รุ่นทดสอบ 1.1.0

[ดาวน์โหลด NeoStream Test APK](https://github.com/Antony-12s/NeoStream/releases/download/v1.1.0/NeoStream-Test-v1.1.0.apk) · [วิธีทดสอบบนรถ](TEST-1.1.0.md) · [ซอร์ส Android](app/src/main/java/com/neostream/app) · [ส่วนขยาย Firefox](app/src/main/assets/extensions/neostream-enhancer)

NeoStream รวม Netflix, Disney+, Max และ Prime Video ไว้ในหน้าเดียว เมื่อแตะการ์ดบริการ แอปจะเปิดเว็บไซต์ของบริการนั้นด้วย Firefox ESR ที่มาพร้อมแอป ผู้ใช้เข้าสู่ระบบด้วยบัญชีของตนเอง ความละเอียดและการเล่นขึ้นกับบริการ บัญชี และอุปกรณ์ ใช้งานจอรถขณะจอดเท่านั้น

## จากการแตะหน้าจอถึงภาพและเสียง

```mermaid
flowchart TB
    Hub["หน้าหลัก Android"] --> Manager["MicroRuntimeManager"]
    Manager -->|"เตรียมไฟล์และเปิดโปรเซส"| FF["Firefox ESR บน ARM64"]
    Web["เว็บไซต์สตรีมมิง"] <--> FF
    FF -->|"ภาพ"| X["Xvfb · จอเสมือน"]
    X --> Bridge["X11 Bridge"]
    Bridge -->|"แชร์เฟรมผ่าน RAM"| View["SurfaceView บนจอรถ"]
    FF -->|"เสียง"| PA["PulseAudio"]
    PA -->|"PCM ผ่าน Unix socket"| AT["AudioTrack และลำโพงรถ"]
    View -->|"แตะ เลื่อน ลาก"| Touch["TouchInputRouter"]
    Touch --> Bridge
    Bridge -->|"ส่งอินพุต"| FF
    FF --> Ext["ส่วนขยาย NeoStream"]
    Ext -->|"สถานะ เวลาเล่น ขนาดวิดีโอ"| Player["PlayerActivity"]
    Player -->|"ควบคุมซูมและเมนู"| View
    Player -->|"บันทึกตำแหน่งดูต่อ"| Hub
```

1. **เริ่มบริการ** [MainActivity](app/src/main/java/com/neostream/app/ui/MainActivity.kt) เปิดหน้าเล่น เมื่อใช้งานครั้งแรก แอปแตก Runtime ลงพื้นที่ส่วนตัวของผู้ใช้ Android ครั้งต่อไปจะตรวจรุ่นก่อนใช้ไฟล์เดิม
2. **เปิดหน้าเว็บ** [MicroRuntimeManager](app/src/main/java/com/neostream/app/runtime/MicroRuntimeManager.kt) จัดการ Xvfb, PulseAudio, X11 Bridge และ Firefox ถ้าเซสชันเดิมยังทำงานและ URL กับขนาดจอตรงกัน แอปจะเชื่อมกลับเข้าหน้าเดิม เมื่อออกจากหน้าเล่น ระบบพักเซสชันไว้สูงสุด 10 นาที
3. **แสดงภาพและเสียง** [ShmFramePipeline](app/src/main/java/com/neostream/app/engine/ShmFramePipeline.kt) อ่านเฟรมจากหน่วยความจำที่แชร์และวาดตามจังหวะจอ ส่วน [DirectAudioEngine](app/src/main/java/com/neostream/app/engine/DirectAudioEngine.kt) ส่งเสียงสเตอริโอ 48 kHz เข้า Android ตัวเลข Audio backlog คือเสียงที่รอเล่นในบัฟเฟอร์ ใช้วัดความคลาดเคลื่อนภาพกับเสียงโดยตรงไม่ได้
4. **ควบคุมด้วยการสัมผัส** แอปแปลงตำแหน่งนิ้วตามโหมด Fit, Fill หรือ Cinema แล้วส่งให้เว็บ แยกการลากแถบเวลาออกจากการเลื่อนรายการ แตะสองครั้งซ้ายหรือขวาเพื่อเลื่อนเวลา 10 วินาที
5. **ดูต่อ** [Sessions](app/src/main/java/com/neostream/app/runtime/Sessions.kt) เก็บรายการล่าสุดหนึ่งเรื่องต่อบริการสำหรับวิดีโอที่ยาวอย่างน้อย 60 วินาทีและมี URL ที่รองรับ เริ่มบันทึกเมื่อดูถึง 15 วินาที ลบเมื่อถึง 90% ส่วนขยายตรวจ URL และความยาวก่อนเลื่อนเวลา เว็บบางแห่งต้องเลือกโปรไฟล์หรือกดเล่นเอง

## ฟีเจอร์ในรุ่น 1.1.0

| เมนูหรือเหตุการณ์ | การทำงาน |
| --- | --- |
| ตั้งค่าหน้าหลัก | ดูพื้นที่ ล้างแคชเว็บ ปิดเอนจิน หรือสลับโปรไฟล์แขก ข้อมูลแขกถูกลบเมื่อออกจากโหมด ทุกคนสลับกลับได้โดยไม่มี PIN |
| เฟืองในหน้าเล่น | ตั้งเวลาหยุด 15 / 30 / 60 นาที ดูสถิติ และปรับซับบนเว็บที่รองรับ |
| เปลี่ยนบริการ | จำโหมดภาพ ขนาด UI และรูปแบบสัมผัสแยกตามบริการ |
| เน็ตกลับมา | รอ 8 วินาทีแล้วตรวจความคืบหน้า อาจโหลดหน้าใหม่หรือเปิดเอนจินใหม่ |
| ภาพหรือเวลาเล่นหยุดเดิน | ตรวจเมื่อกำลังเล่นอย่างน้อย 30 วินาที จำกัดความถี่การกู้คืนอัตโนมัติ |
| Android 10 ขึ้นไปรายงานความร้อนระดับ Severe | ลดเพดานการวาดภาพจาก 30 เป็น 20 fps จนสถานะดีขึ้น |

## ติดตั้งและตรวจสอบ

รุ่นทดสอบใช้แพ็กเกจ `com.neostream.app.test` รหัสรุ่น `10100` ลงคู่กับแอปหลักได้ ต้องเข้าสู่ระบบใหม่ ปิดการอัปเดตอัตโนมัติในรุ่นนี้ รองรับ Android 8 ขึ้นไปบน ARM64

- ทดสอบ JVM ผ่าน 54 รายการ และทดสอบจำลองการดูต่อ 4 สถานการณ์
- ตรวจลายเซ็น APK และติดตั้งบน EX5 User 11 แล้ว ยังไม่ได้ยืนยันการเล่นจริงครบทั้ง 4 บริการบนรถในรุ่นนี้
- SHA-256 ของ APK รุ่นทดสอบ `c11f9653122841980226042472307b1333c9affc0e0963ac89da674e7f49e102`

## บิลด์จากซอร์ส

ใช้ Git LFS, JDK 17, Android SDK Platform 35, Build Tools 35.0.0 และ Node.js สำหรับเทสต์ส่วนขยาย ตั้ง `ANDROID_HOME` ให้ชี้ไปยัง SDK หรือกำหนด `sdk.dir` ในไฟล์ `local.properties`

```powershell
git lfs install
git clone https://github.com/Antony-12s/NeoStream.git
cd NeoStream
git lfs pull
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug
node tools/test_resume.cjs
```

บน Linux หรือ macOS ใช้ `./gradlew` แทนไฟล์ .bat ผลลัพธ์อยู่ใน `app/build/outputs/apk/debug/` ตรวจว่า [Runtime](app/src/main/assets/micro_runtime/runtime_manifest.json) มีขนาด 132,972,792 ไบต์ก่อนบิลด์ การโหลด ZIP อาจได้เพียงไฟล์อ้างอิง LFS

## เอกสารและข้อจำกัด

- [คู่มือโครงสร้างเดิม v1.0.2](HANDOFF.md) และ [README เดิม](README-v1.0.2.md) เก็บไว้เป็นประวัติ ผลทดสอบในเอกสารเหล่านี้เป็นของรุ่นเดิม
- [โค้ด Native](native) และ [เครื่องมือจัดเตรียม Runtime](tools) มีไบนารี ARM64 ที่บิลด์ไว้แล้วในโปรเจกต์
- ก่อนเผยแพร่รุ่น release ให้ตรวจปลายทาง GitHub ใน `app/build.gradle.kts` และ `build-release.ps1` ซึ่งยังอ้างถึงรีโปเดิม จัดเตรียมคีย์เซ็นของตนเองและเก็บไว้นอก Git
- โปรเจกต์อิสระนี้ใช้ซอฟต์แวร์และเครื่องหมายการค้าของบุคคลที่สาม ซึ่งอยู่ภายใต้เงื่อนไขของเจ้าของแต่ละราย
