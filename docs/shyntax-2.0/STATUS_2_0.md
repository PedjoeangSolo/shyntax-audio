# Status Pengembangan SHYNTAX AUDIO 2.0

**Terakhir diperbarui:** Tahap 1 Lanjutan (`AUD-03`, `AUD-04`, perbaikan terkait `AUD-08` & `AUD-11`)  
**Branch kerja:** `feature/2.0-rust-dsp`  
**Baseline sesi ini:** commit `8c78486` (`feat(2.0): pisahkan analyzer PCM dari resampler + audit tahap 0`), CI run `#217` hijau (26 tes PASSED, APK debug + release terbentuk).

---

## 1. Ringkasan Status per Tahap

| Tahap | Fokus | Status | Catatan |
|---|---|---|---|
| **Tahap 0** | Audit kode aktual, processor chain, lifecycle efek, SharedPreferences, CI/Media3/FFmpeg/signing, isu prioritas | **Selesai** | Didokumentasikan di `docs/shyntax-2.0/AUDIT_TAHAP_0.md`. |
| **Tahap 1 (Bagian 1)** | Pemisahan analyzer/meter PCM (`AUD-01`, `AUD-02`) + unit test | **Selesai & terverifikasi CI (#217)** | Commit `8c78486` (26 tes PASSED). |
| **Tahap 1 (Bagian 2)** | Kepemilikan EQ/DSP di `PlaybackService` (`AUD-03`, bagian `AUD-08`/`AUD-11`) + Limiter `PCM_FLOAT` & toggle live (`AUD-04`) | **Diimplementasikan (belum terverifikasi build/CI di mesin ini)** | Kode & unit test baru selesai ditulis; ada 1 tabrakan asumsi pada tes lama `ShyntaxAnalyzerProcessorTest.kt:97-98` yang sengaja dibiarkan untuk keputusan pengawas. |
| **Tahap 2** | Prototipe crate `rust-dsp` + JNI bridge + build `.so` (`arm64-v8a`) + safe fallback | **Belum mulai** | Menunggu verifikasi Tahap 1 Bagian 2 di CI/perangkat. |

---

## 2. Desain & Keputusan Teknis Sesi Ini

### 2.1 Lifecycle EQ/DSP Berbasis `PlaybackService` (`AUD-03`, `AUD-08`, sebagian `AUD-11`)
- **Pemilik baru (`AudioEffectsController.kt`):**
  - `AudioEffectSettings`: snapshot immutable seluruh pengaturan DSP (bass, treble, width, loudness, `ReverbSettings`) dan EQ (enabled, `bandCount`, preamp, 31-band levels, serta parameter 5-band parametric: `eqParametricActive`, `parametricFrequencies`, `parametricGains`, `parametricQs`), lengkap dengan `hasActiveDsp()`, `hasNonFlatEq()`, dan `normalized()`.
  - `AudioEffectSettingsStore`: satu sumber kebenaran baca/tulis `SharedPreferences` (`shyntax_dsp`, `shyntax_eq`, dan `shyntax_audio/audio_session_id`). Menjaga seluruh key lama tetap kompatibel (termasuk tidak menimpa `shyntax_dsp/limiter_enabled` saat menyimpan DSP).
  - `AudioEffectsController`: pemilik seumur `PlaybackService` untuk `NativeEqEngine` dan `NativeDspEngine` melalui handle internal (`EqEffectHandle`/`DspEffectHandle`) dan factory yang bisa diganti fake saat unit test tanpa framework Android audiofx (`NativeEqEngine.kt` dan `NativeDspEngine.kt` tidak perlu diubah).
  - `AudioEffectsBridge`: jembatan in-process sinkron (karena `MainActivity` dan `PlaybackService` berjalan di proses yang sama) sehingga setiap perubahan slider/toggle dari UI langsung mencapai engine yang sedang hidup tanpa menunggu baca ulang `SharedPreferences`. Detach memeriksa identitas referensi (`===`) agar service lama yang sedang dihancurkan tidak melepas service baru.
- **Alur lifecycle:**
  1. `PlaybackService.onCreate()` memuat `AudioEffectSettingsStore.load(this)`, membuat `AudioEffectsController`, mendaftarkannya ke `AudioEffectsBridge`, lalu menyalurkan `player.audioSessionId` (jika `> 0`) dan setiap `AnalyticsListener.onAudioSessionIdChanged` langsung dari ExoPlayer ke `effects.updateSession(...)` (bukan membaca `audio_session_id` basi dari `SharedPreferences`). Playback dari MediaSession/Bluetooth tanpa Activity langsung memasang EQ/DSP tersimpan.
  2. `MainActivity` tidak lagi memegang `NativeEqEngine`/`NativeDspEngine` maupun `OnSharedPreferenceChangeListener` untuk `audio_session_id`. Saat UI mengubah pengaturan, `MainActivity` menyimpan ke `SharedPreferences` lalu memanggil `AudioEffectsBridge.dispatchSettings(snapshot)`. `MainActivity.onDestroy()` tidak lagi me-release efek audio, sehingga EQ/DSP tetap hidup selama background playback.
  3. **Plain path & anti double-attach:** Engine hanya dibuat saat `sessionId > 0` dan ada efek aktif/non-flat. Sinkronisasi berulang pada session yang sama (mis. geser slider) memakai ulang instance engine yang hidup. Saat session berganti, engine lama di-release tepat sekali sebelum engine baru menempel ke session baru dengan pengaturan terakhir. Saat semua mati/nol/flat, engine di-release penuh.
  4. **Penanganan kegagalan (fail-closed tanpa lockout permanen):** Berbeda dari `MainActivity` lama yang memaksa `eqEnabled = false` saat `NativeEqEngine` gagal dibuat (mengunci EQ mati permanen), `AudioEffectsController` kini me-release handle yang gagal (fail-closed, playback tetap berjalan tanpa efek) **tanpa** menonaktifkan `settings.eqEnabled`. Dengan demikian kegagalan sesaat AudioFlinger dapat dicoba ulang secara otomatis pada sinkronisasi/perubahan sesi berikutnya.
  5. **`PlaybackService.onDestroy()`:** Melepas registrasi di `AudioEffectsBridge`, memanggil `effects.release()` tepat sekali (idempoten, dan memblokir attach susulan setelah service mati) sebelum `player.release()`, lalu menolkan `shyntax_audio/audio_session_id` ke `0` agar pembaca lain tidak menempel ke sesi mati (sebagian `AUD-11`).
- **Keputusan `AUD-08` (Parametric EQ & `band_count` saat startup):**
  - Parameter parametric EQ (`parametric_active`, `parametric_frequencies`, `parametric_gains`, `parametric_qs`) kini dipersistensikan di `shyntax_eq` (sehingga otomatis ikut ter-backup oleh `AppBackupManager` dan dapat dipulihkan `PlaybackService` tanpa Activity, serta ditampilkan kembali saat `EqualizerDialog` dibuka).
  - **Alasan perubahan perilaku `band_count=31` saat startup:** `MainActivity.loadAudioEffectSettings()` sebelumnya selalu menimpa `band_count = 31` di `SharedPreferences` setiap Activity dibuat. Dalam arsitektur kepemilikan `PlaybackService`, menimpa `band_count` saat membuka Activity akan diam-diam mengubah suara dari 10-band menjadi 31-band saat musik sedang berjalan. Karena itu `AudioEffectSettingsStore.load()` kini mempertahankan nilai tersimpan (`10` atau `31`), dan tetap memakai default `31` bila key belum ada/tidak valid.
- **Alasan `AudioVisualizerEngine` tidak diubah (sisa `AUD-11`):**
  - Pembersihan `audio_session_id` ke `0` saat `PlaybackService.onDestroy()` sudah melindungi visualizer dari menempel ke sesi mati. Namun re-attach otomatis `AudioVisualizerEngine` saat sesi berganti di tengah playback membutuhkan pelacakan status aktif/berhenti, status izin `RECORD_AUDIO`, dan visibilitas dialog agar tidak diam-diam memulai perekaman audio setelah pengguna menekan jeda/tutup. Perubahan itu melebihi perubahan kecil yang aman, sehingga sengaja ditinggalkan untuk tugas terpisah.

### 2.2 Limiter Float32 + Toggle di Tengah Aliran (`AUD-04`)
- **Kenapa `onConfigure` selalu menerima `PCM_16BIT` dan `PCM_FLOAT` tanpa melihat saklar:**
  - Di Media3 (`DefaultAudioSink` / `AudioProcessingPipeline`), `configure()` dan `isActive()` hanya dievaluasi saat pipeline audio dikonfigurasi ulang (pergantian track/format), bukan per buffer. Jika `onConfigure()` mengembalikan `NOT_SET` saat saklar mati, processor dikeluarkan dari `activeAudioProcessors` sehingga menyalakan saklar saat lagu berjalan tidak pernah memanggil `queueInput()`.
  - Dengan menerima `C.ENCODING_PCM_16BIT` dan `C.ENCODING_PCM_FLOAT` (selama `sampleRate > 0 && channelCount > 0`) di `onConfigure()` tanpa melihat saklar, processor tetap berada di chain (`isActive() == true`). Setiap `queueInput()` membaca `shyntax_dsp/limiter_enabled`: saat nonaktif, `limiterGain` di-reset ke `1f` dan byte disalin mentah (`replaceOutputBuffer(remaining)` + `output.put(inputBuffer)`) sehingga **bit-exact** untuk PCM16 maupun Float32 (termasuk bit payload `NaN` saat bypass). Format encoded passthrough dan PCM lain (`PCM_8BIT`, `PCM_24BIT`, `PCM_32BIT`) tetap mengembalikan `NOT_SET`.
- **Kesetaraan algoritma & keamanan sampel:**
  - Ambang tetap `-1 dBFS` (`0.8912509f`), linked-channel per frame, release 50 ms (`exp(-1.0 / (sampleRate * 0.050))`), dengan pembaruan gain `min(targetGain, 1f - (1f - limiterGain) * release)` untuk mencegah osilasi 1-sampel pada puncak konstan.
  - Saat aktif dari gain penuh (`limiterGain >= 1f`), sampel finite di bawah ambang disalin tanpa perubahan. Sampel di atas ambang dibatasi ke ambang dan dikunci di `[-THRESHOLD, THRESHOLD]` untuk mencegah overshoot 1-ULP Float32.
  - Sampel non-finite pada Float32 saat aktif: `NaN` tidak dimasukkan ke `framePeak` dan dikeluarkan sebagai `0f`; `+Infinity`/`-Infinity` tidak meracuni `limiterGain` dan dikeluarkan sebagai `±THRESHOLD`.
  - Buffer kosong diabaikan aman; slice dengan `position > 0` dibaca dari `inputBuffer.position()` hingga `limit()`; byte sisa yang bukan kelipatan ukuran sampel disalin verbatim ke output agar tidak membuang data diam-diam.
- **Penyelarasan Byte Order:**
  - `ShyntaxLimiterProcessor` kini membaca dan menulis byte **little-endian eksplisit** langsung pada `ByteBuffer` (sama seperti `ShyntaxAnalyzerProcessor`, tanpa alokasi view `duplicate().asShortBuffer()`/`asFloatBuffer()`). Alasannya: buffer PCM Media3/Android selalu little-endian, rantai processor berurutan `resampler -> limiter -> analyzer` sehingga keduanya konsisten dan deterministik lintas arsitektur JVM tanpa alokasi per buffer/per sampel.

---

## 3. Daftar File yang Berubah

### Produksi
1. **Baru:** `app/src/main/java/com/shyntax/audio/AudioEffectsController.kt` — `AudioEffectSettings`, `AudioEffectSettingsStore`, `AudioEffectsController`, `AudioEffectsBridge`, serta adapter handle internal ke `NativeEqEngine`/`NativeDspEngine`.
2. **Diubah:** `app/src/main/java/com/shyntax/audio/PlaybackService.kt` — memuat pengaturan & memiliki `AudioEffectsController` seumur service, menerima session ID langsung dari ExoPlayer, dan me-release efek serta menolkan `audio_session_id` pada `onDestroy()`.
3. **Diubah:** `app/src/main/java/com/shyntax/audio/MainActivity.kt` — menghapus kepemilikan `NativeEqEngine`/`NativeDspEngine` dan listener `shyntax_audio`, menyalurkan perubahan UI via `AudioEffectSettingsStore` + `AudioEffectsBridge`, serta tidak me-release efek audio pada `onDestroy()`.
4. **Diubah:** `app/src/main/java/com/shyntax/audio/EqualizerDialog.kt` — menambahkan parameter opsional ber-default (`parametricFrequencies`, `parametricGains`, `parametricQs`) agar tab Parametric menampilkan nilai tersimpan.
5. **Diubah:** `app/src/main/java/com/shyntax/audio/ShyntaxLimiterProcessor.kt` — dukungan `PCM_FLOAT` + `PCM_16BIT`, toggle live di tengah aliran, bypass bit-exact, proteksi `NaN`/`Infinity`, penanganan slice/empty/trailing bytes, dan little-endian eksplisit.

### Unit Test Baru (tes lama tidak disentuh)
6. **Baru:** `app/src/test/java/com/shyntax/audio/ShyntaxLimiterProcessorTest.kt` — Float32 below/above threshold, linked-channel, `NaN`/`Infinity`, bypass bit-exact PCM16 & Float32 (`isActive() == true`), toggle mid-stream tanpa `configure()` ulang, empty/slice/trailing bytes, dan integrasi chain `limiter -> analyzer`.
7. **Baru:** `app/src/test/java/com/shyntax/audio/AudioEffectsControllerTest.kt` — tes pure JVM (tanpa framework Android) untuk attach saat session tersedia, anti double-attach, pergantian session release tepat sekali, plain path, idempotent `release()`, fail-closed tanpa lockout permanen, dan `AudioEffectsBridge`.
8. **Baru:** `app/src/test/java/com/shyntax/audio/AudioEffectSettingsStoreTest.kt` — round-trip persistensi Graphic EQ, 10/31-band, Parametric EQ, DSP, Reverb, isolasi key `limiter_enabled`, dan penulisan/pembersihan `audio_session_id`.

### Dokumentasi
9. **Diubah:** `docs/shyntax-2.0/STATUS_2_0.md` dan `docs/shyntax-2.0/AUDIT_TAHAP_0.md`.

---

## 4. Tabrakan dengan Tes Lama (Dibiarkan untuk Keputusan Pengawas)

Perubahan `AUD-04` (limiter tetap aktif di `onConfigure()` meski saklar mati agar toggle di tengah aliran bekerja) bertabrakan dengan 2 baris di tes lama **`app/src/test/java/com/shyntax/audio/ShyntaxAnalyzerProcessorTest.kt`**:
- **Baris 97:** `assertEquals(AudioProcessor.AudioFormat.NOT_SET, limiter.configure(format))`
- **Baris 98:** `assertFalse(limiter.isActive())`

File tersebut **tidak diubah** sesuai aturan sesi ini. Sebelum CI hijau penuh, pengawas perlu memutuskan penyesuaian minimal pada dua baris tersebut (mis. mengubahnya menjadi `assertEquals(format, limiter.configure(format))` + `assertTrue(limiter.isActive())`, serta opsional melewatkan `input` ke `limiter` terlebih dulu untuk menegaskan bypass netral dalam rantai).

---

## 5. Bukti Tes & Hal yang Belum Terverifikasi

**Status verifikasi di mesin lokal ini: TIDAK DAPAT DIJALANKAN (tidak ada JDK / Android SDK / Gradle / `MEDIA3_SOURCE_DIR`).**

Belum terverifikasi hingga CI berjalan (dan penyesuaian `ShyntaxAnalyzerProcessorTest.kt:97-98` disetujui pengawas):
- Kompilasi Kotlin/AGP terhadap Media3 `1.5.1` (`:app:compileDebugKotlin`, `:app:assembleDebug`, `:app:assembleRelease`).
- Eksekusi seluruh unit test (`gradle :app:testDebugUnitTest`), termasuk 3 suite tes baru dan 2 suite UI lama (`EmptyLibraryTest`, `LibraryBackNavigationTest`).
- Uji perangkat nyata:
  - EQ/DSP tetap aktif setelah `MainActivity` ditutup/di-swipe selama background playback.
  - Resume playback dari kontrol Bluetooth/notifikasi saat Activity belum pernah dibuka langsung menerapkan EQ (termasuk parametric) & DSP tersimpan.
  - Perubahan slider EQ/DSP terasa seketika tanpa glitch atau efek ganda.
  - Toggle Limiter ON/OFF di tengah lagu 16-bit maupun 24/32-bit (`PCM_FLOAT`) langsung berefek tanpa pindah track, dan Peak/RMS di `HiResAudioDialog` memantulkan hasil pasca-limiter.

---

## 6. Risiko Teridentifikasi

| Risiko | Dampak | Mitigasi |
|---|---|---|
| Tabrakan `ShyntaxAnalyzerProcessorTest.kt:97-98` | CI run pertama akan gagal pada 1 tes lama hingga pengawas menyetujui penyesuaian 2 baris tersebut | Dilaporkan eksplisit bersama usulan diff minimal; tidak mengubah tes lama secara diam-diam. |
| Perubahan belum dikompilasi di mesin lokal | Risiko salah tanda tangan / anotasi Media3 baru terlihat di CI | Sudah diaudit manual per impor, visibilitas (`internal`), anotasi `@UnstableApi`, dan tipe Kotlin; verifikasi final oleh CI. |
| Kegagalan permanen efek Android pada perangkat tertentu | Retry pada setiap geser slider memanggil konstruktor `NativeEqEngine` dalam `runCatching` | Fail-closed aman tanpa crash/kebocoran; bila perangkat tertentu menimbulkan lag saat drag slider, dapat ditambah backoff per-sessionId di iterasi berikut. |
| `AudioVisualizerEngine` belum auto re-attach saat session berubah (sisa `AUD-11`) | Jika sesi audio berganti saat dialog visualizer terbuka, visualizer perlu dimulai ulang | `audio_session_id` sudah dinolkan saat service mati; re-attach live visualizer dicatat untuk tugas kecil terpisah. |
| `AudioAnalysisState` update per buffer & drift `release.yml` (`AUD-06`) | Belum masuk ruang lingkup sesi ini | Tetap terjadwal sebelum atau paralel menuju Tahap 2 (Rust/JNI). |

---

## 7. Langkah Berikutnya

1. Pengawas memeriksa diff sesi ini dan menyetujui penyesuaian minimal `ShyntaxAnalyzerProcessorTest.kt:97-98`.
2. Jalankan CI (`:app:testDebugUnitTest :app:assembleDebug :app:assembleRelease`) dan uji perangkat nyata untuk background EQ/DSP + live Float32 limiter.
3. Setelah Tahap 1 hijau dan terverifikasi, lanjut ke prasyarat CI (`AUD-06`) / routing output (`AUD-07`) dan mulai Tahap 2 (prototipe `rust-dsp` + JNI).
