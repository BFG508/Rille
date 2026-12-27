# Changelog

Newest first. Versions follow [Semantic Versioning](https://semver.org): the number lives in [VERSION](VERSION) and the build reads it from there.

## 1.3.1 (2026-12-27)

### Added

- Dual-device headphone cue mode on Android 6.0 and later using a second stereo `AudioTrack` routed with `setPreferredDevice`. When a device rejects or collapses simultaneous routing, Rille closes the secondary track and falls back to normal output without interrupting playback.
- Additional Rust and Kotlin unit tests covering streaming decode, cancellation, recorder ring overflow, split/dual cue routing, clock sync, and the cue ring buffer.

### Fixed

- Fixed a startup crash (`NoClassDefFoundError` on `AudioDeviceInfo`) on Android 5.0 and 5.1 (API 21 and 22) by isolating API 23 audio device calls.
- Fixed a race condition when starting M4A recording where tracks started right after pressing record could appear in the initial tracklist.

### Changed

- Moved `logo.svg` and brand proposals into `brand/`, keeping only `social-preview.png` in `.github/assets/`.
- Added an automatic zero-`unsafe` check and secret cleanup to GitHub Actions workflows.

## 1.3.0 (2026-12-27)

### Changed

- Replaced the entire C++ audio engine, Oboe and dr_libs with a Rust engine using Symphonia and the `jni` crate. The repository now uses only Kotlin and Rust.
- Enforced `#[forbid(unsafe_code)]` across all Rust engine modules, `jni::imp` and `tests/engine/engine_tests.rs`, with zero `unsafe` blocks in our Rust code.
- Moved Android audio output (`AudioTrack`), microphone input (`AudioRecord`), platform decoding (`MediaExtractor` and `MediaCodec`) and master recording (`WAV` and `MediaMuxer` `M4A`) into Kotlin for API 21 to 36 compatibility.
- Flattened the repository layout: moved the Rust crate to `rust/`, removed empty package folders under `app/src/main/kotlin/`, moved brand assets and social preview into `.github/assets/`, and enabled Room schema export in `app/schemas/`.
- Updated the README, repository metadata, and GPL-3.0-or-later licence documentation.

### Fixed

- Improved compatibility across Android 5.0 to 16, small and large screens, RTL layouts, display cutouts, D-pad/keyboard navigation and 16 KB ELF alignment on 64-bit targets.
- Fixed audio loading, preview, recording and UI bugs discovered during the full compatibility audit, and removed dead code.

## 1.2.0 (2026-12-25)

### Added

- Digital piano to play over the mix: grand, electric, organ and synth, with sustain and seven octaves. It marks the notes that belong to the key of the track that leads, and can be limited to them. A connected MIDI keyboard plays it while it is on screen.

### Improved

- Beat grids follow the whole track. The tempo is corrected until the attacks of every part of the song line up, so a grid no longer drifts towards the end, and round tempos come out round.
- Two decks in sync stay within 0.07 ms of each other with key lock on. It was up to 0.94 ms.
- Smaller download, 14 MB instead of 20, with the same functions. The audio engine is one native library instead of three, the demo tracks are encoded at a variable rate and the longest one-shot pads are compressed. Loops and drums are still lossless.
- Fewer wake-ups while the app is on screen, and fewer readings of the library while it is being analysed.

### Changed

- Tracks analysed by 1.1.0 are measured again in the background to get the finer grid. Grids corrected by hand in 1.1.0 have to be corrected again. From this version on, analysing again keeps them.
- Kotlin sources moved to `app/src/main/kotlin`. Oboe is built from source, inside the project.

## 1.1.0 (2026-12-25)

First version named **Rille**. Earlier ones were called Surco.

The application id is now `app.rille.dj`, so Android treats it as a different app: it installs next to Surco instead of updating it, and does not inherit its cues, playlists or settings.

### Added

- Automix keeps its queue when the app is closed.
- Automix queue order by drag, by shuffle, or by tempo and key.
- Automix countdown and next track in the top bar.
- Playlists can be reordered by drag and mixed from start to finish.
- A second tap to confirm anything that deletes.
- Banner for the Android TV home screen.
- GPL-3.0 licence.

### Changed

- New name, logo and icon.
- The interface is always in Spanish. Code, file names and documentation are in English.
- Automix no longer repeats a song it has already played, avoids the same artist twice in a row when it can, and takes into account the key each track is actually sounding in.
- Better use of space on tall, narrow and landscape screens.
- Build moved to Gradle 9.7.1 and Android Gradle Plugin 9.5.3.

### Removed

- Spotify integration.
- English interface.

### Fixed

- Moving or renaming a music file lost its cues and its place in playlists.
- A folder that could not be read for a moment dropped its tracks from the library.
- Automix could pick the track that had just finished.
- After a mix, the tempo could stay where it was instead of gliding back to the track's own.
- The pad editor title showed "Pad %d" instead of the pad number.
- Long pad names were split across two lines.

## 1.0.1 (2026-12-25)

### Fixed

- Pressing Play while a track was still opening did nothing.
- The 24 sampler sounds were silent.
- Releasing a hot cue overshot the cue point when a brake time was set.
- Audio did not come back after the system closed the output.
- Possible freeze with loops on x86 devices.

## 1.0.0 (2026-12-24)

First version.

- Two or four decks with bar-accurate sync, key lock, hot cues, loops and rolls.
- Mixer with three-band EQ, filter, effects, headphone cue and limiter.
- Tempo, key, loudness and song-part analysis on the device.
- Automix with four styles: blend, filter, echo and cut.
- Sampler with 24 sounds, and recording to WAV or M4A.
- Audius streaming, MIDI controllers and keyboard control.
- Android 5.0 and later, on phones, tablets, foldables, Chromebooks and TVs.
