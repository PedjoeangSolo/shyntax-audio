# Catatan Rilis — SHYNTAX AUDIO 2.0.0-beta.1 (`versionCode 21`)

Rilis pratinjau beta untuk mesin audio **Shyntax Audio 2.0** dengan opsi **DSP Native (Rust)**, resampler polyphase sinc, efek audio internal, penyegaran layar Sound Engine & Diagnostik, serta migrasi penyimpanan yang kompatibel dari versi 1.6.x.

---

## Ringkasan Perubahan Utama

- **Mesin DSP Native (Rust) — Opt-in:**
  - EQ Grafis 10/31 band dan Parametric EQ 5 band (Peaking, Low/High Shelf, Low/High Pass) berbasis biquad RBJ `f64` dengan transisi parameter mulus (*click-free*) dan bypass *bit-exact* saat nonaktif/flat.
  - Efek DSP native di dalam rantai Rust sebelum limiter: Bass Boost, Treble Shelf, Dynamic Loudness, Stereo Width/Balance, Stereo Reverb (5 preset + kontrol manual), dan Peak Limiter `-1 dBFS`.
  - Resampler polyphase Kaiser-windowed sinc (`Cepat`, `Seimbang`, `Tinggi`) untuk mode Resampler Manual di mode Native.
  - Pengukur level *post-DSP* (Peak, RMS, clipping, gain reduction limiter) dan tombol pemilih mode DSP (**Legacy**, **Native (Rust)**, **Bypass**) yang berpindah secara *live* tanpa memulai ulang aplikasi.
- **Layar Sound Engine & Diagnostik Jujur:**
  - Diagnostik 3 lapis (Sumber Berkas, Pemrosesan Internal Aplikasi, Rute & Output Android) termasuk pembacaan rute `AudioTrack` aktual bila tersedia, ukuran buffer, dan penghitung **Underrun AudioTrack** (`AudioTrack.getUnderrunCount()`).
- **Backup & Migrasi Aman:**
  - Backup ZIP V2 mencakup seluruh 9 berkas preferensi dan `library_cache.json` sambil tetap kompatibel memulihkan backup V1 lama.
  - Upgrade dari versi 1.6.x secara aman mempertahankan pustaka (termasuk migrasi `StringSet` URI lama bila cache belum ada/rusak) serta preferensi EQ/DSP lama.
- **Dukungan ABI Native Lebih Luas:**
  - Pustaka native `libshyntax_rust_dsp.so` kini dibangun untuk **`arm64-v8a`**, **`armeabi-v7a`**, dan **`x86_64`** (dengan 16 KB ELF page alignment untuk ABI 64-bit).

---

## Catatan Kejujuran Teknis & Keterbatasan yang Diketahui (*Known Limitations*)

1. **Mode Native (Rust) Masih Opt-in (Bukan Default):**
   - Pada pemasangan baru maupun upgrade dari 1.6.x, mode default tetap **Legacy (Kotlin/Android)**. Pengguna dapat mengaktifkan **Native (Rust)** secara sadar dari layar Sound Engine / Diagnostik.
   - Bila pustaka native tidak tersedia atau gagal dimuat (misalnya pada perangkat ABI `x86` 32-bit), aplikasi otomatis kembali ke mode **Legacy** tanpa crash.

2. **Kejujuran Jalur DAC, Hi-Res, dan *Bit-Perfect*:**
   - **Tidak ada klaim *bit-perfect* maupun mode *USB DAC exclusive*.** Seluruh audio tetap keluar melalui Android `AudioTrack` dan **mixer sistem Android (`AudioFlinger`)** serta kontrol volume sistem.
   - Meskipun berkas sumber berformat lossless/Hi-Res (mis. FLAC/ALAC/WAV/AIFF 24-bit atau 96/192 kHz) dan diproses dalam 32-bit Float PCM di dalam aplikasi, **API publik Android tidak dapat memverifikasi** laju sampel atau *bit depth* akhir pada perangkat keras DAC maupun apakah `AudioFlinger` melakukan *resampling* ulang sesudah `AudioTrack`.
   - Mode **Bypass** hanya melewati EQ, DSP, limiter, dan (saat tidak aktif) resampler di dalam aplikasi; sinyal tetap melewati decoder, Media3 Sonic (bila speed/pitch diubah), mixer Android, dan perangkat keluaran.

3. **Dukungan ABI & Fallback:**
   - Pustaka `libshyntax_rust_dsp.so` disertakan untuk `arm64-v8a`, `armeabi-v7a`, dan `x86_64`.
   - Perangkat `x86` 32-bit tidak menyertakan `.so` Rust dan akan berjalan pada mode **Legacy** (fallback otomatis).

4. **Batas Penghitung Underrun:**
   - Baris *Underrun AudioTrack* pada tab Diagnostik membaca `AudioTrack.getUnderrunCount()` milik instance `AudioTrack` yang sedang aktif. Nilai kembali ke 0 saat Media3 membuat `AudioTrack` baru (mis. pergantian format/laju sampel), dan tidak mencerminkan drop paket nirkabel Bluetooth atau glitch di sisi perangkat keras DAC.

5. **Hal yang Belum Teruji Secara Luas (Target Umpan Balik Beta):**
   - Pengujian perangkat nyata sejauh ini baru dilakukan pada perangkat pengujian utama milik pengembang; **beragam merek/OEM Android lain** (Samsung, Xiaomi, Pixel, Oppo/Vivo, dsb.), versi Android lama (`API 26–30`), serta perangkat **`armeabi-v7a` 32-bit** belum teruji secara lapangan.
   - **Konsumsi baterai jangka panjang** dan suhu perangkat saat mode Native + EQ 31-band + Reverb + Resampler Tinggi aktif dalam sesi pemutaran berjam-jam (termasuk saat layar terkunci / Doze) belum diukur secara sistematis.
   - **Pengujian beragam USB DAC fisik eksternal dan perangkat Bluetooth LDAC/aptX** (termasuk cabut-pasang saat bermain dan perpindahan rute audio) belum selesai diuji lintas perangkat.
   - Pemutaran berdurasi sangat panjang untuk memverifikasi stabilitas memori & nol *underrun* di berbagai OEM masih memerlukan pengujian beta.
