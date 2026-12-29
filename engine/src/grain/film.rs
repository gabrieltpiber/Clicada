//! Where pixels, samples and crystals sit on the virtual film.
//!
//! Three grids share the frame's top left corner, all in integers:
//!
//! - **Film units** of 1/2048 µm hold crystal positions. A crystal cell is 32 µm, 2^16 units.
//! - **Samples**, 16 x 16 in each pixel, are the points where dye is tested.
//! - **Phases** divide the spacing of samples by [`PHASES`]. A crystal's centre is rounded down to
//!   one before it is drawn, a shift of at most 18 nm at 4000 pixels.
//!
//! Every coordinate fits its type because a frame has at most [`MAX_SIDE`] pixels a side.

use crate::dng::MAX_SIDE;

/// Long side of the virtual film in micrometres.
pub const FILM_LENGTH: u32 = 36_000;
/// How many times as long as a Super 16 frame that is. The frame is 12.52 mm long, so enlarging it to
/// the same picture makes its grain that much coarser.
pub const SUPER16_COARSENESS: f64 = FILM_LENGTH as f64 / 12_520.0;
/// The same for half a frame of 35 mm film, whose long side is the 24 mm across the film.
pub const HALF_FRAME_COARSENESS: f64 = FILM_LENGTH as f64 / 24_000.0;
/// Medium format is 56 mm long, which would come to 0.64. That would take more crystals than a cell can
/// [count](super::tables::Counts::new), and three times as long as 35 mm film. This is about as fine as
/// they go, and still clearly finer than there.
pub const MEDIUM_COARSENESS: f64 = 0.8;
/// The most that a look and a camera body come to: an emulsion whose grain has grown by half, on Super 16. A
/// test in `film/look.rs` makes sure of that.
#[cfg(test)]
pub const COARSEST: f64 = 1.5 * SUPER16_COARSENESS;
/// Film units in a micrometre.
pub const UNITS_PER_UM: f64 = 2048.0;
/// Side of a crystal cell in micrometres.
pub const CELL: f64 = 32.0;
/// Samples along each side of a pixel.
pub const SAMPLES: u32 = 16;
pub const PHASES: u32 = 32;
/// Phases along each side of a pixel.
pub const PIXEL_PHASES: u32 = SAMPLES * PHASES;

/// Phases per film unit, with 32 fractional bits.
#[derive(Clone, Copy)]
pub struct Scale(u32);

impl Scale {
    /// For a frame whose long side is `pixels`.
    pub fn new(pixels: u32) -> Self {
        assert!((1..=MAX_SIDE).contains(&pixels), "no film for a side of {pixels} pixels");
        let phases = u64::from(pixels * PIXEL_PHASES);
        Self(((phases << 32) / (u64::from(FILM_LENGTH) * UNITS_PER_UM as u64)) as u32)
    }

    /// Phases per film unit, with 32 fractional bits.
    pub fn fixed(self) -> u32 {
        self.0
    }

    pub fn phases_per_unit(self) -> f64 {
        f64::from(self.0) / 4_294_967_296.0
    }

    /// The most pixels a cell can touch along one side.
    pub fn cell_pixels(self) -> u32 {
        (self.cell_edge(1) >> 32) as u32 / PIXEL_PHASES + 2
    }

    /// The phase, with 32 fractional bits, at the near edge of a cell.
    pub fn cell_edge(self, cell: i32) -> i64 {
        (i64::from(cell) << 16) * i64::from(self.0)
    }

    /// The cell that holds a phase.
    pub fn cell_at(self, phase: i64) -> i32 {
        (phase << 32).div_euclid(i64::from(self.0) << 16) as i32
    }

    /// The phase, with 32 fractional bits, of a crystal `units` into a cell that starts at `edge`.
    #[inline(always)]
    pub fn place(self, edge: i64, units: u32) -> i64 {
        edge + (u64::from(units) * u64::from(self.0)) as i64
    }
}

/// A rectangle of whole pixels, in frame coordinates.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Region {
    pub x: u32,
    pub y: u32,
    pub width: u32,
    pub height: u32,
}

impl Region {
    pub fn pixels(&self) -> usize {
        self.width as usize * self.height as usize
    }

    pub(super) fn contains(&self, other: &Self) -> bool {
        let within = |start: u32, size: u32, inner: u32, inner_size: u32| {
            start <= inner
                && u64::from(inner) + u64::from(inner_size) <= u64::from(start) + u64::from(size)
        };
        within(self.x, self.width, other.x, other.width)
            && within(self.y, self.height, other.y, other.height)
    }
}
