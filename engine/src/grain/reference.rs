//! The kernel's definition, written to be read rather than run fast: every crystal of every band
//! tested against every sample near it. The production path must return the same integers.
//!
//! It works out positions, borders and dye for itself. It shares Philox, the tables of counts and
//! thresholds, and `exp` with the kernel, so it cannot catch a mistake in those. Published vectors
//! check Philox, and `tests/stock` checks what the tables add up to against the formulas.

use std::f64::consts::LN_10;

use super::block::COUNT_DRAW;
use super::film::Region;
use super::philox::draw;
use super::tables::{BANDS, band_threshold};
use super::{Grain, Layer};
use crate::math::exp;
use crate::stock::{SLABS, Stock};

/// Film units along a cell.
const CELL: i64 = 1 << 16;
/// Phases between two samples.
const PHASES: i64 = 32;
/// Samples along a pixel.
const SAMPLES: i64 = 16;

/// Develops `region` under the exposure that `code` gives for a column and row of the frame.
pub fn develop(
    grain: &Grain,
    stock: &Stock,
    layer: Layer,
    code: impl Fn(u32, u32) -> u16,
    region: Region,
) -> Vec<u32> {
    let width = region.width as usize * SAMPLES as usize;
    let height = region.height as usize * SAMPLES as usize;
    let origin = [region.x, region.y].map(|pixel| i64::from(pixel) * SAMPLES);
    let emulsion = &stock.layers[layer as usize];

    // Phases to a film unit, with 32 fractional bits: 36 mm of film along the frame's long side.
    let long_side = i128::from(grain.frame.width.max(grain.frame.height));
    let scale = (long_side * i128::from(SAMPLES * PHASES) * (1 << 32)) / (36_000 * 2048);
    let phase = |unit: i64| ((i128::from(unit) * scale) >> 32) as i64;

    let mut slabs_over = vec![[0u32; 3]; width * height];
    let mut slab = 0;
    for class in 0..3 {
        let tables = &grain.layers[layer as usize].classes[class];
        // In phases, and in samples rounded up.
        let radius = emulsion.classes[class].radius * 2048.0 * scale as f64 / 2f64.powi(32);
        let reach = (radius / PHASES as f64).ceil() as i64 + 1;
        // One cell more on each side than can matter.
        let cells = |origin: i64, samples: usize| {
            let cell = |sample: i64| {
                (i128::from(sample * PHASES) << 32).div_euclid(i128::from(CELL) * scale) as i32
            };
            cell(origin - reach) - 1..=cell(origin + samples as i64 + reach) + 1
        };
        for _ in 0..SLABS[class] {
            let mut dye = vec![false; width * height];
            for cell_y in cells(origin[1], height) {
                for cell_x in cells(origin[0], width) {
                    for band in 0..BANDS {
                        let identity = (layer as u32) << 8 | slab << 4 | band;
                        let counter = |index| [cell_x as u32, cell_y as u32, identity, index];
                        let count =
                            tables.counts.select(band, draw(counter(COUNT_DRAW), grain.key)[0]);
                        for index in 0..count {
                            // Each draw holds two crystals of two words each.
                            let words = draw(counter(index / 2), grain.key);
                            let [place, threshold] =
                                [0, 1].map(|n| words[index as usize % 2 * 2 + n]);
                            let units = [place >> 16, place & 0xFFFF].map(i64::from);
                            let centre = [
                                phase(i64::from(cell_x) * CELL + units[0]),
                                phase(i64::from(cell_y) * CELL + units[1]),
                            ];
                            let [near_x, near_y] =
                                [(centre[0], origin[0], width), (centre[1], origin[1], height)]
                                    .map(|(phase, origin, samples)| {
                                        let sample = phase.div_euclid(PHASES) - origin;
                                        (sample - reach).clamp(0, samples as i64) as usize
                                            ..(sample + reach + 1).clamp(0, samples as i64) as usize
                                    });
                            if near_x.is_empty() || near_y.is_empty() {
                                continue;
                            }
                            let [pixel_x, pixel_y] =
                                centre.map(|phase| phase.div_euclid(SAMPLES * PHASES));
                            let code = code(
                                reflect(pixel_x, grain.frame.width),
                                reflect(pixel_y, grain.frame.height),
                            );
                            if band_threshold(band, threshold) >= tables.development.limit(code) {
                                continue;
                            }
                            for row in near_y {
                                for column in near_x.clone() {
                                    let distance = |sample: usize, origin: i64, centre: i64| {
                                        ((sample as i64 + origin) * PHASES - centre) as f64
                                    };
                                    let across = distance(column, origin[0], centre[0]);
                                    let down = distance(row, origin[1], centre[1]);
                                    dye[row * width + column] |=
                                        across * across + down * down <= radius * radius;
                                }
                            }
                        }
                    }
                }
            }
            for (slabs, dye) in slabs_over.iter_mut().zip(dye) {
                slabs[class] += u32::from(dye);
            }
            slab += 1;
        }
    }

    let mut sums = vec![0; region.pixels()];
    for (index, slabs) in slabs_over.into_iter().enumerate() {
        let density: f64 = slabs
            .iter()
            .zip(&emulsion.classes)
            .map(|(&slabs, class)| f64::from(slabs) * class.density)
            .sum();
        let pixel = index / width / SAMPLES as usize * region.width as usize
            + index % width / SAMPLES as usize;
        sums[pixel] += (exp(-LN_10 * density) * f64::from(1 << 22)).round() as u32;
    }
    sums
}

/// Film past the frame's edge sees the exposure mirrored there, edge pixel first.
fn reflect(mut at: i64, size: u32) -> u32 {
    let size = i64::from(size);
    while !(0..size).contains(&at) {
        at = if at < 0 { -1 - at } else { 2 * size - 1 - at };
    }
    at as u32
}
