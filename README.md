# Steady Motion

Aplikasi kamera Android untuk **foto & rekam video** dengan stabilisasi kelas
atas, filter + LUT lengkap, dan dioptimalkan khusus untuk **iQOO Z10 (i2407)**.

## Fitur

### Stabilisasi (fokus utama)
- **OIS + gyro-EIS perangkat keras** diaktifkan otomatis saat merekam
  (`CONTROL_VIDEO_STABILIZATION_MODE_ON` + `LENS_OPTICAL_STABILIZATION_MODE_ON`).
- **"Steady" digital** berbasis sensor: filter komplementer giroskop + akselerometer
  yang meratakan horizon (roll), meredam guncangan lateral (counter-pan), dan
  menghitung crop dinamis sehingga tidak pernah muncul tepi hitam.
  Diterapkan sebagai transformasi rotasi/crop/translate di GPU (tanpa biaya CPU).
- Pipeline render 2-pass per frame (1080p, 60 fps) — ringan untuk Adreno 810.

### Filter & LUT
- **13 tampilan**: Original, Vivid, Golden, Arctic, Mono, Noir, Vintage,
  Cinematic, Fade, Beauty, Cyber, Sunset, Cream.
- LUT 3D ukuran 33³ disertakan sebagai file `.cube` standar di
  `app/src/main/assets/luts/` (dapat diganti/ditambah manual).
- Diproses secara real-time di GPU: dikemas menjadi tekstur 2D bertile
  (198×198) dan disampel trilinear di shader (kompatibel OpenGL ES 2.0).
- Foto tersimpan dengan LUT yang sama seperti preview.

### Foto & Video
- Foto resolusi penuh (4:3, hingga 50 MP dari sensor IMX882) via YUV_420_888,
  dikonversi BT.601, diproses GL, lalu JPEG kualitas 95 + EXIF.
- Video H.264 hardware encoder (MediaCodec) + AAC mic, MP4 via MediaMuxer:
  - 1080p 30fps (14 Mbps) · **1080p 60fps** (20 Mbps) · **4K 30fps** (45 Mbps).
- Kontrol: switch kamera depan/belakang (preview depan di-mirror),
  flash off/auto/on, timer 3s/10s, grid rule-of-thirds, mic on/off,
  pinch zoom (hingga batas lensa), quality switcher.

### Optimisasi iQOO Z10 (Snapdragon 7s Gen 3 · Adreno 810 · Android 15)
- minSdk 26 / targetSdk 35; UI dikunci portrait (sensor orientasi 90°).
- Semua stream kamera berbagi satu SurfaceTexture — nol salinan tambahan.
- Encoder AVC hardware, bitrate aman untuk UFS 2.2.
- Tidak ada dependensi eksternal selain AndroidX — APK ramping & cepat.

## Build APK (otomatis via GitHub Actions)

Setiap push ke `main`, `master`, atau `arena/**` menjalankan workflow
[`.github/workflows/android-build.yml`](.github/workflows/android-build.yml):

1. Setup JDK 17 + Android SDK (`android-actions/setup-android@v4`).
2. `./gradlew assembleRelease`.
3. APK release (signed debug-key, langsung bisa diinstall) diunggah sebagai
   artifact **SteadyMotion-release-apk** — unduh dari tab *Actions* → run → *Artifacts*.

Build manual lokal:

```bash
./gradlew assembleRelease
# hasil: app/build/outputs/apk/release/app-release.apk
```

## Struktur

```
app/src/main/java/com/steadymotion/camera/
├── MainActivity.kt              # UI, izin, siklus hidup
├── camera/CameraEngine.kt       # Camera2: stream, sesi, foto, rekam
├── gl/GlRenderer.kt             # pipeline GL 2-pass + encoder/photo target
├── gl/GlUtil.kt                 # EGL/GLES helpers, quad, FBO
├── gl/LutProcessor.kt           # parser .cube -> tekstur tile 2D
├── stab/Stabilizer.kt           # fusi gyro+accel: roll & pan steady
├── rec/VideoRecorder.kt         # MediaCodec AVC + AAC + MediaMuxer
└── media/
    ├── YuvToRgbConverter.kt     # YUV_420_888 -> RGBA (semua varian stride)
    └── ImageSaver.kt            # MediaStore/DCIM + EXIF
app/src/main/res/raw/            # shader GLSL (vertex, pass1 OES, pass2 LUT)
app/src/main/assets/luts/        # 12 file .cube (33³)
tools/gen_luts.py                # generator LUT (Python murni)
.github/workflows/               # CI build APK otomatis
```

## Izin

- `CAMERA` — wajib.
- `RECORD_AUDIO` — opsional; tanpa izin, video direkam tanpa suara.
- Penyimpanan memakai MediaStore (API 29+); tidak perlu izin di Android 10+.

## Kontributor

- **[justmuku](https://github.com/justmuku)** — pemilik proyek, ide & dokumentasi (author seluruh commit di repo ini).

## Kredit & Roadmap (referensi [PhotonCamera](https://github.com/bjzhou/PhotonCamera))

Portions adapted from [PhotonCamera](https://github.com/bjzhou/PhotonCamera)
(Apache License 2.0): video colour metadata (BT.709/SDR) dan normalisasi
DOMAIN pada parser .cube. Lihat berkas [NOTICE](NOTICE).

Roadmap overhaul bertahap mengadopsi ide/teknik dari PhotonCamera:
1. ~~Metadata warna video eksplisit~~ ✅ v1.1.0
2. ~~Import LUT .cube milik pengguna~~ ✅ v1.1.0
3. ✅ **v1.1.1** Pengaturan (intensitas filter & kualitas JPEG) + foto WYSIWYG
   (profil ISP still dipin FAST + intent PREVIEW) + basis PTS video nol
4. Import LUT `.png` (grid half/full) dan `.xmp` profile
5. Panel penyesuaian warna pro (exposure/contrast/highlights/shadows/temperature)
6. Burst mode + multi-frame denoise
7. Native EIS (mesin `mgc_eis_reconstruction` PhotonCamera) sebagai pengganti
   filter komplementer digital — butuh build NDK & integrasi YUV frame feed
8. Motion Photo (multi-vendor) & Phantom mode


