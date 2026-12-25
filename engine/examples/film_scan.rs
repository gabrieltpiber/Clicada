//! Develops a DNG on film and as a neutral scan, writes both as PPM pictures and times the film.
//! Without a seed for its crystals the film has no grain.
//!
//! ```text
//! cargo run --release --example film_scan -- photo.dng output-prefix [stops] [threads] [seed]
//! ```

use std::error::Error;
use std::fs::File;
use std::io::{BufWriter, Write};
use std::time::Instant;

use camapp_engine::film::{Average, Cut, Develop, Film, Print};
use camapp_engine::grain::Developer;
use camapp_engine::neutral::{Band, Neutral, Pixel};
use camapp_engine::stock::N500T;

fn main() -> Result<(), Box<dyn Error>> {
    let mut arguments = std::env::args().skip(1);
    let [input, prefix] = [arguments.next(), arguments.next()];
    let [Some(input), Some(prefix)] = [input, prefix] else {
        return Err("film_scan photo.dng output-prefix [stops] [threads] [seed]".into());
    };
    let stops = arguments.next().map_or(Ok(0.0), |stops| stops.parse())?;
    let threads = arguments.next().map_or(Ok(1), |threads| threads.parse())?;
    let seed = arguments.next().map(|seed| seed.parse()).transpose()?;
    let file = File::open(input)?;

    let mut neutral = Neutral::open(&file)?;
    let mut picture = Picture::new(neutral.size());
    neutral.develop(|band| {
        picture.place(&band);
        Ok::<_, camapp_engine::Error>(())
    })?;
    picture.save(&format!("{prefix}-neutral.ppm"))?;

    let film = Film::open(&file, stops)?;
    let picture = match seed {
        Some(seed) => {
            let grain = film.grain(&N500T, seed)?;
            develop(film, &mut Developer::new(&grain, threads)?, threads)?
        }
        None => develop(film, &mut Average::new(&N500T)?, threads)?,
    };
    picture.save(&format!("{prefix}-film.ppm"))?;
    Ok(())
}

fn develop(
    mut film: Film<&File>,
    developer: &mut impl Develop,
    threads: usize,
) -> camapp_engine::Result<Picture> {
    let cut = Cut { area: film.frame(), band_rows: 64, threads };
    let print = Print::new(&N500T)?;
    let mut picture = Picture::new(film.size(cut.area));
    let started = Instant::now();
    let lamps = film.develop(
        &cut,
        developer,
        &print,
        || Ok::<_, camapp_engine::Error>(()),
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
