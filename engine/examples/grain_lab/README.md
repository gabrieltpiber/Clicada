# Grain lab

An experiment in softer, more integrated grain. It uses the engine's public film pipeline and swaps only the step that turns exposure into dye. The app and the engine don't use any of it.

| Variant | Grain | Scan |
|---|---|---|
| `S` | None. A reference for tone and for the time that everything else takes. | as the engine |
| `A` | The engine's crystals on the CPU, unchanged. | as the engine |
| `B` | One-bit disks in six sizes per layer instead of three. Larger crystals are faster. | as the engine |
| `C0.5` | Soft Gaussian clouds that add up, six sizes per layer. All sizes in a class are equally fast. | as the engine |
| `D` | As A. | soft aperture, stray light |
| `E0.5` `E0.75` `E1` | Clouds as in C, speeds as in B. The number is the sampling pitch in µm. | as D |

## Run

On the PC, from `engine`:

```sh
cargo test --release --example grain_lab     # a plain cargo test only builds it
cargo build --release --example grain_lab
target/release/examples/grain_lab render photo.dng out-dir threads=8 crops=560,1000,640,640/860,2560,640,640
target/release/examples/grain_lab time photo.dng region=1000,1500,1024,1024 threads=4 repeats=3
target/release/examples/grain_lab flat threads=8 > flat.csv
```

`render` numbers the pictures for a blind review, in an order that depends on `seed`. `key.csv` tells which is which, so keep it from reviewers. `smooth.png` is `S`. It was dealt a number too, so one is missing from the rest. The output directory has to be empty or new, also after a render that failed. Regions and crops are `left,top,width,height` in the upright scan.

On the phone, with `ANDROID_NDK_HOME` set:

```sh
cargo ndk -t arm64-v8a build --release --example grain_lab
adb push target/aarch64-linux-android/release/examples/grain_lab /data/local/tmp/
adb push photo.dng /data/local/tmp/lab.dng
adb shell chmod 755 /data/local/tmp/grain_lab
adb shell /data/local/tmp/grain_lab time /data/local/tmp/lab.dng threads=5 repeats=3 region=1000,1500,1024,1024
```

Leave `region` out to time whole photos. `seconds` is all of `Film::develop`, from reading the samples of a DNG that is already open to placing printed pixels in memory. `grain_seconds` is the part of it in the developer, which includes the scan for D and E. `setup_seconds` is the rest around it: tables, print, memory for the threads and the picture, and freeing that. Opening the DNG and writing files are in none of them. The engine keeps some tables, so the first run of a variant can take longer to set up. D and E scan a layer on each of up to three threads, never more than `threads`. Variants take turns, so heat falls on all of them. `peak_mib` only ever grows, so run one variant per process to compare memory. Checksums show that repeats agree. The prototypes use floating point and the system's `exp`, so theirs can differ between machines.

**`A` is the CPU path. The app develops grain on the S23's GPU, so beating `A` doesn't mean beating the app.** Compare with the app's own GPU benchmark on the same photo.

## What is approximated

- **Mean tone.** Tables are solved so that an even area lets through as much light as the stock at every exposure. `flat` shows it within 0.3%. Mean print codes still move by up to about 1.5, as the print curve bends and grain differs.
- **Sizes (B, C, E).** Each class splits into two sizes, `e^±0.25`, `e^±0.30` and `e^±0.35` times its radius in red, green and blue. Speed grows with area. These numbers are guesses, not measurements.
- **Clouds (C, E).** Their standard deviation is 0.7 times the disk's radius, wider than the disk's own 0.5. The granularity that the stock is fitted to fixes a cloud's dye, not its width.
- **Coupler (C, E).** Real clouds compete for it where they overlap. Here each cloud gets less dye as the pixel's average exposure rises. Crystal counts vary less than at random, to come close to the stock's granularity at 48 µm. Blue stays up to about 40% grainier than A around grey, as few large crystals can't be spread evenly. More light can take the odd crystal away.
- **Scan (D, E).** A Gaussian aperture of 4 µm on top of the pixel, and 8% of the light strayed by 15 µm. Both work on whole pixels after the grain is summed. They soften the picture as well as the grain.
- **Pitch.** A pixel has to hold a multiple of three samples: 18, 12 or 9, which are 0.49, 0.74 and 0.98 µm in a scan 4064 pixels long. Crystals lie in the same places at any pitch, rounded to a sample. Clouds narrower than about 0.3 of the pitch come out that wide. Wide ones are drawn on a grid three times as coarse.
- **Place.** Crystals belong to pixels, not to 32 µm cells of film as in A. The same seed gives other crystals than A, and other ones again at another image size.
- **Size.** Photos need 3000 to 4900 pixels on the long side. A variant is refused if its samples can't come within 5% of the pitch in its name, or if a pixel would take more than 24 along a side.
- **Formats.** Only looks with the stock's own grain. Super 16 and the kits are refused or missing.
