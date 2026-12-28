//! Develops a DNG on film, within the means of a phone.

use std::fs::File;

use clicada_engine::dng::Area;
use clicada_engine::film::{Average, Cut, Develop, Film, Look, Print};
use clicada_engine::grain::Developer;
use clicada_engine::stock::N500T;
use jni_sys::{jfloat, jint};

use crate::bitmap::Bitmap;
use crate::java::{Failure, Runnable};

/// Rows held at a time. The grain is developed in squares of this size, and smaller bands would cut
/// them up.
const BAND_ROWS: usize = 64;

/// The most threads that work at once, the calling one included. That leaves cores for the camera
/// and the screen.
const THREADS: usize = 3;

/// How a photo is to be developed on film.
pub struct Recipe {
    look: Look,
    stops: f32,
    /// The balance of the film, or 0 for that of the look.
    kelvin: u32,
    glow: f32,
    lift: f32,
}

/// The recipe for the look that an `id` of Look.kt stands for, with the numbers of Adjustments.kt.
/// The neutral scan has none, as it isn't film.
pub fn recipe(
    id: jint,
    stops: jfloat,
    kelvin: jint,
    glow: jfloat,
    lift: jfloat,
) -> Result<Option<Recipe>, Failure> {
    let look = match id {
        0 => return Ok(None),
        1 => Look::Tungsten,
        2 => Look::Midnight,
        3 => Look::Silver,
        4 => Look::NightCity,
        5 => Look::Daylight,
        6 => Look::Ochre,
        7 => Look::ThreeStrip,
        8 => Look::Portrait,
        9 => Look::BleachBypass,
        10 => Look::Lagoon,
        11 => Look::Instant,
        12 => Look::Super16,
        13 => Look::BlackSun,
        14 => Look::Ortho,
        _ => return Err(Failure::Misused(c"The engine doesn't know this look.")),
    };
    // Java has no unsigned numbers.
    let kelvin =
        u32::try_from(kelvin).map_err(|_| Failure::Misused(c"The film's balance is negative."))?;
    Ok(Some(Recipe { look, stops, kelvin, glow, lift }))
}

pub fn open<'a>(dng: &'a File, recipe: &Recipe) -> Result<Film<&'a File>, Failure> {
    let &Recipe { look, stops, kelvin, glow, lift } = recipe;
    Ok(Film::open_adjusted(dng, stops, look, kelvin, glow, lift)?)
}

/// The [`size`] of a photo that [`develop`] won't refuse, with real `grain` or without.
pub fn measure(dng: &File, recipe: &Recipe, grain: bool) -> Result<(usize, usize), Failure> {
    let film = open(dng, recipe)?;
    if grain {
        film.check_grain()?;
    }
    Ok(size(&film))
}

/// The width and height of the whole upright scan.
pub fn size(film: &Film<&File>) -> (usize, usize) {
    film.size(film.frame())
}

/// Develops a `region` of the upright scan into `bitmap`, which has its size. With a seed for its
/// crystals the film has real grain. Without one, every pixel gets the average of the crystals it
/// could have had.
pub fn develop(
    film: Film<&File>,
    region: Area,
    seed: Option<u64>,
    check_active: &Runnable,
    bitmap: &mut Bitmap,
) -> Result<(), Failure> {
    let area = film.sensor_area(region)?;
    match seed {
        Some(seed) => {
            let grain = film.grain(&N500T, seed)?;
            develop_with(film, area, &mut Developer::new(&grain, THREADS)?, check_active, bitmap)
        }
        None => develop_with(film, area, &mut Average::new(&N500T)?, check_active, bitmap),
    }
}

fn develop_with(
    mut film: Film<&File>,
    area: Area,
    developer: &mut impl Develop,
    check_active: &Runnable,
    bitmap: &mut Bitmap,
) -> Result<(), Failure> {
    let cut = Cut { area, band_rows: BAND_ROWS, threads: THREADS };
    let print = Print::new(&N500T)?;
    // Both run on this thread, the only one that may call Java.
    film.develop(&cut, developer, &print, || check_active.run(), |band| bitmap.place(&band))?;
    Ok(())
}
