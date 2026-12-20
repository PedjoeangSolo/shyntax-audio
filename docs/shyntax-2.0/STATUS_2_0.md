# Status Pengembangan SHYNTAX AUDIO 2.0

**Terakhir diperbarui:** Sesi Resampler Rust Stateful (Polyphase Kaiser Windowed-Sinc di `rust-dsp/src/resampler.rs`, Integrasi Mode Native PCM16 + Float32, Fallback Rate-Benar & Jalur Darurat Mid-Stream, Status Resampler & Pending Reconfigure di `HiResAudioDialog`, Perbaikan AUD-05 & AUD-10)  
**Branch kerja:** `feature/2.0-rust-dsp`  
**Baseline sebelum sesi ini:** commit `228bf6e` (Tahap 4), CI #223 hijau 84 tes Kotlin + 38 tes Rust.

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
| **Tahap 4+ (Resampler Rust Stateful)** | `rust-dsp/src/resampler.rs` (polyphase Kaiser windowed-sinc), 8 simbol JNI baru, integrasi mode Native (PCM16 + Float32), fallback rate-benar (`onConfigure` probe + Kotlin emergency mid-stream), status resampler & pending reconfigure di `HiResAudioDialog`, perbaikan AUD-05 & AUD-10 | **Implementasi selesai; 50 tes Rust lulus lokal, Kotlin menunggu CI & HP asli** | Legacy tidak diubah sedikit pun. |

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

## 7. Daftar Tes (Tahap 2 + 3 + 4 + Resampler Rust)

### Rust (`rust-dsp/src/`: 38 lama + 12 baru = **50 unit test — LULUS LOKAL**)
- **38 tes lama** (Tahap 2 + 3: biquad, params, stereo, limiter, meter, engine, lib) — utuh tanpa perubahan.
- **12 tes baru (11 di `resampler.rs` + 1 di `lib.rs`):**
  1. Presisi frekuensi, fase & amplitudo sinus di seluruh rasio UI (`44.1->48k`, `48->96k`, `96->48k`, `192->48k`, `48->44.1k`, `44.1->88.2k`, `192->44.1k`, `44.1->192k`, `88.2->176.4k`) untuk semua 3 kualitas.
  2. Pengukuran redaman aliasing downsampling (`96->48k`, `192->48k`, `192->44.1k`) dalam dB per kualitas dibanding baseline tanpa filter (`0 dB`).
  3. Pengukuran redaman aliasing near-Nyquist (`96->48k` nada `25.5 kHz` -> alias `22.5 kHz`) + independensi multichannel 6 kanal.
  4. Pengukuran penekanan imaging upsampling (`48->96k`, `44.1->96k`, `44.1->192k`) dalam dB per kualitas dibanding ZOH (`9.38–10.66 dB`).
  5. Invarian ukuran buffer **bit-exact** (potongan 1-frame dan chunk prima ganjil vs sekali jalan pada `44.1->48k`, `96->48k`, `192->44.1k`).
  6. Passband ripple terukur per kualitas, presisi DC (`< 1e-5`), dan silence eksak (`0.0`).
  7. Aliran panjang 10 detik (`441.000 -> 480.000` dan `480.000 -> 441.000`) nol drift frame & fase + rasio prima eksotis `44101 -> 48000` (jalur tabel interpolasi).
  8. Latensi filter, respons impuls zero-phase, EOS `drain()` idempoten, dan `reset()` bebas ekor hantu.
  9. Bypass rate sama (`48k->48k`) bit-exact termasuk `NaN` payload khusus (`0x7FC13579`) dan `-0.0`.
  10. Pemulihan dari buffer `NaN`/`±Infinity` tanpa meracuni riwayat filter permanen.
  11. Penskalaan tap & latensi downsampling `192k -> 44.1k`.
  12. Lifecycle handle & validasi raw-bytes JNI resampler di `lib.rs` (termasuk passthrough bit-exact).

### Kotlin (`app/src/test/`: 84 lama dipertahankan utuh + 10 tes baru Resampler = **94 tes total — menunggu CI**)
- **84 tes lama** (69 Tahap 1–3 + 15 Tahap 4) dipertahankan 100% utuh tanpa modifikasi satu baris pun.
- **`RustResamplerBridgeTest.kt` (4 tes pure JVM baru):**
  1. Validasi batas `createResamplerWith`, `.so` absen, handle `0`, validasi direct buffer/kapasitas, dan `LinkageError` -> `STATUS_NATIVE_UNAVAILABLE`.
  2. Lock-free handle pinning `RustResamplerEngine`: `close()` konkuren saat `process()` berjalan menunda `destroy` hingga selesai dan memanggil `destroy` tepat sekali.
  3. Evaluasi `ResamplerPendingEvaluator`: membedakan perubahan yang benar-benar butuh reconfigure vs perubahan yang tidak memicu false alarm (`Nonaktif <-> Otomatis`, rate sama).
  4. Sumber default tunggal AUD-10 (`ResamplerMode.DEFAULT == OFF`, `48000`, `BALANCED`) dan normalisasi nilai rusak.
- **`ShyntaxResamplerProcessorTest.kt` (6 tes Robolectric/Media3 baru):**
  1. Default tunggal AUD-10 di `ResamplerSettingsStore` & round-trip persistensi semua mode/rate/kualitas.
  2. Pemilihan resampler per mode: Legacy tetap Kotlin PCM16-saja (Float32 dilewatkan), Native memakai Rust untuk PCM16 + Float32, `RustDspAudioProcessor` menerima rate pasca-resampling `48 kHz`, reuse buffer kerja (nol alokasi per buffer), EOS drain eksak (`1470 -> 1600` frame), dan `flush()` memanggil `reset`.
  3. **Kasus CI nyata (`.so` absen):** Native + Manual `48 kHz` -> PCM16 jatuh ke `Kotlin (Fallback)` di `48 kHz` (rate benar), Float32 mengembalikan `NOT_SET` di `44.1 kHz` (tanpa kebohongan rate & tanpa downgrade ke 16-bit).
  4. **Kegagalan Rust di tengah aliran (PCM16 & Float32 + korupsi `NaN`):** segera beralih ke `Kotlin (Darurat)` pada buffer yang gagal itu sendiri, mengeluarkan `1600` frame akurat untuk `1470` frame input (rate benar!), nol retry per buffer, serta latch `NativeLoadStatus.Unavailable` pada `UnsatisfiedLinkError`.
  5. Bypass & rate sama bit-exact termasuk `NaN` payload khusus (`0x7FC13579`) dan `-0.0f`.
  6. Perubahan rate/kualitas & mode DSP `Native -> Bypass` di tengah lagu: status `pendingReconfigure = true` jujur hingga `configure()` berikutnya, sementara `RustDspAudioProcessor` Tahap 4 tetap berpindah mode secara live per buffer.

---

## 8. Verifikasi & Yang Masih Menunggu CI / Perangkat Asli

Mesin ini memiliki **Rust `1.85.0` lokal** (`cargo +1.85.0 test --locked` -> **50 passed, 0 failed**), namun **tidak memiliki JDK maupun Android SDK**, sehingga kompilasi & unit test Kotlin (94 tes) serta cross-compile `aarch64-linux-android` diverifikasi di CI.

### Perintah Verifikasi di CI
```bash
# 1. Unit test Rust (50 tes = 38 lama + 12 resampler baru — sudah lulus lokal):
cd rust-dsp && cargo +1.85.0 test --locked

# 2. Build .so arm64-v8a + cek 17 simbol JNI (9 DSP + 8 resampler) & 16KB page alignment:
NDK_PATH="/path/to/android-sdk/ndk/26.1.10909125" bash scripts/build-rust-dsp.sh

# 3. Unit test Kotlin (94 tes = 84 lama + 10 resampler baru):
./gradlew :app:testDebugUnitTest

# 4. Build APK debug/release & cek .so di dalam APK:
./gradlew :app:assembleDebug :app:assembleRelease
bash scripts/verify-native-in-apk.sh app/build/outputs/apk/debug/app-debug.apk
bash scripts/verify-native-in-apk.sh app/build/outputs/apk/release/app-release.apk
```

### Masih Menunggu Perangkat Android Asli
1. **Bukti load `.so` nyata pada HP `arm64-v8a`:** membuka `Advanced Audio Analyzer` (`HiResAudioDialog`) untuk memastikan `Library native: Ter-load (Tersedia)` dan `Resampler aktif: Rust (Polyphase Sinc)` saat mode Native + Resampler Manual aktif.
2. **Uji dengar & stabilitas resampler Rust pada HP asli:**
   - Lagu 44.1 kHz PCM16 & 24-bit/96–192 kHz FLAC (jalur Float32) dengan target `48 / 96 / 192 kHz` dan 3 kualitas (`Cepat`, `Seimbang`, `Tinggi`): verifikasi bebas klik di batas buffer, bebas drift pada pemutaran panjang, seek/flush bersih tanpa ekor lama, dan transisi antar-lagu (`queueEndOfStream`) mulus.
   - Uji ubah target rate/kualitas dan ubah `Legacy <-> Native <-> Bypass` di tengah lagu: pastikan status "Menunggu konfigurasi ulang" muncul jujur lalu bersih saat pindah track, sementara EQ/limiter tetap ganti live.
3. **Uji A/B live `Legacy` vs `Native (Rust)` vs `Bypass` saat lagu jalan:** memverifikasi tidak ada glitch/dropout/crash (`SIGSEGV`/`SIGILL`), EQ 31/10/Parametric + Preamp + Stereo Width + Limiter Rust + Resampler Rust bekerja sinergis.
4. **Uji fallback perangkat non-`arm64-v8a` (mis. `armeabi-v7a` / emulator `x86_64`):** memastikan mode `Native` + Resampler Manual jatuh ke `Kotlin (Fallback)` untuk PCM16 dan bypass rate-benar untuk Float32 tanpa salah kecepatan.
5. **Pengukuran performa nyata:** konsumsi CPU khususnya `192 kHz -> 44.1 kHz` kualitas `Tinggi` (`558` tap) pada perangkat `arm64-v8a` asli, latency, dan memori.
6. **Tahap selanjutnya:** USB DAC / diagnostik output Tahap 5, migrasi Bass/Treble/Loudness/Reverb ke Rust bila diinginkan, dan UI refresh Tahap 6.
