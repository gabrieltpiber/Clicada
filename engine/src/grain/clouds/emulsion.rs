//! How much dye the clouds of each size hold, so that film keeps the tone and the granularity of the stock.
//!
//! The stock was fitted to Kodak's chart, so its own averages are the target at every exposure: the mean
//! light that gets through, and how much that varies through an aperture of 48 µm.

use std::f64::consts::{LN_2, LN_10, PI};

use crate::math::{exp, log2};
use crate::stock::{CrystalClass, Emulsion, SLABS};

/// Exposure is looked up in sixteenths of a stop, from 16 stops under grey to 16 above it.
pub const LEVELS: usize = 512 + 1;
/// Two sizes for each of the stock's three classes.
pub const POPULATIONS: usize = 6;

/// How far the sizes in a class lie apart, for the red, green and blue layer: the natural logarithm of a
/// large or small radius over that of the class. A guess, not measured on film.
const SIZE_SPREAD: [f64; 3] = [0.25, 0.30, 0.35];

/// The standard deviation of a cloud over the radius of the stock's hard disk, which itself has 0.5. The
/// chart fixes the dye in a cloud and not its width, so the dye is free to have spread further. Blue keeps
/// the width of its disks: they are so large already that wider clouds would show as blotches.
const SOFTNESS: [f64; 3] = [0.7, 0.7, 0.5];

/// Radius of Kodak's aperture in micrometres.
const APERTURE: f64 = 24.0;

/// Steps of the integrals over the distance between two points on the film, each half a micrometre long.
/// Together they reach across the aperture.
const RINGS: usize = 96;
const RING: f64 = 2.0 * APERTURE / RINGS as f64;

/// What a population has to do at one level.
#[derive(Clone, Copy, Default)]
pub struct Tone {
    /// The optical depth of its dye in powers of e, as seen by the mean light that gets through.
    pub depth: f64,
    /// The light that a single cloud takes, summed over the film, in square micrometres.
    pub taken: f64,
}

/// One colour layer. Its populations go from the fastest class to the slowest, the larger half first.
pub struct Response {
    /// Standard deviations of the clouds, in micrometres.
    pub widths: [f64; POPULATIONS],
    pub tones: Vec<[Tone; POPULATIONS]>,
}

/// Crystals of one size and speed.
#[derive(Clone, Copy)]
struct Population {
    class: CrystalClass,
    slabs: usize,
}

/// A number for each distance between two points.
type Rings = [f64; RINGS];

impl Response {
    /// `pitch` is the distance between samples in micrometres. Clouds can't be drawn narrower.
    pub fn new(layer: usize, emulsion: &Emulsion, pitch: f64) -> Self {
        let stock: [Population; 3] = std::array::from_fn(|rank| Population {
            class: emulsion.classes[rank],
            slabs: SLABS[rank],
        });
        let split: [Population; POPULATIONS] =
            std::array::from_fn(|at| stock[at / 2].half(SIZE_SPREAD[layer], at % 2 == 0));
        let widths = split.map(|it| it.class.radius * SOFTNESS[layer]);
        let middle = |ring: usize| (ring as f64 + 0.5) * RING;
        // The area at each distance from a point, as far as two points so far apart fit into the aperture.
        let rings: Rings = std::array::from_fn(|ring| {
            2.0 * PI * middle(ring) * RING * overlap(middle(ring) / (2.0 * APERTURE))
        });
        let pairs = widths.map(|width| {
            let variance = 2.0 * (width * width).max(pitch * pitch / 12.0);
            let falloff: Rings = std::array::from_fn(|ring| {
                exp((-middle(ring).powi(2) / (2.0 * variance)).max(-600.0))
            });
            // Over all of the film it has to come to 1, even if it is narrower than a ring.
            let whole: f64 =
                falloff.iter().enumerate().map(|(at, it)| 2.0 * PI * middle(at) * RING * it).sum();
            falloff.map(|it| it / whole)
        });
        let disks = stock.map(Disks::new);
        let split_disks = split.map(Disks::new);

        let mut shift = 0.0;
        // The most clouds in a square micrometre so far. The fit to the chart alone would take one in sixty
        // of the finest red ones away again around four stops under grey.
        let mut most = [0.0; POPULATIONS];
        let tones = (0..LEVELS).map(|level| {
            let stops = level as f64 / 16.0 - 16.0;
            let target: f64 = stock.iter().map(|it| it.depth(it.class.developed(stops))).sum();
            shift = matching_shift(&split, stops, target, shift);
            let developed = split.map(|it| it.class.developed(stops + shift));
            let raw: [f64; POPULATIONS] =
                std::array::from_fn(|at| split_disks[at].granularity(developed[at]));
            let varies = stock_variance(&disks, stops, &rings);
            let scale = matching_scale(&raw, &pairs, &rings, varies);
            std::array::from_fn(|at| {
                let depth = split[at].depth(developed[at]);
                most[at] = (depth * depth / (scale * raw[at])).max(most[at]);
                Tone { depth, taken: depth / most[at] }
            })
        });
        Self { widths, tones: tones.collect() }
    }
}

impl Population {
    /// The larger or the smaller half of a class. Both can cover as much film as the class did. A crystal is
    /// as many times faster as it is larger in area, which puts coarse grain into the shadows.
    fn half(self, spread: f64, large: bool) -> Self {
        let spread = if large { spread } else { -spread };
        let class = CrystalClass {
            radius: self.class.radius * exp(spread),
            crystals: self.class.crystals / exp(2.0 * spread),
            midpoint: self.class.midpoint - 2.0 * spread / LN_2,
            ..self.class
        };
        Self { class, slabs: self.slabs / 2 }
    }

    /// The optical depth of the mean light through all of its slabs.
    fn depth(&self, developed: f64) -> f64 {
        let CrystalClass { density, radius, crystals, .. } = self.class;
        let covered = 1.0 - exp(-crystals * developed * PI * radius * radius);
        -LN_2 * log2(1.0 - covered * (1.0 - exp(-LN_10 * density))) * self.slabs as f64
    }
}

/// How the light through the stock's one-bit disks varies together at two points on the film.
struct Disks {
    population: Population,
    /// Clouds over a point if all crystals develop.
    most: f64,
    /// `1 - 10^-density`.
    taken: f64,
    /// The share of a disk that also lies under another, by the distance of their centres.
    shared: Rings,
    /// The same for steps of a 64th of the disk's diameter.
    fine: [f64; 64],
}

impl Disks {
    fn new(population: Population) -> Self {
        let CrystalClass { density, radius, crystals, .. } = population.class;
        Self {
            population,
            most: crystals * PI * radius * radius,
            taken: 1.0 - exp(-LN_10 * density),
            shared: std::array::from_fn(|ring| {
                overlap((ring as f64 + 0.5) * RING / (2.0 * radius))
            }),
            fine: std::array::from_fn(|step| overlap((step as f64 + 0.5) / 64.0)),
        }
    }

    /// The covariance of a slab, relative to its mean squared, over `e^(clouds * shared) - 1`.
    fn contrast(&self, clouds: f64) -> f64 {
        let bare = exp(-clouds);
        (self.taken * bare / (1.0 - (1.0 - bare) * self.taken)).powi(2)
    }

    /// The variance of the optical depth over an area far larger than a disk, times that area.
    fn granularity(&self, developed: f64) -> f64 {
        let clouds = self.most * developed;
        let steps = self.fine.iter().enumerate();
        let sum: f64 =
            steps.map(|(at, shared)| (at as f64 + 0.5) / 64.0 * (exp(clouds * shared) - 1.0)).sum();
        let radius = self.population.class.radius;
        self.population.slabs as f64
            * self.contrast(clouds)
            * (8.0 * PI * radius * radius * sum / 64.0)
    }
}

/// The variance of the light through [`APERTURE`] relative to its mean squared, times the aperture's area.
/// Light crosses all slabs in turn, so what they let through multiplies.
fn stock_variance(disks: &[Disks; 3], stops: f64, rings: &Rings) -> f64 {
    let clouds = disks.each_ref().map(|it| it.most * it.population.class.developed(stops));
    let contrast: [f64; 3] = std::array::from_fn(|at| disks[at].contrast(clouds[at]));
    let together = |ring: usize| {
        let stack = disks.iter().enumerate().map(|(at, it)| {
            if it.shared[ring] == 0.0 {
                return 1.0;
            }
            let slab = 1.0 + contrast[at] * (exp(clouds[at] * it.shared[ring]) - 1.0);
            slab.powi(it.population.slabs as i32)
        });
        stack.product::<f64>() - 1.0
    };
    rings.iter().enumerate().map(|(ring, area)| area * together(ring)).sum()
}

/// What to multiply the granularity of all populations by for soft clouds to vary as much as `target`.
fn matching_scale(
    raw: &[f64; POPULATIONS],
    pairs: &[Rings; POPULATIONS],
    rings: &Rings,
    target: f64,
) -> f64 {
    let covariance: Rings = std::array::from_fn(|ring| {
        raw.iter().zip(pairs).map(|(raw, pairs)| raw * pairs[ring]).sum()
    });
    let mut scale = 1.0;
    // The variance is nearly proportional, so this converges at once.
    for _ in 0..4 {
        let varies = |(area, together): (&f64, &f64)| area * (exp(scale * together) - 1.0);
        scale *= target / rings.iter().zip(&covariance).map(varies).sum::<f64>();
    }
    scale
}

/// How many stops more light the populations need to hold back as much as `target`, from a `guess` on.
fn matching_shift(populations: &[Population], stops: f64, target: f64, guess: f64) -> f64 {
    const FURTHEST: f64 = 8.0;
    let depth = |shift: f64| -> f64 {
        populations.iter().map(|it| it.depth(it.class.developed(stops + shift))).sum()
    };
    let (mut low, mut high) = (guess - 0.25, guess + 0.25);
    while depth(low) > target && low > -FURTHEST {
        low -= 0.5;
    }
    while depth(high) < target && high < FURTHEST {
        high += 0.5;
    }
    for _ in 0..26 {
        let middle = (low + high) / 2.0;
        if depth(middle) < target {
            low = middle;
        } else {
            high = middle;
        }
    }
    (low + high) / 2.0
}

/// The part of a disk that another as large also covers, with their centres `apart` diameters from each
/// other. This only takes square roots, which are the same everywhere, unlike the arc cosine.
fn overlap(apart: f64) -> f64 {
    const STEPS: u32 = 64;
    if apart >= 1.0 {
        return 0.0;
    }
    let width = 1.0 - apart;
    let chords = (0..STEPS).map(|step| {
        // Steps get shorter towards the edge, where the circle is steep.
        let from_edge = (f64::from(step) + 0.5) / f64::from(STEPS);
        let at = 1.0 - width * from_edge * from_edge;
        (1.0 - at * at).max(0.0).sqrt() * 2.0 * from_edge
    });
    4.0 / PI * width * chords.sum::<f64>() / f64::from(STEPS)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::film::transmittance;
    use crate::stock::N500T;

    #[test]
    fn overlaps_like_disks_do() {
        for step in 0..=100 {
            let apart = f64::from(step) / 100.0;
            let exact = 2.0 / PI * (apart.acos() - apart * (1.0 - apart * apart).sqrt());
            assert!((overlap(apart) - exact).abs() < 2e-4, "{} not {exact}", overlap(apart));
        }
    }

    #[test]
    fn keeps_the_mean_tone_of_the_stock() {
        for (layer, emulsion) in N500T.layers.iter().enumerate() {
            let response = Response::new(layer, emulsion, 1.0);
            for (level, tones) in response.tones.iter().enumerate() {
                let stops = level as f64 / 16.0 - 16.0;
                let depth: f64 = tones.iter().map(|tone| tone.depth).sum();
                let expected = -transmittance(emulsion, stops).ln();
                assert!((depth - expected).abs() < 1e-5, "{depth}, not {expected}, at {stops}");
            }
        }
    }

    /// Light only ever adds clouds. Each gets less dye instead, as those over it use up the coupler.
    #[test]
    fn more_light_never_takes_clouds_away() {
        for (layer, emulsion) in N500T.layers.iter().enumerate() {
            let tones = Response::new(layer, emulsion, 1.0).tones;
            for at in 0..POPULATIONS {
                let clouds: Vec<_> = tones.iter().map(|it| it[at].depth / it[at].taken).collect();
                assert!(clouds.is_sorted_by(|a, b| *a <= b * (1.0 + 1e-9)), "{layer} {at}");
            }
        }
    }

    #[test]
    fn puts_large_crystals_into_the_shadows() {
        let tones = Response::new(1, &N500T.layers[1], 1.0).tones;
        let large_over_small = |stops: i32| {
            let [large, small, ..] = tones[((16 + stops) * 16) as usize];
            large.depth / small.depth
        };
        assert!(large_over_small(-4) > 1.4 && large_over_small(4) < 1.2);
    }
}
