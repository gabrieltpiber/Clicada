//! The glow around light: what crosses the film and comes back from the far side of its base, what the
//! emulsion scatters sideways, and what a mist filter in front of the lens strays.
//!
//! Such a glow is wide and smooth, so it is worked out on square cells of a few pixels and drawn
//! smoothly between them. The cells are fixed to the frame's corner, and beyond its border the
//! picture is mirrored pixel by pixel before it is cut into cells. The glow at a pixel is then a
//! fixed sum in a fixed order, whatever part of the frame is asked for.

use std::iter;
use std::ops::Range;

use super::rows::{Ring, Run, mirror, mirrored};
use crate::error::{Result, collect, zeroed};
use crate::workers::share;

/// Light that glows around every point it comes from.
pub struct Halo {
    /// The share of the light that ends up in the glow, in all layers together.
    pub share: f64,
    /// How the glow divides between the red, green and blue layer. Only the proportions count.
    pub layers: [f64; 3],
    pub shape: Shape,
}

/// Where the light of a glow goes, in micrometres of film.
pub struct Shape {
    /// There is no glow closer than this.
    inner: f64,
    /// How far away the glow has a quarter of the strength it would have in the middle.
    falloff: f64,
    /// The glow ends before this.
    outer: f64,
    /// The long side of the frame is at most this many cells, or as many as it has pixels.
    max_cells: usize,
}

impl Shape {
    /// A veil: strongest at the light itself, a quarter as strong `falloff` away and gone at `outer`. The
    /// finer it is, the more cells it needs along the long side of the frame.
    pub const fn veil(falloff: f64, outer: f64, max_cells: usize) -> Self {
        Self { inner: 0.0, falloff, outer, max_cells }
    }
}

/// Halation: a ring of light that the base sends back.
///
/// Light turns back completely where it meets the base's far side at more than the critical angle.
/// For a base 130 um thick with a refractive index of 1.48, it returns from 240 um on. Light that
/// crosses the base twice at 45 degrees gets 260 um far. The end cuts off a few hundredths of the
/// strength along the ring. A cell is 36 to 72 um wide, and the ring's inner edge is that soft.
pub const BASE: Shape = Shape { inner: 240.0, falloff: 260.0, outer: 1000.0, max_cells: 1000 };

/// The veil of a mist filter: strongest at the light itself, and three times as wide as [`BASE`]. It
/// has no edge that would need cells as fine, and coarse ones make it cheap.
pub const MIST: Shape = Shape::veil(750.0, 3000.0, 250);

/// Irradiation: light that the crystals themselves scatter sideways through the emulsion, before any of it
/// gets to the base. It hugs bright edges, where [`BASE`] leaves a gap and only starts from 240 um on,
/// and ends long before [`MIST`] does. How far it goes is a proposal, not a measurement.
pub const IRRADIATION: Shape = Shape::veil(85.0, 360.0, 1000);

/// Points along each side of a cell at which the glow is sampled.
const SAMPLES: u32 = 8;

/// One [`Halo`] around every point of light, for one size of frame.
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
    /// `pitch` is the micrometres of film a pixel covers. The glow is `strength` times that of `halo`.
    pub fn new(
        width: usize,
        height: usize,
        pitch: f64,
        halo: &Halo,
        strength: f64,
    ) -> Result<Self> {
        let &Halo { share, layers, ref shape } = halo;
        let cell = width.max(height).div_ceil(shape.max_cells);
        let side = cell as f64 * pitch;
        // Gathering light in cells and drawing between them can carry it up to three cells further.
        let outer = (shape.outer - 3.0 * side).max(0.0);
        let reach = (outer / side + 0.5) as usize;
        let mut weights = zeroed((reach + 1) * (reach + 1))?;
        let mut total = 0.0;
        for (at, weight) in weights.iter_mut().enumerate() {
            let (down, across) = (at / (reach + 1), at % (reach + 1));
            *weight = glowing([down, across], side, shape, outer);
            let twice = |offset| if offset > 0 { 2.0 } else { 1.0 };
            total += *weight * twice(down) * twice(across);
        }
        if total == 0.0 {
            // Tiny frames, whose pixels are too wide to tell the glow from its middle. How tiny
            // depends on the shape: under about 150 pixels on the long side for `BASE`, and about 300
            // for `IRRADIATION`.
            (weights[0], total) = (1.0, 1.0);
        }
        let scale = 1.0 / (total * (cell * cell) as f64);

        let whole: f64 = layers.iter().sum();
        let mut halation = Self {
            width,
            height,
            cell,
            reach,
            weights: collect(weights.iter().map(|weight: &f64| (weight * scale) as f32))?,
            // Each layer holds a third of the light of a grey picture.
            shares: layers.map(|layer| (share * 3.0 * layer / whole * strength) as f32),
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

    /// The most rows of pixels that light can come from on either side: no further than the outer end
    /// of the glow, unless the frame is so small that a pixel is wider.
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
        self.mix_parts(glow, layer, y, left, scratch, light.iter_mut().zip(iter::repeat(1.0)));
    }

    /// [Mixes](Self::mix) in only a part of the glow, which comes with the light of each pixel. The rest of
    /// that light stays where it fell.
    pub fn mix_parts<'a>(
        &self,
        glow: &Glow,
        layer: usize,
        y: usize,
        left: usize,
        scratch: &mut [f32],
        pixels: impl Iterator<Item = (&'a mut f32, f32)>,
    ) {
        let width = self.columns - 2 * self.reach;
        let (above, past) = self.cell_before(y);
        let [above, below] =
            [above, above + 1].map(|row| &glow.glow.row(row)[layer * width..][..width]);
        let scratch = &mut scratch[..width];
        for (between, (above, below)) in scratch.iter_mut().zip(above.iter().zip(below)) {
            *between = above + (below - above) * past;
        }
        for ((light, part), &(at, past)) in pixels.zip(&self.between[left..]) {
            let share = self.shares[layer] * part;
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
/// angle's cosine. A mist gets the same curve, only wider, because its long tail looks right.
fn glowing(offset: [usize; 2], side: f64, shape: &Shape, outer: f64) -> f64 {
    let &Shape { inner, falloff, .. } = shape;
    let strength = |square: f64| {
        let slant = 1.0 + square / (falloff * falloff);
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
        if (inner * inner..outer * outer).contains(&square) {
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
    /// For developing `rows` of the frame, at most `step` at a time. Light is added up to `ahead`
    /// rows before the glow has reached it. That is at least its own [reach](Halation::reach), and
    /// more if another glow of the same frame reaches further.
    pub fn new(
        halation: &Halation,
        rows: &Range<usize>,
        step: usize,
        ahead: usize,
    ) -> Result<Self> {
        let needed = halation.cell_rows(rows);
        let width = halation.columns * 3;
        let glow_rows = step / halation.cell + 3;
        // The cells above those, and as many below as light is added ahead. Near the lower border,
        // light is also added to its mirror image. That lies at most as far past the border as the
        // glow reaches, on both sides of it.
        let held = glow_rows + 3 * (halation.reach + 2) + ahead.div_ceil(halation.cell);
        Ok(Self {
            cells: Ring::new(width, held.min(needed.len()))?,
            needed,
            glow: Run::new((halation.columns - 2 * halation.reach) * 3, glow_rows)?,
            row: zeroed(width)?,
        })
    }

    /// Adds the light of row `y`, whose layers follow each other. Light under `least` counts as that
    /// much. Rows come in order.
    pub fn add(&mut self, halation: &Halation, y: usize, light: &[f32], least: f32) {
        let &Halation { width, height, cell, columns, .. } = halation;
        let before = halation.before();
        for (cells, light) in self.row.chunks_mut(columns).zip(light.chunks(width)) {
            for (column, sum) in cells.iter_mut().enumerate() {
                let start = (column as isize - before as isize) * cell as isize;
                let inside = usize::try_from(start).ok().and_then(|at| light.get(at..at + cell));
                *sum = match inside {
                    Some(pixels) => pixels.iter().map(|light| light.max(least)).sum(),
                    None => (0..cell as isize)
                        .map(|at| light[mirror(start + at, width)].max(least))
                        .sum(),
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

    fn shares(halo: &Halo, strength: f64) -> [f64; 3] {
        Halation::new(600, 400, 60.0, halo, strength).unwrap().shares.map(f64::from)
    }

    /// Tungsten, Midnight and Silver only differ in which layers light glows, and not in how much of
    /// it. What glows is missing from the lamp or window it came from.
    #[test]
    fn takes_equally_little_light_for_the_glow_of_the_night_looks() {
        for look in [Look::Tungsten, Look::Midnight, Look::Silver] {
            let [halo] = look.treatment().halos else { panic!("{look:?} has more than one halo") };
            let shares = shares(halo, 1.0);
            let mean = shares.iter().sum::<f64>() / 3.0;
            assert!((mean / 0.02 - 1.0).abs() < 1e-6, "{shares:?} in {look:?}");
            assert!(shares.iter().all(|&share| share < 0.05), "{shares:?} in {look:?}");
        }
    }

    /// Even at twice the strength, lamps lose less than a stop. That leaves their cores white.
    #[test]
    fn leaves_most_of_the_light_where_it_fell() {
        for look in Look::ALL {
            for layer in 0..3 {
                let halos = look.treatment().halos.iter();
                let [once, twice] = [1.0, 2.0].map(|strength| {
                    halos.clone().map(|halo| 1.0 - shares(halo, strength)[layer]).product::<f64>()
                });
                assert!(once < 1.0 && twice < once, "{once} and {twice} in {look:?}");
                assert!(twice > 0.5, "only {twice} is left in {look:?}");
            }
        }
    }
}
