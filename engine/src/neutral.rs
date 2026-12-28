//! Develops a DNG into a plain upright sRGB scan of its default crop.

mod color;
mod light;

use std::result;

use crate::dng::{Area, Dng, Source};
use crate::error::{Error, Result, zeroed};
use crate::film::lens::Lens;
use crate::kit::Kit;
use crate::upright::Upright;
pub use crate::upright::{Band, Pixel};
use color::NeutralColor;
use light::Light;

const BAND_ROWS: usize = 32;

/// A DNG that is known to develop.
pub struct Neutral<S> {
    dng: Dng<S>,
    color: NeutralColor,
    upright: Upright,
    lens: Option<Lens>,
}

impl<S: Source> Neutral<S> {
    /// Refuses whatever can't be developed, down to colour that only fails once it is set up.
    pub fn open(source: S) -> Result<Self> {
        Self::open_with_kit(source, None)
    }

    /// [Opens](Self::open) a photo as a `kit` would have taken it: cropped to what that sees, and drawn by
    /// its lens. There is no film in it, so the format changes nothing else.
    pub fn open_with_kit(source: S, kit: Option<Kit>) -> Result<Self> {
        let mut dng = Dng::open(source)?;
        if let Some(kit) = &kit {
            kit.crop(&mut dng)?;
        }
        let color = NeutralColor::new(dng.neutral, dng.forward_matrix, dng.baseline_exposure)?;
        let Area { width, height, .. } = dng.crop;
        let upright = Upright::new(dng.orientation, width, height);
        let lens = kit.map_or(Ok(None), |kit| Lens::new(kit.optic, width, height))?;
        Ok(Self { dng, color, upright, lens })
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
        let Self { dng, color, upright, lens } = self;
        let area = upright.sensor_area(region)?;
        let Area { top, width, height, .. } = area;
        let upright = Upright::new(dng.orientation, width, height);
        let step = BAND_ROWS.min(height);
        let mut source = Light::new(dng, color, lens.as_ref(), area, step)?;
        let mut light = zeroed(width * 3)?;
        let mut line = zeroed(width)?;
        let mut band = zeroed(width * step)?;
        for first in (0..height).step_by(BAND_ROWS) {
            let rows = BAND_ROWS.min(height - first);
            let pixels = &mut band[..width * rows];
            source.advance(&(top + first..top + first + rows))?;
            for row in 0..rows {
                source.row(top + first + row, &mut light)?;
                color.encode(&light, &mut line);
                upright.place(&line, row, rows, pixels);
            }
            place(upright.band(first, rows, pixels))?;
        }
        Ok(())
    }
}
