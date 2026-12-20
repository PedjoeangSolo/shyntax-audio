# 05 — Rencana Pengujian

## 1. Pengujian fungsional playback

Uji minimal:
- MP3, AAC, FLAC, WAV, OGG/Opus, ALAC, AIFF sesuai dukungan repository.
- Play, pause, seek, next/previous, queue, playlist.
- Gapless jika fitur tersebut memang sudah diimplementasikan.
- Background playback, notification, MediaSession, audio focus.
- Headphone unplug, USB DAC detach, Bluetooth connect/disconnect.
- Perubahan output ketika lagu sedang diputar.
- Pergantian format/sample rate antar lagu.

Catat hasil, perangkat, Android version, commit, dan log.

## 2. Test vectors DSP

### Gain
- Input silence, -60 dBFS, -20 dBFS, -1 dBFS.
- Gain 0 dB harus menjadi bypass netral dalam toleransi numerik.
- Gain positif dan negatif dibandingkan dengan nilai matematis.

### EQ / biquad
- Sine sweep pada sample rate yang didukung.
- Uji frequency, gain, Q, dan filter type.
- Periksa stabilitas koefisien.
- Uji perubahan parameter saat audio berjalan untuk memastikan tidak ada klik yang mengganggu.
- Uji stereo channel independence.

### Limiter
- Sine dan transient dekat full scale.
- Uji attack/release dan ceiling.
- Pastikan output tidak menghasilkan clipping melebihi toleransi yang ditetapkan.
- Ukur gain reduction dan latency.
- Uji inter-sample peak bila algoritma mengklaim menangani true peak.

### Resampler
- Konversi 44.1 -> 48 kHz, 48 -> 44.1 kHz, 96 -> 48 kHz, dan rasio lain.
- Sine sweep dan tone dekat Nyquist.
- Uji aliasing, passband ripple, stopband attenuation, dan continuity lintas buffer.
- Uji banyak ukuran buffer.
- Jangan reset state filter pada setiap buffer.

### Analyzer
- Peak dan RMS dibandingkan dengan hasil referensi.
- dBFS untuk silence dan full-scale.
- Definisi clipping didokumentasikan.
- FFT menggunakan window yang sesuai.
- UI update rate dibatasi dan tidak menghambat audio thread.

## 3. Pengujian native/JNI

- Library berhasil dimuat pada setiap ABI target.
- Handle create/destroy berulang tidak bocor.
- Buffer kosong, ukuran tidak valid, dan parameter invalid ditangani aman.
- Tidak ada crash ketika service dihentikan saat audio aktif.
- Fallback bekerja ketika library tidak ada atau gagal dimuat.
- Uji memory safety Rust dengan unit test dan tooling yang sesuai.
- Hindari exception JNI tak tertangani.

## 4. Pengujian output dan DAC

Perangkat uji sebaiknya mencakup:
- Speaker internal.
- Headphone kabel bila tersedia.
- Bluetooth A2DP/LE sesuai perangkat.
- Setidaknya dua USB DAC/chipset berbeda jika tersedia.
- Hub USB-C/power arrangement yang berbeda bila relevan.

Periksa:
- Attach/detach dan route changes.
- Audio tetap berjalan atau pulih dengan baik setelah route change.
- Sample rate yang dilaporkan API dibandingkan dengan alat ukur bila tersedia.
- Bit depth/format hanya dicatat bila dapat diverifikasi.
- Direct Mode menonaktifkan seluruh DSP tambahan yang dikendalikan aplikasi.
- Jangan menyatakan bit-perfect tanpa prosedur pembuktian yang disepakati.

## 5. Pengujian performa

Catat:
- CPU usage saat bypass, EQ, limiter, analyzer, dan semua DSP aktif.
- Heap/native memory dan alokasi per buffer.
- Battery drain selama sesi playback panjang.
- Audio underrun/dropout.
- Startup time dan waktu pergantian lagu.
- Latency tambahan akibat processor.
- Suhu perangkat pada sesi panjang.

Target numerik disepakati setelah pengukuran baseline pada perangkat referensi. Hindari menetapkan angka performa tanpa data perangkat.

## 6. Regression checklist fitur lama

- [ ] Scan/library musik
- [ ] File picker dan akses dokumen
- [ ] Metadata dan artwork
- [ ] Playlist dan queue
- [ ] Favorites
- [ ] Lyrics dan sinkronisasi
- [ ] Playback notification / MediaSession
- [ ] Background playback
- [ ] Graphic EQ/preset lama
- [ ] Bass boost/tone/efek lama
- [ ] Visualizer
- [ ] Playback speed/pitch jika tersedia
- [ ] Backup/restore
- [ ] Format audio yang sudah didukung
- [ ] Pengaturan output yang lama
- [ ] Update dari versi aplikasi sebelumnya

## 7. Template laporan bug

```text
Judul:
Commit:
Versi APK:
Perangkat:
Android:
Output device/DAC:
Format file:
Sample rate sumber:
Mode DSP:
Langkah reproduksi:
Hasil yang diharapkan:
Hasil aktual:
Logcat / crash trace:
Apakah terjadi pada Legacy / Native / Bypass:
```
