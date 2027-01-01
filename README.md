# SHYNTAX AUDIO — v2.0.0

Pemutar musik Android native dengan Kotlin, Jetpack Compose, AndroidX Media3, dan mesin DSP Rust melalui JNI. Tampilan **Black Ice Blue**: gelap, biru es, tidak warna-warni.

> **Rilis resmi 2.0.0** (pengembangan beta.12 digabungkan ke `main`). Lihat [rilis dan prarilis yang sudah diterbitkan](https://github.com/PedjoeangSolo/shyntax-audio/releases). APK uji memakai nama **SHYNTAX AUDIO (Uji)** dan paket `com.shyntax.audio.debug` sehingga bisa dipasang berdampingan dengan versi rilis. Pustaka dan preferensinya terpisah.

## Bit-Perfect USB di Android 14+

1. Lepas headphone dan turunkan volume fisik DAC. Suara bisa keluar dengan volume penuh.
2. Buka **Mesin Suara** atau **Pengaturan Output Audio**, lalu nyalakan **Bit-Perfect USB**. Pilih **Batal** untuk mempertahankan pengaturan saat ini atau **Jeda dan aktifkan** untuk melanjutkan.
3. Periksa status DAC sebelum menekan Putar. Status **Aktif** memerlukan konfirmasi Android untuk format yang sedang diputar. Dukungan bergantung pada perangkat dan driver USB.
4. Selama mode USB menyala, DSP memakai Bypass, resampler nonaktif, tempo 1× dan pitch 0. Kartu USB menampilkan pengaturan yang akan kembali saat mode dimatikan. Pengaturan tersebut tetap tersimpan walau aplikasi dimulai ulang.

Saat beralih dari beta.7, konfirmasi ulang diperlukan. Aplikasi memulihkan mode DSP lama jika masih tersimpan. Nilai tempo, pitch dan resampler yang sudah ditimpa beta.7 perlu diatur kembali satu kali. Mengimpor cadangan pengaturan output tidak mengaktifkan Bit-Perfect.

## Screenshot

Screenshot asli dari HP pengembang saat menjalankan **v2.0.0-beta.5** (label versi di gambar memang beta.5). Tampilan beta.6 sama, ditambah fitur Paket 1 Pro di bawah.

| Pustaka Musik | Equalizer 31 Band |
|---|---|
| ![Pustaka Musik beta.5: 275 lagu, kategori Semua Lagu/Album/Artis/Daftar Putar, Terakhir Diputar, mini player dan navigasi bawah](docs/screenshots/01-pustaka-musik-beta5.jpg) | ![Equalizer beta.5: kurva frekuensi Native Rust, preamp -4,0 dB, slider Graphic EQ 31 band](docs/screenshots/02-equalizer-31-band-beta5.jpg) |

| Mesin Suara — Native (Rust) | Diagnostik — Sumber (Berkas) |
|---|---|
| ![Mesin Suara beta.5: mode Legacy, Native (Rust) terpilih, dan Bypass](docs/screenshots/03-mesin-suara-native-rust-beta5.jpg) | ![Diagnostik beta.5: codec FLAC, sample rate sumber 44,1 kHz, 16-bit, asal metadata](docs/screenshots/04-diagnostik-sumber-beta5.jpg) |

| Diagnostik — Proses (di dalam aplikasi) |
|---|
| ![Diagnostik beta.5: mode aktif Native Rust DSP, PCM Float32, limiter -1 dBFS, tanpa fallback](docs/screenshots/05-diagnostik-proses-beta5.jpg) |

## Fitur

### Pemutar & pustaka
- Pustaka persisten: Semua Lagu, Album, Artis, Daftar Putar, Terakhir Diputar, favorit, pencarian dan pengurutan.
- Impor berkas lokal lewat Storage Access Framework dan pindai pustaka; pustaka tersimpan utuh termasuk metadata, folder, dan favorit.
- Metadata berlapis: tag tertanam (termasuk RIFF LIST INFO/ID3 dan sampul), tebakan nama berkas yang ditandai sebagai tebakan, MusicBrainz + Cover Art Archive (bisa dimatikan), dan edit manual yang selalu menang. Berkas lagu tidak pernah ditulis.
- Lirik tertanam dan impor LRC/TXT, dengan offset lirik.
- Antrean pulih sesudah aplikasi ditutup, sampul manual, ekspor diagnostik.
- Widget layar utama.
- Backup/restore ZIP untuk pengaturan, EQ, DSP, preset, dan preferensi. Berkas musik tidak ikut; izin URI mungkin perlu diberikan lagi di perangkat lain.

### Mesin suara (tiga mode)
- **Legacy** — EQ dan efek sesi bawaan Android dengan limiter dan resampler Kotlin PCM 16-bit.
- **Native (Rust)** — opt-in, bukan default. EQ biquad RBJ (grafis 31/10 band dan parametrik 5 filter), preamp, bass/treble, loudness, reverb, width/balance, crossfeed BS2B, mono, dither TPDF, limiter −1 dBFS, analyzer peak/RMS, dan resampler polyphase Kaiser windowed-sinc. Jalan di PCM 16-bit dan Float32, termasuk jalur float hi-res. Kegagalan native jatuh aman ke Kotlin tanpa menghentikan musik.
- **Bypass** — melewati EQ, efek DSP, dan limiter aplikasi.

### Paket 1 Pro (beta.6)
- Banding **A/B EQ** untuk membandingkan dua pengaturan secara langsung.
- **PEQ** parametrik 5 filter.
- **Profil EQ otomatis per output** (speaker, headset, Bluetooth, USB).
- Antrean pulih, sampul manual, ekspor diagnostik, dan widget layar utama.

### Visualizer
- Diberi makan PCM internal sebelum AudioTrack: **tanpa izin mikrofon**, aktif otomatis mengikuti pemutaran.
- Mode Milkdrop (projectM) dengan preset bawaan dan **impor preset `.milk`/`.zip` sendiri**, plus mode Avee (segment spectrum melingkar/lurus, partikel, sampul buram; gaya Avee Player Apache 2.0 ditulis ulang, tanpa izin mikrofon) dan mode lama Waveform, Spectrum, Circular, Oscilloscope, dan Particles.
- Tiga mode tampilan satu tombol: **Mati**, **Background** di belakang kontrol pemutar, dan **Fullscreen** sesudah 2 detik tanpa sentuhan tampilan pemutar menghilang perlahan.
- FPS 15/30/60 dan durasi preset bisa diatur.

### Diagnostik jujur
- Sumber berkas, proses di dalam aplikasi, dan rute output dilaporkan berjenjang bukti, termasuk keadaan ambigu (mis. Bluetooth + USB).
- Angka sumber adalah milik berkas, bukan bukti sinyal akhir di DAC.

## Batas yang jujur
- Bit-Perfect USB masih eksperimental. Konfirmasi mixer Android tidak membuktikan bit yang sampai ke DAC fisik. Jalur Float32 tidak menjamin ketepatan semua bit untuk sumber 32-bit.
- Deteksi perangkat USB hanya membuktikan Android mengekspos endpoint audio USB, bukan membuktikan sample rate yang sampai ke DAC.
- Tempo/pitch tidak berlaku di jalur Float32; diagnostik menyatakannya apa adanya.
- Preset Milkdrop bawaan berasal dari koleksi presets-cream-of-the-crop yang diasumsikan domain publik oleh pengelolanya, bukan izin tertulis per pembuat; atribusi dan jalur penghapusan ada di [docs/THIRD_PARTY.md](docs/THIRD_PARTY.md). Mesin projectM berlisensi LGPL-2.1 dan dibundel sebagai pustaka terpisah.
- Beta: belum terbukti di semua perangkat Android, baterai/panas visualizer dan DAC USB fisik masih perlu pengujian perangkat nyata.

## Format
Media3/Android menangani MP3, AAC/M4A, WAV, FLAC, Ogg Vorbis, Opus, dan ALAC lewat decoder FFmpeg, bergantung dukungan codec perangkat. AIFF/AIFF-C PCM ditangani extractor aplikasi. APE dan DSD tidak ditambahkan.

## Lisensi
Kode Shyntax Audio berlisensi **MIT**. Komponen pihak ketiga tetap tunduk pada lisensinya masing-masing, lihat [docs/THIRD_PARTY.md](docs/THIRD_PARTY.md).

## Build
Workflow **Build SHYNTAX AUDIO APK** dan **Release SHYNTAX AUDIO** memakai langkah native yang sama. Untuk build lokal di Linux, siapkan JDK 17, Gradle 8.9, Android SDK 35, CMake 3.22.1, Rustup, Git, Make, Python 3 dan NDK r28c. Tetapkan `ANDROID_HOME` ke direktori SDK. Jalankan dari akar repositori dengan Bash.

```bash
export NDK_PATH="$ANDROID_HOME/ndk/$(cat scripts/ndk-version.txt)"
export MEDIA3_SOURCE_DIR="$(mktemp -d)/androidx-media"
bash scripts/setup-media3-ffmpeg.sh
bash scripts/build-rust-dsp.sh
bash scripts/build-projectm.sh
gradle :app:testDebugUnitTest :app:assembleDebug
bash scripts/verify-native-in-apk.sh app/build/outputs/apk/debug/app-debug.apk
```

Gunakan direktori sementara baru untuk Media3 karena skrip menyiapkan ulang direktori tersebut. Verifikasi APK memeriksa pustaka wajib beserta alignment ZIP dan segmen ELF 16 KB untuk library 64-bit. Build rilis memerlukan kunci penandatanganan proyek.

## Berkontribusi
Baca [CONTRIBUTING.md](CONTRIBUTING.md), [Code of Conduct](CODE_OF_CONDUCT.md), dan [Security Policy](SECURITY.md). Laporkan bug atau usulkan fitur lewat [Issues](https://github.com/PedjoeangSolo/shyntax-audio/issues).

Repository: https://github.com/PedjoeangSolo/shyntax-audio
