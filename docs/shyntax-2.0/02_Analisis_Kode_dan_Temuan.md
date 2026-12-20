# 02 — Analisis Kode dan Temuan Awal

## 1. Fondasi proyek yang diketahui

Konfigurasi `app/build.gradle.kts` yang diperiksa menunjukkan:
- Android application, Kotlin, Compose plugin.
- `compileSdk = 35`, `minSdk = 26`, `targetSdk = 35`.
- Java/Kotlin target 17.
- Compose Material 3.
- Media3 source modules: ExoPlayer, Session, UI, dan FFmpeg decoder.
- Coroutines Android.
- Root Gradle menggunakan Android Gradle Plugin 8.7.3 dan Kotlin 2.0.21 (berdasarkan konfigurasi yang sebelumnya diperiksa).

`settings.gradle.kts` memuat Media3 source modules melalui `MEDIA3_SOURCE_DIR` bila variabel tersebut disediakan. Build lokal dan CI harus menggunakan prosedur yang konsisten untuk checkout source Media3.

## 2. File yang diperiksa dan implikasinya

### `PlaybackService.kt`

Temuan:
- Playback menggunakan Media3 ExoPlayer dan MediaSessionService.
- `DefaultRenderersFactory` mengaktifkan extension renderer dan float output.
- `DefaultAudioSink.Builder` menerima `ShyntaxResamplerProcessor` dan `ShyntaxLimiterProcessor`.
- Audio attributes menggunakan usage media dan content type music.
- Audio session ID disimpan ke SharedPreferences.

Implikasi:
- Ini titik integrasi paling masuk akal untuk processor Rust.
- Jangan membuat player kedua atau mengganti MediaSession.
- Perlu memastikan urutan processor, format PCM aktual, dan lifecycle native engine.
- Periksa bagaimana efek berbasis audio session diaktifkan agar tidak bertumpuk dengan DSP Rust.

### `ShyntaxResamplerProcessor.kt`

Temuan:
- Processor khusus saat ini hanya mengonfigurasi output untuk PCM16.
- Mode otomatis/nonaktif dapat mengembalikan `AudioProcessor.AudioFormat.NOT_SET`.
- Resampling manual memiliki opsi Cepat, Seimbang, dan Tinggi; implementasi menggunakan interpolasi yang berbeda.
- `AudioAnalysisState` saat ini diperbarui dari `queueInput()` processor ini.

Implikasi:
- Analyzer berpotensi tidak diperbarui saat processor tidak masuk ke chain.
- Pengukuran PCM sebaiknya menjadi modul/processor tersendiri.
- Evaluasi resampler dengan sine sweep, impulse, dan pengukuran aliasing.
- Jangan menganggap hasil interpolasi yang ada sudah setara dengan resampler berkualitas tinggi sebelum pengujian.

### `AudioOutputSettingsDialog.kt`

Temuan:
- UI menyediakan preferensi sample rate dan sample format.
- UI menjelaskan driver aktif adalah AudioTrack/Media3.
- UI juga menyediakan preferensi resampler, buffer, dan beberapa opsi output.
- Teks pada UI menyatakan pilihan sample rate tidak memaksa DAC.

Implikasi:
- Pertahankan pengaturan yang ada, tetapi kelompokkan status sebagai preferensi versus kemampuan/format aktual.
- Hindari menampilkan sample rate atau bit depth output sebagai fakta bila Android API tidak melaporkannya.
- Periksa semua key SharedPreferences dan siapa yang membacanya sebelum mengubah skema.

### `AudioVisualizerEngine.kt`

Temuan:
- Menggunakan Android `Visualizer` berdasarkan audio session ID.
- Mengambil waveform dan FFT capture, lalu mengirim frame ke main thread.

Implikasi:
- Dapat dipertahankan sebagai fallback/visualizer kompatibilitas.
- Analyzer Rust dapat menjadi sumber data DSP internal yang lebih terukur.
- Jangan menghubungkan UI langsung ke buffer real-time; kirim snapshot yang dibatasi frekuensinya.

### `HiResAudioDialog.kt`

Temuan:
- Menampilkan metadata sumber, output device, Peak/RMS/clipping.
- Label sumber dan PCM sudah dibedakan sebagian.
- Teks menyatakan sample rate output aktual dan bit-perfect belum diverifikasi.
- `AudioOutputInfo` memiliki nama, tipe, dan flag USB.

Implikasi:
- Tingkatkan model data output agar menyimpan asal data dan tingkat kepastian.
- UI perlu menampilkan status “tidak tersedia/tidak dapat diverifikasi” jika memang demikian.
- Jangan menyimpulkan kualitas rekaman dari sample rate saja.

## 3. File yang harus diaudit lebih lanjut sebelum coding

- `NativeDspEngine.kt`
- `NativeEqEngine.kt`
- `ShyntaxLimiterProcessor.kt`
- Semua pemanggil `NativeDspEngine` dan `NativeEqEngine`
- `MainActivity.kt` dan layar Now Playing/Equalizer
- AndroidManifest dan permission/receiver audio device
- Kode deteksi USB DAC dan audio route
- CI workflow, skrip checkout Media3, dan proses signing APK
- Seluruh penggunaan SharedPreferences untuk DSP/output
- Tes yang sudah ada dan baseline APK

Catatan: nama kelas `NativeDspEngine` tidak membuktikan bahwa implementasinya memakai Rust atau C/C++ native. Tim harus memeriksa isi kelas dan dependency yang dipanggil.

## 4. Isu yang harus diverifikasi, bukan langsung diasumsikan

1. Apakah semua format PCM yang keluar dari decoder melewati processor yang diharapkan?
2. Apakah float output benar-benar dipilih untuk setiap codec/perangkat?
3. Apakah resampler memproses PCM16 saja atau terdapat jalur lain?
4. Apakah limiter aktif pada seluruh jalur yang relevan?
5. Apakah analyzer mengukur PCM sebelum atau sesudah DSP?
6. Apakah perangkat USB terdeteksi melalui AudioDeviceCallback, dan bagaimana route aktual diketahui?
7. Apakah pengaturan buffer benar-benar mengubah sink atau hanya disimpan?
8. Apakah pengaturan sample rate/bit depth memengaruhi output atau hanya preferensi UI?
9. Bagaimana efek Android audio session dilepas saat pergantian lagu, output, dan service lifecycle?
10. Apakah CI dapat membangun native `.so` untuk ABI yang ditargetkan?

## 5. Langkah audit pertama tim

Sebelum merge fitur:
- Tetapkan commit baseline.
- Jalankan build debug dan release baseline.
- Simpan daftar fitur dan hasil uji manual.
- Buat diagram processor chain aktual dari kode.
- Catat format input/output pada setiap `AudioProcessor`.
- Buat issue untuk setiap ketidaksesuaian yang ditemukan.
