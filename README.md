<p align="center">
  <img src="./app/src/main/res/drawable-xxxhdpi/night_flash.png" width="96" height="96" alt="clicada. Night Flash icon" />
</p>

<h1 align="center">clicada.</h1>

<p align="center">An offline Android RAW camera and pure-Rust film darkroom.</p>

<p align="center">
  <a href="#what-you-get"><strong>Features</strong></a> ·
  <a href="#film-looks">Film looks</a> ·
  <a href="#camera-kit--grain">Camera kit</a> ·
  <a href="#build-from-source">Build from source</a> ·
  <a href="./CONTRIBUTING.md">Contributing</a> ·
  <a href="./LICENSE">License</a>
</p>

Shoot uncompressed Bayer DNGs with Android Camera2, keep the private negatives on your phone, and develop them locally through a pure-Rust photographic engine.

No accounts, no cloud uploads, no telemetry, and no internet permission — everything runs on-device.

## What you get

- **Offline and private by construction.** Asks only for `CAMERA`, declares no `INTERNET` permission, and opts out of Android cloud backup and device transfer (`allowBackup="false"`). Private DNG originals live in app-private `no_backup/` storage until you explicitly export them.
- **Real film physics in pure Rust.** Emulsion curves, optical halation and highlight irradiation, lens optics, and three-layer colour dye grain live in `#![forbid(unsafe_code)]` Rust (`engine/`), accelerated deterministically on-device by Vulkan and OpenGL ES compute shaders.
- **Pixel-honest scans and previews.** Full-size exports use a pure-Rust **4:4:4 Q95 JPEG** encoder with an embedded sRGB ICC profile so colour dye grain is never smeared by Android's 4:2:0 encoder. Darkroom previews render up to 4096 px and switch to crisp nearest-neighbor (`1:1+`) with deep zoom and a fullscreen viewer.
- **23 original film looks + Neutral.** From halated night stocks (`Tungsten`, `Cyberpunk`, `Midnight`) to daylight, monochrome, and cinema palettes (`Daylight`, `Overcast`, `Afternoon`, `Matinee`, `Two-Strip`, `Three-Strip`, `Ortho`, `Silver`, and more) and bolder experiments (`Cross Process`, `Chrome`, `Redscale`, `Pastel`, `Velvet`, `Expired`). Every recipe describes a mood — never a trademarked film name.
- **Orthogonal format, crop, and optics.** Four film gauges (`Super 16`, `Half Frame`, `35 mm`, `Medium Format`) control grain coarseness independently from frame crop (`Full`, `3:2`, `4:5`, `1:1`, `16:9`), paired with four lens optics and `35 / 50 / 70 mm` framing.
- **Durable darkroom queue.** Shots are written and `fsync`ed before acknowledging the shutter. The queue survives crashes, process death, and database corruption, and pauses automatically under thermal or memory pressure.
- **Open source.** Source code is MIT licensed, with zero subscriptions or lock-in.

## Film looks

Every film starts from the same simulated emulsion and differs in spectral response, halation, print curve, and colour balance. **Neutral** renders a plain scan without film.

| Look | Balance | Character |
| --- | --- | --- |
| **Tungsten** | 3200 K | Warm night light with red halos around lamps |
| **Cyberpunk** | 4000 K | Indigo shadows, amber lamps, and a wide glow |
| **Daylight** | 5500 K | Natural colours, clean blacks, and a soft warm glow |
| **Midnight** | 3200 K | Streets after dark with a cool blue glow |
| **Silver** | 3200 K | Classic black and white |
| **Neutral** | As shot | Plain render without film |
| **Ochre** | 5500 K | Golden sand and soft, muted skies |
| **Three-Strip** | 5500 K | Rich, distinct primary colours |
| **Portrait** | 5500 K | Gentle highlights and warm skin |
| **Bleach Bypass** | 5500 K | Muted colour and dense blacks |
| **Lagoon** | 5000 K | Cyan shadows and warm faces |
| **Instant** | 5500 K | Soft, warm paper and lifted blacks |
| **Super 16** | 5000 K | Earthy greens and reds with coarse 16 mm grain |
| **Ortho** | 5500 K | Black and white with darker reds and lighter blues |
| **Overcast** | 5500 K | Quiet blues and greens, rich shadows, natural skin |
| **Afternoon** | 5500 K | Amber highlights over deep blacks |
| **Matinee** | 5500 K | Soft cinema greens, open shadows, gentle highlights |
| **Two-Strip** | 5500 K | Two colour records: warm faces against jade and turquoise |
| **Cross Process** | 5500 K | Teal shadows, yellow highlights, and loud colour |
| **Chrome** | 5500 K | Slide-like contrast and pure colour with little latitude |
| **Redscale** | 5500 K | Every colour from ember to amber, without any blue |
| **Pastel** | 5500 K | Airy coral, mint, and powder blue over firm shadows |
| **Velvet** | 5000 K | Deep reds and amber light over green shadows |
| **Expired** | 5500 K | Plum shadows, sallow light, and grain swollen with age |

> **Note:** Every recipe is an original design and does not reproduce a trademarked commercial stock. Legacy photos previously saved in **Black Sun** remain intact and exportable, though new photos use **Ortho**.

## Camera kit & grain

Format, crop, optics, and grain are decoupled so you can mix them freely both while shooting and later in the Darkroom:

- **Film bodies (gauge / grain scale):** `Super 16`, `Half Frame`, `35 mm` *(default)*, and `Medium Format`. Controls physical grain coarseness only — switching gauge never crops your shot.
- **Frame aspect (independent cut):** `Full` *(default, uncut sensor)*, `3:2`, `4:5`, `1:1`, and `16:9`. Orientation-aware cuts switchable live in the viewfinder or inside the Darkroom **Body** sheet.
- **Lens optics & focal lengths:** `Standard`, `Soft Focus`, `Vintage Compact`, and `Plastic Glass`, with `35 mm`, `50 mm`, and `70 mm` framing.
- **Film grain:** **Soft clouds** *(default, scanner-like overlapping dye clouds developed automatically in the queue)* and **Crystals** *(hard-edged halide grain developed interactively while a photo is open)*. Grain can be toggled off anytime and requires at least 1000 px on the long edge.
- **Inspection & fullscreen:** Tap any photo (or the expand icon) for a full-bleed black fullscreen viewer with deep zoom up to **6 screen pixels per photo pixel** and double-tap straight to **1:1 native pixels**. Switch between **Frame** (up to 4096 px), **Detail** (512 × 512), and **Grain** (256 × 256) microscopes, or hold **Compare** against Neutral.

## From shot to print

- **Shoot:** Tap the viewfinder to focus and meter, dial exposure with **−** / **+**, and preview your crop live. Each shot saves and `fsync`s its DNG negative before developing so you can keep shooting immediately.
- **Darkroom queue:** Holds every shot and imported DNG (`Waiting`, `Developing`, `Ready`, `Failed`, or `Missing`). Develops one photo at a time in the foreground, pauses automatically on backgrounding, low memory, or high heat, and keeps a sidecar backup beside the Room database for crash recovery.
- **Develop & adjust:** Switch looks, bodies, aspects, optics, and grain non-destructively at any time. Dial **Exposure** (`−3` to `+3` stops), **Balance** (`Film default`, `As shot`, or `2000–7500 K`), **Glow**, and **Shadows**.
- **Export:** **Save JPEG** writes a full-resolution 4:4:4 Q95 scan to Gallery (`Clicada` album) without duplicating already-saved scans. **Export DNG** hands over the untouched original negative with its metadata.

> [!IMPORTANT]
> Originals live only inside **clicada.** — **uninstalling the app permanently deletes them.** clicada opts out of Android cloud backup and device transfer (`allowBackup="false"`). Export any DNGs you want to archive. Saved JPEGs and exported DNGs are ordinary external files that your gallery or cloud apps may sync.

## Requirements & DNG support

- **Android device:** 64-bit (`arm64-v8a` or `x86_64`) phone running **Android 10 (API 29) or later**. Capture requires a rear camera with Camera2 Bayer RAW up to 16 MP (reference test device: Samsung Galaxy S23 `SM-S911B`). Even without RAW capture hardware, the Darkroom can import and develop compatible DNGs.
- **DNG files:** Supports Camera2-style uncompressed 16-bit Bayer DNGs stored in strips, up to **16 megapixels** and **96 MiB**, with valid as-shot neutral, forward matrix, and calibration metadata.
- **Rejected cleanly:** Compressed, tiled, and LinearRaw DNGs are rejected with an explicit reason. Embedded JPEG previews are never substituted for RAW sensor data.

## Build from source

### Prerequisites

- **JDK 21** *(Gradle 8.13 requires JDK 21; point `JAVA_HOME` at JDK 21 if a newer JDK is installed)*
- **Android SDK** Platform 36, Build Tools 35.0.0, and **NDK 29.0.14206865** (`ANDROID_HOME` or `local.properties`)
- **Rust 1.100+** with Android targets:
  ```sh
  rustup target add aarch64-linux-android x86_64-linux-android
  ```
- **[cargo-ndk](https://github.com/bbqsrc/cargo-ndk) 4:**
  ```sh
  cargo install cargo-ndk --locked
  ```

### Rust engine (host, no Android SDK required)

```sh
cd engine
cargo test
cargo fmt --check
cargo clippy --all-targets -- -D warnings
```

### Android app

```sh
# macOS / Linux (use .\gradlew.bat on Windows)
./gradlew testDebugUnitTest testReleaseUnitTest lintDebug lintRelease
./gradlew compileDebugAndroidTestKotlin assembleDebug assembleRelease
```

`assembleDebug` and `assembleRelease` compile the SPIR-V compute shaders, build the native Rust libraries (`arm64-v8a` and `x86_64`) via `cargo-ndk`, and verify **16 KB ELF page alignment** for every `.so`.

By default, `assembleRelease` produces an unsigned APK. To sign a release build with your own keystore (kept outside the repo), set `CLICADA_KEYSTORE_PATH`, `CLICADA_KEYSTORE_PASSWORD`, `CLICADA_KEY_ALIAS`, and optionally `CLICADA_KEY_PASSWORD` — or place `storeFile`, `storePassword`, `keyAlias`, and `keyPassword` in an untracked `keystore.properties` at the repository root.

### Install on a device

```sh
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Installing in place with `adb install -r` preserves existing photos and settings.

> [!CAUTION]
> **Never run `./gradlew connectedDebugAndroidTest` on a physical phone containing photos you want to keep** — Gradle uninstalls the app at the end of the task, deleting `no_backup/`. On a real device, install both APKs with `adb install -r` and run tests via `adb shell am instrument` (see [AGENTS.md](./AGENTS.md)).

> **Legacy package ID:** clicada was originally named CamApp. The `applicationId` (`com.camapp.probe`), Kotlin package, Room schemas, and queue backup headers intentionally preserve that identifier so updates install cleanly over existing copies without losing photos or settings.

## Project layout

| Path | Description |
| --- | --- |
| [`engine/`](./engine) | Pure-Rust photographic engine (`clicada-engine`, `#![forbid(unsafe_code)]`): DNG reader, demosaic, film looks, optics, grain, and 4:4:4 JPEG encoder |
| [`engine/android/`](./engine/android) | Thin JNI + Vulkan / OpenGL ES compute bridge (`clicada-engine-android`) |
| [`app/`](./app) | Jetpack Compose Android app: Camera2 viewfinder, Darkroom UI, durable Room + backup queue, thermal/memory gating |
| [`app/schemas/`](./app/schemas) | Committed Room database schemas used by migration tests |
| [`AGENTS.md`](./AGENTS.md) | Architecture invariants, gotchas, and contributor/agent reference |

## Contributing

Small, focused bug fixes, parser hardening, and test improvements are welcome. Please open an issue first before starting large feature or UI changes.

- Read [CONTRIBUTING.md](./CONTRIBUTING.md) and [AGENTS.md](./AGENTS.md) before opening a pull request.
- Report bugs or propose ideas via [GitHub Issues](https://github.com/gabrieltpiber/Clicada/issues).
- Report security or privacy vulnerabilities privately following [SECURITY.md](./SECURITY.md).

## License

The source code in this repository is licensed under the [MIT License](./LICENSE).

The MIT license applies to the source code. If you publish or redistribute a fork, please use your own app name and icon so it is unmistakably clear that your build is unofficial.
