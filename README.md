<img src="assets/icon.svg" width="64" height="64" alt="">

# clicada.

clicada is an Android RAW camera with a film darkroom inside. Shoot by day or by night, keep the negative, and choose the film afterwards.

Imagine a portrait outside a late-night diner. The light through the window warms the face, the street falls into cooler shadows, and a soft red glow spills just beyond the neon lettering. You can still read the sign. Our first film was made for that picture. The next morning, the same roll can hold a walk in the sun with natural colours and open shadows.

Everything develops on the phone, without an account or an upload. clicada is an early prototype, and this page describes what it does today.

## The looks

Each film look is a development recipe. The films all start from the same simulated emulsion and differ in how it takes in light, how lamps glow and how the result is printed. Super 16 also enlarges its grain. **Neutral** uses no film at all.

| Look | What you get |
| --- | --- |
| **Tungsten** | Our night film, with warm light and red halos around lamps |
| **Cyberpunk** | Indigo shadows, amber lamps and a wide glow |
| **Daylight** | A film for the day, with natural colours, clean blacks and a soft, warm glow |
| **Midnight** | A cool blue glow |
| **Silver** | Black and white |
| **Neutral** | A plain render without film |
| **Ochre** | Golden sand and soft, muted skies |
| **Three-Strip** | Rich, distinct primary colours |
| **Portrait** | Gentle highlights and warm skin |
| **Bleach Bypass** | Muted colour and dense blacks |
| **Lagoon** | Cyan shadows and warm faces |
| **Instant** | Soft, warm paper and lifted blacks |
| **Super 16** | Earthy greens and reds. **Film grain** is almost three times as coarse, as on a frame only 12.52 mm wide |
| **Ortho** | Black and white that prints reds darker and blues lighter than Silver |
| **Overcast** | Quiet blues and greens, rich shadows and natural skin |
| **Afternoon** | Amber highlights over deep blacks |
| **Matinee** | Soft cinema greens, open shadows and gentle highlights |
| **Two-Strip** | Two colour records instead of three: warm faces against jade leaves and turquoise skies |

The recipes are our own designs. The names describe a mood, and none reproduces an exact process or a film you can buy.

Ortho takes the place of **Black Sun**, which you can no longer pick. A photo already saved in Black Sun stays in it, and you can still compare, adjust and export it. clicada asks before it switches such a photo to another look, because there is no way back.

## From shot to print

**Shoot.** Tap the preview to focus and meter where you touch, or do whichever of the two your camera supports. Use **−** and **+** to set the exposure. Each shot is saved as a DNG original before it develops, so you can keep shooting. If you turn the phone or leave right after pressing the shutter, clicada still finishes that photo. If one is lost or can't be saved, the camera and the darkroom both say so. A strip below the preview shows your six latest photos. Tap one to open it.

**Watch the roll develop.** **Darkroom** holds every photo, marked **Waiting**, **Developing**, **Ready**, **Failed** or **Missing**. New photos develop one at a time, with film grain and in the look you chose under **New photos** on the camera screen. That is Daylight until you pick another, and you can still change the look of each photo in the darkroom. **Import DNG** adds a file stored on the phone, which starts with the same look, and works without camera access.

- **Pause all** stops the queue until you tap **Resume**, even if you restart the app.
- The queue also pauses when you leave clicada, open a photo, run low on memory or let the phone get too hot. It carries on by itself afterwards, but if memory keeps running out it waits for you to tap **Retry**. In extreme heat the camera closes too, and **Reopen camera** appears once the phone has cooled.
- **Failed** means a photo couldn’t be developed, but its original is still there. The roll says what went wrong and offers **Retry**.
- **Missing** means clicada can’t find the original any more, so the photo can’t be developed again or exported as a DNG. If a finished scan is left, you can still open it and save the JPEG.
- **Delete** asks first, then removes the original and its scan for good. Copies you saved elsewhere stay.
- clicada keeps free storage in reserve for the scans that are still to come. If there isn't enough for another photo, it says so when you press the shutter or import. You can still open and delete photos.
- An import stops with a message if the app that has the file doesn't respond for 30 seconds or takes longer than five minutes, and you can try again.

**Choose a film.** Open a photo and pick a look from the row, or tap **All** to see every look with a short description. **Adjust** sets **Exposure**, **Balance**, **Glow** and **Shadows**, and the photo develops again when you let go of the slider. **Balance** starts at the colour temperature of the film. **As shot** uses the white balance that the camera noted in the DNG instead, tint included, and the scale sets 2000 to 7500 K by hand. **Film default** or **Reset** goes back. Your adjustments follow you from film to film, but choosing Neutral drops them. Each photo reopens with its last look and adjustments.

**Compare** shows the photo in Neutral until you tap it again. Pinch or double-tap to zoom. The photo keeps its place while you compare, and **Fit** brings all of it back.

**Look into the grain.** Every new photo on film has simulated grain, unless it is too small for that. It starts as **Soft clouds**: overlapping clouds of dye in many sizes, as a scanner sees them. **Crystals** beside that is another kind of grain, with hard edges, and can take much longer. Turn **Film grain** off for a smooth photo, and **Reset** brings back the grain it was taken with. Photos from before grain was the default stay as they are. For a closer look, switch from **Frame** to **Grain**: a microscope develops only a 256 × 256 pixel square. It shows the grain that the photo has, or **Soft clouds** if the photo is smooth. **Detail** shows a 512 × 512 square of the photo as it is. Tap the small overview or use the arrows to move from a bright window to a deep shadow, and tap **Neutral render** to see the same spot without film.

**Take it with you.** **Save JPEG** puts the full-size photo in the Clicada album in Gallery, with its look in the file name, such as `_Tungsten_Soft Grain` or `_Cyberpunk_Adjusted`. The button then reads **Saved**, also when you open the photo again later. Tapping it again never makes a second copy, but brings the photo back if you deleted it in Gallery. Photos saved while the app was called CamApp stay in the CamApp album. They still count as saved, so the same JPEG isn't added again. If Gallery can't say whether it has the photo, clicada adds nothing and asks you to try again. **Export DNG** copies the untouched original wherever you choose, including its metadata and any location in it. If the app that receives the copy reports an error by the time it is written, clicada tells you that it failed. Some apps have no way to report one, and a cloud app can still fail to upload the copy later. "Exported" then only means that clicada has handed over the whole file, so check that the copy is there before you delete the original.

> [!IMPORTANT]
> Originals live only inside clicada, and **uninstalling clicada deletes them**. clicada opts out of Android’s backup and device transfer. Other transfer tools may behave differently, so don’t count on one to move your photos or to leave them out. Export the originals you want to keep.
>
> Saved JPEGs and exported DNGs are ordinary files outside clicada. Your gallery or cloud app may sync them.

## What to know first

**Phones.** clicada needs a 64-bit phone with Android 10 or later. The only permission it asks for is the camera. It uses a rear camera with Bayer RAW of up to 16 megapixels, without flash or a choice of lens. Without such a camera you may still get a preview, and the darkroom works.

Our first physical test phone is a Samsung Galaxy S23 (SM-S911B) with Android 17 (API 37). In a first field test it captured binned Bayer RAW photos of 4080 × 3060 pixels, and the darkroom developed them. Full calibration, sustained speed and heat benchmarks and the release checks are still in progress.

**DNG files.** clicada reads the kind of DNG that Android’s Camera2 writes: uncompressed 16-bit Bayer, stored in strips, up to 96 MiB and 16 megapixels. It turns down the rest and says why:

- Compressed, tiled and LinearRaw DNGs aren’t supported. Many camera apps and converters write those, so a `.dng` extension alone doesn’t mean a file will open. An embedded preview is never used in place of the RAW data.
- The file needs an as-shot neutral and a forward matrix for each calibration. Film also needs a colour matrix. With a single calibration, Neutral can work without a colour matrix. With two, both lights must be standard illuminants and each needs a colour matrix, even for Neutral. clicada rejects three-light calibrations and camera calibration matrices that mix channels.
- Black and white levels, gain maps, white balance and baseline exposure are applied. Optional corrections such as lens distortion and hot pixels are skipped, so both can show. A file that requires any other correction is turned down. Tone curves and other profile looks are ignored.

**Developing.**

- Nothing develops in the background. The queue stops when you leave clicada, and so does a photo you have open. If it wasn’t done, it starts over when you come back.
- An open photo can keep developing while the queue is paused. When the phone gets too warm, it stops and says so. Tap **Try again** once the phone has cooled.
- Film grain needs at least 1000 pixels on the long side, so a smaller DNG is imported without. An open photo shows how much of it is done, but no estimate of the time left. Turn grain off or close the photo to stop it. Switching to **Detail** or **Grain** before it is done holds it up, and it starts over once you go back to **Frame**.
- The queue develops **Soft clouds**, but never **Crystals**. Those only develop while the photo is open. Either is kept when you close the photo, which then reopens with its grain, ready to save. If there is no room to keep **Crystals**, clicada says so while you can still save the JPEG. An unfinished render is discarded, and the photo reopens as it last came out.
- clicada keeps a small backup of photo numbers, looks and finished scans beside its database. If the database is damaged, clicada sets it aside and carries on from the backup.
- **Frame** shows up to 4096 pixels on the long side, which is all of a 12-megapixel photo, or up to 2048 if memory is short. **Detail**, **Grain** and the saved JPEG always use the full resolution.
- A saved JPEG keeps the colour of every pixel (4:4:4), as grain differs from one to the next. That takes more storage than the usual JPEG, which shares colour between four pixels.

## Build it

The app is Kotlin. The engine that reads DNGs and develops them is Rust, in `engine/`. Gradle builds both, so you need:

- JDK 21.
- Android SDK Platform 36, Build Tools 35.0.0 and NDK 29.0.14206865. Set `ANDROID_HOME` to your SDK directory or configure `sdk.dir` in `local.properties`.
- Rust 1.100 or later with the two Android targets: `rustup target add aarch64-linux-android x86_64-linux-android`.
- [cargo-ndk](https://github.com/bbqsrc/cargo-ndk) 4: `cargo install cargo-ndk --locked`.

On Windows, run `gradlew.bat testDebugUnitTest assembleDebug`. On macOS and Linux, use `./gradlew testDebugUnitTest assembleDebug`. To try it, run the wrapper’s `installDebug` task with a 64-bit Android 10+ device or emulator connected. Installing over an existing copy keeps its photos.

clicada used to be called CamApp. The application ID is still `com.camapp.probe`, so it updates an installed CamApp and keeps its photos and settings. The Kotlin packages, the database schemas and the header of the queue backup keep the old name for the same reason. Leave them as they are.

The engine doesn’t need Android for its own tests. Run `cargo test` in `engine/`.
