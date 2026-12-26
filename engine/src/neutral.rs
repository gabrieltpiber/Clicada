//! Develops a DNG into a plain upright sRGB scan of its default crop.

mod color;

use std::result;

use crate::demosaic::{Colors, Demosaic};
use crate::dng::{Area, Dng, Source};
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

    /// How many bands [`develop_region`](Self::develop_region) hands over, unless it is stopped. Refuses
    /// the same regions.
    pub fn bands(&self, region: Area) -> Result<usize> {
        Ok(self.upright.sensor_area(region)?.height.div_ceil(BAND_ROWS))
    }

    /// Develops the scan in bands of a few rows and hands each to `place`. If `place` fails, no
    /// further rows are developed.
    pub fn develop<E: From<Error>>(
        &mut self,
        place: impl FnMut(Band) -> result::Result<(), E>,
    ) -> result::Result<(), E> {
        let (width, height) = self.size();
        self.develop_region(Area { left: 0, top: 0, width, height }, place)
    }

    /// [Develops](Self::develop) no more than a region of the upright scan, with the same pixels. The
    /// bands lie in the region. Refuses one that is empty or leaves the scan.
    pub fn develop_region<E: From<Error>>(
        &mut self,
        region: Area,
        mut place: impl FnMut(Band) -> result::Result<(), E>,
    ) -> result::Result<(), E> {
        let Self { dng, color, upright } = self;
        let Area { left, top, width, height } = upright.sensor_area(region)?;
        let (left, top) = (dng.crop.left + left, dng.crop.top + top);
        let upright = Upright::new(dng.orientation, width, height);
        // Sees the whole mosaic, so it only mirrors samples where that ends.
        let mut demosaic = Demosaic::new(dng.width, dng.height, dng.pattern)?;
        let mut colors: Colors = [zeroed(width)?, zeroed(width)?, zeroed(width)?];
        let mut line = zeroed(width)?;
        let mut band = zeroed(width * BAND_ROWS.min(height))?;
        for first in (0..height).step_by(BAND_ROWS) {
            let rows = BAND_ROWS.min(height - first);
            let pixels = &mut band[..width * rows];
            for row in 0..rows {
                let y = top + first + row;
                demosaic.row(y, left, &mut colors, |y, row| {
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
