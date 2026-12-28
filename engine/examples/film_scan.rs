//! Develops a DNG on film and as a neutral scan, writes both as PPM pictures and times the film.
//!
//! ```text
//! cargo run --release --example film_scan -- photo.dng output-prefix \
//!     [stops] [threads] [seed] [look] [kelvin] [glow] [lift] [kit]
//! ```
//!
//! Arguments can be left out from the end, or skipped with a `-`:
//!
//! - `stops` of exposure compensation. 0 if skipped.
//! - `threads` to work on. 1 if skipped.
//! - `seed` for the crystals. If skipped, the film has no grain.
//! - `look`: the name of a [`Look`], such as NightCity, in upper or lower case. Tungsten if skipped.
//!   The film ends up in `output-prefix-film.ppm`. With `all`, there is one for every look instead,
//!   such as `output-prefix-NightCity.ppm`.
//! - `kelvin` that the film is balanced for, from 2000 to 7500, or 1 for the white balance that the
//!   camera recorded. That of the look if skipped.
//! - `glow` around lamps, from 0 for none to 2 for twice that of the look. 1 if skipped.
//! - `lift` of the scan in stops, from -2 to 2. 0 if skipped.
//! - `kit` that the photo is taken with, for the neutral scan too: a [`Body`], an [`Optic`], a focal
//!   length and an [`Aspect`], such as HalfFrame,SoftFocus,50,ThreeTwo. Without an aspect, nothing is cut
//!   off. None if skipped.
//!
//! To compare the looks without grain, and then Night City with a stronger glow and more light in the
//! shadows:
//!
//! ```text
//! film_scan night.dng out/night 0 4 - all
//! film_scan night.dng out/bright 0 4 - NightCity - 1.5 0.7
//! ```
//!
//! Daylight balanced as shot, for a photo under lamps with a tint:
//!
//! ```text
//! film_scan office.dng out/office 0 4 - Daylight 1
//! ```

use std::error::Error;
use std::fs::File;
use std::io::{BufWriter, Write};
use std::str::FromStr;
use std::time::Instant;

use clicada_engine::film::{Average, Cut, Develop, Film, Look, Print};
use clicada_engine::grain::Developer;
use clicada_engine::kit::{Aspect, Body, Kit, Optic};
use clicada_engine::neutral::{Band, Neutral, Pixel};
use clicada_engine::stock::N500T;

const USAGE: &str = "film_scan photo.dng output-prefix [stops] [threads] [seed] [look|all] \
                     [kelvin] [glow] [lift] [kit]";

fn main() -> Result<(), Box<dyn Error>> {
    let mut arguments = std::env::args().skip(1);
    let [input, prefix] = [arguments.next(), arguments.next()];
    let [Some(input), Some(prefix)] = [input, prefix] else {
        return Err(USAGE.into());
    };
    let stops = next(&mut arguments)?.unwrap_or(0.0);
    let threads = next(&mut arguments)?.unwrap_or(1);
    let seed = next(&mut arguments)?;
    let look: Option<String> = next(&mut arguments)?;
    let kelvin = next(&mut arguments)?.unwrap_or(0);
    let glow = next(&mut arguments)?.unwrap_or(1.0);
    let lift = next(&mut arguments)?.unwrap_or(0.0);
    let kit: Option<String> = next(&mut arguments)?;
    let kit = kit.map(|kit| self::kit(&kit)).transpose()?;
    if arguments.next().is_some() {
        return Err(USAGE.into());
    }
    let looks = looks(look.as_deref().unwrap_or("Tungsten"))?;
    let file = File::open(input)?;

    let mut neutral = Neutral::open_with_kit(&file, kit)?;
    let mut picture = Picture::new(neutral.size());
    neutral.develop(|band| {
        picture.place(&band);
        Ok::<_, clicada_engine::Error>(())
    })?;
    picture.save(&format!("{prefix}-neutral.ppm"))?;

    for (look, name) in looks {
        print!("{look:?}: ");
        let film = Film::open_with_kit(&file, stops, look, kelvin, glow, lift, kit)?;
        let picture = match seed {
            Some(seed) => {
                let grain = film.grain(&N500T, seed)?;
                develop(film, &mut Developer::new(&grain, threads)?, threads)?
            }
            None => develop(film, &mut Average::new(&N500T)?, threads)?,
        };
        picture.save(&format!("{prefix}-{name}.ppm"))?;
    }
    Ok(())
}

/// The next argument, unless it is left out or skipped.
fn next<T: FromStr>(arguments: &mut impl Iterator<Item = String>) -> Result<Option<T>, T::Err> {
    arguments.next().filter(|argument| argument != "-").map(|argument| argument.parse()).transpose()
}

/// The looks to develop, and what to call their pictures.
fn looks(asked_for: &str) -> Result<Vec<(Look, String)>, String> {
    if asked_for.eq_ignore_ascii_case("all") {
        return Ok(Look::ALL.map(|look| (look, format!("{look:?}"))).into());
    }
    let look =
        Look::ALL.into_iter().find(|look| format!("{look:?}").eq_ignore_ascii_case(asked_for));
    let look =
        look.ok_or_else(|| format!("There is no look {asked_for}, only {:?}.", Look::ALL))?;
    Ok(vec![(look, "film".into())])
}

fn kit(asked_for: &str) -> Result<Kit, Box<dyn Error>> {
    let (body, optic, focal_mm, aspect) = match asked_for.split(',').collect::<Vec<_>>()[..] {
        [body, optic, focal_mm] => (body, optic, focal_mm, "Full"),
        [body, optic, focal_mm, aspect] => (body, optic, focal_mm, aspect),
        _ => return Err(
            "A kit is a body, a lens, a focal length and maybe an aspect, with commas in between."
                .into(),
        ),
    };
    let is = |name: String, asked_for| name.eq_ignore_ascii_case(asked_for);
    let body = Body::ALL.into_iter().find(|it| is(format!("{it:?}"), body));
    let optic = Optic::ALL.into_iter().find(|it| is(format!("{it:?}"), optic));
    let aspect = Aspect::ALL.into_iter().find(|it| is(format!("{it:?}"), aspect));
    let body = body.ok_or_else(|| format!("The bodies are {:?}.", Body::ALL))?;
    let optic = optic.ok_or_else(|| format!("The lenses are {:?}.", Optic::ALL))?;
    let aspect = aspect.ok_or_else(|| format!("The aspects are {:?}.", Aspect::ALL))?;
    Ok(Kit::new(body, optic, focal_mm.parse()?, aspect)?)
}

fn develop(
    mut film: Film<&File>,
    developer: &mut impl Develop,
    threads: usize,
) -> clicada_engine::Result<Picture> {
    let cut = Cut { area: film.frame(), band_rows: 64, threads };
    let print = Print::new(&N500T)?;
    let mut picture = Picture::new(film.size(cut.area));
    let started = Instant::now();
    let lamps = film.develop(
        &cut,
        developer,
        &print,
        || Ok::<_, clicada_engine::Error>(()),
        |band| {
            picture.place(&band);
            Ok(())
        },
    )?;
    let seconds = started.elapsed().as_secs_f64();
    let megapixels = picture.pixels.len() as f64 / 1e6;
    println!("{:.3} s per megapixel on {threads} threads, {lamps:?}", seconds / megapixels);
    Ok(picture)
}

struct Picture {
    width: usize,
    height: usize,
    pixels: Vec<Pixel>,
}

impl Picture {
    fn new((width, height): (usize, usize)) -> Self {
        Self { width, height, pixels: vec![[0; 4]; width * height] }
    }

    fn place(&mut self, band: &Band) {
        for (y, line) in band.pixels.chunks_exact(band.width).enumerate() {
            let at = (band.top + y) * self.width + band.left;
            self.pixels[at..at + band.width].copy_from_slice(line);
        }
    }

    fn save(&self, path: &str) -> std::io::Result<()> {
        let mut file = BufWriter::new(File::create(path)?);
        write!(file, "P6\n{} {}\n255\n", self.width, self.height)?;
        for [red, green, blue, _] in &self.pixels {
            file.write_all(&[*red, *green, *blue])?;
        }
        file.flush()
    }
}
