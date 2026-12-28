//! Reads the mosaic a run of rows at a time, for several threads to turn into colour.

use std::convert::Infallible;
use std::ops::Range;
use std::result;

use super::rows::{BATCH, Run};
use crate::demosaic::{Colors, Demosaic};
use crate::dng::{Area, Dng, Samples, Source};
use crate::error::{Error, Result, zeroed};

/// No sample counts as further below black than this, where white is 1. A sensor reads zero about
/// 0.07 under its black level, and its lens takes a few times that at most. The gain maps of a damaged
/// file can multiply noise by anything, and interpolation would turn the pixels around such a sample
/// black, white or any colour.
const DARKEST: f32 = -0.5;

/// The rows of the mosaic as the file stores them.
pub struct Mosaic<'a, S> {
    dng: &'a Dng<S>,
    stored: Run<u8>,
}

impl<'a, S: Source> Mosaic<'a, S> {
    pub fn new(dng: &'a Dng<S>) -> Result<Self> {
        // Colour is interpolated from the rows above and below as well.
        Ok(Self { dng, stored: Run::new(dng.stored_width(), BATCH + 2)? })
    }

    /// Reads all it takes to see `rows` of the frame in colour, up to a [`BATCH`] of them. Successive
    /// runs of rows move down. Runs `check_active` before each row it reads.
    pub fn read<E: From<Error>>(
        &mut self,
        rows: &Range<usize>,
        mut check_active: impl FnMut() -> result::Result<(), E>,
    ) -> result::Result<Stored<'_>, E> {
        let Self { dng, stored } = self;
        let [start, end] = [rows.start, rows.end].map(|y| dng.crop.top + y);
        let held = start.saturating_sub(1) as isize..dng.height.min(end + 1) as isize;
        let (first, fresh) = stored.move_to(held);
        for (y, row) in (first as usize..).zip(fresh.chunks_mut(dng.stored_width())) {
            check_active()?;
            dng.read_stored(y, row)?;
        }
        Ok(Stored { rows: stored, samples: dng.samples(), crop: dng.crop })
    }
}

/// Rows of the mosaic for all threads to look at, and what they mean.
pub struct Stored<'a> {
    rows: &'a Run<u8>,
    samples: &'a Samples,
    crop: Area,
}

/// Turns stored rows into colour on one thread.
pub struct Demosaicker {
    demosaic: Demosaic,
    colors: Colors,
    scratch: Vec<f32>,
}

impl Demosaicker {
    pub fn new<S: Source>(dng: &Dng<S>) -> Result<Self> {
        let width = dng.crop.width;
        Ok(Self {
            demosaic: Demosaic::new(dng.width, dng.height, dng.pattern)?,
            colors: [zeroed(width)?, zeroed(width)?, zeroed(width)?],
            scratch: dng.samples().scratch()?,
        })
    }

    /// Row `y` of the frame in colour. Neighbouring rows in order take the least work.
    pub fn colors(&mut self, stored: &Stored, y: usize) -> &Colors {
        let Self { demosaic, colors, scratch } = self;
        let &Stored { rows, samples, crop } = stored;
        let light = |y: usize, row: &mut [f32]| {
            samples.light(y, rows.row(y as isize), scratch, row);
            row.iter_mut().for_each(|light| *light = light.max(DARKEST));
            Ok::<_, Infallible>(())
        };
        let Ok(()) = demosaic.row(crop.top + y, crop.left, colors, light);
        colors
    }
}
