# Status Pengembangan SHYNTAX AUDIO 2.0

**Terakhir diperbarui:** Tahap 0 (Audit) + Tahap 1 awal (Pemisahan Analyzer dari Resampler)  
**Branch kerja:** `feature/2.0-rust-dsp`  
**Baseline:** PR #11 — commit `90638e9` (`test: fix literal newline in diagnostic string`), identik dengan `ui/batch1-2-d2-tests` yang sudah lulus CI dan uji APK pada perangkat pemilik.

---

## 1. Ringkasan Status per Tahap

| Tahap | Fokus | Status | Catatan |
|---|---|---|---|
| **Tahap 0** | Audit kode aktual, processor chain, lifecycle efek, SharedPreferences, CI/Media3/FFmpeg/signing, isu prioritas | **Selesai** | Didokumentasikan di `docs/shyntax-2.0/AUDIT_TAHAP_0.md`. |
| **Tahap 1 (Bagian 1)** | Pemisahan analyzer/meter PCM dari `ShyntaxResamplerProcessor` + unit test analyzer/bypass | **Diimplementasikan (belum terverifikasi build/CI di mesin ini)** | Kode dan unit test selesai ditulis; verifikasi Gradle/Media3 tertunda karena toolchain tidak tersedia di mesin lokal ini. |
| **Tahap 1 (Lanjutan)** | Limiter untuk `PCM_FLOAT` + toggle live, lifecycle `NativeEqEngine`/`NativeDspEngine` di `PlaybackService`, konsistensi output/route | **Belum mulai** | Menunggu verifikasi Tahap 1 Bagian 1 di CI/perangkat. |
| **Tahap 2** | Prototipe crate `rust-dsp` + JNI bridge + build `.so` (`arm64-v8a`) + safe fallback | **Belum mulai** | Langkah berikutnya setelah Tahap 1 terverifikasi. |

---

## 2. Perubahan yang Dilakukan

1. **Audit Tahap 0 (`docs/shyntax-2.0/AUDIT_TAHAP_0.md`):**
   - Pemetaan diagram processor chain aktual dari `PlaybackService.kt`, `ShyntaxResamplerProcessor.kt`, `ShyntaxLimiterProcessor.kt`, `AiffExtractor.kt`, `NativeEqEngine.kt`, `NativeDspEngine.kt`, dan `AudioVisualizerEngine.kt`.
   - Matriks format PCM aktual tiap processor, inventaris seluruh 12 file `SharedPreferences`, audit deteksi output/USB, audit CI/Media3/FFmpeg/signing, daftar fitur regresi, dan 12 isu berprioritas (`AUD-01` s/d `AUD-12`).
2. **Pemisahan Analyzer PCM (Tahap 1 — `AUD-01`, `AUD-02`):**
   - **Baru:** `app/src/main/java/com/shyntax/audio/ShyntaxAnalyzerProcessor.kt`
     - Memindahkan `AudioAnalysisState` (paket & API publik tetap identik: `peakDb`, `rmsDb`, `clippingSamples`, `update`, `reset`, kini `@Synchronized` dan aman terhadap `NaN`/`Infinity`).
     - Menambahkan `ShyntaxAnalyzerProcessor : BaseAudioProcessor()` sebagai pass-through bit-exact tanpa mengubah bunyi dan tanpa alokasi per sampel (baca langsung byte dari `ByteBuffer` + reuse direct buffer `BaseAudioProcessor.replaceOutputBuffer`).
     - Mendukung `PCM_8BIT`, `PCM_16BIT`, `PCM_24BIT`, `PCM_32BIT`, dan `PCM_FLOAT`; format encoded passthrough/tidak didukung mengembalikan `AudioFormat.NOT_SET`.
   - **Diubah:** `app/src/main/java/com/shyntax/audio/ShyntaxResamplerProcessor.kt`
     - Menghapus `AudioAnalysisState` dan blok pengukuran PCM dari `queueInput()` sehingga resampler murni menangani resampling PCM16 dan bypass tetap netral.
   - **Diubah:** `app/src/main/java/com/shyntax/audio/PlaybackService.kt`
     - Menempatkan `ShyntaxAnalyzerProcessor()` di akhir daftar custom processor (`[ShyntaxResamplerProcessor(context), ShyntaxLimiterProcessor(context), ShyntaxAnalyzerProcessor()]`) sebagai meter post-processor sebelum `AudioTrack` dan efek sesi Android.
   - **Diubah:** `app/src/main/java/com/shyntax/audio/HiResAudioDialog.kt`
     - Memperbarui teks keterangan meter agar jujur mencerminkan format PCM yang diukur (`8/16/24/32-bit & Float32`) dan titik pengukurannya, sambil tetap menegaskan bahwa sample rate keluaran aktual dan bit-perfect DAC belum diverifikasi.
3. **Unit Test Baru (tanpa menghapus/melemahkan tes lama):**
   - **Baru:** `app/src/test/java/com/shyntax/audio/ShyntaxAnalyzerProcessorTest.kt`
     - 8 kasus uji Robolectric/JUnit4: meter aktif saat resampler `"Nonaktif"`/`"Otomatis"` & limiter nonaktif (dengan bukti output byte bit-exact), silence/clipping/reset PCM16, jalur `PCM_FLOAT` (saat resampler `NOT_SET`), keamanan `NaN`/`Infinity`, `PCM_24BIT`/`PCM_32BIT`/`PCM_8BIT`, passthrough encoded & format invalid -> `NOT_SET`, slice `ByteBuffer` dengan `position > 0` & buffer kosong, serta bukti resampler mode `"Manual"` tidak lagi memutasi `AudioAnalysisState` secara langsung.

---

## 3. Bukti Tes & Build di Mesin Ini

**Status verifikasi di mesin lokal ini: TIDAK DAPAT DIJALANKAN (toolchain belum tersedia).**

Perintah yang dijalankan dan hasil persisnya:
- `gradle :app:testDebugUnitTest --stacktrace` -> `bash: line 1: gradle: command not found`
- `./gradlew :app:testDebugUnitTest` -> `bash: line 1: ./gradlew: No such file or directory` (repo tidak menyertakan Gradle wrapper)
- Variabel lingkungan & tool yang diperiksa:
  - `JAVA_HOME=<unset>` (`java`, `javac`, `kotlinc` tidak terpasang)
  - `ANDROID_HOME=<unset>`, `ANDROID_SDK_ROOT=<unset>` (`sdkmanager`, Android SDK/NDK tidak terpasang)
  - `MEDIA3_SOURCE_DIR=<unset>` (checkout `androidx/media` `1.5.1` + FFmpeg ALAC tidak tersedia di mesin ini)
  - `cargo`, `rustc` tidak terpasang

**Belum terverifikasi:**
- Kompilasi Kotlin/AGP terhadap Media3 `1.5.1` (`:app:compileDebugKotlin`, `:app:assembleDebug`, `:app:assembleRelease`).
- Eksekusi `gradle :app:testDebugUnitTest` (termasuk `ShyntaxAnalyzerProcessorTest`, `EmptyLibraryTest`, dan `LibraryBackNavigationTest`).
- Uji dengar/perangkat nyata: Peak/RMS pada MP3/FLAC 16-bit (resampler Nonaktif & Otomatis), FLAC/WAV/AIFF 24-bit (`PCM_FLOAT`), passthrough, dan tidak adanya artefak audio/dropout.

---

## 4. Risiko Teridentifikasi

| Risiko | Dampak | Mitigasi |
|---|---|---|
| Perubahan belum dikompilasi di mesin ini | Potensi error kompilasi ringan (mis. overload/annotation Media3) baru ketahuan saat dijalankan di lingkungan SDK/CI | Jalankan `gradle :app:testDebugUnitTest :app:assembleDebug` di CI atau mesin dengan JDK 17 + Android SDK 35 + `MEDIA3_SOURCE_DIR` sebelum merge atau lanjut Tahap 2. |
| `AudioAnalysisState` memperbarui Compose state di setiap buffer audio | Bisa memicu rekomposisi sering saat `HiResAudioDialog` terbuka pada buffer kecil | Tetap aman secara fungsional (`@Synchronized`, tanpa alokasi di loop sampel); jika profil perangkat menunjukkan overhead UI, tambahkan rate-limiting UI snapshot (~15–30 Hz) di sisi pembaca UI. |
| Efek sesi Android (`NativeEqEngine`/`NativeDspEngine`) masih dipegang `MainActivity` (`AUD-03`) | EQ/DSP mati saat Activity ditutup di background | Perlu dipindah/dikendalikan lewat `PlaybackService` sebelum mengintegrasikan mode DSP Rust agar tidak terjadi konflik lifecycle maupun efek ganda. |
| Limiter belum menangani `PCM_FLOAT` (`AUD-04`) | Lagu 24/32-bit melewati limiter tanpa proteksi | Tangani pada iterasi Tahap 1 berikutnya atau saat limiter Rust masuk (dengan fallback jelas). |
| Drift `.github/workflows/release.yml` (`AUD-06`) & trigger `android.yml` belum mencakup `feature/**` | Branch `feature/2.0-rust-dsp` tidak otomatis menjalankan CI saat push | Jalankan workflow manual (`workflow_dispatch`) atau sinkronkan trigger & `release.yml` pada PR khusus CI. |

---

## 5. Langkah Berikutnya Menuju Prototipe Rust JNI (Tahap 2)

1. **Verifikasi Tahap 1 Bagian 1 di lingkungan CI/Android SDK:**
   - Jalankan `gradle :app:testDebugUnitTest :app:assembleDebug --stacktrace` dengan `MEDIA3_SOURCE_DIR` Media3 `1.5.1`.
   - Uji APK di HP pemilik: verifikasi Peak/RMS bergerak pada lagu 16-bit (resampler Nonaktif/Otomatis) dan lagu 24-bit/Hi-Res (`PCM_FLOAT`), serta tidak ada perubahan bunyi.
2. **Selesaikan prasyarat Tahap 1 kritis sebelum Rust masuk:**
   - Audit & rapikan lifecycle `NativeEqEngine`/`NativeDspEngine` (`AUD-03`) + pastikan ada sakelar mode tunggal (`Legacy` / `Native Rust` / `Direct Bypass`) sehingga efek Android dan Rust tidak pernah aktif bersamaan.
   - Perbaiki gap `release.yml` (`AUD-06`) agar build FFmpeg & unit test konsisten dengan `android.yml`.
3. **Mulai Tahap 2 — Prototipe Rust + JNI (`rust-dsp/`):**
   - Tambahkan crate `rust-dsp/Cargo.toml` (`crate-type = ["cdylib"]`) dengan ABI awal `arm64-v8a` (NDK `26.1.10909125`, API 26, selaras dengan FFmpeg CI).
   - Implementasikan kontrak JNI minimal: `nativeCreate`, `nativeProcessFloat` (gain/bypass netral per blok buffer tanpa alokasi), `nativeReset`, `nativeDestroy` + unit test `cargo test` di Rust.
   - Tambahkan `RustDspBridge.kt` dengan **safe fallback** (`try { System.loadLibrary("shyntax_dsp") }` -> jika gagal, fallback mulus ke jalur Kotlin/bypass tanpa crash).
   - Verifikasi build `.so` di CI (`cargo-ndk` + target `aarch64-linux-android`) dan uji pemuatan library di HP pemilik sebelum menambahkan biquad EQ / limiter Rust di Tahap 3.
