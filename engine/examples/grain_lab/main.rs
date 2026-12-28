//! Compares ways to draw film grain on the engine's own pipeline. For research only: nothing here is
//! part of the app. The README beside this file explains the prototypes and how to run them.

mod blur;
mod clouds;
mod disks;
mod picture;
mod response;
mod scanner;
mod tiles;

use std::collections::HashMap;
use std::error::Error;
use std::fmt::{self, Write as _};
use std::fs::{self, File};
use std::ops::RangeInclusive;
use std::path::Path;
use std::result;
use std::str::FromStr;
use std::time::{Duration, Instant};

use clicada_engine::dng::Area;
use clicada_engine::film::{Average, CLEAR, Cut, Develop, Film, Latent, Look, Print};
use clicada_engine::grain::{Developer, Grain, Layer, Region};
use clicada_engine::stock::N500T;
use clouds::Clouds;
use disks::Disks;
use picture::{Picture, holds};
use response::Speed;
use scanner::Scanned;
use tiles::Tiled;

const USAGE: &str = "grain_lab render photo.dng out-dir [option=value]...
grain_lab time photo.dng [option=value]...
grain_lab flat [option=value]...
options: variants=S,A,B,C0.5,D,E0.5,E0.75,E1 look=Daylight kelvin=0 stops=0 seed=1 threads=4 band=256
         region=left,top,width,height repeats=3 crops=left,top,width,height/...";

/// The long side of the film.
const FILM_UM: f64 = 36_000.0;

/// Photos about as large as the S23's, by their long side. In larger ones the disks of B outgrow a
/// word of samples, and smaller ones take too many samples in each pixel.
const LONG_SIDES: RangeInclusive<usize> = 3000..=4900;
/// The most samples of a cloud variant along a pixel. Memory grows with the square of this.
const MOST_SAMPLES: usize = 24;
/// How far the real pitch may be from the one in a variant's name, as a share of that.
const PITCH_SLACK: f64 = 0.05;
const MOST_THREADS: usize = 16;
const MOST_ROWS: usize = 1024;

type Result<T> = result::Result<T, Box<dyn Error>>;

#[derive(Clone, Copy, Debug, PartialEq)]
enum Variant {
    /// The average of all grain. A reference for tone and for the time that everything else takes.
    Smooth,
    Current,
    Disks,
    /// With samples about this many micrometres apart.
    Clouds(f64),
    Scanned,
    Combined(f64),
}

impl FromStr for Variant {
    type Err = String;

    fn from_str(name: &str) -> result::Result<Self, String> {
        let pitch = |pitch: &str| match pitch.parse() {
            Ok(um) if (0.25..=3.0).contains(&um) => Ok(um),
            _ => Err(format!("{name} needs a pitch from 0.25 to 3 µm, such as E0.75")),
        };
        match name.split_at_checked(1) {
            Some(("S", "")) => Ok(Self::Smooth),
            Some(("A", "")) => Ok(Self::Current),
            Some(("B", "")) => Ok(Self::Disks),
            Some(("C", um)) => pitch(um).map(Self::Clouds),
            Some(("D", "")) => Ok(Self::Scanned),
            Some(("E", um)) => pitch(um).map(Self::Combined),
            _ => Err(format!("There is no prototype {name}.")),
        }
    }
}

impl fmt::Display for Variant {
    fn fmt(&self, f: &mut fmt::Formatter) -> fmt::Result {
        match self {
            Self::Smooth => write!(f, "S"),
            Self::Current => write!(f, "A"),
            Self::Disks => write!(f, "B"),
            Self::Clouds(um) => write!(f, "C{um}"),
            Self::Scanned => write!(f, "D"),
            Self::Combined(um) => write!(f, "E{um}"),
        }
    }
}

impl Variant {
    /// How far apart the samples really are, as a whole number of them has to fit a pixel.
    fn pitch_um(self, pixel_um: f64) -> Option<f64> {
        let samples = match self {
            Self::Smooth => return None,
            Self::Current | Self::Disks | Self::Scanned => 16,
            Self::Clouds(um) | Self::Combined(um) => Clouds::samples(pixel_um, um),
        };
        Some(pixel_um / samples as f64)
    }
}

/// Something to do with whichever developer a variant needs. [`Develop`] has generic methods, so there
/// is no `dyn Develop` to hand around instead.
trait Task {
    type Output;
    fn run(self, developer: &mut impl Develop) -> Result<Self::Output>;
}

/// Sets up a developer and runs the task. Includes the tables, except for those of the engine that it
/// keeps from one photo to the next.
fn with_developer<T: Task>(
    variant: Variant,
    frame: Area,
    options: &Options,
    task: T,
) -> Result<T::Output> {
    let &Options { seed, threads, .. } = options;
    let pixel_um = pixel_um(frame);
    let clouds = |um, speed| Tiled::new(Clouds::new(seed, pixel_um, um, speed), frame, threads);
    let grain = || Grain::new(&N500T, seed, frame.width as u32, frame.height as u32);
    match variant {
        Variant::Smooth => task.run(&mut Average::new(&N500T)?),
        Variant::Current => task.run(&mut Developer::new(&grain()?, threads)?),
        Variant::Disks => task.run(&mut Tiled::new(Disks::new(seed, pixel_um), frame, threads)),
        Variant::Clouds(um) => task.run(&mut clouds(um, Speed::Shared)),
        Variant::Scanned => {
            let grain = grain()?;
            let film = Developer::new(&grain, threads)?;
            task.run(&mut Scanned::new(film, frame, pixel_um, threads))
        }
        Variant::Combined(um) => {
            task.run(&mut Scanned::new(clouds(um, Speed::BySize), frame, pixel_um, threads))
        }
    }
}

fn pixel_um(frame: Area) -> f64 {
    FILM_UM / frame.width.max(frame.height) as f64
}

struct Options {
    variants: Vec<Variant>,
    look: Look,
    kelvin: u32,
    stops: f32,
    seed: u64,
    threads: usize,
    band: usize,
    region: Option<Area>,
    repeats: usize,
    crops: Vec<Area>,
}

impl Options {
    fn new(arguments: impl Iterator<Item = String>) -> Result<Self> {
        let mut given = HashMap::new();
        for argument in arguments {
            let (name, value) = argument.split_once('=').ok_or(USAGE)?;
            if given.insert(name.to_string(), value.to_string()).is_some() {
                return Err(format!("{name} is there twice.").into());
            }
        }
        let mut take = |name: &str, usual: &str| given.remove(name).unwrap_or(usual.into());
        let variants = take("variants", "S,A,B,C0.5,D,E0.5,E0.75,E1");
        let look = take("look", "Daylight");
        let look = Look::ALL.into_iter().find(|it| format!("{it:?}").eq_ignore_ascii_case(&look));
        let areas = |text: String| -> Result<Vec<Area>> {
            if text.is_empty() { Ok(Vec::new()) } else { text.split('/').map(area).collect() }
        };
        let region = take("region", "");
        let options = Self {
            variants: variants.split(',').map(str::parse).collect::<result::Result<_, _>>()?,
            look: look.ok_or_else(|| format!("The looks are {:?}.", Look::ALL))?,
            kelvin: take("kelvin", "0").parse()?,
            stops: take("stops", "0").parse()?,
            seed: take("seed", "1").parse()?,
            threads: take("threads", "4").parse()?,
            band: take("band", "256").parse()?,
            region: (!region.is_empty()).then(|| area(&region)).transpose()?,
            repeats: take("repeats", "3").parse()?,
            crops: areas(take("crops", ""))?,
        };
        if !given.is_empty() || options.repeats == 0 {
            return Err(USAGE.into());
        }
        if !(1..=MOST_THREADS).contains(&options.threads) {
            return Err(format!("There can be 1 to {MOST_THREADS} threads.").into());
        }
        if !(1..=MOST_ROWS).contains(&options.band) {
            return Err(format!("A band has 1 to {MOST_ROWS} rows.").into());
        }
        let mut variants = options.variants.iter().enumerate();
        if let Some((_, twice)) = variants.find(|(at, it)| options.variants[..*at].contains(it)) {
            return Err(format!("{twice} is there twice.").into());
        }
        Ok(options)
    }
}

/// Refuses frames and pitches that the prototypes aren't made for, before they take any memory.
fn check_frame(frame: Area, variants: &[Variant]) -> Result<()> {
    let long_side = frame.width.max(frame.height);
    if frame.width == 0 || frame.height == 0 || !LONG_SIDES.contains(&long_side) {
        return Err(format!(
            "The photo is {} x {}. The prototypes need {} to {} pixels on the long side.",
            frame.width,
            frame.height,
            LONG_SIDES.start(),
            LONG_SIDES.end()
        )
        .into());
    }
    let pixel_um = pixel_um(frame);
    for variant in variants {
        let (Variant::Clouds(asked_for) | Variant::Combined(asked_for)) = *variant else {
            continue;
        };
        let samples = Clouds::samples(pixel_um, asked_for);
        let pitch = pixel_um / samples as f64;
        if samples > MOST_SAMPLES || (pitch / asked_for - 1.0).abs() > PITCH_SLACK {
            return Err(format!(
                "{variant} doesn't fit a photo of {long_side} pixels: it would take {samples} \
                 samples {pitch:.3} µm apart. There can be {MOST_SAMPLES}, within {}% of the pitch.",
                PITCH_SLACK * 100.0
            )
            .into());
        }
    }
    Ok(())
}

fn area(text: &str) -> Result<Area> {
    let sides = text.split(',').map(str::parse).collect::<result::Result<Vec<_>, _>>()?;
    let &[left, top, width, height] = sides.as_slice() else {
        return Err("An area is left,top,width,height.".into());
    };
    Ok(Area { left, top, width, height })
}

fn main() -> Result<()> {
    let mut arguments = std::env::args().skip(1);
    let mode = arguments.next().ok_or(USAGE)?;
    let mut next = || arguments.next().ok_or(USAGE);
    match mode.as_str() {
        "render" => {
            let (photo, out) = (next()?, next()?);
            render(&photo, Path::new(&out), &Options::new(arguments)?)
        }
        "time" => {
            let photo = next()?;
            time(&photo, &Options::new(arguments)?)
        }
        "flat" => flat(&Options::new(arguments)?),
        _ => Err(USAGE.into()),
    }
}

fn open<'a>(photo: &'a File, options: &Options) -> Result<Film<&'a File>> {
    let film = Film::open_adjusted(photo, options.stops, options.look, options.kelvin, 1.0, 0.0)?;
    let frame = film.frame();
    check_frame(frame, &options.variants)?;
    // The prototypes only know the stock itself.
    let pixel = middle(frame);
    let stock = Grain::new(&N500T, options.seed, frame.width as u32, frame.height as u32)?;
    let reach = |grain: &Grain| grain.window(Layer::Blue, pixel);
    if reach(&film.grain(&N500T, options.seed)?) != reach(&stock) {
        return Err(format!("{:?} has coarser grain than the prototypes.", options.look).into());
    }
    Ok(film)
}

/// A pixel that no frame lacks. Along the long side, no cloud there reaches the edge.
fn middle(frame: Area) -> Region {
    Region { x: frame.width as u32 / 2, y: frame.height as u32 / 2, width: 1, height: 1 }
}

/// A developed photo and how long it took.
struct Developed {
    picture: Picture,
    /// All of [`Film::develop`]: reading the samples of the open DNG, exposing, developing, printing
    /// and placing the pixels in the picture.
    whole: Duration,
    /// The part of that in the developer, which scans as well in D and E.
    grain: Duration,
}

struct DevelopPhoto<'a, 'b> {
    film: &'a mut Film<&'b File>,
    cut: Cut,
}

impl Task for DevelopPhoto<'_, '_> {
    type Output = Developed;

    fn run(self, developer: &mut impl Develop) -> Result<Developed> {
        let Self { film, cut } = self;
        let print = Print::new(&N500T)?;
        let mut picture = Picture::new(film.size(cut.area));
        let mut timed = Timed { developer, spent: Duration::ZERO };
        let started = Instant::now();
        film.develop(
            &cut,
            &mut timed,
            &print,
            || Ok::<_, clicada_engine::Error>(()),
            |band| {
                picture.place(&band);
                Ok(())
            },
        )?;
        Ok(Developed { picture, whole: started.elapsed(), grain: timed.spent })
    }
}

struct Timed<'a, D> {
    developer: &'a mut D,
    spent: Duration,
}

impl<D: Develop> Develop for Timed<'_, D> {
    fn margin(&self, frame: Area) -> usize {
        self.developer.margin(frame)
    }

    fn develop<E>(
        &mut self,
        latent: &Latent,
        area: Area,
        sums: [&mut [u32]; 3],
        check_active: impl FnMut() -> result::Result<(), E>,
    ) -> result::Result<(), E> {
        let started = Instant::now();
        let done = self.developer.develop(latent, area, sums, check_active);
        self.spent += started.elapsed();
        done
    }
}

/// The part of the sensor to develop.
fn sensor_area(film: &Film<&File>, options: &Options) -> Result<Area> {
    Ok(match options.region {
        Some(region) => film.sensor_area(region)?,
        None => film.frame(),
    })
}

fn develop(film: &mut Film<&File>, variant: Variant, options: &Options) -> Result<Developed> {
    let area = sensor_area(film, options)?;
    let cut = Cut { area, band_rows: options.band, threads: options.threads };
    with_developer(variant, film.frame(), options, DevelopPhoto { film, cut })
}

/// Writes every variant and its crops under a number, in an order that `key.csv` gives away. The
/// smooth reference keeps its name, so the numbers skip the place it was dealt.
///
/// Checks everything it can before it writes, and leaves other files alone.
fn render(photo: &str, out: &Path, options: &Options) -> Result<()> {
    if out.exists() && fs::read_dir(out)?.next().is_some() {
        return Err(format!("{} is not empty.", out.display()).into());
    }
    let photo = File::open(photo)?;
    let mut film = open(&photo, options)?;
    let size = film.size(sensor_area(&film, options)?);
    if let Some(crop) = options.crops.iter().find(|&&crop| !holds(size, crop)) {
        return Err(format!("{crop:?} is empty or leaves the scan of {size:?}.").into());
    }
    fs::create_dir_all(out.join("full"))?;
    fs::create_dir_all(out.join("crops"))?;
    let mut shuffled: Vec<_> = (0..options.variants.len()).collect();
    shuffled.sort_by_key(|&at| tiles::mix(options.seed ^ (at as u64) << 32));
    let mut key =
        String::from("file,variant,pitch_um,seconds,grain_seconds,mean_r,mean_g,mean_b\n");
    for (number, &variant) in options.variants.iter().enumerate() {
        let name = match variant {
            Variant::Smooth => "smooth".into(),
            _ => {
                let place = shuffled.iter().position(|&at| at == number).unwrap();
                format!("{:02}", place + 1)
            }
        };
        let Developed { picture, whole, grain } = develop(&mut film, variant, options)?;
        picture.save(&out.join(format!("full/{name}.png")))?;
        for (at, &crop) in options.crops.iter().enumerate() {
            let path = out.join(format!("crops/{}-{name}.png", at + 1));
            picture.crop(crop).ok_or("A crop leaves the scan.")?.save(&path)?;
        }
        let [red, green, blue] = picture.mean();
        let line = format!(
            "{name},{variant},{},{:.2},{:.2},{red:.2},{green:.2},{blue:.2}",
            pitch(variant, film.frame()),
            whole.as_secs_f64(),
            grain.as_secs_f64(),
        );
        println!("{line}");
        writeln!(key, "{line}")?;
    }
    fs::write(out.join("key.csv"), key)?;
    Ok(())
}

fn pitch(variant: Variant, frame: Area) -> String {
    variant.pitch_um(pixel_um(frame)).map_or("-".into(), |um| format!("{um:.3}"))
}

/// Times the variants in turn, so that all of them get their share of heat.
fn time(photo: &str, options: &Options) -> Result<()> {
    let photo = File::open(photo)?;
    let mut film = open(&photo, options)?;
    println!(
        "run,variant,pitch_um,megapixels,seconds,grain_seconds,setup_seconds,peak_mib,checksum"
    );
    for run in 1..=options.repeats {
        for &variant in &options.variants {
            let started = Instant::now();
            let Developed { picture, whole, grain } = develop(&mut film, variant, options)?;
            // Whatever is not `Film::develop`: tables and memory, for the picture too, and freeing them.
            let setup = started.elapsed().saturating_sub(whole);
            println!(
                "{run},{variant},{},{:.3},{:.3},{:.3},{:.3},{},{:016x}",
                pitch(variant, film.frame()),
                picture.megapixels(),
                whole.as_secs_f64(),
                grain.as_secs_f64(),
                setup.as_secs_f64(),
                peak_mib().map_or("-".into(), |mib| mib.to_string()),
                picture.checksum(),
            );
        }
    }
    Ok(())
}

/// The most memory this process has held so far, where the system tells.
fn peak_mib() -> Option<u64> {
    let status = fs::read_to_string("/proc/self/status").ok()?;
    let line = status.lines().find_map(|line| line.strip_prefix("VmHWM:"))?;
    line.split_ascii_whitespace().next()?.parse::<u64>().ok().map(|kib| kib / 1024)
}

/// The frame and the patch in it that [`flat`] exposes evenly.
const FLAT_FRAME: Area = Area { left: 0, top: 0, width: 4080, height: 3060 };
const FLAT_PATCH: Area = Area { left: 1003, top: 807, width: 480, height: 480 };

struct DevelopFlat {
    stops: i32,
    patch: Area,
}

impl Task for DevelopFlat {
    type Output = [Vec<u32>; 3];

    fn run(self, developer: &mut impl Develop) -> Result<[Vec<u32>; 3]> {
        let Self { stops, patch } = self;
        let margin = developer.margin(FLAT_FRAME);
        let held = Area {
            left: patch.left - margin,
            top: patch.top - margin,
            width: patch.width + 2 * margin,
            height: patch.height + 2 * margin,
        };
        let codes = vec![((stops + 16) * 2048) as u16; held.width * held.height];
        let latent = Latent { area: held, codes: [&codes; 3] };
        let mut sums = [(); 3].map(|()| vec![0; patch.width * patch.height]);
        let layers = sums.each_mut().map(Vec::as_mut_slice);
        developer.develop(&latent, patch, layers, || Ok::<_, clicada_engine::Error>(()))?;
        Ok(sums)
    }
}

/// What the grain does to an evenly lit patch of one layer.
struct Noise {
    /// Light that gets through on average.
    mean: f64,
    /// Standard deviation of the density, times 1000: through 5 x 5 pixels, which is about a 48 µm
    /// aperture, and through one.
    aperture: f64,
    pixel: f64,
    /// How much the density of a pixel tells about the next one in the row.
    neighbours: f64,
}

impl Noise {
    fn of(sums: &[u32], width: usize) -> Self {
        const SIDE: usize = 5;
        let light: Vec<f64> =
            sums.iter().map(|&sum| f64::from(sum.max(1)) / f64::from(CLEAR)).collect();
        let density = |light: f64| -1000.0 * light.log10();
        let deviation = |values: &[f64]| {
            let mean = values.iter().sum::<f64>() / values.len() as f64;
            let square = values.iter().map(|value| (value - mean).powi(2)).sum::<f64>();
            (mean, (square / values.len() as f64).sqrt())
        };
        let densities: Vec<f64> = light.iter().map(|&light| density(light)).collect();
        let apertures: Vec<f64> = (0..light.len() / width / SIDE)
            .flat_map(|y| (0..width / SIDE).map(move |x| (y * width + x) * SIDE))
            .map(|at| (0..SIDE * SIDE).map(|n| light[at + n / SIDE * width + n % SIDE]).sum())
            .map(|light: f64| density(light / (SIDE * SIDE) as f64))
            .collect();
        let (mean, pixel) = deviation(&densities);
        let pairs = densities.chunks(width).flat_map(|row| row.windows(2));
        let together: f64 = pairs.map(|pair| (pair[0] - mean) * (pair[1] - mean)).sum();
        let count = (densities.len() - densities.len() / width) as f64;
        Self {
            mean: light.iter().sum::<f64>() / light.len() as f64,
            aperture: deviation(&apertures).1,
            pixel,
            neighbours: together / count / (pixel * pixel),
        }
    }
}

fn flat(options: &Options) -> Result<()> {
    check_frame(FLAT_FRAME, &options.variants)?;
    println!("variant,stops,layer,mean_over_smooth,sigma_48um,sigma_pixel,neighbours");
    for stops in [-6, -4, -2, 0, 2, 5] {
        let develop = |variant| {
            with_developer(variant, FLAT_FRAME, options, DevelopFlat { stops, patch: FLAT_PATCH })
        };
        let smooth = develop(Variant::Smooth)?;
        for &variant in options.variants.iter().filter(|&&variant| variant != Variant::Smooth) {
            for ((layer, sums), smooth) in
                ["red", "green", "blue"].iter().zip(develop(variant)?).zip(&smooth)
            {
                let Noise { mean, aperture, pixel, neighbours } =
                    Noise::of(&sums, FLAT_PATCH.width);
                let ratio = mean * f64::from(CLEAR) / f64::from(smooth[0]);
                println!(
                    "{variant},{stops},{layer},{ratio:.4},{aperture:.1},{pixel:.1},{neighbours:.2}"
                );
            }
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    const PROTOTYPES: [Variant; 6] = [
        Variant::Disks,
        Variant::Clouds(0.5),
        Variant::Scanned,
        Variant::Combined(0.5),
        Variant::Combined(0.75),
        Variant::Combined(1.0),
    ];

    fn options(threads: usize, seed: u64) -> Options {
        let arguments = [format!("threads={threads}"), format!("seed={seed}")];
        Options::new(arguments.into_iter()).unwrap()
    }

    #[test]
    fn keeps_the_mean_tone_of_film_without_grain() {
        let patch = Area { width: 240, height: 240, ..FLAT_PATCH };
        for stops in [-6, -2, 0, 3, 7] {
            let develop = |variant| {
                let task = DevelopFlat { stops, patch };
                with_developer(variant, FLAT_FRAME, &options(4, 1), task).unwrap()
            };
            let smooth = develop(Variant::Smooth);
            for variant in PROTOTYPES {
                for (sums, smooth) in develop(variant).iter().zip(&smooth) {
                    let mean = Noise::of(sums, patch.width).mean * f64::from(CLEAR);
                    let ratio = mean / f64::from(smooth[0]);
                    assert!((ratio - 1.0).abs() < 0.01, "{variant} at {stops}: {ratio}");
                }
            }
        }
    }

    fn frame(width: usize, height: usize) -> Area {
        Area { left: 0, top: 0, width, height }
    }

    #[test]
    fn refuses_frames_and_pitches_it_is_not_made_for() {
        let usual = options(1, 1).variants;
        check_frame(frame(4080, 3060), &usual).unwrap();
        check_frame(frame(3044, 4064), &usual).unwrap();
        for (width, height) in [(5312, 2988), (8192, 1952), (1000, 1000), (2999, 2000), (4000, 0)] {
            let error = check_frame(frame(width, height), &[Variant::Disks]).unwrap_err();
            assert!(error.to_string().contains("long side"), "{error}");
        }
        // Six samples would be 1.2 µm apart, and 36 would take too much memory.
        for (width, variant) in [(4900, Variant::Combined(1.0)), (4080, Variant::Clouds(0.25))] {
            let error = check_frame(frame(width, 3000), &[variant]).unwrap_err();
            assert!(error.to_string().contains("doesn't fit"), "{error}");
        }
    }

    /// Builds the widest disks and the most samples that are let through.
    #[test]
    fn develops_the_largest_and_the_narrowest_frames() {
        let narrow = [(3000, 6), (4000, 1), (1, 4000)];
        for (width, height) in [(4900, 3000), (3000, 2000)].into_iter().chain(narrow) {
            let frame = frame(width, height);
            let area = Area {
                left: width / 2,
                top: height / 2,
                width: (width - width / 2).min(9),
                height: (height - height / 2).min(9),
            };
            let pixel = middle(frame);
            assert!((pixel.x as usize) < width && (pixel.y as usize) < height);
            for variant in PROTOTYPES {
                if check_frame(frame, &[variant]).is_ok() {
                    let task = Uneven { frame, area };
                    with_developer(variant, frame, &options(1, 1), task).unwrap();
                }
            }
        }
    }

    #[test]
    fn refuses_options_that_make_no_sense() {
        let parse = |text: &str| Options::new(text.split(' ').map(String::from));
        for wrong in [
            "threads=0",
            "threads=17",
            "band=0",
            "band=5000",
            "repeats=0",
            "seed=1 seed=2",
            "variants=A,B,A",
            "variants=E0.5,E0.50",
            "variants=",
            "crops=1,2,3",
            "crops=0,0,9,9/",
            "region=0,0,9,9/9,9,9,9",
            "speed=9",
        ] {
            assert!(parse(wrong).is_err(), "{wrong}");
        }
        let options = parse("crops=1,2,3,4/5,6,7,8 region=0,0,9,9").unwrap();
        assert!(options.crops.len() == 2 && options.region == Some(frame(9, 9)));
    }

    #[test]
    fn writes_nothing_over_another_set() {
        let out = std::env::temp_dir().join(format!("grain_lab-{}", std::process::id()));
        fs::create_dir_all(&out).unwrap();
        fs::write(out.join("01.png"), "old").unwrap();
        let error = render("no such photo", &out, &options(1, 1)).unwrap_err();
        assert!(error.to_string().contains("not empty"), "{error}");
        assert_eq!(fs::read_dir(&out).unwrap().count(), 1);
        fs::remove_dir_all(&out).unwrap();
    }

    /// Light that changes from pixel to pixel over 12 stops.
    struct Uneven {
        frame: Area,
        area: Area,
    }

    impl Task for Uneven {
        type Output = [Vec<u32>; 3];

        fn run(self, developer: &mut impl Develop) -> Result<[Vec<u32>; 3]> {
            let Self { frame, area } = self;
            let margin = developer.margin(frame);
            let (left, top) = (area.left.saturating_sub(margin), area.top.saturating_sub(margin));
            let right = (area.left + area.width + margin).min(frame.width);
            let bottom = (area.top + area.height + margin).min(frame.height);
            let held = Area { left, top, width: right - left, height: bottom - top };
            let places = (top..bottom).flat_map(|y| (left..right).map(move |x| (x, y)));
            let codes: Vec<u16> = places
                .map(|(x, y)| 20_000 + (tiles::mix((x << 16 | y) as u64) % 24_576) as u16)
                .collect();
            let latent = Latent { area: held, codes: [&codes; 3] };
            let mut sums = [(); 3].map(|()| vec![0; area.width * area.height]);
            let layers = sums.each_mut().map(Vec::as_mut_slice);
            developer.develop(&latent, area, layers, || Ok::<_, clicada_engine::Error>(()))?;
            Ok(sums)
        }
    }

    /// In the middle of the frame and at two of its corners.
    #[test]
    fn has_no_seams_and_does_not_depend_on_threads() {
        for (left, top) in [(1500, 1500), (0, 0), (4080 - 90, 3060 - 70)] {
            let whole = Area { left, top, width: 90, height: 70 };
            let part = Area { left: left + 31, top: top + 17, width: 59, height: 53 };
            for variant in PROTOTYPES {
                let develop = |threads, area| {
                    with_developer(
                        variant,
                        FLAT_FRAME,
                        &options(threads, 1),
                        Uneven { frame: FLAT_FRAME, area },
                    )
                    .unwrap()
                };
                for (whole_sums, part_sums) in develop(1, whole).iter().zip(develop(3, part)) {
                    let rows = whole_sums.chunks(whole.width).skip(17);
                    assert!(
                        rows.flat_map(|row| &row[31..]).eq(&part_sums),
                        "{variant} at {left}, {top}"
                    );
                }
            }
        }
    }

    #[test]
    fn moves_the_grain_with_the_seed_alone() {
        let area = Area { left: 700, top: 900, width: 20, height: 20 };
        for variant in PROTOTYPES {
            let develop = |seed| {
                with_developer(
                    variant,
                    FLAT_FRAME,
                    &options(2, seed),
                    Uneven { frame: FLAT_FRAME, area },
                )
                .unwrap()
            };
            assert!(develop(1) == develop(1) && develop(1) != develop(2), "{variant}");
        }
    }

    /// The same clouds lie in the same places however closely they are sampled.
    #[test]
    fn keeps_the_grain_in_place_at_any_pitch() {
        let develop = |um| {
            let task = DevelopFlat { stops: 0, patch: FLAT_PATCH };
            with_developer(Variant::Combined(um), FLAT_FRAME, &options(4, 1), task).unwrap()
        };
        for (fine, coarse) in develop(0.5).iter().zip(develop(1.0)) {
            let centred = |sums: &[u32]| {
                let mean = sums.iter().map(|&sum| f64::from(sum)).sum::<f64>() / sums.len() as f64;
                sums.iter().map(|&sum| f64::from(sum) - mean).collect::<Vec<_>>()
            };
            let (fine, coarse) = (centred(fine), centred(&coarse));
            let dot = |a: &[f64], b: &[f64]| a.iter().zip(b).map(|(a, b)| a * b).sum::<f64>();
            let alike = dot(&fine, &coarse) / (dot(&fine, &fine) * dot(&coarse, &coarse)).sqrt();
            assert!(alike > 0.97, "{alike}");
        }
    }

    #[test]
    fn reads_variants_by_name() {
        for name in ["S", "A", "B", "C0.5", "D", "E0.75", "E1"] {
            assert_eq!(name.parse::<Variant>().unwrap().to_string(), name);
        }
        for name in ["", "F", "A1", "C", "E0", "E9", "Eµ", "ENaN"] {
            assert!(name.parse::<Variant>().is_err(), "{name}");
        }
        let pitches = [0.5, 0.75, 1.0].map(|um| Variant::Combined(um).pitch_um(36_000.0 / 4080.0));
        for (pitch, asked_for) in pitches.into_iter().zip([0.5, 0.75, 1.0]) {
            assert!((pitch.unwrap() / asked_for - 1.0).abs() < 0.025);
        }
    }
}
