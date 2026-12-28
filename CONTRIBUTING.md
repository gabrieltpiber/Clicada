# Contributing to clicada.

Thanks for your interest in contributing to **clicada.**.

Before writing code, read [AGENTS.md](./AGENTS.md) for the architecture, invariants, and pitfalls that keep the camera, darkroom queue, and Rust engine reliable.

## What we're looking for

Small, focused bug fixes, parser/engine hardening, test coverage, and documentation improvements are the easiest to review and merge.

If you want to add a new film look, change camera/darkroom workflows, or refactor the engine or UI, **open an issue first** to align on the design before investing time in a large pull request.

## Pull request guidelines

- **One problem per PR.** Keep bug fixes, features, and refactors in separate branches (`feat/<name>`, `fix/<name>`, `docs/<name>`).
- **Conventional Commits.** Use `feat:`, `fix:`, `refactor:`, `docs:`, or `chore:` commit prefixes, without co-author trailers.
- **Respect core invariants:**
  - **Offline and private:** never add `INTERNET` permission or enable Android cloud backup (`ManifestPrivacyTest` enforces this).
  - **CPU ground truth:** GPU compute backends (`Vulkan` / `OpenGL ES`) must deterministically match the pure-Rust CPU path in `engine/`.
  - **ABI and persistence stability:** never reorder or rename persisted enum variants (`Look`, `Body`, `Optic`, `Aspect`, `GrainBackend`), never rename the `com.camapp.probe` package/application ID, and update `app/proguard-rules.pro` for any new JNI entry point or persisted enum.
  - **Hostile DNG input:** validate all strip offsets, dimensions, and allocation sizes before unpacking; never panic across JNI.
- **Show your verification.** "Tests pass" is not enough — state what you ran and what you observed. For UI changes, attach before/after screenshots (across portrait, landscape, or large font scale when relevant).

## Running checks locally

### Rust engine (host, no Android SDK required)

```sh
cd engine
cargo test
cargo fmt --check
cargo clippy --all-targets -- -D warnings
```

### Android app (JDK 21 required)

```sh
# macOS / Linux (use .\gradlew.bat on Windows)
./gradlew testDebugUnitTest testReleaseUnitTest lintDebug lintRelease
./gradlew compileDebugAndroidTestKotlin assembleDebug assembleRelease
```

### Physical Android devices

> [!CAUTION]
> **Never run `./gradlew connectedDebugAndroidTest` on a phone with photos you want to keep.** Gradle uninstalls the app at the end of `connectedAndroidTest`, permanently deleting all private DNG originals in `no_backup/`.

On a physical phone, install in place and run targeted tests with `am instrument`:

```sh
./gradlew assembleDebug assembleDebugAndroidTest
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell am instrument -w -e class com.camapp.probe.render.EngineContractTest \
  com.camapp.probe.test/androidx.test.runner.AndroidJUnitRunner
```

## License

By contributing, you agree that your contributions will be licensed under the [MIT License](./LICENSE).
