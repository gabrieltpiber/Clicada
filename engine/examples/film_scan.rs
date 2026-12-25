//! Develops a DNG on film without grain and as a neutral scan, writes both as PPM pictures and
//! times the film.
//!
//! ```text
//! cargo run --release --example film_scan -- photo.dng output-prefix [stops] [threads]
//! ```

use std::error::Error;
use std::fs::File;
use std::io::{BufWriter, Write};
use std::time::Instant;

use camapp_engine::film::stock::N500T;
use camapp_engine::film::{Average, Cut, Film, Print};
use camapp_engine::neutral::{Band, Neutral, Pixel};

fn main() -> Result<(), Box<dyn Error>> {
    let mut arguments = std::env::args().skip(1);
    let [input, prefix] = [arguments.next(), arguments.next()];
    let [Some(input), Some(prefix)] = [input, prefix] else {
        return Err("film_scan photo.dng output-prefix [stops] [threads]".into());
    };
    let stops = arguments.next().map_or(Ok(0.0), |stops| stops.parse())?;
    let threads = arguments.next().map_or(Ok(1), |threads| threads.parse())?;
    let file = File::open(input)?;

    let mut neutral = Neutral::open(&file)?;
    let mut picture = Picture::new(neutral.size());
    neutral.develop(|band| {
        picture.place(&band);
        Ok::<_, camapp_engine::Error>(())
    })?;
    picture.save(&format!("{prefix}-neutral.ppm"))?;

    let mut film = Film::open(&file, stops)?;
    let cut = Cut { area: film.frame(), band_rows: 64, threads };
    let mut developer = Average::new(&N500T)?;
    let print = Print::new(&N500T)?;
    let mut picture = Picture::new(film.size(cut.area));
    let started = Instant::now();
    let lamps = film.develop(
        &cut,
        &mut developer,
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
    picture.save(&format!("{prefix}-film.ppm"))?;
    Ok(())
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
