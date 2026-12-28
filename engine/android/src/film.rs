//! Develops a DNG on film, within the means of a phone.

use std::fs::File;

use clicada_engine::dng::Area;
use clicada_engine::film::{Average, Cut, Develop, Film, Look, Print};
use clicada_engine::grain::Developer;
use clicada_engine::stock::N500T;
use jni_sys::{jfloat, jint};

use crate::bitmap::Bitmap;
use crate::java::{Failure, Progress, Runnable};

/// Rows held at a time. The grain is developed in squares of this size, and smaller bands would cut
/// them up.
const BAND_ROWS: usize = 64;

/// The most threads that can be asked for. EngineContractTest.kt compares it with NeutralRenderer.kt.
pub const MAX_THREADS: usize = 8;

/// How a photo is to be developed on film.
pub struct Recipe {
    look: Look,
    stops: f32,
    /// The balance of the film, 0 for that of the look, or
    /// [`AS_SHOT`](clicada_engine::film::AS_SHOT) for that of the camera.
    kelvin: u32,
    glow: f32,
    lift: f32,
}

/// The look that an `id` of Look.kt stands for: its place in [`Look::ALL`], counted from 1. The neutral
/// scan is 0 and has none, as it isn't film.
pub fn look(id: jint) -> Result<Option<Look>, Failure> {
    const UNKNOWN: Failure = Failure::Misused(c"The engine doesn't know this look.");
    let id = usize::try_from(id).map_err(|_| UNKNOWN)?;
    let Some(place) = id.checked_sub(1) else { return Ok(None) };
    Look::ALL.get(place).copied().map(Some).ok_or(UNKNOWN)
}

/// The recipe for the [`look`] with this `id`, with the numbers of Adjustments.kt. The neutral scan has
/// none.
pub fn recipe(
    id: jint,
    stops: jfloat,
    kelvin: jint,
    glow: jfloat,
    lift: jfloat,
) -> Result<Option<Recipe>, Failure> {
    let Some(look) = look(id)? else { return Ok(None) };
    // Java has no unsigned numbers.
    let kelvin =
        u32::try_from(kelvin).map_err(|_| Failure::Misused(c"The film's balance is negative."))?;
    Ok(Some(Recipe { look, stops, kelvin, glow, lift }))
}

/// How many threads work at once, the calling one included. None of them changes a pixel.
pub fn threads(count: jint) -> Result<usize, Failure> {
    let count = usize::try_from(count).ok().filter(|count| (1..=MAX_THREADS).contains(count));
    count.ok_or(Failure::Misused(c"The engine works on 1 to 8 threads."))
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
/// could have had. `threads` comes from [`threads`].
pub fn develop(
    film: Film<&File>,
    region: Area,
    seed: Option<u64>,
    threads: usize,
    check_active: &Runnable,
    progress: &Progress,
    bitmap: &mut Bitmap,
) -> Result<(), Failure> {
    let cut = Cut { area: film.sensor_area(region)?, band_rows: BAND_ROWS, threads };
    match seed {
        Some(seed) => {
            let grain = film.grain(&N500T, seed)?;
            let mut developer = Developer::new(&grain, threads)?;
            develop_with(film, &cut, &mut developer, check_active, progress, bitmap)
        }
        None => {
            let mut average = Average::new(&N500T)?;
            develop_with(film, &cut, &mut average, check_active, progress, bitmap)
        }
    }
}

fn develop_with(
    mut film: Film<&File>,
    cut: &Cut,
    developer: &mut impl Develop,
    check_active: &Runnable,
    progress: &Progress,
    bitmap: &mut Bitmap,
) -> Result<(), Failure> {
    let print = Print::new(&N500T)?;
    // Both run on this thread, the only one that may call Java.
    let place = bitmap.place_each(cut.bands(), progress);
    film.develop(cut, developer, &print, || check_active.run(), place)?;
    Ok(())
}
