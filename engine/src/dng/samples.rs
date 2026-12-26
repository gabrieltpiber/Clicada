//! What the stored samples of a mosaic mean.

use super::gain_map::GainMap;
use super::strips::SAMPLE_BYTES;
use super::tiff::ByteOrder;
use crate::error::{Result, zeroed};

/// Turns stored rows into light. It needs nothing else of the file, so several threads can share it.
pub struct Samples {
    pub(super) order: ByteOrder,
    /// The black level of each site in a 2 x 2 cell, row by row.
    pub(super) black: [f32; 4],
    pub(super) scale: f32,
    pub(super) gain_maps: Vec<GainMap>,
}

impl Samples {
    /// Working memory for [`light`](Self::light), one for each thread.
    pub fn scratch(&self) -> Result<Vec<f32>> {
        zeroed(self.gain_maps.iter().map(GainMap::line).max().unwrap_or(0))
    }

    /// Fills `row` with the light that row `y` of the active area has in its `stored` bytes. See
    /// [`Dng::read_row`](super::Dng::read_row).
    pub fn light(&self, y: usize, stored: &[u8], scratch: &mut [f32], row: &mut [f32]) {
        let black = &self.black[(y & 1) * 2..][..2];
        let (samples, _) = stored.as_chunks::<SAMPLE_BYTES>();
        for (x, (light, sample)) in row.iter_mut().zip(samples).enumerate() {
            let sample = f32::from(self.order.u16(sample));
            *light = ((sample - black[x & 1]) * self.scale).min(1.0);
        }
        for map in &self.gain_maps {
            map.apply(y, scratch, row);
        }
    }
}
