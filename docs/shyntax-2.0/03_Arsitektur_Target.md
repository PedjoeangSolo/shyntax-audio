# 03 — Arsitektur Target Kotlin + Rust

## 1. Gambaran besar

```text
Jetpack Compose UI
       |
       v
Kotlin App / ViewModel / Settings
       |
       v
Media3 ExoPlayer + MediaSessionService
       |
       v
Media3 Decoder (termasuk FFmpeg extension)
       |
       v
PCM AudioProcessor chain
       |
       +--> Meter/Analyzer processor (opsional)
       |
       +--> RustDspAudioProcessor
       |       |
       |       v
       |   Kotlin JNI Bridge
       |       |
       |       v
       |   Rust DSP shared library (.so)
       |       - EQ / biquad
       |       - tone / stereo
       |       - limiter
       |       - resampler (fase berikutnya)
       |       - analyzer
       |
       v
Media3 AudioSink / Android AudioTrack
       |
       v
Android audio routing
       |
       +--> speaker / wired
       +--> USB DAC
       +--> Bluetooth
       +--> perangkat lain yang didukung
```

## 2. Batas tanggung jawab

### Kotlin
- UI Compose dan navigasi.
- Library, playlist, metadata, lyrics, favorites, backup.
- Media3 player, MediaSession, audio focus, lifecycle.
- Deteksi dan pemantauan audio device.
- Penyimpanan konfigurasi/preset.
- Mengatur lifecycle engine dan mengirim parameter DSP.
- Menampilkan status sumber, PCM, route, dan status output yang tersedia.

### Rust
- Pemrosesan sampel PCM.
- Filter biquad dan parametric EQ.
- Graphic EQ 31 band.
- Limiter dan pengelolaan headroom.
- Tone shaping dan stereo processing.
- Resampler berkualitas tinggi pada tahap lanjutan.
- Metering dan FFT bila disepakati.

### Media3/Android
- Demuxing/decoding sesuai konfigurasi.
- Audio sink dan output path.
- Audio routing dan kompatibilitas perangkat sesuai API/driver Android.

## 3. Kontrak JNI yang disarankan

Desain awal (nama fungsi dapat berubah setelah prototipe):

```kotlin
external fun nativeCreate(sampleRate: Int, channels: Int): Long
external fun nativeProcess(handle: Long, pcm: FloatArray, frames: Int): Int
external fun nativeSetEq(handle: Long, bands: FloatArray, preampDb: Float): Int
external fun nativeSetLimiter(handle: Long, enabled: Boolean, ceilingDb: Float): Int
external fun nativeReset(handle: Long): Int
external fun nativeDestroy(handle: Long)
```

Catatan penting:
- Ini ilustrasi kontrak, bukan kode produksi.
- Hindari satu JNI call per sampel. Satu panggilan harus memproses satu blok buffer.
- Perhatikan copy `FloatArray` dari/ke JNI. Untuk target performa lebih tinggi, evaluasi direct ByteBuffer atau mekanisme buffer native yang aman.
- Jangan mengubah buffer yang sedang digunakan thread lain.
- Handle harus divalidasi dan tidak boleh digunakan setelah `nativeDestroy`.
- Tetapkan aturan sinkronisasi parameter agar update UI tidak memblokir audio thread.
- JNI tidak boleh melempar exception tak tertangani ke audio callback.

## 4. Desain DSP

### Format internal
Rekomendasi awal: Float32 interleaved untuk pemrosesan, dengan konversi hanya jika perlu. Pastikan format yang diterima `AudioProcessor` dan konfigurasi sink benar-benar cocok.

### EQ
- Biquad filter dengan koefisien stabil.
- Parametric bands: frequency, gain dB, Q, filter type.
- Graphic EQ 31 band menjadi preset frekuensi yang mengendalikan filter aktual.
- Preamp/headroom untuk mengurangi risiko clipping.
- Parameter dihaluskan (ramp/smoothing) agar tidak menimbulkan klik saat slider bergerak.

### Limiter
- Ceiling configurable.
- Attack/release yang terukur.
- Lookahead hanya jika desain buffering dan latency mendukung.
- Gain reduction meter untuk UI.
- Uji transien dan sinyal inter-sample bila memungkinkan.

### Resampler
- Pisahkan sebagai modul dari EQ/limiter.
- Gunakan low-pass anti-aliasing yang sesuai dengan rasio konversi.
- State filter harus berlanjut lintas buffer.
- Jangan reset state pada setiap callback.
- Uji konversi naik dan turun, termasuk rasio non-integer.

### Analyzer
- Tentukan titik pengukuran: pre-DSP, post-DSP, atau keduanya.
- Peak/RMS dalam dBFS.
- Clipping sample counter dengan definisi yang jelas.
- FFT windowing dan smoothing yang terdokumentasi.
- Publish ke UI pada laju terbatas; jangan update Compose setiap audio callback.

## 5. Urutan processor

Urutan awal untuk diuji:

```text
Decoder PCM
  -> Input format normalization (jika diperlukan)
  -> Pre-DSP meter (opsional)
  -> Rust EQ / tone / stereo
  -> Rust limiter
  -> Post-DSP meter (opsional)
  -> Output conversion/resampling bila diperlukan
  -> AudioSink
```

Urutan final harus diputuskan setelah memeriksa kebutuhan resampling Media3, format output yang diminta sink, dan perilaku audio processor chain. Jangan menempatkan resampler secara sembarang.

## 6. Mode aplikasi

- **Legacy:** jalur pemrosesan lama, untuk fallback dan perbandingan.
- **Native DSP:** Rust engine aktif.
- **Direct/Bypass:** semua efek tambahan SHYNTAX dinonaktifkan.
- **Safe fallback:** bila native library gagal dimuat, playback tetap berjalan melalui jalur legacy/bypass dan UI memberi status yang jelas.

Pastikan efek Android Equalizer/BassBoost/Virtualizer tidak aktif bersamaan dengan modul Rust yang menggantikan fungsi sama.

## 7. Struktur repository yang diusulkan

```text
app/
  src/main/java/com/shyntax/audio/
    RustDspBridge.kt
    RustDspAudioProcessor.kt
    DspEngineController.kt
    AudioOutputRepository.kt
    AudioDiagnosticsRepository.kt
rust-dsp/
  Cargo.toml
  src/
    lib.rs
    engine.rs
    params.rs
    equalizer.rs
    biquad.rs
    limiter.rs
    resampler.rs
    analyzer.rs
    tests/
```

Jangan memindahkan kelas lama sekaligus. Tambahkan integrasi baru secara berdampingan, lalu hapus jalur lama hanya setelah semua pengujian dan persetujuan tim.
