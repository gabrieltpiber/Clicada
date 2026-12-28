//! Prototype B: one-bit dye disks as in the engine, but in twice as many sizes, with the larger
//! crystals faster than the smaller ones.

use std::f64::consts::{LN_10, PI};

use clicada_engine::dng::Area;
use clicada_engine::film::CLEAR;
use clicada_engine::stock::{N500T, SLABS};

use crate::response::{Counts, Crowd, POPULATIONS, Response, Speed, level};
use crate::tiles::{Draws, Exposed, Kernel};

/// Samples along a side of a pixel, like the engine's.
const SAMPLES: usize = 16;
const WORD_PIXELS: usize = 64 / SAMPLES;
/// Positions of a crystal's centre between two samples, along each axis.
const PHASES: usize = 8;
/// What a covering slab of each class adds to a sample's byte. The engine packs them the same way.
const WEIGHTS: [u64; 3] = [1, SLABS[0] as u64 + 1, 16];

pub struct Disks {
    seed: u64,
    layers: [Layer; 3],
    /// Pixels that the largest disk reaches.
    reach: usize,
    /// Pixels around a tile, in whole words.
    margin: usize,
    /// The bits of a byte, each in a byte of its own.
    spread: [u64; 256],
}

struct Layer {
    kinds: Vec<Kind>,
    /// Light through a sample, by the sum of the weights over it.
    through: [u32; 256],
}

struct Kind {
    slabs: usize,
    weight: u64,
    stamps: Stamps,
    /// Crystals in a pixel of one slab.
    counts: Counts,
}

/// The samples under a disk as rows of bits, for each phase of its centre.
struct Stamps {
    /// Samples from the first to the centre's own.
    before: usize,
    size: usize,
    rows: Vec<u64>,
    /// Samples covered on average.
    area: f64,
}

pub struct Scratch {
    dye: Vec<u64>,
    /// A byte for each sample of the tile.
    covering: Vec<u64>,
}

impl Disks {
    pub fn new(seed: u64, pixel_um: f64) -> Self {
        let layers = std::array::from_fn(|layer| Layer::new(layer, pixel_um));
        let kinds = layers.iter().flat_map(|layer| &layer.kinds);
        let reach = kinds.map(|kind| kind.stamps.reach()).max().unwrap();
        // Crystals lie up to one reach outside a tile, their dye up to two. Stamps write one word more.
        let margin = (2 * reach).next_multiple_of(WORD_PIXELS) + WORD_PIXELS;
        let bits = |byte: usize| (0..8).map(|bit| (byte as u64 >> bit & 1) << (8 * bit)).sum();
        Self { seed, layers, reach, margin, spread: std::array::from_fn(bits) }
    }

    fn side(&self) -> usize {
        Self::TILE + 2 * self.margin
    }
}

impl Layer {
    fn new(layer: usize, pixel_um: f64) -> Self {
        let response = Response::new(layer, Speed::BySize);
        let kinds = (0..POPULATIONS).map(|at| {
            let population = response.populations[at];
            let class = population.class;
            let stamps = Stamps::new(class.radius / pixel_um * SAMPLES as f64);
            // As many as cover what round disks would.
            let coverage = class.crystals * PI * class.radius * class.radius;
            let crystals = coverage * (SAMPLES * SAMPLES) as f64 / stamps.area;
            let crowds = response
                .developed
                .iter()
                .map(|developed| Crowd { mean: crystals * developed[at], evenness: 1.0 });
            let counts = Counts::new(crowds);
            Kind { slabs: population.slabs, weight: WEIGHTS[population.rank], stamps, counts }
        });
        let densities = N500T.layers[layer].classes.map(|class| class.density);
        let through = std::array::from_fn(|byte| {
            let fast_slabs = SLABS[0] + 1;
            let slabs = [byte % 16 % fast_slabs, byte % 16 / fast_slabs, byte / 16];
            let density: f64 = slabs.iter().zip(densities).map(|(&n, d)| n as f64 * d).sum();
            ((-LN_10 * density).exp() * f64::from(CLEAR) / (SAMPLES * SAMPLES) as f64) as u32
        });
        Self { kinds: kinds.collect(), through }
    }
}

impl Stamps {
    /// For a radius in samples.
    fn new(radius: f64) -> Self {
        let before = radius.ceil() as usize;
        let size = 2 * before + 2;
        assert!(size <= 64, "a disk of {size} samples is too wide for a word");
        let mut rows = vec![0; PHASES * PHASES * size];
        for (at, row) in rows.iter_mut().enumerate() {
            let (phase, y) = (at / size, at % size);
            let from_centre = |sample: usize, phase: usize| {
                sample as f64 - before as f64 - (phase as f64 + 0.5) / PHASES as f64
            };
            let dy = from_centre(y, phase / PHASES);
            for x in 0..size {
                let dx = from_centre(x, phase % PHASES);
                *row |= u64::from(dx * dx + dy * dy <= radius * radius) << x;
            }
        }
        let covered: u32 = rows.iter().map(|row| row.count_ones()).sum();
        let area = f64::from(covered) / (PHASES * PHASES) as f64;
        Self { before, size, rows, area }
    }

    /// Pixels between a crystal and the furthest that its dye can lie.
    fn reach(&self) -> usize {
        (self.size - self.before).div_ceil(SAMPLES)
    }
}

impl Kernel for Disks {
    const TILE: usize = 64;
    type Scratch = Scratch;

    fn scratch(&self) -> Scratch {
        Scratch {
            dye: vec![0; self.side() / WORD_PIXELS * self.side() * SAMPLES],
            covering: vec![0; Self::TILE * SAMPLES * Self::TILE * SAMPLES / 8],
        }
    }

    fn reach(&self) -> usize {
        self.reach
    }

    fn develop(&self, scratch: &mut Scratch, exposed: &Exposed, tile: Area, sums: &mut [u32]) {
        const ROW_WORDS: usize = Disks::TILE * SAMPLES / 8;
        let Scratch { dye, covering } = scratch;
        let layer = &self.layers[exposed.layer];
        let stride = self.side() / WORD_PIXELS;
        covering.fill(0);
        let slabs = layer.kinds.iter().flat_map(|kind| std::iter::repeat_n(kind, kind.slabs));
        for (slab, kind) in slabs.enumerate() {
            dye.fill(0);
            self.develop_slab(dye, kind, slab, exposed, tile);
            let dyed = dye[self.margin * SAMPLES * stride..].chunks_exact(stride);
            for (covering, dye) in covering.as_chunks_mut::<ROW_WORDS>().0.iter_mut().zip(dyed) {
                let words = &dye[self.margin / WORD_PIXELS..][..Self::TILE / WORD_PIXELS];
                for (eight, word) in covering.as_chunks_mut::<8>().0.iter_mut().zip(words) {
                    for (sum, byte) in eight.iter_mut().zip(word.to_le_bytes()) {
                        *sum += self.spread[usize::from(byte)] * kind.weight;
                    }
                }
            }
        }
        let rows = covering.as_chunks::<ROW_WORDS>().0.as_chunks::<SAMPLES>().0;
        for (sums, rows) in sums.chunks_mut(tile.width).zip(rows) {
            sums.fill(0);
            for row in rows {
                for (sum, samples) in sums.iter_mut().zip(row.as_chunks::<2>().0) {
                    let samples = samples.iter().flat_map(|word| word.to_le_bytes());
                    *sum += samples.map(|slabs| layer.through[usize::from(slabs)]).sum::<u32>();
                }
            }
        }
    }
}

impl Disks {
    fn develop_slab(
        &self,
        dye: &mut [u64],
        kind: &Kind,
        slab: usize,
        exposed: &Exposed,
        tile: Area,
    ) {
        let stride = self.side() / WORD_PIXELS;
        let Stamps { before, size, rows, .. } = &kind.stamps;
        let reach = kind.stamps.reach();
        let near = |pixels: usize| self.margin - reach..self.margin + pixels + reach;
        let identity = (exposed.layer * 256 + slab) as u32;
        for row in near(tile.height) {
            let y = (tile.top + row) as i32 - self.margin as i32;
            for column in near(tile.width) {
                let x = (tile.left + column) as i32 - self.margin as i32;
                let draws = Draws::new(self.seed, identity, x, y);
                let level = level(exposed.code(x, y), draws.dither);
                for crystal in 0..kind.counts.select(level, draws.count) {
                    // In phases from the pixel's corner.
                    let [px, py] =
                        draws.place(crystal).map(|at| (at as usize * SAMPLES * PHASES) >> 16);
                    let phase = py % PHASES * PHASES + px % PHASES;
                    let left = column * SAMPLES + px / PHASES - before;
                    let top = row * SAMPLES + py / PHASES - before;
                    let shift = left % 64;
                    let mut word = top * stride + left / 64;
                    for bits in &rows[phase * size..][..*size] {
                        dye[word] |= bits << shift;
                        dye[word + 1] |= bits >> 1 >> (63 - shift);
                        word += stride;
                    }
                }
            }
        }
    }
}
