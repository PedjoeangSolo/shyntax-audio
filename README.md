# SHYNTAX AUDIO — v2.0.0-beta.6

Pemutar musik Android native dengan Kotlin, Jetpack Compose, AndroidX Media3, dan mesin DSP Rust melalui JNI. Tampilan **Black Ice Blue**: gelap, biru es, tidak warna-warni.

> **Status beta.** Rilis terbaru: [SHYNTAX AUDIO v2.0.0-beta.6 — Paket 1 Pro: A/B EQ, PEQ, Profil Output Otomatis & Widget](https://github.com/PedjoeangSolo/shyntax-audio/releases/tag/v2.0.0-beta.6) (prerelease). Semua rilis ada di [halaman Releases](https://github.com/PedjoeangSolo/shyntax-audio/releases).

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
- Mode Milkdrop (projectM) dengan preset bawaan dan **impor preset `.milk`/`.zip` sendiri**, plus mode lama Waveform, Spectrum, Circular, Oscilloscope, dan Particles.
- Tiga mode tampilan satu tombol: **Mati**, **Background** di belakang kontrol pemutar, dan **Fullscreen** sesudah 2 detik tanpa sentuhan tampilan pemutar menghilang perlahan.
- FPS 15/30/60 dan durasi preset bisa diatur.

### Diagnostik jujur
- Sumber berkas, proses di dalam aplikasi, dan rute output dilaporkan berjenjang bukti, termasuk keadaan ambigu (mis. Bluetooth + USB).
- Angka sumber adalah milik berkas, bukan bukti sinyal akhir di DAC.

## Batas yang jujur
- **Tidak ada klaim bit-perfect, Hi-Res output, atau exclusive USB.** Mixer Android tetap di jalur; EQ/DSP/tempo/pitch mengubah sinyal.
- Deteksi perangkat USB hanya membuktikan Android mengekspos endpoint audio USB, bukan membuktikan sample rate yang sampai ke DAC.
- Tempo/pitch tidak berlaku di jalur Float32; diagnostik menyatakannya apa adanya.
- Preset Milkdrop bawaan berasal dari koleksi presets-cream-of-the-crop yang diasumsikan domain publik oleh pengelolanya, bukan izin tertulis per pembuat; atribusi dan jalur penghapusan ada di [docs/THIRD_PARTY.md](docs/THIRD_PARTY.md). Mesin projectM berlisensi LGPL-2.1 dan dibundel sebagai pustaka terpisah.
- Beta: belum terbukti di semua perangkat Android, baterai/panas visualizer dan DAC USB fisik masih perlu pengujian perangkat nyata.

## Format
Media3/Android menangani MP3, AAC/M4A, WAV, FLAC, Ogg Vorbis, Opus, dan ALAC lewat decoder FFmpeg, bergantung dukungan codec perangkat. AIFF/AIFF-C PCM ditangani extractor aplikasi. APE dan DSD tidak ditambahkan.

## Lisensi
Kode Shyntax Audio berlisensi **MIT**. Komponen pihak ketiga tetap tunduk pada lisensinya masing-masing, lihat [docs/THIRD_PARTY.md](docs/THIRD_PARTY.md).

## Build
GitHub Actions workflow **Build SHYNTAX AUDIO APK**, atau lokal dengan JDK 17 dan Android SDK 35.

## Berkontribusi
Baca [CONTRIBUTING.md](CONTRIBUTING.md), [Code of Conduct](CODE_OF_CONDUCT.md), dan [Security Policy](SECURITY.md). Laporkan bug atau usulkan fitur lewat [Issues](https://github.com/PedjoeangSolo/shyntax-audio/issues).

Repository: https://github.com/PedjoeangSolo/shyntax-audio
