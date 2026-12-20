# Status Pengembangan SHYNTAX AUDIO 2.0

**Terakhir diperbarui:** Tahap 3 (DSP Rust Inti: Biquad EQ, Smoothing Per-Frame, Stereo Width/Balance, Limiter, Meter Post-DSP, Snapshot Berversi & Bridge Kotlin)  
**Branch kerja:** `feature/2.0-rust-dsp`  
**Baseline sebelum sesi ini:** commit `d5330e5` (`docs(2.0): catat bukti CI #219 untuk prototipe Rust/JNI`), CI run `#219` hijau (13 tes Rust, 51 tes Kotlin, `.so` arm64 di kedua APK).

---

## 1. Ringkasan Status per Tahap

| Tahap | Fokus | Status | Catatan |
|---|---|---|---|
| **Tahap 0** | Audit kode aktual, processor chain, lifecycle efek, SharedPreferences, CI/Media3/FFmpeg/signing, isu prioritas | **Selesai** | Didokumentasikan di `docs/shyntax-2.0/AUDIT_TAHAP_0.md`. |
| **Tahap 1 (Bagian 1)** | Pemisahan analyzer/meter PCM (`AUD-01`, `AUD-02`) + unit test | **Selesai & terverifikasi CI (#217)** | Commit `8c78486` (26 tes PASSED). |
| **Tahap 1 (Bagian 2)** | Kepemilikan EQ/DSP di `PlaybackService` (`AUD-03`, bagian `AUD-08`/`AUD-11`) + Limiter `PCM_FLOAT` & toggle live (`AUD-04`) | **Selesai & terverifikasi CI (#218)** | Commit `52cf0e8` (44 tes Kotlin PASSED). |
| **Tahap 2** | Prototipe crate `rust-dsp` + JNI bridge + build `.so` (`arm64-v8a`) di CI + safe fallback | **Selesai & terverifikasi CI (#219)** | Commit `68ec1b0`: 13 tes Rust + 51 tes Kotlin PASSED, `.so` arm64 337.920 byte ada di APK debug & release. |
| **Tahap 3 (Inti, tanpa Resampler)** | Mesin DSP Rust nyata (biquad RBJ, Graphic 31/10 & Parametric 5, smoothing per-frame, stereo width/balance, limiter, meter post-DSP, snapshot V1, bridge Kotlin) | **Implementasi selesai, menunggu verifikasi CI** | Belum dijalankan lokal (mesin tanpa JDK/Android SDK/Rust). Belum di-wire ke playback (`PlaybackService`/Media3/UI). Resampler dijadwalkan sesi berikutnya. |

---

## 2. Arsitektur Rantai DSP Tahap 3

### 2.1 Struktur Modul `rust-dsp/src/`
- `biquad.rs`: Biquad RBJ Audio EQ Cookbook (`Peaking`, `LowShelf`, `HighShelf`, `LowPass`, `HighPass`, `Bypass`), koefisien `f64`, verifikasi stabilitas Schur-Cohn (`|a2| < 1` dan `|a1| < 1 + a2`), dan state per kanal Transposed Direct Form II (`TDF-II`) dengan flush denormal (`< 1e-30`) serta pemulihan non-finite.
- `params.rs`: Konstanta UI (`GRAPHIC_31_FREQS_HZ`, `GRAPHIC_10_FREQS_HZ`, `DEFAULT_PARAMETRIC_FREQS_HZ`, rentang gain/frekuensi/Q/limiter), struct `DspParams`, validasi ketat, dan codec biner V1 (`236 byte`, little-endian).
- `stereo.rs`: Pemrosesan stereo width + balance khusus 2 kanal (`frame.len() == 2`), per-frame smoothed.
- `limiter.rs`: Peak limiter linked-channel (`-1 dBFS` = `0.8912509`, attack seketika, release eksponensial `50 ms`), konsisten dengan `ShyntaxLimiterProcessor.kt`.
- `meter.rs`: Akumulator post-DSP tanpa alokasi heap (`peak_linear`, `rms_linear`, `peak_dbfs`, `rms_dbfs`, `limiter_min_gain`, `clipping_samples` pada `|x| >= 0.999` atau `±Inf`, `sample_count`) + encoder V1 (`40 byte`, little-endian).
- `engine.rs`: `DspEngine` yang menyatukan seluruh rantai pemrosesan dan mempertahankan kompatibilitas API Tahap 2 (`set_enabled`, `set_gain`).
- `lib.rs`: Lapisan JNI dengan `catch_unwind` di semua 9 fungsi ekspor dan helper pure-Rust yang diuji di host.

### 2.2 Urutan Pemrosesan per Frame (`Float32` Interleaved)
```text
Input PCM (Float32 interleaved)
  ├── if !enabled -> BYPASS TOTAL bit-exact (buffer tidak dibaca/ditulis, meter diam)
  ├── if enabled && is_settled_neutral() -> pass-through bit-exact (buffer tidak ditulis, meter observasi read-only)
  └── jalur aktif (per frame, 0 alokasi heap, 0 I/O, 0 logging):
        1. Sanitasi non-finite (NaN -> 0.0, +Inf -> 1.0, -Inf -> -1.0)
        2. Preamp smoothed (-12..+12 dB) [+ legacy_gain Tahap 2 jika != 1.0]
        3. EQ: Graphic 31 band ATAU Graphic 10 band ATAU Parametric 5 band (band flat dilewati)
        4. Stereo Width (Mid/Side) -> Balance (attenuation-only) [khusus 2 kanal]
        5. Peak Limiter linked-channel (-1 dBFS, instant attack, 50 ms release)
        6. Meter post-DSP (peak, RMS, clipping, limiter min gain)
```

### 2.3 Kompatibilitas API Tahap 2 & Perubahan Signature
- Seluruh 5 fungsi JNI Tahap 2 (`nativeCreate`, `nativeSetEnabled`, `nativeSetGain`, `nativeProcess`, `nativeDestroy`) dan kode status `0..-10` dipertahankan persis.
- Perilaku `set_gain(linear)` dipertahankan sebagai trim linear segera (`legacy_gain`, terpisah dari `preamp_db` yang di-smooth) agar seluruh 13 tes Tahap 2 — termasuk bypass bit-exact, sanitasi `NaN/±Inf`, normalisasi `-0.0`, dan validasi rentang gain — tetap lulus tanpa melemahkan satu pun asersi.
- **Satu perubahan signature Rust internal:** `DspEngine::process(&mut self, ...)` dan `DspEngine::process_bytes_ne(&mut self, ...)` berubah dari `&self` menjadi `&mut self` karena Tahap 3 stateful (delay line biquad, smoother, envelope limiter, dan meter). Di tes Tahap 2 `bypass_when_gain_is_exactly_one_is_bit_exact`, hanya deklarasi lokal berubah menjadi `let mut engine`.

---

## 3. Keputusan Numerik & Alasan Desain

| Aspek | Keputusan | Alasan |
|---|---|---|
| **Biquad & Form** | Rumus RBJ Audio EQ Cookbook dalam `f64`, bentuk **Transposed Direct Form II (TDF-II)**, shelf terparameterisasi `Q` (`β = 2√A·α`). | TDF-II stabil untuk frekuensi rendah di sample rate tinggi (20 Hz @ 384 kHz) dalam `f64`, dan untuk filter peaking/shelf `0 dB` (`b0=1, b1=a1, b2=a2`), steady-state delay line TDF-II adalah **tepat `z1=0, z2=0`** untuk sinyal apa pun. Parameterisasi `Q` menghindari akar negatif rumus `S` untuk seluruh rentang `Q ∈ [0.3, 4.0]`. |
| **Aturan Nyquist (`0.48 * fs`)** | Batas atas frekuensi filter: `f_max = 0.48 * sample_rate` (`0.96 * Nyquist`), `f_min = 10 Hz`. **Graphic EQ:** band dengan `freq_hz > 0.48 * fs` **dilewati** (dipaksa flat `0 dB`). **Parametric EQ & API `BiquadCoeffs::design`:** frekuensi **di-clamp** ke `[10 Hz, 0.48 * fs]`. | Pada `44.1 kHz`, `0.48 * 44100 = 21.168 Hz` sehingga band graphic ke-31 (`20 kHz`) tetap terrepresentasikan dan stabil. Pada `8 kHz` (`f_max = 3.840 Hz`), 8 band graphic `4..20 kHz` dilewati alih-alih di-clamp ke frekuensi yang sama — mencegah penumpukan gain hingga `+96 dB` di Nyquist. Parametric di-clamp agar filter pilihan pengguna (termasuk LPF/HPF) tidak meledak saat berpindah ke sample rate rendah. |
| **Q Graphic EQ** | **31-band (1/3 oktaf):** `Q = 2^(1/6) / (2^(1/3) - 1) ≈ 4.3185`. **10-band (1 oktaf):** `Q = √2 ≈ 1.4142`. | Rumus bandwidth oktaf standar `Q = √(2^BW) / (2^BW - 1)` membuat band bersebelahan berpotongan tepat di titik tengah geometris (-3 dB bandwidth = jarak antar-band). |
| **Flat Skip & Higienitas Delay Line** | Band peaking/shelf dilewati (`bypassed = true`, nol CPU, nol pembulatan) saat `gain_db` sudah menetap di `0.0 dB`, dan `z1 = z2 = 0.0` direset. Saat dinyalakan lagi di tengah lagu, gain merambat mulus dari `0 dB` dengan `z1=z2=0`. | Karena steady-state TDF-II pada `0 dB` identik `0`, menyalakan band di tengah sinus dari `z1=z2=0` tidak menghasilkan klik sedikit pun. Saat dimatikan ke `0 dB`, `gain_db` merambat sampai `< 1e-4 dB` (state sudah meluruh ke `< ~3e-6` / `-110 dB`) sebelum masuk flat-skip. Filter `LowPass`/`HighPass` tidak flat pada `0 dB`, jadi bypass-nya memakai smoother `wet` `0..1`. |
| **Smoothing Parameter** | One-pole eksponensial **per-frame** (`τ = 10 ms`, `α = 1 - exp(-1 / (fs * 0.010))`) untuk `preamp_linear`, `gain_db`/`freq_hz`/`q`/`wet` tiap band aktif, `width`, dan `balance`. Koefisien biquad hanya dihitung ulang pada band yang sedang berubah. | **Invarian ukuran buffer secara matematis (bit-exact):** setiap frame menjalankan urutan operasi identik terlepas dari ukuran potongan buffer (termasuk 1 frame saat transisi aktif). Mencapai 99% dalam ~46 ms; lonjakan `0 -> +12 dB` di puncak sinus 1 kHz menghasilkan delta per sampel lebih kecil dari kemiringan alami sinus steady-state. |
| **Hukum Stereo Width & Balance** | Khusus 2 kanal (1 & 3..8 kanal lewat apa adanya). Urutan: **Width dulu, lalu Balance**. **Width (`w ∈ [0,1]`):** Mid/Side **constant-power** dengan rasio `r = 1 + 0.5w`, `g_M = √(2/(1+r²))`, `g_S = r·g_M` (`g_M² + g_S² = 2`). **Balance (`b ∈ [-1,1]`):** linear **attenuation-only** (`b >= 0 => g_L = 1 - b, g_R = 1`; `b < 0 => g_L = 1, g_R = 1 + b`). | Pada `w = 1.0` (100%): rasio Side/Mid naik `1.5×` (+3.52 dB), daya stereo tak berkorelasi tepat `0 dB`, sinyal mono tetap utuh (`g_M ≈ 0.7845`, -2.11 dB — tidak pernah hilang), dan gain puncak terburuk anti-fase terikat `<= 1.1767` (+1.41 dB — tidak meledak). Balance attenuation-only tidak pernah menambah clipping, dan posisinya sesudah width menjamin `balance = ±1.0` membisukan kanal lawan ke tepat `0.0`. |
| **Limiter** | Ceiling default `-1 dBFS` (`0.8912509`), linked-channel max-peak, attack seketika, release eksponensial `50 ms` (`exp(-1 / (fs * 0.050))`), disable mereset gain ke `1.0`. | Konsisten persis dengan `ShyntaxLimiterProcessor.kt` agar perilaku Tahap 4 dapat dibandingkan langsung. |
| **Pemetaan 10-Band** | Di `RustDspParams.fromAudioEffectSettings`, saat `eqBandCount == 10`, slot `0..9` diambil dari `eqLevels[(i * 30 / 9).coerceIn(0, 30)]` (indeks `0, 3, 6, 10, 13, 16, 20, 23, 26, 30`), slot `10..30` dinolkan. | Meniru persis `NativeEqEngine.applyGraphic` dan `AudioEffectSettings.hasNonFlatEq`. |

---

## 4. Kontrak JNI, Snapshot V1 & Kode Status

Simbol C ekspor `libshyntax_rust_dsp.so` (9 simbol diverifikasi oleh `scripts/build-rust-dsp.sh`):
- Tahap 2: `nativeCreate`, `nativeSetEnabled`, `nativeSetGain`, `nativeProcess`, `nativeDestroy`
- Tahap 3:
  - `nativeApplySnapshot(handle: Long, snapshot: ByteBuffer, byteLength: Int): Int` — menerima direct `ByteBuffer` V1 (`236 byte`, little-endian) utuh per update parameter.
  - `nativeReadMeter(handle: Long, outBuffer: ByteBuffer, byteLength: Int): Int` — menulis payload meter V1 (`40 byte`, little-endian) ke direct `ByteBuffer`.
  - `nativeResetMeter(handle: Long): Int` — mereset akumulator peak/RMS/clipping/limiter min gain.
  - `nativeResetState(handle: Long): Int` — mengosongkan delay line biquad, mereset limiter/meter, dan snap smoother ke target aktif (untuk seek/ganti lagu).

Kode status baru:
- `-11` (`STATUS_INVALID_SNAPSHOT`): panjang salah, versi bukan `1`, bit flag tak dikenal, kode `eq_mode`/`filter_type` tidak valid, atau float `NaN`/`±Inf`/di luar rentang. Penolakan bersifat atomik (state mesin tidak berubah sama sekali).

### Sinkronisasi & Prasyarat Wajib Sebelum Tahap 4 (Kejujuran Arsitektur)
- Jalur `process` di Rust sudah bebas alokasi heap, bebas I/O/logging, bebas `unsafe` di seluruh DSP, dan dilindungi `catch_unwind` di batas JNI.
- **Namun `RustDspEngine` di Kotlin masih memakai `synchronized(lock)` dari Tahap 2** untuk melindungi `applyParams`, `readMeter`, `process`, dan `close`.
- **Kenapa belum cukup untuk Tahap 4:** begitu `RustDspEngine` di-wire ke audio callback Media3, panggilan `applyParams()` / `readMeter()` dari UI thread akan memperebutkan lock yang sama dengan audio thread, sehingga berisiko priority inversion dan audio underrun/glitch saat slider digeser.
- **Yang wajib diganti di awal Tahap 4:** pindahkan handoff parameter ke slot lock-free SPSC/triple-buffer (atau seqlock buffer tetap `[u8; 236]` atomik) dan publish meter lewat slot atomik di dalam handle Rust, serta ganti mutual exclusion `process` dengan read-side handle pinning (refcount / `ReentrantReadWriteLock.readLock` hanya terhadap `close()`) agar `applyParams`/`readMeter` tidak pernah memblokir `process()`.

---

## 5. Daftar Tes & Toleransi Numerik

### Rust (`rust-dsp/src/`: 38 unit test total = 13 Tahap 2 + 25 Tahap 3)
- `biquad.rs` (5 tes baru):
  - Peaking +6/-6 dB (`±0.05 dB` di pusat, `< 0.1 dB` jauh dari pusat — mengizinkan leakage jendela sinus hingga).
  - LowShelf +6 dB @50 Hz & HighShelf -6 dB @12 kHz (`±0.25 dB` untuk slope shelf terbatas 2 oktaf dari corner, `< 0.1 dB` sisi lawan).
  - LowPass & HighPass Butterworth (`< 0.1 dB` passband, `-3.01 ± 0.1 dB` di cutoff, `< -30 dB` stopband).
  - Sapuan stabilitas Schur-Cohn di `8, 44.1, 48, 96, 384 kHz` termasuk frekuensi melampaui Nyquist, plus aturan representabilitas `0.48 * fs`.
  - Pemulihan `BiquadState` dari `NaN`/`±Inf`.
- `params.rs` (2 tes baru): round-trip snapshot V1 (`236 byte`) dan penolakan panjang salah, versi salah, flag tak dikenal, enum salah, `NaN`, serta nilai di luar rentang.
- `stereo.rs` (2 tes baru): preservasi mono & batas puncak width 100% (`<= 1.18`, rasio S/M `1.5 ± 1e-5`), serta balance hard-right (`L == 0.0` meski width 100%) dan pass-through 1-ch & 4-ch.
- `limiter.rs` (3 tes baru): di bawah ambang identik, di atas ambang tidak pernah melewati ceiling (`+1e-6`), linked attenuation, verifikasi kurva release 50 ms (`±1e-3`) dan pemulihan penuh (`> 0.9999`), serta pemulihan input `NaN`/`±Inf`.
- `meter.rs` (1 tes baru): cocok dengan nilai analitik sinus 0.5 peak (`±1e-5`), RMS (`±1e-4`), dBFS (`±0.01 dB`), dan reset.
- `engine.rs` (9 tes Tahap 2 dipertahankan + 11 tes baru):
  - Respons frekuensi Graphic 31-band & 10-band (`±0.1 dB` pusat, `< 0.1–0.2 dB` jauh).
  - Parametric Q rendah (`0.5`) vs tinggi (`4.0`) + shelf & pass filter lewat `DspEngine`.
  - Aturan Nyquist 8 kHz (band 4..20 kHz dilewati -> `< 1e-4 dB` di 3 kHz; band 1 kHz tetap `+6 ± 0.15 dB`).
  - Flat = bit-exact netral, bypass = bit-exact termasuk payload `NaN`/`-0.0` & meter tidak bergerak, silence tetap exact `0.0`, DC tetap terbatas & ditolak HPF (`< 1e-3`).
  - Limiter lewat engine (below threshold identik, above threshold `<= ceiling + 1e-6`, pemulihan `< 1e-3`).
  - Smoothing lonjakan besar `0 -> +12 dB` dan `+12 -> 0 dB` di puncak sinus 1 kHz (`max_delta < 0.14` vs klik tanpa smoothing `~0.598`, gain akhir `+12 ± 0.15 dB`).
  - Stabilitas sapuan ekstrem (semua +12, semua -12, zigzag, parametric Q ekstrem) di `8, 44.1, 48, 384 kHz`.
  - Invariansi ukuran buffer **bit-exact** (1 frame, potongan ganjil `[1,3,7,13,29,64,17,5]`, dan sekali jalan) baik saat transisi smoothing aktif maupun statis, termasuk meter identik.
  - Independensi kanal stereo (`R == 0.0` eksak saat sinyal hanya di L dengan EQ aktif).
  - Pemulihan buffer rusak (`NaN`/`±Inf`) di jalur penuh EQ+stereo+limiter dan konvergensi ulang ke respons referensi (`±0.15 dB`).
  - Akurasi meter post-DSP (`±1e-3`) dan penolakan atomik snapshot rusak.
- `lib.rs` (4 tes Tahap 2 dipertahankan + 1 tes baru): validasi handle & round-trip snapshot/meter/reset.

### Kotlin (`RustDspBridgeTest.kt`: 13 unit test total = 7 Tahap 2 + 6 Tahap 3)
- Pemetaan `AudioEffectSettings -> RustDspParams` untuk Graphic 31-band, Parametric 5-band, Graphic 10-band (`i * 30 / 9`), dan sanitasi input rusak (`NaN`/`Inf`/list pendek).
- Layout biner codec snapshot V1 (`236 byte`, little-endian) + penolakan parameter rusak.
- Decoder meter V1 (`40 byte`) + penolakan versi/panjang salah + `limiterGainReductionDb`.
- Validasi & jalur safe fallback `LinkageError` pada seluruh method Tahap 3 di `RustDspEngine`.

---

## 6. Yang Sengaja Belum Dikerjakan & Batas Tahap 3

- **Tidak di-wire ke playback:** `PlaybackService.kt`, rantai Media3, `ShyntaxLimiterProcessor.kt`, `ShyntaxAnalyzerProcessor.kt`, `ShyntaxResamplerProcessor.kt`, `NativeEqEngine.kt`, `NativeDspEngine.kt`, `AudioEffectsController.kt`, dan seluruh UI tidak disentuh. Bunyi aplikasi tidak berubah sama sekali; integrasi masuk **Tahap 4**.
- **Resampler:** belum masuk sesi ini; dijadwalkan sebagai modul terpisah pada sesi berikutnya (masih bagian persiapan sebelum/berdampingan dengan Tahap 4).
- **Bass boost, treble, loudness enhancer, dan reverb:** masih tetap efek Android legacy (`NativeDspEngine`/`NativeEqEngine`) dan belum tercakup di mesin Rust Tahap 3.
- **Sisa hutang lama:** drift `release.yml` (`AUD-06`), deteksi rute audio heuristik (`AUD-07`), dan auto re-attach `AudioVisualizerEngine` (`AUD-11`) tetap terbuka sesuai tahap masing-masing.

---

## 7. Verifikasi & Perintah yang Belum Bisa Dijalankan Lokal

Mesin ini **tidak memiliki JDK, Android SDK, maupun toolchain Rust**, sehingga **tidak ada tes Rust maupun Kotlin yang diklaim lulus secara lokal**. Hanya verifikasi numerik rumus RBJ, stabilitas, dan smoothing yang disimulasikan via `python3`, diikuti audit manual seluruh berkas Rust dan Kotlin serta validasi sintaks `bash -n scripts/build-rust-dsp.sh`.

Perintah yang harus dibuktikan di CI / mesin ber-toolchain:
```bash
# 1. Unit test Rust murni (38 tes = 13 Tahap 2 + 25 Tahap 3):
cd rust-dsp && cargo +1.85.0 test --locked

# 2. Build .so arm64-v8a + verifikasi 9 simbol JNI & 16KB page alignment:
NDK_PATH="/path/to/android-sdk/ndk/26.1.10909125" bash scripts/build-rust-dsp.sh

# 3. Unit test Kotlin (57 tes = 51 lama + 6 baru):
./gradlew :app:testDebugUnitTest

# 4. Build APK debug/release & verifikasi .so arm64 di dalam APK:
./gradlew :app:assembleDebug :app:assembleRelease
bash scripts/verify-native-in-apk.sh app/build/outputs/apk/debug/app-debug.apk
bash scripts/verify-native-in-apk.sh app/build/outputs/apk/release/app-release.apk
```

### Menunggu Perangkat Android Asli (`arm64-v8a` & non-`arm64-v8a`)
- Load `libshyntax_rust_dsp.so` dan eksekusi panggilan JNI (termasuk 4 fungsi Tahap 3) di perangkat Android `arm64-v8a` nyata.
- Verifikasi safe fallback (`NativeLoadStatus.Unavailable`) di perangkat non-`arm64-v8a`.
- Pengukuran CPU/latency/dropout aktual saat Tahap 4 menghubungkan mesin Rust ke playback Media3.
