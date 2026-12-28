//! A second kernel for grain: soft clouds of dye that add up, on samples about a micrometre apart, seen by a
//! scanner with a soft aperture.
//!
//! [`Developer`](super::Developer) strews crystals of three sizes whose dye is a hard disk. Here each layer
//! has six sizes, and the larger ones are faster. Clouds are Gaussians, and light passes all that lie over each
//! other. The tone and the granularity at 48 µm are those of the stock. What is simplified:
//!
//! - **Counts instead of crystals.** Each cell of a grid draws how many clouds it gets, which is the same as
//!   strewing them at random. Their centres are rounded to a sample, or to three for wide clouds.
//! - **Coupler.** The more light a pixel had, the more clouds it gets and the less dye is in each. That
//!   stands in for the coupler that they compete for, and keeps bright areas as smooth as film.
//! - **Sizes.** How far they lie apart in a class, and how soft a cloud is, are guesses.
//! - **Scanner.** Its aperture and the light that strays in it work on whole pixels.
//!
//! All of it is integers, so the processor and any GPU get the very same sums. As in the other kernel, only
//! the seed and the place on the film decide what a cell draws, so any part of a photo has the grain of the
//! whole.

mod emulsion;
pub mod gpu;
mod kernel;
pub mod spirv;
mod tables;
#[cfg(test)]
mod tests;

use std::result;
use std::sync::{Arc, Mutex};

use super::block::mirror;
use super::{Latent, Region};
use crate::cache::Cache;
use crate::error::{Result, zeroed};
use crate::stock::Stock;
use crate::workers::share_until;
use kernel::{Job, Scratch};
use tables::{COARSE, Tables};

/// Places count from so many pixels outside the frame, so that they never are negative.
const BIAS: u32 = 96;

/// Two of them take 5 MB, enough to go back and forth between two formats.
static TABLES: Cache<(Stock, u32, u64), Tables, 2> = Cache::new();

/// The grain of one photograph.
#[derive(Clone)]
pub struct Clouds {
    frame: Region,
    key: [u32; 2],
    tables: Arc<Tables>,
}

impl Clouds {
    /// Grain for a frame of `width` x `height` pixels, `by` times as coarse as on 35 mm film. The same seed
    /// always gives the same clouds.
    ///
    /// # Panics
    ///
    /// If a side is not between 1 and 8192 pixels, or the long one is under 1000.
    pub fn new(stock: &Stock, by: f64, seed: u64, width: u32, height: u32) -> Result<Self> {
        let long_side = width.max(height);
        assert!(
            width.min(height) > 0 && (1000..=crate::dng::MAX_SIDE).contains(&long_side),
            "no film of {width} x {height}"
        );
        let key = (*stock, long_side, by.to_bits());
        let tables = TABLES.get(key, || Tables::new(stock, long_side, by))?;
        let frame = Region { x: 0, y: 0, width, height };
        Ok(Self { frame, key: [seed as u32, (seed >> 32) as u32], tables })
    }

    pub fn frame(&self) -> Region {
        self.frame
    }

    /// How far outside an area the latent can be needed to develop it, in pixels.
    pub fn reach(&self) -> u32 {
        self.tables.grain_reach + self.tables.scan_reach
    }

    /// Samples along a side of a pixel.
    pub fn samples(&self) -> u32 {
        self.tables.samples()
    }
}

/// The light on one area, as words that the processor and `clouds.comp` read alike: a header, then the codes
/// of the red, the green and the blue layer. Those go on beyond the frame like in a mirror.
///
/// Its memory is there from the start, so that running out of it can't stop a photo halfway.
pub struct Exposure {
    words: Vec<u32>,
    room: usize,
}

const HEADER_WORDS: usize = 16;
const AT_KEY: usize = 0;
/// The width and height of the area with all pixels around it that the scanner mixes in: the held ones.
const AT_HELD: usize = 2;
/// Words in a row of codes, and how many pixels those begin before the held ones.
const AT_STRIDE: usize = 4;
const AT_PAD: usize = 5;
/// The first held pixel, counted with [`BIAS`].
const AT_ORIGIN: usize = 6;
const AT_AREA: usize = 8;
/// Where the codes of each layer begin.
const AT_CODES: usize = 10;
/// Where the shaders keep the light through the held pixels in their scratch buffer: after the coarse grid.
const AT_LIGHT: usize = 13;

impl Exposure {
    /// Has room for any area of `clouds` of up to this size.
    pub fn new(clouds: &Clouds, width: u32, height: u32) -> Result<Self> {
        let room = Self::size(clouds, width, height);
        let mut words = Vec::new();
        words.try_reserve_exact(room)?;
        Ok(Self { words, room })
    }

    fn size(clouds: &Clouds, width: u32, height: u32) -> usize {
        let [width, height] = [width, height].map(|side| (side + 2 * clouds.reach()) as usize);
        HEADER_WORDS + 3 * width.div_ceil(2) * height
    }

    pub fn words(&self) -> &[u32] {
        &self.words
    }

    /// The most [words](Self::words) there can be.
    pub fn room(&self) -> usize {
        self.room
    }

    /// Replaces it with the light on `area`.
    ///
    /// # Panics
    ///
    /// If the area is empty, leaves the frame or is larger than there is room for, or a latent doesn't hold
    /// it with a margin of [`Clouds::reach`], cut off where the frame ends.
    pub fn fill(&mut self, clouds: &Clouds, latents: [Latent; 3], area: Region) {
        assert!(area.width > 0 && area.height > 0, "{area:?} is empty");
        assert!(clouds.frame.contains(&area), "{area:?} leaves the frame");
        let size = Self::size(clouds, area.width, area.height);
        assert!(size <= self.room, "no room for {area:?}");
        let (reach, scan) = (clouds.reach(), clouds.tables.scan_reach);
        let held = [area.width, area.height].map(|side| side + 2 * scan);
        let origin = [area.x, area.y].map(|at| at + BIAS - scan);
        let [width, height] = [area.width, area.height].map(|side| side + 2 * reach);
        let stride = width.div_ceil(2);
        let codes = [0, 1, 2].map(|layer| HEADER_WORDS as u32 + layer * stride * height);
        let [across, down] = coarse_grid(clouds.samples(), origin, held).1;

        self.words.clear();
        self.words.resize(HEADER_WORDS, 0);
        for (at, pair) in [
            (AT_KEY, clouds.key),
            (AT_HELD, held),
            (AT_ORIGIN, origin),
            (AT_AREA, [area.width, area.height]),
        ] {
            self.words[at..][..2].copy_from_slice(&pair);
        }
        self.words[AT_STRIDE] = stride;
        self.words[AT_PAD] = clouds.tables.grain_reach;
        self.words[AT_CODES..][..3].copy_from_slice(&codes);
        self.words[AT_LIGHT] = across * down;
        let before = |start: u32| i64::from(start) - i64::from(reach);
        let frame = clouds.frame;
        for latent in latents {
            for y in before(area.y)..before(area.y) + i64::from(height) {
                let row = latent.row(mirror(y, frame.height));
                let code =
                    |x: i64| u32::from(row[(mirror(x, frame.width) - latent.region.x) as usize]);
                let end = before(area.x) + i64::from(width);
                self.words.extend((before(area.x)..end).step_by(2).map(|x| {
                    // The last pair of an odd row has nothing to its right.
                    code(x) | if x + 1 < end { code(x + 1) << 16 } else { 0 }
                }));
            }
        }
        debug_assert_eq!(self.words.len(), size);
    }
}

/// The first coarse cell for `size` pixels from `origin` on, and how many there are across and down. All
/// samples of theirs have a neighbour on either side.
fn coarse_grid(samples: u32, origin: [u32; 2], size: [u32; 2]) -> ([u32; 2], [u32; 2]) {
    let first = origin.map(|at| at * samples / COARSE - 1);
    let last = [0, 1].map(|axis| ((origin[axis] + size[axis]) * samples - 1) / COARSE + 1);
    (first, [last[0] - first[0] + 1, last[1] - first[1] + 1])
}

/// The most coarse cells across and down that `size` pixels can need, wherever they are.
fn coarse_room(samples: u32, size: [u32; 2]) -> [u32; 2] {
    // This origin is where a cell begins. From any other, they can touch one more.
    coarse_grid(samples, [BIAS; 2], size).1.map(|cells| cells + 1)
}

/// Rows that a thread scans at a time.
const SCAN_ROWS: u32 = 32;

/// Develops [`Clouds`] on the processor.
///
/// Like that of an [`Exposure`], all of its memory is there from the start.
pub struct CloudDeveloper {
    clouds: Clouds,
    /// The width and height of the largest area.
    room: [u32; 2],
    exposure: Exposure,
    /// The light through the held pixels of each layer.
    light: [Vec<u32>; 3],
    /// One for each thread.
    workers: Vec<Scratch>,
}

impl CloudDeveloper {
    /// For areas of up to `width` x `height` pixels.
    ///
    /// # Panics
    ///
    /// If `threads` is 0.
    pub fn new(clouds: &Clouds, width: u32, height: u32, threads: usize) -> Result<Self> {
        assert!(threads > 0, "no threads to develop on");
        // No area is larger than the frame.
        let [width, height] = [width.min(clouds.frame.width), height.min(clouds.frame.height)];
        let held = [width, height].map(|side| (side + 2 * clouds.tables.scan_reach) as usize);
        let light = || zeroed(held[0] * held[1]);
        let scratch = |_| Scratch::new(&clouds.tables, [width, height]);
        Ok(Self {
            clouds: clouds.clone(),
            room: [width, height],
            exposure: Exposure::new(clouds, width, height)?,
            light: [light()?, light()?, light()?],
            workers: (0..threads).map(scratch).collect::<Result<_>>()?,
        })
    }

    pub fn clouds(&self) -> &Clouds {
        &self.clouds
    }

    /// Develops `area` of the red, green and blue layer into `sums`, row by row. [`CLEAR`](super::CLEAR) is
    /// the most a pixel can reach. Runs `check_active` like [`super::Developer::develop`].
    ///
    /// # Panics
    ///
    /// Like [`Exposure::fill`], or if the area is wider or higher than there is room for, or if there isn't one
    /// sum for each pixel.
    pub fn develop_layers<E>(
        &mut self,
        latents: [Latent; 3],
        area: Region,
        sums: [&mut [u32]; 3],
        mut check_active: impl FnMut() -> result::Result<(), E>,
    ) -> result::Result<(), E> {
        assert!(sums.iter().all(|sums| sums.len() == area.pixels()), "one sum for each pixel");
        let [width, height] = self.room;
        assert!(area.width <= width && area.height <= height, "no room for {area:?}");
        check_active()?;
        let Self { clouds, exposure, light, workers, .. } = self;
        exposure.fill(clouds, latents, area);
        let job = Job { tables: &clouds.tables, given: &exposure.words };

        let [width, height] = job.held().map(|side| side as usize);
        let tile = job.tile();
        let (across, down) = (width.div_ceil(tile), height.div_ceil(tile));
        let planes = light.each_mut().map(Mutex::new);
        share_until(
            workers,
            0..3 * across * down,
            |scratch, job_at| {
                let (layer, at) = (job_at / (across * down), job_at % (across * down));
                let [x, y] = [at % across * tile, at / across * tile];
                let size = [tile.min(width - x), tile.min(height - y)];
                job.develop(scratch, layer, [x, y], size);
                let mut plane = planes[layer].lock().unwrap();
                for (row, from) in scratch.light.chunks(size[0]).enumerate() {
                    plane[(y + row) * width + x..][..size[0]].copy_from_slice(from);
                }
            },
            &mut check_active,
        )?;

        let rows = SCAN_ROWS as usize;
        // Only a few words for each part, however large the area is.
        let mut parts = Vec::new();
        for (light, sums) in light.iter().zip(sums) {
            let of_layer = sums.chunks_mut(rows * area.width as usize).enumerate();
            parts.extend(of_layer.map(|(at, sums)| (light, at * rows, sums)));
        }
        let scan = |scratch: &mut Scratch, (light, first, sums): (&Vec<u32>, usize, &mut [u32])| {
            job.scan(scratch, light, first, sums);
        };
        share_until(workers, parts.into_iter(), scan, check_active)
    }
}
