//! Takes whole DNG files through the engine.

mod adjusting;
mod cases;
mod clouds;
mod collection;
mod color;
/// Of the engine, which only has it for its own tests.
#[path = "../../src/film/contract.rs"]
mod contract;
mod developing;
mod file;
mod film;
mod golden;
mod kits;
mod light;
mod looks;

mod pins;
mod reading;
mod refusals;
mod regions;

use clicada_engine::Result;
use clicada_engine::dng::Source;
use clicada_engine::film::Look;
use clicada_engine::neutral::{Band, Neutral, Pixel};

/// A finished picture, row by row.
struct Scan {
    width: usize,
    height: usize,
    pixels: Vec<Pixel>,
}

impl Scan {
    fn empty((width, height): (usize, usize)) -> Self {
        Self { width, height, pixels: vec![[0; 4]; width * height] }
    }

    /// Finished pixels are opaque, so one that isn't blank was already placed.
    fn place(&mut self, band: &Band) {
        for (y, line) in band.pixels.chunks_exact(band.width).enumerate() {
            let at = (band.top + y) * self.width + band.left;
            let place = &mut self.pixels[at..at + band.width];
            assert!(place.iter().all(|pixel| *pixel == [0; 4]), "bands overlap");
            place.copy_from_slice(line);
        }
    }
}

/// Collects the bands and insists that they tile the scan.
fn develop<S: Source>(neutral: &mut Neutral<S>) -> Result<Scan> {
    let mut scan = Scan::empty(neutral.size());
    neutral.develop(|band| {
        scan.place(&band);
        Ok::<_, clicada_engine::Error>(())
    })?;
    assert!(scan.pixels.iter().all(|pixel| pixel[3] == 255), "bands leave a gap");
    Ok(scan)
}
