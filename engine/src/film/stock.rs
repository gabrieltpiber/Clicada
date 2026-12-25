//! Film stocks as crystal populations.
//!
//! A copy of the grain kernel's own `grain/stock.rs`, which is not on this branch. Once the two meet,
//! this file goes and [`Average`](super::Average) and [`Print`](super::Print) read the kernel's.

use super::math::exp;

/// Slabs in each crystal class of a layer, fastest first: 16 in all.
pub const SLABS: [usize; 3] = [2, 4, 10];

/// A film stock: one emulsion for each colour layer: red, green and blue.
#[derive(Clone, Copy, Debug)]
pub struct Stock {
    pub layers: [Emulsion; 3],
}

/// The dye slabs of one colour layer, from the fastest crystals to the slowest.
#[derive(Clone, Copy, Debug)]
pub struct Emulsion {
    /// Density of the clear film under the crystals. The scan adds it; the kernel does not.
    pub base: f64,
    pub classes: [CrystalClass; 3],
}

/// Slabs that share one crystal size and speed.
#[derive(Clone, Copy, Debug)]
pub struct CrystalClass {
    /// Density of a dye cloud. Overlapping clouds in one slab add nothing to it.
    pub density: f64,
    /// Dye cloud radius in micrometres of film.
    pub radius: f64,
    /// Crystals per square micrometre in each slab, developed or not.
    pub crystals: f64,
    /// Exposure in stops from grey at which half the light-sensitive crystals develop.
    pub midpoint: f64,
    /// Stops over which the developed share moves from 50% to 73%.
    pub spread: f64,
    /// Share that develops with no light at all.
    pub fog: f64,
}

impl CrystalClass {
    /// The share of crystals developed at `stops` from 18% grey, written `p(h)` in the design.
    pub fn developed(&self, stops: f64) -> f64 {
        let lit = 1.0 / (1.0 + exp((self.midpoint - stops) / self.spread));
        self.fog + (1.0 - self.fog) * lit
    }
}

/// CamApp's tungsten night stock. The design's working name.
///
/// The green cloud densities and radii are the design's. The rest is the fit in
/// `tests/stock/fit.rs` to Kodak's published 5219 curves, rounded to four figures. It shows the
/// curves can be reached, not that real crystals have these sizes. Our own film measurements are
/// meant to replace it.
pub static N500T: Stock = Stock {
    layers: [
        Emulsion {
            base: 0.1597,
            classes: [
                CrystalClass {
                    density: 0.1165,
                    radius: 3.363,
                    crystals: 0.08187,
                    midpoint: -2.096,
                    spread: 0.6124,
                    fog: 0.02606,
                },
                CrystalClass {
                    density: 0.08889,
                    radius: 1.372,
                    crystals: 0.5491,
                    midpoint: 0.66,
                    spread: 1.031,
                    fog: 0.005086,
                },
                CrystalClass {
                    density: 0.1469,
                    radius: 0.5024,
                    crystals: 3.519,
                    midpoint: 5.892,
                    spread: 2.312,
                    fog: 0.002011,
                },
            ],
        },
        Emulsion {
            base: 0.5460,
            classes: [
                CrystalClass {
                    density: 0.13,
                    radius: 3.9,
                    crystals: 0.1014,
                    midpoint: -1.819,
                    spread: 0.6519,
                    fog: 0.01732,
                },
                CrystalClass {
                    density: 0.12,
                    radius: 1.7,
                    crystals: 0.5488,
                    midpoint: 0.8362,
                    spread: 1.024,
                    fog: 0.004903,
                },
                CrystalClass {
                    density: 0.17,
                    radius: 0.77,
                    crystals: 1.321,
                    midpoint: 5.681,
                    spread: 2.087,
                    fog: 0.002126,
                },
            ],
        },
        Emulsion {
            base: 0.7912,
            classes: [
                CrystalClass {
                    density: 0.124,
                    radius: 9.952,
                    crystals: 0.01889,
                    midpoint: -0.7418,
                    spread: 1.012,
                    fog: 0.0567,
                },
                CrystalClass {
                    density: 0.135,
                    radius: 2.952,
                    crystals: 0.09839,
                    midpoint: 0.1486,
                    spread: 1.257,
                    fog: 0.004528,
                },
                CrystalClass {
                    density: 0.1531,
                    radius: 2.035,
                    crystals: 0.3085,
                    midpoint: 7.071,
                    spread: 2.429,
                    fog: 0.001714,
                },
            ],
        },
    ],
};
