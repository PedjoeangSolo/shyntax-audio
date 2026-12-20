# Status Pengembangan SHYNTAX AUDIO 2.0

**Terakhir diperbarui:** Tahap 2 (Prototipe Toolchain Rust/JNI + Safe Fallback + Integrasi Build Native CI)  
**Branch kerja:** `feature/2.0-rust-dsp`  
**Baseline sesi ini:** commit `52cf0e8` (`feat(2.0): EQ/DSP milik PlaybackService + limiter Float32`), CI run `#218` hijau (44 tes Kotlin PASSED, APK debug + release terbentuk).

---

## 1. Ringkasan Status per Tahap

| Tahap | Fokus | Status | Catatan |
|---|---|---|---|
| **Tahap 0** | Audit kode aktual, processor chain, lifecycle efek, SharedPreferences, CI/Media3/FFmpeg/signing, isu prioritas | **Selesai** | Didokumentasikan di `docs/shyntax-2.0/AUDIT_TAHAP_0.md`. |
| **Tahap 1 (Bagian 1)** | Pemisahan analyzer/meter PCM (`AUD-01`, `AUD-02`) + unit test | **Selesai & terverifikasi CI (#217)** | Commit `8c78486` (26 tes PASSED). |
| **Tahap 1 (Bagian 2)** | Kepemilikan EQ/DSP di `PlaybackService` (`AUD-03`, bagian `AUD-08`/`AUD-11`) + Limiter `PCM_FLOAT` & toggle live (`AUD-04`) | **Selesai & terverifikasi CI (#218)** | Commit `52cf0e8` (44 tes Kotlin PASSED). |
| **Tahap 2** | Prototipe crate `rust-dsp` + JNI bridge + build `.so` (`arm64-v8a`) di CI + safe fallback | **Diimplementasikan (menunggu verifikasi CI & perangkat)** | `cargo test` host lulus (13/13); build `aarch64-linux-android`, unit test Kotlin, isi APK, dan load `.so` di HP asli belum terverifikasi. |

---

## 2. Apa yang Dibangun pada Tahap 2

Tahap 2 adalah **prototipe toolchain** untuk membuktikan kompilasi Rust untuk Android, pengemasan `.so` ke APK, dan safe fallback ketika library native tidak tersedia. Belum ada DSP nyata (EQ, biquad, limiter Rust, maupun resampler).

### 2.1 Crate `rust-dsp/`
- `rust-dsp/Cargo.toml` + `rust-dsp/Cargo.lock` (di-commit):
  - Nama library: `shyntax_rust_dsp` (`crate-type = ["cdylib", "rlib"]`), edition `2021`.
  - Satu-satunya dependensi: `jni = "=0.21.1"` (di-pin persis).
  - Profil release mempertahankan `panic = "unwind"` agar `std::panic::catch_unwind` berfungsi penuh di batas FFI/JNI.
- `rust-dsp/src/engine.rs` (murni Rust, tanpa JVM):
  - `DspEngine` menyimpan `sample_rate`, `channels`, `gain` linear (awal `1.0`), dan `enabled` (awal `true`).
  - Validasi `create`: `sample_rate` dalam `8_000..=384_000`, `channels` dalam `1..=8`; di luar rentang ditolak dengan `STATUS_INVALID_CONFIG` (bukan panik).
  - Validasi `set_gain`: rentang aman `0.0..=4.0` (~+12.04 dB linear). `NaN`, `±Infinity`, negatif, dan nilai `> 4.0` ditolak dengan `STATUS_INVALID_GAIN` tanpa mengubah gain tersimpan. `-0.0` dinormalisasi ke `+0.0`.
  - Pemrosesan in-place Float32 interleaved:
    - Buffer kosong (`sample_count == 0`): no-op sukses (`STATUS_OK`).
    - Panjang bukan kelipatan `channels`: ditolak dengan `STATUS_UNALIGNED_FRAME_COUNT` tanpa menyentuh buffer.
    - Bypass netral bit-exact saat `!enabled || gain == 1.0`: buffer **sama sekali tidak dibaca/ditulis** (mempertahankan payload `NaN` dan `-0.0`).
    - Saat aktif (`enabled && gain != 1.0`): sanitasi non-finite sebelum perkalian gain (`NaN -> 0.0`, `+Infinity -> 1.0`, `-Infinity -> -1.0`), lalu kalikan `gain`. Nol alokasi heap, nol I/O, nol logging.
    - `process_bytes_ne(&mut [u8])`: membaca/menulis 4 byte per sampel dengan `f32::from_ne_bytes`/`to_ne_bytes` tanpa pernah membentuk `&mut [f32]` dari pointer yang belum terbukti 4-byte aligned.
- `rust-dsp/src/lib.rs` (lapisan JNI):
  - Seluruh fungsi JNI dibungkus `std::panic::catch_unwind` agar panik Rust tidak pernah menyeberang ke JVM.
  - Memvalidasi handle nol, `sample_count < 0`, buffer null, direct buffer via `get_direct_buffer_capacity`/`get_direct_buffer_address`, dan kecukupan kapasitas `sample_count * 4 <= capacity`.
  - `nativeDestroy(0)` adalah no-op aman.

### 2.2 Kontrak JNI & Kode Status

Simbol C yang diekspor `libshyntax_rust_dsp.so` untuk `com.shyntax.audio.RustDspBridge`:

| Fungsi JNI (Kotlin `private external`) | Simbol Diekspor | Ringkasan Kontrak |
|---|---|---|
| `nativeCreate(sampleRate: Int, channels: Int): Long` | `Java_com_shyntax_audio_RustDspBridge_nativeCreate` | Mengembalikan pointer handle non-nol, atau `0L` jika parameter di luar `8000..=384000` / `1..=8` atau terjadi panik. |
| `nativeSetEnabled(handle: Long, enabled: Boolean): Int` | `Java_com_shyntax_audio_RustDspBridge_nativeSetEnabled` | Mengubah flag `enabled`, mengembalikan kode status. |
| `nativeSetGain(handle: Long, gain: Float): Int` | `Java_com_shyntax_audio_RustDspBridge_nativeSetGain` | Mengatur gain linear (`0.0..=4.0`), menolak non-finite/negatif/`> 4.0`. |
| `nativeProcess(handle: Long, buffer: ByteBuffer, sampleCount: Int): Int` | `Java_com_shyntax_audio_RustDspBridge_nativeProcess` | Mengolah `sampleCount` sampel Float32 native-endian in-place mulai **offset byte 0** dari direct `ByteBuffer` (sesuai `GetDirectBufferAddress`; gunakan `buffer.slice()` bila memulai dari `position > 0`). |
| `nativeDestroy(handle: Long)` | `Java_com_shyntax_audio_RustDspBridge_nativeDestroy` | Membebaskan handle. `0L` adalah no-op aman. Pencegahan double-destroy dan akses konkuren dijaga oleh `RustDspEngine` di sisi Kotlin. |

Kode status `Int` (sinkron di `rust-dsp/src/engine.rs` dan `RustDspBridge.kt`):

| Kode | Nama | Arti |
|---:|---|---|
| `0` | `STATUS_OK` | Operasi berhasil (termasuk no-op buffer kosong dan bypass). |
| `-1` | `STATUS_INVALID_HANDLE` | Handle `0` di native, atau `RustDspEngine` sudah ditutup (`close()`). |
| `-2` | `STATUS_INVALID_CONFIG` | `sampleRate` di luar `8000..=384000` atau `channels` di luar `1..=8`. |
| `-3` | `STATUS_INVALID_GAIN` | Gain non-finite (`NaN`/`±Infinity`), negatif, atau `> 4.0`. |
| `-4` | `STATUS_NULL_BUFFER` | Referensi `ByteBuffer` null. |
| `-5` | `STATUS_NOT_DIRECT_BUFFER` | `ByteBuffer` bukan direct buffer (`!buffer.isDirect`). |
| `-6` | `STATUS_INVALID_SAMPLE_COUNT` | `sampleCount < 0` atau overflow perhitungan `sampleCount * 4`. |
| `-7` | `STATUS_BUFFER_TOO_SMALL` | `buffer.capacity() < sampleCount * 4`. |
| `-8` | `STATUS_UNALIGNED_FRAME_COUNT` | `sampleCount` bukan kelipatan `channels`. |
| `-9` | `STATUS_NATIVE_UNAVAILABLE` | Library native tidak tersedia / simbol gagal ditautkan di sisi Kotlin. |
| `-10` | `STATUS_INTERNAL_PANIC` | Panik Rust tertangkap oleh `catch_unwind` di batas JNI. |

### 2.3 Jembatan Kotlin & Perilaku Safe Fallback (`RustDspBridge.kt`)
- `System.loadLibrary("shyntax_rust_dsp")` dimuat **sekali secara lazy** (`LazyThreadSafetyMode.SYNCHRONIZED`) dan menangkap `UnsatisfiedLinkError`, `LinkageError`, serta `SecurityException`.
- `RustDspBridge.status()` mengembalikan `NativeLoadStatus.Available` atau `NativeLoadStatus.Unavailable(reason)` yang stabil antar-panggilan dan tidak pernah melempar exception.
- Jika native tidak tersedia, `RustDspBridge.createEngine(...)` langsung mengembalikan `null` tanpa menyentuh metode `external`, sehingga jalur audio Kotlin berjalan penuh.
- `RustDspEngine` (`AutoCloseable`) membungkus handle dengan `AtomicLong` + `synchronized(lock)` agar:
  - `close()` memanggil `nativeDestroy` **tepat sekali** meskipun dipanggil berulang atau serentak dari beberapa thread.
  - Tidak terjadi race antara `process()`/`setGain()`/`setEnabled()` yang sedang berjalan dengan `close()`.
  - Setiap panggilan sesudah `close()` langsung mengembalikan `STATUS_INVALID_HANDLE` tanpa menyentuh handle basi.
  - Validasi buffer direct, kapasitas, `sampleCount`, kelipatan channel, dan rentang gain juga dicek sebelum melintasi JNI.
- Unit test baru: `app/src/test/java/com/shyntax/audio/RustDspBridgeTest.kt` (tes jalur fallback nyata pada `RustDspBridge` yang tetap aman bila `.so` host tersedia di masa depan, tes deterministik `NativeLibraryLoader` untuk `UnsatisfiedLinkError`/`LinkageError`/`SecurityException`, serta tes lifecycle & validasi `RustDspEngine` termasuk concurrency `close()`).

### 2.4 Build Native CI, Verifikasi APK, dan `.gitignore`
- `scripts/build-rust-dsp.sh`: skrip bersama untuk `android.yml` dan `release.yml`. Memeriksa `NDK_PATH`, memasang/memastikan Rust `1.85.0` + target `aarch64-linux-android`, menjalankan `cargo +1.85.0 test --locked`, membangun release `.so` dengan linker `aarch64-linux-android26-clang` dan `-C link-arg=-Wl,-z,max-page-size=16384`, menyalin ke `app/src/main/jniLibs/arm64-v8a/libshyntax_rust_dsp.so`, lalu memverifikasi dan mencetak ukuran, seluruh 5 simbol JNI yang diekspor (`llvm-nm`/`llvm-readelf`), dan alignment segmen ELF `LOAD`.
- `scripts/verify-native-in-apk.sh`: memverifikasi `lib/arm64-v8a/libshyntax_rust_dsp.so` ada dan tidak kosong di dalam APK debug & release (`android.yml`) serta APK release (`release.yml`), sekaligus mencetak semua ABI lain yang ada di APK agar terlihat ABI lama tidak hilang.
- `.gitignore`: mengabaikan `/rust-dsp/target/`, `/app/src/main/jniLibs/**/*.so`, dan output build Gradle lokal tanpa mengabaikan `rust-dsp/Cargo.lock` maupun file sumber terlacak.

### 2.5 Yang Sengaja Belum Wired
- **Tidak ada `AudioProcessor` baru** di `PlaybackService.kt`.
- **Tidak ada perubahan UI, dialog, pengaturan, atau saklar fitur** di `MainActivity.kt` maupun file Compose lainnya.
- **Tidak ada perubahan bunyi atau jalur playback aktif.** Integrasi ke Media3 dijadwalkan setelah DSP inti (Tahap 3) dan masuk Tahap 4.

---

## 3. Cara Membangun Native Secara Lokal (dengan Android NDK)

Prasyarat:
- Rustup + Rust `1.85.0` (skrip akan memasang toolchain `1.85.0` dan target `aarch64-linux-android` otomatis bila `rustup` tersedia).
- Android NDK r26 (CI memakai `26.1.10909125`, API 26).

Perintah dari root repository:
```bash
# 1. Jalankan tes Rust murni saja (tidak butuh NDK):
cd rust-dsp && cargo +1.85.0 test --locked

# 2. Build .so arm64-v8a dan staging ke app/src/main/jniLibs/arm64-v8a/:
NDK_PATH="/path/to/android-sdk/ndk/26.1.10909125" bash scripts/build-rust-dsp.sh

# 3. (Opsional, setelah APK dibangun oleh Gradle) verifikasi .so di dalam APK:
bash scripts/verify-native-in-apk.sh app/build/outputs/apk/debug/app-debug.apk
```
File `.so` hasil build di `app/src/main/jniLibs/arm64-v8a/` sengaja di-ignore oleh `.gitignore` dan tidak di-commit.

---

## 4. Verifikasi Lokal & Hal yang Belum Terverifikasi

### Sudah terverifikasi di mesin lokal ini
- `~/.cargo/bin/cargo test --locked` di `rust-dsp/` (Rust `1.85.0`): **13 passed, 0 failed**.
- `~/.cargo/bin/cargo build --release --locked` host x86_64: berhasil membangun `libshyntax_rust_dsp.so` dan kelima simbol `Java_com_shyntax_audio_RustDspBridge_native*` terverifikasi via `nm -D`.
- Validasi sintaks `bash -n` pada `scripts/build-rust-dsp.sh` & `scripts/verify-native-in-apk.sh`, self-test `verify-native-in-apk.sh`, validasi PyYAML pada `.github/workflows/android.yml` & `.github/workflows/release.yml`, serta cek `git check-ignore`.

### Belum terverifikasi (membutuhkan CI & perangkat Android nyata)
- Cross-compile `aarch64-linux-android` terhadap NDK `26.1.10909125` di runner CI dan verifikasi ELF 16KB page alignment (`0x4000`).
- Kompilasi Kotlin (`RustDspBridge.kt`, `RustDspBridgeTest.kt`) dan eksekusi `:app:testDebugUnitTest` (44 tes lama + 7 tes baru).
- Pengemasan `lib/arm64-v8a/libshyntax_rust_dsp.so` di dalam `app-debug.apk` dan `app-release.apk` tanpa menghilangkan ABI FFmpeg lama.
- **Load `.so` dan panggilan JNI di perangkat Android `arm64-v8a` asli** serta verifikasi safe fallback di perangkat non-`arm64-v8a`.

---

## 5. Risiko Teridentifikasi & Catatan `AUD-06`

| Risiko | Dampak | Mitigasi / Status |
|---|---|---|
| **Target ABI awal hanya `arm64-v8a`** (tanpa `ndk.abiFilters`) | Perangkat 32-bit (`armeabi-v7a`) atau `x86`/`x86_64` tidak akan memiliki `libshyntax_rust_dsp.so` di APK. | Sengaja tidak menambah `ndk.abiFilters` agar ABI FFmpeg lama tidak hilang dan perangkat non-`arm64-v8a` tetap bisa install lalu berjalan aman lewat safe fallback Kotlin (`NativeLoadStatus.Unavailable`). |
| **Load `.so` di HP Android asli belum terbukti** | Risiko mismatch runtime ART/linker/JNI baru terbukti saat dijalankan di perangkat nyata. | Verifikasi simbol JNI & 16KB page alignment dipasang di CI; uji runtime pada perangkat `arm64-v8a` tetap wajib sebelum Tahap 4. |
| **Kotlin belum dikompilasi lokal** | Tidak ada JDK/Android SDK di mesin pengembangan ini. | Diaudit manual baris per baris terhadap Kotlin `2.0.21` / JDK 17 / minSdk 26; menunggu verifikasi CI. |
| **Sisa drift `.github/workflows/release.yml` (`AUD-06`)** | `release.yml` kini berbagi skrip build & verifikasi Rust yang sama dengan `android.yml`, tetapi drift lain (`minSdkVersion 26` patch pada `decoder_ffmpeg`, absennya `:app:testDebugUnitTest`, fallback tag `v1.3.2`, `target_commitish: main`) sengaja **belum** disentuh pada sesi Tahap 2. | Tetap dicatat sebagai utang `AUD-06` terpisah; risikonya tidak bertambah karena build Rust memakai skrip bersama, namun `release.yml` tetap belum setara penuh dengan `android.yml` hingga drift tersebut dibereskan. |
| **Sisa Tahap 1 (`AUD-05`, `AUD-07`, `AUD-11` visualizer)** | Resampler stateless, deteksi rute audio heuristik, dan auto re-attach `AudioVisualizerEngine` tetap terbuka. | Tidak berubah di Tahap 2; dijadwalkan di tahap masing-masing. |

---

## 6. Langkah Berikutnya

1. Pengawas meninjau diff Tahap 2, menjalankan CI (`android.yml`), dan memastikan:
   - `scripts/build-rust-dsp.sh` lulus (host test + build `arm64-v8a` + 5 simbol JNI + 16KB LOAD alignment).
   - `:app:testDebugUnitTest` hijau (seluruh tes lama + `RustDspBridgeTest`).
   - `scripts/verify-native-in-apk.sh` mengonfirmasi `lib/arm64-v8a/libshyntax_rust_dsp.so` ada di APK debug & release dan ABI lama tidak hilang.
2. Uji instalasi dan load `libshyntax_rust_dsp.so` pada perangkat Android `arm64-v8a` nyata (mis. instrumented test atau harness kecil di sesi berikutnya).
3. Setelah Tahap 2 terverifikasi penuh, lanjut ke Tahap 3 (DSP Rust inti: biquad/EQ, smoothing, limiter).
