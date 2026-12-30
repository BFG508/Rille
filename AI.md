# Common guide for AI assistants

This guide holds the shared rules for **Rille**, a DJ app for Android. Read it in full before you change the repository. Each assistant has its own entry file, which loads this one: [AGENTS.md](AGENTS.md), [CLAUDE.md](CLAUDE.md) and [GEMINI.md](GEMINI.md).

## Context and scope

- Resolve every path from the repository root, even if the task starts in a subfolder.
- Check which tools, network access and permissions the session has. Do not assume them.
- Never claim that you read a file or ran a command when you did not.
- The owner's explicit instructions win over this guide. The guide never widens your permissions.

## Where things are

| Area | Place |
|---|---|
| App entry point and MIDI controllers | `app/src/main/kotlin` |
| Interface | `app/src/main/kotlin/ui` |
| Decks, mixer, effects, sampler, piano, automix, recording | `app/src/main/kotlin/audio` |
| Library, database, analyses, artwork, Audius and settings | `app/src/main/kotlin/data` |
| Audio engine in Rust | `rust` |
| On-screen text | `app/src/main/res/values/strings.xml` |
| Tests | `tests/unit`, `tests/device` and `tests/engine` |
| Build, signing, releases and architecture | [README.md](README.md) |
| What changed in each version | [CHANGELOG.md](CHANGELOG.md) |

## Language

- Talk to the owner in Spanish from Spain, unless they ask for another language.
- Write code, comments, file names, documentation and commits in English.
- Write everything the user of the app sees in Spanish. It goes in `strings.xml`, never in the code.

## Anti-slop skills

They are Git submodules in `submodules/skills`. Read the one that applies before you start:

| When | Skill |
|---|---|
| Writing or editing prose: README, changelog, release notes, on-screen text | `submodules/skills/cursor-plugins/pstack/skills/unslop/SKILL.md` |
| Reviewing the app's screens or how they behave | `submodules/skills/unslop-anything/skills/unslop-anything/SKILL.md` |
| Designing or reworking the interface | `submodules/skills/unslop-ui/skills/unslop/SKILL.md` |

Rille's brand wins over any default in a skill. The logo is `brand/logo.svg`. The colours, typeface and text styles are in `app/src/main/kotlin/ui/Theme.kt`. Colour means a deck or a state.

If the folders are empty, run `git submodule update --init --depth 1`. Read what changed in a skill before you commit a newer version of it, because assistants follow it.

## Optional interface skills

Use these guides when they fit the task. Follow this project's language,
visual identity and platform conventions.

- For labels, instructions and error messages, read
  `submodules/skills/taste-skill/skills/taste-copywriting/SKILL.md`.
- For interaction feedback, spacing and motion, read
  `submodules/skills/make-interfaces-feel-better/skills/make-interfaces-feel-better/SKILL.md`.
- For web layouts, typography and visual hierarchy, read
  `submodules/skills/demolab/skills/gemini-frontend-design/SKILL.md`.

Fetch the pinned guides with `git submodule update --init --depth 1 -- submodules/skills`.

## Repository

- Run `git status --short` before you edit. Keep changes that are not yours.
- Commit or push only when the owner asks. Work goes straight to `main`: only the owner creates branches, and Dependabot stays off.
- `secrets/` holds the signing key and its passwords. Never open, print, copy or publish what is inside. Gradle reads it on its own.
- Never commit APK files, `local.properties`, build output, or paths and personal data from someone's computer.
- Put every test in `tests/`.

## Rules for the code

- Zero `unsafe` blocks, `unsafe fn`, `unsafe impl`, or `unsafe trait` in Rust. `#[forbid(unsafe_code)]` is enforced on `analysis`, `decode`, `dsp`, `engine`, `jni::imp`, and `tests/engine/engine_tests.rs`. `lib.rs` sets `#![deny(unsafe_code)]` solely so `jni.rs` can declare the one-line `#[no_mangle]` export shims required by Android's `System.loadLibrary`.
- Android platform APIs (`AudioTrack`, `AudioRecord`, `MediaExtractor`, `MediaCodec`, `MediaMuxer`, and `ParcelFileDescriptor` I/O) live in Kotlin. Rust connects to Kotlin through the safe `jni` crate.
- The audio render loop avoids allocations and never calls back into Java. It gets orders from a bounded ring buffer, retires dropped payloads through a trash ring buffer, and publishes snapshots through double-buffered views.
- `Op` and the parameter numbers in `audio/Ops.kt` mirror `enum Op` in `engine/engine.rs` and the `match` blocks in `jni.rs`. Change them together.
- Moving parts of the screen read the engine once per frame and draw without recomposing.
- A change to the database needs a higher version and a migration in `data/Db.kt`. Users keep their cues, playlists and history.
- A change to what `Analysis::save` writes needs a higher `K_VERSION` in `analysis.rs`. A grid corrected by hand has a confidence of exactly 1 and must survive a new analysis.
- Loops and drums in the sampler stay in FLAC. MP3 is only for long one-shot sounds.
- The app runs on Android 5.0 and later, on four processor types, in portrait and landscape, from phones to tablets and TVs. Check that a change works on all of them.
- Ask before you add a dependency. Some versions are [held back on purpose](README.md#versions-held-back-on-purpose), because newer ones need Android 6.

## Checks

Run these before you say that a change is finished:

```
gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug
```

- Run `gradlew :app:connectedDebugAndroidTest` when the change affects how the app plays, records, mixes or stores data. It needs a phone or an emulator.
- Run the engine tests (`cargo test --manifest-path rust/Cargo.toml --release`) when the change touches `rust/`. The [README](README.md#engine-tests) says how.
- Confirm that `unsafe` only appears in `forbid`/`deny`/`allow(unsafe_code)` lint attributes across `rust` and `tests/engine` (with `allow(unsafe_code)` restricted to the `#[no_mangle]` shims in `jni.rs`).
- Look at a screenshot in portrait, landscape and tablet size when the change touches the interface.
- A test for a bug must fail without the fix.
- Report what you could not check. An emulator says nothing about how the app sounds, its latency on a real phone, or a physical MIDI controller.

## Releases

Follow [Releasing a version](README.md#releasing-a-version). In addition:

1. Install the new APK over the previous release and check that tracks, cues and pads are still there.
2. Check that the signing certificate is the same as in the previous release. Android refuses the update otherwise.
3. Push, and wait for the GitHub build to pass before you publish.

## Keeping this guide up to date

Change shared rules here and keep the entry files short. If a rule also appears in the README, change both.
