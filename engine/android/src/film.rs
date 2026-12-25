//! Develops a DNG on film, within the means of a phone.

use std::fs::File;

use camapp_engine::film::{Average, Cut, Develop, Film, Look, Print};
use camapp_engine::grain::Developer;
use camapp_engine::stock::N500T;
use jni_sys::jint;

use crate::bitmap::Bitmap;
use crate::java::{Failure, Runnable};

/// Rows held at a time. The grain is developed in squares of this size, and smaller bands would cut
/// them up.
const BAND_ROWS: usize = 64;

/// The most threads that work at once, the calling one included. That leaves cores for the camera
/// and the screen.
const THREADS: usize = 3;

/// The look that an `id` of Look.kt stands for. The neutral scan has none, as it isn't film.
pub fn look(id: jint) -> Result<Option<Look>, Failure> {
    match id {
        0 => Ok(None),
        1 => Ok(Some(Look::Tungsten)),
        2 => Ok(Some(Look::Midnight)),
        3 => Ok(Some(Look::Silver)),
        _ => Err(Failure::Misused(c"The engine doesn't know this look.")),
    }
}

pub fn open(dng: &File, look: Look) -> Result<Film<&File>, Failure> {
    Ok(Film::open_with_look(dng, 0.0, look)?)
}

/// The [`size`] of a photo that [`develop`] won't refuse, with real `grain` or without.
pub fn measure(dng: &File, look: Look, grain: bool) -> Result<(usize, usize), Failure> {
    let film = open(dng, look)?;
    if grain {
        film.check_grain()?;
    }
    Ok(size(&film))
}

/// The width and height of the whole upright scan.
pub fn size(film: &Film<&File>) -> (usize, usize) {
    film.size(film.frame())
}

/// Develops the whole frame into `bitmap`, which has its [`size`]. With a seed for its crystals the
/// film has real grain. Without one, every pixel gets the average of the crystals it could have had.
pub fn develop(
    film: Film<&File>,
    seed: Option<u64>,
    check_active: &Runnable,
    bitmap: &mut Bitmap,
) -> Result<(), Failure> {
    match seed {
        Some(seed) => {
            let grain = film.grain(&N500T, seed)?;
            develop_with(film, &mut Developer::new(&grain, THREADS)?, check_active, bitmap)
        }
        None => develop_with(film, &mut Average::new(&N500T)?, check_active, bitmap),
    }
}

fn develop_with(
    mut film: Film<&File>,
    developer: &mut impl Develop,
    check_active: &Runnable,
    bitmap: &mut Bitmap,
) -> Result<(), Failure> {
    let cut = Cut { area: film.frame(), band_rows: BAND_ROWS, threads: THREADS };
    let print = Print::new(&N500T)?;
    // Both run on this thread, the only one that may call Java.
    film.develop(&cut, developer, &print, || check_active.run(), |band| bitmap.place(&band))?;
    Ok(())
}
