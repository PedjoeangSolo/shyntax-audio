# Status Pengembangan SHYNTAX AUDIO 2.0

**Terakhir diperbarui:** Tahap 4 (Integrasi Media3: `RustDspAudioProcessor`, `DspEngineCoordinator`, Mailbox Lock-Free, Guard Anti-Efek-Ganda, Fallback Otomatis & Status/Pemilih Mode Live)  
**Branch kerja:** `feature/2.0-rust-dsp`  
**Baseline sebelum sesi ini:** commit `5698db6`, CI hijau 69 tes Kotlin + 38 tes Rust.

---

## 1. Ringkasan Status per Tahap

| Tahap | Fokus | Status | Catatan |
|---|---|---|---|
| **Tahap 0** | Audit kode aktual, processor chain, lifecycle efek, SharedPreferences, CI/Media3/FFmpeg/signing, isu prioritas | **Selesai** | Didokumentasikan di `docs/shyntax-2.0/AUDIT_TAHAP_0.md`. |
| **Tahap 1 (Bagian 1)** | Pemisahan analyzer/meter PCM (`AUD-01`, `AUD-02`) + unit test | **Selesai & terverifikasi CI (#217)** | Commit `8c78486` (26 tes PASSED). |
| **Tahap 1 (Bagian 2)** | Kepemilikan EQ/DSP di `PlaybackService` (`AUD-03`, bagian `AUD-08`/`AUD-11`) + Limiter `PCM_FLOAT` & toggle live (`AUD-04`) | **Selesai & terverifikasi CI (#218)** | Commit `52cf0e8` (44 tes Kotlin PASSED). |
| **Tahap 2** | Prototipe crate `rust-dsp` + JNI bridge + build `.so` (`arm64-v8a`) di CI + safe fallback | **Selesai & terverifikasi CI (#219)** | Commit `68ec1b0`: 13 tes Rust + 51 tes Kotlin PASSED, `.so` arm64 337.920 byte ada di APK debug & release. |
| **Tahap 3 (Inti, tanpa Resampler)** | Mesin DSP Rust nyata (biquad RBJ, Graphic 31/10 & Parametric 5, smoothing per-frame, stereo width/balance, limiter, meter post-DSP, snapshot V1, bridge Kotlin) | **Selesai & terverifikasi CI** | Commit `6187fd4`: 38 tes Rust + 69 tes Kotlin (termasuk cache pustaka `5698db6`). |
| **Tahap 4 (Integrasi Media3)** | `RustDspAudioProcessor` di `PlaybackService`, mode Legacy/Native/Bypass live, fallback otomatis, penghapusan `synchronized(lock)` di jalur audio, guard anti-efek-ganda, status & pemilih mode di `HiResAudioDialog` | **Implementasi selesai, menunggu verifikasi CI & perangkat asli** | Belum dijalankan lokal (mesin tanpa JDK/Android SDK/Rust). Resampler & USB DAC tidak disentuh. |

---

## 2. Arsitektur Rantai Media3 Tahap 4

### 2.1 Urutan `AudioProcessor` di `PlaybackService`
```text
Media3 Decoder (termasuk FFmpeg extension)
  -> 1. ShyntaxResamplerProcessor   (tidak disentuh; hanya aktif untuk PCM16 Manual, selain itu NOT_SET)
  -> 2. RustDspAudioProcessor       (aktif untuk PCM16 & Float32 8..384 kHz 1..8 ch; format lain NOT_SET)
  -> 3. ShyntaxLimiterProcessor     (aktif untuk PCM16 & Float32; otomatis bypass bit-exact saat Native aktif atau Bypass)
  -> 4. ShyntaxAnalyzerProcessor    (selalu terakhir; mengukur hasil PCM akhir yang benar-benar keluar ke AudioSink)
  -> Media3 DefaultAudioSink / Android AudioTrack
  -> Efek sesi Android (AudioEffectsController: NativeEqEngine & NativeDspEngine)
       [diizinkan HANYA pada mode Legacy atau saat Native jatuh ke Legacy]
```

**Alasan urutan ini:**
1. **`ShyntaxResamplerProcessor` pertama:** bila pengguna menyalakan resampler manual (PCM16), laju sampel berubah di sini. Menaruh `RustDspAudioProcessor` sesudahnya memastikan koefisien biquad RBJ dan kurva release limiter 50 ms di Rust selalu dihitung untuk sample rate aktual pasca-resampling, serta mencegah overshoot/ringing resampler melewati limiter Rust.
2. **`RustDspAudioProcessor` kedua:** selalu berada di rantai untuk `ENCODING_PCM_16BIT` dan `ENCODING_PCM_FLOAT` (mengikuti pola limiter Tahap 1) agar pergantian mode `Legacy` / `Native` / `Bypass` berlaku langsung pada buffer berikutnya tanpa restart aplikasi dan tanpa memutus pemutaran. Untuk format lain (`24-bit`/`32-bit` packed PCM, `8-bit` PCM, passthrough terenkode seperti AC-3/DTS, atau sample rate/kanal di luar batas `8..384 kHz` / `1..8 ch`), `onConfigure` mengembalikan `AudioFormat.NOT_SET` sehingga audio lewat utuh tanpa downconversion diam-diam, dan status mencatat fallback ke Legacy secara jujur.
3. **`ShyntaxLimiterProcessor` ketiga:** mempertahankan posisi persisnya dari Tahap 1 untuk mode Legacy & Fallback. Saat Native aktif atau mode Bypass aktif, `ShyntaxLimiterProcessor` menerima sinyal lock-free `coordinator.shouldRunLegacyLimiter() == false`, mereset `limiterGain = 1f`, dan melakukan pass-through bit-exact — sehingga limiter Kotlin tidak pernah menumpuk limiter Rust. Bila Native gagal di tengah buffer pada `RustDspAudioProcessor`, coordinator langsung membalik `shouldRunLegacyLimiter()` ke `true` sebelum buffer diserahkan ke hilir, sehingga `ShyntaxLimiterProcessor` langsung melindungi puncak pada buffer yang sama.
4. **`ShyntaxAnalyzerProcessor` terakhir:** menjamin Peak dBFS, RMS dBFS, dan penghitung clipping di `AudioAnalysisState` selalu mengukur PCM akhir yang benar-benar dikirim ke `AudioSink` di semua mode (Legacy, Native, Fallback, Bypass).

### 2.2 Konversi PCM16 <-> Float32 (`PcmFormatConverter`)
- **Skala:** **`32768.0` (`2^15`)** — konsisten dengan `ShyntaxLimiterProcessor.kt`, `ShyntaxAnalyzerProcessor.kt`, FFmpeg, dan konvensi full-scale PCM16 asimetris Android:
  - `-32768` (`Short.MIN_VALUE`) `<->` `-1.0f` (eksak)
  - `0` `<->` `0.0f` (eksak)
  - `+32767` (`Short.MAX_VALUE`) `<->` `+32767 / 32768 = +0.999969482421875f` (eksak di IEEE 754 Float32 karena pembagi pangkat dua `2^15`).
- **Pembulatan (`Float32 -> PCM16`):** dihitung dalam `Double` (`sample.toDouble() * 32768.0`) dengan **round-half-away-from-zero simetris** (`+0.5` / `-0.5` lalu truncasi ke nol). Penggunaan `Double` menghindari tebing presisi Float32 di `0.5 - 1 ULP` (di mana `0.49999997f + 0.5f` di Float32 membulat ke `1.0f`) dan menghilangkan bias DC pada nilai tepat setengah LSB.
- **Clipping & Non-finite:** `NaN -> 0`, `>= +1.0f` (termasuk `+Inf`) `-> +32767`, `<= -1.0f` (termasuk `-Inf`) `-> -32768`.
- **Jaminan bolak-balik:** seluruh 65.536 nilai `Short` (`-32768..32767`) lulus round-trip **bit-exact** (`float32ToPcm16(pcm16ToFloat32(s)) == s`).

### 2.3 Mode Default & Persistensi
- **Mode tersedia:** `Legacy` (`"legacy"`), `Native (Rust)` (`"native"`), `Bypass` (`"bypass"`), disimpan persisten di `SharedPreferences("shyntax_dsp")` dengan kunci `dsp_mode` (otomatis ikut dicadangkan oleh `BackupDialog`, tidak menimpa `limiter_enabled` atau slider DSP lain).
- **Default mode:** **`Legacy` (`DspProcessingMode.LEGACY`)**.
- **Alasan pemilihan `Legacy` sebagai default:** `libshyntax_rust_dsp.so` belum pernah terverifikasi ke-load maupun memproses audio di perangkat Android `arm64-v8a` asli. Fallback otomatis di Kotlin/JNI sudah terbukti menyeluruh untuk `UnsatisfiedLinkError`, `LinkageError`, handle `0`, status error JNI, dan `RuntimeException` (serta panic Rust lewat `catch_unwind`), **tetapi JVM tidak dapat menangkap sinyal OS native (`SIGSEGV`/`SIGILL`/`SIGBUS`)** bila terjadi ketidakcocokan ABI/page-size/bionic di HP asli. Menjadikan `Legacy` sebagai default menjamin pemutaran awal 100% aman bagi pengguna, sementara pemilik dapat menguji `Native (Rust)` secara live dengan satu ketukan di dialog `Advanced Audio Analyzer` (`HiResAudioDialog`) sambil musik berjalan, dan pilihannya langsung tersimpan persisten.

---

## 3. Perilaku Fallback Otomatis (Persisnya)

Seluruh jalur kegagalan native ditangani sebagai kasus normal melalui `DspRoutingDecision.resolve(...)` dan `DspEngineCoordinator`:

| Kondisi Kegagalan saat Mode Diminta = `Native` | Perilaku Persisnya |
|---|---|
| **`.so` gagal dimuat** (`UnsatisfiedLinkError`, `LinkageError`, `SecurityException`) | `NativeLibraryLoader` mengunci status `NativeLoadStatus.Unavailable(reason)` sekali saja (one-shot lazy). `DspRoutingDecision` langsung menetapkan `effectiveMode = LEGACY`, `fallbackActive = true`, `runRustDsp = false`, `runLegacyLimiter = true`, `attachLegacyEq = true`, `attachLegacyDsp = true`. `RustDspAudioProcessor` melakukan pass-through bit-exact tanpa menyentuh JNI; `ShyntaxLimiterProcessor` & `AudioEffectsController` tetap aktif melayani pengguna. |
| **Simbol JNI hilang di tengah jalan** (`UnsatisfiedLinkError` / `STATUS_NATIVE_UNAVAILABLE`) | `RustDspAudioProcessor` menangkap `LinkageError`, menutup handle yang rusak, mengunci `permanentLinkageFailed = true` + `nativeLibraryStatus = Unavailable(reason)` (tidak akan dicoba ulang lagi meski mode diganti bolak-balik), membalik policy ke `LEGACY` secara lock-free, meneruskan buffer input asli yang bersih secara bit-exact ke hilir (`ShyntaxLimiterProcessor` langsung aktif pada buffer yang sama), dan menjadwalkan `AudioEffectsController` di main thread untuk menghidupkan kembali `NativeEqEngine` & `NativeDspEngine`. |
| **`nativeCreate` mengembalikan `0` / melempar exception** | `RustDspAudioProcessor` mengunci `sessionNativeFailed = true` untuk sesi ini, membalik policy ke `LEGACY` secara lock-free, meneruskan buffer input asli bit-exact, dan mengembalikan efek sesi Android di main thread. **Tidak pernah dicoba ulang per buffer.** Percobaan ulang hanya diizinkan bila pengguna secara eksplisit memilih ulang mode `Native` atau layanan di-restart. |
| **`nativeApplySnapshot`, `nativeResetState`, atau `nativeProcess` mengembalikan status `!= 0` / melempar exception** | Karena pemrosesan Rust berjalan pada `workBuffer` terpisah dan `inputBuffer` asli belum dimodifikasi, `workBuffer` yang mungkin rusak/separuh diproses dibuang seluruhnya; byte asli `inputBuffer` diteruskan bit-exact ke hilir. `sessionNativeFailed = true` dikunci (nol retry per buffer), handle native ditutup sekali, limiter Kotlin langsung mengambil alih pada buffer yang sama, dan efek sesi Android langsung dihidupkan kembali di main thread dengan pengaturan EQ/DSP terakhir pengguna (tidak ada EQ hilang, tidak ada efek ganda). |
| **Format PCM tidak didukung** (24-bit/32-bit packed PCM, 8-bit PCM, encoded passthrough AC-3/DTS, sample rate/kanal di luar batas) | `RustDspAudioProcessor.onConfigure` menutup handle native lama (bila ada), mencatat format & `formatSupported = false`, membalik policy ke `LEGACY` (`fallbackActive = true`), mengaktifkan kembali efek sesi Android, dan mengembalikan `AudioFormat.NOT_SET` agar Media3 melewatkan stream secara utuh tanpa downconversion. |

---

## 4. Keputusan per Efek Legacy (Anti-Efek-Ganda & Urutan Sinyal)

Urutan sinyal aktual di Android:
```text
[Media3: Rust EQ/Preamp/Width -> Rust Limiter (-1 dBFS) -> Analyzer]
    -> AudioTrack
    -> AudioFlinger Session Effects (Equalizer / BassBoost / Virtualizer / LoudnessEnhancer / Reverb)
```
Karena seluruh efek sesi Android bekerja **sesudah AudioTrack** (yaitu sesudah limiter Rust dan sesudah `ShyntaxAnalyzerProcessor`), membiarkan efek penguat gain atau reverb sesi Android tetap menyala saat mode Native aktif akan (1) menaikkan puncak lagi melampaui ceiling `-1 dBFS` limiter Rust tanpa terdeteksi analyzer, (2) memaksa mixer efek 16-bit AudioFlinger pada sebagian perangkat meski output Media3 sudah Float32, dan (3) menciptakan efek ganda untuk EQ/Stereo Width.

| Efek | Jalur di Mode **Legacy** (atau **Fallback**) | Jalur di Mode **Native (Rust Aktif)** | Jalur di Mode **Bypass** | Alasan Teknis |
|---|---|---|---|---|
| **Graphic EQ (31/10) & Parametric EQ (5)** | Android `NativeEqEngine` (`Equalizer`) | **Rust `DspEngine`** (Android `Equalizer` dilepas) | Nonaktif (bit-exact) | Digantikan penuh oleh biquad RBJ Rust; pelepasan struktural menjamin nol EQ ganda. |
| **Preamp (`-12..+12 dB`)** | Android `NativeEqEngine` | **Rust `DspEngine`** (smoothed, 0 dB saat EQ mati) | Nonaktif | Terintegrasi di rantai Rust dengan smoothing per-frame; disinkronkan dengan `eqEnabled` agar setara dengan Legacy. |
| **Stereo Width (`0..100%`)** | Android `NativeDspEngine` (`Virtualizer`) | **Rust `DspEngine`** (Mid/Side constant-power; Android `Virtualizer` dilepas) | Nonaktif | Sudah diimplementasikan di `stereo.rs`; membiarkan `Virtualizer` hidup akan menggandakan pelebaran stereo. |
| **Peak Limiter (`-1 dBFS`)** | Kotlin `ShyntaxLimiterProcessor` | **Rust `PeakLimiter`** (`ShyntaxLimiterProcessor` bypass bit-exact) | Nonaktif (bit-exact) | Guard lock-free `shouldRunLegacyLimiter()` menjamin tidak ada dua limiter bertumpuk. |
| **Treble (`-12..+12 dB`)** | Android `NativeEqEngine` (offset `>= 2 kHz` di `Equalizer`) | **Dinonaktifkan sementara** (kembali otomatis saat Legacy/Fallback) | Nonaktif | Di kode lama Treble hidup di dalam `android.media.audiofx.Equalizer`; menyalakannya berarti menghidupkan `Equalizer` Android yang berkonflik dengan EQ Rust dan bekerja sesudah limiter. Dijadwalkan menjadi high-shelf Rust di tahap lanjutan. |
| **Bass Boost (`0..100%`)** | Android `NativeDspEngine` (`BassBoost`) | **Dinonaktifkan sementara** (kembali otomatis saat Legacy/Fallback) | Nonaktif | Berjalan pasca-AudioTrack (sesudah limiter Rust) sehingga boost bas mendorong puncak melewati `-1 dBFS` tanpa terdeteksi analyzer dan memicu jalur mixer efek Android. |
| **Loudness Enhancer (`0..1000 mB`)** | Android `NativeDspEngine` (`LoudnessEnhancer`) | **Dinonaktifkan sementara** (kembali otomatis saat Legacy/Fallback) | Nonaktif | Menambahkan gain hingga `+10 dB` sesudah limiter Rust -> langsung mematahkan proteksi clipping `-1 dBFS`. |
| **Reverb (`EnvironmentalReverb` / `PresetReverb`)** | Android `NativeDspEngine` | **Dinonaktifkan sementara** (kembali otomatis saat Legacy/Fallback) | Nonaktif | Energi wet reverb yang ditambahkan sesudah AudioTrack dapat menaikkan puncak melampaui ceiling limiter Rust dan memaksa attachment `AudioEffect` pada sesi AudioTrack. |

Semua nilai slider pengguna (EQ, Preamp, Bass, Treble, Width, Loudness, Reverb, Limiter) tetap tersimpan pada satu sumber kebenaran (`AudioEffectSettings` + `AudioEffectSettingsStore`), tidak pernah dihapus saat berpindah ke Native atau Bypass, dan **langsung aktif kembali secara otomatis** ketika pengguna kembali ke Legacy atau ketika Native jatuh ke Legacy.

---

## 5. Jalur Audio Bebas Lock & Bebas Alokasi

- **Penghapusan `synchronized(lock)` pada `RustDspEngine` (`RustDspBridge.kt`):** digantikan dengan state machine atomik bebas lock (`callState: AtomicInteger`, bit 31 = `CLOSED_BIT`, bit 0..30 = jumlah panggilan aktif) + `nativeHandle: AtomicLong`. `close()` dapat dipanggil serentak/berulang dari thread mana pun dan menunda `nativeDestroy` sampai panggilan `process()` yang sedang berjalan selesai — tepat sekali destroy, bebas use-after-free, bebas blokir audio thread.
- **Mailbox Parameter Lock-Free (`DspParameterMailbox`):** menggunakan `AtomicReference<DspParameterSnapshot>` dengan nomor versi monotonik ketat (`prev.version + 1L` via CAS) yang diturunkan langsung dari `AudioEffectSettings` (sumber kebenaran tunggal). Audio thread memanggil `mailbox.current()` dalam O(1) tanpa lock dan hanya memanggil `nativeApplySnapshot` (1 panggilan 236 byte utuh, bukan per band) ketika `version != lastAppliedVersion`.
- **Nol Alokasi per Buffer:** `RustDspAudioProcessor` memakai ulang satu direct `ByteBuffer` kerja (`workBuffer`) yang hanya tumbuh bila kapasitas kurang besar; `RustDspSnapshotCodec.encodeInto` / `decodeMeter` menghindari alokasi `ByteBuffer.duplicate()` saat byte order sudah `LITTLE_ENDIAN`.
- **Pemisahan Thread Audio vs Main/UI:** pada jalur audio (`onConfigure`, `queueInput`, `onReset`, kegagalan native), `DspEngineCoordinator` hanya melakukan update `AtomicReference` lock-free lalu mem-post sinkronisasi `AudioEffectsController` dan snapshot Compose `DspRuntimeState.uiStatus` ke main looper (`Handler(Looper.getMainLooper()).post`) — audio thread tidak pernah menunggu lock `AudioEffectsController` maupun snapshot lock Compose.
- **Reset State saat Flush/Seek:** `RustDspAudioProcessor.onFlush()` memanggil `nativeResetState` yang sudah tersedia di Rust Tahap 3 (mengosongkan delay line biquad TDF-II, mereset gain limiter ke `1.0`, dan me-snap smoother ke target aktif). Tidak ada fungsi FFI baru yang perlu ditambahkan.

---

## 6. Status Native & Pemilih Mode Live di UI

Ditambahkan di dialog yang sudah ada **`HiResAudioDialog` ("Advanced Audio Analyzer")** tanpa mengubah layar lain, navigasi, warna, atau layout di luar kebutuhan fungsional:
- Kontrol 3 `FilterChip` (`Legacy`, `Native (Rust)`, `Bypass`) untuk A/B live saat lagu berjalan (langsung persisten & aktif pada buffer berikutnya).
- Status jujur tanpa logcat: **Mode diminta**, **Mode aktif aktual**, **Library native** (`Belum diperiksa` / `Ter-load (Tersedia)` / `Gagal load` + baris alasan lengkap `Unavailable.reason`), **Format PCM**, **Fallback aktif** (`Ya (ke Legacy)` / `Tidak`), **Efek sesi Android**, alasan status, dan catatan jujur mengenai efek sesi Android legacy saat mode Native aktif.
- Konten dialog dibuat `verticalScroll` agar tetap terbaca utuh di layar kecil, dan probing `AudioEffectsBridge.probeNativeStatus()` dipicu saat dialog dibuka / tombol **Perbarui** ditekan sehingga cold start pada mode `Legacy` tidak menyentuh `System.loadLibrary`.

---

## 7. Daftar Tes (Tahap 2 + 3 + 4)

### Rust (`rust-dsp/src/`: 38 unit test — tidak diubah di Tahap 4)
- 13 tes Tahap 2 + 25 tes Tahap 3 (biquad, params, stereo, limiter, meter, engine, lib).

### Kotlin (`app/src/test/`: 69 lama dipertahankan utuh + 15 tes baru Tahap 4 = 84 tes total)
- **`DspEngineControllerTest.kt` (6 tes pure JVM baru):**
  1. Round-trip PCM16 <-> Float32 bit-exact untuk seluruh 65.536 nilai `Short` + jalur `ByteBuffer` LE/native.
  2. Nilai ekstrem, clipping, pembulatan simetris half-away-from-zero (`Double` ULP guard), `-0.0f`, `NaN`, `±Inf`.
  3. Matriks lengkap `DspRoutingDecision.resolve` (semua kombinasi mode × library × format × failure) membuktikan invarian struktural nol efek ganda.
  4. Handoff `DspEngineCoordinator` <-> `AudioEffectsController` saat Legacy/Native/Bypass, fallback mid-stream, pemulihan efek legacy tanpa double-attach, dan permanent linkage latch.
  5. Stres konkurensi `DspParameterMailbox` (2 writer + 2 reader, 4.000 update): versi monotonik ketat & nol snapshot setengah-tulis.
  6. Lock-free handle pinning `RustDspEngine`: `close()` konkuren saat `process()` sedang berjalan menunda `destroy` hingga `process()` selesai dan memanggil `destroy` tepat sekali.
- **`RustDspAudioProcessorTest.kt` (9 tes Robolectric/Media3 baru):**
  1. Default mode `Legacy` & persistensi `dsp_mode` tanpa menimpa `limiter_enabled` atau slider DSP lain.
  2. **Kasus CI nyata (`.so` absen):** meminta `Native` dengan `RustDspBridge` asli -> otomatis jatuh ke `Legacy` yang bekerja (EQ legacy terpasang, limiter Kotlin membatasi `1.5f` ke `-1.0 dBFS`, analyzer membaca `-1.0 dBFS`, nol clipping, audio tidak diam).
  3. Bypass bit-exact lewat `RustDspAudioProcessor -> ShyntaxLimiterProcessor` untuk PCM16 dan Float32 termasuk payload `NaN` khusus (`0x7FC13579`) dan `-0.0f`.
  4. Pemrosesan Native Float32 & PCM16, bukti reuse `workBuffer` (nol alokasi per buffer, tumbuh hanya saat ukuran naik), dan bukti `applySnapshot` dipanggil hanya saat versi mailbox berubah.
  5. Bukti nol double-limiting (fake native mengeluarkan `0.95f` > `-1 dBFS` tetap utuh melewati `ShyntaxLimiterProcessor` di mode Native) + A/B live Legacy <-> Native <-> Bypass tanpa `configure()` ulang.
  6. Kegagalan native di tengah lagu (`STATUS_INTERNAL_PANIC` + korupsi `workBuffer`): membuang `workBuffer` rusak, meneruskan audio asli bersih, limiter Kotlin langsung aktif pada buffer yang sama, efek Android pulih, dan **nol percobaan ulang per buffer**.
  7. `nativeCreate` mengembalikan `0` dan simbol hilang (`UnsatisfiedLinkError` pada `process`) keduanya jatuh ke Legacy tanpa retry spam.
  8. Format tak didukung (`PCM_24BIT`, `PCM_32BIT`, `PCM_8BIT`, `AC3`, sample rate/kanal di luar batas) mengembalikan `NOT_SET`, menutup handle lama, menandai fallback jujur, dan mengizinkan EQ legacy.
  9. Lifecycle penuh: buffer kosong, slice posisi non-nol dengan byte sampah depan/belakang dan trailing frame tak lengkap, `flush()` memanggil `nativeResetState`, reconfigure `44.1 kHz / 2 ch -> 96 kHz / 1 ch` menutup handle lama sekali, serta `reset()`/`release()` berulang memanggil `destroy` tepat sekali.
- **Tes lama:** seluruh 69 tes Kotlin lama dan 38 tes Rust lama dipertahankan utuh tanpa satu pun penghapusan, pelemahan, atau modifikasi asersi.

---

## 8. Verifikasi & Yang Masih Menunggu CI / Perangkat Asli

Mesin ini **tidak memiliki JDK, Android SDK, maupun toolchain Rust (`cargo`)**, sehingga tidak ada tes Gradle maupun `cargo test` yang dijalankan secara lokal (hanya simulasi numerik konversi PCM16<->Float32 lewat `python3` yang dijalankan lokal, ditambah audit manual kode dan impor).

### Perintah Verifikasi di CI
```bash
# 1. Unit test Rust (38 tes):
cd rust-dsp && cargo +1.85.0 test --locked

# 2. Build .so arm64-v8a + cek 9 simbol JNI & 16KB page alignment:
NDK_PATH="/path/to/android-sdk/ndk/26.1.10909125" bash scripts/build-rust-dsp.sh

# 3. Unit test Kotlin (84 tes = 69 lama + 15 baru Tahap 4):
./gradlew :app:testDebugUnitTest

# 4. Build APK debug/release & cek .so di dalam APK:
./gradlew :app:assembleDebug :app:assembleRelease
bash scripts/verify-native-in-apk.sh app/build/outputs/apk/debug/app-debug.apk
bash scripts/verify-native-in-apk.sh app/build/outputs/apk/release/app-release.apk
```

### Masih Menunggu Perangkat Android Asli
1. **Bukti load `.so` nyata pada HP `arm64-v8a`:** membuka `Advanced Audio Analyzer` (`HiResAudioDialog`) untuk melihat `Library native: Ter-load (Tersedia)` (atau alasan kegagalan `dlopen` tanpa logcat).
2. **Uji A/B live `Legacy` vs `Native (Rust)` vs `Bypass` saat lagu jalan:** memverifikasi tidak ada glitch/dropout/crash (termasuk tidak ada `SIGSEGV`/`SIGILL`), EQ 31/10/Parametric + Preamp + Stereo Width + Limiter Rust terdengar bekerja, serta `flush`/seek, ganti lagu beda sample rate (mis. 44.1 kHz -> 96 kHz FLAC), pause/resume, perpindahan rute audio (speaker/headphone/Bluetooth), audio focus, dan restart service.
3. **Uji fallback perangkat non-`arm64-v8a` (mis. `armeabi-v7a` / emulator `x86_64`):** memastikan mode `Native` jatuh otomatis ke `Legacy` dengan pesan status jujur dan musik tetap berbunyi normal.
4. **Pengukuran performa nyata:** konsumsi CPU, latency, memori, dan stabilitas buffer pada perangkat asli.
5. **Tahap selanjutnya (belum dikerjakan di Tahap 4):** resampler Rust (sesi terpisah), USB DAC / diagnostik output Tahap 5, migrasi Bass/Treble/Loudness/Reverb ke Rust bila diinginkan, dan UI refresh Tahap 6.
