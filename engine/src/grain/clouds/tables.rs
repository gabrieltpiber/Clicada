//! Everything that `clouds.comp` and the processor look up, as words that both read alike.
//!
//! The constants here are repeated in the shader.

use std::f64::consts::LN_2;

use super::BIAS;
use super::emulsion::{LEVELS, POPULATIONS, Response, Tone};
use super::gpu::{PROGRAMS, Program, programs};
use crate::error::Result;
use crate::grain::FILM_LENGTH;
use crate::math::{exp, log2};
use crate::stock::Stock;

/// Cells along a side of the grid that a workgroup has, with the margin that its blurs take.
pub const SIDE: u32 = 44;
/// Samples along a side of the cells that wide clouds are drawn on.
pub const COARSE: u32 = 3;
/// The most pixels along a side of the square that a workgroup develops. It needs room for a sum of each.
pub const MOST_TILE: u32 = 36;
/// The most samples along a side of a pixel. A pixel has to fit into a workgroup's grid.
const MOST_SAMPLES: f64 = 32.0;
/// The most taps of a blur on either side of its centre.
pub const MOST_REACH: usize = 15;

/// The weights of a blur add up to this.
pub const WHOLE: u32 = 1 << 12;
/// On a grid, the depth of dye that dims light by a factor of e.
const DEPTH: f64 = 4096.0;
/// Nothing on a grid is deeper, so that a blur can't overflow.
pub const DEEPEST: u32 = (1 << 20) - 1;

/// Parts that the range of a random word is split into. In each, one of two counts comes up.
pub const BUCKETS: usize = 64;
/// The most clouds of a kind that a cell gets on average.
const CROWD: f64 = 180.0;

/// Standard deviation of the scanner's aperture on top of the pixel, in micrometres of a scan that is 36 mm
/// long on any format, as scanners magnify a small frame more.
const APERTURE_UM: f64 = 4.0;
/// The share of light that strays on its way, and how far.
const STRAY: f64 = 0.08;
const STRAY_UM: f64 = 15.0;

pub const AT_SAMPLES: usize = 0;
pub const AT_SHIFT: usize = 1;
pub const AT_FACTOR: usize = 2;
pub const AT_APERTURE_REACH: usize = 3;
pub const AT_STRAY_REACH: usize = 4;
pub const AT_STRAY: usize = 5;
pub const AT_LAYERS: usize = 8;
/// Of a layer: how many shapes its fine grid has and the margin of that, then the same of the coarse one,
/// then the shapes. The widest come first, so those of the coarse grid come before the others.
pub const LAYER_WORDS: usize = 64;
pub const AT_FINE_SHAPES: usize = 0;
pub const AT_FINE_MARGIN: usize = 1;
pub const AT_COARSE_SHAPES: usize = 2;
pub const AT_COARSE_MARGIN: usize = 3;
pub const AT_SHAPES: usize = 4;
/// Of a shape: the reach of its blur, where its counts and its dye are, and its kind. That tells its random
/// words from others, and where the weights of the blur are.
pub const SHAPE_WORDS: usize = 4;
pub const AT_REACH: usize = 0;
pub const AT_COUNTS: usize = 1;
pub const AT_DYE: usize = 2;
pub const AT_KIND: usize = 3;
pub const AT_HIGH: usize = AT_LAYERS + 3 * LAYER_WORDS;
pub const AT_LOW: usize = AT_HIGH + 256;
pub const AT_APERTURE: usize = AT_LOW + 256;
pub const AT_STRAY_WEIGHTS: usize = AT_APERTURE + WEIGHT_WORDS;
/// Of the blurs of each kind of clouds, so many words for each.
pub const AT_WEIGHTS: usize = AT_STRAY_WEIGHTS + WEIGHT_WORDS;
pub const WEIGHT_WORDS: usize = MOST_REACH + 1;
/// Kinds count on from this for each layer.
pub const LAYER_KINDS: usize = 8;
/// All words up to here also fit into a uniform buffer, which every GPU reads faster. Only the counts and the
/// dyes follow.
pub const HEAD_WORDS: usize = AT_WEIGHTS + (2 * LAYER_KINDS + POPULATIONS) * WEIGHT_WORDS;

/// Tables for a stock and the size of a pixel on it. They hold nothing about a photo.
pub struct Tables {
    pub words: Vec<u32>,
    /// What a GPU runs for them.
    pub programs: [Program; PROGRAMS],
    /// How far outside a pixel light can still develop clouds that reach into it, in pixels.
    pub grain_reach: u32,
    /// How far the scanner mixes light, in pixels.
    pub scan_reach: u32,
}

/// Clouds of one size on their grid.
struct Shape {
    population: usize,
    coarse: bool,
    /// Widens these clouds and all wider ones. There is none if a cell is as wide as the clouds.
    blur: Option<Blur>,
    /// How far this blur and those that follow reach, in cells.
    margin: u32,
    /// What is left of a cloud on each sample of a row through it, once all blurs are done.
    profile: Vec<f64>,
}

impl Tables {
    /// For a frame whose long side is `pixels` long, with grain `by` times as coarse as on 35 mm film.
    pub fn new(stock: &Stock, pixels: u32, by: f64) -> Result<Self> {
        const { assert!(POPULATIONS <= LAYER_KINDS, "layers would share their kinds") };
        let scan_pixel = f64::from(FILM_LENGTH) / f64::from(pixels);
        let film_pixel = scan_pixel / by;
        // About a micrometre apart, which the smallest clouds hardly exceed.
        let samples = film_pixel.round().clamp(1.0, MOST_SAMPLES);
        let pitch = film_pixel / samples;

        let blur = |um: f64| Blur::new((um / scan_pixel).powi(2));
        let (aperture, stray) = (blur(APERTURE_UM), blur(STRAY_UM));
        let scan_reach = aperture.reach() + stray.reach();
        assert!(2 * scan_reach < SIDE, "no room to scan a frame {pixels} pixels long");

        let mut words = Vec::new();
        words.try_reserve_exact(HEAD_WORDS + 3 * POPULATIONS * LEVELS * (BUCKETS + 1))?;
        words.resize(HEAD_WORDS, 0);
        // A sample lets through 2^20 at most. A shift and a product make the sum of a pixel a share of CLEAR.
        let clear = ((samples * samples) as u32) << 20;
        let shift = clear.leading_zeros().saturating_sub(1);
        words[AT_SAMPLES] = samples as u32;
        words[AT_SHIFT] = shift;
        let factor = (1u64 << 62) / (u64::from(clear) << shift);
        words[AT_FACTOR] = u32::try_from(factor).unwrap_or(u32::MAX);
        words[AT_APERTURE_REACH] = aperture.reach();
        words[AT_STRAY_REACH] = stray.reach();
        words[AT_STRAY] = (STRAY * f64::from(WHOLE)).round() as u32;
        // A sample adds up its depth in ninths, as nine parts of coarse cells make one.
        let through = |ninths: f64| exp(-ninths / (9.0 * DEPTH));
        for step in 0..256 {
            words[AT_HIGH + step] = (65536.0 * through(4096.0 * step as f64)).round() as u32;
            words[AT_LOW + step] = (32768.0 * through(16.0 * step as f64 + 7.5)).round() as u32;
        }
        words[AT_APERTURE..][..aperture.0.len()].copy_from_slice(&aperture.0);
        words[AT_STRAY_WEIGHTS..][..stray.0.len()].copy_from_slice(&stray.0);

        let samples = samples as u32;
        let mut grain_reach = 0;
        for (layer, emulsion) in stock.layers.iter().enumerate() {
            let response = Response::new(layer, emulsion, pitch);
            let shapes = shapes(response.widths.map(|width| (width / pitch).powi(2)));
            let at = AT_LAYERS + layer * LAYER_WORDS;
            for (coarse, at_shapes, at_margin) in [
                (false, AT_FINE_SHAPES, AT_FINE_MARGIN),
                (true, AT_COARSE_SHAPES, AT_COARSE_MARGIN),
            ] {
                let on_grid = shapes.iter().filter(|it| it.coarse == coarse);
                let margin = on_grid.clone().map(|it| it.margin).max().unwrap_or(0);
                words[at + at_shapes] = on_grid.count() as u32;
                words[at + at_margin] = margin;
                let room = if coarse { 1 } else { samples };
                assert!(2 * margin + room <= SIDE, "no room for the clouds of layer {layer}");
                if !coarse {
                    // A shader ends with one grid that holds the coarse cells, a sum for each pixel and how much
                    // light gets through 256 depths.
                    let pixels = ((SIDE - 2 * margin) / samples).min(MOST_TILE);
                    let cells = (pixels * samples + 1) / COARSE + 3;
                    let room = SIDE * SIDE;
                    assert!(
                        cells * cells + pixels * pixels + 256 <= room,
                        "no room to sum up layer {layer}"
                    );
                }
                // A coarse cell also blends with its neighbour, and lies in the pixel under its centre.
                let reach = if coarse { COARSE * (margin + 3) } else { margin };
                grain_reach = reach.div_ceil(samples).max(grain_reach);
            }
            for (place, shape) in shapes.iter().enumerate() {
                let kind = layer * LAYER_KINDS + shape.population;
                let weights = shape.blur.as_ref().map_or(&[][..], |blur| &blur.0);
                words[AT_WEIGHTS + kind * WEIGHT_WORDS..][..weights.len()].copy_from_slice(weights);
                let reach = weights.len().saturating_sub(1);
                let tones = response.tones.iter().map(|tones| tones[shape.population]);
                let (counts_at, dye_at) = shape.pack(&mut words, tones, pitch);
                let record = &mut words[at + AT_SHAPES + place * SHAPE_WORDS..][..SHAPE_WORDS];
                for (at, word) in
                    [(AT_REACH, reach), (AT_COUNTS, counts_at), (AT_DYE, dye_at), (AT_KIND, kind)]
                {
                    record[at] = word as u32;
                }
            }
        }
        assert!(grain_reach + scan_reach < BIAS, "grain reaches {grain_reach} pixels");
        let programs = programs(&words);
        Ok(Self { words, programs, grain_reach, scan_reach })
    }

    pub fn samples(&self) -> u32 {
        self.words[AT_SAMPLES]
    }
}

/// Plans the grids and blurs of clouds with these variances, in squared samples. The widest come first.
///
/// On each grid, a blur adds what those after it leave to do. A point that can lie anywhere in its cell and
/// the blend between coarse cells widen a cloud already.
fn shapes(variances: [f64; POPULATIONS]) -> Vec<Shape> {
    let area = f64::from(COARSE * COARSE);
    let given = [1.0 / 12.0, area / 12.0 + (area - 1.0) / 6.0];
    let mut order: Vec<usize> = (0..POPULATIONS).collect();
    order.sort_by(|&a, &b| variances[a].total_cmp(&variances[b]));
    let mut shapes = Vec::new();
    for coarse in [false, true] {
        let (mut blurred, mut margin, mut profile) = (0.0, 0, vec![1.0]);
        for &population in &order {
            if (variances[population] >= 0.9 * given[1]) != coarse {
                continue;
            }
            let cell = if coarse { area } else { 1.0 };
            let missing = (variances[population] - given[usize::from(coarse)]) / cell - blurred;
            // Less can't be told apart once a pixel adds up its samples.
            let blur = (missing > 0.15).then(|| Blur::new(missing));
            if let Some(blur) = &blur {
                blurred += missing;
                margin += blur.reach();
                profile = blur.spread(&profile);
            }
            let profile = if coarse { blend(&profile) } else { profile.clone() };
            shapes.push(Shape { population, coarse, blur, margin, profile });
        }
    }
    shapes.reverse();
    shapes
}

/// What a row of coarse cells leaves on the samples.
fn blend(cells: &[f64]) -> Vec<f64> {
    let mut samples = vec![0.0; cells.len() * 3 + 2];
    for (at, cell) in cells.iter().enumerate() {
        for (step, share) in [1.0, 2.0, 3.0, 2.0, 1.0].into_iter().enumerate() {
            samples[at * 3 + step] += cell * share / 3.0;
        }
    }
    samples
}

impl Shape {
    /// Appends which counts come up in a cell at each level, and the dye of each cloud. Returns where.
    fn pack(
        &self,
        words: &mut Vec<u32>,
        tones: impl Iterator<Item = Tone>,
        pitch: f64,
    ) -> (usize, usize) {
        let cloud = Cloud::new(&self.profile);
        let cell = if self.coarse { f64::from(COARSE * COARSE) } else { 1.0 };
        let counts_at = words.len();
        let mut dyes = Vec::with_capacity(LEVELS);
        for tone in tones {
            // Clouds strewn at random let e^(-clouds * taken) through on average.
            let depth = tone.depth * cell;
            let clouds = (depth * pitch * pitch / tone.taken).min(CROWD);
            let dye = (cloud.dye(depth / clouds) * DEPTH).round().clamp(1.0, f64::from(DEEPEST));
            // The count makes up for whatever rounding the dye did to the tone.
            pack_counts(words, (depth / cloud.taken(dye / DEPTH)).min(1.1 * CROWD));
            dyes.push(dye as u32);
        }
        let dye_at = words.len();
        words.extend(dyes);
        (counts_at, dye_at)
    }
}

/// The light that a cloud takes, summed over the samples, by the depth at the cell it drops on.
struct Cloud {
    /// Products of the profile across and down, and how often each comes up.
    cells: Vec<[f64; 2]>,
    /// The logarithms of what it takes, for depths a quarter of a power of two apart.
    nodes: Vec<f64>,
}

impl Cloud {
    /// The logarithm of the first node's depth.
    const FIRST: f64 = -12.0;
    const NODES: u32 = 81;

    fn new(profile: &[f64]) -> Self {
        // It is the same from the other side and turned around.
        let half = &profile[..profile.len().div_ceil(2)];
        let times = |at: usize| if 2 * at + 1 == profile.len() { 1.0 } else { 2.0 };
        let mut cells = Vec::new();
        for (y, down) in half.iter().enumerate() {
            for (x, across) in half[..=y].iter().enumerate() {
                let turned = if x == y { 1.0 } else { 2.0 };
                cells.push([down * across, times(x) * times(y) * turned]);
            }
        }
        cells.retain(|cell| cell[0] > 1e-9);
        let mut cloud = Self { cells, nodes: Vec::new() };
        let depth = |node: u32| exp((Self::FIRST + f64::from(node) / 4.0) * LN_2);
        cloud.nodes = (0..Self::NODES).map(|node| log2(cloud.taken(depth(node)))).collect();
        cloud
    }

    fn taken(&self, dye: f64) -> f64 {
        let cells = self.cells.iter();
        cells.map(|[share, times]| times * (1.0 - exp(-(dye * share).min(600.0)))).sum()
    }

    /// The depth with which a cloud takes this much.
    fn dye(&self, taken: f64) -> f64 {
        let taken = log2(taken);
        let above = self.nodes.partition_point(|&node| node < taken).clamp(1, self.nodes.len() - 1);
        let (low, high) = (self.nodes[above - 1], self.nodes[above]);
        // Past the last node, more dye hardly changes a cloud any more.
        let between = ((taken - low) / (high - low)).min(1.0);
        exp((Self::FIRST + ((above - 1) as f64 + between) / 4.0) * LN_2)
    }
}

/// Appends a word for each bucket, from the lowest random words to the highest. Together they keep the mean
/// of Poisson's distribution, and its variance but for the rarest counts.
fn pack_counts(words: &mut Vec<u32>, mean: f64) {
    let (mut count, mut chance) = (0u32, exp(-mean));
    // How much of the chance of this count is still to be given to a bucket.
    let mut left = chance;
    for bucket in 1..=BUCKETS {
        let mut room = 1.0 / BUCKETS as f64;
        let lowest = count;
        let (mut whole, mut sum, mut squares) = (0.0, 0.0, 0.0);
        loop {
            // The last one gets all that is left.
            let part = if bucket == BUCKETS { left } else { left.min(room) };
            let above = f64::from(count - lowest);
            whole += part;
            sum += part * above;
            squares += part * above * above;
            left -= part;
            room -= part;
            if left > 0.0 {
                break;
            }
            if f64::from(count) > mean && chance < 1e-12 {
                break;
            }
            count += 1;
            chance *= mean / f64::from(count);
            left = chance;
            if room <= 0.0 && bucket < BUCKETS {
                break;
            }
        }
        let above = sum / whole;
        words.push(two_counts(lowest, above, (squares / whole - above * above).max(0.0)));
    }
}

/// The word of a bucket with counts from `lowest` on: the lower of two that stand for all of them, how many
/// more the other one is, and the share of 2^20 that gets the lower one. `above` is the mean from `lowest`.
fn two_counts(lowest: u32, above: f64, variance: f64) -> u32 {
    let (mut least, mut best) = (f64::INFINITY, (0, 0, 0.0));
    for base in 0..=above as u32 {
        let above = above - f64::from(base);
        for step in (1..16u32).filter(|&step| f64::from(step) >= above) {
            let share = above / f64::from(step);
            let miss = (f64::from(step * step) * share * (1.0 - share) - variance).abs();
            if miss < least - 1e-12 {
                (least, best) = (miss, (base, step, share));
            }
        }
    }
    let (base, step, share) = best;
    let lower = ((1.0 - share) * f64::from(1 << 20)).round() as u32;
    // The whole share would take one bit more, so there is no other count then.
    let step = if lower == 1 << 20 { 0 } else { step };
    (lowest + base).min(255) | step << 8 | lower.min((1 << 20) - 1) << 12
}

/// The weight of the centre and of each step away from it, on either side.
struct Blur(Vec<u32>);

impl Blur {
    /// A Gaussian of this variance in squared steps, cut off where little is left of it and widened to make
    /// up for that. A narrow one becomes three weights, as so few can't follow the curve.
    fn new(variance: f64) -> Self {
        let whole = f64::from(WHOLE);
        if variance < 0.5 {
            let beside = (variance / 2.0 * whole).round() as u32;
            return Self(if beside == 0 { vec![WHOLE] } else { vec![WHOLE - 2 * beside, beside] });
        }
        let reach = ((2.5 * variance.sqrt()).ceil() as usize).clamp(2, MOST_REACH);
        let weights = |spread: f64| {
            let steps = 0..=reach;
            let falloff: Vec<_> =
                steps.map(|step| exp(-((step * step) as f64) / (2.0 * spread))).collect();
            let sum = falloff[0] + 2.0 * falloff[1..].iter().sum::<f64>();
            falloff.into_iter().map(|it| it / sum).collect::<Vec<_>>()
        };
        let (mut low, mut high) = (variance / 2.0, variance * 4.0);
        for _ in 0..30 {
            let middle = (low + high) / 2.0;
            let steps = weights(middle).into_iter().enumerate();
            let reached: f64 = steps.map(|(step, it)| (2 * step * step) as f64 * it).sum();
            if reached < variance {
                low = middle;
            } else {
                high = middle;
            }
        }
        let mut weights: Vec<_> =
            weights(low).into_iter().map(|it| (it * whole).round() as u32).collect();
        weights[0] = WHOLE - 2 * weights[1..].iter().sum::<u32>();
        Self(weights)
    }

    fn reach(&self) -> u32 {
        self.0.len() as u32 - 1
    }

    fn spread(&self, row: &[f64]) -> Vec<f64> {
        let reach = self.0.len() - 1;
        let mut wider = vec![0.0; row.len() + 2 * reach];
        for (at, value) in row.iter().enumerate() {
            for (step, to) in wider[at..=at + 2 * reach].iter_mut().enumerate() {
                *to += value * f64::from(self.0[step.abs_diff(reach)]) / f64::from(WHOLE);
            }
        }
        wider
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::kit::Body;
    use crate::stock::N500T;

    #[test]
    fn blurs_are_as_wide_as_asked_and_lose_nothing() {
        for variance in [0.0, 0.2, 0.49, 0.5, 0.9, 1.5, 3.0, 9.0, 20.0] {
            let Blur(weights) = Blur::new(variance);
            assert_eq!(weights[0] + 2 * weights[1..].iter().sum::<u32>(), WHOLE);
            let steps = weights.iter().enumerate();
            let reached: f64 = steps.map(|(at, &it)| (2 * at * at) as f64 * f64::from(it)).sum();
            assert!((reached / 4096.0 - variance).abs() <= 0.03 * variance + 1e-9, "{variance}");
        }
    }

    #[test]
    fn counts_have_the_mean_and_the_variance_of_poisson() {
        for mean in [0.002, 0.03, 0.4, 1.0, 3.7, 25.0, 170.0] {
            let mut words = Vec::new();
            pack_counts(&mut words, mean);
            assert_eq!(words.len(), BUCKETS);
            let (mut sum, mut squares) = (0.0, 0.0);
            for word in words {
                let (base, step) = (f64::from(word & 255), f64::from(word >> 8 & 15));
                let lower = f64::from(word >> 12) / f64::from(1 << 20);
                for (count, share) in [(base, lower), (base + step, 1.0 - lower)] {
                    sum += count * share / 64.0;
                    squares += count * count * share / 64.0;
                }
            }
            assert!((sum / mean - 1.0).abs() < 1e-3, "{sum}, not {mean}");
            let variance = squares - sum * sum;
            assert!((variance / mean - 1.0).abs() < 0.01, "{variance}, not {mean}");
        }
    }

    /// Whatever a DNG and a kit can come to, from the smallest photo with grain to the largest.
    #[test]
    fn has_room_for_every_format() {
        // A film as it is, and one whose grain has grown.
        for by in Body::ALL.iter().flat_map(|body| [1.0, 1.5].map(|by| by * body.coarseness())) {
            for pixels in [1000, 1530, 2040, 3060, 4080, 5500, 8192] {
                let tables = Tables::new(&N500T, pixels, by).unwrap();
                let pitch = 36_000.0 / f64::from(pixels) / by / f64::from(tables.samples());
                assert!((0.7..1.45).contains(&pitch), "{pitch} µm at {pixels} {by}");
                for layer in 0..3 {
                    let grids = &tables.words[AT_LAYERS + layer * LAYER_WORDS..][..4];
                    assert!(grids[0] > 0 && grids[2] > 0, "a grid without clouds: {grids:?}");
                }
            }
        }
    }
}
