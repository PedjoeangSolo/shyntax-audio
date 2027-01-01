# 06 — Pembagian Tugas Tim

Rencana ini dapat disesuaikan dengan jumlah anggota. Satu orang boleh memegang lebih dari satu peran, tetapi tanggung jawab review dan persetujuan rilis harus jelas.

## 1. Peran yang disarankan

### A. Project maintainer / integrator
Tanggung jawab:
- Menjaga branch utama dan aturan pull request.
- Mengelola issue, milestone, dan prioritas.
- Menyetujui perubahan lintas modul.
- Menjaga build CI, signing, versioning, dan release.
- Memastikan dokumentasi dan keputusan teknis diperbarui.

### B. Android / Kotlin developer
Tanggung jawab:
- Media3, PlaybackService, AudioProcessor adapter.
- JNI bridge dan lifecycle.
- Compose UI, ViewModel, settings, device callback.
- Menjaga library, playlist, lyrics, backup, dan fitur aplikasi lain.

### C. Rust / DSP developer
Tanggung jawab:
- Struktur crate dan API engine.
- EQ, biquad, limiter, resampler, analyzer.
- Unit tests, test vectors, performa, dan memory safety.
- Dokumentasi parameter dan batasan algoritma.

### D. Audio QA / device tester
Tanggung jawab:
- Menyiapkan test files dan test vectors.
- Menjalankan uji perangkat, DAC, Bluetooth, headphone.
- Mengukur dropout, latency, CPU, baterai, dan hasil DSP.
- Melaporkan reproduksi bug dengan data yang lengkap.

### E. UI/UX designer
Tanggung jawab:
- Alur Now Playing, Sound Engine, Equalizer, DAC/Output, Analyzer.
- Design system, typography, spacing, accessibility.
- Prototype dan review tampilan Compose.
- Menjaga identitas visual yang sudah dikenali pengguna.

Jika tim kecil, peran UI/UX dan QA dapat dirangkap. Namun code review untuk perubahan audio kritis sebaiknya dilakukan oleh orang selain penulis perubahan.

## 2. Alur kerja Git

Branch yang disarankan:
- `main`: versi stabil.
- `develop`: integrasi fitur yang sudah lulus review dasar.
- `feature/<nama>`: satu pekerjaan terfokus.
- `fix/<nama>`: perbaikan bug.
- `release/<versi>`: stabilisasi rilis.

Contoh:
- `feature/rust-jni-prototype`
- `feature/rust-parametric-eq`
- `fix/analyzer-independent-from-resampler`
- `feature/usb-output-diagnostics`
- `feature/sound-engine-ui`

## 3. Aturan pull request

Setiap PR harus:
1. Menjelaskan masalah dan tujuan.
2. Menyebut file/modul yang berubah.
3. Menyertakan bukti build.
4. Menyertakan hasil tes yang relevan.
5. Menyebut dampak ke fitur lama.
6. Menjelaskan cara rollback/disable bila mengubah audio path.
7. Tidak mencampur banyak fitur yang tidak berhubungan.

Perubahan audio pipeline, JNI, dan lifecycle native wajib mendapat review teknis tambahan.

## 4. Rapat teknis

- Kickoff: sepakati baseline, tujuan, dan istilah audio.
- Review tahap: demo dan hasil tes setiap milestone.
- Release review: periksa regresi, known issues, dan release notes.
- Keputusan arsitektur: catat di `docs/decisions/` atau dokumen ADR.

## 5. Dokumen keputusan (ADR) yang perlu dibuat

1. ADR-001: Media3 tetap sebagai playback framework.
2. ADR-002: Float32 sebagai format pemrosesan internal (setelah validasi).
3. ADR-003: JNI API dan kepemilikan buffer.
4. ADR-004: urutan processor dan titik meter.
5. ADR-005: strategi USB DAC dan batas klaim bit-perfect.
6. ADR-006: fallback dan feature flags.
7. ADR-007: ABI dan strategi build CI.
