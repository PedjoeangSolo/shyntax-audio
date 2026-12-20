# 01 — Ringkasan dan Keputusan Produk

## 1. Visi SHYNTAX AUDIO 2.0

Mengembangkan pemutar musik Android yang tetap mudah digunakan, tetapi memiliki jalur pemrosesan audio yang lebih terukur dan dapat dikembangkan. Fokus bukan sekadar menampilkan label Hi-Res, melainkan menyediakan DSP yang benar, status output yang jujur, serta kompatibilitas perangkat yang baik.

## 2. Sasaran

1. Meningkatkan kendali dan konsistensi pemrosesan audio melalui Rust Native DSP Engine.
2. Menyediakan parametric EQ dan graphic EQ 31 band dengan filter yang benar-benar diproses.
3. Meningkatkan limiter, headroom, resampler, dan analyzer.
4. Memperjelas status output: perangkat aktif, format sumber, format PCM internal, dan format output yang benar-benar diketahui.
5. Meningkatkan pengalaman UI/UX tanpa menghilangkan identitas visual SHYNTAX AUDIO.
6. Menjaga fitur yang sudah ada tetap berfungsi.

## 3. Keputusan arsitektur

| Bagian | Keputusan |
|---|---|
| UI | Tetap Kotlin + Jetpack Compose |
| Playback | Tetap Media3 ExoPlayer |
| Media session | Tetap Media3 MediaSession |
| Decoder | Pertahankan Media3 dan FFmpeg extension yang sudah digunakan |
| Audio processing | Tambahkan Rust melalui JNI di belakang `AudioProcessor` Media3 |
| Android device/output | Kotlin tetap mengelola lifecycle, device callback, audio focus, dan status route |
| Build Rust | Android NDK + Cargo/cargo-ndk, sesuai toolchain CI |
| Fallback | Pertahankan jalur legacy/bypass selama transisi |

## 4. Bukan sasaran tahap awal

- Menulis ulang seluruh aplikasi dalam Rust.
- Mengganti Media3 atau MediaSession.
- Membuat driver USB audio sendiri.
- Menjanjikan bit-perfect pada semua perangkat Android.
- Memaksa semua lagu di-upsample ke sample rate tinggi.
- Mengubah bitrate file sumber untuk mengklaim peningkatan kualitas.
- Menghapus fitur lama sebelum penggantiannya diuji.

## 5. Definisi istilah yang harus dipakai konsisten

- **Source format:** metadata file yang dibaca decoder/container.
- **Decoded PCM:** format sampel yang keluar dari decoder dan masuk ke audio pipeline.
- **DSP format:** format internal yang digunakan engine selama pemrosesan.
- **Output route:** endpoint yang dipilih/ditangani sistem Android.
- **Output format:** format yang benar-benar dapat diverifikasi pada jalur output. Jangan menyamakan ini dengan format file.
- **Bit-perfect:** jalur yang mempertahankan bit audio sesuai definisi pengujian; tidak boleh diklaim hanya karena file lossless atau DAC terdeteksi.
- **Direct Mode:** mode yang menonaktifkan DSP tambahan. Ini tidak otomatis berarti exclusive atau bit-perfect.

## 6. Prinsip kualitas

- Utamakan transparansi dan pengukuran dibanding label pemasaran.
- DSP harus memiliki bypass yang benar-benar netral.
- Hindari pemrosesan ganda antara efek Android dan Rust.
- Jangan melakukan alokasi heap, I/O, logging berat, atau JNI berulang per sampel pada jalur audio real-time.
- Setiap fitur audio baru harus memiliki test vector dan kriteria penerimaan.
