# LumaPlay 1.4.0 เทียบกับ 1.3.6

ใช้ [ผลทดสอบ 1.4.0](../../PERFORMANCE-1.4.0.md) สำหรับโค้ดปัจจุบัน ส่วนด้านล่างเป็นข้อมูลย้อนหลังของต้นแบบ 1.3.6
ตัวทดสอบปัจจุบันสลับ Baseline136 ที่เก็บจากซอร์สเดิมกับ GpuPresenter จากแอปใหม่ โดยเปิดฟิลเตอร์เท่ากันทุกครั้ง

จากรากโปรเจกต์ ตั้ง ANDROID_HOME ให้ตรง SDK และเปิด AVD ชั่วคราว waze_ex5_lab แบบ read-only ที่ emulator-5574 ก่อน

```powershell
./gradlew.bat :app:testDebugUnitTest :app:assembleDebug --offline
./gradlew.bat -p tools/ex5lab assembleDebug --offline
python tools/test_blit.py "$env:ANDROID_HOME/ndk/29.0.13113456"
python tools/test_slots.py "$env:ANDROID_HOME/ndk/29.0.13113456"
python tools/ex5lab/compare.py
python tools/ex5lab/smoke.py
```

compare.py ตรวจขนาดจอ, อัตราเรียก Choreographer, พิกเซลจาก OpenGL และเก็บ CSV ส่วน smoke.py ลง APK ทดสอบใน AVD เปิดการ์ดทั้งสี่และคืนรหัส 2 หากสร้าง framebuffer ไม่ได้ ทั้งสองสคริปต์เรียก ADB ระบุ emulator-5574 เสมอ

# ข้อมูลย้อนหลัง 1.3.6 บน Android 11 จำลอง

ใช้ AVD Google APIs แบบ read-only ที่พอร์ต 5574 ตั้งจอ 2560×1600, 160 dpi, 60 Hz ให้ตรง EX5 ใช้ 6 vCPU และ RAM 4096 MiB ตามข้อจำกัดของการทดลอง GPU เป็น Intel Arc ผ่าน GLES 3.0 ต่างจาก Mali-G76 ในรถ ไม่ได้จำลอง Flyme Auto, งาน HUD หรือข้อจำกัดความร้อน

## สิ่งที่เปิดได้

หน้าแรกเปิดแบบ cold start 1475 ms จำนวนหนึ่งครั้ง ติดตั้ง Inter และ Noto Sans Thai พร้อมไฟล์สิทธิ์สำเร็จ ตรวจพบชื่อฟอนต์ไทยใน user.js กด Netflix, Disney+, HBO Max และ Prime Video แล้ว Xvfb ล้มทั้งสี่ครั้ง ตัวแปล ARM64 เริ่มจากโปรเซส x86_64 ซึ่งโหลด libneostream_sec.so แบบ AArch64 ไม่ได้ ยังไม่ถึงเว็บไซต์ จึงไม่ได้วัดการเล่น DRM, ฟอนต์บนเว็บ, ความละเอียดสตรีม หรือสาเหตุของการลดเป็น 540p

## ทดสอบแยก

Gradle คัดลอก GpuPresenter และโค้ด crop จากแอปตอนบิลด์ ทดสอบด้วยภาพสังเคราะห์สองภาพสลับกัน 1280×720 ขยายเป็น 1920×1080 แต่ละชุดมี 6 รอบ สลับ A/B/B/A/A/B รอบละ 84 เฟรม ตัด 12 เฟรมแรกออก เหลือ 216 เฟรมต่อเงื่อนไข ค่าที่บันทึกเป็นเวลาบนเธรดส่งภาพ รวมเวลารอใน eglSwapBuffers ไม่ได้วัดเวลาที่จอแสดงจริงหรือเวลาประมวลผลบน GPU โดยตรง

- results.txt วัดรวมครั้งแรก ส่วน profile.txt แยกเวลา upload และ present
- ที่ 24 fps เปิดฟิลเตอร์ อัปโหลด 5.08 ms และส่งภาพ 1.43 ms เฉลี่ย ปิดฟิลเตอร์แล้ว CPU เธรดวาดภาพไม่ได้ลดสม่ำเสมอทั้งสองชุด
- ที่ 60 fps เปิดฟิลเตอร์ มี 4 และ 14 เฟรมที่ใช้เวลาเกิน 16.67 ms จาก 216 เฟรมต่อชุด เกินเวลาส่งภาพไม่ได้แปลว่าเฟรมตกที่จอเสมอไป
- bands.txt เปลี่ยนเฉพาะ 180 แถวบน เปิดฟิลเตอร์คงที่ โหลดเต็มภาพครั้งแรกเสมอ แล้วเทียบส่งทั้งภาพกับส่งแค่ 25% ในฉากเดียวกัน

ผลที่ 24 fps เมื่อภาพเปลี่ยน 25% เวลาอัปโหลดเฉลี่ย 5.11 → 0.77 ms เวลา CPU ของเธรดวาด 6.27 → 1.86 ms ต่อเฟรม ผลนี้ใช้กับชุดทดสอบเท่านั้น ยังไม่ได้รวมเข้าตัวรถ

## รันซ้ำจากราก NeoStream-v1.2.0 ด้วย PowerShell

ตั้ง ANDROID_HOME ให้ชี้ SDK ก่อน ใช้เฉพาะ emulator ที่เลือกไว้

```powershell
./gradlew.bat -p tools/ex5lab assembleDebug --offline
adb -s emulator-5574 install -r tools/ex5lab/build/outputs/apk/debug/ex5lab-debug.apk
adb -s emulator-5574 shell am start -W -S -n com.neostream.ex5lab/.Bench --ei fps 24 --ez bands true
adb -s emulator-5574 logcat -s Ex5Lab
```

รอ DONE แล้วเปลี่ยนเป็น bands false เพื่อเทียบฟิลเตอร์ที่ 24 หรือ 60 fps

## งานต่อ

ส่งขอบเขต XDamage จาก native bridge ไปให้ GpuPresenter แบบที่ [SDL GLES](https://github.com/libsdl-org/SDL/blob/main/src/render/opengles2/SDL_render_gles2.c) อัปเดตบางส่วนของ texture หากข้ามเฟรม เปลี่ยนขนาด เปิด surface ใหม่ หรืออ่านเจอการเขียนทับ ต้องบังคับส่งเต็มภาพก่อน ใช้ [Perfetto](https://github.com/google/perfetto) แยกเวลาจับภาพ อัปโหลด และรอ swap บน ARM64 จริง เทียบ [Grafika](https://github.com/google/grafika) สำหรับการตั้งเวลาแสดงเฟรมตาม vsync
