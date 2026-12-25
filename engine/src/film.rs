//! Develops a DNG into an upright sRGB scan of a negative, in one of several [`Look`]s.
//!
//! Light goes through these stages, numbered as in the design:
//!
//! 1. The [`Dng`] reader linearises the mosaic and applies its gain maps. (1, 2)
//! 2. The demosaic interpolates it. Noise reduction is still missing before this. (3, 4)
//! 3. [`exposure`] turns camera colour into the light each layer takes. (5, 6)
//! 4. [`spread`] carries light from place to place: lamps, scatter, halation and mist. (7)
//! 5. [`latent`] writes the result down in codes. (8)
//! 6. A [`Develop`]er turns the codes into dye: the [grain](crate::grain) kernel, or [`Average`]
//!    to do without grain. (9)
//! 7. [`Print`] scans the dye. (10)
//!
//! A look balances and filters the light in [`exposure`], says how light glows in [`spread`] and how
//! coarse the [grain](Film::grain) is, and brings its own papers to the [`Print`]. Everything else is
//! the same for all of them.
//!
//! Only a window of rows is held at a time. Every pixel depends on the photo and the settings
//! alone, never on how the frame was divided to get there.

mod average;
mod exposure;
mod grain;
mod halation;
mod lamps;
mod latent;
mod look;
mod print;
mod rows;
mod scatter;
mod spread;
mod workers;

use std::ops::RangeInclusive;
use std::result;

pub use average::Average;
pub use lamps::LampRecord;
pub use latent::Latent;
pub use look::Look;
pub use print::Print;

use crate::demosaic::{Colors, Demosaic};
use crate::dng::{Area, Dng, Source};
use crate::error::{Error, Result, ensure, zeroed};
pub use crate::grain::CLEAR;
use crate::grain::Grain;
use crate::stock::Stock;
use crate::upright::Upright;
pub use crate::upright::{Band, Pixel};
use exposure::LayerExposure;
use look::Treatment;
use rows::Run;
use spread::{Optics, Scratch, Spread};
use workers::share;

/// No sample counts as further below black than this, where white is 1. A sensor reads zero about
/// 0.07 under its black level, and its lens takes a few times that at most. The gain maps of a damaged
/// file can multiply noise by anything, and interpolation would turn the pixels around such a sample
/// black, white or any colour.
const DARKEST: f32 = -0.5;

/// The least pixels on the long side of a photo with grain. The film is always 36 mm long, so the
/// fewer pixels, the more crystals in each. A tiny photo would take minutes between two checks for
/// cancellation.
const MIN_GRAIN_SIDE: usize = 1000;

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
        Self::open_adjusted(source, stops, look, 0, 1.0, 0.0)
    }

    /// Opens a photo in a look that the photographer adjusts. Refuses whatever can't be developed.
    ///
    /// - `stops` is exposure compensation. It changes the negative, and with it the grain, the glow
    ///   and how far shadows and highlights stay apart.
    /// - `kelvin` is the colour temperature of the light in which grey looks grey, from 2000 to
    ///   7500, or 0 for that of the look. The higher it is, the warmer the photo.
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
        ensure!(
            kelvin == 0 || KELVIN.contains(&kelvin),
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
        let dng = Dng::open(source)?;
        let camera = dng.camera_color()?;
        let asked_for = dng.baseline_exposure + look.finish.extra_stops();
        let balanced = |kelvin| LayerExposure::new(&camera, kelvin, asked_for, stops);
        let mut exposure = balanced(look.kelvin)?;
        if kelvin != 0 {
            exposure = balanced(kelvin)?.matched_to(&exposure);
        }
        let exposure = exposure.through(&look.filter);
        let optics = Optics::new(dng.crop.width, dng.crop.height, look, f64::from(glow))?;
        Ok(Self { dng, exposure, optics, look, lift })
    }

    /// The whole frame, in the sensor's orientation. It is the DNG's default crop.
    pub fn frame(&self) -> Area {
        Area { left: 0, top: 0, ..self.dng.crop }
    }

    /// The part of the frame that a region of the whole upright scan shows, to be developed on its own.
    /// Its scan is that region, pixel for pixel. Refuses a region that is empty or leaves the scan.
    pub fn sensor_area(&self, region: Area) -> Result<Area> {
        self.upright(self.frame()).sensor_area(region)
    }

    /// The crystals of this photo on `stock`, to be handed to a [`Developer`](crate::grain::Developer).
    /// They are coarser in a look that asks for it. The same look and seed always give the same ones.
    /// Refuses whatever [`check_grain`](Self::check_grain) does.
    pub fn grain(&self, stock: &Stock, seed: u64) -> Result<Grain> {
        self.check_grain()?;
        let Area { width, height, .. } = self.dng.crop;
        // The reader refuses frames too large for this.
        Grain::new(&stock.coarser(self.look.coarseness), seed, width as u32, height as u32)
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
    /// again.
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
        let Self { dng, exposure, optics, look, lift } = self;
        let finished = print.finished(&look.finish, *lift)?;
        let print = finished.as_ref().unwrap_or(print);
        let mut workers = Vec::new();
        workers.try_reserve_exact(threads).map_err(Error::from)?;
        for _ in 0..threads {
            workers.push(Scratch::new(optics)?);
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
        let crop = dng.crop;
        let mut demosaic = Demosaic::new(dng.width, dng.height, dng.pattern)?;
        let mut colors: Colors = [zeroed(crop.width)?, zeroed(crop.width)?, zeroed(crop.width)?];
        let codes = || Run::<u16>::new(held.width, step);
        let mut codes = [codes()?, codes()?, codes()?];

        let count = area.width * band_rows;
        let mut sums = [zeroed(count)?, zeroed(count)?, zeroed(count)?];
        let mut lines = zeroed(count)?;
        let mut pixels = zeroed(count)?;
        for first in (0..area.height).step_by(band_rows) {
            let rows = band_rows.min(area.height - first);
            let band = Area { top: area.top + first, height: rows, ..area };
            let window = with_margin(band);
            let window_rows = window.top..window.top + window.height;
            check_active()?;
            spread.prepare(&window_rows, &mut workers, |y, light, missing| {
                check_active()?;
                let read = |y, row: &mut [f32]| {
                    dng.read_row(y, row)?;
                    row.iter_mut().for_each(|light| *light = light.max(DARKEST));
                    Ok(())
                };
                demosaic.row(crop.top + y, crop.left, &mut colors, read)?;
                exposure.row(&colors, light, missing);
                Ok::<_, E>(())
            })?;
            let fresh = codes
                .each_mut()
                .map(|codes| codes.move_to(window_rows.start as isize..window_rows.end as isize));
            // Every layer holds the same rows.
            let [(from, red), (_, green), (_, blue)] = fresh;
            let [red, green, blue] = [red, green, blue].map(|rows| rows.chunks_mut(held.width));
            let fresh = red.zip(green).zip(blue).enumerate();
            share(&mut workers, fresh, |scratch, (at, ((red, green), blue))| {
                spread.codes(from as usize + at, held.left, scratch, [red, green, blue]);
            });

            let latent = Latent { area: window, codes: codes.each_ref().map(Run::all) };
            let count = area.width * rows;
            let band_sums = sums.each_mut().map(|sums: &mut Vec<u32>| &mut sums[..count]);
            developer.develop(&latent, band, band_sums, &mut check_active)?;

            let by_row = |layer: usize| sums[layer][..count].chunks(area.width);
            let printed = lines[..count].chunks_mut(area.width);
            let printed = printed.zip(by_row(0).zip(by_row(1)).zip(by_row(2)));
            share(&mut workers, printed, |_, (line, ((red, green), blue))| {
                print.row([red, green, blue], line);
            });
            for (row, line) in lines[..count].chunks(area.width).enumerate() {
                upright.place(line, row, rows, &mut pixels[..count]);
            }
            place(upright.band(first, rows, &pixels[..count]))?;
        }
        Ok(spread.lamps())
    }
}
