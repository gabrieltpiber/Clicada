//! Develops a DNG into an upright sRGB scan of a negative, in one of several [`Look`]s.
//!
//! Light goes through these stages, numbered as in the design:
//!
//! 1. The [`Dng`] reader linearises the mosaic and applies its gain maps. (1, 2)
//! 2. The demosaic interpolates it. Noise reduction is still missing before this. (3, 4)
//! 3. [`exposure`] turns camera colour into the light each layer takes. (5, 6)
//!    The [`lens`] of a [`Kit`] has taken some of it away by then, and strays more in the next stage.
//! 4. [`spread`] carries light from place to place: lamps, scatter, halation and mist. (7)
//! 5. [`latent`] writes the result down in codes. (8)
//! 6. A [`Develop`]er turns the codes into dye: the [grain](crate::grain) kernel, the one for
//!    soft [clouds](crate::grain::clouds), or [`Average`] to do without grain. (9)
//! 7. [`Print`] scans the dye. (10)
//!
//! A look balances and filters the light in [`exposure`], says how light glows in [`spread`] and how
//! coarse the [grain](Film::grain) is, and brings its own papers to the [`Print`]. Everything else is
//! the same for all of them. A [`Kit`] crops the photo, and its film takes the place of the look's.
//!
//! Only a window of rows is held at a time. Every pixel depends on the photo and the settings
//! alone, never on how the frame was divided to get there.

mod average;
#[cfg(test)]
mod contract;
mod exposure;
mod grain;
mod halation;
mod lamps;
mod latent;
pub(crate) mod lens;
mod look;
mod mosaic;
mod print;
mod rows;
mod scatter;
mod spread;

use std::ops::RangeInclusive;
use std::result;

pub use average::Average;
#[cfg(test)]
pub(crate) use average::transmittance;
pub use lamps::LampRecord;
pub use latent::Latent;
pub use look::Look;
pub use print::Print;

use crate::dng::{Area, Dng, Source};
use crate::error::{Error, Result, ensure, zeroed};
pub use crate::grain::CLEAR;
use crate::grain::Grain;
use crate::grain::clouds::Clouds;
use crate::kit::Kit;
use crate::stock::Stock;
use crate::upright::Upright;
pub use crate::upright::{Band, Pixel};
use crate::workers::share;
use exposure::LayerExposure;
use lens::{Falloff, Lens};
use look::Treatment;
use mosaic::{Demosaicker, Mosaic};
use rows::Run;
use spread::{Optics, Scratch, Spread};

/// The least pixels on the long side of a photo with grain. The film is always 36 mm long, so the
/// fewer pixels, the more crystals in each. A tiny photo would take minutes between two checks for
/// cancellation.
const MIN_GRAIN_SIDE: usize = 1000;

/// Given to [`Film::open_adjusted`] as `kelvin`, balances the film for the light that the camera
/// recorded, tint included. It is a code and no temperature, and the app has the same one.
pub const AS_SHOT: u32 = 1;

/// The `kelvin` that leaves a film the balance of its look.
const OWN_BALANCE: u32 = 0;

/// The lights a film can be balanced for, by colour temperature: from candles to open shade.
const KELVIN: RangeInclusive<u32> = 2000..=7500;

/// How strong the glow can be, where 1 is that of the look.
const GLOW: RangeInclusive<f32> = 0.0..=2.0;

/// How many stops brighter the scan can be.
const LIFT: RangeInclusive<f32> = -2.0..=2.0;

/// Turns exposure into dye.
///
/// A developer sees the frame in the sensor's orientation. What it makes of a pixel may depend on
/// the pixel's place in the frame and on the codes within its [margin](Self::margin), but not on
/// which area it was asked for.
///
/// One that works on its own while the film gets the next area ready implements [`begin`](Self::begin)
/// and [`finish`](Self::finish) too.
pub trait Develop {
    /// How far outside an area of `frame`, in pixels, light can leave dye inside it. Any number will
    /// do, as the frame ends somewhere.
    ///
    /// # Panics
    ///
    /// If the developer was made for another frame.
    fn margin(&self, frame: Area) -> usize;

    /// Develops `area` and writes how much light each pixel lets through in the red, green and blue
    /// layer into `sums`, row by row. [`CLEAR`] is all of it.
    ///
    /// `latent` holds the area and its margin, cut off where the frame ends. A developer that needs
    /// codes from beyond the frame mirrors them itself, repeating the pixel at the edge.
    ///
    /// Slow developers call `check_active` now and then, on the calling thread, and give up when it
    /// fails. `sums` can then hold anything.
    fn develop<E>(
        &mut self,
        latent: &Latent,
        area: Area,
        sums: [&mut [u32]; 3],
        check_active: impl FnMut() -> result::Result<(), E>,
    ) -> result::Result<(), E>;

    /// Takes on `area` without waiting for its sums, and returns true. The film asks for those of every
    /// area with [`finish`](Self::finish), in the order they were begun. It begins at most one more
    /// before that.
    ///
    /// After any failure of [`Film::develop`], even one of its `place`, it never asks for what was begun.
    /// A developer that takes on areas is then of no more use and has to be dropped.
    ///
    /// Returns false to have the area [developed](Self::develop) right away instead, which is what
    /// happens unless a developer says otherwise. It has to give the same answer for a whole cut.
    fn begin<E: From<Error>>(
        &mut self,
        _latent: &Latent,
        _area: Area,
        _check_active: impl FnMut() -> result::Result<(), E>,
    ) -> result::Result<bool, E> {
        Ok(false)
    }

    /// Waits for the sums of the first `area` that was [begun](Self::begin) and not finished, and
    /// writes them like [`develop`](Self::develop).
    fn finish<E: From<Error>>(
        &mut self,
        _area: Area,
        _sums: [&mut [u32]; 3],
        _check_active: impl FnMut() -> result::Result<(), E>,
    ) -> result::Result<(), E> {
        unreachable!("this developer never begins an area")
    }
}

/// How to go through a frame. None of it changes a pixel.
#[derive(Clone, Copy, Debug)]
pub struct Cut {
    /// The part of the frame to develop, in the sensor's orientation.
    pub area: Area,
    /// How many of its rows to develop at a time.
    pub band_rows: usize,
    /// Threads to work on, the calling one included. A developer that starts threads of its own does
    /// so while these wait.
    pub threads: usize,
}

impl Cut {
    /// How many bands [`Film::develop`] hands over, unless it is stopped. They are cut from the rows of
    /// the sensor, so a scan that stands upright on its side has them from left to right.
    ///
    /// # Panics
    ///
    /// If there are no rows in a band.
    pub fn bands(&self) -> usize {
        assert!(self.band_rows > 0, "a band needs at least one row");
        self.area.height.div_ceil(self.band_rows)
    }
}

/// A DNG that is known to develop on film.
pub struct Film<S> {
    dng: Dng<S>,
    exposure: LayerExposure,
    optics: Optics,
    look: &'static Treatment,
    /// How the light of the lens falls off, if it does.
    falloff: Option<Falloff>,
    /// How many times as coarse as the stock's the grain is.
    coarseness: f64,
    /// Stops by which the scan is brighter.
    lift: f32,
}

impl<S: Source> Film<S> {
    /// [Opens](Self::open_with_look) a photo in the look of the stock itself, [`Look::Tungsten`].
    pub fn open(source: S, stops: f32) -> Result<Self> {
        Self::open_with_look(source, stops, Look::Tungsten)
    }

    /// [Opens](Self::open_adjusted) a photo in a look as it is. `stops` is the photographer's
    /// exposure compensation.
    pub fn open_with_look(source: S, stops: f32, look: Look) -> Result<Self> {
        Self::open_adjusted(source, stops, look, OWN_BALANCE, 1.0, 0.0)
    }

    /// Opens a photo in a look that the photographer adjusts. Refuses whatever can't be developed.
    ///
    /// - `stops` is exposure compensation. It changes the negative, and with it the grain, the glow
    ///   and how far shadows and highlights stay apart.
    /// - `kelvin` is the colour temperature of the light in which grey looks grey, from 2000 to
    ///   7500. The higher it is, the warmer the photo. 0 stands for that of the look, and
    ///   [`AS_SHOT`] for the white balance in the DNG. That one is refused if its light is too strong
    ///   a colour to pass for white on film. Any balance comes before the filter of the look, which
    ///   still tints the photo, and keeps the exposure close to the look's own.
    /// - `glow` is the strength of halation and mist, from 0 for none to 2 for twice that of the
    ///   look.
    /// - `lift` makes the scan so many stops brighter, from -2 to 2. The negative stays as it is, and
    ///   so do the black and the white of the print.
    pub fn open_adjusted(
        source: S,
        stops: f32,
        look: Look,
        kelvin: u32,
        glow: f32,
        lift: f32,
    ) -> Result<Self> {
        Self::open_with_kit(source, stops, look, kelvin, glow, lift, None)
    }

    /// [Opens](Self::open_adjusted) a photo as a `kit` would have taken it. That crops it, so the scan is
    /// only as large as what the kit sees, and every distance on the film counts from that. The grain is
    /// that of the look's emulsion on the kit's format, whatever format the look has of its own. The lens draws
    /// the same at any `glow`.
    ///
    /// Without a kit it is the whole photo, with the grain of the look.
    pub fn open_with_kit(
        source: S,
        stops: f32,
        look: Look,
        kelvin: u32,
        glow: f32,
        lift: f32,
        kit: Option<Kit>,
    ) -> Result<Self> {
        ensure!(
            matches!(kelvin, OWN_BALANCE | AS_SHOT) || KELVIN.contains(&kelvin),
            "The film can only be balanced for light from {} K to {} K.",
            KELVIN.start(),
            KELVIN.end()
        );
        // Neither range contains NaN.
        ensure!(GLOW.contains(&glow), "The glow can be at most {} times as strong.", GLOW.end());
        ensure!(
            LIFT.contains(&lift),
            "The scan can be at most {} stops brighter or darker.",
            LIFT.end()
        );
        let look = look.treatment();
        let mut dng = Dng::open(source)?;
        if let Some(kit) = &kit {
            kit.crop(&mut dng)?;
        }
        let camera = dng.camera_color()?;
        let asked_for = dng.baseline_exposure + look.finish.extra_stops();
        let balanced = |kelvin| LayerExposure::new(&camera, kelvin, asked_for, stops);
        let own = balanced(look.kelvin)?;
        let exposure = match kelvin {
            OWN_BALANCE => own,
            AS_SHOT => {
                LayerExposure::as_shot(&camera, dng.neutral, asked_for, stops)?.matched_to(&own)
            }
            _ => balanced(kelvin)?.matched_to(&own),
        };
        let exposure = exposure.through(&look.filter);
        let Area { width, height, .. } = dng.crop;
        let mut optics = Optics::new(width, height, look, f64::from(glow))?;
        let mut falloff = None;
        if let Some(kit) = &kit
            && let Some(lens) = Lens::new(kit.optic, width, height)?
        {
            optics = optics.behind(lens.veils);
            falloff = lens.falloff;
        }
        let coarseness = look.coarseness_on(kit.map(|kit| kit.body));
        Ok(Self { dng, exposure, optics, look, falloff, coarseness, lift })
    }

    /// The whole frame, in the sensor's orientation. It is the DNG's default crop,
    /// or what the kit sees of that.
    pub fn frame(&self) -> Area {
        Area { left: 0, top: 0, ..self.dng.crop }
    }

    /// The part of the frame that a region of the whole upright scan shows, to be developed on its own.
    /// Its scan is that region, pixel for pixel. Refuses a region that is empty or leaves the scan.
    pub fn sensor_area(&self, region: Area) -> Result<Area> {
        self.upright(self.frame()).sensor_area(region)
    }

    /// The crystals of this photo on `stock`, to be handed to a [`Developer`](crate::grain::Developer).
    /// They are coarser in a look or on a format that asks for it. The same look, kit and seed always give
    /// the same ones.
    /// Refuses whatever [`check_grain`](Self::check_grain) does.
    pub fn grain(&self, stock: &Stock, seed: u64) -> Result<Grain> {
        self.check_grain()?;
        let Area { width, height, .. } = self.dng.crop;
        // The reader refuses frames too large for this.
        Grain::new(&stock.coarser(self.coarseness), seed, width as u32, height as u32)
    }

    /// The soft grain of this photo on `stock`, as coarse as its [crystals](Self::grain) would be. The same
    /// look, kit and seed always give the same one. Refuses the same photos.
    pub fn clouds(&self, stock: &Stock, seed: u64) -> Result<Clouds> {
        self.check_grain()?;
        let Area { width, height, .. } = self.dng.crop;
        Clouds::new(stock, self.coarseness, seed, width as u32, height as u32)
    }

    /// Refuses photos too tiny for [`grain`](Self::grain), before anyone goes looking for a seed.
    pub fn check_grain(&self) -> Result<()> {
        let Area { width, height, .. } = self.dng.crop;
        ensure!(
            width.max(height) >= MIN_GRAIN_SIDE,
            "The photo is {width}x{height}. Film grain needs {MIN_GRAIN_SIDE} pixels on the long side."
        );
        Ok(())
    }

    /// The width and height of the upright scan of `area`.
    pub fn size(&self, area: Area) -> (usize, usize) {
        self.upright(area).size()
    }

    fn upright(&self, area: Area) -> Upright {
        Upright::new(self.dng.orientation, area.width, area.height)
    }

    /// Develops an area of the frame in bands and hands each to `place`, as part of an upright scan
    /// of that area. Returns what was made up about the lamps in it.
    ///
    /// The same `print` serves every look and every lift of the scan. It says which stock to print,
    /// and a look can bring papers of its own.
    ///
    /// If `place` or `check_active` fails, no further rows are developed. The film can be developed
    /// again, but not with a developer that had [begun](Develop::begin) a band.
    ///
    /// # Panics
    ///
    /// If the area is empty or leaves the frame, there are no rows in a band or no threads, or the
    /// developer was made for another frame.
    pub fn develop<E: From<Error>>(
        &mut self,
        cut: &Cut,
        developer: &mut impl Develop,
        print: &Print,
        mut check_active: impl FnMut() -> result::Result<(), E>,
        mut place: impl FnMut(Band) -> result::Result<(), E>,
    ) -> result::Result<LampRecord, E> {
        let &Cut { area, band_rows, threads } = cut;
        let frame = self.frame();
        assert!(area.width > 0 && area.height > 0, "{area:?} is empty");
        let fits = |start: usize, size: usize, whole: usize| {
            start.checked_add(size).is_some_and(|end| end <= whole)
        };
        assert!(
            fits(area.left, area.width, frame.width) && fits(area.top, area.height, frame.height),
            "{area:?} leaves the frame"
        );
        assert!(band_rows > 0 && threads > 0, "nothing to develop with: {cut:?}");

        let band_rows = band_rows.min(area.height);
        let upright = self.upright(area);
        let Self { dng, exposure, optics, look, falloff, lift, .. } = self;
        let finished = print.finished(&look.finish, *lift)?;
        let print = finished.as_ref().unwrap_or(print);
        let mut workers = Vec::new();
        workers.try_reserve_exact(threads).map_err(Error::from)?;
        for _ in 0..threads {
            let demosaicker = Demosaicker::new(dng)?;
            workers.push(Worker { demosaicker, scratch: Scratch::new(optics)? });
        }

        // More would not reach any further, and could overflow.
        let margin = developer.margin(frame).min(frame.width.max(frame.height));
        let with_margin = |area: Area| {
            let (left, top) = (area.left.saturating_sub(margin), area.top.saturating_sub(margin));
            let right = (area.left + area.width + margin).min(frame.width);
            let bottom = (area.top + area.height + margin).min(frame.height);
            Area { left, top, width: right - left, height: bottom - top }
        };
        let held = with_margin(area);
        let step = (band_rows + 2 * margin).min(held.height);
        let mut spread = Spread::new(optics, &(held.top..held.top + held.height), step, area)?;
        let mut mosaic = Mosaic::new(dng)?;
        let codes = || Run::<u16>::new(held.width, step);
        let mut codes = [codes()?, codes()?, codes()?];

        let count = area.width * band_rows;
        let mut sums = [zeroed(count)?, zeroed(count)?, zeroed(count)?];
        let mut lines = zeroed(count)?;
        let mut pixels = zeroed(count)?;
        // Prints the sums of a band and hands it over.
        let mut deliver = |sums: &[Vec<u32>; 3], band: Area, workers: &mut [Worker]| {
            let count = area.width * band.height;
            let by_row = |layer: usize| sums[layer][..count].chunks(area.width);
            let printed = lines[..count].chunks_mut(area.width);
            let printed = printed.zip(by_row(0).zip(by_row(1)).zip(by_row(2)));
            share(workers, printed, |_, (line, ((red, green), blue))| {
                print.row([red, green, blue], line);
            });
            for (row, line) in lines[..count].chunks(area.width).enumerate() {
                upright.place(line, row, band.height, &mut pixels[..count]);
            }
            place(upright.band(band.top - area.top, band.height, &pixels[..count]))
        };
        // The band that the developer works on while the next one is exposed.
        let mut begun: Option<Area> = None;
        for first in (0..area.height).step_by(band_rows) {
            let rows = band_rows.min(area.height - first);
            let band = Area { top: area.top + first, height: rows, ..area };
            let window = with_margin(band);
            let window_rows = window.top..window.top + window.height;
            check_active()?;
            while let Some(rows) = spread.advance(&window_rows) {
                let stored = mosaic.read(&rows, &mut check_active)?;
                spread.expose(rows, &mut workers, |worker, y, light, missing| {
                    let colors = worker.demosaicker.colors(&stored, y);
                    match &falloff {
                        None => exposure.row(colors, light, missing),
                        Some(falloff) => {
                            exposure.row_behind(colors, light, missing, falloff.row(y, 0));
                        }
                    }
                });
            }
            spread.glow(&window_rows, &mut workers, |worker| &mut worker.scratch);
            let fresh = codes
                .each_mut()
                .map(|codes| codes.move_to(window_rows.start as isize..window_rows.end as isize));
            // Every layer holds the same rows.
            let [(from, red), (_, green), (_, blue)] = fresh;
            let [red, green, blue] = [red, green, blue].map(|rows| rows.chunks_mut(held.width));
            let fresh = red.zip(green).zip(blue).enumerate();
            share(&mut workers, fresh, |worker, (at, ((red, green), blue))| {
                let y = from as usize + at;
                spread.codes(y, held.left, &mut worker.scratch, [red, green, blue]);
            });

            let latent = Latent { area: window, codes: codes.each_ref().map(Run::all) };
            if developer.begin(&latent, band, &mut check_active)? {
                if let Some(earlier) = begun.replace(band) {
                    developer.finish(earlier, room_for(&mut sums, earlier), &mut check_active)?;
                    deliver(&sums, earlier, &mut workers)?;
                }
            } else {
                assert!(begun.is_none(), "the developer has to begin all bands or none");
                developer.develop(&latent, band, room_for(&mut sums, band), &mut check_active)?;
                deliver(&sums, band, &mut workers)?;
            }
        }
        if let Some(last) = begun {
            developer.finish(last, room_for(&mut sums, last), &mut check_active)?;
            deliver(&sums, last, &mut workers)?;
        }
        Ok(spread.lamps())
    }
}

/// One sum in each layer for every pixel of `area`.
fn room_for(sums: &mut [Vec<u32>; 3], area: Area) -> [&mut [u32]; 3] {
    sums.each_mut().map(|sums| &mut sums[..area.width * area.height])
}

/// Memory of one thread.
struct Worker {
    demosaicker: Demosaicker,
    scratch: Scratch,
}
