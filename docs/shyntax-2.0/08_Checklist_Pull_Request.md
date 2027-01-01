# 08 — Checklist Pull Request

## Umum
- [ ] PR memiliki satu tujuan yang jelas.
- [ ] Perubahan tidak menghapus fitur lama tanpa persetujuan.
- [ ] Build debug berhasil.
- [ ] Build release/CI diperiksa bila relevan.
- [ ] Dokumentasi diperbarui.
- [ ] Tidak ada secret, keystore, password, atau file lokal yang ikut ter-commit.

## Audio pipeline
- [ ] Format PCM dan channel count divalidasi.
- [ ] Buffer boundary/size ditangani aman.
- [ ] Tidak ada alokasi atau I/O tak perlu di audio callback.
- [ ] State filter berlanjut antar-buffer.
- [ ] Parameter update tidak menimbulkan click/pop.
- [ ] Tidak terjadi DSP ganda.
- [ ] Bypass benar-benar netral.
- [ ] Lifecycle create/reset/release diuji.
- [ ] Latency dan CPU diukur bila perubahan signifikan.

## Rust/JNI
- [ ] Native library tersedia untuk ABI target.
- [ ] Handle native tidak digunakan setelah destroy.
- [ ] Error code dan input invalid ditangani.
- [ ] Tidak ada exception JNI tak tertangani.
- [ ] Fallback berjalan bila library gagal dimuat.
- [ ] Unit test Rust lulus.

## UI/output
- [ ] Source, PCM, route, dan output dibedakan.
- [ ] Informasi yang tidak tersedia ditampilkan sebagai tidak diketahui.
- [ ] DAC attach/detach dan route changes ditangani.
- [ ] UI tidak mengklaim bit-perfect tanpa bukti.
- [ ] Accessibility dan ukuran layar diperiksa.

## Regression
- [ ] Playback dan background service.
- [ ] Playlist/library/lyrics/favorites.
- [ ] Visualizer dan backup/restore.
- [ ] Format audio lama.
- [ ] Pengaturan lama dan migrasi preferensi.
