//! Everything the kernel looks up instead of computing, so that its inner loops are pure integers.

use std::f64::consts::LN_10;

use super::film::{PHASES, Scale, UNITS_PER_UM};
use crate::error::{Result, collect, zeroed};
use crate::math::exp;
use crate::stock::{CrystalClass, Emulsion, SLABS};

/// 2^32, the scale of every probability held in a `u32`.
const ONE: f64 = 4_294_967_296.0;

/// Threshold bands per slab. Crystals are drawn band by band so that a cell can stop at the first
/// band its exposure cannot develop.
pub const BANDS: u32 = 16;

/// The lowest development threshold in a band. Edges are at `(band / 16)²`, not evenly spaced: a
/// night scene develops around 1% of the slow crystals, and even bands would draw 6% to find them.
#[inline(always)]
pub fn band_floor(band: u32) -> u32 {
    (band * band) << 24
}

/// The development threshold that a random word gives a crystal of `band`.
#[inline(always)]
pub fn band_threshold(band: u32, draw: u32) -> u32 {
    band_floor(band) + (draw >> 8) * (2 * band + 1)
}

/// `p(h)` for every latent code. A crystal develops when its threshold is under this limit.
pub struct Development(Vec<u32>);

impl Development {
    pub fn new(class: &CrystalClass) -> Result<Self> {
        let share = |code: u16| class.developed(f64::from(code) / 2048.0 - 16.0);
        Ok(Self(collect((0..=u16::MAX).map(|code| (share(code) * ONE) as u32))?))
    }

    pub fn limit(&self, code: u16) -> u32 {
        self.0[usize::from(code)]
    }
}

/// Poisson distributions of the crystals of each band in one cell, as cumulative probabilities.
pub struct Counts([Vec<u32>; BANDS as usize]);

impl Counts {
    /// For cells that hold `mean` crystals in all bands together. [`exp`] rejects a mean over
    /// about 5,700, where the chance of an empty band would round to nothing and leave no crystals.
    pub fn new(mean: f64) -> Self {
        let share = |band: usize| (2 * band + 1) as f64 / f64::from(BANDS * BANDS);
        Self(std::array::from_fn(|band| Self::cumulative(mean * share(band))))
    }

    fn cumulative(mean: f64) -> Vec<u32> {
        let mut probability = exp(-mean);
        let mut total = probability;
        let mut cumulative = Vec::new();
        // Stops when no word can select a higher count, or when rounding keeps the total short.
        while total * ONE < ONE - 1.0 && probability > 0.0 {
            cumulative.push((total * ONE) as u32);
            probability *= mean / cumulative.len() as f64;
            total += probability;
        }
        cumulative
    }

    /// The cumulative probabilities of `band`.
    pub fn in_band(&self, band: u32) -> &[u32] {
        &self.0[band as usize]
    }

    /// The count in `band` that `draw`, a uniform random word, selects.
    pub fn select(&self, band: u32, draw: u32) -> u32 {
        self.0[band as usize].partition_point(|&cumulative| cumulative <= draw) as u32
    }
}

/// What one covering slab of each class adds to a sample's byte. Every combination has a byte of
/// its own: fast and medium slabs count in the low four bits, slow slabs in the high four.
pub const SLAB_WEIGHTS: [usize; 3] = [1, SLABS[0] + 1, 16];
const _: () = assert!(SLABS[0] + SLABS[1] * SLAB_WEIGHTS[1] < 16 && SLABS[2] < 16);
// A crystal's counter has four bits for its slab.
const _: () = assert!(SLABS[0] + SLABS[1] + SLABS[2] <= 16);

/// Transmittance of a sample in 22-bit fixed point, by the [`SLAB_WEIGHTS`] of the slabs over it.
pub struct Transmittance([u32; 256]);

impl Transmittance {
    pub fn new(emulsion: &Emulsion) -> Self {
        let densities = emulsion.classes.map(|class| class.density);
        let mut table = [0; 256];
        for fast in 0..=SLABS[0] {
            for medium in 0..=SLABS[1] {
                for slow in 0..=SLABS[2] {
                    let slabs = [fast, medium, slow];
                    let index: usize = slabs.iter().zip(SLAB_WEIGHTS).map(|(n, w)| n * w).sum();
                    let density: f64 =
                        slabs.iter().zip(densities).map(|(&n, d)| n as f64 * d).sum();
                    table[index] = (exp(-LN_10 * density) * f64::from(1 << 22)).round() as u32;
                }
            }
        }
        Self(table)
    }

    #[inline(always)]
    pub fn through(&self, slabs: u8) -> u32 {
        self.0[usize::from(slabs)]
    }
}

/// Which samples a dye cloud covers, as bit rows, for every position of its centre on the
/// [`PHASES`] x [`PHASES`] grid inside one sample spacing.
pub struct Stamps {
    /// Samples between the centre's sample and the first one a cloud can cover.
    pub before: u32,
    /// Rows and columns a cloud can span.
    size: u32,
    /// Words it takes to hold a row.
    pub parts: usize,
    pub(super) radius_phases: f64,
    rows: Vec<u64>,
}

impl Stamps {
    /// Samples in one part of a row.
    const PART: u32 = 64;

    pub fn new(radius: f64, scale: Scale) -> Result<Self> {
        let radius = radius * UNITS_PER_UM * scale.phases_per_unit();
        let before = (radius / f64::from(PHASES)) as u32;
        let after = ((radius + f64::from(PHASES - 1)) / f64::from(PHASES)) as u32;
        let size = before + after + 1;
        let parts = size.div_ceil(Self::PART);

        let covers = |phase: [u32; 2], sample: [u32; 2]| {
            let distance = |axis: usize| {
                f64::from(sample[axis] * PHASES) - f64::from(before * PHASES + phase[axis])
            };
            distance(0) * distance(0) + distance(1) * distance(1) <= radius * radius
        };
        let mut rows = zeroed((PHASES * PHASES * parts * size) as usize)?;
        for (index, bits) in (0..).zip(&mut rows) {
            let (stamp, part, row) = (index / size / parts, index / size % parts, index % size);
            let phase = [stamp % PHASES, stamp / PHASES];
            let columns = (part * Self::PART..size).take(Self::PART as usize);
            for column in columns.filter(|&column| covers(phase, [column, row])) {
                *bits |= 1 << (column % Self::PART);
            }
        }
        Ok(Self { before, size, parts: parts as usize, radius_phases: radius, rows })
    }

    /// The furthest a covered sample can be from the centre's own, in samples, rounded up.
    pub fn reach(&self) -> u32 {
        self.size - self.before
    }

    /// Bit rows for a centre at this phase. Bit `n` of row `m` is the sample `n - before` right
    /// and `m - before` down from the centre's own. Only clouds wider than 64 samples have more
    /// than one part, each 64 samples right of the last.
    #[inline(always)]
    pub fn rows(&self, phase_x: u32, phase_y: u32, part: usize) -> &[u64] {
        let stamp = (phase_y * PHASES + phase_x) as usize * self.parts + part;
        &self.rows[stamp * self.size as usize..][..self.size as usize]
    }
}
