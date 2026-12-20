# SHYNTAX AUDIO 2.0 — Paket Rencana Teknis

Dokumen kerja untuk tim pengembang SHYNTAX AUDIO.

**Tujuan:** meningkatkan kualitas pemrosesan audio, membangun Native DSP Engine berbasis Rust, memperbaiki informasi dan dukungan output termasuk USB DAC, serta menyegarkan tampilan aplikasi tanpa mengganti fondasi arsitektur yang sudah berjalan.

**Prinsip utama:** Kotlin + Jetpack Compose + Media3 tetap menjadi fondasi aplikasi. Rust ditambahkan sebagai mesin pemrosesan PCM melalui JNI secara bertahap. Fitur lama tidak dihapus sebelum penggantiannya lulus uji regresi.

## Isi paket

- `01_Ringkasan_dan_Keputusan.md` — sasaran, ruang lingkup, prinsip desain, keputusan arsitektur.
- `02_Analisis_Kode_dan_Temuan.md` — temuan dari file proyek yang diperiksa dan hal yang harus diverifikasi.
- `03_Arsitektur_Target.md` — arsitektur target, jalur audio, kontrak integrasi Kotlin/Rust.
- `04_Roadmap_dan_Tahapan.md` — tahapan pelaksanaan, urutan, dan kriteria selesai.
- `05_Rencana_Pengujian.md` — pengujian audio, DAC, performa, kompatibilitas, dan regresi.
- `06_Pembagian_Tugas_Tim.md` — pembagian tanggung jawab dan alur kolaborasi.
- `07_Risiko_dan_Kriteria_Rilis.md` — risiko, mitigasi, dan gerbang rilis.
- `08_Checklist_Pull_Request.md` — checklist untuk setiap perubahan kode.
- `09_Backlog_Tugas.csv` — backlog awal yang dapat dibuka di spreadsheet.

## Cara menggunakan

1. Jadikan dokumen ini rencana awal, bukan spesifikasi final yang tidak boleh berubah.
2. Tunjuk satu orang sebagai maintainer integrasi/release dan satu orang sebagai pemilik audio pipeline.
3. Buat branch pengembangan, misalnya `feature/rust-dsp-engine`.
4. Sebelum mengubah kode, pastikan build dasar dari commit yang disepakati berhasil.
5. Kerjakan per tahap dan gabungkan melalui pull request kecil.
6. Catat perangkat, versi Android, DAC, format file, serta hasil uji setiap kali melakukan pengujian audio.

## Catatan status audit

Rencana ini disusun berdasarkan konfigurasi Gradle dan beberapa file sumber repository yang telah diperiksa, termasuk `PlaybackService.kt`, `ShyntaxResamplerProcessor.kt`, `AudioOutputSettingsDialog.kt`, `AudioVisualizerEngine.kt`, dan `HiResAudioDialog.kt`. Keberadaan serta detail implementasi seluruh fitur harus diverifikasi kembali oleh tim pada commit terbaru sebelum pekerjaan dimulai. Dokumen ini bukan klaim bahwa fitur atau perubahan baru telah diterapkan.
