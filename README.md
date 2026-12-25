<img src="assets/icon.svg" width="64" height="64" alt="">

# CamApp

CamApp is an Android camera and offline darkroom for shooting at night. We want to bring the character of tungsten-balanced colour film to the phone you already carry.

Imagine a portrait outside a late-night diner. The light through the window warms the face, the street falls into cooler shadows, and a soft red glow spills just beyond the neon lettering. You can still read the sign. That balance is what we want from our first film stock.

## The experience we’re building

**Keep shooting.** Take a RAW photo and get back to the viewfinder as soon as the original is safe. A strip of frames shows which shots are waiting, developing or ready. You can also bring a DNG from another camera into the same darkroom.

**See how light shapes the grain.** We want to simulate how a film emulsion responds to exposure, how grain develops and how the negative looks when scanned. Zoom into the finished photograph to inspect the grain that formed it. Compare a bright window with a deep shadow, or switch to a neutral rendering of the same exposure.

**Keep the negative.** Development happens on the phone, without an account or a cloud upload. Save a finished JPEG to the gallery or take the untouched DNG into another editor. The original stays yours either way.

## Where we are

The debug build has a RAW camera and a first darkroom. The camera shows a preview and a sensor report, and saves each shot as a private DNG original.

Open **Darkroom** to see those originals. It works without camera permission, and you can import a DNG stored on the phone. Open a photo and it develops as tungsten film, or as it last came out if you have opened it before. Pick another look if you like, then save it as a full-size JPEG to the CamApp album in Gallery. You can also export the untouched DNG, which keeps its metadata and any location in it. Originals are deleted when you uninstall CamApp, so export the ones you want to keep.

There are six looks:

| Look | What you get |
| --- | --- |
| **Tungsten** | Our night film, with warm light and red halos around lamps |
| **Night City** | Film with indigo shadows, amber lamps and a wide glow |
| **Daylight** | Film for the day, with natural colours and hardly any glow |
| **Midnight** | Film with a cool blue glow |
| **Silver** | Black and white film |
| **Neutral** | A plain render without film |

**Adjust** changes a film’s exposure, colour balance, glow and shadows. The photo develops again when you let go of the slider. Your adjustments stay when you switch films, but Neutral drops them.

**Compare** shows the same photo in Neutral until you tap it again. Pinch or double-tap to zoom in. The photo keeps its place while you compare, and **Fit** shows all of it again.

The film looks are smooth at first. Turn on **Crystal grain** to develop the photo crystal by crystal. It can take minutes, and there is no estimate of how long is left. Change the look, turn grain off or close the photo to stop it. The last finished photo stays on screen meanwhile, and the line below it says so. A saved JPEG has its look in the file name, such as `_Tungsten` or `_Tungsten_Grain_Adjusted`.

The darkroom has limits for now:

- It reads uncompressed 16-bit Bayer DNGs up to 96 MiB and 16 megapixels, stored in strips. It turns down other layouts and damaged files, and says why.
- The DNG needs an as-shot neutral and forward matrices, as Camera2 writes them. If the camera was calibrated for two lights, CamApp blends the matrices for the light of the shot. It turns down colour calibrated for three lights or a custom light, and calibrations that mix channels.
- It applies black and white levels, gain maps, white balance and baseline exposure. It leaves out other corrections the DNG marks as optional. Camera2 marks lens distortion and hot pixels that way, so both can show. It also ignores profile looks, such as tone curves and hue tables. If the DNG requires a correction CamApp doesn’t have, it turns the file down.
- The film looks also need the DNG’s colour matrix. If a photo can’t go on film, you can still develop it as Neutral.
- Grain needs at least 1000 pixels on the long side. The app offers to develop smaller photos without it.
- It imports one file and develops one photo at a time. Closing a photo discards its render, so reopening it develops it again, with its last look and adjustments but without grain. If Android restarts the app while a photo is open, its grain comes back too.
- Development isn’t a background service. Android can stop it if you leave CamApp.
- Zooming enlarges a preview of up to 2048 pixels on the long side. The saved JPEG has the full detail.
- You can’t delete a photo inside the app.

The queue and the grain viewer are still ahead.

The Samsung Galaxy S23 is our first physical test target. The camera uses the rear camera’s advertised Bayer RAW sizes up to 16 megapixels. Phones without a compatible mode can still show a preview and use the darkroom.

## Build the probe

The app is Kotlin. The engine that reads DNGs and develops them is Rust, in `engine/`. Gradle builds both, so you need:

- JDK 21.
- Android SDK Platform 36, Build Tools 35.0.0 and NDK 29.0.14206865. Set `ANDROID_HOME` to your SDK directory or configure `sdk.dir` in `local.properties`.
- Rust 1.100 or later with the two Android targets: `rustup target add aarch64-linux-android x86_64-linux-android`.
- [cargo-ndk](https://github.com/bbqsrc/cargo-ndk) 4: `cargo install cargo-ndk --locked`.

On Windows, run `gradlew.bat testDebugUnitTest assembleDebug`. On macOS and Linux, use `./gradlew testDebugUnitTest assembleDebug`. Run the wrapper’s `installDebug` task with a connected 64-bit Android 10+ device or emulator to try it.

The engine doesn’t need Android for its own tests. Run `cargo test` in `engine/`.
