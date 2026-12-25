//! The glow of light that crosses the film and comes back from the far side of its base.
//!
//! The glow is wide and smooth, so it is worked out on square cells of a few pixels and drawn
//! smoothly between them. The cells are fixed to the frame's corner, and beyond its border the
//! picture is mirrored pixel by pixel before it is cut into cells. The glow at a pixel is then a
//! fixed sum in a fixed order, whatever part of the frame is asked for.

use std::ops::Range;

use super::rows::{Ring, Run, mirror, mirrored};
use super::workers::share;
use crate::error::{Result, collect, zeroed};

/// The share of the light that reaches the film and ends up in the glow, in all layers together.
const GLOWING: f64 = 0.02;

/// Light turns back completely where it meets the base's far side at more than the critical angle.
/// For a base 130 um thick with a refractive index of 1.48, it returns from here on.
const INNER_RADIUS: f64 = 240.0;

/// How far light gets that crosses the base twice at 45 degrees.
const TWICE_THE_BASE: f64 = 260.0;

/// The glow ends before this, at a few hundredths of its strength along the ring.
const OUTER_RADIUS: f64 = 1000.0;

/// The long side of the frame is at most this many cells. One is then 36 to 72 um wide, or a single
/// pixel if that is wider, and the ring's inner edge is that soft.
const MAX_CELLS: usize = 1000;

/// Points along each side of a cell at which the ring is sampled.
const SAMPLES: u32 = 8;

/// The glow around every point of light, for one size of frame.
pub struct Halation {
    width: usize,
    height: usize,
    /// Side of a cell in pixels.
    cell: usize,
    /// How far the glow reaches, in whole cells.
    reach: usize,
    /// The share of a cell's light that glows in the cell so many down and across from it, as a
    /// quarter of the plane, row by row. Divided by the pixels in a cell.
    weights: Vec<f32>,
    /// For each layer, the glowing share of its light.
    shares: [f32; 3],
    /// Columns of cells, starting [`before`](Self::before) the frame's edge.
    columns: usize,
    /// For each pixel column, the glow's column to its left and how far it is past its middle.
    between: Vec<(usize, f32)>,
}

impl Halation {
    /// `pitch` is the micrometres of film a pixel covers. `glow` says how the glow divides between
    /// the layers. Only its proportions count.
    pub fn new(width: usize, height: usize, pitch: f64, glow: [f64; 3]) -> Result<Self> {
        let cell = width.max(height).div_ceil(MAX_CELLS);
        let side = cell as f64 * pitch;
        // Gathering light in cells and drawing between them can carry it up to three cells further.
        let outer = (OUTER_RADIUS - 3.0 * side).max(0.0);
        let reach = (outer / side + 0.5) as usize;
        let mut weights = zeroed((reach + 1) * (reach + 1))?;
        let mut total = 0.0;
        for (at, weight) in weights.iter_mut().enumerate() {
            let (down, across) = (at / (reach + 1), at % (reach + 1));
            *weight = ring([down, across], side, outer);
            let twice = |offset| if offset > 0 { 2.0 } else { 1.0 };
            total += *weight * twice(down) * twice(across);
        }
        if total == 0.0 {
            // Frames under 150 pixels, whose pixels are too wide to tell the ring from its middle.
            (weights[0], total) = (1.0, 1.0);
        }
        let scale = 1.0 / (total * (cell * cell) as f64);

        let layers: f64 = glow.iter().sum();
        let mut halation = Self {
            width,
            height,
            cell,
            reach,
            weights: collect(weights.iter().map(|weight: &f64| (weight * scale) as f32))?,
            // Each layer holds a third of the light of a grey picture.
            shares: glow.map(|layer| (GLOWING * 3.0 * layer / layers) as f32),
            columns: 0,
            between: Vec::new(),
        };
        let (last, _) = halation.cell_before(width - 1);
        halation.columns = halation.before() + (last + 2) as usize + reach;
        halation.between = collect((0..width).map(|x| {
            let (left, past) = halation.cell_before(x);
            ((left + 1) as usize, past)
        }))?;
        Ok(halation)
    }

    /// Columns of cells left of the frame.
    fn before(&self) -> usize {
        self.reach + 1
    }

    /// The last cell whose middle is not past that of pixel `at`, and how far the pixel is on its
    /// way to the next one.
    fn cell_before(&self, at: usize) -> (isize, f32) {
        let cell = self.cell as isize;
        let halves = 2 * at as isize + 1 - cell;
        let past = halves.rem_euclid(2 * cell) as f32 / (2 * cell) as f32;
        (halves.div_euclid(2 * cell), past)
    }

    /// The rows of glow that pixel `rows` lie between.
    fn glow_rows(&self, rows: &Range<usize>) -> Range<isize> {
        self.cell_before(rows.start).0..self.cell_before(rows.end - 1).0 + 2
    }

    fn cell_rows(&self, rows: &Range<usize>) -> Range<isize> {
        let glow = self.glow_rows(rows);
        glow.start - self.reach as isize..glow.end + self.reach as isize
    }

    /// The rows of the frame whose light glows in `rows`.
    pub fn sources(&self, rows: &Range<usize>) -> Range<usize> {
        let cells = self.cell_rows(rows);
        let cell = self.cell as isize;
        mirrored(cells.start * cell..cells.end * cell, self.height)
    }

    /// The most rows of pixels that light can come from on either side: 1 mm of film, unless the
    /// frame is so small that a pixel is wider.
    pub fn reach(&self) -> usize {
        (self.reach + 2) * self.cell
    }

    /// Columns of cells, with those that hold the mirrored light beyond both sides of the frame.
    pub fn columns(&self) -> usize {
        self.columns
    }

    /// Mixes the glow into one layer of row `y`, from column `left` on.
    pub fn mix(
        &self,
        glow: &Glow,
        layer: usize,
        y: usize,
        left: usize,
        scratch: &mut [f32],
        light: &mut [f32],
    ) {
        let width = self.columns - 2 * self.reach;
        let (above, past) = self.cell_before(y);
        let [above, below] =
            [above, above + 1].map(|row| &glow.glow.row(row)[layer * width..][..width]);
        let scratch = &mut scratch[..width];
        for (between, (above, below)) in scratch.iter_mut().zip(above.iter().zip(below)) {
            *between = above + (below - above) * past;
        }
        let share = self.shares[layer];
        for (light, &(at, past)) in light.iter_mut().zip(&self.between[left..]) {
            let glow = scratch[at] + (scratch[at + 1] - scratch[at]) * past;
            // Glowing light is missing where it fell, so an evenly lit patch stays as it is. The
            // stock's curves come from such patches and hold their glow already.
            *light = *light * (1.0 - share) + glow * share;
        }
    }
}

/// How strongly a cell glows when the one so many cells away is lit, up to a constant.
///
/// A lit point sends light through the base in all directions alike. What comes back at an angle
/// has crossed more base and meets the emulsion at a slant, which leaves the fourth power of the
/// angle's cosine.
fn ring(offset: [usize; 2], side: f64, outer: f64) -> f64 {
    let strength = |square: f64| {
        let slant = 1.0 + square / (TWICE_THE_BASE * TWICE_THE_BASE);
        1.0 / (slant * slant)
    };
    // From the middle of the lit cell to points spread over the glowing one.
    let point = |cells: usize, sample: u32| {
        (cells as f64 + (f64::from(sample) + 0.5) / f64::from(SAMPLES) - 0.5) * side
    };
    let mut sum = 0.0;
    for (down, across) in (0..SAMPLES).flat_map(|down| (0..SAMPLES).map(move |x| (down, x))) {
        let [down, across] = [point(offset[0], down), point(offset[1], across)];
        let square = down * down + across * across;
        if (INNER_RADIUS * INNER_RADIUS..outer * outer).contains(&square) {
            // Fades to nothing at the end instead of leaving an edge.
            sum += strength(square) - strength(outer * outer);
        }
    }
    sum
}

/// The glow of the rows being developed, and the light it comes from.
pub struct Glow {
    /// Light in the cells: one layer after another in each row.
    cells: Ring<f32>,
    /// The rows of cells that will ever be needed.
    needed: Range<isize>,
    glow: Run<f32>,
    /// The light of one row of pixels by cell column.
    row: Vec<f32>,
}

impl Glow {
    /// For developing `rows` of the frame, at most `step` at a time.
    pub fn new(halation: &Halation, rows: &Range<usize>, step: usize) -> Result<Self> {
        let needed = halation.cell_rows(rows);
        let width = halation.columns * 3;
        let glow_rows = step / halation.cell + 3;
        // The cells on both sides of those. Near the lower border, light is also added to its
        // mirror image, which can lie as far past the border as the border is from the glow.
        let held = glow_rows + 2 * (2 * halation.reach + 3);
        Ok(Self {
            cells: Ring::new(width, held.min(needed.len()))?,
            needed,
            glow: Run::new((halation.columns - 2 * halation.reach) * 3, glow_rows)?,
            row: zeroed(width)?,
        })
    }

    /// Adds the light of row `y`, whose layers follow each other. Rows come in order.
    pub fn add(&mut self, halation: &Halation, y: usize, light: &[f32]) {
        let &Halation { width, height, cell, columns, .. } = halation;
        let before = halation.before();
        for (cells, light) in self.row.chunks_mut(columns).zip(light.chunks(width)) {
            for (column, sum) in cells.iter_mut().enumerate() {
                let start = (column as isize - before as isize) * cell as isize;
                let inside = usize::try_from(start).ok().and_then(|at| light.get(at..at + cell));
                *sum = match inside {
                    Some(pixels) => pixels.iter().sum(),
                    None => (0..cell as isize).map(|at| light[mirror(start + at, width)]).sum(),
                };
            }
        }
        // The row itself and all of its mirror images.
        let [first, last] = [self.needed.start, self.needed.end].map(|row| row * cell as isize);
        let period = 2 * height as isize;
        for image in [y as isize, period - 1 - y as isize] {
            let nearest = first + (image - first).rem_euclid(period);
            for at in (nearest..last).step_by(period as usize) {
                let row = at.div_euclid(cell as isize);
                if !self.cells.holds(row) {
                    self.cells.put(row).fill(0.0);
                }
                let cells = self.cells.get_mut(row);
                cells.iter_mut().zip(&self.row).for_each(|(sum, light)| *sum += light);
            }
        }
    }

    /// Works out the glow over `rows`, once all of its [sources](Halation::sources) are added.
    pub fn spread<W: Send>(
        &mut self,
        halation: &Halation,
        rows: &Range<usize>,
        workers: &mut [W],
        scratch: impl Fn(&mut W) -> &mut [f32] + Sync,
    ) {
        let &Halation { reach, columns, .. } = halation;
        let width = columns - 2 * reach;
        let (first, fresh) = self.glow.move_to(halation.glow_rows(rows));
        let cells = &self.cells;
        share(workers, fresh.chunks_mut(3 * width).enumerate(), |worker, (at, glow)| {
            let row = first + at as isize;
            glow.fill(0.0);
            for (layer, glow) in glow.chunks_mut(width).enumerate() {
                let cells = |row| &cells.get(row)[layer * columns..][..columns];
                let pair = &mut scratch(worker)[..columns];
                for (down, weights) in halation.weights.chunks(reach + 1).enumerate() {
                    let (above, below) = (cells(row - down as isize), cells(row + down as isize));
                    let half = if down == 0 { 0.5 } else { 1.0 };
                    for (pair, (above, below)) in pair.iter_mut().zip(above.iter().zip(below)) {
                        *pair = (above + below) * half;
                    }
                    for (across, &weight) in weights.iter().enumerate() {
                        if weight == 0.0 {
                            continue;
                        }
                        let weight = if across == 0 { weight * 0.5 } else { weight };
                        let sides = pair[reach - across..].iter().zip(&pair[reach + across..]);
                        for (glow, (left, right)) in glow.iter_mut().zip(sides) {
                            *glow += (left + right) * weight;
                        }
                    }
                }
            }
        });
    }
}

#[cfg(test)]
mod tests {
    use super::super::look::Look;
    use super::*;

    /// A look says in which layers light glows, and not how much of it. What glows is missing from
    /// the lamp or window it came from.
    #[test]
    fn takes_equally_little_light_for_the_glow_of_any_look() {
        for look in [Look::Tungsten, Look::Midnight, Look::Silver] {
            let halation = Halation::new(600, 400, 60.0, look.treatment().glow).unwrap();
            let shares = halation.shares.map(f64::from);
            let mean = shares.iter().sum::<f64>() / 3.0;
            assert!((mean / GLOWING - 1.0).abs() < 1e-6, "{shares:?} in {look:?}");
            assert!(shares.iter().all(|&share| share < 0.05), "{shares:?} in {look:?}");
        }
    }
}
