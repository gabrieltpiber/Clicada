# clicada.

clicada is an offline Android RAW camera and film darkroom. Shoot Bayer DNGs with Camera2, keep the private negatives on the phone, and develop them locally through a pure-Rust photographic engine (`engine/`) wrapped by a Jetpack Compose app (`app/`).

Everything runs on-device without accounts, analytics, or network access. See [README.md](README.md) for the user-facing overview, looks, and build prerequisites.

## What makes clicada special

These are the core properties we do not compromise on.

### 1. Offline and private by construction

The app asks only for `CAMERA`, declares no `INTERNET` permission, and opts out of Android cloud backup and device transfer (`allowBackup="false"`). Private DNG originals live under app-private `no_backup/` until the user explicitly exports them. `ManifestPrivacyTest` locks these manifest and backup guarantees in.

### 2. Pixel honesty and real film physics

The CPU path in `engine/` defines the ground-truth image. Optional Vulkan and OpenGL ES compute backends (`engine/android/src/gpu/`) exist for speed only and must match CPU output deterministically.

- Full-size scans are encoded by our pure-Rust **4:4:4 Q95 JPEG** encoder (`engine/src/jpeg.rs`) to preserve three-layer colour dye grain — never Android's forced 4:2:0 `Bitmap.compress`.
- Darkroom `Frame` previews render up to 4096 px on the long edge (2048 px OOM fallback) and switch from `FilterQuality.High` to crisp `FilterQuality.None` at `1:1` and above, matching the `Detail` and `Grain` microscopes.
- Film looks (`Daylight`, `Tungsten`, `Overcast`, `Two-Strip`, etc.) are original designs describing a mood, never trademarked film names.

### 3. Durable queue, never lose an original

Capture writes and fsyncs the DNG before acknowledging the shot. The darkroom queue (`FrameQueue` + Room in `FULL` synchronous mode + `QueueBackup` beside the database) survives crashes, process death, and database corruption. Thermal pressure and low memory pause background work cleanly instead of crashing the camera or darkroom.

### 4. Format and crop stay orthogonal

Camera bodies (`Super 16`, `Half Frame`, `35 mm`, `Medium Format`) control film gauge and grain coarseness only. Frame aspect (`Full`, `3:2`, `4:5`, `1:1`, `16:9`) is an independent, orientation-aware cut defaulting to `Full` (uncut sensor).

## Ways to hurt yourself

1. **Never run `gradlew connectedDebugAndroidTest` on a physical developer phone.** Gradle uninstalls the app at the end of `connectedAndroidTest`, which permanently deletes all private DNG originals in `no_backup/`. On a real phone, always install in-place with `adb install -r` for both `app-debug.apk` and `app-debug-androidTest.apk`, then run targeted tests with `adb shell am instrument`. (Emulators or scratch test devices are fine.)
2. **Never rename the legacy `com.camapp.probe` identity.** `applicationId`, Kotlin package `com.camapp.probe`, Room schemas in `app/schemas/`, and `QueueBackup` headers intentionally keep the old `CamApp` name so updates install cleanly over existing copies without losing photos or settings.
3. **Enum order is a JNI and persistence ABI.** `Look::ALL`, `Body::ALL`, `Optic::ALL`, `Aspect::ALL`, and `GrainBackend` pass numeric indices across JNI (`NeutralRenderer.kt` ↔ `engine/android/src/film.rs`), and enum constant names are persisted in Room, recipes, and preference files. Append new variants only at the end, never reorder or rename persisted constants without a migration, and keep every persisted enum in `app/proguard-rules.pro`.
4. **Never make a new recipe string collide with a legacy cached scan.** `QueueDesk.cachedScan` requires exact formatted recipe text while the original DNG exists so stale scans are never served under a new interpretation or misaligned with `GrainInspector` / `Loupe` coordinates, while allowing semantic fallback when `originalMissing` is true.
5. **Respect 16 KB page alignment and R8 release builds.** `app/build.gradle.kts` (`BuildEngine`) compiles SPIR-V shaders and checks every built `.so` (`arm64-v8a` and `x86_64`) for 16 KB ELF `PT_LOAD` alignment, and release builds enable `isMinifyEnabled` and `isShrinkResources`. Any new JNI entry point or persisted enum must be kept in `app/proguard-rules.pro` and verified with `assembleRelease`.
6. **Watch out for Compose `Image(bitmap)` painter caching.** `Image(bitmap = ..., filterQuality = ...)` internally keys its `BitmapPainter` only on the bitmap, silently ignoring dynamic `FilterQuality` changes. Draw directly (as `PhotoStage.kt` does) or key the painter on both bitmap and quality.

## Where code lives

- `engine/` — Pure-Rust photographic engine (`clicada-engine`, `#![forbid(unsafe_code)]`, zero Android dependency):
  - `src/dng.rs`, `src/demosaic.rs` — Hostile-input-safe Camera2 Bayer DNG reader and demosaic.
  - `src/film/` — Emulsion, optical halation/irradiation, print curves, and look definitions.
  - `src/grain/` — Deterministic crystal and soft-cloud grain (`*.comp` compute shaders live here).
  - `src/kit.rs` — Film gauge (`Body`), lens optics (`Optic`), focal zoom, and frame crop (`Aspect`).
  - `src/jpeg.rs` — Pure-Rust 4:4:4 JPEG encoder with embedded sRGB ICC profile.
  - `examples/` — Host CLI tools (`film_scan`, `render_bench`, `grain_bench`, `grain_lab`) for offline rendering and profiling.
- `engine/android/` — Thin JNI + Vulkan/GLES bridge (`clicada-engine-android`, the only crate allowed `unsafe`). Panics must unwind (`panic = "unwind"`) and convert to Java exceptions.
- `app/src/main/java/com/camapp/probe/` — Android app:
  - Camera2 capture & viewfinder (`CameraConnection.kt`, `CameraProfile.kt`, `Viewfinder.kt`, `FinderOverlay.kt`, `Framing.kt`).
  - Darkroom UI (`Darkroom.kt`, `DarkroomModel.kt`, `PhotoStage.kt`, `FullscreenPhoto.kt`, `Microscope.kt`, `KitSheets.kt`, `KitArt.kt`, `FilmArt.kt`, `TactileChrome.kt`).
  - Durable queue & storage (`queue/FrameQueue.kt`, `queue/QueueDatabase.kt`, `queue/QueueBackup.kt`, `queue/ScanFiles.kt`, `QueueDesk.kt`).
  - Engine bridge & render models (`render/NeutralRenderer.kt`, `render/CameraKit.kt`, `render/Look.kt`, `render/Adjustments.kt`).
  - Thermal and memory gating (`resources/Phone.kt`, `resources/ResourceGate.kt`).
- `app/schemas/` — Committed Room schema JSONs used by migration tests.

## Building and verifying

### Host checks

- **Rust engine (no Android SDK needed):**
  ```sh
  cd engine
  cargo test
  cargo fmt --check
  cargo clippy --all-targets -- -D warnings
  ```
- **Android app (requires JDK 21 — Gradle 8.13 fails on newer JDKs such as JDK 26, so point `JAVA_HOME` at JDK 21 if needed):**
  ```sh
  # Windows: .\gradlew.bat ...   macOS/Linux: ./gradlew ...
  ./gradlew testDebugUnitTest testReleaseUnitTest lintDebug lintRelease
  ./gradlew compileDebugAndroidTestKotlin assembleDebug assembleRelease
  ```
  `assembleDebug` and `assembleRelease` run `buildEngine` (compiling SPIR-V shaders, building `arm64-v8a` and `x86_64` via `cargo-ndk`, and verifying 16 KB ELF alignment).

### Physical device checks

The primary physical test target is the **Samsung Galaxy S23 (`SM-S911B`)**. Always distinguish real device measurements (noting `Thermal Status`) from host estimates or emulator runs.

```sh
./gradlew assembleDebug assembleDebugAndroidTest
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell am instrument -w -e class com.camapp.probe.render.EngineContractTest \
  com.camapp.probe.test/androidx.test.runner.AndroidJUnitRunner
```

Verify visual UI changes on the device (or inspect captures across portrait, landscape, and large font scale) rather than trusting layout math alone.

## Taste and conventions

- **Keep complexity at the boundaries.** Pure photographic math stays in `engine/`; JNI marshalling stays thin in `engine/android/`; state and durability live in `DarkroomModel` / `QueueDesk` / `FrameQueue`; Compose screens stay clean and tactile.
- **Treat every DNG as hostile input.** Validate dimensions, strip offsets, pitches, and allocation products before unpacking. Never panic across JNI and never fall back to an embedded JPEG preview.
- **Keep comments short and high-value.** Explain constraints, hardware quirks, or invariants the code cannot express on its own; do not narrate control flow.
- **Keep scratch artifacts out of the repo.** Store temporary renders, comparison strips, and ad-hoc device logs outside the worktree.
- **Branches and commits.** Use one branch per feature (`feat/<name>`), Conventional Commits (`feat:`, `fix:`, `refactor:`, `docs:`, `chore:`), and omit co-author trailers.
- **Speak up when a rule conflicts with the task.** Treat these as strong defaults — flag tradeoffs clearly and let the maintainer decide.
