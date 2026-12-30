<p><img src=".github/assets/social-preview.png" alt="Rille, DJ app for Android with bar-accurate sync" width="100%"></p>

# Rille

Rille is a DJ app for Android with two or four decks, bar-accurate sync and a Rust audio engine with zero `unsafe` blocks. Every platter is engraved with the real waveform of its track, and **one turn is one bar**. Two tracks in sync turn together.

The repository uses only two languages: Kotlin for Android, platform I/O and the interface, and Rust for the audio engine and DSP. The app interface is in Spanish. Code, comments and documentation are in English.

## What it does

| Area | Capabilities |
|---|---|
| Decks and sync | Two or four decks, bar-accurate phase lock, variable-tempo beat grids, key lock, slip mode, spinback and jog scratch |
| Mixer and effects | Channel trim, three-band EQ, sweep filter, crossfader, split cue, 4-channel USB output, dual-device cue with fallback on Android 6+, master limiter and routable beat effects |
| Loops and cues | Quantized beat loops, loop roll, hot cues, beat jump and saved song sections |
| Instruments | Eight-pad sampler with user audio imports and a two-octave digital piano tuned to the deck key |
| Recording and automix | Master output recording to WAV or M4A and automatic transitions between queued tracks |
| Library | Local audio files (folders, SD cards and "Open with"), move-tolerant scanning, playlists, history and Audius streaming without an account |
| Hardware | USB and Bluetooth MIDI controllers with interactive MIDI learn, plus keyboard and D-pad controls |

## Compatibility

| Dimension | Support |
|---|---|
| Android versions | Android 5.0 (API 21) to Android 16 (API 36) |
| Audio backends | Android `AudioTrack` low-latency output on Android 8.0+ (API 26+) with standard stream fallback on Android 5.0 to 7.1 (API 21 to 25), plus `AudioRecord` microphone input |
| Processor architectures | `arm64-v8a`, `armeabi-v7a`, `x86_64` and `x86` with 16 KB page-size alignment on 64-bit targets |
| Screens and input | Phones, tablets, foldables, Chromebooks and TVs in portrait, landscape and multi-window; handles RTL layouts, display cutouts, system keyboards and large font scaling |
| Audio formats | Safe Rust MP3, FLAC and WAV decoding through Symphonia; Android `MediaExtractor` and `MediaCodec` fallback for AAC, M4A, OGG and Opus |

## Install

1. Download the signed APK from GitHub Releases, or build it locally into `app/build/outputs/apk/release/app-release.apk`.
2. Open the APK on the device and allow installation from that source when Android prompts.
3. Grant audio access on first launch. Two demo tracks ship inside the APK so the decks can play right away.

## Controls

| Action | Left deck | Right deck |
|---|---|---|
| Cue | A | J |
| Play or pause | S | K |
| Sync | D | L |
| 4-beat loop | F | H |
| Hot cues 1 to 4 | Q W E R | U I O P |

Comma and full stop move the crossfader. M mixes into the opposite deck. Controls also support D-pad focus, Enter, and arrow keys on TVs and keyboards. Connect a USB or Bluetooth MIDI controller and map any knob, fader or button from the MIDI page in Settings.

## Architecture

Rille uses Kotlin and Jetpack Compose for the interface and Rust for audio. Controls, icons and typeface are custom, with no external UI component library.

```text
rust/src
  engine/       decks, sync, effects, sampler, piano, recording buffer and loader
  analysis.rs   tempo, beat grid, key, loudness, song sections and waveform
  decode.rs     Symphonia MP3, FLAC and WAV decoder pipeline
  dsp/          filters, FFT, sinc resampling and safe ring buffers
  jni.rs        safe JNI bridge to Kotlin via the jni crate
app/src/main/kotlin
  MainActivity.kt, RilleApp.kt and MidiHub.kt (USB and Bluetooth MIDI hub)
  audio/        console, decks, AudioStream, MediaDecode, Tape, automix and service
  data/         library, Room database, stored analyses, artwork, Audius client and settings
  ui/           screens, custom controls, platters and waveforms
tests
  unit/         Kotlin unit tests run on the host computer
  device/       instrumentation tests run on a phone or emulator
  engine/       Rust audio engine tests run directly on the host computer
```

Core engineering rules:

- `analysis`, `decode`, `dsp`, `engine`, `jni::imp` and `tests/engine/engine_tests.rs` enforce `#[forbid(unsafe_code)]`. `lib.rs` uses `#![deny(unsafe_code)]` solely for the one-line `#[no_mangle]` JNI export shims in `jni.rs` that Android requires for `System.loadLibrary`. No `unsafe` blocks, functions, traits or impls exist in our Rust code.
- Android platform APIs (`AudioTrack`, `AudioRecord`, `MediaExtractor`, `MediaCodec`, `MediaMuxer` and file descriptors) live in Kotlin.
- The audio render loop avoids allocations and never calls back into Java. Commands arrive through a bounded ring buffer, retired heap payloads return through a trash ring buffer, and state publishes through double-buffered views.
- The leading deck runs first in every 64-sample block. Follower decks align to it inside the same block.
- Moving parts of the screen read the engine once per frame and draw without recomposing. Waveforms and platters render once in the background, then slide or rotate.
- Colour identifies a deck or a state and never decorates.
- A library scan keeps cues and playlists when a file moves by matching size and name.

## Build

Requirements: JDK 17, Rust stable toolchain with Android targets (`aarch64-linux-android`, `armv7-linux-androideabi`, `x86_64-linux-android`, `i686-linux-android`), Android SDK with platform 36, Build Tools 36.0.0 and NDK 28.2.13676358. Set `sdk.dir=...` in `local.properties`. The Gradle wrapper downloads Gradle 9.7.1 and invokes Cargo directly.

```sh
./gradlew :app:assembleRelease               # Release APK in app/build/outputs/apk/release
./gradlew :app:assembleDebug                 # Debug APK (installs alongside release)
./gradlew :app:testDebugUnitTest             # Kotlin unit tests on the host
./gradlew :app:lintDebug                     # Android lint report
./gradlew :app:connectedDebugAndroidTest     # Device tests for mixing, recording, automix and MIDI
```

On Windows, run `gradlew.bat` instead of `./gradlew`.

### Releasing a version

Update `VERSION`, add release notes to `CHANGELOG.md` and build the release APK. Each release requires a higher version number than the previous one, or Android refuses the update.

On GitHub, pushing a tag matching `VERSION` (for example `v1.2.0`) runs `.github/workflows/release.yml`, builds the signed APK from scratch, checks its signature and SHA-256 hash, and publishes the release with the matching section from `CHANGELOG.md`. It requires the `KEYSTORE_BASE64` and `KEYSTORE_PROPERTIES` repository secrets. Without them, the workflow stops before building and the release is uploaded by hand.

### Signing

Signing credentials live in `secrets/`, which Git ignores: `release.jks` holds the signing key and `keystore.properties` holds `storeFile`, `storePassword`, `keyAlias` and `keyPassword`. **Keep an offline backup of both files and never publish them.** Losing them prevents updating existing installs without uninstalling first. If `secrets/` is absent, Gradle signs the build with the debug key.

### Versions held back on purpose

Compose 1.10, Room 2.8 and Lifecycle 2.10 require Android 6.0 (API 23). The versions pinned in `gradle/libs.versions.toml` are the newest releases that still run on Android 5.0 (API 21).

### Engine tests

`tests/engine/engine_tests.rs` tests transparency, beat grids, sync, bars, loops, key lock, piano tuning, limiter, scratch, analysis, storage, decoding of bundled MP3/FLAC assets and edge cases. Run it directly on the host computer:

```sh
cargo test --manifest-path rust/Cargo.toml --release
```

Pass a test name (`-- sync`) to run a single suite.

### Coding assistants

[AI.md](AI.md) holds the shared repository rules for coding assistants. `AGENTS.md`, `CLAUDE.md` and `GEMINI.md` load it for each tool. `submodules/skills` stores the anti-slop skills as Git submodules; the app builds without them. Fetch them with:

```sh
git submodule update --init --depth 1
```

Tools that read `.claude/skills` expect links there to each skill folder. Git ignores those links, so create them after cloning.

## Licence

Copyright (C) 2026-2027 BFG508. Rille is free software under the [GNU General Public License, version 3](LICENSE) or any later version. You may use, study, modify and share it. Anyone who distributes a modified version must share its source under the same licence. It comes with no warranty.

The bundled demo tracks and sampler sounds were created for this app and may be used freely.

### Third parties

| Component | Licence |
|---|---|
| AndroidX, Kotlin | Apache 2.0 |
| Symphonia (MP3, FLAC, WAV decoding in Rust) | MPL-2.0 |
| jni (safe Rust JNI bindings on Android) | MIT or Apache 2.0 |
| Saira (Omnibus-Type), base of the typeface | [SIL OFL 1.1](app/src/main/assets/licenses/OFL-Saira.txt) |
