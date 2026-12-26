//! Reads the Bayer mosaic of an uncompressed 16-bit DNG, such as Camera2's DngCreator writes.

mod color;
mod gain_map;
mod samples;
mod strips;
mod tiff;

use std::iter;

use crate::error::{Result, ensure, refuse, zeroed};
use color::ShotCalibration;
pub(crate) use color::{CameraColor, black_body_xyz};
pub(crate) use samples::Samples;
use strips::{SAMPLE_BYTES, Strips};
pub use tiff::Source;
use tiff::{Directory, Tag, Tiff};

const MAX_BYTES: u64 = 96 << 20;
pub(crate) const MAX_SIDE: u32 = 8192;
const MAX_PIXELS: u32 = 16_000_000;
const MAX_SUB_IFDS: usize = 32;

const COLOR_FILTER_ARRAY: u32 = 32803;

/// The DNG codes for the colours of a mosaic, which also index everything held per channel.
pub const RED: usize = 0;
pub const GREEN: usize = 1;
pub const BLUE: usize = 2;

const BAYER_PATTERNS: [[usize; 4]; 4] = [
    [RED, GREEN, GREEN, BLUE],
    [BLUE, GREEN, GREEN, RED],
    [GREEN, RED, BLUE, GREEN],
    [GREEN, BLUE, RED, GREEN],
];

/// A rectangle of sites.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Area {
    pub left: usize,
    pub top: usize,
    pub width: usize,
    pub height: usize,
}

/// An open DNG.
///
/// Only the active area is exposed, and everything counts from its top left corner. Masked pixels
/// stay out of reach, so interpolating near an edge can't pick them up.
///
/// Opening checks everything rows and colour depend on, and refuses a file that is damaged or needs
/// a correction that isn't implemented. An embedded preview never stands in for the mosaic.
pub struct Dng<S> {
    /// Size of the active area, at least 2 x 2.
    pub width: usize,
    pub height: usize,
    /// The default crop, which lies inside the active area.
    pub crop: Area,
    /// How to turn the stored rows upright, as an EXIF orientation from 1 to 8.
    pub orientation: u32,
    /// Colours of the top left 2 x 2 sites, row by row: one of the four Bayer patterns.
    pub pattern: [usize; 4],
    /// AsShotNeutral: the camera's positive response to a neutral. Divide by it to balance.
    pub neutral: [f32; 3],
    /// From white-balanced camera colour to XYZ relative to D50, row by row. A camera calibrated
    /// for two lights has them blended for the light of this shot.
    pub forward_matrix: [f32; 9],
    /// Exposure compensation the camera asks for, in stops.
    pub baseline_exposure: f32,

    calibration: ShotCalibration,
    tiff: Tiff<S>,
    strips: Strips,
    samples: Samples,
    /// Working memory of [`read_row`](Self::read_row).
    stored_row: Vec<u8>,
    scratch: Vec<f32>,
}

impl<S: Source> Dng<S> {
    pub fn open(source: S) -> Result<Self> {
        ensure!(source.length()? <= MAX_BYTES, "The DNG is larger than {} MiB.", MAX_BYTES >> 20);
        let tiff = Tiff::open(source)?;
        let shot = tiff.directory(tiff.first)?;
        ensure!(shot.contains(Tag::DNGVersion), "This isn't a DNG file.");
        let mosaic = tiff.mosaic(&shot)?;
        mosaic.require_plain_samples()?;

        let width = mosaic.whole(Tag::ImageWidth)?;
        let height = mosaic.whole(Tag::ImageLength)?;
        let sides = 2..=MAX_SIDE;
        ensure!(
            sides.contains(&width) && sides.contains(&height) && width * height <= MAX_PIXELS,
            "The mosaic is {width}x{height}. \
             At most {MAX_SIDE} pixels a side and 16 megapixels are supported."
        );
        let stored = Area { left: 0, top: 0, width: width as usize, height: height as usize };
        let active = mosaic.active_area(stored)?;
        let Area { width, height, .. } = active;
        let strips = Strips::new(&mosaic, tiff.length, stored, active)?;

        let pattern = mosaic.bayer_pattern()?;
        let black = mosaic.black_levels()?;
        let highest_black = black.iter().copied().fold(f32::MIN, f32::max);
        let white = mosaic.whole_or(Tag::WhiteLevel, 0xffff)? as f32;
        ensure!(white > highest_black, "{} isn't above {}.", Tag::WhiteLevel, Tag::BlackLevel);
        let samples = Samples {
            order: tiff.order,
            black,
            scale: 1.0 / (white - highest_black),
            gain_maps: mosaic.gain_maps(width, height)?,
        };
        let crop = mosaic.default_crop(width, height)?;

        let orientation = shot.whole_or(Tag::Orientation, 1)?;
        ensure!((1..=8).contains(&orientation), "{} is out of range.", Tag::Orientation);
        let neutral = shot.as_shot_neutral()?;
        let calibration = shot.shot_calibration(neutral)?;
        Ok(Self {
            width,
            height,
            crop,
            orientation,
            pattern,
            neutral,
            forward_matrix: calibration.forward_matrix(),
            baseline_exposure: shot.baseline_exposure()?,
            calibration,
            strips,
            stored_row: zeroed(width * SAMPLE_BYTES)?,
            scratch: samples.scratch()?,
            samples,
            tiff,
        })
    }

    /// How the camera sees colour under this shot's light, for renders that don't take its white
    /// balance. Refuses a DNG without the ColorMatrix this takes.
    pub(crate) fn camera_color(&self) -> Result<CameraColor> {
        self.calibration.camera_color()
    }

    /// Fills `row` with row `y` as linear light, from black at 0 to white at 1. Light is clipped at
    /// white, but noise below black stays negative. Gain maps are already applied, white balance
    /// isn't.
    ///
    /// # Panics
    ///
    /// If `y` or the length of `row` doesn't match the active area.
    pub fn read_row(&mut self, y: usize, row: &mut [f32]) -> Result<()> {
        assert!(y < self.height && row.len() == self.width, "row {y} doesn't match the area");
        self.tiff.source.read_at(self.strips.position(y), &mut self.stored_row)?;
        self.samples.light(y, &self.stored_row, &mut self.scratch, row);
        Ok(())
    }

    /// Bytes in a stored row of the active area.
    pub(crate) fn stored_width(&self) -> usize {
        self.width * SAMPLE_BYTES
    }

    /// Fills `stored` with the bytes of row `y`, for [`samples`](Self::samples) to turn into light on
    /// any thread.
    pub(crate) fn read_stored(&self, y: usize, stored: &mut [u8]) -> Result<()> {
        assert!(y < self.height && stored.len() == self.stored_width(), "no room for row {y}");
        Ok(self.tiff.source.read_at(self.strips.position(y), stored)?)
    }

    pub(crate) fn samples(&self) -> &Samples {
        &self.samples
    }
}

impl<S: Source> Tiff<S> {
    /// Camera2 keeps the mosaic in the first directory. Other writers put a preview there instead.
    fn mosaic(&self, first: &Directory<S>) -> Result<Directory<'_, S>> {
        let count = first.count(Tag::SubIFDs);
        ensure!(count <= MAX_SUB_IFDS, "The DNG holds too many images.");
        let nested = first.whole_list(Tag::SubIFDs, count)?.unwrap_or_default();
        for offset in iter::once(self.first).chain(nested) {
            let image = self.directory(offset)?;
            if image.whole_or(Tag::NewSubfileType, 0)? == 0
                && image.whole_or(Tag::PhotometricInterpretation, 0)? == COLOR_FILTER_ARRAY
            {
                return Ok(image);
            }
        }
        refuse!("The DNG has no Bayer mosaic. Embedded previews aren't used in its place.")
    }
}

impl<S: Source> Directory<'_, S> {
    fn require_plain_samples(&self) -> Result<()> {
        ensure!(self.whole_or(Tag::Compression, 1)? == 1, "Compressed DNGs aren't supported.");
        ensure!(
            self.whole_or(Tag::BitsPerSample, 1)? == 16
                && self.whole_or(Tag::SampleFormat, 1)? == 1,
            "Only DNGs with 16-bit integer samples are supported."
        );
        ensure!(
            self.whole_or(Tag::SamplesPerPixel, 1)? == 1
                && self.whole_or(Tag::RowInterleaveFactor, 1)? == 1
                && self.whole_or(Tag::ColumnInterleaveFactor, 1)? == 1,
            "Only DNGs with a single plain mosaic are supported."
        );
        for tag in [Tag::LinearizationTable, Tag::BlackLevelDeltaH, Tag::BlackLevelDeltaV] {
            ensure!(!self.contains(tag), "The DNG needs {tag}, which isn't supported.");
        }
        let square = self.numbers(Tag::DefaultScale)?.is_none_or(|[across, down]| across == down);
        ensure!(square, "DNGs without square pixels aren't supported.");
        Ok(())
    }

    /// The part of the `stored` mosaic that saw light. Masked pixels can surround it.
    fn active_area(&self, stored: Area) -> Result<Area> {
        let tag = Tag::ActiveArea;
        let Some(edges) = self.wholes(tag)? else { return Ok(stored) };
        let [top, left, bottom, right] = edges.map(|edge| edge as usize);
        ensure!(bottom <= stored.height && right <= stored.width, "{tag} lies outside the mosaic.");
        ensure!(
            bottom.saturating_sub(top) >= 2 && right.saturating_sub(left) >= 2,
            "{tag} is smaller than 2x2 pixels."
        );
        Ok(Area { left, top, width: right - left, height: bottom - top })
    }

    /// The pattern is stated from the active area's corner, like the black levels.
    fn bayer_pattern(&self) -> Result<[usize; 4]> {
        let colors: [u64; 4] = match self.wholes(Tag::CFARepeatPatternDim)? {
            Some([2, 2]) => self.wholes(Tag::CFAPattern)?.unwrap_or_default(),
            _ => Default::default(),
        };
        let pattern = colors.map(|color| color as usize);
        ensure!(
            BAYER_PATTERNS.contains(&pattern)
                && self.whole_or(Tag::CFALayout, 1)? == 1
                && self.wholes(Tag::CFAPlaneColor)?.is_none_or(|planes| planes == [0, 1, 2]),
            "Only 2x2 red, green and blue Bayer mosaics are supported."
        );
        Ok(pattern)
    }

    fn black_levels(&self) -> Result<[f32; 4]> {
        let repeat = self.wholes(Tag::BlackLevelRepeatDim)?.unwrap_or([1, 1]);
        ensure!(
            repeat.iter().all(|count| (1..=2).contains(count)),
            "Black levels that repeat beyond 2x2 aren't supported."
        );
        let [rows, columns] = repeat.map(|count| count as usize);
        let Some(levels) = self.list(Tag::BlackLevel, rows * columns)? else {
            return Ok([0.0; 4]);
        };
        let level = |site| levels[site / 2 % rows * columns + site % 2 % columns] as f32;
        Ok(std::array::from_fn(level))
    }

    fn default_crop(&self, width: usize, height: usize) -> Result<Area> {
        // The specification allows fractions here, which go to the nearest pixel.
        let nearest = |pair: [f64; 2]| pair.map(f64::round_ties_even);
        let whole = [width as f64, height as f64];
        let origin = self.numbers(Tag::DefaultCropOrigin)?.map_or([0.0; 2], nearest);
        let size = self.numbers(Tag::DefaultCropSize)?.map_or(whole, nearest);
        ensure!(
            (0..2).all(|side| {
                origin[side] >= 0.0 && size[side] >= 1.0 && origin[side] + size[side] <= whole[side]
            }),
            "The default crop lies outside the active area."
        );
        let [left, top] = origin.map(|side| side as usize);
        let [width, height] = size.map(|side| side as usize);
        Ok(Area { left, top, width, height })
    }
}
