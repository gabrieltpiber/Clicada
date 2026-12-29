//! Develops film without grain: every pixel gets the average of all the crystals that could lie
//! there. For tests, and to judge colour and tone on their own.

use std::f64::consts::{LN_10, PI};
use std::iter;
use std::sync::Arc;

use super::latent::{Latent, stops};
use super::{CLEAR, Develop};
use crate::cache::Cache;
use crate::dng::Area;
use crate::error::{Result, collect};
use crate::math::exp;
use crate::stock::{Emulsion, SLABS, Stock};

/// The average of a stock's grain.
pub struct Average {
    /// For each layer, a pixel's sum by its code.
    sums: Arc<Sums>,
}

type Sums = [Vec<u32>; 3];

/// The 768 KiB of the latest stock. There is only one, whatever the look.
static SUMS: Cache<Stock, Sums, 1> = Cache::new();

impl Average {
    pub fn new(stock: &Stock) -> Result<Self> {
        let layer = |emulsion: &Emulsion| {
            let sum = |code| (transmittance(emulsion, stops(code)) * f64::from(CLEAR)).round();
            collect((0..=u16::MAX).map(|code| sum(code) as u32))
        };
        let [red, green, blue] = &stock.layers;
        let sums = SUMS.get(*stock, || Ok([layer(red)?, layer(green)?, layer(blue)?]))?;
        Ok(Self { sums })
    }
}

impl Develop for Average {
    fn margin(&self, _frame: Area) -> usize {
        0
    }

    fn develop<E>(
        &mut self,
        latent: &Latent,
        area: Area,
        sums: [&mut [u32]; 3],
        _check_active: impl FnMut() -> std::result::Result<(), E>,
    ) -> std::result::Result<(), E> {
        assert_eq!(latent.area, area, "no margin was asked for");
        for (sums, (codes, table)) in
            sums.into_iter().zip(latent.codes.iter().zip(self.sums.iter()))
        {
            for (sum, &code) in sums.iter_mut().zip(*codes) {
                *sum = table[usize::from(code)];
            }
        }
        Ok(())
    }
}

/// The share of light that a layer's dye lets through on average, `stops` from grey: `T` in
/// section 6 of the design, for all slabs in turn.
pub fn transmittance(emulsion: &Emulsion, stops: f64) -> f64 {
    let slabs = emulsion.classes.iter().zip(SLABS).flat_map(|(class, slabs)| {
        let clouds = class.crystals * class.developed(stops) * PI * class.radius * class.radius;
        let covered = 1.0 - exp(-clouds);
        iter::repeat_n(1.0 - covered * (1.0 - exp(-LN_10 * class.density)), slabs)
    });
    slabs.product()
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::grain::{COARSEST, MEDIUM_COARSENESS, SUPER16_COARSENESS};
    use crate::stock::N500T;

    /// Density over the film base, read off the chart of Kodak's 5219 by the grain kernel's fit.
    #[test]
    fn darkens_with_exposure_like_the_stock() {
        for (layer, slope) in N500T.layers.iter().zip([0.53, 0.61, 0.58]) {
            let density = |stops| -transmittance(layer, stops).log10();
            let mut last = 0.0;
            for step in -160..160 {
                let density = density(f64::from(step) / 10.0);
                assert!(density > last, "{density} at {step}");
                last = density;
            }
            let per_decade = (density(4.0) - density(-1.0)) / (5.0 * 2f64.log10());
            assert!((per_decade / slope - 1.0).abs() < 0.05, "{per_decade} instead of {slope}");
        }
    }

    /// The print and the preview without grain are set up for the stock as it is, and have to fit the
    /// coarser grain that a look asks for.
    #[test]
    fn darkens_alike_however_coarse_the_grain() {
        for by in [MEDIUM_COARSENESS, 1.0, 1.7, SUPER16_COARSENESS, COARSEST] {
            let coarse = N500T.coarser(by);
            for (layer, coarser) in N500T.layers.iter().zip(&coarse.layers) {
                for stops in -16..16 {
                    let stops = f64::from(stops);
                    let [fine, coarse] = [layer, coarser].map(|layer| transmittance(layer, stops));
                    // At 1 it is the same stock to the last bit.
                    let slack = if by == 1.0 { 0.0 } else { 1e-12 };
                    assert!((fine - coarse).abs() <= slack, "{coarse}, not {fine}, at {stops}");
                }
            }
        }
    }
}
