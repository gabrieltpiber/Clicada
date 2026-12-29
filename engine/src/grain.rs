//! The crystal grain kernel: develops a latent exposure into dye, one layer at a time.
//!
//! Each colour layer is a stack of 16 thin slabs strewn with crystals. A crystal's position, size
//! and development threshold depend only on the photo's seed and where it lies on the film, so
//! exposure decides which crystals develop but never moves one. Developed crystals leave one-bit
//! disks of dye on 16 x 16 samples per pixel. The result is an integer for every pixel, and it is
//! the same however the frame is cut into regions or shared between threads.

mod block;
pub mod clouds;
mod film;
pub mod gpu;
mod philox;
#[cfg(test)]
mod reference;
mod tables;

use std::sync::{Arc, Mutex};

use crate::cache::Cache;
use crate::dng::MAX_SIDE;
use crate::error::Result;
use crate::stock::{self, CrystalClass, SLABS, Stock};
use crate::workers::share_until;
use block::Block;
#[cfg(test)]
pub(crate) use film::COARSEST;
pub(crate) use film::FILM_LENGTH;
use film::{CELL, SAMPLES, Scale};
pub use film::{HALF_FRAME_COARSENESS, MEDIUM_COARSENESS, Region, SUPER16_COARSENESS};
use tables::{Counts, Development, Stamps, Transmittance};

/// A colour layer of the film. The discriminant is part of every crystal's identity.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Layer {
    Red = 0,
    Green = 1,
    Blue = 2,
}

/// The sum [`Developer::develop`] gives a pixel with no dye at all: 256 samples of 22-bit one.
/// A pixel's density over the film base is `-log10(sum / CLEAR)`.
pub const CLEAR: u32 = 1 << 30;

/// One layer's exposure: a latent code for every pixel of a region, row by row.
///
/// Codes count 1/2048 stop up from 16 stops under 18% grey.
#[derive(Clone, Copy)]
pub struct Latent<'a> {
    region: Region,
    codes: &'a [u16],
    stride: usize,
}

impl<'a> Latent<'a> {
    /// Rows start `stride` codes apart, so the region can be part of a wider buffer.
    ///
    /// # Panics
    ///
    /// If the region is empty or `codes` ends before it does.
    pub fn new(region: Region, codes: &'a [u16], stride: usize) -> Self {
        let Region { width, height, .. } = region;
        assert!(width > 0 && height > 0, "{region:?} is empty");
        assert!(stride >= width as usize, "rows {stride} apart overlap in {region:?}");
        let last = codes.chunks(stride).nth(height as usize - 1);
        assert!(last.is_some_and(|row| row.len() >= width as usize), "no codes for all {region:?}");
        Self { region, codes, stride }
    }

    /// The codes of the region's row at `y` in the frame.
    fn row(&self, y: u32) -> &[u16] {
        let start = (y - self.region.y) as usize * self.stride;
        &self.codes[start..][..self.region.width as usize]
    }
}

/// The crystals of one photograph.
pub struct Grain {
    frame: Region,
    key: [u32; 2],
    scale: Scale,
    layers: Arc<[LayerTables; 3]>,
}

/// The tables for the stock and the long side of the frame. They take longer to work out than the
/// grain of a small region. For a photo of 12 MP they hold 3 MB, or 6 MB with the grain of Super 16
/// and 9 MB at the coarsest, so two of them are enough to go back and forth between a fine and a coarse look.
static TABLES: Cache<(Stock, u32), [LayerTables; 3], 2> = Cache::new();

struct LayerTables {
    classes: [ClassTables; 3],
    transmittance: Transmittance,
}

struct ClassTables {
    slabs: usize,
    counts: Counts,
    development: Development,
    stamps: Stamps,
}

impl Grain {
    /// Lays the crystals of `stock` over a frame of `width` x `height` pixels, whose long side
    /// spans 36 mm of film. The same seed always gives the same crystals.
    ///
    /// # Panics
    ///
    /// If a side is not between 1 and 8192 pixels, the most a DNG can have.
    pub fn new(stock: &Stock, seed: u64, width: u32, height: u32) -> Result<Self> {
        let sides = 1..=MAX_SIDE;
        assert!(sides.contains(&width) && sides.contains(&height), "no film of {width} x {height}");
        let long_side = width.max(height);
        let scale = Scale::new(long_side);
        let layers = TABLES.get((*stock, long_side), || LayerTables::of(stock, scale))?;
        let key = [seed as u32, (seed >> 32) as u32];
        Ok(Self { frame: Region { x: 0, y: 0, width, height }, key, scale, layers })
    }

    /// The part of the latent needed to develop `region`: crystals just outside it leave dye
    /// inside.
    ///
    /// # Panics
    ///
    /// If `region` is empty or leaves the frame.
    pub fn window(&self, layer: Layer, region: Region) -> Region {
        self.window_of(&self.layers[layer as usize], region)
    }

    fn window_of(&self, layer: &LayerTables, region: Region) -> Region {
        assert!(region.width > 0 && region.height > 0, "{region:?} is empty");
        assert!(self.frame.contains(&region), "{region:?} leaves the frame");
        let reach = layer.reach();
        let (x, y) = (region.x.saturating_sub(reach), region.y.saturating_sub(reach));
        let right = (region.x + region.width + reach).min(self.frame.width);
        let bottom = (region.y + region.height + reach).min(self.frame.height);
        Region { x, y, width: right - x, height: bottom - y }
    }

    /// How far a window reaches past its region at most, in pixels.
    fn reach(&self) -> u32 {
        self.layers.iter().map(LayerTables::reach).max().unwrap_or(0)
    }
}

impl LayerTables {
    /// The tables of the red, green and blue layer.
    fn of(stock: &Stock, scale: Scale) -> Result<[Self; 3]> {
        let class = |class: &CrystalClass, slabs| -> Result<ClassTables> {
            Ok(ClassTables {
                slabs,
                counts: Counts::new(class.crystals * CELL * CELL),
                development: Development::new(class)?,
                stamps: Stamps::new(class.radius, scale)?,
            })
        };
        let layer = |emulsion: &stock::Emulsion| -> Result<LayerTables> {
            let [fast, medium, slow] = &emulsion.classes;
            let classes =
                [class(fast, SLABS[0])?, class(medium, SLABS[1])?, class(slow, SLABS[2])?];
            Ok(LayerTables { classes, transmittance: Transmittance::new(emulsion) })
        };
        let [red, green, blue] = &stock.layers;
        Ok([layer(red)?, layer(green)?, layer(blue)?])
    }

    /// How far outside a region a crystal can lie and still leave dye inside, in pixels.
    fn reach(&self) -> u32 {
        let samples = self.classes.iter().map(|class| class.stamps.reach()).max();
        samples.unwrap_or(0).div_ceil(SAMPLES)
    }
}

/// Develops the grain of one photograph on several threads. It holds their working memory, so keep
/// it from one region to the next.
pub struct Developer<'a> {
    grain: &'a Grain,
    /// One for each thread.
    blocks: Vec<Block<'a>>,
}

impl<'a> Developer<'a> {
    /// # Panics
    ///
    /// If `threads` is 0.
    pub fn new(grain: &'a Grain, threads: usize) -> Result<Self> {
        assert!(threads > 0, "no threads to develop on");
        let mut blocks = Vec::new();
        blocks.try_reserve_exact(threads)?;
        for _ in 0..threads {
            blocks.push(Block::new(grain)?);
        }
        Ok(Self { grain, blocks })
    }

    /// The frame that the crystals lie on.
    pub fn frame(&self) -> Region {
        self.grain.frame
    }

    /// How far outside a region the latent can be needed to develop it, in pixels.
    pub fn reach(&self) -> u32 {
        self.grain.reach()
    }

    /// Develops `region` of one layer and writes each pixel's transmittance, summed over its
    /// samples, into `sums` row by row. [`CLEAR`] is the most a pixel can reach.
    ///
    /// The calling thread works too. It runs `check_active` before the first block and after each
    /// one that it develops. If that fails, every thread stops after its block, `sums` is left
    /// unfinished and the error comes back. The developer stays ready for use. Nothing starts if the
    /// first check fails.
    ///
    /// # Panics
    ///
    /// Before any work starts, if `region` is empty or leaves the frame, `latent` does not hold the
    /// region's [window](Grain::window), or `sums` is not one value for each pixel.
    pub fn develop<E>(
        &mut self,
        layer: Layer,
        latent: &Latent,
        region: Region,
        sums: &mut [u32],
        check_active: impl FnMut() -> std::result::Result<(), E>,
    ) -> std::result::Result<(), E> {
        self.develop_pooled([(layer, *latent, sums)], region, check_active)
    }

    /// [Develops](Self::develop) `region` of the red, green and blue layer, in that order. The sums
    /// are the same as from one layer at a time, but no thread waits for the others in between.
    ///
    /// A failing `check_active` can leave the sums of every layer unfinished.
    ///
    /// # Panics
    ///
    /// Before any work starts, if any layer would make [`develop`](Self::develop) panic.
    pub fn develop_layers<E>(
        &mut self,
        latents: [Latent; 3],
        region: Region,
        sums: [&mut [u32]; 3],
        check_active: impl FnMut() -> std::result::Result<(), E>,
    ) -> std::result::Result<(), E> {
        let [red, green, blue] = latents;
        let [red_sums, green_sums, blue_sums] = sums;
        let layers = [
            (Layer::Red, red, red_sums),
            (Layer::Green, green, green_sums),
            (Layer::Blue, blue, blue_sums),
        ];
        self.develop_pooled(layers, region, check_active)
    }

    /// Shares the blocks of all `layers` between the threads, one layer after the other.
    fn develop_pooled<const N: usize, E>(
        &mut self,
        layers: [(Layer, Latent, &mut [u32]); N],
        region: Region,
        mut check_active: impl FnMut() -> std::result::Result<(), E>,
    ) -> std::result::Result<(), E> {
        for (layer, latent, sums) in &layers {
            let window = self.grain.window(*layer, region);
            assert!(latent.region.contains(&window), "the latent does not cover {window:?}");
            assert_eq!(sums.len(), region.pixels(), "one sum for each pixel");
        }

        check_active()?;
        let [across, down] = [region.width, region.height].map(|side| side.div_ceil(Block::SIDE));
        let blocks = (across * down) as usize;
        let layers = layers.map(|(layer, latent, sums)| (layer, latent, Mutex::new(sums)));
        let jobs = (0..N * blocks).map(|at| (&layers[at / blocks], block_of(region, at % blocks)));
        share_until(
            &mut self.blocks,
            jobs,
            |block, ((layer, latent, sums), core)| {
                block.develop(*layer, latent, core);
                let width = region.width as usize;
                let first = (core.y - region.y) as usize * width + (core.x - region.x) as usize;
                let mut sums = sums.lock().unwrap();
                let rows = sums[first..].chunks_mut(width).take(core.height as usize);
                for (row, developed) in rows.zip(block.rows()) {
                    let width = core.width as usize;
                    row[..width].copy_from_slice(&developed[..width]);
                }
            },
            check_active,
        )
    }
}

/// The block at `index` when a region is cut into blocks, row by row.
fn block_of(region: Region, index: usize) -> Region {
    let across = region.width.div_ceil(Block::SIDE);
    let [x, y] = [index as u32 % across, index as u32 / across].map(|at| at * Block::SIDE);
    Region {
        x: region.x + x,
        y: region.y + y,
        width: Block::SIDE.min(region.width - x),
        height: Block::SIDE.min(region.height - y),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::stock::N500T;

    const LAYERS: [Layer; 3] = [Layer::Red, Layer::Green, Layer::Blue];

    /// Exposures that change from pixel to pixel over the whole latent range.
    fn uneven(x: u32, y: u32) -> u16 {
        (philox::draw([x, y, 0, 0], [5, 6])[0] >> 16) as u16
    }

    /// The kernel sees only its window, with a value nobody may read between the rows. The
    /// reference can look anywhere in the frame, so a window that is too small shows.
    fn assert_matches_reference(stock: &Stock, width: u32, height: u32, region: Region) {
        const GAP: u32 = 3;
        let grain = Grain::new(stock, 0xfeed_beef_0123_4567, width, height).unwrap();
        let mut developer = Developer::new(&grain, 2).unwrap();
        for layer in LAYERS {
            let window = grain.window(layer, region);
            let columns = window.x..window.x + window.width + GAP;
            let codes: Vec<u16> = (window.y..window.y + window.height)
                .flat_map(|y| columns.clone().map(move |x| (x, y)))
                .map(|(x, y)| if x < window.x + window.width { uneven(x, y) } else { 0 })
                .collect();
            let latent = Latent::new(window, &codes, (window.width + GAP) as usize);
            let mut sums = vec![u32::MAX; region.pixels()];
            developer.develop(layer, &latent, region, &mut sums, || Ok::<(), ()>(())).unwrap();
            let expected = reference::develop(&grain, stock, layer, uneven, region);
            assert!(sums == expected, "{layer:?} {region:?} of {width} x {height}");
        }
    }

    /// The memory of a helper stays blank if it never gets a block.
    #[test]
    fn develops_a_single_block_without_helpers() {
        let region = Region { x: 1957, y: 811, width: 64, height: 64 };
        let grain = Grain::new(&N500T, 3, 4000, 3000).unwrap();
        let window = grain.window(Layer::Green, region);
        let codes = vec![16 * 2048; window.pixels()];
        let latent = Latent::new(window, &codes, window.width as usize);
        let [alone, several] = [1, 4].map(|threads| {
            let mut developer = Developer::new(&grain, threads).unwrap();
            let mut sums = vec![u32::MAX; region.pixels()];
            let mut checks = 0;
            let check_active = || {
                checks += 1;
                Ok::<(), ()>(())
            };
            developer.develop(Layer::Green, &latent, region, &mut sums, check_active).unwrap();
            assert_eq!(checks, 2, "once before the block and once after it");
            let blank = |block: &Block| block.rows().as_flattened().iter().all(|&sum| sum == 0);
            assert!(!blank(&developer.blocks[0]), "the calling thread did nothing");
            assert!(developer.blocks[1..].iter().all(blank), "a helper got the block");
            sums
        });
        assert!(alone == several);
    }

    /// Whatever the seed, and whether the camera was held upright.
    #[test]
    fn shares_tables_between_photos_that_look_alike() {
        let layers = |seed, stock: &Stock, width, height| {
            Grain::new(stock, seed, width, height).unwrap().layers
        };
        // Other tests can use the cache in between, though not every time.
        let shared = |seed| {
            let [once, again] = [(3017, 2000), (2000, 3017)]
                .map(|(width, height)| layers(seed + u64::from(width), &N500T, width, height));
            Arc::ptr_eq(&once, &again)
        };
        assert!((0..100).any(shared));

        let usual = layers(1, &N500T, 3017, 2000);
        for other in [layers(1, &N500T, 3018, 2000), layers(1, &N500T.coarser(2.0), 3017, 2000)] {
            assert!(!Arc::ptr_eq(&usual, &other));
        }
    }

    #[test]
    fn matches_the_reference_across_blocks() {
        let region = Region { x: 1957, y: 811, width: 70, height: 69 };
        assert_matches_reference(&N500T, 4000, 3000, region);
    }

    #[test]
    fn matches_the_reference_at_the_corners() {
        for region in [
            Region { x: 0, y: 0, width: 13, height: 9 },
            Region { x: 4071, y: 3049, width: 9, height: 11 },
        ] {
            assert_matches_reference(&N500T, 4080, 3060, region);
        }
    }

    #[test]
    fn matches_the_reference_where_clouds_are_widest() {
        let region = Region { x: 1933, y: 4000, width: 20, height: 66 };
        assert_matches_reference(&N500T, 1953, 8192, region);
    }

    /// The clouds of Super 16 are almost three times as wide, and those of an old film on it more than four
    /// times. They take up to five words of samples in a row, and reach past a corner from much further away.
    #[test]
    fn matches_the_reference_on_a_coarser_stock() {
        for by in [SUPER16_COARSENESS, COARSEST] {
            let coarse = N500T.coarser(by);
            for (width, height, region) in [
                (4000, 3000, Region { x: 1957, y: 811, width: 70, height: 69 }),
                (4080, 3060, Region { x: 4071, y: 3049, width: 9, height: 11 }),
                (1953, 8192, Region { x: 0, y: 4000, width: 20, height: 66 }),
            ] {
                assert_matches_reference(&coarse, width, height, region);
            }
        }
        let largest = Grain::new(&N500T.coarser(COARSEST), 1, MAX_SIDE, 100).unwrap();
        let classes = largest.layers.iter().flat_map(|layer| &layer.classes);
        assert_eq!(classes.map(|class| class.stamps.parts).max(), Some(5));
    }

    /// Medium format has the most crystals in a cell, and half a frame lies between the others.
    #[test]
    fn matches_the_reference_on_the_other_formats() {
        for by in [MEDIUM_COARSENESS, HALF_FRAME_COARSENESS] {
            let region = Region { x: 1517, y: 811, width: 70, height: 9 };
            assert_matches_reference(&N500T.coarser(by), 3060, 3060, region);
        }
    }
}
