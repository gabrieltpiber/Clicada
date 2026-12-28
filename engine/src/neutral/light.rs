//! The light of a region of the crop, as the lens of a kit draws it.

use std::ops::Range;

use super::color::NeutralColor;
use crate::demosaic::{Colors, Demosaic};
use crate::dng::{Area, Dng, Source};
use crate::error::{Error, Result, zeroed};
use crate::film::lens::{Falloff, Lens, Passage};

/// Reads the balanced light of the crop's rows as the sensor saw it, from one column on.
struct Reader<'a, S> {
    dng: &'a mut Dng<S>,
    color: &'a NeutralColor,
    demosaic: Demosaic,
    left: usize,
    colors: Colors,
}

impl<S: Source> Reader<'_, S> {
    fn row(&mut self, y: usize, light: &mut [f32]) -> Result<()> {
        let Self { dng, color, demosaic, left, colors } = self;
        let Area { left: crop_left, top: crop_top, .. } = dng.crop;
        demosaic.row(crop_top + y, crop_left + *left, colors, |y, row| {
            dng.read_row(y, row)?;
            row.iter_mut().for_each(|light| *light = light.max(0.0));
            Ok::<_, Error>(())
        })?;
        color.light(colors, light);
        Ok(())
    }
}

/// What becomes of the light on its way to the region.
enum Path<'a> {
    /// It stays in its column, so the region is all there is to read. A lens can take some of it away.
    Direct(Option<&'a Falloff>),
    /// It strays into the region from beside it, so whole rows are read.
    BehindLens(Passage<'a>),
}

/// The rows of light in a region, from the top down.
pub struct Light<'a, S> {
    reader: Reader<'a, S>,
    path: Path<'a>,
    /// The first column of the region.
    left: usize,
}

impl<'a, S: Source> Light<'a, S> {
    /// For an `area` of the crop, at most `step` rows at a time.
    pub fn new(
        dng: &'a mut Dng<S>,
        color: &'a NeutralColor,
        lens: Option<&'a Lens>,
        area: Area,
        step: usize,
    ) -> Result<Self> {
        let Area { left, top, width, height } = area;
        let (path, from, across) = match lens {
            Some(lens) if !lens.veils.is_empty() => {
                let passage = Passage::new(lens, &(top..top + height), step)?;
                (Path::BehindLens(passage), 0, dng.crop.width)
            }
            _ => (Path::Direct(lens.and_then(|lens| lens.falloff.as_ref())), left, width),
        };
        // Sees the whole mosaic, so it only mirrors samples where that ends.
        let demosaic = Demosaic::new(dng.width, dng.height, dng.pattern)?;
        let colors = [zeroed(across)?, zeroed(across)?, zeroed(across)?];
        Ok(Self { reader: Reader { dng, color, demosaic, left: from, colors }, path, left })
    }

    /// Makes `rows` of the crop ready. Successive runs of them move down the region.
    pub fn advance(&mut self, rows: &Range<usize>) -> Result<()> {
        match &mut self.path {
            Path::Direct(_) => Ok(()),
            Path::BehindLens(passage) => {
                passage.advance(rows, |y, light| self.reader.row(y, light))
            }
        }
    }

    /// Fills `light` with the next of the ready rows, `y` of the crop. It takes the red, the green and
    /// then the blue light of the region.
    pub fn row(&mut self, y: usize, light: &mut [f32]) -> Result<()> {
        match &mut self.path {
            Path::Direct(falloff) => {
                self.reader.row(y, light)?;
                if let Some(falloff) = falloff {
                    falloff.dim(y, self.left, light);
                }
            }
            Path::BehindLens(passage) => passage.row(y, self.left, light),
        }
        Ok(())
    }
}
