## What changes and why


## Checked

- [ ] `gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug`
- [ ] `gradlew :app:connectedDebugAndroidTest`, if it touches audio, mixing, the library or MIDI
- [ ] Engine tests (`cargo test --manifest-path rust/Cargo.toml --release`), if it touches `rust/`
- [ ] Zero `unsafe` in Rust (`#[forbid(unsafe_code)]` stays intact on all engine modules, `jni::imp` and `engine_tests.rs`, with no `unsafe` blocks, functions, traits or impls)
- [ ] Phone in portrait, landscape and tablet size, if it touches the screen
- [ ] A line in `CHANGELOG.md`, if whoever uses the app will notice
