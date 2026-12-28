//! Times the grain kernel on evenly exposed patches and projects a 12 MP frame.
//!
//! ```text
//! cargo run --release --example grain_bench -- [patch side in pixels] [threads,threads,...]
//!
//! cargo ndk -t arm64-v8a build --release --example grain_bench
//! adb push target/aarch64-linux-android/release/examples/grain_bench /data/local/tmp/
//! adb shell /data/local/tmp/grain_bench 512 1,3,4,5,6,8
//! ```
//!
//! A patch of `4000x3000` is the whole frame, which also shows the effect of heat. The checksums
//! depend only on the patch, so they must agree between machines and thread counts.

use std::time::{Duration, Instant};

use clicada_engine::Error;
use clicada_engine::grain::{Developer, Grain, Latent, Layer, Region};
use clicada_engine::stock::{Emulsion, N500T, SLABS};
#[cfg(not(target_os = "android"))]
use cpu_time::ProcessTime;
#[cfg(target_os = "android")]
use proc_cpu_time::ProcessTime;

const WIDTH: u32 = 4000;
const HEIGHT: u32 = 3000;
const FRAME_MEGAPIXELS: f64 = 12.0;
/// Area of the frame in square micrometres of film.
const FRAME_AREA: f64 = 36_000.0 * 27_000.0;
/// Each measurement repeats its patch for at least this long.
const LONG_ENOUGH: Duration = Duration::from_millis(500);

const EXPOSURES: [(&str, i32); 3] = [("dark", -6), ("middle", 0), ("bright", 5)];
const LAYERS: [Layer; 3] = [Layer::Red, Layer::Green, Layer::Blue];

fn main() -> Result<(), Error> {
    let mut arguments = std::env::args().skip(1);
    let patch = arguments.next().unwrap_or_else(|| "512".into());
    let threads = arguments.next().unwrap_or_else(|| "1,4".into());
    let number = |text: &str| text.parse::<u32>().expect("a whole number");
    let (width, height) = patch.split_once('x').unwrap_or((&patch, &patch));
    let (width, height) = (number(width).min(WIDTH), number(height).min(HEIGHT));
    let region = Region { x: (WIDTH - width) / 2, y: (HEIGHT - height) / 2, width, height };

    let started = Instant::now();
    let grain = Grain::new(&N500T, 0x0123_4567_89ab_cdef, WIDTH, HEIGHT)?;
    println!(
        "{} {}, {} logical CPUs, patch {width} x {height}, tables built in {:.0} ms",
        std::env::consts::ARCH,
        std::env::consts::OS,
        std::thread::available_parallelism().map_or(0, usize::from),
        started.elapsed().as_secs_f64() * 1e3,
    );
    println!("crystals: developed ones, each counted once");
    if cfg!(target_os = "android") {
        println!("cpu: from /proc/self/stat in ticks of 10 ms, or 0 if that can't be read");
    }
    println!();
    println!("threads exposure layer   wall s/MP   cpu s/MP  Mcrystals/s  12 MP wall s  checksum");
    for threads in threads.split(',').map(number) {
        let mut developer = Developer::new(&grain, threads as usize)?;
        for (name, stops) in EXPOSURES {
            let mut frame = [0.0; 2];
            for layer in LAYERS {
                let run = time(&mut developer, grain.window(layer, region), layer, stops, region)?;
                let crystals = crystals_per_um2(&N500T.layers[layer as usize], f64::from(stops))
                    * FRAME_AREA
                    / FRAME_MEGAPIXELS;
                let [wall, cpu] = run.per_megapixel;
                println!(
                    "{threads:>7} {name:<8} {:<5} {wall:>11.3} {cpu:>10.3} {:>12.1} {:>13.1}  {:016x}",
                    format!("{layer:?}"),
                    crystals / wall / 1e6,
                    wall * FRAME_MEGAPIXELS,
                    run.checksum,
                );
                frame[0] += wall * FRAME_MEGAPIXELS;
                frame[1] += cpu * FRAME_MEGAPIXELS;
            }
            println!(
                "{threads:>7} {name:<8} all three layers, 12 MP projected: {:.1} s wall, {:.1} s cpu",
                frame[0], frame[1]
            );
        }
    }
    Ok(())
}

struct Run {
    /// Seconds: wall time of the quickest run, processor time of the average one.
    per_megapixel: [f64; 2],
    checksum: u64,
}

fn time(
    developer: &mut Developer,
    window: Region,
    layer: Layer,
    stops: i32,
    region: Region,
) -> Result<Run, Error> {
    let codes = vec![((stops + 16) * 2048) as u16; window.pixels()];
    let latent = Latent::new(window, &codes, window.width as usize);
    let mut sums = vec![0; region.pixels()];

    let cpu = ProcessTime::now();
    let mut runs = Vec::new();
    while runs.iter().sum::<Duration>() < LONG_ENOUGH {
        let wall = Instant::now();
        developer.develop(layer, &latent, region, &mut sums, || Ok::<(), Error>(()))?;
        runs.push(wall.elapsed());
    }
    let cpu = cpu.elapsed() / runs.len() as u32;
    let quickest = runs.into_iter().min().unwrap_or_default();
    let per_megapixel =
        [quickest, cpu].map(|time| time.as_secs_f64() * 1e6 / region.pixels() as f64);
    Ok(Run { per_megapixel, checksum: checksum(&sums) })
}

fn crystals_per_um2(emulsion: &Emulsion, stops: f64) -> f64 {
    let classes = emulsion.classes.iter().zip(SLABS);
    classes.map(|(class, slabs)| slabs as f64 * class.crystals * class.developed(stops)).sum()
}

/// Stands in for the cpu-time crate, which can't be built for Android without a linker for the PC.
#[cfg(target_os = "android")]
mod proc_cpu_time {
    use std::time::Duration;

    /// The kernel counts in USER_HZ, which is 100 on Android.
    const TICK: Duration = Duration::from_millis(10);

    /// Processor time of all threads so far, or none if it can't be read.
    pub struct ProcessTime(Option<Duration>);

    impl ProcessTime {
        pub fn now() -> Self {
            let stat = std::fs::read_to_string("/proc/self/stat");
            Self(stat.ok().and_then(|stat| processor_time(&stat)))
        }

        /// Zero if either time couldn't be read.
        pub fn elapsed(&self) -> Duration {
            let times = Self::now().0.zip(self.0);
            times.map_or(Duration::ZERO, |(now, then)| now.saturating_sub(then))
        }
    }

    /// Adds up utime and stime, fields 14 and 15. The name in field 2 may itself have spaces and
    /// brackets, so fields are counted from the last bracket, which field 3 follows.
    fn processor_time(stat: &str) -> Option<Duration> {
        let (_, fields) = stat.rsplit_once(')')?;
        let mut fields = fields.split_ascii_whitespace().skip(14 - 3);
        let mut ticks = || fields.next()?.parse::<u32>().ok();
        Some(TICK * ticks()?.checked_add(ticks()?)?)
    }
}

/// FNV-1a over the sums.
fn checksum(sums: &[u32]) -> u64 {
    sums.iter().flat_map(|sum| sum.to_le_bytes()).fold(0xcbf2_9ce4_8422_2325, |hash, byte| {
        (hash ^ u64::from(byte)).wrapping_mul(0x0000_0100_0000_01b3)
    })
}
