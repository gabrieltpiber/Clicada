//! Where the rows of the active area are in the file.

use super::Area;
use super::tiff::{Directory, Source, Tag};
use crate::error::{Result, ensure, refuse};

pub const SAMPLE_BYTES: usize = 2;
const TIFF_HEADER_BYTES: u64 = 8;

/// The active area of a mosaic of uncompressed 16-bit samples stored in strips, all checked to lie
/// inside the file.
pub struct Strips {
    stored: Area,
    active: Area,
    rows_per_strip: usize,
    offsets: Vec<u64>,
}

impl Strips {
    /// Checks the strips of the `stored` mosaic in a file of `length` bytes.
    pub fn new<S: Source>(
        mosaic: &Directory<S>,
        length: u64,
        stored: Area,
        active: Area,
    ) -> Result<Self> {
        // The specification lets "one strip" be written as the largest 32-bit number.
        let [rows_per_strip] = mosaic.wholes(Tag::RowsPerStrip)?.unwrap_or([u64::MAX]);
        let rows_per_strip = rows_per_strip.min(stored.height as u64) as usize;
        ensure!(rows_per_strip > 0, "{} is out of range.", Tag::RowsPerStrip);
        let count = stored.height.div_ceil(rows_per_strip);
        let Some(offsets) = mosaic.whole_list(Tag::StripOffsets, count)? else {
            refuse!("The DNG has no {}. Tiled DNGs aren't supported.", Tag::StripOffsets);
        };
        let Some(sizes) = mosaic.whole_list(Tag::StripByteCounts, count)? else {
            refuse!("The DNG has no {}.", Tag::StripByteCounts);
        };
        for (strip, (&offset, &size)) in offsets.iter().zip(&sizes).enumerate() {
            let rows = rows_per_strip.min(stored.height - strip * rows_per_strip);
            let needed = (rows * stored.width * SAMPLE_BYTES) as u64;
            ensure!(size >= needed, "Strip {strip} of the DNG is too short for its rows.");
            ensure!(
                offset >= TIFF_HEADER_BYTES && offset + needed <= length,
                "The DNG is incomplete: strip {strip} lies outside the file."
            );
        }
        Ok(Self { stored, active, rows_per_strip, offsets })
    }

    /// Where row `y` of the active area starts in the file.
    pub fn position(&self, y: usize) -> u64 {
        let row = self.active.top + y;
        let samples = row % self.rows_per_strip * self.stored.width + self.active.left;
        self.offsets[row / self.rows_per_strip] + (samples * SAMPLE_BYTES) as u64
    }
}
