# Audit Tahap 0 — Kode Aktual SHYNTAX AUDIO 2.0

**Baseline:** PR #11, commit `90638e9` (`feature/2.0-rust-dsp`, identik dengan `ui/batch1-2-d2-tests`).  
**Versi aplikasi pada baseline:** `versionCode = 20`, `versionName = "1.6.0"`, `minSdk = 26`, `compileSdk = 35`, `targetSdk = 35`, AGP `8.7.3`, Kotlin `2.0.21`, Java/JVM target `17`, Compose BOM `2024.12.01`, Media3 source `1.5.1`.  
**Sumber kebenaran:** seluruh fakta di dokumen ini diverifikasi langsung dari kode sumber, konfigurasi Gradle, `AndroidManifest.xml`, workflow CI, dan test pada commit `90638e9`.

---

## 1. Diagram Playback & Processor Chain Aktual

```text
MediaItem (SAF URI / MediaStore URI / file URI)
       |
       v
DefaultMediaSourceFactory (PlaybackService.kt:44-47)
  - DefaultExtractorsFactory() + AiffExtractor()
       |
       v
ExoPlayer + DefaultRenderersFactory (PlaybackService.kt:23-41)
  - EXTENSION_RENDERER_MODE_ON (Media3 FFmpeg decoder; CI hanya build codec ALAC)
  - setEnableAudioFloatOutput(true)
       |
       v
DefaultAudioSink (Media3 1.5.1)
  +-- Internal pre-processors Media3:
  |     TrimmingAudioProcessor -> ChannelMappingAudioProcessor
  |     -> FloatResamplingAudioProcessor (bila float output aktif utk 24/32-bit)
  |        ATAU ToInt16PcmAudioProcessor (bila output PCM16)
  |
  +-- Custom AudioProcessors (PlaybackService.kt:39):
  |     [1] ShyntaxResamplerProcessor(context)
  |           - AKTIF hanya bila: encoding == PCM_16BIT
  |             && resampler_mode == "Manual"
  |             && resampler_rate > 0
  |             && resampler_rate != inputSampleRate
  |           - SELAIN ITU: onConfigure() -> NOT_SET (bypass total)
  |           - [TEMUAN] AudioAnalysisState.update() ada di dalam queueInput() sini!
  |     [2] ShyntaxLimiterProcessor(context)
  |           - AKTIF hanya bila: shyntax_dsp/limiter_enabled == true
  |             && encoding == PCM_16BIT
  |           - SELAIN ITU: onConfigure() -> NOT_SET (bypass total)
  |
  +-- Internal post-processors Media3 (DefaultAudioProcessorChain):
        SilenceSkippingAudioProcessor -> SonicAudioProcessor (speed/pitch)
       |
       v
Android AudioTrack (dengan audioSessionId -> ditulis ke shyntax_audio/audio_session_id)
       |
       v
Android AudioFlinger — Session AudioEffects (dikelola MainActivity, BUKAN PlaybackService!)
  - NativeEqEngine      -> android.media.audiofx.Equalizer (aktif jika eqEnabled && hasNonFlatEq())
  - NativeDspEngine     -> android.media.audiofx.{BassBoost, Virtualizer, LoudnessEnhancer,
                            EnvironmentalReverb / fallback PresetReverb}
                           (aktif jika hasActiveDsp())
  - AudioVisualizerEngine -> android.media.audiofx.Visualizer (opsional, butuh RECORD_AUDIO)
       |
       v
Android Audio Routing (Speaker / Wired / USB Audio / Bluetooth / HDMI)
```

---

## 2. Matriks Format PCM Aktual Tiap Processor & Extractor

| Komponen | File & Simbol | Input yang Diterima | Output yang Dikeluarkan | Perilaku Format Lain / Bypass |
|---|---|---|---|---|
| `AiffExtractor` | `AiffExtractor.kt:32` (`setUpTrack`, `transformSamples`) | AIFF/AIFF-C `NONE` (BE), `sowt` (LE) 8/16/24/32-bit; `ulaw`, `alaw` 8-bit | `AUDIO_RAW` (`PCM_8BIT` unsigned, `PCM_16BIT`, `PCM_24BIT`, `PCM_32BIT` LE) atau `AUDIO_MLAW`/`AUDIO_ALAW` | Kompresi AIFF-C lain (`IMA4`, `fl32`, `MACE`, dll.) melempar `ParserException` unsupported. |
| `DefaultRenderersFactory` | `PlaybackService.kt:23-31` | Semua track audio Media3 + FFmpeg ALAC | PCM sesuai decoder; `setEnableAudioFloatOutput(true)` memungkinkan jalur `PCM_FLOAT` untuk sumber 24/32-bit | Fallback aman ke PCM16 jika perangkat tidak mendukung float output. |
| `ShyntaxResamplerProcessor` | `ShyntaxResamplerProcessor.kt:50-164` (`onConfigure`, `queueInput`) | **Hanya `C.ENCODING_PCM_16BIT`** dan hanya saat `resampler_mode == "Manual"` dan `selectedRate > 0` dan `selectedRate != input.sampleRate` | `AudioFormat(selectedRate, channelCount, C.ENCODING_PCM_16BIT)` | `PCM_FLOAT`, `PCM_24BIT`, `PCM_32BIT`, `PCM_8BIT`, passthrough, serta mode `"Nonaktif"`/`"Otomatis"` atau rate sama -> `NOT_SET` (processor keluar dari chain, **`AudioAnalysisState` tidak pernah diperbarui**). |
| `ShyntaxLimiterProcessor` | `ShyntaxLimiterProcessor.kt:20-66` (`onConfigure`, `queueInput`) | **Hanya `C.ENCODING_PCM_16BIT`** saat `shyntax_dsp/limiter_enabled == true` pada waktu `onConfigure()` | Sama dengan `inputAudioFormat` (`PCM_16BIT`), linked-channel ceiling `-1 dBFS` (`0.8912509f`), release 50 ms | Jika `limiter_enabled == false` saat `onConfigure()`, atau encoding `PCM_FLOAT`/`PCM_24BIT`/`PCM_32BIT`/passthrough -> `NOT_SET` (bypass total). **Limiter tidak aktif pada lagu 24/32-bit yang masuk sebagai `PCM_FLOAT`!** |

Catatan tambahan pada `ShyntaxResamplerProcessor.kt`:
- Interpolasi `queueInput()` (baris 105-129) bersifat **stateless per buffer**: `sourcePosition` mulai ulang dari `0.0` di tiap buffer dan `safeFrame` di-clamp ke `[0, frameCount - 1]` tanpa history antar-buffer. Mode `"Cepat"` melakukan zero-order hold (`b`) tanpa anti-aliasing; variabel `fraction`, `a`, `c`, `d` (baris 108-117) dihitung tetapi tidak pernah dipakai.
- `AudioAnalysisState` (`ShyntaxResamplerProcessor.kt:24-43`) memakai Compose `mutableFloatStateOf`/`mutableLongStateOf` yang ditulis langsung dari audio thread ExoPlayer pada tiap callback `queueInput()`, sementara `MainActivity.kt:842` memanggil `AudioAnalysisState.reset()` dari main thread (potensi race pada `clippingSamples += clipped`).

---

## 3. Audit Pemanggil & Lifecycle `NativeDspEngine`, `NativeEqEngine`, dan `AudioVisualizerEngine`

### 3.1 Fakta Implementasi (Bukan JNI/Rust)
Meski bernama `Native*`, **tidak ada kode C/C++/Rust maupun JNI** di repository ini:
- `NativeDspEngine` (`NativeDspEngine.kt:27-157`): pembungkus Kotlin untuk `android.media.audiofx.BassBoost`, `Virtualizer`, `LoudnessEnhancer`, `EnvironmentalReverb`, dan fallback `PresetReverb`. Efek dibuat secara lazy hanya saat parameter non-nol/aktif, dan dilepas (`enabled = false`, `release()`) saat dimatikan.
- `NativeEqEngine` (`NativeEqEngine.kt:12-86`): pembungkus Kotlin untuk `android.media.audiofx.Equalizer`. Kurva UI 10-band, 31-band, maupun 5-band parametric (aproksimasi Gaussian log-frequency) **diinterpolasi ulang ke jumlah band hardware/AudioFlinger perangkat** (umumnya hanya 5 band pada Android). `preampDb` dan `trebleDb` (ramp logaritmik mulai 2 kHz) dijumlahkan lalu di-clamp ke `effect.bandLevelRange`.

### 3.2 Peta Pemanggil Lengkap
Hasil audit seluruh `app/src/main/java/`:
- `NativeEqEngine` **hanya** dipanggil di `MainActivity.kt`:
  - Deklarasi field: `MainActivity.kt:143` (`eqEngine`), `:145` (`attachedEqSessionId`).
  - Instansiasi & pembaruan: `MainActivity.kt:1049-1064` di dalam `syncAudioEffects()`.
  - Pelepasan: `MainActivity.kt:1009-1013` (`releaseEqEngine()`), dipanggil dari `syncAudioEffects()` saat nonaktif/flat/gagal, dan dari `MainActivity.onDestroy()` (`:1322`).
- `NativeDspEngine` **hanya** dipanggil di `MainActivity.kt`:
  - Deklarasi field: `MainActivity.kt:144` (`dspEngine`), `:146` (`attachedDspSessionId`).
  - Instansiasi & pembaruan: `MainActivity.kt:1033-1039` di dalam `syncAudioEffects()`.
  - Pelepasan: `MainActivity.kt:1015-1019` (`releaseDspEngine()`), dipanggil dari `syncAudioEffects()` saat semua DSP nonaktif/gagal, dan dari `MainActivity.onDestroy()` (`:1323`).
- `DspDialog` (`DspDialog.kt:16-70`): **kode mati (tidak dipanggil di mana pun)**; kontrol DSP sudah dipindahkan ke Tab 3 di `EqualizerDialog.kt:175-195` (`MainActivity.kt:1563-1571`).

### 3.3 Lifecycle Audio Session Effects & Celahnya
1. `PlaybackService.onCreate()` (`PlaybackService.kt:61-70`) menyimpan `player.audioSessionId` ke `SharedPreferences("shyntax_audio")` key `"audio_session_id"` (baik saat inisialisasi maupun via `AnalyticsListener.onAudioSessionIdChanged`).
2. `MainActivity.onCreate()` (`MainActivity.kt:253-258`) mendaftarkan `OnSharedPreferenceChangeListener` pada `"shyntax_audio"` -> memanggil `syncAudioEffects()`. `syncAudioEffects()` juga dipanggil setelah `MediaController` terhubung (`:286`), pada `Player.Listener.onIsPlayingChanged` (`:801`), dan setiap kali slider/toggle EQ/DSP berubah.
3. **Celah Lifecycle Kritis:**
   - **Kepemilikan ada di `MainActivity`, bukan `PlaybackService`:** saat `MainActivity` dihancurkan sistem atau ditutup pengguna sementara musik tetap berjalan di background (`PlaybackService`), `MainActivity.onDestroy()` (`:1322-1323`) melepas `eqEngine` dan `dspEngine`, sehingga seluruh EQ/DSP hilang saat background playback. Sebaliknya, jika playback dimulai dari MediaSession/Bluetooth tanpa membuka `MainActivity`, EQ/DSP tidak pernah terpasang.
   - **Stale `audio_session_id`:** `PlaybackService.onDestroy()` (`PlaybackService.kt:76-83`) tidak menghapus `audio_session_id` dari `shyntax_audio`, sehingga sesi lama bisa sempat terbaca saat `MainActivity` baru dibuka sebelum `PlaybackService` selesai membuat sesi baru.
   - **Efek `treble` memaksa `eqEnabled = true`:** `MainActivity.kt:389` menyalakan EQ jika `treble != 0` karena treble diimplementasikan di dalam `NativeEqEngine.applyTreble()`.
   - **`AudioVisualizerEngine` (`AudioVisualizerEngine.kt:13-83`, `MainActivity.kt:949-966`):** hanya dipegang `MainActivity`, butuh izin `RECORD_AUDIO`, dilepas di `onDestroy()`, dan **tidak re-attach** jika `audio_session_id` berubah saat visualizer aktif.
   - **Perilaku Bypass/Flat saat ini:** commit `3db75d0` sudah memastikan saat `eqEnabled == false` (atau semua gain/preamp/treble 0) dan semua DSP 0/off, `syncAudioEffects()` melepas semua efek Android sehingga tidak ada efek idle yang menurunkan volume.

---

## 4. Deteksi Output Audio & USB DAC

- **Callback perangkat:** `MainActivity.kt:259-268` mendaftarkan `AudioDeviceCallback` pada `AudioManager` (`onAudioDevicesAdded`, `onAudioDevicesRemoved`) yang memanggil `refreshAudioInfo()`, dan melepasnya pada `onDestroy()` (`:1315-1317`).
- **Daftar perangkat (`audioOutputs`):** `MainActivity.refreshAudioInfo()` (`:586-594`) memanggil `audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)` dan memetakan ke `AudioOutputInfo(name, type, isUsb)` dengan `isUsb = TYPE_USB_DEVICE || TYPE_USB_HEADSET`. Kemampuan perangkat (`sampleRates`, `encodings`, `channelCounts`) **belum dibaca** padahal tersedia di `AudioDeviceInfo` sejak API 26.
- **Label output aktif (`pickActiveOutputLabel`):** `MainActivity.kt:633-661` menggunakan **heuristik urutan statis** (Bluetooth -> Wired -> USB -> HDMI -> Line -> Speaker internal), **bukan** API routing aktual (`AudioManager.getAudioDevicesForAttributes()` di API 33+ atau `AudioTrack.getRoutedDevice()`). Jika Bluetooth dan USB DAC terhubung bersamaan, UI selalu menampilkan Bluetooth meskipun audio sebenarnya menuju USB DAC.
- **Metadata file (`AudioFileInfo`):** `MainActivity.refreshAudioInfo()` (`:599-626`) menggunakan `android.media.MediaExtractor`, **bukan** `Format` aktual dari ExoPlayer (`AnalyticsListener.onAudioInputFormatChanged`). Akibatnya, file AIFF (yang di-demux oleh `AiffExtractor`) atau ALAC (FFmpeg) dapat gagal dibaca metadatanya oleh `MediaExtractor` walaupun ExoPlayer memutarnya dengan normal.
- **Label UI "HI-RES":**
  - Header Now Playing (`MainActivity.kt:2116`) menampilkan `"NOW PLAYING  •  HI-RES"` secara statis untuk semua lagu (termasuk MP3 bitrate rendah). **Catatan penting regresi tes:** string persis `"NOW PLAYING  •  HI-RES"` dipakai sebagai selector di `EmptyLibraryTest.kt`, `LibraryBackNavigationTest.kt`, dan `LibraryBackInstrumentedTest.kt` — jangan diubah sepihak tanpa menyelaraskan tes.
  - Badge `"HI-RES"` pada kartu sumber (`MainActivity.kt:2221-2226`) aktif jika `sampleRate > 48000 || pcmEncoding in [4, 21, 22]` (berdasarkan sumber).
  - `HiResAudioDialog.kt:85` sudah jujur menyatakan bahwa sample rate keluaran aktual dan bit-perfect DAC belum diverifikasi.

---

## 5. Inventaris Lengkap SharedPreferences (DSP, Output, dan Lainnya)

| File Prefs | Key | Tipe & Default | Penulis | Pembaca Aktual | Status / Catatan Audit |
|---|---|---|---|---|---|
| `shyntax_output` | `resampler_mode` | String (`"Otomatis"` di UI / `"Nonaktif"` di processor) | `AudioOutputSettingsDialog.kt:37-50` | `ShyntaxResamplerProcessor.kt:56` | **Mismatch default** antara UI (`"Otomatis"`) dan processor (`"Nonaktif"`). Hanya dibaca saat `onConfigure()`. |
| `shyntax_output` | `resampler_rate` | Int (`48000`) | `AudioOutputSettingsDialog.kt:48` | `ShyntaxResamplerProcessor.kt:57` | Aktif hanya di mode `"Manual"` + PCM16. |
| `shyntax_output` | `resampler_quality` | String (`"Seimbang"`) | `AudioOutputSettingsDialog.kt:49` | `ShyntaxResamplerProcessor.kt:58` | `"Cepat"` / `"Seimbang"` / `"Tinggi"`. |
| `shyntax_output` | `sample_rate`, `sample_format`, `buffer`, `reconfigure`, `lyric_delay`, `dvc`, `headroom`, `no_eq`, `gapless` | String/Int/Bool | `AudioOutputSettingsDialog.kt:38-46` | **TIDAK ADA** | Hanya tersimpan sebagai preferensi UI; belum dihubungkan ke sink/player/lyrics (sudah diberi catatan di UI). |
| `shyntax_dsp` | `limiter_enabled` | Boolean (`false`) | `MainActivity.kt:386` | `MainActivity.kt:251`, `ShyntaxLimiterProcessor.kt:26,33` | Mengaktifkan limiter saat musik sedang berjalan tidak memicu `onConfigure()` sampai track/format berganti. |
| `shyntax_dsp` | `bass`, `treble`, `width`, `loudness` | Int (`0`) | `MainActivity.kt:390-393,423` | `MainActivity.kt:970-973` | Diterapkan oleh `NativeDspEngine` (dan `treble` oleh `NativeEqEngine`). |
| `shyntax_dsp` | `reverb_on`, `reverb_damp`, `reverb_filter`, `reverb_decay`, `reverb_predelay`, `reverb_predelay_mix`, `reverb_size`, `reverb_mix` | Bool / Float (`0f`) | `MainActivity.kt:397-402` | `MainActivity.kt:974-983` | Diterapkan oleh `NativeDspEngine.applyReverb()`. |
| `shyntax_eq` | `enabled`, `band_count`, `preamp`, `levels` | Bool/Int/Float/String | `MainActivity.kt:1072-1077,988` | `MainActivity.kt:984-990` | **Bug:** `loadAudioEffectSettings()` (`:986-988`) selalu menimpa `band_count = 31`. **Parameter Parametric EQ tidak pernah disimpan ke SharedPreferences.** |
| `shyntax_eq_custom_presets` | `<nama_preset>` | String (CSV 31 float) | `EqualizerDialog.kt:140` | `EqualizerDialog.kt:48-52` | **Tidak ikut ter-backup** di `AppBackupManager`. |
| `shyntax_audio` | `audio_session_id` | Int (`0`) | `PlaybackService.kt:63-70` | `MainActivity.kt:253,285,950,1027` | IPC informal antar Service & Activity. Tidak dibersihkan saat Service destroy. |
| `shyntax_playback` | `speed`, `pitch` | Float (`1f`), Int (`0`) | `MainActivity.kt:937-938` | `MainActivity.kt:274-276` | Diterapkan via Media3 `PlaybackParameters`. |
| `shyntax_playback_state` | `last_uri`, `last_position`, `was_playing` | String/Long/Bool | `MainActivity.kt:787-791` | `MainActivity.kt:887,899-911` | Resume playback terakhir. |
| `shyntax_visualizer` | `mode`, `fps`, `quality` | String/Int/Int | `MainActivity.kt:381-383` | `MainActivity.kt:270-273` | Pengaturan `VisualizerDialog` & `AudioVisualizerEngine`. |
| `shyntax_library` | `track_uris`, `recent_track_uris` | Set<String> / JSON | `MainActivity.kt:1247,1269` | `MainActivity.kt:1214,1252` | Daftar lagu dan 50 riwayat terakhir. |
| `shyntax_music_folder` | `tree_uri`, `scanned_tree_uri`, `scan_metadata_index`, `scanned_track_uris` | String / Set<String> | `MainActivity.kt:197,561-566` | `MainActivity.kt:199,478-490,502-505` | Cache pemindaian SAF folder. |
| `shyntax_playlists` | `data` | String (JSON) | `MainActivity.kt:1453-1454` | `MainActivity.kt:1434` | **Bug Backup:** tidak ada di `AppBackupManager.preferenceFiles` (`BackupDialog.kt:15-18`) padahal UI mengklaim backup mencakup playlist! |
| `shyntax_lyrics` | `<track_uri>` | String | `MainActivity.kt:230,726` | `MainActivity.kt:671` | Override lirik manual / hasil LRCLIB. |

Catatan backup (`BackupDialog.kt:15-18`): `AppBackupManager.preferenceFiles` hanya menyertakan `shyntax_library`, `shyntax_lyrics`, `shyntax_playback`, `shyntax_visualizer`, `shyntax_dsp`, `shyntax_eq`. Tiga file penting tidak ikut ter-backup: `shyntax_playlists`, `shyntax_output`, dan `shyntax_eq_custom_presets`.

---

## 6. Audit CI, Media3, FFmpeg, dan Signing

1. **Dependency Media3 Source (`settings.gradle.kts:10-14`, `app/build.gradle.kts:69-72`):**
   - `app/build.gradle.kts` bergantung langsung pada 4 modul source: `:media3-lib-exoplayer`, `:media3-lib-session`, `:media3-lib-ui`, `:media3-lib-decoder-ffmpeg`.
   - `settings.gradle.kts` hanya mendaftarkan modul-modul tersebut jika environment variable `MEDIA3_SOURCE_DIR` diset. Tanpa checkout Media3 1.5.1 + `MEDIA3_SOURCE_DIR`, konfigurasi Gradle pasti gagal.
   - Tidak ada Gradle Wrapper (`gradlew`) di repository; CI memasang Gradle `8.9` via `gradle/actions/setup-gradle@v4`.
2. **Workflow Build & Test (`.github/workflows/android.yml`):**
   - Trigger: `workflow_dispatch` dan `push` ke `["main", "ui/**"]` (belum mencakup `feature/**` atau `pull_request`).
   - Toolchain: `ubuntu-latest`, Temurin JDK `17`, Gradle `8.9`, Android SDK `platforms;android-35`, `build-tools;35.0.0`, `ndk;26.1.10909125`, `cmake;3.22.1`.
   - Checkout `androidx/media` tag `1.5.1` + patch `minSdkVersion 26` pada `libraries/decoder_ffmpeg/build.gradle` + checkout `FFmpeg/FFmpeg` `release/6.0` + build `build_ffmpeg.sh ... linux-x86_64 26 alac` (hanya codec `alac`). Sudah dilengkapi retry/timeout dan cache (`actions/cache` v4).
   - Signing: mendekode `ANDROID_KEYSTORE_BASE64` ke `$RUNNER_TEMP/shyntax-release.jks`, verifikasi alias dengan `keytool -list`, lalu menjalankan `gradle :app:testDebugUnitTest :app:assembleDebug :app:assembleRelease --stacktrace`.
3. **Workflow Release (`.github/workflows/release.yml`) — Ditemukan Drift:**
   - Tidak menambahkan patch `minSdkVersion 26` pada `decoder_ffmpeg/build.gradle` (berisiko simbol `stderr` tidak terselesaikan seperti catatan di `android.yml:100-108`).
   - Tidak memakai retry/cache untuk clone Media3 & FFmpeg.
   - Tidak menjalankan `:app:testDebugUnitTest` sebelum build release.
   - Fallback nama tag `workflow_dispatch` masih hardcoded ke `'v1.3.2'` (`release.yml:87-88`) padahal `versionName = "1.6.0"`.
4. **Signing (`app/build.gradle.kts:20-34`):**
   - `release` membaca `ANDROID_KEYSTORE_PATH` (fallback `app/release-keystore.jks`), `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`, `ANDROID_KEY_PASSWORD`. `isMinifyEnabled = false`.
5. **Manifest (`app/src/main/AndroidManifest.xml:1`):**
   - Terdapat karakter literal `\n` di baris 1 setelah tag pembuka `<manifest ...>\n    <uses-permission ...`.

---

## 7. Daftar Fitur Regresi Wajib Dipertahankan

Seluruh fitur yang terbukti ada di kode baseline `90638e9`:
1. **Perpustakaan & Pemindaian:** pemilihan folder SAF (`ACTION_OPEN_DOCUMENT_TREE`), pemindaian inkremental berbasis cache (`scan_metadata_index`), impor multi-file (`ACTION_OPEN_DOCUMENT`), state pustaka kosong + cold-start latch (kosong -> Pustaka, berisi -> Now Playing), navigasi Back bertingkat (`EmptyLibraryTest`, `LibraryBackNavigationTest`, `LibraryBackInstrumentedTest`).
2. **Kategori & Manajemen Pustaka:** Semua Lagu, Folder, Hirarki Folder, Album, Artis, Artis Album, Aliran, Tahun, Komposer, Daftar Putar (buat/tambah/keluarkan/putar/hapus), Favorit, Riwayat (maks 50), pencarian real-time, pengurutan.
3. **Playback & MediaSession:** background playback (`PlaybackService`), notifikasi/MediaSession, audio focus, becoming noisy, shuffle, repeat (OFF/ALL/ONE), seek, A-B repeat, sleep timer, persistensi & pemulihan posisi terakhir.
4. **Format Audio:** seluruh format standar Media3/Android, ALAC via FFmpeg decoder, serta AIFF/AIFF-C (8/16/24/32-bit PCM, mu-law, A-law) via `AiffExtractor`.
5. **Tempo & Pitch:** `PlaybackParameters` (`0.5x..2.0x`, `-12..+12` semitone) dengan persistensi.
6. **Equalizer & DSP:** Graphic EQ 10/31-band, Parametric 5-band, preamp, preset bawaan & custom preset, kurva respons frekuensi, Bass Boost, Treble, Stereo Width/Virtualizer, Loudness Enhancer, Parametric Reverb (`EnvironmentalReverb` + fallback `PresetReverb` + 5 preset), PCM16 Peak Limiter.
7. **Output & Analyzer:** `AudioOutputSettingsDialog`, `ShyntaxResamplerProcessor` (Nonaktif/Otomatis/Manual, Cepat/Seimbang/Tinggi), `HiResAudioDialog` (metadata file, daftar perangkat output + flag USB, Peak/RMS/clipping real-time), label output aktif di Now Playing.
8. **Visualizer:** `AudioVisualizerEngine` + `VisualizerDialog` (Waveform, Spectrum, Circular, Oscilloscope, Particles; 15/30/60 FPS; 32–128 bins; mode layar penuh).
9. **Lirik:** pembacaan tag embedded ID3v2 (`USLT`/`TXXX`) dan FLAC Vorbis (`LYRICS`) via `EmbeddedLyricsReader`, impor `.lrc`/`.txt`, pencarian online LRCLIB, tampilan layar penuh tersinkron dengan tap-to-seek dan tint sampul.
10. **Sampul Album:** embedded picture, file cover lokal (`cover.jpg`, dll.), fallback MusicBrainz/CoverArtArchive, LRU + disk cache 64 MB, toggle latar blur dinamis.
11. **Backup & Restore:** ekspor/impor ZIP via `AppBackupManager` + `BackupDialog`.

---

## 8. Daftar Isu Berprioritas (dengan Bukti Kode)

| Prioritas | ID | Isu | Bukti File & Simbol | Dampak |
|---|---|---|---|---|
| **P0** | AUD-01 | **Analyzer terikat di dalam `ShyntaxResamplerProcessor`** sehingga Peak/RMS/clipping tidak pernah diperbarui saat resampler nonaktif/otomatis, rate sama, atau input bukan `PCM_16BIT` (mis. `PCM_FLOAT` dari sumber 24/32-bit). | `ShyntaxResamplerProcessor.kt:59-64,79-91` (`onConfigure`, `queueInput`), `PlaybackService.kt:30,39` | Meter `HiResAudioDialog` macet di `-120.0 dBFS` / `0` pada hampir semua kondisi pemakaian normal. **Diselesaikan pada Tahap 1.** |
| **P0** | AUD-02 | **`AudioAnalysisState` diakses lintas thread tanpa sinkronisasi** (`clippingSamples += clipped` di audio thread vs `reset()` di main thread) dan memutasi Compose state per callback buffer. | `ShyntaxResamplerProcessor.kt:24-43` (`AudioAnalysisState`), `MainActivity.kt:842` | Potensi race condition counter clipping dan snapshot invalidation berlebih. **Dimitigasi pada Tahap 1** (sinkronisasi + pemisahan bersih). |
| **P0** | AUD-03 | **Lifecycle `NativeEqEngine` & `NativeDspEngine` terikat pada `MainActivity`, bukan `PlaybackService`.** | `MainActivity.kt`, `PlaybackService.kt`, `AudioEffectsController.kt` | **Diimplementasikan pada Tahap 1 (Bagian 2 — menunggu verifikasi CI/perangkat):** kepemilikan dipindah ke `AudioEffectsController` di `PlaybackService` + `AudioEffectsBridge` in-process; `MainActivity.onDestroy()` tidak lagi me-release efek. |
| **P1** | AUD-04 | **`ShyntaxLimiterProcessor` hanya menerima `PCM_16BIT` dan tidak aktif bila dinyalakan saat lagu sedang berjalan.** | `ShyntaxLimiterProcessor.kt`, `PlaybackService.kt:30` | **Diimplementasikan pada Tahap 1 (Bagian 2 — menunggu verifikasi CI/perangkat):** mendukung `PCM_FLOAT` & `PCM_16BIT`, tetap aktif di `onConfigure()` dengan bypass bit-exact saat nonaktif agar toggle mid-stream langsung berefek, proteksi `NaN`/`Infinity`, dan little-endian eksplisit. |
| **P1** | AUD-05 | **Resampler PCM16 stateless antar-buffer + mode "Cepat" tanpa anti-aliasing.** | `ShyntaxResamplerProcessor.kt:99-132` (`queueInput`, `sincInterpolate`) | Diskontinuitas fase/klik di batas buffer dan aliasing pada downsampling; dead variables `fraction, a, c, d`. |
| **P1** | AUD-06 | **Drift `.github/workflows/release.yml` vs `android.yml`.** | `.github/workflows/release.yml:52-63,69-88` | Release workflow tidak patch `minSdkVersion 26` pada `decoder_ffmpeg`, tidak menjalankan unit test, dan fallback tag masih `v1.3.2`. |
| **P1** | AUD-07 | **Deteksi rute output aktif adalah heuristik, bukan API routing aktual; metadata file memakai `MediaExtractor` Android.** | `MainActivity.kt:583-661` (`refreshAudioInfo`, `pickActiveOutputLabel`) | Salah menampilkan rute saat Bluetooth + USB DAC terhubung bersamaan; info file AIFF/ALAC dapat gagal terbaca meski ExoPlayer memutarnya; kemampuan `AudioDeviceInfo` (`sampleRates`/`encodings`) belum ditampilkan. |
| **P2** | AUD-08 | **Parametric EQ tidak dipersistensikan & `eqBandCount` selalu di-overwrite ke `31` saat startup.** | `AudioEffectsController.kt` (`AudioEffectSettingsStore`), `MainActivity.kt`, `EqualizerDialog.kt` | **Diimplementasikan pada Tahap 1 (Bagian 2 — menunggu verifikasi CI/perangkat):** parameter parametric EQ kini dipersistensikan di `shyntax_eq` dan `band_count` tersimpan (10/31, default 31) tidak lagi ditimpa saat startup agar konsisten antara `PlaybackService` dan UI. |
| **P2** | AUD-09 | **Backup ZIP melewatkan `shyntax_playlists`, `shyntax_output`, dan `shyntax_eq_custom_presets`.** | `BackupDialog.kt:15-18` (`AppBackupManager.preferenceFiles`) | Inkonsistensi dengan deskripsi UI backup yang menyebut playlist ikut disimpan. |
| **P2** | AUD-10 | **Default `resampler_mode` berbeda antara UI (`"Otomatis"`) dan processor (`"Nonaktif"`), serta banyak preferensi output belum terhubung.** | `AudioOutputSettingsDialog.kt:33`, `ShyntaxResamplerProcessor.kt:56` | Perilaku awal membingungkan meski keduanya sama-sama bypass; perlu pemisahan jelas antara status aktual vs preferensi. |
| **P2** | AUD-11 | **Stale `audio_session_id` dan `AudioVisualizerEngine` tidak re-attach saat sesi berganti.** | `PlaybackService.kt`, `AudioEffectsController.kt`, `MainActivity.kt:949-966` | **Sebagian diimplementasikan pada Tahap 1 (Bagian 2 — menunggu verifikasi CI):** EQ/DSP kini membaca session ID langsung dari ExoPlayer dan `PlaybackService.onDestroy()` menolkan `shyntax_audio/audio_session_id` ke `0`. Re-attach live `AudioVisualizerEngine` saat sesi berganti masih ditunda ke tugas terpisah. |
| **P3** | AUD-12 | **Kode mati `DspDialog.kt` & literal `\n` di baris 1 `AndroidManifest.xml`.** | `DspDialog.kt:16-70`, `AndroidManifest.xml:1` | Kebersihan kode (jangan dihapus sebelum disepakati / aman). |
