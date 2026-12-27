//! The hot loop: develops one small square of a layer.

use std::ops::Range;

use super::film::{PHASES, PIXEL_PHASES, Region, SAMPLES};
use super::philox::{self, LANES};
use super::tables::{BANDS, SLAB_WEIGHTS, Stamps, band_floor, band_threshold};
use super::{ClassTables, Grain, Latent, Layer};
use crate::error::{Result, zeroed};

/// The last counter word that draws a band's crystal count. Pairs of crystals use the words from 0
/// up.
pub const COUNT_DRAW: u32 = u32::MAX;

/// Pixels to a 64-bit word of samples.
const WORD_PIXELS: u32 = 64 / SAMPLES;
/// Words in a row of a block's samples.
const WORDS: usize = (Block::SIDE / WORD_PIXELS) as usize;

/// Working memory for one block of any layer.
///
/// Samples are bits. The planes hold the block and a margin wide enough for every cell and cloud
/// that touches it, so nothing needs clipping.
pub struct Block<'a> {
    grain: &'a Grain,
    /// Pixels in the margin, a whole number of words.
    margin: u32,
    /// Side of the planes in pixels.
    side: u32,
    /// `p(h)` at every pixel of the planes, 0 where no crystal can matter.
    limits: Vec<u32>,
    /// The cells whose crystals can reach the block, and where the first of them is.
    cells: Vec<Cell>,
    corner: Corner,
    /// Dye in the slab being developed.
    dye: Vec<u64>,
    /// Which slabs cover each sample of the block, without the margin: the sum of their
    /// [`SLAB_WEIGHTS`]. A row of samples keeps bit `n` of its sums together in element `n`.
    covering: Vec<[[u64; WORDS]; 8]>,
    /// The developed block, in rows of [`Block::SIDE`].
    sums: Vec<u32>,
}

/// A crystal cell.
#[derive(Clone, Copy, Default)]
struct Cell {
    /// Its place on the film, as it goes into the counter.
    x: u32,
    y: u32,
    /// The highest limit at any pixel it touches.
    highest: u32,
}

/// The first of a block's cells and its near edges in the planes, in phases with 32 fractional
/// bits.
#[derive(Clone, Copy, Default)]
struct Corner {
    x: u32,
    y: u32,
    left: i64,
    top: i64,
}

impl<'a> Block<'a> {
    /// Pixels along each side of a block. Neighbours draw the cells on their shared edge twice, so
    /// small blocks waste work, and large ones outgrow the processor's caches.
    pub const SIDE: u32 = 64;

    pub fn new(grain: &'a Grain) -> Result<Self> {
        let scale = grain.scale;
        let reach = grain.layers.iter().map(|layer| layer.reach()).max().unwrap_or(0);
        // Room for the cells that hold reaching crystals, and for the clouds of those crystals.
        let margin = (2 * reach + scale.cell_pixels()).next_multiple_of(WORD_PIXELS);
        let side = Self::SIDE + 2 * margin;
        // As many as `find_cells` can list. In a tiny frame, a cloud's reach is far under a pixel.
        let classes = grain.layers.iter().flat_map(|layer| &layer.classes);
        let reach = classes.map(|class| class.stamps.reach()).max().unwrap_or(0) * PHASES;
        let cells = |pixels: u32| {
            let phases = Self::SIDE.min(pixels) * PIXEL_PHASES + 2 * reach;
            scale.cell_at(i64::from(phases)) as usize + 2
        };
        let cells = cells(grain.frame.width) * cells(grain.frame.height);

        Ok(Self {
            grain,
            margin,
            side,
            limits: zeroed((side * side) as usize)?,
            cells: zeroed(cells)?,
            corner: Corner::default(),
            dye: zeroed((side / WORD_PIXELS * side * SAMPLES) as usize)?,
            covering: zeroed((Self::SIDE * SAMPLES) as usize)?,
            sums: zeroed((Self::SIDE * Self::SIDE) as usize)?,
        })
    }

    /// Develops the pixels of `core`, which is at most [`Self::SIDE`] pixels wide and high.
    pub fn develop(&mut self, layer: Layer, latent: &Latent, core: Region) {
        let grain = self.grain;
        // The rows of samples in the core. Nothing reads the dye that lands above or below them.
        let rows = (core.height * SAMPLES) as usize;
        let stride = (self.side / WORD_PIXELS) as usize;
        let above = (self.margin * SAMPLES) as usize * stride;
        let dyed = above..above + rows * stride;
        self.covering[..rows].fill([[0; WORDS]; 8]);
        // The most that the slabs so far can add up to over a sample.
        let mut most = 0;
        let mut slabs = 0..;
        for (class, weight) in grain.layers[layer as usize].classes.iter().zip(SLAB_WEIGHTS) {
            self.expose(class, latent, core);
            self.find_cells(class, core);
            for slab in slabs.by_ref().take(class.slabs) {
                self.dye[dyed.clone()].fill(0);
                self.develop_slab(class, (layer as u32) << 8 | slab << 4);
                most += weight;
                self.stack_slab(dyed.clone(), weight, most);
            }
        }
        self.scan(layer, core);
    }

    /// The developed block, row by row. Each row starts with the pixels of the last core.
    pub fn rows(&self) -> &[[u32; Block::SIDE as usize]] {
        self.sums.as_chunks().0
    }

    /// Looks up how far the exposure develops crystals of `class` in and around `core`.
    fn expose(&mut self, class: &ClassTables, latent: &Latent, core: Region) {
        let frame = self.grain.frame;
        let reach = class.stamps.reach().div_ceil(SAMPLES);
        let near =
            |pixels: u32| (self.margin - reach) as usize..(self.margin + pixels + reach) as usize;
        let place = |start: u32, at: usize, size: u32| {
            mirror(i64::from(start) + at as i64 - i64::from(self.margin), size)
        };
        self.limits.fill(0);
        let rows = self.limits.chunks_exact_mut(self.side as usize).enumerate();
        for (row, limits) in rows.take(near(core.height).end).skip(near(core.height).start) {
            let codes = latent.row(place(core.y, row, frame.height));
            for column in near(core.width) {
                limits[column] = class
                    .development
                    .limit(codes[(place(core.x, column, frame.width) - latent.region.x) as usize]);
            }
        }
    }

    /// Lists the cells that hold crystals of `class` whose clouds can touch `core`.
    fn find_cells(&mut self, class: &ClassTables, core: Region) {
        let scale = self.grain.scale;
        let origin = [core.x, core.y]
            .map(|pixel| (i64::from(pixel) - i64::from(self.margin)) * i64::from(PIXEL_PHASES));
        let cells = |origin: i64, pixels: u32| {
            let reach = i64::from(class.stamps.reach() * PHASES);
            let start = origin + i64::from(self.margin * PIXEL_PHASES);
            let end = start + i64::from(pixels * PIXEL_PHASES);
            scale.cell_at(start - reach)..=scale.cell_at(end + reach)
        };
        let edge = |origin: i64, cell: i32| scale.cell_edge(cell) - (origin << 32);
        let (columns, rows) = (cells(origin[0], core.width), cells(origin[1], core.height));
        self.corner = Corner {
            x: *columns.start() as u32,
            y: *rows.start() as u32,
            left: edge(origin[0], *columns.start()),
            top: edge(origin[1], *rows.start()),
        };
        self.cells.clear();
        let room = self.cells.capacity();
        for y in rows {
            for x in columns.clone() {
                let highest = self.highest_limit(edge(origin[0], x), edge(origin[1], y));
                self.cells.push(Cell { x: x as u32, y: y as u32, highest });
            }
        }
        debug_assert_eq!(self.cells.capacity(), room, "more cells than there was room for");
    }

    /// The highest limit at any pixel under the cell that starts at `left` and `top`.
    fn highest_limit(&self, left: i64, top: i64) -> u32 {
        let pixels = |edge: i64| {
            let first = (edge >> 32) as u32 / PIXEL_PHASES;
            first as usize..(first + self.grain.scale.cell_pixels()) as usize
        };
        let rows = self.limits.chunks_exact(self.side as usize);
        rows.skip(pixels(top).start)
            .take(pixels(top).len())
            .flat_map(|row| &row[pixels(left)])
            .copied()
            .max()
            .unwrap_or(0)
    }

    /// Draws every developed crystal of one slab into `dye`, over what is there.
    fn develop_slab(&mut self, class: &ClassTables, identity: u32) {
        let Self { grain, side, limits, cells, corner, dye, .. } = self;
        let mut film = Film { stamps: &class.stamps, limits, side: *side, dye };
        let brightest = cells.iter().map(|cell| cell.highest).max().unwrap_or(0);
        let mut run = Run::new(*corner);
        for band in (0..BANDS).take_while(|&band| band_floor(band) < brightest) {
            let mut lit = cells.iter().filter(|cell| band_floor(band) < cell.highest);
            loop {
                let mut near = [Cell::default(); LANES];
                let mut found = 0;
                for (near, cell) in near.iter_mut().zip(&mut lit) {
                    *near = *cell;
                    found += 1;
                }
                if found == 0 {
                    break;
                }
                let counters = [
                    near.map(|cell| cell.x),
                    near.map(|cell| cell.y),
                    [identity | band; LANES],
                    [COUNT_DRAW; LANES],
                ];
                let [draws, ..] = philox::draw_lanes(&counters, grain.key);
                for (cell, draw) in near[..found].iter().zip(draws) {
                    let count = class.counts.select(band, draw);
                    for index in (0..count).step_by(2) {
                        run.push(cell, identity | band, index / 2, index + 1 < count);
                        if run.filled == LANES {
                            run.develop(grain, &mut film);
                        }
                    }
                }
            }
        }
        if run.filled > 0 {
            run.develop(grain, &mut film);
        }
    }

    /// Adds the slab whose dye is `dyed` to the samples it covers, none of which can then hold over
    /// `most`.
    fn stack_slab(&mut self, dyed: Range<usize>, weight: usize, most: usize) {
        let stride = (self.side / WORD_PIXELS) as usize;
        let left = (self.margin / WORD_PIXELS) as usize;
        // Fast and medium slabs never fill the low four bits, so slow ones start with no carry from
        // them. The bits from here on are still 0 and stay so.
        let used = most.ilog2() as usize + 1;
        for (covering, dye) in self.covering.iter_mut().zip(self.dye[dyed].chunks(stride)) {
            for bit in (0..8).filter(|bit| weight >> bit & 1 == 1) {
                let mut carry = [0; WORDS];
                carry.copy_from_slice(&dye[left..left + WORDS]);
                for sums in &mut covering[bit..used] {
                    for (sum, carry) in sums.iter_mut().zip(&mut carry) {
                        (*sum, *carry) = (*sum ^ *carry, *sum & *carry);
                    }
                }
            }
        }
    }

    /// Adds up the transmittance of each pixel's samples.
    fn scan(&mut self, layer: Layer, core: Region) {
        let transmittance = &self.grain.layers[layer as usize].transmittance;
        let (rows, _) = self.covering.as_chunks_mut::<{ SAMPLES as usize }>();
        let (sums, _) = self.sums.as_chunks_mut::<{ Block::SIDE as usize }>();
        for (rows, sums) in rows.iter_mut().zip(sums).take(core.height as usize) {
            sums.fill(0);
            for planes in rows {
                transpose(planes);
                for plane in planes {
                    for (word, sums) in plane.iter().zip(sums.as_chunks_mut::<4>().0) {
                        for (sum, slabs) in
                            sums.iter_mut().zip(word.to_le_bytes().as_chunks::<2>().0)
                        {
                            *sum +=
                                transmittance.through(slabs[0]) + transmittance.through(slabs[1]);
                        }
                    }
                }
            }
        }
    }
}

/// What a crystal needs to know of the block around it to develop.
struct Film<'a> {
    stamps: &'a Stamps,
    limits: &'a [u32],
    side: u32,
    dye: &'a mut [u64],
}

/// Crystals drawn together, two from each counter.
struct Run {
    filled: usize,
    counters: [[u32; LANES]; 4],
    /// All ones where the second crystal of a counter does not exist.
    spare: [u32; LANES],
    corner: Corner,
}

impl Run {
    fn new(corner: Corner) -> Self {
        Self { filled: 0, counters: [[0; LANES]; 4], spare: [0; LANES], corner }
    }

    #[inline(always)]
    fn push(&mut self, cell: &Cell, identity: u32, pair: u32, both: bool) {
        let lane = self.filled;
        for (words, word) in self.counters.iter_mut().zip([cell.x, cell.y, identity, pair]) {
            words[lane] = word;
        }
        self.spare[lane] = if both { 0 } else { u32::MAX };
        self.filled += 1;
    }

    /// Covers the samples under the dye clouds of the crystals that develop, and starts again.
    fn develop(&mut self, grain: &Grain, film: &mut Film) {
        let Self { filled, counters, spare, corner } = &*self;
        let words = philox::draw_lanes(counters, grain.key);
        let [columns, rows, identities, _] = counters;
        // The phase of a crystal some units into a cell, from the first cell of its row or column.
        let phase = |edge: i64, cells: u32, units: u32| {
            (grain.scale.place(edge, cells << 16 | units) >> 32) as u32
        };
        for (place, threshold, spare) in
            [(&words[0], &words[1], &[0; LANES]), (&words[2], &words[3], spare)]
        {
            let mut crystals = Crystals::default();
            for lane in 0..LANES {
                let column = columns[lane].wrapping_sub(corner.x);
                let row = rows[lane].wrapping_sub(corner.y);
                crystals.x[lane] = phase(corner.left, column, place[lane] >> 16);
                crystals.y[lane] = phase(corner.top, row, place[lane] & 0xFFFF);
                let band = identities[lane] % BANDS;
                crystals.thresholds[lane] = band_threshold(band, threshold[lane]) | spare[lane];
            }
            film.develop(*filled, &crystals);
        }
        self.filled = 0;
    }
}

/// Phases in a block's planes, and development thresholds.
#[derive(Default)]
struct Crystals {
    x: [u32; LANES],
    y: [u32; LANES],
    thresholds: [u32; LANES],
}

impl Film<'_> {
    /// Covers the samples under the dye clouds of the first `count` crystals that develop.
    ///
    /// Kept out of line so that the small loops over a cloud's rows get enough registers.
    #[inline(never)]
    fn develop(&mut self, count: usize, crystals: &Crystals) {
        // Listing the crystals first avoids a branch that a processor cannot predict.
        let mut developed = [0; LANES];
        let mut found = 0;
        for lane in 0..count.min(LANES) {
            let (x, y) = (crystals.x[lane], crystals.y[lane]);
            let limit = self.limits[(y / PIXEL_PHASES * self.side + x / PIXEL_PHASES) as usize];
            developed[found % LANES] = lane;
            found += usize::from(crystals.thresholds[lane] < limit);
        }

        let stamps = self.stamps;
        let stride = (self.side / WORD_PIXELS) as usize;
        for &lane in &developed[..found] {
            let (x, y) = (crystals.x[lane % LANES], crystals.y[lane % LANES]);
            let (left, top) = (x / PHASES - stamps.before, y / PHASES - stamps.before);
            let shift = left % 64;
            let first = top as usize * stride + (left / 64) as usize;
            for part in 0..stamps.parts {
                let rows = stamps.rows(x % PHASES, y % PHASES, part);
                let mut word = first + part;
                for bits in rows {
                    self.dye[word] |= bits << shift;
                    self.dye[word + 1] |= bits >> 1 >> (63 - shift);
                    word += stride;
                }
            }
        }
    }
}

/// Turns bit `n` of the samples in element `n` into a byte for each sample. The samples of a word
/// end up in the same byte of all eight elements, one in each.
fn transpose(planes: &mut [[u64; WORDS]; 8]) {
    // Every byte column is an 8 x 8 bit matrix, transposed by swapping ever smaller squares across
    // its diagonal.
    for (distance, mask) in
        [(4, 0x0F0F_0F0F_0F0F_0F0F), (2, 0x3333_3333_3333_3333), (1, 0x5555_5555_5555_5555)]
    {
        for low in (0..8).filter(|plane| plane & distance == 0) {
            let [low, high] = planes.get_disjoint_mut([low, low + distance]).unwrap();
            for (low, high) in low.iter_mut().zip(high) {
                let swap = (*low >> distance ^ *high) & mask;
                *high ^= swap;
                *low ^= swap << distance;
            }
        }
    }
}

/// Reflects a coordinate that has left the frame back inside, repeating the edge pixel.
pub(super) fn mirror(at: i64, size: u32) -> u32 {
    let size = i64::from(size);
    if (0..size).contains(&at) {
        return at as u32;
    }
    let at = at.rem_euclid(2 * size);
    at.min(2 * size - 1 - at) as u32
}
