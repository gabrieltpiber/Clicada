//! Times whole renders of a made-up 12.5 MP negative, from opening the file to the last band.
//!
//! ```text
//! cargo run --release --example render_bench -- [threads,threads,...] [rounds] [part of a name]
//!
//! cargo ndk -t arm64-v8a build --release --example render_bench
//! adb push target/aarch64-linux-android/release/examples/render_bench /data/local/tmp/
//! adb shell /data/local/tmp/render_bench 1,3,5 5
//! ```
//!
//! Every round opens the file and sets everything up anew, as each render of the app does. `first` is
//! the first round, which also fills whatever is kept from one render to the next, and `best` the
//! quickest of the others. The checksums depend only on the case, so they must agree between
//! machines, thread counts and versions of the engine.

#[path = "../tests/darkroom/file.rs"]
#[allow(dead_code)]
mod file;
#[path = "../tests/darkroom/light.rs"]
#[allow(dead_code)]
mod light;

use std::error::Error;
use std::fs::{self, File};
use std::time::{Duration, Instant};

use clicada_engine::dng::Area;
use clicada_engine::film::{Average, Cut, Develop, Film, Look, Print};
use clicada_engine::grain::Developer;
use clicada_engine::kit::{Aspect, Body, Kit, Optic};
use clicada_engine::stock::N500T;

use file::{TestDng, gain_map, longs, opcode_list, shorts, tag};

const WIDTH: usize = 4080;
const HEIGHT: usize = 3060;
/// As in the app.
const BAND_ROWS: usize = 64;

struct Case {
    name: &'static str,
    look: Look,
    grain: bool,
    area: Area,
    /// Its frame is developed whole, whatever `area` says.
    kit: Option<(Body, Optic, Aspect)>,
}

const WHOLE: Area = Area { left: 0, top: 0, width: WIDTH, height: HEIGHT };
/// A step of the grain inspector.
const STEP: Area = Area { left: 1900, top: 1400, width: 256, height: 256 };
const MIDDLE: Area = Area { left: 1500, top: 1000, width: 1024, height: 1024 };
/// The lower right corner, thin enough for the border to matter.
const CORNER: Area = Area { left: WIDTH - 1500, top: HEIGHT - 90, width: 1500, height: 90 };

const CASES: [Case; 17] = [
    Case { name: "smooth-whole", look: Look::Daylight, grain: false, area: WHOLE, kit: None },
    Case { name: "smooth-step", look: Look::Daylight, grain: false, area: STEP, kit: None },
    Case { name: "daylight-step", look: Look::Daylight, grain: true, area: STEP, kit: None },
    Case { name: "daylight-middle", look: Look::Daylight, grain: true, area: MIDDLE, kit: None },
    Case { name: "daylight-corner", look: Look::Daylight, grain: true, area: CORNER, kit: None },
    Case { name: "super16-step", look: Look::Super16, grain: true, area: STEP, kit: None },
    Case { name: "super16-middle", look: Look::Super16, grain: true, area: MIDDLE, kit: None },
    Case { name: "super16-corner", look: Look::Super16, grain: true, area: CORNER, kit: None },
    Case { name: "daylight-whole", look: Look::Daylight, grain: true, area: WHOLE, kit: None },
    Case { name: "super16-whole", look: Look::Super16, grain: true, area: WHOLE, kit: None },
    with_kit("kit-standard", Body::FullFrame, Optic::Standard, Aspect::ThreeTwo, false),
    with_kit("kit-soft", Body::FullFrame, Optic::SoftFocus, Aspect::ThreeTwo, false),
    with_kit("kit-vintage", Body::FullFrame, Optic::VintageCompact, Aspect::ThreeTwo, false),
    with_kit("kit-plastic", Body::FullFrame, Optic::PlasticGlass, Aspect::ThreeTwo, false),
    with_kit("kit-35mm-grain", Body::FullFrame, Optic::Standard, Aspect::ThreeTwo, true),
    // Uncropped on purpose: this times the grain of half-frame film over the whole photo.
    with_kit("kit-half-grain", Body::HalfFrame, Optic::Standard, Aspect::Full, true),
    with_kit("kit-medium-grain", Body::MediumFormat, Optic::Standard, Aspect::Square, true),
];

const fn with_kit(
    name: &'static str,
    body: Body,
    optic: Optic,
    aspect: Aspect,
    grain: bool,
) -> Case {
    Case { name, look: Look::Daylight, grain, area: WHOLE, kit: Some((body, optic, aspect)) }
}

fn main() -> Result<(), Box<dyn Error>> {
    let mut arguments = std::env::args().skip(1);
    let threads = arguments.next().unwrap_or_else(|| "1,5".into());
    let rounds: usize = arguments.next().unwrap_or_else(|| "5".into()).parse()?;
    let part = arguments.next().unwrap_or_default();
    let threads: Vec<usize> = threads.split(',').map(str::parse).collect::<Result<_, _>>()?;

    let path = std::env::temp_dir().join(format!("render_bench-{}.dng", std::process::id()));
    fs::write(&path, negative())?;
    let measured = File::open(&path).map_err(Into::into).and_then(|file| {
        println!(
            "{} {}, {} logical CPUs, {WIDTH} x {HEIGHT}, {rounds} rounds",
            std::env::consts::ARCH,
            std::env::consts::OS,
            std::thread::available_parallelism().map_or(0, usize::from),
        );
        println!("threads case                first ms    best ms  checksum");
        for case in CASES.iter().filter(|case| case.name.contains(&part)) {
            for &threads in &threads {
                measure(&file, case, threads, rounds)?;
            }
        }
        Ok(())
    });
    fs::remove_file(path)?;
    measured
}

fn measure(file: &File, case: &Case, threads: usize, rounds: usize) -> Result<(), Box<dyn Error>> {
    let mut times = Vec::new();
    let mut checksums = Vec::new();
    for _ in 0..rounds.max(1) {
        let started = Instant::now();
        let picture = render(file, case, threads)?;
        times.push(started.elapsed());
        checksums.push(checksum(&picture));
    }
    assert!(checksums.iter().all(|sum| *sum == checksums[0]), "{} is not repeatable", case.name);
    let millis = |time: Duration| time.as_secs_f64() * 1e3;
    let best = times.iter().skip(1).min().unwrap_or(&times[0]);
    let (first, best) = (millis(times[0]), millis(*best));
    println!("{threads:>7} {:<18} {first:>9.1} {best:>10.1}  {:016x}", case.name, checksums[0]);
    Ok(())
}

/// The bands of a render, one after another.
fn render(file: &File, case: &Case, threads: usize) -> clicada_engine::Result<Vec<u8>> {
    let kit =
        case.kit.map(|(body, optic, aspect)| Kit::new(body, optic, 35, aspect)).transpose()?;
    let film = Film::open_with_kit(file, 0.0, case.look, 0, 1.0, 0.0, kit)?;
    let area = if kit.is_some() { film.frame() } else { case.area };
    if case.grain {
        let grain = film.grain(&N500T, 0x0123_4567_89ab_cdef)?;
        develop(film, area, threads, &mut Developer::new(&grain, threads)?)
    } else {
        develop(film, area, threads, &mut Average::new(&N500T)?)
    }
}

fn develop(
    mut film: Film<&File>,
    area: Area,
    threads: usize,
    developer: &mut impl Develop,
) -> clicada_engine::Result<Vec<u8>> {
    let print = Print::new(&N500T)?;
    let mut picture = Vec::with_capacity(area.width * area.height * 4);
    let cut = Cut { area, band_rows: BAND_ROWS, threads };
    film.develop(
        &cut,
        developer,
        &print,
        || Ok::<_, clicada_engine::Error>(()),
        |band| {
            picture.extend_from_slice(band.pixels.as_flattened());
            Ok(())
        },
    )?;
    Ok(picture)
}

/// Daylight from seven stops under grey to where the sensor clips, with noise, a few lamps, and a
/// gain map for each colour of the mosaic, as Camera2 writes them.
fn negative() -> Vec<u8> {
    let mut dng = TestDng::sized(WIDTH, HEIGHT, HEIGHT);
    let response = light::neutral([0.3325, 0.3411], light::warmth(5500.0), true);
    light::calibrate(&mut dng, &light::TUNGSTEN, &light::DAYLIGHT, response);
    dng.shot.insert(tag::ORIENTATION, shorts(&[1]));
    dng.mosaic.insert(tag::WHITE_LEVEL, longs(&[65535]));
    let maps = [[0, 0], [0, 1], [1, 0], [1, 1]].map(|[top, left]| {
        let gain = |at: usize| {
            let (down, across) = ((at / 17) as f32 / 6.0 - 1.0, (at % 17) as f32 / 8.0 - 1.0);
            1.0 + 0.4 * (down * down + across * across)
        };
        let gains: Vec<_> = (0..13 * 17).map(gain).collect();
        gain_map([top, left, HEIGHT as i32, WIDTH as i32], 2, [13, 17], &gains)
    });
    dng.mosaic.insert(tag::OPCODE_LIST_2, opcode_list(&maps));

    dng.encode(|x, y| {
        let (across, down) = (x as f64 / WIDTH as f64, y as f64 / HEIGHT as f64);
        // Broad shapes, and finer ones across them.
        let stops = 7.0 * across - 5.5 - 2.0 * down + ((x * y / 40_000) % 3) as f64 * 0.5;
        let lamp = x % 700 < 12 && y % 500 < 12;
        let strength = if lamp { 9.0 } else { 0.18 * stops.exp2() };
        let draw = (y * WIDTH + x + 1).wrapping_mul(0x9e37_79b9_7f4a_7c15) as u64;
        let noise = ((draw ^ draw >> 29).wrapping_mul(0xbf58_476d_1ce4_e5b9) >> 52) as f64 / 4096.0;
        let light = strength * response[x % 2 + y % 2] * (0.95 + 0.1 * noise) + 0.002 * noise;
        (light * 65535.0).round().min(65535.0) as u16
    })
}

/// FNV-1a.
fn checksum(bytes: &[u8]) -> u64 {
    bytes.iter().fold(0xcbf2_9ce4_8422_2325, |hash, &byte| {
        (hash ^ u64::from(byte)).wrapping_mul(0x0000_0100_0000_01b3)
    })
}
