//! Bilinear interpolation of a Bayer mosaic, holding three rows at a time.

use std::result;

use crate::dng::{BLUE, GREEN, RED};
use crate::error::{Result, zeroed};

/// One row of full colour, by channel.
pub type Colors = [Vec<f32>; 3];

pub struct Demosaic {
    width: usize,
    height: usize,
    pattern: [usize; 4],
    /// Row `y` is held in slot `y % 3`, with one reflected sample on either side.
    window: [Vec<f32>; 3],
    held: [Option<usize>; 3],
}

impl Demosaic {
    /// `pattern` is a Bayer pattern that starts at the top left corner of a mosaic of `width` x
    /// `height`, which is at least 2 x 2.
    pub fn new(width: usize, height: usize, pattern: [usize; 4]) -> Result<Self> {
        let padded = width + 2;
        let window = [zeroed(padded)?, zeroed(padded)?, zeroed(padded)?];
        Ok(Self { width, height, pattern, window, held: [None; 3] })
    }

    /// Fills `colors` with row `y`, starting at mosaic column `left`. Mosaic rows come from `read`.
    /// Asking for ascending rows reads each row once.
    pub fn row<E>(
        &mut self,
        y: usize,
        left: usize,
        colors: &mut Colors,
        mut read: impl FnMut(usize, &mut [f32]) -> result::Result<(), E>,
    ) -> result::Result<(), E> {
        let last = self.height - 1;
        for needed in y.saturating_sub(1)..=last.min(y + 1) {
            self.load(needed, &mut read)?;
        }
        // Reflecting about the border keeps the parity, and so the colour, of the missing
        // neighbour.
        let above = if y == 0 { 1 } else { y - 1 };
        let below = if y == last { y - 1 } else { y + 1 };

        let [red, green, blue] = colors;
        let count = green.len();
        // One sample further on both sides, so `x + 1` is the site itself.
        let held = |row: usize| &self.window[row % 3][left..][..count + 2];
        let (above, here, below) = (held(above), held(y), held(below));

        let cell = &self.pattern[(y & 1) * 2..][..2];
        // Which of the other two channels this row holds, and which the rows above and below.
        let (along, across) = if cell.contains(&RED) { (red, blue) } else { (blue, red) };
        debug_assert!(cell.contains(&GREEN) && (cell.contains(&RED) || cell.contains(&BLUE)));
        let greens = if cell[left & 1] == GREEN { 0 } else { 1 };
        for x in 0..count {
            let beside = here[x] + here[x + 2];
            if x & 1 == greens {
                green[x] = here[x + 1];
                along[x] = beside * 0.5;
                across[x] = (above[x + 1] + below[x + 1]) * 0.5;
            } else {
                along[x] = here[x + 1];
                green[x] = (beside + above[x + 1] + below[x + 1]) * 0.25;
                across[x] = (above[x] + above[x + 2] + below[x] + below[x + 2]) * 0.25;
            }
        }
        Ok(())
    }

    fn load<E>(
        &mut self,
        y: usize,
        read: &mut impl FnMut(usize, &mut [f32]) -> result::Result<(), E>,
    ) -> result::Result<(), E> {
        let slot = y % 3;
        if self.held[slot] == Some(y) {
            return Ok(());
        }
        let row = &mut self.window[slot];
        read(y, &mut row[1..=self.width])?;
        row[0] = row[2];
        row[self.width + 1] = row[self.width - 1];
        self.held[slot] = Some(y);
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::convert::Infallible;

    const PHASES: [[usize; 4]; 4] = [[0, 1, 1, 2], [1, 0, 2, 1], [1, 2, 0, 1], [2, 1, 1, 0]];

    /// A full colour scene seen through the filter array of a sensor.
    struct Sensor<F> {
        demosaic: Demosaic,
        pattern: [usize; 4],
        scene: F,
    }

    impl<F: Fn(usize, usize, usize) -> f32> Sensor<F> {
        fn new(width: usize, height: usize, pattern: [usize; 4], scene: F) -> Self {
            Self { demosaic: Demosaic::new(width, height, pattern).unwrap(), pattern, scene }
        }

        fn row(&mut self, y: usize, left: usize, count: usize) -> Colors {
            let mut colors = [vec![0.0; count], vec![0.0; count], vec![0.0; count]];
            let read = |y: usize, row: &mut [f32]| {
                for (x, light) in row.iter_mut().enumerate() {
                    *light = (self.scene)(self.pattern[y % 2 * 2 + x % 2], x, y);
                }
                Ok::<_, Infallible>(())
            };
            self.demosaic.row(y, left, &mut colors, read).unwrap();
            colors
        }
    }

    #[test]
    fn recovers_colour_gradients_in_every_phase() {
        let scene = |channel, x: usize, y: usize| {
            let (x, y) = (x as f32, y as f32);
            match channel {
                0 => 0.1 + 0.02 * x + 0.01 * y,
                1 => 0.5 - 0.01 * x + 0.03 * y,
                _ => 0.9 - 0.03 * x - 0.02 * y,
            }
        };
        for (pattern, left) in PHASES.iter().flat_map(|&pattern| [(pattern, 1), (pattern, 2)]) {
            let mut sensor = Sensor::new(10, 8, pattern, scene);
            for y in 1..=6 {
                for (channel, values) in sensor.row(y, left, 7).iter().enumerate() {
                    for (x, value) in values.iter().enumerate() {
                        let expected = scene(channel, left + x, y);
                        assert!((value - expected).abs() < 1e-5, "{pattern:?} {channel} {x} {y}");
                    }
                }
            }
        }
    }

    #[test]
    fn keeps_colours_apart_up_to_the_mosaic_border() {
        for pattern in PHASES {
            for (width, height) in [(2, 2), (5, 7)] {
                let flat = |channel, _, _| 0.25 * (channel + 1) as f32;
                let mut sensor = Sensor::new(width, height, pattern, flat);
                for y in 0..height {
                    let expected = [0.25, 0.5, 0.75].map(|value| vec![value; width]);
                    assert_eq!(sensor.row(y, 0, width), expected, "{pattern:?} row {y}");
                }
            }
        }
    }

    #[test]
    fn reads_each_row_once_in_order() {
        let mut reads = Vec::new();
        let mut demosaic = Demosaic::new(4, 9, PHASES[0]).unwrap();
        let mut colors = [vec![0.0; 4], vec![0.0; 4], vec![0.0; 4]];
        for y in 0..9 {
            let read = |y, _: &mut [f32]| {
                reads.push(y);
                Ok::<_, Infallible>(())
            };
            demosaic.row(y, 0, &mut colors, read).unwrap();
        }
        assert_eq!(reads, (0..9).collect::<Vec<_>>());
    }
}
