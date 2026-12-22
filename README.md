# SHYNTAX AUDIO

A native Android music player built with Kotlin, Jetpack Compose and AndroidX Media3, now with an opt-in Rust DSP engine. Its layout is inspired by classic Poweramp-style players, but Shyntax is an original implementation — no reverse engineering of Poweramp, and no attempt to reproduce its paid features for free. It keeps its own dark navy and ice-blue identity.

## Download

**[Shyntax Audio Android v2.0.0-beta.2 — GitHub Release](https://github.com/PedjoeangSolo/shyntax-audio/releases/tag/v2.0.0-beta.2)** is the newest Android build. The earlier beta.1 release ships two APKs (Rust and Kotlin), because the new engine is still a beta and you shouldn't have to take my word for it. There is also a separate **Shyntax Audio Desktop (Rust, Windows)** line — see the [releases page](https://github.com/PedjoeangSolo/shyntax-audio/releases) for `shyntax-rs.exe` builds; this README describes the Android app.

| | Rust 2.0.0-beta.2 | Kotlin 1.6.0 |
|---|---|---|
| File | `Shyntax-Audio-Android-2.0.0-beta.2.apk` | `Shyntax-Audio-Kotlin-1.6.0.apk` |
| versionCode | 22 | 20 |
| Status | Prerelease / beta | Phone-tested by the developer |
| DSP | Legacy, Native (Rust) or Bypass, switchable live | Android/Kotlin effects only |
| Pick this if | You want the real biquad EQ, the resampler, the Sound Engine screen and metadata recovery | You want the older path that has already passed a phone test |

### Two version-number warnings

- **You can't downgrade in place.** The Rust beta is versionCode 22 and the Kotlin build is 20, so Android will refuse to install Kotlin over Rust. If you want to go back, export a backup first, uninstall, then install the Kotlin APK.
- **The old release label doesn't match the app.** An earlier GitHub release was labelled `v1.9.0.part4`, while the Kotlin APK itself reports 1.6.0 in its manifest. The label and the app's `versionName` never lined up. We didn't relabel the APK to make it look tidy — the number Android actually cares about is the versionCode, and those are 20 and 22 as shown above.

## What's new in 2.0

The headline change is a real software DSP engine written in Rust, wired into Media3 through JNI. It is **opt-in**: fresh installs and upgrades still start in Legacy mode, and you turn Native on yourself from the Sound Engine screen.

- **A genuine biquad EQ.** Graphic 31- or 10-band, or a 5-band parametric EQ (peaking, low/high shelf, low/high pass), all RBJ biquads in `f64` with smoothed parameters so changes don't click. Older versions mapped the control curve onto whatever bands Android exposed; that limitation belongs to the Legacy path now, not to Native.
- **Effects before the limiter.** Preamp, bass low shelf, treble high shelf, dynamic loudness, stereo width and balance, and a stereo Schroeder reverb, followed by a peak limiter at −1 dBFS and a post-DSP meter for peak, RMS, clipping and limiter gain reduction.
- **A polyphase Kaiser windowed-sinc resampler** with Fast, Balanced and High quality, for manual resampling in Native mode. Same-rate playback stays untouched.
- **An honest bypass.** Flat settings and Bypass mode are bit-exact inside the app's processing chain — the engine doesn't quietly process audio you asked it to leave alone.
- **A safe fallback.** If the native library is missing or fails to load, the app drops back to Legacy and the music keeps playing. The Rust library ships for `arm64-v8a`, `armeabi-v7a` and `x86_64`; 32-bit x86 devices simply run Legacy.
- **Sound Engine and Diagnostics.** One screen shows the DSP mode and library status, an EQ response curve computed from the actual RBJ coefficients rather than drawn from the sliders, and a live analyzer. The Diagnostics tab separates three layers — the source file, what the app did to it, and the Android output route — including the real `AudioTrack` route when Android reports it and an underrun counter.
- **Metadata recovery for files with empty tags.** Four layers, most honest first: a built-in RIFF reader for WAV `LIST INFO` and embedded ID3v2 tags that Android's reader misses, then a clearly labelled guess from the filename and folders, then an optional MusicBrainz lookup, then manual editing, which always wins. The MusicBrainz step sends only the cleaned title and the track duration, it has a switch in Settings to turn it off entirely, and your music files are never rewritten.
- **A library that survives a restart.** The whole library — metadata, folders and favourites — is cached as versioned JSON, so reopening the app doesn't mean rescanning it. Older installs migrate once, and a damaged cache falls back to migration instead of an empty screen.

The beta APK comes from CI run #245, which passed 173 Kotlin tests and 75 Rust tests, including numeric DSP test vectors: measured EQ response against the analytic RBJ magnitude, limiter ceiling on loud waveforms, and reverb decay. That's evidence the maths is right. It isn't evidence about your phone.

Since that release, beta.1 has been phone-tested by the developer: the library loaded from cache, the Rust Native engine loaded and ran without falling back, ALAC at 96 kHz played with lyrics, and the underrun counter stayed at zero. That test also surfaced real bugs — a missing cover for a fully tagged track, a stale diagnostics readout, and a theme switch that didn't work. Fixes for those are in beta.2, which passed CI run #248 (212 Kotlin tests, 75 Rust tests) and is now the newest Android prerelease linked above; it has **not been phone-tested yet**.

## Honest limitations

These aren't fine print, they're the reason the beta is a beta.

- **No bit-perfect claim, no exclusive USB, no DAC sample-rate readout.** All audio still leaves through Android's `AudioTrack` and the system mixer (`AudioFlinger`), plus system volume. Android's public API can't tell us the final rate or bit depth at your DAC, or whether the mixer resampled after the app handed audio over.
- **"Hi-Res" describes the source file.** A 24-bit/96 kHz FLAC is reported as what it is. That isn't a promise about the output, which depends on the decoder, the Android audio path, the hardware and the DAC.
- **Bypass only bypasses the app.** It skips EQ, DSP, the limiter and (when inactive) the resampler. The decoder, Media3 Sonic if you've changed speed or pitch, the Android mixer and the output device are all still in the chain.
- **The Legacy EQ is still device-dependent.** In Legacy mode the 10/31-band UI maps its curve onto bands Android exposes, and Bass Boost uses Android's optional playback-session effect. Native is the path with independent biquads.
- **Testing is narrow so far.** Real-device testing has happened on the developer's main phone, including beta.1 as described above; beta.2 hasn't been phone-tested yet. Other OEMs, older Android versions (API 26–30), 32-bit ARM devices, external USB DACs and Bluetooth codecs haven't had proper field testing yet.
- **Battery hasn't been measured.** Long sessions with Native mode, 31-band EQ, reverb and the High resampler — screen off included — still need real numbers before anyone claims it's light.
- **The underrun counter resets.** It reads the active `AudioTrack`, so it returns to zero when Media3 creates a new one, and it says nothing about Bluetooth packet drops or glitches inside a DAC.

## Everything else the player does

None of this went away in 2.0.

- Automatic library scan through Android MediaStore, plus manual import with the Storage Access Framework and a rescan button that merges results without deleting favourites.
- Playback through Media3 ExoPlayer and a MediaSessionService, with shuffle, repeat, A–B repeat, recently played, search, sorting and favourites.
- Lyrics from embedded MP3 ID3v2 USLT/TXXX and FLAC Vorbis Comment LYRICS, plus manual LRC/TXT import.
- Playback speed 0.5×–2.0× and pitch shift ±12 semitones.
- Live visualizer — waveform, spectrum, circular, oscilloscope and particles — with 15/30/60 FPS and quality controls.
- ZIP backup and restore covering library references, favourites, lyrics, EQ, DSP, tempo/pitch and visualizer preferences. Music files aren't included, and SAF permissions may need granting again on another device.

## Formats

The standard Android/Media3 path covers MP3, AAC (including AAC in M4A/MP4), WAV, FLAC, Ogg Vorbis and Opus, subject to what your Android build provides. Two formats get extra help:

- **ALAC**, through a Media3 FFmpeg software decoder, for files the platform decoder can't play.
- **AIFF and AIFF-C** (`.aif` / `.aiff` / `.aifc`), through an extractor written for this app, since Media3 1.5.1 ships none. It covers uncompressed PCM (big-endian `NONE` and little-endian `sowt`, 8/16/24/32-bit) and mu-law/A-law pass-through. Other AIFF-C compressions aren't supported.

APE and DSD/DSF/DFF aren't supported.

## Version history

The full history lives in [CHANGELOG.md](CHANGELOG.md). The short version:

- **2.0.0-beta.1** — opt-in Rust DSP engine, resampler, Sound Engine and Diagnostics, metadata recovery, full library cache, three native ABIs. Prerelease.
- **1.6.0** — reworked Now Playing around large square artwork, denser library with two-column album/artist browsing, embedded artwork thumbnails. The Kotlin APK in the current release also carries the library-cache fix, so the list no longer disappears on reopen.
- **1.3–1.5** — Hi-Fi UI refreshes, responsive player layout, FFmpeg ALAC decoding.
- **1.0–1.2** — automatic MediaStore scanning, recently played, A–B repeat.
- **0.6–0.9** — visualizer, lyrics and tempo/pitch, Hi-Res metadata and USB output detection, ZIP backup/restore and the launcher icon. Those milestones were tested on the developer's phone at the time.

## Build

Run **Actions → Build SHYNTAX AUDIO APK**, or trigger the GitHub Actions workflow manually for a branch the push trigger doesn't cover. The build needs JDK 17 and Android SDK 35, and CI also builds the Rust DSP library and the FFmpeg ALAC decoder.

## Contributing

Contributions are welcome — bug reports, feature ideas, documentation, testing on other Android devices, or code. Device testing is especially useful right now, for the reasons listed under limitations.

- Read [CONTRIBUTING.md](CONTRIBUTING.md) before opening a Pull Request.
- Use the [bug report](https://github.com/PedjoeangSolo/shyntax-audio/issues/new?template=bug_report.md) or [feature request](https://github.com/PedjoeangSolo/shyntax-audio/issues/new?template=feature_request.md) templates.
- Read the [Code of Conduct](CODE_OF_CONDUCT.md) and [Security Policy](SECURITY.md).
- Submit changes through a fork and Pull Request. Everything gets reviewed before merging.

Repository: https://github.com/PedjoeangSolo/shyntax-audio
