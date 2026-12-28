//! Develops a DNG on film, within the means of a phone.

use std::fs::File;

use clicada_engine::Error;
use clicada_engine::dng::Area;
use clicada_engine::film::{Average, Cut, Develop, Film, Look, Print};
use clicada_engine::grain::Developer;
use clicada_engine::grain::clouds::CloudDeveloper;
use clicada_engine::kit::{Aspect, Body, Kit, Optic};
use clicada_engine::stock::N500T;
use jni_sys::{jfloat, jint};

use crate::bitmap::Bitmap;
use crate::gpu::{self, Api, GpuDeveloper};
use crate::java::{Failure, Progress, Runnable};

/// Rows held at a time, unless the GPU develops them. The processor develops grain in squares of this
/// size, and smaller bands would cut them up.
const BAND_ROWS: usize = 64;

/// Rows held at a time while clouds develop, on anything. The scanner looks a few rows past each band, which
/// would be a large part of a smaller one.
const CLOUD_ROWS: usize = 128;

/// The most threads that can be asked for. EngineContractTest.kt compares it with NeutralRenderer.kt.
pub const MAX_THREADS: usize = 8;

/// What a photo may develop on. None of it changes a pixel.
#[derive(Clone, Copy)]
pub struct Means {
    /// From [`threads`].
    pub threads: usize,
    /// What grain develops on, if that is up to it. If it can't or fails, the processor starts over, and so
    /// does the progress.
    pub backend: Backend,
    /// Fail instead, for whoever has to know what this backend does.
    pub strict: bool,
}

/// What grain can develop on. GrainBackend.kt has them in the same order.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Backend {
    Processor,
    Gpu(Api),
}

impl Backend {
    const ALL: [Self; 3] = [Self::Processor, Self::Gpu(Api::Vulkan), Self::Gpu(Api::Gles)];

    pub fn new(id: jint) -> Result<Self, Failure> {
        let backend = usize::try_from(id).ok().and_then(|id| Self::ALL.get(id));
        backend.copied().ok_or(Failure::Misused(c"The engine doesn't know this backend."))
    }

    pub fn id(self) -> jint {
        match self {
            Self::Processor => 0,
            Self::Gpu(Api::Vulkan) => 1,
            Self::Gpu(Api::Gles) => 2,
        }
    }
}

/// The grain of a film, with the seed that places it.
#[derive(Clone, Copy)]
pub enum Texture {
    Crystals(u64),
    Clouds(u64),
}

/// The texture with this number of GrainTexture.kt, counted from 1. Film without grain has 0.
pub fn texture(id: jint, seed: u64) -> Result<Option<Texture>, Failure> {
    match id {
        0 => Ok(None),
        1 => Ok(Some(Texture::Crystals(seed))),
        2 => Ok(Some(Texture::Clouds(seed))),
        _ => Err(Failure::Misused(c"The engine doesn't know this grain.")),
    }
}

/// How a photo is to be developed on film.
pub struct Recipe {
    look: Look,
    stops: f32,
    /// The balance of the film, 0 for that of the look, or
    /// [`AS_SHOT`](clicada_engine::film::AS_SHOT) for that of the camera.
    kelvin: u32,
    glow: f32,
    lift: f32,
    kit: Option<Kit>,
}

/// The look that an `id` of Look.kt stands for: its place in [`Look::ALL`], counted from 1. The neutral
/// scan is 0 and has none, as it isn't film.
pub fn look(id: jint) -> Result<Option<Look>, Failure> {
    const UNKNOWN: Failure = Failure::Misused(c"The engine doesn't know this look.");
    let id = usize::try_from(id).map_err(|_| UNKNOWN)?;
    let Some(place) = id.checked_sub(1) else { return Ok(None) };
    Look::ALL.get(place).copied().map(Some).ok_or(UNKNOWN)
}

/// The kit with these numbers of CameraKit.kt: the places of its body, its lens and its aspect in
/// [`Body::ALL`], [`Optic::ALL`] and [`Aspect::ALL`], counted from 1, with its focal length before the last. A
/// photo without a kit has 0 for a body, and the others don't matter.
pub fn kit([body, optic, focal_mm, aspect]: [jint; 4]) -> Result<Option<Kit>, Failure> {
    const UNKNOWN: Failure = Failure::Misused(c"The engine doesn't know this camera kit.");
    if body == 0 {
        return Ok(None);
    }
    let place = |id: jint| usize::try_from(id).ok()?.checked_sub(1);
    let body = place(body).and_then(|at| Body::ALL.get(at)).ok_or(UNKNOWN)?;
    let optic = place(optic).and_then(|at| Optic::ALL.get(at)).ok_or(UNKNOWN)?;
    let aspect = place(aspect).and_then(|at| Aspect::ALL.get(at)).ok_or(UNKNOWN)?;
    let focal_mm = u32::try_from(focal_mm).map_err(|_| UNKNOWN)?;
    Ok(Some(Kit::new(*body, *optic, focal_mm, *aspect)?))
}

/// The recipe for the [`look`] with this `id`, with the numbers of Adjustments.kt. The neutral scan has
/// none.
pub fn recipe(
    id: jint,
    stops: jfloat,
    kelvin: jint,
    glow: jfloat,
    lift: jfloat,
    kit: Option<Kit>,
) -> Result<Option<Recipe>, Failure> {
    let Some(look) = look(id)? else { return Ok(None) };
    // Java has no unsigned numbers.
    let kelvin =
        u32::try_from(kelvin).map_err(|_| Failure::Misused(c"The film's balance is negative."))?;
    Ok(Some(Recipe { look, stops, kelvin, glow, lift, kit }))
}

/// How many threads work at once, the calling one included. None of them changes a pixel.
pub fn threads(count: jint) -> Result<usize, Failure> {
    let count = usize::try_from(count).ok().filter(|count| (1..=MAX_THREADS).contains(count));
    count.ok_or(Failure::Misused(c"The engine works on 1 to 8 threads."))
}

pub fn open<'a>(dng: &'a File, recipe: &Recipe) -> Result<Film<&'a File>, Failure> {
    let &Recipe { look, stops, kelvin, glow, lift, kit } = recipe;
    Ok(Film::open_with_kit(dng, stops, look, kelvin, glow, lift, kit)?)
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

/// Develops a `region` of the upright scan into `bitmap`, which has its size. Without a `texture`, every pixel
/// gets the average of the crystals it could have had.
///
/// Returns what the grain developed on, which is the processor if there is none.
pub fn develop(
    film: &mut Film<&File>,
    region: Area,
    texture: Option<Texture>,
    means: Means,
    check_active: &Runnable,
    progress: &Progress,
    bitmap: &mut Bitmap,
) -> Result<Backend, Failure> {
    let Means { threads, backend, strict } = means;
    let area = film.sensor_area(region)?;
    let cut = |band_rows| Cut { area, band_rows, threads };
    let mut job = Job { film, check_active, progress, bitmap };
    match texture {
        Some(Texture::Crystals(seed)) => {
            let grain = job.film.grain(&N500T, seed)?;
            let developer = match backend {
                Backend::Gpu(Api::Vulkan) => GpuDeveloper::crystals(&grain, area.width),
                _ => None,
            };
            if job.develop_on(backend, developer, &cut(gpu::BAND_ROWS), strict)? {
                return Ok(backend);
            }
            job.develop(&cut(BAND_ROWS), &mut Developer::new(&grain, threads)?)?;
        }
        Some(Texture::Clouds(seed)) => {
            let clouds = job.film.clouds(&N500T, seed)?;
            let rows = area.height.min(CLOUD_ROWS);
            let developer = match backend {
                Backend::Gpu(api) => GpuDeveloper::clouds(api, &clouds, area.width, rows),
                Backend::Processor => None,
            };
            let cut = cut(CLOUD_ROWS);
            if job.develop_on(backend, developer, &cut, strict)? {
                return Ok(backend);
            }
            let (width, height) = (area.width as u32, rows as u32);
            job.develop(&cut, &mut CloudDeveloper::new(&clouds, width, height, threads)?)?;
        }
        None => job.develop(&cut(BAND_ROWS), &mut Average::new(&N500T)?)?,
    }
    Ok(Backend::Processor)
}

/// A scan to develop, on one thing or another.
struct Job<'a, 'f, 'b, 'j> {
    film: &'a mut Film<&'f File>,
    check_active: &'a Runnable<'j>,
    progress: &'a Progress<'j>,
    bitmap: &'a mut Bitmap<'b>,
}

impl Job<'_, '_, '_, '_> {
    /// Returns whether the scan is done. If not, the processor can still do it, and places every band again. That
    /// is a failure if this is `strict` and `backend` isn't the processor.
    fn develop_on(
        &mut self,
        backend: Backend,
        developer: Option<GpuDeveloper>,
        cut: &Cut,
        strict: bool,
    ) -> Result<bool, Failure> {
        let developed = match developer {
            _ if backend == Backend::Processor => return Ok(false),
            Some(mut developer) => self.develop(cut, &mut developer),
            None => Err(Error::Accelerator("it is busy or of no use for this grain".into()).into()),
        };
        match developed {
            Err(Failure::Engine(Error::Accelerator(_))) if !strict => Ok(false),
            developed => developed.map(|()| true),
        }
    }

    fn develop(&mut self, cut: &Cut, developer: &mut impl Develop) -> Result<(), Failure> {
        let print = Print::new(&N500T)?;
        // Both run on this thread, the only one that may call Java.
        let place = self.bitmap.place_each(cut.bands(), self.progress);
        self.film.develop(cut, developer, &print, || self.check_active.run(), place)?;
        Ok(())
    }
}
