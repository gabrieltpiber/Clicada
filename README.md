<img src="assets/icon.svg" width="64" height="64" alt="">

# CamApp

CamApp is an Android camera and offline darkroom for shooting at night. We want to bring the character of tungsten-balanced colour film to the phone you already carry.

Imagine a portrait outside a late-night diner. The light through the window warms the face, the street falls into cooler shadows, and a soft red glow spills just beyond the neon lettering. You can still read the sign. That balance is what we want from our first film stock.

## The experience we’re building

**Keep shooting.** Take a RAW photo and get back to the viewfinder as soon as the original is safe. A strip of frames shows which shots are waiting, developing or ready. You can also bring a DNG from another camera into the same darkroom.

**See how light shapes the grain.** We want to simulate how a film emulsion responds to exposure, how grain develops and how the negative looks when scanned. Zoom into the finished photograph to inspect the grain that formed it. Compare a bright window with a deep shadow, or switch to a neutral rendering of the same exposure.

**Keep the negative.** Development happens on the phone, without an account or a cloud upload. Save a finished JPEG to the gallery or take the untouched DNG into another editor. The original stays yours either way.

## Where we are

The first debug build tests RAW capture. It includes a camera preview, a sensor report and a private collection of DNG originals. Open **Originals** to export a photo before uninstalling. Film development, DNG import and the grain viewer are still ahead.

The Samsung Galaxy S23 is our first physical test target. The probe uses the rear camera’s advertised Bayer RAW sizes up to 16 megapixels. Phones without a compatible mode can still show a preview.

## Build the probe

Use JDK 21 and Android SDK Platform 36 with Build Tools 35.0.0. Set `ANDROID_HOME` to your SDK directory or configure `sdk.dir` in `local.properties`. On Windows, run `gradlew.bat testDebugUnitTest assembleDebug`. On macOS and Linux, use `./gradlew testDebugUnitTest assembleDebug`. Run the wrapper’s `installDebug` task with a connected Android 10+ device or emulator to try it.
