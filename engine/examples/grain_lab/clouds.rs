//! Prototypes C and E: soft dye clouds that add up.
//!
//! Every developed crystal drops a point of dye on a grid of samples. The widest clouds go first, and
//! each blur widens all that is there already, so all sizes together cost little more than the
//! widest. Light then passes each sample through the whole depth of dye over it, and a pixel sums its
//! samples.

use clicada_engine::dng::Area;
use clicada_engine::film::CLEAR;

use crate::blur::Blur;
use crate::response::{Counts, Crowd, LEVELS, POPULATIONS, Response, Speed, level};
use crate::tiles::{Draws, Exposed, Kernel};

/// The standard deviation of a cloud over the radius of the stock's hard disk, which itself has 0.5.
/// The granularity that the stock is fitted to fixes the dye in a cloud, not its width, so the dye is
/// free to have spread this much further.
const SOFTNESS: f64 = 0.7;
/// Wide clouds are drawn on a grid this many times as coarse. [`enlarge`] is written for 3.
const COARSE: usize = 3;
/// How wide a cloud has to be for that, as a standard deviation in coarse cells.
const WIDE: f64 = 1.25;

pub struct Clouds {
    seed: u64,
    /// Samples along a side of a pixel.
    samples: usize,
    layers: [Layer; 3],
}

struct Layer {
    /// Widest first.
    shapes: Vec<Shape>,
    /// One for each shape.
    tones: Vec<Tone>,
}

/// How clouds of one size are drawn.
struct Shape {
    population: usize,
    coarse: bool,
    /// Widens these clouds and all before them.
    blur: Blur,
    /// Pixels that a cloud reaches once all blurs are done.
    reach: usize,
}

struct Tone {
    counts: Counts,
    /// The depth of dye that a crystal drops on its sample, by level.
    dye: Vec<f32>,
}

/// Grids for a tile and its margin.
pub struct Scratch {
    grid: Vec<f32>,
    coarse: Vec<f32>,
    spare: Vec<f32>,
}

impl Clouds {
    /// The samples along a pixel that come closest to `pitch_um` apart. They are always a multiple of
    /// [`COARSE`].
    pub fn samples(pixel_um: f64, pitch_um: f64) -> usize {
        ((pixel_um / pitch_um / COARSE as f64).round() as usize).max(1) * COARSE
    }

    pub fn new(seed: u64, pixel_um: f64, pitch_um: f64, speed: Speed) -> Self {
        let samples = Self::samples(pixel_um, pitch_um);
        let layers = std::array::from_fn(|layer| {
            Layer::new(&Response::new(layer, speed), pixel_um, samples)
        });
        Self { seed, samples, layers }
    }
}

impl Layer {
    fn new(response: &Response, pixel_um: f64, samples: usize) -> Self {
        let pitch = pixel_um / samples as f64;
        let shapes =
            shapes(response.populations.map(|it| it.class.radius * SOFTNESS / pitch), samples);
        let tone = |(at, shape): (usize, &Shape)| {
            let population = response.populations[shape.population];
            let crystals =
                population.class.crystals * population.slabs as f64 * pixel_um * pixel_um;
            let cloud = Cloud::new(&shapes[at..], samples);
            let developed = |level: usize| response.developed[level][shape.population];
            let in_pixel = (samples * samples) as f64;
            // The dye with which so many crystals hold back this much light.
            let dye = |depth: f64, crystals: f64| cloud.dye(depth * in_pixel / crystals);
            // Clouds that add up vary more than disks that share a slab's coupler. Crystals that lie
            // more evenly make up for it.
            let counts = Counts::new((0..LEVELS).map(|level| {
                let mean = crystals * developed(level);
                let dye = dye(response.depth(shape.population, level), mean);
                let strewn = mean * (dye * cloud.size / in_pixel).powi(2);
                let wanted = population.granularity(developed(level)) / (pixel_um * pixel_um);
                Crowd { mean, evenness: wanted / strewn }
            }));
            let dye = (0..LEVELS).map(|level| {
                let mean = crystals * developed(level);
                let depth = response.depth(shape.population, level);
                // Even crystals hold back a little more light, by the second term of the series.
                // They get that much less dye.
                let more = (1.0 - counts.evenness(level)) * cloud.gathered / (2.0 * mean);
                dye(2.0 * depth / (1.0 + (1.0 + 4.0 * more * depth).sqrt()), mean) as f32
            });
            Tone { dye: dye.collect(), counts }
        };
        let tones = shapes.iter().enumerate().map(tone).collect();
        Self { shapes, tones }
    }

    /// The reach of the widest clouds, in pixels.
    fn reach(&self) -> usize {
        self.shapes.iter().map(|shape| shape.reach).max().unwrap()
    }
}

/// Plans the blurs for clouds of these standard deviations, in samples.
///
/// From the narrowest up, each blur adds what those after it leave to do. Dropping a point on a cell
/// and interpolating the coarse grid widen a cloud already.
fn shapes(widths: [f64; POPULATIONS], samples: usize) -> Vec<Shape> {
    let mut order: Vec<usize> = (0..POPULATIONS).collect();
    order.sort_by(|&a, &b| widths[a].total_cmp(&widths[b]));
    let (mut blurred, mut reach) = (0.0, 0);
    let shape = |population: usize| {
        let width = widths[population];
        let coarse = width >= WIDE * COARSE as f64;
        let cell = if coarse { COARSE } else { 1 };
        let area = (cell * cell) as f64;
        let already = blurred + area / 12.0 + (area - 1.0) / 6.0;
        let missing = (width * width - already).max(0.0);
        let blur = Blur::new(missing / area);
        blurred += missing;
        reach += blur.reach() * cell;
        // Interpolating takes a coarse neighbour on either side.
        let reach = reach + if coarse { 2 * COARSE } else { 0 };
        Shape { population, coarse, blur, reach: reach.div_ceil(samples) }
    };
    let mut shapes: Vec<_> = order.into_iter().map(shape).collect();
    shapes.reverse();
    shapes
}

/// Fills the grid of an area whose sides, margin included, are `width` and `height` pixels. `drop`
/// adds the points of the shape with this index to a grid of so many samples along a pixel.
fn draw(
    shapes: &[Shape],
    samples: usize,
    Scratch { grid, coarse, spare }: &mut Scratch,
    [width, height]: [usize; 2],
    mut drop: impl FnMut(usize, &mut [f32], usize),
) {
    let fewer = samples / COARSE;
    let grid = &mut grid[..width * height * samples * samples];
    let coarse = &mut coarse[..width * height * fewer * fewer];
    grid.fill(0.0);
    coarse.fill(0.0);
    let wide = shapes.iter().take_while(|shape| shape.coarse).count();
    for (at, shape) in shapes.iter().enumerate() {
        if at == wide && wide > 0 {
            enlarge(coarse, width * fewer, grid);
        }
        let (grid, samples) = if at < wide { (&mut *coarse, fewer) } else { (&mut *grid, samples) };
        drop(at, grid, samples);
        shape.blur.apply(grid, spare, width * samples);
    }
}

/// Interpolates between the centres of coarse cells. The outermost cells only count as neighbours.
fn enlarge(coarse: &[f32], width: usize, grid: &mut [f32]) {
    let row = |y: usize| &coarse[y * width..][..width];
    for y in 1..coarse.len() / width - 1 {
        // The nearest row is that of the middle one of three fine rows, and the others take a third of
        // their other neighbour.
        for (fine, far) in [y - 1, y, y + 1].into_iter().enumerate() {
            let (near, far) = (row(y), row(far));
            let blend = |x: usize| near[x] + (far[x] - near[x]) / 3.0;
            let to = &mut grid[(y * COARSE + fine) * width * COARSE..][..width * COARSE];
            for (x, to) in to.as_chunks_mut::<COARSE>().0.iter_mut().enumerate() {
                if (1..width - 1).contains(&x) {
                    let [left, middle, right] = [blend(x - 1), blend(x), blend(x + 1)];
                    *to = [middle + (left - middle) / 3.0, middle, middle + (right - middle) / 3.0];
                }
            }
        }
    }
}

/// A single point of the first shape on a grid of its own, and how many samples that is wide. Wider
/// shapes make no difference to it.
fn alone(shapes: &[Shape], samples: usize) -> (Vec<f32>, usize) {
    // Each blur clears as much of the edge as it reaches, and the cloud has to stay out of all that.
    let side = 4 * shapes[0].reach + 3;
    let mut scratch = Scratch::new(side, samples);
    draw(shapes, samples, &mut scratch, [side; 2], |dropped, grid, samples| {
        if dropped == 0 {
            let middle = side * samples / 2;
            grid[middle * side * samples + middle] = 1.0;
        }
    });
    (scratch.grid, side * samples)
}

/// How much light a cloud takes away, summed over the samples, for a range of dye in it.
///
/// Clouds strewn at random let `exp(-crystals * taken)` through on average, with the crystals counted
/// per sample. That turns the mean that a tone needs into the dye of each cloud. Where many clouds
/// overlap, each gets less, which stands in for the coupler that they use up between them.
struct Cloud {
    /// The logarithms of what it takes and of its dye.
    nodes: Vec<[f64; 2]>,
    /// The dye of a cloud with 1 at its first point, summed over the samples.
    size: f64,
    /// How much of it lies in the same few pixels: the sum of the squared shares of all pixels.
    gathered: f64,
}

impl Cloud {
    /// The cloud of the first shape, drawn with the very blurs that the picture gets.
    fn new(shapes: &[Shape], samples: usize) -> Self {
        let (grid, side) = alone(shapes, samples);
        let rows: Vec<f64> =
            grid.chunks_exact(side).map(|row| f64::from(row.iter().sum::<f32>())).collect();
        let size: f64 = rows.iter().sum();
        // Across is the same as down, and all places of the pixels are as likely.
        let shares = (0..samples).map(|start| {
            let pixels = rows[start..].chunks(samples);
            pixels.map(|rows| (rows.iter().sum::<f64>() / size).powi(2)).sum::<f64>()
        });
        let gathered = (shares.sum::<f64>() / samples as f64).powi(2);
        let cells: Vec<f64> =
            grid.iter().map(|&cell| f64::from(cell)).filter(|&cell| cell > 1e-9).collect();
        let nodes = (0..=96).map(|node| {
            let dye = 10f64.powf(f64::from(node) / 16.0 - 4.0);
            let taken: f64 = cells.iter().map(|cell| -(-dye * cell).exp_m1()).sum();
            [taken.ln(), dye.ln()]
        });
        Self { nodes: nodes.collect(), size, gathered }
    }

    /// The dye with which a cloud takes this much.
    fn dye(&self, taken: f64) -> f64 {
        let taken = taken.ln();
        let Self { nodes, .. } = self;
        let above = nodes.partition_point(|node| node[0] < taken).clamp(1, nodes.len() - 1);
        let ([from, low], [to, high]) = (nodes[above - 1], nodes[above]);
        (low + (high - low) * (taken - from) / (to - from)).exp()
    }
}

impl Scratch {
    /// For `side` pixels, margins included.
    fn new(side: usize, samples: usize) -> Self {
        let cells = (side * samples).pow(2);
        let coarse = cells / (COARSE * COARSE);
        Self { grid: vec![0.0; cells], coarse: vec![0.0; coarse], spare: vec![0.0; cells] }
    }
}

impl Kernel for Clouds {
    const TILE: usize = 48;
    type Scratch = Scratch;

    fn scratch(&self) -> Scratch {
        Scratch::new(Self::TILE + 2 * self.reach(), self.samples)
    }

    fn reach(&self) -> usize {
        self.layers.iter().map(Layer::reach).max().unwrap()
    }

    fn develop(&self, scratch: &mut Scratch, exposed: &Exposed, tile: Area, sums: &mut [u32]) {
        let layer = &self.layers[exposed.layer];
        let margin = layer.reach();
        let (width, height) = (tile.width + 2 * margin, tile.height + 2 * margin);
        draw(&layer.shapes, self.samples, scratch, [width, height], |at, grid, samples| {
            let (shape, tone) = (&layer.shapes[at], &layer.tones[at]);
            let near = |pixels: usize| margin - shape.reach..margin + pixels + shape.reach;
            let identity = (exposed.layer * 256 + shape.population) as u32;
            let stride = width * samples;
            for row in near(tile.height) {
                let y = (tile.top + row) as i32 - margin as i32;
                for column in near(tile.width) {
                    let x = (tile.left + column) as i32 - margin as i32;
                    let draws = Draws::new(self.seed, identity, x, y);
                    let level = level(exposed.code(x, y), draws.dither);
                    let dye = tone.dye[level];
                    let pixel = &mut grid[(row * stride + column) * samples..];
                    let pixel = &mut pixel[..(samples - 1) * stride + samples];
                    for crystal in 0..tone.counts.select(level, draws.count) {
                        let [x, y] = draws.place(crystal).map(|at| (at as usize * samples) >> 16);
                        pixel[y * stride + x] += dye;
                    }
                }
            }
        });

        let samples = self.samples;
        let stride = width * samples;
        let scale = CLEAR as f32 / (samples * samples) as f32;
        let rows = scratch.grid[margin * samples * stride..].chunks_exact_mut(stride * samples);
        for (sums, rows) in sums.chunks_mut(tile.width).zip(rows) {
            let mut through = [0.0; Self::TILE];
            for row in rows.chunks_exact_mut(stride) {
                let row = &mut row[margin * samples..][..tile.width * samples];
                row.iter_mut().for_each(|depth| *depth = let_through(*depth));
                for (through, samples) in through.iter_mut().zip(row.chunks_exact(samples)) {
                    *through += samples.iter().sum::<f32>();
                }
            }
            for (sum, through) in sums.iter_mut().zip(through) {
                *sum = ((through * scale) as u32).min(CLEAR);
            }
        }
    }
}

/// `e^-depth`, within 1 part in 100,000. It has no branch or table, so that compilers take several at
/// once.
#[inline(always)]
fn let_through(depth: f32) -> f32 {
    /// Adding this leaves the nearest whole number in the lowest bits.
    const ROUND: f32 = 12_582_912.0;
    let power = depth.min(80.0) * -std::f32::consts::LOG2_E;
    let whole = power + ROUND;
    let rest = (power - (whole - ROUND)) * std::f32::consts::LN_2;
    let series =
        1.0 + rest * (1.0 + rest * (0.5 + rest * (1.0 / 6.0 + rest * (1.0 / 24.0 + rest / 120.0))));
    f32::from_bits(series.to_bits().wrapping_add(whole.to_bits() << 23))
}

#[cfg(test)]
mod tests {
    use std::f64::consts::{LN_10, PI};

    use super::*;

    const PIXEL_UM: f64 = 36_000.0 / 4080.0;

    #[test]
    fn lets_through_what_the_exponential_does() {
        for step in 0..8000 {
            let depth = step as f32 / 100.0;
            let exact = (-f64::from(depth)).exp();
            assert!((f64::from(let_through(depth)) / exact - 1.0).abs() < 1e-5, "{depth}");
        }
    }

    /// In the shadows, where clouds rarely meet, each holds about as much dye as a disk of the stock.
    #[test]
    fn thins_clouds_that_crowd() {
        for layer in 0..3 {
            let response = Response::new(layer, Speed::Shared);
            let Layer { shapes, tones } = Layer::new(&response, PIXEL_UM, 18);
            for (shape, tone) in shapes.iter().zip(&tones) {
                let class = response.populations[shape.population].class;
                let cell = PIXEL_UM / if shape.coarse { 6.0 } else { 18.0 };
                let disk = class.density * LN_10 * PI * (class.radius / cell).powi(2);
                let share = f64::from(tone.dye[0]) / disk;
                assert!((0.75..1.1).contains(&share), "{share} in layer {layer}");
                // Rounding to whole crystals makes it waver where they are few.
                assert!(tone.dye.is_sorted_by(|a, b| *b <= a * 1.02));
            }
        }
    }

    /// Whatever the pitch, a cloud is as wide as planned. Only those narrower than the samples aren't.
    #[test]
    fn draws_clouds_as_wide_as_planned() {
        for samples in [18, 12, 9] {
            let widths = [22.0, 11.0, 4.0, 2.0, 0.9, 0.5].map(|um| um * samples as f64 / 18.0);
            let shapes = shapes(widths, samples);
            for (at, shape) in shapes.iter().enumerate() {
                let (grid, side) = alone(&shapes[at..], samples);
                let row_sums = grid.chunks_exact(side).enumerate();
                let rows: Vec<_> = row_sums
                    .map(|(y, row)| (y as f64, f64::from(row.iter().sum::<f32>())))
                    .collect();
                let whole: f64 = rows.iter().map(|(_, sum)| sum).sum();
                let cell = if shape.coarse { COARSE as f64 } else { 1.0 };
                assert!((whole / (cell * cell) - 1.0).abs() < 1e-4, "dye went missing: {whole}");
                let mean = rows.iter().map(|(y, sum)| y * sum).sum::<f64>() / whole;
                let variance =
                    rows.iter().map(|(y, sum)| (y - mean).powi(2) * sum).sum::<f64>() / whole;
                let drawn = (variance + cell * cell / 12.0).sqrt();
                let planned = widths[shape.population].max(1.0 / 12f64.sqrt());
                assert!((drawn / planned - 1.0).abs() < 0.03, "{drawn}, not {planned}");
            }
        }
    }
}
