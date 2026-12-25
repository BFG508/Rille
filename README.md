<img src="brand/logo.svg" width="96" alt="">

# Rille

DJ app for Android: two or four decks with bar-accurate sync, mixer, effects, loops, sampler, digital piano, recording and automatic mixing. Runs on Android 5.0 and later, on phones, tablets, foldables, Chromebooks and TVs, in portrait and landscape.

Every platter is engraved with the real waveform of its track, and **one turn is one bar**. Two tracks in sync spin together.

The interface is in Spanish. Code, comments and documentation are in English.

## Install

1. Copy the APK from the project root to the phone and open it.
2. Android asks for permission to install apps from that source. Accept it.
3. On first launch, give access to audio. Two demo tracks are loaded so it can be tried straight away.

## Where the music comes from

| Source | Notes |
|---|---|
| Files on the phone | MP3, AAC/M4A, FLAC, WAV, OGG and Opus. Also from a chosen folder, an SD card, or another app's "Open with". |
| Audius | Open catalogue with thousands of electronic tracks. No account needed. |

## Keyboard

| | Left deck | Right deck |
|---|---|---|
| Cue | A | J |
| Play | S | K |
| Sync | D | L |
| 4-beat loop | F | H |
| Cues 1 to 4 | Q W E R | U I O P |

Comma and full stop move the crossfader. M mixes into the other deck.

## Build

Needs JDK 17 and the Android SDK with platform 36, NDK 28.2.13676358 and CMake 3.31.6. `local.properties` holds the SDK path (`sdk.dir=…`). The wrapper downloads Gradle 9.7.1.

```
gradlew :app:assembleRelease             final APK, in app/build/outputs/apk/release
gradlew :app:assembleDebug               development build, installs next to the final one
gradlew :app:testDebugUnitTest           Kotlin tests
gradlew :app:connectedDebugAndroidTest   mixing, recording, automix and MIDI on a connected phone or emulator
```

### Releasing a version

Change the number in `VERSION`, add what changed to `CHANGELOG.md` and build the final APK. Every release needs a higher number than the last, or Android refuses the update.

On GitHub, pushing a tag with the same number (`v1.2.0`) builds the signed APK and publishes it with those notes. It needs the two repository secrets listed in `.github/workflows/release.yml`; without them it does nothing, and the APK is uploaded by hand.

### Signing

Everything secret lives in `secrets/`, which Git ignores: `release.jks` is the key that signs the APK and `keystore.properties` its passwords (`storeFile`, `storePassword`, `keyAlias`, `keyPassword`). **Keep a copy of both away from this computer and never publish them.** Without them an installed app cannot be updated: it would have to be uninstalled and started from scratch. If they are missing, the project still builds and signs with the debug key.

### Versions held back on purpose

Compose 1.10, Room 2.8 and Lifecycle 2.10 need Android 6. The versions in `gradle/libs.versions.toml` are the newest that still run on Android 5.

## How it is made

Kotlin with Jetpack Compose for the interface, C++20 with Oboe for audio. No component library: controls, icons and typeface are its own.

```
app/src/main/cpp
  engine/     decks, sync, effects, sampler, piano, recording and audio output
  analysis/   tempo, beat grid, key, loudness, song parts and waveform
  decode/     built-in MP3, FLAC and WAV decoders; system codecs for the rest
  dsp/        filters, FFT, resampling
  jni/        bridge to Kotlin
  third_party/  Oboe and dr_libs, built into the one native library
app/src/main/kotlin/app/rille/dj
  audio/      console, decks, automatic mixing, recordings, background service
  data/       library, database, stored analyses, artwork, settings
  online/     Audius
  midi/       controllers
  ui/         screens and controls
tests
  unit/       Kotlin logic, on the computer
  device/     the whole app, on a phone or emulator
  engine/     audio engine, on a phone or emulator
```

Rules worth keeping when changing it:

- The audio thread allocates no memory, waits for nobody and never calls Java. It takes orders from a lock-free queue and publishes its state for the interface to read.
- The leading deck is computed first in every 64-sample block. The others adjust to it within the same block.
- Whatever moves on screen reads the engine once per frame and draws without recomposing. Waveforms and platters are painted once in the background, then only slide or turn.
- Colour means a deck or a state. It never decorates.
- A library scan never deletes a track whose file only moved: it is matched by size and name, so cues and playlists survive.

### Assistants

[AI.md](AI.md) has the rules for coding assistants. `AGENTS.md`, `CLAUDE.md` and `GEMINI.md` load it for each of them. `vendor/skills` has the anti-slop skills they follow, as Git submodules. The app builds without them. To fetch them:

```
git submodule update --init --depth 1
```

Assistants that look in `.claude/skills` need a link there to each skill folder. Git ignores those links, so create them after cloning.

### Engine tests

`tests/engine/EngineTests.cpp` measures transparency, beat grids, sync, bars, loops, key lock, piano tuning, limiter, scratch and analysis. It builds separately and runs on a device:

```
cmake -S app/src/main/cpp -B build/tests -G Ninja -DRILLE_TESTS=ON \
  -DCMAKE_BUILD_TYPE=Release -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=21 \
  -DCMAKE_TOOLCHAIN_FILE=$ANDROID_SDK_ROOT/ndk/28.2.13676358/build/cmake/android.toolchain.cmake
cmake --build build/tests
adb push build/tests/rille_tests /data/local/tmp && adb shell /data/local/tmp/rille_tests
```

With a name (`rille_tests sync`) only that test runs.

## Licence

Copyright (C) 2026 BFG508. Rille is free software under the [GNU General Public License, version 3](LICENSE) or any later version. Anyone may use, study, change and share it; whoever distributes a modified version must share its source under the same licence. It comes with no warranty.

The demo tracks and sampler sounds were generated for this app and may be used freely.

### Third parties

| | Licence |
|---|---|
| Oboe (Google), AndroidX, Kotlin | Apache 2.0 |
| dr_libs, based on minimp3 | Public domain or MIT-0 |
| Saira (Omnibus-Type), the base of the typeface | [SIL OFL 1.1](app/src/main/assets/licenses/OFL-Saira.txt) |
