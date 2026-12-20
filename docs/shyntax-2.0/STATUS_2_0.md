# Status Pengembangan SHYNTAX AUDIO 2.0

**Terakhir diperbarui:** Tahap A Shyntax Audio 2.0 (Efek Mode Native Rust: Bass Boost, Treble, Loudness Dinamis, Stereo Reverb, Snapshot V2 276 byte, Status Jujur Dialog, + Utang Kecil: Backup ZIP V2, Visualizer Re-Attach, & Penyelarasan `release.yml`)  
**Branch kerja:** `feature/2.0-rust-dsp`  
**Baseline sebelum sesi ini:** commit `9bc44bf` (Resampler Rust Stateful), CI #225 hijau 94 tes Kotlin + 50 tes Rust.

---

## 1. Ringkasan Status per Tahap

| Tahap | Fokus | Status | Catatan |
|---|---|---|---|
| **Tahap 0** | Audit kode aktual, processor chain, lifecycle efek, SharedPreferences, CI/Media3/FFmpeg/signing, isu prioritas | **Selesai** | Didokumentasikan di `docs/shyntax-2.0/AUDIT_TAHAP_0.md`. |
| **Tahap 1 (Bagian 1)** | Pemisahan analyzer/meter PCM (`AUD-01`, `AUD-02`) + unit test | **Selesai & terverifikasi CI (#217)** | Commit `8c78486` (26 tes PASSED). |
| **Tahap 1 (Bagian 2)** | Kepemilikan EQ/DSP di `PlaybackService` (`AUD-03`, bagian `AUD-08`/`AUD-11`) + Limiter `PCM_FLOAT` & toggle live (`AUD-04`) | **Selesai & terverifikasi CI (#218)** | Commit `52cf0e8` (44 tes Kotlin PASSED). |
| **Tahap 2** | Prototipe crate `rust-dsp` + JNI bridge + build `.so` (`arm64-v8a`) di CI + safe fallback | **Selesai & terverifikasi CI (#219)** | Commit `68ec1b0`: 13 tes Rust + 51 tes Kotlin PASSED, `.so` arm64 337.920 byte ada di APK debug & release. |
| **Tahap 3 (Inti, tanpa Resampler)** | Mesin DSP Rust nyata (biquad RBJ, Graphic 31/10 & Parametric 5, smoothing per-frame, stereo width/balance, limiter, meter post-DSP, snapshot V1, bridge Kotlin) | **Selesai & terverifikasi CI** | Commit `6187fd4`: 38 tes Rust + 69 tes Kotlin (termasuk cache pustaka `5698db6`). |
| **Tahap 4 (Integrasi Media3)** | `RustDspAudioProcessor` di `PlaybackService`, mode Legacy/Native/Bypass live, fallback otomatis, penghapusan `synchronized(lock)` di jalur audio, guard anti-efek-ganda, status & pemilih mode di `HiResAudioDialog` | **Selesai & terverifikasi CI (#223)** | Commit `228bf6e`: 38 tes Rust + 84 tes Kotlin PASSED. |
| **Tahap 4+ (Resampler Rust Stateful)** | `rust-dsp/src/resampler.rs` (polyphase Kaiser windowed-sinc), 8 simbol JNI baru, integrasi mode Native (PCM16 + Float32), fallback rate-benar (`onConfigure` probe + Kotlin emergency mid-stream), status resampler & pending reconfigure di `HiResAudioDialog`, perbaikan AUD-05 & AUD-10 | **Selesai & terverifikasi CI (#225)** | Commit `9bc44bf`: 94 tes Kotlin + 50 tes Rust PASSED. |
| **Tahap A (Efek Native Rust + 3 Utang Kecil)** | Bass Boost, Treble, Dynamic Loudness, & Stereo Reverb di rantai Rust sebelum limiter; Snapshot V2 (276 byte); status jujur di dialog; Backup ZIP V2 (9 prefs + `library_cache.json`); Visualizer re-attach; `release.yml` + skrip bersama `scripts/setup-media3-ffmpeg.sh` | **Selesai & terverifikasi CI (#226)** | Commit `72d9d30` (DSP) + `f15e420` (utang kecil): 69 tes Rust + 104 tes Kotlin PASSED (2 screenshot SKIPPED disengaja), `.so` arm64 567.800 byte, APK release 14,5 MB / debug 21,3 MB. Default tetap `Legacy`; fallback otomatis tidak berubah; HP asli belum dites. |

---

## 2. Arsitektur Rantai Media3 Tahap 4

### 2.1 Urutan `AudioProcessor` di `PlaybackService`
```text
Media3 Decoder (termasuk FFmpeg extension)
  -> 1. ShyntaxResamplerProcessor   (Legacy: Kotlin PCM16 lama persis seperti semula;
                                     Native: Rust polyphase Kaiser windowed-sinc PCM16 & Float32 + fallback rate-benar;
                                     Bypass: NOT_SET bit-exact)
  -> 2. RustDspAudioProcessor       (aktif untuk PCM16 & Float32 8..384 kHz 1..8 ch; menerima rate pasca-resampling; format lain NOT_SET)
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

## 4. Keputusan per Efek (Native vs Legacy vs Bypass & Urutan Sinyal)

Urutan sinyal aktual di Android:
```text
[Media3: Resampler Rust -> Rust DSP (Preamp -> EQ -> Bass -> Treble -> Loudness -> Reverb -> Width/Balance -> Limiter -1 dBFS -> Meter) -> Analyzer]
    -> AudioTrack
    -> AudioFlinger Session Effects (Equalizer / BassBoost / Virtualizer / LoudnessEnhancer / Reverb)
       [diizinkan HANYA pada mode Legacy atau saat Native jatuh ke Legacy]
```
Karena seluruh efek sesi Android bekerja **sesudah AudioTrack** (yaitu sesudah limiter Rust dan sesudah `ShyntaxAnalyzerProcessor`), semua efek di mode Native dijalankan **di dalam rantai Rust sebelum limiter dan meter**, sementara seluruh efek sesi Android tetap dilepas secara struktural. Dengan begitu: (1) saat `limiter_enabled = true`, tidak ada puncak dari Bass/Treble/Loudness/Reverb/EQ/Width yang bisa lolos melewati `-1 dBFS`, (2) `PostDspMeter` & `ShyntaxAnalyzerProcessor` melihat hasil akhir yang jujur, dan (3) nol efek ganda maupun paksaan mixer 16-bit AudioFlinger.

| Efek | Jalur di Mode **Legacy** (atau **Fallback**) | Jalur di Mode **Native (Rust Aktif)** | Jalur di Mode **Bypass** | Alasan Teknis |
|---|---|---|---|---|
| **Graphic EQ (31/10) & Parametric EQ (5)** | Android `NativeEqEngine` (`Equalizer`) | **Rust `DspEngine`** (RBJ biquad `f64`, Android `Equalizer` dilepas) | Nonaktif (bit-exact) | Digantikan penuh oleh biquad RBJ Rust; pelepasan struktural menjamin nol EQ ganda. |
| **Preamp (`-12..+12 dB`)** | Android `NativeEqEngine` | **Rust `DspEngine`** (smoothed 10 ms, 0 dB saat `eqEnabled = false`) | Nonaktif | Terintegrasi di rantai Rust dengan smoothing per-frame; disinkronkan dengan `eqEnabled` agar setara dengan Legacy. |
| **Bass Boost (`0..100%`)** | Android `NativeDspEngine` (`BassBoost`, kurva vendor) | **Rust `DspEngine`** (RBJ `LowShelf` `100 Hz`, `Q = 1/√2`, `0..+9,0 dB`, smoothed 10 ms) | Nonaktif | Berada sebelum limiter; tidak meniru kurva vendor Android yang tak terdokumentasi, tetapi terukur monoton dan menjaga 1 kHz datar (`+0,001 dB`). |
| **Treble (`-12..+12 dB`)** | Android `NativeEqEngine` (offset ramp `2..20 kHz` di `Equalizer`) | **Rust `DspEngine`** (RBJ `HighShelf` `6300 Hz`, `Q = 1/√2`, `-12..+12 dB`, independen dari `eqEnabled`) | Nonaktif | Meniru semantik ramp 2–20 kHz (titik tengah 6,3 kHz = 50% gain, simetris ±dB) tanpa cacat jepitan EQ+preamp. UI tetap menyalakan `eqEnabled` saat `treble != 0` demi kompatibilitas Legacy; jika pengguna mematikan sakelar EQ setelahnya, Treble Native tetap aktif bersama slider panel DSP lain. |
| **Dynamic Loudness (`0..1000 mB`)** | Android `NativeDspEngine` (`LoudnessEnhancer`) | **Rust `DynamicLoudness`** (`loudness.rs`: linked-stereo RMS soft-knee downward compressor + makeup `0..10 dB`, ceiling acuan `-4 dBFS` RMS) | Nonaktif | Kompresor dinamis sungguhan sebelum limiter; bagian pelan (`-30 dBFS`) naik mendekati target tanpa mendorong puncak keras melewati `-1 dBFS` atau memompa. |
| **Stereo Reverb (7 knob + 5 preset)** | Android `NativeDspEngine` (`EnvironmentalReverb` / fallback `PresetReverb`) | **Rust `StereoReverb`** (`reverb.rs`: pre-delay `0..300 ms`, early reflections, filter input HF, 8 comb teredam + 4 allpass Schroeder/kanal, **RT60 dibatasi `0,20..6,00 dtk`**) | Nonaktif | Dipilih diimplementasikan di Rust karena seluruh kriteria real-time terpenuhi dan terukur (alokasi tunggal saat `create`, feedback `<= 0,985`, reset ekor bersih ke `0,0`, anti-klik, anti-NaN). RT60 efektif dibatasi 6,0 dtk (bukan 20 dtk Legacy) demi stabilitas ketat. |
| **Stereo Width (`0..100%`) & Balance** | Android `NativeDspEngine` (`Virtualizer`) | **Rust `StereoProcessor`** (Mid/Side constant-power -> Balance atenuasi) | Nonaktif | Diletakkan sesudah Reverb agar hard-panning tetap membungkam kanal lawan secara bersih, dan sebelum Limiter. |
| **Peak Limiter (`-1 dBFS`)** | Kotlin `ShyntaxLimiterProcessor` | **Rust `PeakLimiter`** (`ShyntaxLimiterProcessor` bypass bit-exact) | Nonaktif (bit-exact) | Guard lock-free `shouldRunLegacyLimiter()` menjamin tidak ada dua limiter bertumpuk. |

Semua nilai slider pengguna (EQ, Preamp, Bass, Treble, Width, Loudness, Reverb, Limiter) tetap tersimpan pada satu sumber kebenaran (`AudioEffectSettings` + `AudioEffectSettingsStore`), tidak pernah dihapus saat berpindah ke Native atau Bypass, dan **langsung aktif kembali secara otomatis** ketika pengguna kembali ke Legacy atau ketika Native jatuh ke Legacy.

---

## 4A. Desain Efek Tahap A, Snapshot V2 & Angka Terukur (`cargo test --locked`)

### 4A.1 Urutan Rantai Internal `DspEngine` (`rust-dsp/src/engine.rs`)
```text
Input Float32
 -> 1. Sanitasi non-finite (NaN -> 0.0, ±Inf -> ±1.0)
 -> 2. Smoothed Preamp (-12..+12 dB) + Stage 2 legacy_gain
 -> 3. Equalizer (Graphic 31 / Graphic 10 / Parametric 5)
 -> 4. Tone Controls: Bass Boost (LowShelf 100 Hz) -> Treble (HighShelf 6300 Hz)
 -> 5. Dynamic Loudness (linked-stereo RMS soft-knee downward compressor + makeup)
 -> 6. Stereo Reverb (pre-delay -> early reflections + 8 damped combs + 4 Schroeder allpasses)
 -> 7. Stereo Width (constant-power M/S) -> Balance (2-ch only)
 -> 8. Linked Peak Limiter (-1 dBFS, instant attack, 50 ms release)
 -> 9. Post-DSP Meter (Peak, RMS, Clipping, Limiter Min Gain)
```
**Alasan urutan ini:**
- Seluruh pembentukan nada linear (Preamp, EQ, Bass, Treble) diselesaikan sebelum dinamika agar detektor Loudness melihat energi nada aktual.
- Loudness diletakkan **sebelum Reverb** agar kompresor tidak memompa ekor reverb yang sedang meluruh.
- Reverb diletakkan **sebelum Balance & Limiter** agar hard-panning tetap mematikan kanal berlawanan dan puncak energi wet reverb tetap tertahan di bawah `-1 dBFS` oleh Limiter.
- Meter diletakkan **paling akhir** sehingga pembacaan Peak/RMS/Clipping selalu identik dengan buffer keluaran akhir.

### 4A.2 Bass Boost & Treble (Biquad RBJ `f64`, Smoother 10 ms)
- **Bass Boost (`0..100%` -> `0,0..+9,0 dB`):** `FilterType::LowShelf` pada `f0 = 100 Hz`, `Q = 1/√2 ≈ 0,7071` (Butterworth datar tanpa resonant bump). Tidak diklaim identik dengan `BassBoost` vendor Android yang kurvanya tidak terdokumentasi.
  - **Respons terukur (48 kHz):**
    - `0%`: bit-exact termasuk `-0.0`
    - `25%`: `40 Hz = +2,19 dB`, `60 Hz = +1,99 dB`, `100 Hz = +1,12 dB`, `250 Hz = +0,06 dB`, `1 kHz = +0,000 dB`
    - `50%`: `40 Hz = +4,38 dB`, `60 Hz = +3,97 dB`, `100 Hz = +2,25 dB`, `250 Hz = +0,12 dB`, `1 kHz = +0,000 dB`
    - `75%`: `40 Hz = +6,57 dB`, `60 Hz = +5,92 dB`, `100 Hz = +3,38 dB`, `250 Hz = +0,18 dB`, `1 kHz = +0,001 dB`
    - `100%`: `40 Hz = +8,74 dB`, `60 Hz = +7,84 dB`, `100 Hz = +4,50 dB`, `250 Hz = +0,26 dB`, `1 kHz = +0,001 dB`
- **Treble (`-12..+12 dB`):** `FilterType::HighShelf` pada `f0 = 6300 Hz` (`≈ √(2000×20000)`), `Q = 1/√2`, independen dari `eq_enabled` (konsisten dengan kontrol panel DSP lain; UI tetap mengatur `eqEnabled = true` saat `treble != 0` demi Legacy).
  - **Respons terukur (48 kHz) vs ramp logaritmik Legacy (`0` di `< 2 kHz`, `treble * ln(f/2000)/ln(10)`):**
    - `+12 dB` Rust: `500 Hz = +0,00 dB`, `2 kHz = +0,13 dB`, `6,3 kHz = +6,00 dB`, `8 kHz = +8,71 dB`, `16 kHz = +11,93 dB` (Legacy: `0 / 0 / +6,00 / +7,22 / +10,84 dB`)
    - `+6 dB` Rust: `500 Hz = +0,00 dB`, `2 kHz = +0,05 dB`, `6,3 kHz = +3,00 dB`, `8 kHz = +4,47 dB`, `16 kHz = +5,97 dB`
    - `-6 dB` Rust: `500 Hz = -0,00 dB`, `2 kHz = -0,05 dB`, `6,3 kHz = -3,00 dB`, `8 kHz = -4,47 dB`, `16 kHz = -5,97 dB`
    - `-12 dB` Rust: `500 Hz = -0,00 dB`, `2 kHz = -0,13 dB`, `6,3 kHz = -6,00 dB`, `8 kHz = -8,71 dB`, `16 kHz = -11,93 dB` (simetris presisi)

### 4A.3 Dynamic Loudness (`rust-dsp/src/loudness.rs`)
- **Nama & arsitektur jujur:** **Linked-channel soft-knee downward compressor with target makeup gain + linked peak-safety guard** (secara statis setara ceiling-anchored upward loudness booster), BUKAN gain statis.
- **Parameter & rumus:**
  - `target_db = loudness_mb / 100.0` (`0..10 dB`, smoothed `10 ms`).
  - Ceiling acuan RMS `C = -4,0 dBFS` (RMS dari sinus puncak `-1,0 dBFS`), rasio `R = 2,5:1` (`slope = 0,6`), threshold `T = C - target_db / slope` (`-20,67 dBFS` pada `1000 mB`), soft knee `W = clamp(1,2 * target_db, 2,0..12,0)` dB.
  - Detektor linked-stereo: rata-rata daya lintas kanal `mean(x_ch^2)` dengan jendela RMS satu-kutub `25 ms` (diperhalus dari `10 ms` untuk menekan riak bass 50 Hz); pengikut gain asimetris domain dB `attack = 8 ms`, `release = 250 ms`.
  - **Penjaga puncak transien (`PEAK_CEILING_DBFS = 0,0 dBFS`, linier `1,0`):** envelope puncak linked `max_ch(|x|)` (attack instan, release `80 ms`) yang membatasi **boost positif** (`desired_peak_gain_db ∈ [0, target_db]`) dengan penurunan gain instan saat transien pelan->keras akan menembus `0 dBFS` — sehingga tidak terjadi clipping keras bahkan saat Peak Limiter mati. Karena seluruh sinus tunak `<= 0 dBFS` berada di bawah `0 dBFS` pada kurva statis RMS, penjaga puncak ini transparan pada sinyal tunak dan tidak memodulasi bass 50 Hz.
  - **Titik awal `reset()`:** diubah dari boost penuh (`+target_db`) menjadi **unity (`0,0 dB`)** (konsisten dengan `new()`), sehingga lagu yang dimulai keras tidak langsung terkena +10 dB di awal lagu, sementara intro pelan naik mulus mengikuti release `250 ms`.
  - **Caching transendental (`GAIN_LINEAR_CACHE_EPS = 1e-4 dB`):** parameter kurva (`threshold`, `knee`, `knee_start_power`, `target_linear`) di-cache terhadap `target_db_current`; di bawah knee & di bawah batas puncak `log10` dilewati; `10^(gain_db/20)` di-cache dalam `1e-4 dB` (menghasilkan `0` panggilan `log10`/`powf` per frame saat bagian pelan sudah tunak). Saat kompresi aktif di atas knee, `env_sq` berubah tiap frame sehingga `log10` tetap dijalankan langsung agar perilaku detektor tidak berubah.
- **Angka terukur (48 kHz):**
  - `0 mB`: bit-exact termasuk `-0.0`.
  - Sinyal pelan `-30 dBFS` RMS pada `1000 mB`: naik **`+9,95 dB`** (pada `500 mB`: `~+5,0 dB`).
  - Sinyal keras `-3 dBFS` peak (RMS `-6,01 dBFS`) pada `1000 mB`: gain tunak **`+1,20 dB`** (puncak `-1,80 dBFS` — tidak melampaui ceiling dan tidak terkompres berlebihan); dengan limiter menyala puncak maks **`0,80216` (`-1,91 dBFS`)**.
  - **Transisi pelan (`-30 dBFS`, tunak `+9,98 dB`) -> keras (`-3 dBFS` peak) -> pelan (`-30 dBFS`) tanpa limiter:** puncak transien turun dari **`2,237` (+7,0 dBFS)** menjadi **`1,0000` (0,00 dBFS)** (target `<= 1,3` tercapai jauh; langkah 1-sampel ke `-3 dBFS` juga tertahan `<= 1,0001`), **`0` pembalikan arah gain** pada fase attack/hold maupun release (bebas pumping/osilasi), pemulihan **`+9,47 dB`** pada `750 ms`.
  - **Riak gain bass 50 Hz keras (`1000 mB`, 25 siklus):** **`0,0054 dB` peak-to-peak** pada `-3 dBFS` (`[+1,0748, +1,0802] dB`) maupun `0 dBFS` (`[-0,7252, -0,7198] dB`) — tidak ada modulasi bass kasar.
  - **Perilaku pasca-`reset()` (`1000 mB`):** awal lagu keras `-3 dBFS` -> puncak maks **`0,8022`**, awal lagu `0 dBFS` -> puncak maks **`1,0000`**; awal lagu pelan `-30 dBFS` mencapai `+9,0 dB` dalam **`575,6 ms`** dan `+9,5 dB` dalam **`748,9 ms`**.
  - Linked stereo: rasio L/R `4:1` terjaga eksak `< 1e-4` error.

### 4A.4 Stereo Reverb (`rust-dsp/src/reverb.rs`) — Keputusan: Diimplementasikan Penuh di Rust
- **Keputusan:** Diimplementasikan penuh karena seluruh 7 knob UI dan seluruh syarat real-time/stabilitas lulus terukur pada tes numerik.
- **Arsitektur:** Input HF rolloff 1-kutub (`filter`: `18 kHz -> 800 Hz`, independen sample rate) -> Pre-delay stereo fraksional `0..300 ms` (`preDelay`, smoothed 20 ms) + tap early reflection (`preDelayMix`, offset L `+7,3 ms` / R `+11,7 ms`) -> 8 comb filter teredam paralel/kanal (panjang prima Freeverb + stereo spread `+0,52 ms` R, diskalakan `size` `0,55x..1,45x` dengan interpolasi linear fraksional) -> 4 allpass Schroeder unity-gain seri/kanal (`g = 0,5`) -> **mix wet-only dengan dry selalu unity (`out = dry + wet_gain * wet`, `wet_gain = 0,75 * mix^2`)**, selaras dengan semantik Legacy `EnvironmentalReverb` (sinyal kering tidak pernah turun meski `mix = 1,0`).
- **Cache koefisien transendental (`COEFF_CACHE_EPS = 1e-4`):** seluruh `powf`/`exp`/`sqrt` (`decay_to_rt60_seconds`, dua `cutoff_to_one_pole`, 16 feedback comb `10^(-3*D/RT60)`, dan `energy_norm`) di-cache dan dihitung ulang hanya bila parameter hasil smoothing bergeser melewati `1e-4` atau saat snap tepat ke target. Saat parameter tunak: **`0` panggilan `powf`/`exp`/`sqrt` per frame** (baik di 48 kHz maupun 192 kHz) dengan hasil tunak identik dengan hitungan langsung (`< 1e-12`). Posisi baca delay fraksional `base_samples * size_scale` tetap dihitung per frame (hanya perkalian) agar sweep `size` tetap bebas zipper noise.
- **Batas jujur RT60 & stabilitas:**
  - `decay` `0..1` dipetakan eksponensial ke **`RT60 = 0,20..6,00 dtk`** (`0,20 * 30^decay`) — **sengaja dibatasi maks 6,0 dtk** (bukan 20 dtk seperti `EnvironmentalReverb` Legacy) dengan batas keras koefisien feedback `g = 10^(-3*D/RT60) <= 0,985`, normalisasi energi `sqrt(1 - g^2)/sqrt(8)`, firewall non-finite + flush denormal `< 1e-25` di setiap delay line.
  - Alokasi dilakukan **sekali saja** saat `DspEngine::create()` (~280 KB @ 48 kHz, ~2,2 MB @ 384 kHz); **nol alokasi per buffer**, **nol lock**.
- **Angka terukur (48 kHz & 192 kHz):**
  - **Dry unity persis:** pada impuls dengan pre-delay 150 ms, sampel kering di `t = 0` identik persis (`0,75 -> 0,75`, `-0,50 -> -0,50`, mono & stereo) untuk seluruh `mix = 0,0 / 0,25 / 0,50 / 0,75 / 1,00`.
  - **Kalibrasi RMS wet relatif dry (stereo pink noise 1/f, 4 dtk @ 48 kHz, `wet_gain = 0,75 * mix^2`):**
    - `Aula` pada `mix = 0,25`: **`-25,43 dB`**, `mix = 0,50`: **`-13,38 dB`**, `mix = 1,00`: **`-1,34 dB`**.
    - Kelima preset UI (seluruhnya dalam kisaran ruangan `-18 .. -8 dB`):
      - `Kamar Mandi` (`mix=0,50`): **`-12,17 dB`**
      - `Ruangan Kecil` (`mix=0,45`): **`-14,30 dB`**
      - `Aula` (`mix=0,50`): **`-13,38 dB`**
      - `Gereja` (`mix=0,55`): **`-12,84 dB`**
      - `Plate` (`mix=0,50`): **`-13,26 dB`**
  - **Cache & anti-klik sweep:** `steady_recomputes = 0` pada `48 kHz` & `192 kHz`; saat sweep tajam seluruh 7 knob serentak di tengah sinus `1 kHz` (`0,15` amp): `sweep_max_delta = 0,03166` (`48 kHz`) dan `0,00825` (`192 kHz`), jauh di bawah batas klik `0,18`.
  - RT60 impuls (T30 Schroeder): `decay=0,0 -> 0,229 s` (target 0,20 s), `decay=0,5 -> 1,027 s` (target 1,10 s), `decay=1,0 -> 5,598 s` (target 6,00 s).
  - Pre-delay `0,5` (target `150,0 ms`): onset impuls wet terukur **`150,000 ms`** (frame `7200`).
  - Damping (`damp=1,0` vs `0,0` pada ekor `150..650 ms`): energi `8 kHz` turun **`35,69 dB`** (`-28,58 dB -> -64,26 dB`), sementara `300 Hz` hanya turun **`2,56 dB`**.
  - Input filter (`filter=1,0` vs `0,0` pada wet `8 kHz`): redaman **`19,60 dB`**.
  - `enabled=false` / `mix=0,0`: bit-exact termasuk `-0.0`; `reset_state()` membunuh ekor menjadi tepat `0,0`; `decay=1,0` + drive keras 2 detik lintas `8/48/192 kHz` + injeksi `NaN/±Inf` tetap terhingga dan meluruh.

### 4A.5 Kontrak Umum, Kombinasi Ekstrem & Snapshot V2 (276 Byte)
- **Semua efek ekstrem aktif bersamaan + limiter menyala:** puncak keluaran **`0,891251` (`-1,00 dBFS`)**, `meter.peak_linear = 0,891251` (identik), `clipping_samples = 0`, `limiter_min_gain = 0,0251`.
- **Invarian ukuran buffer:** potongan 1-frame dan chunk prima ganjil (`[1,3,7,13,31,64,19,5]`) vs sekali jalan dengan EQ + Bass + Treble + Loudness + Reverb + Width + Limiter aktif bersamaan -> **identik bit-exact**.
- **Anti-klik tengah sinus (`1 kHz`, `0,15` amp):** lompatan serentak Bass `0->100%`, Treble `0->+12->-12 dB`, Loudness `0->1000->0 mB`, Reverb off->Aula->knob sweep -> `max_sample_delta = 0,03742` (jauh di bawah batas `0,18`).
- **Snapshot V2 (`276 byte`, `version = 2`, `FLAG_REVERB_ENABLED = 1 << 3`, offset `236..276` untuk Bass/Treble/Loudness/7 knob Reverb):**
  - **Keputusan V1 (`236 byte`): ditolak ketat (`STATUS_INVALID_SNAPSHOT`).** Snapshot biner tidak pernah disimpan ke disk (selalu dienkode langsung dari `SharedPreferences` oleh Kotlin yang dibundel dalam APK yang sama dengan `.so`), sehingga penolakan ketat menjamin fallback cepat & jujur bila versi APK dan `.so` pernah tak cocok — bukan diam-diam menolkan efek.
  - Kesesuaian byte-per-byte Rust <-> Kotlin diverifikasi lewat vektor emas FNV-1a 64-bit (`0xab2f17cbfce8d1f6`).

---

## 4B. Tiga Utang Kecil yang Diselesaikan (Terpisah dari Diff DSP)

1. **Backup ZIP V2 (`BackupDialog.kt`, `MainActivity.kt`):**
   - Menyertakan seluruh 9 berkas `SharedPreferences` (6 lama + `shyntax_playlists`, `shyntax_output`, `shyntax_eq_custom_presets`) dan entri `library_cache.json` (bila ada dan valid).
   - Validasi dua fase sebelum mutasi + rollback in-memory jika penulisan gagal di tengah jalan (backup rusak/terpotong tidak meninggalkan keadaan setengah ter-restore).
   - Kompatibel dengan backup V1 lama: berkas pref / `library_cache.json` yang absen pada backup lama **tidak dihapus diam-diam** (data lokal tetap utuh).
   - Sinkronisasi langsung setelah restore lewat `AudioEffectsBridge` (`dispatchResamplerSettings`, `dispatchSettings`, `dispatchLimiterEnabled`, `dispatchDspMode`) + reload state UI di `MainActivity` (catatan batas: perubahan target rate/kualitas resampler berlaku pada track/reconfigure Media3 berikutnya, tanpa perlu restart layanan).
2. **Visualizer Re-Attach (`AudioVisualizerEngine.kt`, `MainActivity.kt`):**
   - `AudioVisualizerController` mengelola re-attach otomatis saat `shyntax_audio/audio_session_id` berubah (via `OnSharedPreferenceChangeListener` yang disimpan kuat dan dilepas di `onDestroy`).
   - Menghormati izin `RECORD_AUDIO` (ditolak -> tidak attach, tidak crash, tidak meminta izin ulang dari jalur session-change); selalu memutus sesi lama sebelum membuat instance baru (maks 1 visualizer hidup); menangani session `0`/negatif dan kegagalan inisialisasi perangkat dengan fail-closed.
3. **Penyelarasan `release.yml` & Skrip Bersama (`scripts/setup-media3-ffmpeg.sh`, `.github/workflows/android.yml`, `.github/workflows/release.yml`):**
   - Logika clone ber-retry, patch `minSdkVersion 26` FFmpeg, build ALAC, dan marker cache dipusatkan ke `scripts/setup-media3-ffmpeg.sh` yang dipanggil oleh `android.yml` dan `release.yml` (termasuk `actions/cache/restore@v4` & `save@v4` di `release.yml`).
   - `release.yml` kini menjalankan `:app:testDebugUnitTest` sebelum merilis APK.
   - Fallback hardcoded `v1.3.2` dihapus: `workflow_dispatch` mewajibkan input `tag` dan langkah awal memvalidasi format tag semver `v*` (gagal cepat dengan pesan jelas jika kosong/tidak valid).
   - `target_commitish` diperbaiki dari `main` ke `${{ github.sha }}` agar dispatch dari cabang lain selalu menautkan rilis & tag ke commit eksak yang dibangun dan diuji.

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

## 6A. Resampler Rust Stateful (`rust-dsp/src/resampler.rs`) — Desain, Angka Terukur & Integrasi

### 6A.1 Desain Filter & Fase Rasional Eksak
- **Arsitektur:** Polyphase FIR **Kaiser-windowed sinc** stateful pada Float32 interleaved (`1..8` kanal, `8..384 kHz`), terpisah penuh di `rust-dsp/src/resampler.rs` tanpa crate eksternal (tetap cocok dengan `cargo --locked`).
- **Pelacakan fase rasional integer (`u64`):** Rasio `output_rate / input_rate` direduksi oleh `gcd(input_rate, output_rate)` menjadi bilangan bulat eksak `P / Q`. Posisi waktu input untuk frame keluaran `m` adalah `t(m) = (m * Q) / P` dengan akumulator `phase_num: u64` modulo `P` — **nol akumulasi error float** dan **nol drift** jangka panjang (terbukti pada aliran 10 detik `441.000 -> 480.000` dan `480.000 -> 441.000` dengan 0 frame drift).
- **Bank fase polyphase:**
  - Untuk `P <= 1536` (mencakup seluruh pasangan rate UI `44.1 / 48 / 88.2 / 96 / 176.4 / 192 kHz` dan kelipatan standar hingga `384 kHz`, mis. `44.1k->48k` hanya `160` fase, `48k->96k` `2` fase, `192k->44.1k` `147` fase), seluruh `P` cabang polyphase diprakomputasi eksak saat `create()`.
  - Untuk rasio non-standar dengan `P > 1536` (mis. `44101 -> 48000`), digunakan tabel oversampled `1024` fase + interpolasi linear antar-fase sementara fase tetap dilacak eksak dalam `u64`.
- **Anti-aliasing (downsampling) & anti-imaging (upsampling):**
  - Cutoff low-pass (siklus per sampel input): `f_c = 0.5 * alpha * min(1.0, output_rate / input_rate)`.
  - Panjang tap diskalakan proporsional terhadap `max(1.0, input_rate / output_rate)` (`half_taps = ceil(base_half_taps * down_ratio)`, dibatasi maksimal `320` / `640` tap) agar pita transisi tetap tajam terhadap Nyquist keluaran — seluruh rasio UI hingga `192k -> 44.1k` Tinggi (`558` tap) tidak terpotong.
  - Jendela Kaiser `I0(beta * sqrt(1 - (d / L)^2)) / I0(beta)` dengan normalisasi DC unity eksak (`sum(h_k) == 1.0`) pada setiap fase.
- **Kontrak real-time, EOS tail & keamanan NaN/Inf:**
  - `history` berukuran tetap `(taps + 512) * channels` dialokasikan sekali saat `create()`; `process`, `drain`, dan `reset` nol alokasi heap dan nol lock.
  - **Rate sama (`in_rate == out_rate`):** passthrough **bit-exact** (menyalin bit mentah `NaN` payload khusus dan `-0.0` tanpa menyentuh nilai, latensi `0`).
  - **Penanganan ekor EOS (`queueEndOfStream`):** `drain()` menyisipkan tepat `L = half_taps` frame nol lookahead sehingga seluruh `N` frame input nyata dikeluarkan lengkap (`total_out = ceil(N * P / Q)`) tanpa memotong ujung lagu, dan `flush()`/`reset()` mengosongkan seluruh riwayat agar tidak ada ekor lagu lama.
  - **Input rusak (`NaN`/`±Infinity`):** disanitasi sebelum masuk ke delay line FIR (`NaN -> 0.0`, `±Inf -> ±1.0`) sehingga riwayat filter tidak pernah teracuni permanen.

### 6A.2 Tabel Kualitas UI & Angka Terukur (`cargo +1.85.0 test --locked`)

| Kualitas UI | Kode | Tap Dasar (up/1:1) | Tap `192k->44.1k` | Kaiser `beta` | Cutoff `alpha` | Latensi `44.1k->48k` | Latensi `192k->44.1k` | Aliasing `96k->48k` (30 kHz, unfiltered 0 dB) | Near-Nyquist `96k->48k` (25.5 kHz) | Aliasing `192k->48k` (36 kHz) | Aliasing `192k->44.1k` (30 kHz) | Imaging `48k->96k` (10 kHz, ZOH 9.38 dB) | Imaging `44.1k->96k` (10 kHz, ZOH 10.66 dB) | Max Passband Ripple (`44.1->48k` / `96->48k`) |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| **Cepat** (`Fast`) | `0` | 24 (`L=12`) | 106 (`L=53`) | `5.65` | `0.860` | 12 fr (`0.272 ms`) | 53 fr (`0.276 ms`) | **65.31 dB** | **66.56 dB** | **73.88 dB** | **69.02 dB** | **65.23 dB** | **69.72 dB** | `0.00616 dB` / `0.01179 dB` (100 Hz–14 kHz) |
| **Seimbang** (`Balanced`) | `1` | 64 (`L=32`) | 280 (`L=140`) | `8.96` | `0.920` | 32 fr (`0.726 ms`) | 140 fr (`0.729 ms`) | **97.32 dB** | **101.60 dB** | **105.32 dB** | **103.02 dB** | **97.95 dB** | **107.07 dB** | `0.00019 dB` / `0.00022 dB` (100 Hz–17 kHz) |
| **Tinggi** (`High`) | `2` | 128 (`L=64`) | 558 (`L=279`) | `11.50` | `0.955` | 64 fr (`1.451 ms`) | 279 fr (`1.453 ms`) | **144.18 dB** | **119.00 dB** | **146.30 dB** | **134.46 dB** | **134.81 dB** | **138.37 dB** | `0.00009 dB` / `0.00009 dB` (100 Hz–19 kHz) |

- **Invarian ukuran buffer:** potongan 1-frame dan chunk ganjil prima (`[1, 2, 3, 5, 7, 13, 19, 31, 64, 127, 257, 513, 17]`) vs sekali jalan **identik bit-exact** (`0 ULP` selisih) pada `44.1->48k`, `96->48k`, dan `192->44.1k`.

### 6A.3 Keputusan Integrasi Media3, Fallback Rate-Benar & Kompromi
1. **Satu sumber default (AUD-10):** `ResamplerSettingsStore` + `ResamplerMode.DEFAULT = OFF ("Nonaktif")`, `48000 Hz`, `"Seimbang"`. Baik `AudioOutputSettingsDialog` maupun `ShyntaxResamplerProcessor` kini memakai sumber tunggal ini sehingga pengguna baru melihat `"Nonaktif"` yang konsisten dan jujur. `"Otomatis"` tetap tersedia dan berfungsi sama (bypass mempertahankan rate sumber).
2. **Probe native di `onConfigure()` sebelum menjanjikan rate ke Media3:**
   - Media3 hanya mengonfigurasi `outputAudioFormat` sekali per format/track. Oleh karena itu, pada mode `Native`, `ShyntaxResamplerProcessor.onConfigure()` memeriksa ketersediaan `.so` dan membuat handle `RustResamplerEngine` **sebelum** mengembalikan `AudioFormat(targetRate, channels, encoding)`.
   - Jika `.so` absen atau `create` gagal saat `onConfigure()`:
     - **PCM 16-bit:** jatuh mulus ke resampler Kotlin pada `targetRate` (`ActiveResamplerEngine.KOTLIN_FALLBACK`) -> rate tetap benar.
     - **Float32:** mengembalikan `AudioFormat.NOT_SET` sehingga Media3 mempertahankan rate sumber asli dalam Float32 penuh (nol kebohongan sample rate, nol penurunan diam-diam ke 16-bit).
3. **Jalur darurat Kotlin untuk kegagalan di tengah aliran (`KotlinEmergencyResampler`):**
   - Jika Rust gagal di tengah lagu (`STATUS_INTERNAL_PANIC`, `UnsatisfiedLinkError`, dll.) **sesudah** `onConfigure()` mengunci `targetRate` di Media3, meneruskan buffer mentah sumber akan membuat lagu berbunyi dengan kecepatan/pitch salah.
   - `ShyntaxResamplerProcessor` segera menutup handle Rust rusak (nol retry per buffer), menyalakan `KotlinEmergencyResampler` (interpolator linear stateful berfase rasional `P/Q` yang mendukung **PCM16 dan Float32**), dan langsung me-resample buffer yang sedang gagal maupun buffer berikutnya pada `targetRate` yang dijanjikan, sambil memperbarui status jujur ke `Kotlin (Darurat)`.
4. **Kompromi format Float32 vs PCM16:**
   - Lagu 24/32-bit yang masuk sebagai `PCM_FLOAT` di-resample dan diteruskan sebagai `PCM_FLOAT` utuh (`Decoder Float32 -> Resampler Rust Float32 -> DSP Rust Float32 -> Limiter Float32 -> Analyzer Float32 -> AudioTrack Float32`) tanpa penurunan bit.
   - Lagu `PCM_16BIT` dipertahankan sebagai `PCM_16BIT` di keluaran resampler (konversi `PCM16 <-> Float32` skala `32768.0` pembulatan simetris `Double`) agar kompatibel penuh dengan perangkat yang tidak menerima output Float32 pada `AudioTrack`; komprominya adalah satu tahap kuantisasi 16-bit (`~-96 dBFS`) di antara resampler Rust dan `RustDspAudioProcessor`.
   - Format `PCM_24BIT` packed, `PCM_32BIT` packed, `PCM_8BIT`, dan passthrough terenkode (`AC-3`/`DTS`) tetap mengembalikan `NOT_SET` dan dilewatkan utuh.
5. **Ganti mode/rate/kualitas di tengah lagu (tanpa merusak live A/B Tahap 4):**
   - Media3 tidak dapat mengubah `outputAudioFormat.sampleRate` di tengah aliran tanpa `configure()` ulang. Oleh karena itu, perubahan `resampler_mode`, `resampler_rate`, `resampler_quality`, atau perpindahan `Legacy <-> Native <-> Bypass` yang memengaruhi resampler tidak dipaksa memutus audio atau berbohong soal rate: resampler aktif tetap menjaga rate aliran berjalan, `ResamplerPendingEvaluator` menandai `pendingReconfigure = true` dengan alasan eksplisit di `HiResAudioDialog`, sementara `RustDspAudioProcessor` + `ShyntaxLimiterProcessor` + `AudioEffectsController` **tetap berpindah mode secara live per buffer** seperti Tahap 4.

### 6A.4 Perbandingan Native vs Legacy (Resampler)

| Aspek | Mode **Legacy** (tetap identik) | Mode **Native (Rust)** | Mode **Bypass** |
|---|---|---|---|
| **Implementasi** | Kotlin lama (`Cepat` nearest tanpa filter; `Seimbang`/`Tinggi` sinc radius 4/12 stateless per buffer) | Rust `Resampler` (`resampler.rs`): polyphase Kaiser windowed-sinc stateful antar-buffer | Tidak aktif (`NOT_SET`, bit-exact) |
| **Format didukung** | **PCM 16-bit saja** (Float32 dilewatkan utuh) | **PCM 16-bit & Float32** (24/32-bit float); format lain dilewatkan utuh | Semua dilewatkan bit-exact |
| **Anti-aliasing / Anti-imaging** | Tidak ada di `"Cepat"`; terbatas & putus fase di batas buffer di `"Seimbang"`/`"Tinggi"` | Terukur 65–146 dB tergantung kualitas; invarian ukuran buffer bit-exact | N/A |
| **Pelacakan fase & drift** | Reset `sourcePosition = 0` di tiap buffer | Rasional integer `P/Q` (`u64`), nol drift jangka panjang | N/A |
| **Fallback jika `.so` absen** | Tidak butuh `.so` | `onConfigure`: PCM16 -> `Kotlin (Fallback)`, Float32 -> `NOT_SET` (rate sumber asli). Mid-stream -> `Kotlin (Darurat)` rate-benar | Tidak butuh `.so` |
| **Status UI (`HiResAudioDialog`)** | Menampilkan `Kotlin (Legacy PCM16)`, rate, kualitas, & pending reconfigure | Menampilkan `Rust (Polyphase Sinc)` / fallback, rate masuk->keluar, kualitas, latensi filter, & pending reconfigure | Menampilkan `Tidak ada (bypass)` |

---

## 7. Daftar Tes (Tahap 2 + 3 + 4 + Resampler + Tahap A)

### Rust (`rust-dsp/src/`: 50 lama + 19 baru = **69 unit test — LULUS LOKAL**)
- **50 tes lama** (Tahap 2 + 3 + Resampler) dipertahankan; 2 tes snapshot di `params.rs` + 1 tes di `lib.rs` diperbarui mengikuti ukuran Snapshot V2 (276 byte).
- **19 tes baru Tahap A (termasuk 5 tes koreksi):**
  - `loudness.rs` (6 tes): 0 mB bit-exact, boost sinyal pelan `-30 dBFS` & kontrol sinyal keras `-3 dBFS`, transisi pelan->keras->pelan nol osilasi/pumping dengan puncak transien `1,0000`, linked stereo 4:1, riak gain bass 50 Hz keras (`0,0054 dB` p-p), dan titik awal `reset()` unity (proteksi awal lagu keras + waktu naik awal lagu pelan + 0 `log10`/`powf` saat tunak pelan + tangkapan langkah 1-sampel).
  - `reverb.rs` (8 tes): disabled/mix=0 bit-exact, RT60 impuls T30 vs knob `decay` + `reset()` ekor nol persis, onset `pre_delay` 150 ms eksak, `damp` (-35,69 dB @8 kHz) & `filter` (-19,60 dB @8 kHz), stabilitas `decay=1,0` lintas `8/48/192 kHz` + pemulihan `NaN/±Inf`, dry unity eksak lintas semua `mix`, kalibrasi RMS wet relatif dry (mix `0,25/0,5/1,0` + 5 preset UI), serta verifikasi cache koefisien (`0` recompute saat tunak 48/192 kHz, sweep bebas klik, kesetaraan tunak `< 1e-12`).
  - `params.rs` (1 tes): vektor emas FNV-1a 64-bit (`0xab2f17cbfce8d1f6`) untuk paritas byte-per-byte Kotlin <-> Rust V2.
  - `engine.rs` (4 tes): respons frekuensi Bass Boost (`40/60/100/250/1k Hz` lintas `25/50/75/100%` + `0%` bit-exact), respons & simetri Treble (`500/2k/6,3k/8k/16k Hz` untuk `±12/±6 dB` + `eq_enabled=false`), Loudness + seluruh efek ekstrem bersamaan + limiter `-1 dBFS` + kecocokan meter, serta invarian ukuran buffer + smoothing anti-klik tengah sinus + pemulihan NaN + penolakan ketat V1/corrupt V2 tanpa mutasi state.

### Kotlin (`app/src/test/`: 94 lama + 10 tes baru = **104 tes PASSED di CI #226, 2 screenshot SKIPPED**)
- **94 tes lama** dipertahankan; 2 tes snapshot di `RustDspBridgeTest.kt` diperbarui dari V1 (236 byte) ke V2 (276 byte) + verifikasi penolakan V1 dan FNV-1a 64-bit byte-per-byte dengan Rust.
- **10 tes baru Tahap A:**
  - `RustDspBridgeTest.kt` (+1): pemetaan UI settings Bass/Treble/Loudness/Reverb 7 knob ke V2 snapshot & sanitasi nilai korup.
  - `DspEngineControllerTest.kt` (+2): efek sesi Android tetap nonaktif di Native saat semua efek Tahap A aktif (dan hidup kembali di Legacy tanpa ganda), serta kejujuran teks status dialog lintas Native/Legacy/Fallback/Bypass.
  - `AppBackupManagerTest.kt` (+3): round-trip Backup ZIP V2 (9 prefs + `library_cache.json` + sinkronisasi live `AudioEffectsBridge`), restore backup V1 lama tanpa menghapus data baru/cache lokal, serta penolakan backup rusak/terpotong tanpa mutasi parsial.
  - `AudioVisualizerControllerTest.kt` (+4): re-attach bersih saat sesi berganti (maks 1 instance aktif), penghormatan izin `RECORD_AUDIO` ditolak tanpa crash/prompt ulang, penanganan session `0`/negatif, serta `stop()`/`release()` dan pemulihan pasca-gagal perangkat.

---

## 8. Verifikasi CI & Yang Masih Menunggu Perangkat Asli

Mesin ini memiliki **Rust `1.85.0` lokal** (`cargo test --locked` -> **69 passed, 0 failed**), namun **tidak memiliki JDK maupun Android SDK**, kompilasi & unit test Kotlin serta cross-compile `aarch64-linux-android` terbukti di CI #226 (run 50633678217, 2026-12-20, hijau sekali jalan 4m54s): 69 tes Rust + 104 tes Kotlin PASSED, BUILD SUCCESSFUL, `.so` 567.800 byte di APK release 14,5 MB dan debug 21,3 MB.

### Perintah Verifikasi di CI
```bash
# 1. Unit test Rust (69 tes = 50 lama + 19 Tahap A — sudah lulus lokal):
cd rust-dsp && cargo +1.85.0 test --locked

# 2. Build .so arm64-v8a + cek 17 simbol JNI (9 DSP + 8 resampler) & 16KB page alignment:
NDK_PATH="/path/to/android-sdk/ndk/26.1.10909125" bash scripts/build-rust-dsp.sh

# 3. Unit test Kotlin (104 tes = 94 lama + 10 baru):
./gradlew :app:testDebugUnitTest

# 4. Build APK debug/release & cek .so di dalam APK:
./gradlew :app:assembleDebug :app:assembleRelease
bash scripts/verify-native-in-apk.sh app/build/outputs/apk/debug/app-debug.apk
bash scripts/verify-native-in-apk.sh app/build/outputs/apk/release/app-release.apk
```

### Masih Menunggu Perangkat Android Asli
1. **Bukti load `.so` nyata pada HP `arm64-v8a`:** membuka `Advanced Audio Analyzer` (`HiResAudioDialog`) untuk memastikan `Library native: Ter-load (Tersedia)`, `Efek Native aktif` tampil benar, dan `Resampler aktif: Rust (Polyphase Sinc)` saat mode Native + Resampler Manual aktif.
2. **Uji dengar & stabilitas efek Native Rust (Tahap A) pada HP asli:**
   - Menguji Bass Boost (`0..100%`), Treble (`-12..+12 dB`), Dynamic Loudness (`0..1000 mB`), dan 5 preset Reverb (`Kamar Mandi`, `Ruangan Kecil`, `Aula`, `Gereja`, `Plate`) + knob sweep live saat musik berjalan; memastikan tidak ada klik, glitch, dropout, atau beban CPU berlebih pada `arm64-v8a` (terutama Reverb 16 comb + 8 allpass pada `192 kHz` bersama resampler Tinggi).
   - Verifikasi seek/ganti track membunuh ekor reverb tanpa bunyi hantu lagu lama.
   - Uji A/B live `Legacy <-> Native <-> Bypass`: memastikan transisi efek sesi Android <-> Rust mulus tanpa efek ganda atau crash (`SIGSEGV`/`SIGILL`).
3. **Uji Visualizer re-attach nyata pada HP asli:** dengan `RECORD_AUDIO` diizinkan, buka Visualizer lalu ganti format/rate/track atau paksa pergantian `audio_session_id` (restart service / pindah output audio) untuk memastikan `android.media.audiofx.Visualizer` nyata pada AudioFlinger benar-benar tersambung ulang dan tidak macet; dan uji dengan `RECORD_AUDIO` ditolak untuk memastikan tidak crash dan tidak memunculkan dialog izin berulang.
4. **Uji Backup ZIP SAF nyata pada HP asli:** ekspor ZIP lewat `CreateDocument`, ubah pengaturan/playlist/cache, lalu pulihkan lewat `OpenDocument` dan pastikan seluruh 9 pref + `library_cache.json` pulih dan efek langsung aktif.
5. **Uji fallback perangkat non-`arm64-v8a` & pengukuran CPU/memori nyata:** memastikan jalur Fallback Legacy tetap mulus.
6. **Tahap selanjutnya (di luar Tahap A):** USB DAC / diagnostik output Tahap 5, dan UI refresh Tahap 6.
