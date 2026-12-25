//! Develops film without grain: every pixel gets the average of all the crystals that could lie
//! there. For tests, and to judge colour and tone on their own.

use std::f64::consts::{LN_10, PI};
use std::iter;

use super::latent::{Latent, stops};
use super::{CLEAR, Develop};
use crate::dng::Area;
use crate::error::{Result, collect};
use crate::math::exp;
use crate::stock::{Emulsion, SLABS, Stock};

/// The average of a stock's grain.
pub struct Average {
    /// For each layer, a pixel's sum by its code.
    sums: [Vec<u32>; 3],
}

impl Average {
    pub fn new(stock: &Stock) -> Result<Self> {
        let layer = |emulsion: &Emulsion| {
            let sum = |code| (transmittance(emulsion, stops(code)) * f64::from(CLEAR)).round();
            collect((0..=u16::MAX).map(|code| sum(code) as u32))
        };
        let [red, green, blue] = &stock.layers;
        Ok(Self { sums: [layer(red)?, layer(green)?, layer(blue)?] })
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
        for (sums, (codes, table)) in sums.into_iter().zip(latent.codes.iter().zip(&self.sums)) {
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
}
