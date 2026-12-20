# Tahap 7 — Kesiapan Beta (Verifikasi CI & Audit)

Dokumen ini merangkum audit awal di `feature/2.0-rust-dsp` (baseline commit `fa45bb7`, CI #241 hijau: 153 tes Kotlin + 69 tes Rust, 2 tes screenshot `@Ignore`) serta pekerjaan kesiapan beta untuk **`2.0.0-beta.1` (`versionCode = 21`)**. Mode **Native (Rust) tetap opt-in** (`DspProcessingMode.DEFAULT = LEGACY`). Tes perangkat nyata Tahap 6 dinyatakan lulus oleh pemilik.

---

## 1. Audit Awal (Baseline `fa45bb7`)

### 1.1 Tes DSP Numerik yang Sudah Ada (`rust-dsp`, 69 tes)
- **Bypass bit-exact:**
  - `engine::tests::bypass_when_disabled_is_bit_exact_including_nan_payload_and_neg_zero`
  - `engine::tests::bypass_when_gain_is_exactly_one_is_bit_exact`
  - `engine::tests::flat_is_bit_exact_neutral_silence_stays_silence_and_dc_is_bounded`
  - `resampler::tests::same_rate_bypass_is_bit_exact_including_nan_payload_and_neg_zero`
  - `loudness::tests::zero_mb_is_bit_exact_including_neg_zero`
  - `reverb::tests::disabled_and_zero_mix_are_bit_exact_including_neg_zero`
- **RBJ / EQ (`biquad.rs` & `engine.rs`):**
  - `biquad::tests::peaking_filter_matches_requested_gain_at_center_and_is_flat_far_away`
  - `biquad::tests::shelf_filters_boost_or_cut_only_on_the_target_side`
  - `biquad::tests::low_pass_and_high_pass_attenuate_stopband_and_hit_minus_3db_at_cutoff`
  - `biquad::tests::nyquist_clamping_and_extreme_sample_rates_remain_strictly_stable`
  - `biquad::tests::biquad_state_recovers_from_non_finite_samples`
  - `engine::tests::graphic_31_and_10_band_frequency_response_matches_requested_gain`
  - `engine::tests::parametric_eq_respects_low_and_high_q_and_shelf_pass_topologies`
  - `engine::tests::eight_khz_skips_unrepresentable_graphic_bands_instead_of_stacking_at_nyquist`
  - *Celah yang diisi:* belum ada verifikasi langsung respons domain-waktu melawan kurva analitik $|H(e^{j\omega})|$ dari koefisien RBJ lintas frekuensi/gain/topologi dan kaskade multi-band EQ.
- **Limiter (`limiter.rs` & `engine.rs`):**
  - `limiter::tests::below_threshold_samples_are_unchanged`
  - `limiter::tests::above_threshold_never_exceeds_ceiling_and_releases_after_transient`
  - `limiter::tests::non_finite_inputs_do_not_poison_limiter_state`
  - `engine::tests::limiter_in_engine_caps_above_threshold_and_recovers_after_transient`
  - `engine::tests::loudness_and_all_effects_extreme_with_limiter_respect_minus_1_dbfs_and_match_meter`
  - *Celah yang diisi:* unit test `PeakLimiter` baru menguji satu frame transien; ditambah test vector overdrive beragam (+24 dBFS sine, hard step, pembalikan polaritas, lonjakan asimetris L/R) lintas 44.1/48/96/192 kHz.
- **Resampler alias & imaging (`resampler.rs`):**
  - `resampler::tests::downsampling_aliasing_attenuation_is_measured_and_distinct_per_quality` (Fast >= 55 dB, Balanced >= 85 dB, High >= 105 dB pada 96k->48k, 192k->48k, 192k->44.1k)
  - `resampler::tests::upsampling_imaging_suppression_is_measured_and_distinct_per_quality` (Fast >= 55 dB, Balanced >= 85 dB, High >= 105 dB pada 48k->96k, 44.1k->96k, 44.1k->192k)
  - `resampler::tests::near_nyquist_aliasing_and_multichannel_independence_are_verified`
  - *Status:* sudah terukur lengkap dengan angka dB eksplisit — tidak diduplikasi.
- **Reverb (`reverb.rs`):**
  - `reverb::tests::impulse_rt60_tracks_decay_knob_and_flush_kills_tail_to_exact_zero` (T30 RT60 untuk decay 0.0 / 0.5 / 1.0 terhadap target 0,20s / 1,10s / 6,00s)
  - `reverb::tests::pre_delay_is_measurable_from_impulse_onset`
  - `reverb::tests::damp_reduces_high_frequency_energy_in_reverb_tail`
  - `reverb::tests::max_decay_extreme_knobs_and_corrupt_inputs_stay_bounded_and_recover`
  - *Celah yang diisi:* ditambah verifikasi penurunan energi ekor reverb secara monoton kasar lintas jendela RMS berurutan untuk tiga nilai `decay`.

### 1.2 Pemetaan Tes Migrasi (`app/src/test`)
| Kasus Migrasi | Tes yang Sudah Ada | Tambahan Tahap 7 |
|---|---|---|
| StringSet URI pustaka lama (`track_uris`, `scanned_track_uris`) | `LibraryCacheTest.mergeLegacyUrisCombinesBothSourcesWithoutDuplicatesOrBlanks`, `planRestoreSelectsCorrectPathAcrossCacheAndLegacyCombinations` | `LibraryCacheTest.migratesLegacySharedPreferencesStringSetsWhenCacheIsMissingCorruptOrUnknownVersion` (membaca langsung dari `SharedPreferences` `shyntax_library` & `shyntax_folders` bersama `LibraryCacheStore.read`) |
| Preferensi EQ lama tanpa `parametric_*` / `band_count` (dan DSP tanpa `dsp_mode`/reverb) | Belum ada khusus upgrade format lama | `AudioEffectSettingsStoreTest.upgradesLegacyEqAndDspPrefsWithoutParametricBandCountOrDspMode` & `sanitizesCorruptAndOutOfRangeLegacyPrefsWithoutCrashing` |
| Cache JSON rusak / terpotong | `LibraryCacheTest.decodeHandlesEmptyTruncatedCorruptAndTrailingGarbageSafely`, `storeReadReturnsMissingWhenAbsentAndCorruptWhenFileIsTruncated`, `AppBackupManagerTest.corruptCacheOrTruncatedZipFailsCleanlyWithoutLeavingPartialState` | Diuji pula fallback-nya ke StringSet lama pada tes disk di `LibraryCacheTest` |
| Versi cache / backup tak dikenal | `LibraryCacheTest.decodeRejectsUnknownOrInvalidVersionsSafely`, `AppBackupManagerTest.corruptCacheOrTruncatedZipFailsCleanlyWithoutLeavingPartialState` (`schemaVersion = 99`) | Diuji pula berkas disk `{"version":99,"tracks":[]}` -> `Corrupt` -> fallback `MigrateLegacy` di `LibraryCacheTest` |
| Backup ZIP V1 -> V2 | `AppBackupManagerTest.restoringLegacyV1BackupSucceedsAndPreservesExistingPlaylistsOutputCustomPresetsAndCache` | Sudah cukup |

### 1.3 Signing (Verifikasi dari Berkas, Tanpa Mengakses Nilai Secret)
- `app/build.gradle.kts` mendefinisikan `signingConfigs["release"]` dari `ANDROID_KEYSTORE_PATH`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`, `ANDROID_KEY_PASSWORD` dan memasangnya pada `buildTypes["release"]`.
- `.github/workflows/android.yml` dan `.github/workflows/release.yml` mendekode `secrets.ANDROID_KEYSTORE_BASE64` ke `$RUNNER_TEMP/shyntax-release.jks` (`chmod 600`), memverifikasi alias dengan `keytool -list`, dan menandatangani `:app:assembleRelease` (`release.yml` memverifikasi hasil dengan `apksigner verify --verbose`).
- Tidak ada berkas `.jks`/`.keystore` yang tersimpan di repositori.

### 1.4 Versi
- Baseline audit: `versionCode = 20`, `versionName = "1.6.0"`.
- Setelah Tahap 7 (`app/build.gradle.kts`): **`versionCode = 21`**, **`versionName = "2.0.0-beta.1"`**.

---

## 2. Tambahan Test Vector DSP (`rust-dsp`)
Ditambahkan 4 tes numerik deterministik (tanpa duplikasi tes lama):
1. `biquad::tests::measured_frequency_response_matches_rbj_analytic_magnitude_across_types_and_gains`: membandingkan gain sinus domain-waktu melawan $|H(e^{j\omega})|$ analitik RBJ pada Peaking (+12/+6/-6/-12 dB), LowShelf/HighShelf (+/-6 dB), LowPass, dan HighPass di 8 frekuensi (60 Hz–12 kHz, toleransi +/-0,05 dB di atas -25 dB, +/-0,20 dB hingga -45 dB).
2. `engine::tests::eq_engine_cascade_measured_response_matches_product_of_rbj_transfer_functions`: memverifikasi respons terukur kaskade 5-band Parametric EQ + preamp pada `DspEngine` melawan hasil kali $\prod |H_i(e^{j\omega})|$ di 8 frekuensi (60 Hz–14 kHz, toleransi +/-0,08 dB).
3. `limiter::tests::ceiling_is_never_exceeded_across_loud_waveforms_and_sample_rates`: memverifikasi setiap sampel keluaran `PeakLimiter` tetap `<= -1 dBFS + 1e-6` serta stereo-linked pada overdrive +24 dBFS, hard step, pembalikan polaritas, dan lonjakan asimetris lintas 44.1/48/96/192 kHz.
4. `reverb::tests::impulse_tail_energy_decays_monotonically_across_coarse_windows`: memverifikasi energi RMS ekor impuls menurun monoton per jendela waktu kasar (80–300 ms) untuk `decay = 0.20, 0.50, 0.85` dengan total peluruhan memadai.

---

## 3. Benchmark DSP di CI (`rust-dsp` + `scripts/build-rust-dsp.sh`)
Ditambahkan modul `bench_dsp` di `rust-dsp/src/lib.rs` (bukan `#[ignore]`):
- `bench_dsp::bench_full_dsp_chain_eq_effects_limiter_48k_stereo`: rantai penuh 48 kHz stereo (31-band Graphic EQ seluruh band aktif + Bass Boost + Treble + Loudness + Reverb + Stereo Width + Limiter) selama 2,0 detik audio dalam blok 1024 frame.
- `bench_dsp::bench_resampler_high_44k1_to_96k_stereo`: resampler `High` (128-tap polyphase sinc) 44,1 -> 96 kHz stereo selama 2,0 detik audio.

`scripts/build-rust-dsp.sh` kini menjalankan:
1. `cargo +1.85.0 test --locked` (seluruh 75 tes unit + benchmark pada profil debug), dilanjutkan
2. `cargo +1.85.0 test --release --locked bench_dsp -- --nocapture --test-threads=1` agar angka `ns/frame` dan `x realtime` profil **release** tercetak jelas di log CI tanpa perebutan thread.

Batas anti-regresi longgar agar tidak flaky pada runner CI bersama:
- Profil release: `>= 10x realtime` untuk rantai penuh 31-band+Reverb (pengukuran lokal host ini: **~635 ns/frame / ~32,8x realtime**), dan `>= 20x realtime` untuk resampler High 44.1->96k (pengukuran lokal host ini: **~223 ns/in-frame, ~102,5 ns/out-frame / ~101,7x realtime**).
- Profil debug (saat `cargo test` biasa): `>= 0,5x realtime` (pengukuran lokal host ini: 4,2x dan 7,0x).

---

## 4. Keputusan ABI (`arm64-v8a`, `armeabi-v7a`, `x86_64`)
- `scripts/setup-media3-ffmpeg.sh` membangun Media3 FFmpeg ALAC untuk 4 ABI standar (`armeabi-v7a`, `arm64-v8a`, `x86`, `x86_64`), dan `app/build.gradle.kts` tidak membatasi `abiFilters`.
- `rust-dsp` murni Rust (dependensi hanya `jni = "=0.21.1"`, tanpa crate C/`cc`, tanpa asumsi pointer 64-bit karena `handle` dikonversi aman melalui `usize` dan `is_null()`).
- `scripts/build-rust-dsp.sh` digeneralisasi bersih untuk membangun ketiga ABI target:
  - **`arm64-v8a`** (`aarch64-linux-android`, linker `aarch64-linux-android26-clang`, `-Wl,-z,max-page-size=16384` untuk Android 15 16KB page).
  - **`armeabi-v7a`** (`armv7-linux-androideabi`, linker `armv7a-linux-androideabi26-clang`, 4KB page standar 32-bit ARM).
  - **`x86_64`** (`x86_64-linux-android`, linker `x86_64-linux-android26-clang`, `-Wl,-z,max-page-size=16384` untuk emulator 16KB page).
- Seluruh 17 simbol JNI wajib diverifikasi pada setiap `.so`, dan `scripts/verify-native-in-apk.sh` kini memastikan ketiga `.so` ada dan non-kosong di dalam APK.
- Untuk ABI yang tidak dibangun (`x86` 32-bit) atau bila `.so` gagal dimuat, fallback otomatis ke mode Legacy tetap terbukti lewat `RustDspBridgeTest` (`UnsatisfiedLinkError`, `LinkageError`, `SecurityException`) dan matriks `DspEngineControllerTest`.
- *Catatan risiko yang belum bisa dibuktikan lokal:* kompilasi silang NDK r26 untuk `armeabi-v7a` dan `x86_64` tidak dapat dijalankan di mesin ini (tidak ada Android NDK/JDK) sehingga pembuktian build & linking `.so` untuk kedua ABI baru bergantung pada run CI GitHub Actions berikutnya.

---

## 5. Diagnostik Dropout Jujur (`AudioTrack.getUnderrunCount()`)
- Media3 sudah diamati secara *read-only* oleh `AudioOutputMonitor` lewat `ObservingAudioTrackProvider` tanpa menyentuh parameter playback, ukuran buffer, atau volume.
- Karena `minSdk = 26` dan `AudioTrack.getUnderrunCount()` tersedia sejak API 24 sebagai getter murah tanpa side-effect, `AudioOutputMonitor.readTrackedAudioTrackSnapshot()` kini membaca `track.underrunCount` di dalam `runCatching` dan menyimpannya ke `AudioTrackRuntimeSnapshot.underrunCount`.
- Tab **Diagnostik** (`HiResAudioDialog.kt`, bagian *AudioTrack ke Android*) menampilkan baris **`Underrun AudioTrack`** dengan label jujur:
  - Belum ada aliran: `"Tidak ada aliran aktif"`
  - Tidak terbaca: `"Tidak tersedia"`
  - Nol underrun: `"0 (sejak AudioTrack ini dibuat)"`
  - Terdeteksi underrun: `"N kali (sejak AudioTrack ini dibuat)"` (disorot warna peringatan)
- Pemformatannya diuji di `AudioOutputDiagnosticsTest.audioTrackUnderrunLabelFormatsInactiveUnavailableZeroAndPositiveCountsHonestly`.
- **Batas kejujuran:** penghitung ini hanya mencatat *buffer underrun* pada sisi `AudioTrack` milik instance `AudioTrack` aktif saat ini (otomatis reset ke 0 bila Media3 membuat `AudioTrack` baru saat ganti sample rate/format/stop), dan tidak mendeteksi drop paket Bluetooth atau glitch sisi DAC eksternal.

### Cara Ukur Dropout / Glitch Manual untuk Pemilik (ADB)
Bila ingin memeriksa statistik mixer Android (`AudioFlinger`) secara penuh saat pemutaran di HP:
```bash
adb shell dumpsys media.audio_flinger | grep -E "Standby|underrun|Sample rate|HAL frame|Track"
```
Jalankan sekali sebelum memutar lagu (sebagai baseline), putar audio 5–10 menit (mis. Native + 31-band EQ + Reverb + Resampler Tinggi + kunci layar), lalu jalankan ulang perintah yang sama dan bandingkan nilai `underrun` pada track aplikasi `com.shyntax.audio` serta statistik `AudioOutput` HAL.
