# 04 — Roadmap dan Tahapan Pelaksanaan

## Prinsip pelaksanaan

- Satu tahap harus memiliki hasil yang bisa dibangun dan diuji.
- Hindari pull request raksasa.
- Jangan menggabungkan perubahan UI, JNI, audio pipeline, dan DAC sekaligus.
- Semua fitur lama harus masuk regression checklist.
- Setiap perubahan audio harus dapat dimatikan melalui feature flag atau mode fallback.

## Tahap 0 — Persiapan dan baseline

**Tujuan:** seluruh anggota tim bekerja dari baseline yang sama.

Tugas:
1. Tentukan commit baseline dan branch kerja.
2. Pastikan build debug dan release.
3. Dokumentasikan cara checkout Media3 source modules dan FFmpeg decoder.
4. Buat daftar fitur yang harus dipertahankan.
5. Rekam perangkat uji dan versi Android.
6. Audit file sumber, manifest, CI, dan signing.

Hasil:
- Baseline build berhasil.
- Daftar fitur dan hasil tes awal.
- Diagram playback/processor chain.
- Daftar isu prioritas.

Kriteria selesai:
- Maintainer dapat membangun APK dari instruksi tertulis.
- Tim menyetujui baseline dan daftar regresi.

## Tahap 1 — Stabilisasi jalur Kotlin

**Tujuan:** memperbaiki observabilitas dan kontrak audio sebelum Rust masuk.

Tugas:
1. Pisahkan analyzer dari resampler.
2. Tentukan meter pre-DSP dan/atau post-DSP.
3. Periksa format PCM aktual yang diterima tiap processor.
4. Periksa limiter pada PCM16/Float32 dan format lain.
5. Audit lifecycle audio session effects.
6. Perjelas label source, decoded PCM, route, dan output.
7. Pertahankan preferensi dan SharedPreferences lama.

Hasil:
- Analyzer tetap berjalan saat resampler nonaktif.
- Status audio tidak mengklaim output yang belum diverifikasi.
- Baseline regression pass.

## Tahap 2 — Prototipe Rust dan build native

**Tujuan:** membuktikan toolchain Rust Android sebelum mengimplementasikan DSP kompleks.

Tugas:
1. Tambahkan `rust-dsp/Cargo.toml`.
2. Tentukan target ABI awal, minimal `arm64-v8a`.
3. Siapkan Android NDK, Rust target, dan cargo-ndk di CI.
4. Buat library dengan fungsi create/process/destroy sederhana.
5. Buat Kotlin JNI bridge.
6. Uji load library pada perangkat Android.
7. Uji safe fallback jika `.so` tidak tersedia.

Hasil:
- APK dapat memuat Rust library pada ABI target.
- Test buffer PCM sederhana berhasil.
- Playback tetap berfungsi jika native engine dinonaktifkan.

## Tahap 3 — DSP Rust inti

**Tujuan:** membuat engine yang dapat diuji terpisah dari player.

Urutan:
1. Float32 gain dan bypass.
2. Biquad low-pass/high-pass/peaking/shelves.
3. Parametric EQ.
4. Graphic EQ 31 band.
5. Preamp dan smoothing parameter.
6. Limiter.
7. Stereo balance/width dengan kontrol aman.
8. Analyzer/meters.
9. Resampler berkualitas tinggi sebagai modul terpisah.

Hasil:
- Unit tests dan test vectors.
- Dokumentasi parameter dan sample rate.
- Tidak ada alokasi tak terduga pada jalur pemrosesan inti.

## Tahap 4 — Integrasi Media3

**Tujuan:** menggunakan Rust dalam playback nyata dengan fallback.

Tugas:
1. Implementasi `RustDspAudioProcessor`.
2. Kelola native engine lifecycle pada konfigurasi format.
3. Tentukan urutan processor.
4. Integrasikan mode Legacy/Native/Bypass.
5. Pastikan tidak ada efek ganda.
6. Uji ganti lagu, seek, pause/resume, audio focus, route change, dan service restart.
7. Uji semua format file yang sudah didukung.

Hasil:
- Playback stabil dengan Rust aktif dan nonaktif.
- Tidak ada crash atau audio dropout yang tidak dapat diterima.
- Fitur lama tetap lulus tes.

## Tahap 5 — USB DAC dan diagnostik output

**Tujuan:** meningkatkan informasi dan kompatibilitas output dengan klaim yang akurat.

Tugas:
1. Audit `AudioDeviceCallback` dan route monitoring.
2. Deteksi USB attach/detach dan perubahan perangkat aktif.
3. Tampilkan kemampuan perangkat bila API menyediakan.
4. Pisahkan source format dan output status.
5. Evaluasi pemilihan route yang didukung Android/Media3.
6. Uji DAC dari beberapa vendor dan sample rate.
7. Evaluasi kebutuhan backend exclusive USB secara terpisah.
8. Implementasi Direct Mode dengan status yang tidak mengklaim bit-perfect tanpa bukti.

Hasil:
- Informasi route lebih akurat.
- Perubahan perangkat ditangani tanpa crash.
- Keterbatasan Android/perangkat didokumentasikan.

## Tahap 6 — UI/UX refresh

**Tujuan:** meningkatkan pengalaman pengguna setelah status dan engine stabil.

Tugas:
1. Rancang ulang Now Playing.
2. Buat panel Sound Engine.
3. Buat Equalizer dengan grafik respons frekuensi.
4. Buat Audio Output/DAC status.
5. Perbarui Analyzer.
6. Pertahankan navigasi dan akses fitur lama.
7. Uji ukuran layar, tema, accessibility, dan rotasi.

Hasil:
- UI baru konsisten dengan identitas SHYNTAX.
- Pengguna dapat memahami mode DSP dan output.
- Semua fungsi lama masih dapat diakses.

## Tahap 7 — Stabilitas, beta, dan rilis

Tugas:
1. Uji perangkat nyata dan beberapa versi Android.
2. Jalankan test vector DSP.
3. Uji konsumsi CPU, memori, baterai, latency, dan dropout.
4. Uji kompatibilitas ABI.
5. Uji build release dan signing.
6. Uji update dari versi sebelumnya dan migrasi preferensi.
7. Buat release notes dan known limitations.
8. Rilis bertahap ke kelompok internal/beta.

Kriteria selesai:
- Tidak ada blocker/crash kritis.
- Semua fitur wajib lulus regression.
- Audio DSP lulus tes numerik.
- DAC/output claims sesuai data yang tersedia.
- Maintainer menyetujui artefak release.

## Prioritas implementasi

**P0:** baseline, analyzer fix, Rust build/JNI prototype, safe fallback.

**P1:** EQ biquad, limiter, Media3 integration, regression.

**P2:** analyzer Rust, resampler, DAC diagnostics.

**P3:** UI refresh, tambahan ABI, optimasi lanjutan, evaluasi exclusive USB.
