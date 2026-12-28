//! `clouds.comp` on the processor. It works on larger squares, which waste less on their margins, but does
//! the same to every cell.

use super::emulsion::LEVELS;
use super::tables::{
    AT_APERTURE, AT_APERTURE_REACH, AT_COARSE_MARGIN, AT_COARSE_SHAPES, AT_FACTOR, AT_FINE_MARGIN,
    AT_FINE_SHAPES, AT_HIGH, AT_LAYERS, AT_LOW, AT_SHAPES, AT_SHIFT, AT_STRAY, AT_STRAY_REACH,
    AT_STRAY_WEIGHTS, AT_WEIGHTS, BUCKETS, COARSE, DEEPEST, LAYER_KINDS, LAYER_WORDS, SHAPE_WORDS,
    Tables, WEIGHT_WORDS, WHOLE,
};
use super::{
    AT_AREA, AT_CODES, AT_HELD, AT_KEY, AT_ORIGIN, AT_PAD, AT_STRIDE, SCAN_ROWS, coarse_grid,
    coarse_room,
};
use crate::error::Result;

/// Samples along a side of the squares that a thread develops, about.
const TILE_SAMPLES: usize = 192;

/// What the kernel reads.
#[derive(Clone, Copy)]
pub struct Job<'a> {
    pub tables: &'a Tables,
    /// The words of an [`Exposure`](super::Exposure).
    pub given: &'a [u32],
}

/// Memory of one thread. Nothing here ever grows, as a thread that finds no memory takes the app down.
pub struct Scratch {
    /// What the last square lets through.
    pub light: Vec<u32>,
    fine: Vec<u32>,
    coarse: Vec<u32>,
    row: Row,
}

/// Memory for a row of cells, or for a blur.
struct Row {
    spare: Vec<u32>,
    codes: Vec<u32>,
    columns: Vec<u32>,
    hashes: Vec<u32>,
    draws: Vec<u32>,
    dyes: Vec<u32>,
}

fn reserved(room: usize) -> Result<Vec<u32>> {
    let mut words = Vec::new();
    words.try_reserve_exact(room)?;
    Ok(words)
}

impl Scratch {
    /// Has room for any square and any rows of an area of up to this size.
    pub fn new(tables: &Tables, area: [u32; 2]) -> Result<Self> {
        let (samples, scan) = (tables.samples(), tables.scan_reach);
        let held = area.map(|side| side + 2 * scan);
        let tile = held.map(|side| side.min(tile(tables) as u32));
        let margin = |at: usize| {
            let layers = tables.words[AT_LAYERS..].chunks(LAYER_WORDS).take(3);
            layers.map(|layer| layer[at]).max().unwrap_or(0)
        };
        let [fine_margin, coarse_margin] = [AT_FINE_MARGIN, AT_COARSE_MARGIN].map(margin);
        let fine = tile.map(|side| (side * samples + 2 * fine_margin) as usize);
        let coarse = coarse_room(samples, tile).map(|side| (side + 2 * coarse_margin) as usize);
        // Up to two samples before the square and two after it come with its coarse cells.
        let row = fine[0].max(coarse[0]).max((tile[0] * samples) as usize + 4);
        let [fine, coarse] = [fine, coarse].map(|[across, down]| across * down);
        let scanned = held[0] as usize * (area[1].min(SCAN_ROWS) + 2 * scan) as usize;
        Ok(Self {
            light: reserved(scanned.max((tile[0] * tile[1]) as usize))?,
            fine: reserved(scanned.max(fine))?,
            coarse: reserved(coarse)?,
            row: Row {
                spare: reserved(scanned.max(fine).max(coarse))?,
                codes: reserved(row)?,
                columns: reserved(row)?,
                hashes: reserved(row)?,
                draws: reserved(row)?,
                dyes: reserved(row)?,
            },
        })
    }

    /// How many words there is room for in each part.
    #[cfg(test)]
    pub fn room(&self) -> [usize; 9] {
        let Self { light, fine, coarse, row } = self;
        let Row { spare, codes, columns, hashes, draws, dyes } = row;
        [light, fine, coarse, spare, codes, columns, hashes, draws, dyes].map(Vec::capacity)
    }
}

/// Pixels along a side of the squares that a thread develops.
fn tile(tables: &Tables) -> usize {
    (TILE_SAMPLES / tables.samples() as usize).max(1)
}

/// Where a grid lies: its first cell, how many it has across and down, and samples along a side of each.
#[derive(Clone, Copy)]
struct Place {
    first: [u32; 2],
    size: [usize; 2],
    scale: u32,
}

impl Job<'_> {
    fn pair(&self, at: usize) -> [u32; 2] {
        [self.given[at], self.given[at + 1]]
    }

    /// Pixels across and down that the scan needs the light through.
    pub fn held(&self) -> [u32; 2] {
        self.pair(AT_HELD)
    }

    /// Pixels along a side of the squares to [develop](Self::develop).
    pub fn tile(&self) -> usize {
        tile(self.tables)
    }

    /// Develops the held pixels of a layer from `at` on into the scratch's `light`.
    pub fn develop(&self, scratch: &mut Scratch, layer: usize, at: [usize; 2], size: [usize; 2]) {
        let words = &self.tables.words;
        let samples = self.tables.samples();
        let record = &words[AT_LAYERS + layer * LAYER_WORDS..][..LAYER_WORDS];
        let [fine_shapes, margin, coarse_shapes, coarse_margin] =
            [AT_FINE_SHAPES, AT_FINE_MARGIN, AT_COARSE_SHAPES, AT_COARSE_MARGIN]
                .map(|at| record[at]);
        let shapes = &record[AT_SHAPES..].as_chunks::<SHAPE_WORDS>().0;
        let (wide, narrow) = shapes.split_at(coarse_shapes as usize);
        let origin = self.pair(AT_ORIGIN);
        let first = [origin[0] + at[0] as u32, origin[1] + at[1] as u32];

        let Scratch { light, fine, coarse, row } = scratch;
        let (cell, cells) = coarse_grid(samples, first, size.map(|side| side as u32));
        let wide_place = Place {
            first: cell.map(|cell| cell - coarse_margin),
            size: cells.map(|cells| (cells + 2 * coarse_margin) as usize),
            scale: COARSE,
        };
        self.draw(coarse, row, layer, wide, wide_place);
        let place = Place {
            first: first.map(|at| at * samples - margin),
            size: size.map(|side| side * samples as usize + 2 * margin as usize),
            scale: 1,
        };
        self.draw(fine, row, layer, &narrow[..fine_shapes as usize], place);

        let through: &[u32; 512] = words[AT_HIGH..].first_chunk().expect("the tables hold it");
        const { assert!(AT_LOW == AT_HIGH + 256) };
        light.clear();
        light.resize(size[0] * size[1], 0);
        let (samples, margin) = (samples as usize, margin as usize);
        let (width, wide_width) = (place.size[0], wide_place.size[0]);
        // The coarse cell over a sample, and which third of it that is in.
        let split = |axis: usize, sample: usize| {
            let at = first[axis] as usize * samples + sample;
            (at / 3 - wide_place.first[axis] as usize, at % 3)
        };
        let Row { columns: blended, codes: depths, .. } = row;
        blended.resize(wide_width, 0);
        let across = size[0] * samples;
        let (column, skipped) = split(0, 0);
        // Three samples for each cell from that column on, of which the first few are not wanted.
        depths.resize((skipped + across).next_multiple_of(3), 0);
        for y in 0..size[1] * samples {
            let (row, third) = split(1, y);
            let beside = [row - 1, row, row + 1][third];
            let near = &coarse[row * wide_width..][..wide_width];
            let far = &coarse[beside * wide_width..][..wide_width];
            for ((blended, near), far) in blended.iter_mut().zip(near).zip(far) {
                *blended = near * 2 + far;
            }
            let around = blended[column - 1..].windows(3);
            for (depths, around) in depths.as_chunks_mut::<3>().0.iter_mut().zip(around) {
                let twice = around[1] * 2;
                *depths = [twice + around[0], twice + around[1], twice + around[2]];
            }
            let depths = &mut depths[skipped..][..across];
            let fine = &fine[(y + margin) * width + margin..][..across];
            depths.iter_mut().zip(fine).for_each(|(depth, fine)| *depth += fine * 9);
            let light = &mut light[y / samples * size[0]..][..size[0]];
            for (light, depths) in light.iter_mut().zip(depths.chunks_exact(samples)) {
                let samples = depths.iter().map(|depth| {
                    let high = through[(depth >> 12).min(255) as usize];
                    (high * through[256 + ((depth >> 4) & 255) as usize]) >> 11
                });
                *light += samples.sum::<u32>();
            }
        }
        let (shift, factor) = (words[AT_SHIFT], u64::from(words[AT_FACTOR]));
        for light in light {
            *light = ((u64::from(*light << shift) * factor) >> 32) as u32;
        }
    }

    /// Draws `shapes` one after the other, and blurs all that is there after each.
    fn draw(
        &self,
        grid: &mut Vec<u32>,
        Row { spare, codes, columns, hashes, draws, dyes }: &mut Row,
        layer: usize,
        shapes: &[[u32; SHAPE_WORDS]],
        place: Place,
    ) {
        let [width, height] = place.size;
        grid.clear();
        grid.resize(width * height, 0);
        spare.resize(spare.len().max(width * height), 0);
        // The pixel under the centre of a cell, from the first one with a code.
        let origin = self.pair(AT_ORIGIN).map(|at| at - self.given[AT_PAD]);
        let pixel = |axis: usize, at: usize| {
            let centre = (place.first[axis] + at as u32) * place.scale + place.scale / 2;
            centre / self.tables.samples() - origin[axis]
        };
        columns.clear();
        columns.extend((0..width).map(|x| pixel(0, x)));
        codes.resize(width, 0);
        for row in [&mut *hashes, &mut *draws, &mut *dyes] {
            row.resize(width, 0);
        }

        let words = &self.tables.words;
        let stride = self.given[AT_STRIDE] as usize;
        let given = &self.given[self.given[AT_CODES + layer] as usize..];
        let mut inset = 0;
        for &[reach, counts, dye, kind] in shapes {
            let counts = &words[counts as usize..][..LEVELS * BUCKETS];
            let dye = &words[dye as usize..][..LEVELS];
            let mut last = None;
            for y in inset..height - inset {
                let row = pixel(1, y);
                if last != Some(row) {
                    last = Some(row);
                    let row = &given[row as usize * stride..][..stride];
                    for (code, column) in codes.iter_mut().zip(&*columns) {
                        *code = (row[(column >> 1) as usize] >> ((column & 1) << 4)) & 0xFFFF;
                    }
                }
                let across = inset..width - inset;
                let hashes = &mut hashes[across.clone()];
                let first = [place.first[0] + inset as u32, place.first[1] + y as u32];
                hash_row(hashes, self.pair(AT_KEY), kind / LAYER_KINDS as u32, first);
                let cells = &mut grid[y * width..][across.clone()];
                // Only the loop in the middle can't take several cells at once.
                let draws = &mut draws[..cells.len()];
                draws.iter_mut().zip(&*hashes).for_each(|(word, hash)| *word = draw(*hash, kind));
                let dyes = &mut dyes[..cells.len()];
                let drawn = draws.iter_mut().zip(&mut *dyes).zip(&*hashes).zip(&codes[across]);
                for (((word, dyes), hash), code) in drawn {
                    let level = ((code + (hash >> 25)) >> 7) as usize;
                    let entry = counts[level * BUCKETS + (*word >> 26) as usize];
                    let lower = (*word >> 6) & 0xF_FFFF < entry >> 12;
                    *word = (entry & 255) + if lower { 0 } else { (entry >> 8) & 15 };
                    *dyes = dye[level];
                }
                for ((cell, clouds), dye) in cells.iter_mut().zip(draws).zip(dyes) {
                    *cell = (*cell + (*clouds * *dye).min(DEEPEST)).min(DEEPEST);
                }
            }
            if reach > 0 {
                let weights = &words[AT_WEIGHTS + kind as usize * WEIGHT_WORDS..];
                blur(grid, spare, width, &weights[..=reach as usize], inset);
                inset += reach as usize;
            }
        }
    }

    /// Scans rows of the area from `first` on, out of the light through all held pixels of a layer.
    pub fn scan(&self, scratch: &mut Scratch, light: &[u32], first: usize, sums: &mut [u32]) {
        let words = &self.tables.words;
        let (width, reach) = (self.held()[0] as usize, self.tables.scan_reach as usize);
        let across = self.given[AT_AREA] as usize;
        let rows = sums.len() / across;
        let light = &light[first * width..][..(rows + 2 * reach) * width];
        let Scratch { light: sharp, fine: grid, row: Row { spare, .. }, .. } = scratch;
        grid.clear();
        grid.extend(light.iter().map(|light| (light >> 10).min(DEEPEST)));
        spare.resize(spare.len().max(grid.len()), 0);
        let aperture = words[AT_APERTURE_REACH] as usize;
        let stray = words[AT_STRAY_REACH] as usize;
        blur(grid, spare, width, &words[AT_APERTURE..][..=aperture], 0);
        sharp.clear();
        sharp.extend_from_slice(grid);
        blur(grid, spare, width, &words[AT_STRAY_WEIGHTS..][..=stray], aperture);
        let share = words[AT_STRAY];
        for (y, sums) in sums.chunks_exact_mut(across).enumerate() {
            let at = (y + reach) * width + reach;
            for ((sum, sharp), stray) in sums.iter_mut().zip(&sharp[at..]).zip(&grid[at..]) {
                *sum = ((sharp * (WHOLE - share) + stray * share + WHOLE / 2) >> 12) << 10;
            }
        }
    }
}

/// Blurs the cells that lie further than `inset` and the reach from every edge. The others become worthless.
fn blur(grid: &mut [u32], spare: &mut [u32], width: usize, weights: &[u32], inset: usize) {
    let reach = weights.len() - 1;
    let height = grid.len() / width;
    if reach == 0 {
        return;
    }
    let columns = inset + reach..width - inset - reach;
    // Neighbours are `step` apart in `from`.
    let gather = |to: &mut [u32], from: &[u32], at: usize, step: usize| {
        let count = to.len();
        for (to, from) in to.iter_mut().zip(&from[at..][..count]) {
            *to = from * weights[0] + WHOLE / 2;
        }
        for (away, weight) in weights.iter().enumerate().skip(1) {
            let line = |at: usize| &from[at..][..count];
            let pairs = line(at - away * step).iter().zip(line(at + away * step));
            for (to, (before, after)) in to.iter_mut().zip(pairs) {
                *to += (before + after) * weight;
            }
        }
        to.iter_mut().for_each(|to| *to >>= 12);
    };
    for y in inset..height - inset {
        let from = &grid[y * width..][..width];
        gather(&mut spare[y * width..][columns.clone()], from, columns.start, 1);
    }
    for y in inset + reach..height - inset - reach {
        let to = &mut grid[y * width..][columns.clone()];
        gather(to, spare, y * width + columns.start, width);
    }
}

/// A random word for each cell of a row, from which all kinds of clouds there draw. A loop of its own, so
/// that compilers take several cells at once.
fn hash_row(hashes: &mut [u32], key: [u32; 2], layer: u32, [first, y]: [u32; 2]) {
    let across = key[0] ^ layer.wrapping_mul(0x9E37_79B9);
    let down = y.wrapping_mul(0xC2B2_AE3D).wrapping_add(key[1]);
    for (x, hash) in (first..).zip(hashes) {
        let word = x.wrapping_mul(0x9E37_79B1).wrapping_add(across);
        let word = (word ^ (word >> 15)).wrapping_mul(0x85EB_CA77) ^ down;
        let word = (word ^ (word >> 13)).wrapping_mul(0x27D4_EB2F);
        *hash = word ^ (word >> 16);
    }
}

/// The random word of one kind of clouds in a cell.
#[inline(always)]
fn draw(hash: u32, kind: u32) -> u32 {
    let word = hash.wrapping_add((kind + 1).wrapping_mul(0x9E37_79B9));
    let word = (word ^ (word >> 16)).wrapping_mul(0x21F0_AAAD);
    let word = (word ^ (word >> 15)).wrapping_mul(0x735A_2D97);
    word ^ (word >> 15)
}
