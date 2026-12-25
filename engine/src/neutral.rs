//! Develops a DNG into a plain upright sRGB scan of its default crop.

mod color;

use std::result;

use crate::demosaic::{Colors, Demosaic};
use crate::dng::{Dng, Source};
use crate::error::{Error, Result, zeroed};
use crate::upright::Upright;
pub use crate::upright::{Band, Pixel};
use color::NeutralColor;

const BAND_ROWS: usize = 32;

/// A DNG that is known to develop.
pub struct Neutral<S> {
    dng: Dng<S>,
    color: NeutralColor,
    upright: Upright,
}

impl<S: Source> Neutral<S> {
    /// Refuses whatever can't be developed, down to colour that only fails once it is set up.
    pub fn open(source: S) -> Result<Self> {
        let dng = Dng::open(source)?;
        let color = NeutralColor::new(dng.neutral, dng.forward_matrix, dng.baseline_exposure)?;
        let upright = Upright::new(dng.orientation, dng.crop.width, dng.crop.height);
        Ok(Self { dng, color, upright })
    }

    /// The width and height of the upright scan.
    pub fn size(&self) -> (usize, usize) {
        self.upright.size()
    }

    /// Develops the scan in bands of a few rows and hands each to `place`. If `place` fails, no
    /// further rows are developed.
    pub fn develop<E: From<Error>>(
        &mut self,
        mut place: impl FnMut(Band) -> result::Result<(), E>,
    ) -> result::Result<(), E> {
        let Self { dng, color, upright } = self;
        let crop = dng.crop;
        let mut demosaic = Demosaic::new(dng.width, dng.height, dng.pattern)?;
        let mut colors: Colors = [zeroed(crop.width)?, zeroed(crop.width)?, zeroed(crop.width)?];
        let mut line = zeroed(crop.width)?;
        let mut band = zeroed(crop.width * BAND_ROWS.min(crop.height))?;
        for first in (0..crop.height).step_by(BAND_ROWS) {
            let rows = BAND_ROWS.min(crop.height - first);
            let pixels = &mut band[..crop.width * rows];
            for row in 0..rows {
                let y = crop.top + first + row;
                demosaic.row(y, crop.left, &mut colors, |y, row| {
                    dng.read_row(y, row)?;
                    row.iter_mut().for_each(|light| *light = light.max(0.0));
                    Ok(())
                })?;
                color.row(&colors, &mut line);
                upright.place(&line, row, rows, pixels);
            }
            place(upright.band(first, rows, pixels))?;
        }
        Ok(())
    }
}
