# 07 — Risiko, Mitigasi, dan Kriteria Rilis

## 1. Daftar risiko

| Risiko | Dampak | Mitigasi |
|---|---|---|
| Native library gagal dimuat | Playback gagal/crash | Safe fallback, ABI validation, startup tests |
| JNI memblokir audio thread | Dropout/stutter | Proses per blok, minimalkan copy dan locking |
| Alokasi memori pada callback | Glitch dan GC/native pressure | Preallocate buffer dan ukur allocation |
| DSP ganda | Suara berubah/terlalu diproses | Satu pemilik untuk tiap efek, mode legacy/native eksklusif |
| Format PCM tidak cocok | Distorsi atau salah interpretasi buffer | Validasi encoding, sample rate, channel count |
| Resampler buruk | Aliasing/artefak | Test vector dan pengukuran frekuensi |
| Limiter menambah latency | Respons playback berubah | Ukur latency dan dokumentasikan |
| USB route tidak konsisten | Audio berpindah/terputus | Device callback, uji multi-device, fallback |
| Klaim bit-perfect keliru | Informasi menyesatkan | Tampilkan status terverifikasi saja |
| Build CI Media3/NDK gagal | Rilis terhambat | Pin toolchain dan dokumentasikan setup |
| Perubahan UI memutus fitur | Regresi UX | UI refresh setelah API/state stabil |
| Preferensi lama hilang | Pengalaman pengguna rusak | Migrasi SharedPreferences dan uji update |

## 2. Kriteria rilis internal

Rilis internal dapat dibuat ketika:
- APK debug dan release berhasil dibangun.
- Native library tersedia untuk ABI yang dinyatakan didukung.
- Legacy dan Bypass tetap bekerja.
- Native DSP dapat diaktifkan dan dinonaktifkan tanpa crash.
- Semua regression checklist wajib lulus.
- Tidak ada dropout/crash kritis yang belum ditangani.
- Hasil uji DSP tersedia.
- Keterbatasan DAC/output ditulis secara eksplisit.

## 3. Kriteria rilis publik

Selain kriteria internal:
- Pengujian pada beberapa perangkat dan versi Android.
- Pengujian DAC pada perangkat nyata yang didukung.
- Penggunaan CPU/baterai dan latency telah diukur.
- Update dari versi sebelumnya tidak kehilangan data/pengaturan.
- Release notes menjelaskan fitur baru dan keterbatasan.
- Ada prosedur rollback jika ditemukan masalah playback.

## 4. Aturan klaim produk

Jangan gunakan klaim berikut tanpa bukti:
- “Bit-perfect” hanya karena menggunakan FLAC.
- “24-bit output” hanya karena file sumber 24-bit.
- “384 kHz DAC output” hanya karena ada opsi 384 kHz di UI.
- “Lossless Bluetooth” tanpa memastikan codec dan konfigurasi link.
- “Kualitas suara meningkat” hanya karena sample rate di-upsample.

Gunakan deskripsi yang dapat dibuktikan, misalnya:
- “File sumber: FLAC 24-bit/96 kHz.”
- “DSP: Rust EQ aktif.”
- “Output route: USB Audio.”
- “Format output aktual: tidak tersedia dari API perangkat ini.”
