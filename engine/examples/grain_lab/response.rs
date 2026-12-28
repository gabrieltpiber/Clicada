//! Which crystals each layer holds, how many develop, and how much light they have to hold back.

use std::f64::consts::{LN_2, LN_10, PI};

use clicada_engine::stock::{CrystalClass, Emulsion, N500T, SLABS};

/// Exposure is looked up in sixteenths of a stop, from 16 stops under grey to 16 above it.
pub const LEVELS: usize = 512 + 1;
/// Latent codes in a level.
const LEVEL_CODES: u32 = 128;
/// Two sizes for each of the stock's three classes.
pub const POPULATIONS: usize = 6;

/// How far the sizes in a class lie apart, for the red, green and blue layer: the natural logarithm of
/// a large or small radius over that of the class. Chosen for the experiment, not measured on film.
const SIZE_SPREAD: [f64; 3] = [0.25, 0.30, 0.35];

#[derive(Clone, Copy, PartialEq)]
pub enum Speed {
    /// Every size in a class develops alike, as in the stock.
    Shared,
    /// A crystal is as many times faster as it is larger in area. That puts coarse grain into the
    /// shadows and fine grain into the highlights.
    BySize,
}

/// Crystals of one size and speed. `class.crystals` counts them in one slab.
#[derive(Clone, Copy)]
pub struct Population {
    pub class: CrystalClass,
    /// The class of the stock that it belongs to, fastest first.
    pub rank: usize,
    pub slabs: usize,
}

/// One colour layer of a prototype.
pub struct Response {
    pub populations: [Population; POPULATIONS],
    /// The share of each population that develops at each level.
    pub developed: Vec<[f64; POPULATIONS]>,
}

impl Response {
    pub fn new(layer: usize, speed: Speed) -> Self {
        let emulsion = &N500T.layers[layer];
        let populations = populations(emulsion, SIZE_SPREAD[layer], speed);
        let stock = stock(emulsion);
        let developed = (0..LEVELS).map(|level| {
            let stops = stops(level);
            let shift = match speed {
                Speed::Shared => 0.0,
                Speed::BySize => matching_shift(&populations, stops, depth_of(&stock, stops)),
            };
            populations.map(|population| population.class.developed(stops + shift))
        });
        Self { populations, developed: developed.collect() }
    }

    /// The optical depth, in powers of e, that the slabs of a population have at a level. It is that
    /// of their mean transmittance.
    pub fn depth(&self, population: usize, level: usize) -> f64 {
        depth(&self.populations[population], self.developed[level][population])
    }
}

impl Population {
    /// How much the slabs of this population vary, by the share of crystals that developed: the
    /// variance of their optical depth, averaged over an area far larger than a disk, times that area
    /// in square micrometres. It is the formula in section 6 of docs/film.md.
    pub fn granularity(&self, developed: f64) -> f64 {
        const STEPS: u32 = 64;
        let CrystalClass { density, radius, crystals, .. } = self.class;
        let disk = PI * radius * radius;
        let disks = crystals * developed * disk;
        // Two points on the film share the disks that lie over both. `apart` is their distance over
        // the diameter of a disk.
        let together = (0..STEPS).map(|step| {
            let apart = (f64::from(step) + 0.5) / f64::from(STEPS);
            let shared = (apart.acos() - apart * (1.0 - apart * apart).sqrt()) * 2.0 / PI;
            8.0 * apart * ((disks * (shared - 2.0)).exp() - (-2.0 * disks).exp())
        });
        let correlated = disk * together.sum::<f64>() / f64::from(STEPS);
        let absorbed = 1.0 - (-LN_10 * density).exp();
        let through = 1.0 - (1.0 - (-disks).exp()) * absorbed;
        self.slabs as f64 * (absorbed / through).powi(2) * correlated
    }
}

fn stops(level: usize) -> f64 {
    level as f64 / 16.0 - 16.0
}

/// The level of a latent code. Codes between two levels go to either by `dither`, which stays with
/// the place on the film, so that they come out right on average.
pub fn level(code: u16, dither: u32) -> usize {
    ((u32::from(code) + dither % LEVEL_CODES) / LEVEL_CODES) as usize
}

fn stock(emulsion: &Emulsion) -> Vec<Population> {
    let classes = emulsion.classes.iter().zip(SLABS).enumerate();
    classes.map(|(rank, (&class, slabs))| Population { class, rank, slabs }).collect()
}

/// Splits every class into large and small crystals, half of its slabs each. Both can cover as much
/// film as the class did, so clear and fully developed film stay as they are.
fn populations(emulsion: &Emulsion, spread: f64, speed: Speed) -> [Population; POPULATIONS] {
    std::array::from_fn(|at| {
        let (rank, sign) = (at / 2, if at % 2 == 0 { 1.0 } else { -1.0 });
        let class = emulsion.classes[rank];
        let larger = (sign * spread).exp();
        let area = larger * larger;
        let faster = if speed == Speed::BySize { area.ln() / LN_2 } else { 0.0 };
        let class = CrystalClass {
            radius: class.radius * larger,
            crystals: class.crystals / area,
            midpoint: class.midpoint - faster,
            ..class
        };
        Population { class, rank, slabs: SLABS[rank] / 2 }
    })
}

/// The optical depth of a population's one-bit slabs, by the share of crystals that developed.
fn depth(population: &Population, developed: f64) -> f64 {
    let CrystalClass { density, radius, crystals, .. } = population.class;
    let covered = 1.0 - (-crystals * developed * PI * radius * radius).exp();
    -(1.0 - covered * (1.0 - (-LN_10 * density).exp())).ln() * population.slabs as f64
}

fn depth_of(populations: &[Population], stops: f64) -> f64 {
    populations.iter().map(|it| depth(it, it.class.developed(stops))).sum()
}

/// How many stops more light the populations need to hold back as much as `target`.
fn matching_shift(populations: &[Population], stops: f64, target: f64) -> f64 {
    let (mut low, mut high) = (-4.0, 4.0);
    for _ in 0..40 {
        let middle = (low + high) / 2.0;
        if depth_of(populations, stops + middle) < target {
            low = middle;
        } else {
            high = middle;
        }
    }
    (low + high) / 2.0
}

/// Distributions of the crystals that develop in a pixel, for every level.
pub struct Counts(Vec<Count>);

struct Count {
    /// The lowest count that can come up.
    first: u32,
    cumulative: Vec<u32>,
    evenness: f64,
}

/// A mean count, and its variance as a share of that. Crystals strewn at random have 1. Less makes
/// them more even from pixel to pixel.
#[derive(Clone, Copy)]
pub struct Crowd {
    pub mean: f64,
    pub evenness: f64,
}

impl Counts {
    pub fn new(crowds: impl Iterator<Item = Crowd>) -> Self {
        Self(crowds.map(Count::new).collect())
    }

    /// How even the crystals of a level came out. Whole crystals can't be spread evenly without limit,
    /// so where there are few, it can be more than was asked for.
    pub fn evenness(&self, level: usize) -> f64 {
        self.0[level].evenness
    }

    /// The count for a uniform random word. For crystals strewn at random it never falls as the level
    /// rises, so more light only ever adds some.
    pub fn select(&self, level: usize, draw: u32) -> u32 {
        let Count { first, cumulative, .. } = &self.0[level];
        first + cumulative.partition_point(|&limit| limit <= draw) as u32
    }
}

impl Count {
    /// Conway and Maxwell's generalisation of Poisson's distribution, where the chance of a count is
    /// proportional to `(x^count / count!)^power`. A power of 1 gives Poisson's.
    fn new(Crowd { mean, evenness }: Crowd) -> Self {
        const MOST: f64 = 50.0;
        let mut power = 1.0 / evenness.clamp(1.0 / MOST, 1.0);
        let mut count = Self::with_power(mean, power);
        // Small counts take a higher power than the inverse of their evenness.
        for _ in 0..6 {
            if count.evenness < evenness * 1.02 || power == MOST {
                break;
            }
            power = (power * count.evenness / evenness).min(MOST);
            count = Self::with_power(mean, power);
        }
        count
    }

    fn with_power(mean: f64, power: f64) -> Self {
        // Newton's method on the logarithms, to give it the very mean. Where that would jump too far,
        // it halves the range that is left.
        let alone = mean.powf(1.0 / power);
        let (mut low, mut high) = (mean.min(alone) / 2.0, mean.max(alone) + 1.0);
        let mut rate = if mean < 1.0 { alone } else { mean + (power - 1.0) / (2.0 * power) };
        let mut tries = 0..60;
        let (first, mut chances, evenness) = loop {
            let (first, chances) = Self::chances(rate, power);
            let moment = |power: i32| -> f64 {
                let counts = (first..).zip(&chances);
                counts.map(|(count, chance)| f64::from(count).powi(power) * chance).sum()
            };
            let reached = moment(1);
            let evenness = (moment(2) - reached * reached) / reached;
            if (reached / mean - 1.0).abs() < 1e-9 || tries.next().is_none() {
                break (first, chances, evenness);
            }
            if reached < mean {
                low = rate;
            } else {
                high = rate;
            }
            let next = rate * ((mean / reached).ln() / (power * evenness)).exp();
            rate = if low < next && next < high { next } else { (low + high) / 2.0 };
        };
        // Whatever is left belongs to the highest count.
        chances.pop();
        let mut total = 0.0;
        let cumulative = chances.iter().map(|chance| {
            total += chance;
            (total * 4_294_967_296.0) as u32
        });
        Self { first, cumulative: cumulative.collect(), evenness }
    }

    /// The first count with any chance, and the chances from there on. Works outwards from the
    /// likeliest count, so that no mean is too large.
    fn chances(rate: f64, power: f64) -> (u32, Vec<f64>) {
        const LEAST: f64 = 1e-13;
        let mode = rate.floor() as u32;
        let mut chances = Vec::new();
        let mut chance = 1.0;
        for count in (1..=mode).rev() {
            chance *= (f64::from(count) / rate).powf(power);
            if chance < LEAST {
                break;
            }
            chances.push(chance);
        }
        let first = mode - chances.len() as u32;
        chances.reverse();
        let (mut count, mut chance) = (mode, 1.0);
        while chance >= LEAST {
            chances.push(chance);
            count += 1;
            chance *= (rate / f64::from(count)).powf(power);
        }
        let whole: f64 = chances.iter().sum();
        chances.iter_mut().for_each(|chance| *chance /= whole);
        (first, chances)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn keeps_the_mean_tone_of_the_stock() {
        for (layer, emulsion) in N500T.layers.iter().enumerate() {
            for speed in [Speed::Shared, Speed::BySize] {
                let response = Response::new(layer, speed);
                for level in 0..LEVELS {
                    let depth: f64 = (0..POPULATIONS).map(|at| response.depth(at, level)).sum();
                    let stock = depth_of(&stock(emulsion), stops(level));
                    assert!((depth - stock).abs() < 1e-6, "{depth}, not {stock}, at {level}");
                }
            }
        }
    }

    #[test]
    fn puts_large_crystals_into_the_shadows() {
        let response = Response::new(1, Speed::BySize);
        let large_over_small = |stops: i32| {
            let [large, small, ..] = response.developed[((16 + stops) * 16) as usize];
            large / small
        };
        assert!(large_over_small(-4) > 1.5 && large_over_small(4) < 1.1);
    }

    fn mean_and_variance(counts: &Counts, level: usize) -> (f64, f64) {
        let draws = (0..100_000u32).map(|at| f64::from(counts.select(level, at * 42_949)));
        let (sum, squares) = draws.fold((0.0, 0.0), |(s, q), n| (s + n, q + n * n));
        (sum / 1e5, squares / 1e5 - (sum / 1e5).powi(2))
    }

    #[test]
    fn counts_like_poisson_and_more_light_never_takes_a_crystal_away() {
        let means = [0.01, 0.8, 30.0, 2500.0];
        let counts = Counts::new(means.into_iter().map(|mean| Crowd { mean, evenness: 1.0 }));
        for (level, expected) in means.into_iter().enumerate() {
            let (mean, variance) = mean_and_variance(&counts, level);
            assert!((mean / expected - 1.0).abs() < 0.01, "{mean}, not {expected}");
            assert!((variance / expected - 1.0).abs() < 0.03, "{variance}, not {expected}");
        }
        for draw in (0..1000).map(|at| at * 4_294_967) {
            assert!([0, 1, 2, 3].map(|level| counts.select(level, draw)).is_sorted());
        }
    }

    #[test]
    fn gives_any_count_its_mean() {
        for step in 0..600 {
            let mean = 0.01 * 1.02f64.powi(step);
            for evenness in [0.02, 0.1, 0.5, 1.0] {
                let Count { first, cumulative, .. } = Count::new(Crowd { mean, evenness });
                let above = |&limit: &u32| 1.0 - f64::from(limit) / 4_294_967_296.0;
                let reached = f64::from(first) + cumulative.iter().map(above).sum::<f64>();
                assert!((reached / mean - 1.0).abs() < 1e-5, "{reached}, not {mean}");
            }
        }
    }

    #[test]
    fn spreads_crystals_as_evenly_as_asked() {
        let crowds = [(0.05, 0.1), (0.7, 0.3), (12.0, 0.4), (300.0, 0.05), (900.0, 0.02)]
            .map(|(mean, evenness)| Crowd { mean, evenness });
        let counts = Counts::new(crowds.into_iter());
        for (level, crowd) in crowds.into_iter().enumerate() {
            let expected = crowd.mean;
            let (mean, variance) = mean_and_variance(&counts, level);
            assert!((mean / expected - 1.0).abs() < 0.01, "{mean}, not {expected}");
            let share = variance / mean;
            assert!((share / counts.evenness(level) - 1.0).abs() < 0.03, "{share} of {expected}");
            // One crystal or none is as even as less than one gets.
            let least = if expected < 1.0 { 1.0 - expected } else { 0.0 };
            assert!((share / crowd.evenness.max(least) - 1.0).abs() < 0.05, "{share}");
        }
    }

    /// Where few crystals develop, they vary like points strewn at random.
    #[test]
    fn varies_like_few_disks_do() {
        for population in Response::new(1, Speed::Shared).populations {
            let CrystalClass { density, radius, crystals, .. } = population.class;
            let taken = (1.0 - (-LN_10 * density).exp()) * PI * radius * radius;
            let few = population.slabs as f64 * crystals * 1e-4 * taken * taken;
            assert!((population.granularity(1e-4) / few - 1.0).abs() < 0.01);
        }
    }
}
