//! Scans the developed negative and prints it as sRGB.
//!
//! The print is CamApp's own starting look. It has not been compared with scans or prints of real
//! film.

use std::array;
use std::f64::consts::{LN_2, LN_10, LOG10_2};

use super::average::transmittance;
use crate::error::{Result, collect};
use crate::math::{exp, log2};
use crate::stock::Stock;
use crate::upright::Pixel;

/// Separates the layers further. Rows add up to 1, which keeps grey grey.
///
/// The simulated layers don't overlap, so there is no crosstalk to undo as in a real scan. This
/// stands in for the way real layers hold each other back, which film uses to purify colour.
#[rustfmt::skip]
const UNMIX: [f64; 9] = [
     1.10, -0.08, -0.02,
    -0.05,  1.12, -0.07,
    -0.01, -0.09,  1.10,
];

/// How bright grey prints, where 1 is the white of the paper.
const GREY: f64 = 0.18;

/// The paper for colour. It prints grey with about 1.2 times the contrast of the scene.
const COLOR: Paper = Paper { black: 2.35, bend: 1.7 };

/// The highest density in the table, relative to grey's. The stock stays below 2.8.
const HIGHEST: f64 = 5.0;
const STEPS: usize = 1 << 14;

/// How a paper answers to light.
pub struct Paper {
    /// Density of its darkest black.
    pub black: f64,
    /// The bend of its curve. More of it deepens the shadows and brightens the highlights.
    pub bend: f64,
}

impl Paper {
    /// The sRGB code at each step of the negative's density.
    fn codes(&self) -> Result<Vec<u8>> {
        let steps = STEPS as f64 / HIGHEST;
        let code = |step| (srgb(self.brightness(f64::from(step) / steps)) * 255.0).round() as u8;
        collect((0..STEPS as i32 + 1).map(code))
    }

    /// How bright the paper is where the negative has this density, relative to grey's. A dense
    /// negative keeps light from the paper, which leaves it white.
    fn brightness(&self, density: f64) -> f64 {
        if density <= 0.0 {
            return exp(-LN_10 * self.black);
        }
        let grey = -log2(GREY) * LOG10_2;
        let bent = exp(self.bend * LN_2 * log2(density));
        let dye = self.black * exp(-LN_2 * log2(self.black / grey) * bent);
        exp(-LN_10 * dye)
    }
}

/// The scanner and the paper, set up for one stock.
pub struct Print {
    /// From the stops of light that the red, green and blue layer hold back to steps of
    /// [`codes`](Self::codes), row by row.
    to_steps: [f32; 9],
    /// The step at which clear film would print.
    clear: [f32; 3],
    /// The sRGB code at each step.
    codes: Vec<u8>,
}

impl Print {
    pub fn new(stock: &Stock) -> Result<Self> {
        // Unexposed film is a little darker than its clear base, as some crystals always develop.
        // The scan takes both off, so the density of the base itself makes no difference.
        let fog = stock.layers.each_ref().map(|layer| stops_held(transmittance(layer, -16.0)));
        let grey: [f64; 3] = array::from_fn(|layer| {
            stops_held(transmittance(&stock.layers[layer], 0.0)) - fog[layer]
        });
        let steps = STEPS as f64 / HIGHEST;
        let to_steps: [f64; 9] = array::from_fn(|at| UNMIX[at] / grey[at % 3] * steps);
        let clear = array::from_fn(|row| {
            -(0..3).map(|layer| to_steps[row * 3 + layer] * fog[layer]).sum::<f64>() as f32
        });
        Ok(Self { to_steps: to_steps.map(|value| value as f32), clear, codes: COLOR.codes()? })
    }

    /// The same scan, printed in black and white on `paper`.
    ///
    /// Every channel prints the mean of all three, so they are equal to the last bit. Each layer has
    /// crystals of its own, which would colour the grain if the channels were kept apart.
    pub(super) fn in_black_and_white(&self, paper: &Paper) -> Result<Self> {
        let mean = |channels: [f32; 3]| channels.iter().sum::<f32>() / 3.0;
        let layers: [f32; 3] =
            array::from_fn(|layer| mean(array::from_fn(|row| self.to_steps[row * 3 + layer])));
        Ok(Self {
            to_steps: array::from_fn(|at| layers[at % 3]),
            clear: [mean(self.clear); 3],
            codes: paper.codes()?,
        })
    }

    /// Prints a row from the light that got through each layer of the negative.
    pub fn row(&self, [red, green, blue]: [&[u32]; 3], pixels: &mut [Pixel]) {
        let [rr, rg, rb, gr, gg, gb, br, bg, bb] = self.to_steps;
        let [clear_r, clear_g, clear_b] = self.clear;
        for (pixel, ((&red, &green), &blue)) in
            pixels.iter_mut().zip(red.iter().zip(green).zip(blue))
        {
            let (r, g, b) = (stops_lost(red), stops_lost(green), stops_lost(blue));
            *pixel = [
                self.code(clear_r + rr * r + rg * g + rb * b),
                self.code(clear_g + gr * r + gg * g + gb * b),
                self.code(clear_b + br * r + bg * g + bb * b),
                u8::MAX,
            ];
        }
    }

    fn code(&self, step: f32) -> u8 {
        // Casting takes anything below 0 to 0.
        self.codes[((step + 0.5) as usize).min(STEPS)]
    }
}

/// How many stops darker than [`CLEAR`](super::CLEAR) a sum is. No light at all counts as the least
/// there can be. Inlined, because that lets the compiler take several logarithms at once.
#[inline(always)]
fn stops_lost(sum: u32) -> f32 {
    (30.0 - log2(f64::from(sum.max(1)))) as f32
}

/// How many stops darker light gets.
fn stops_held(transmittance: f64) -> f64 {
    -log2(transmittance)
}

fn srgb(linear: f64) -> f64 {
    if linear <= 0.0031308 {
        linear * 12.92
    } else {
        1.055 * exp(log2(linear) * LN_2 / 2.4) - 0.055
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::film::{CLEAR, Look};
    use crate::stock::N500T;

    /// Prints film without grain, whose layers were exposed so many stops from grey.
    fn print(print: &Print, stops: [f64; 3]) -> [u8; 3] {
        let sums: [_; 3] = array::from_fn(|layer| {
            let through = transmittance(&N500T.layers[layer], stops[layer]);
            [(through * f64::from(CLEAR)).round() as u32]
        });
        let mut pixels = [[0; 4]];
        print.row(sums.each_ref().map(|sum| &sum[..]), &mut pixels);
        let [red, green, blue, alpha] = pixels[0];
        assert_eq!(alpha, 255);
        [red, green, blue]
    }

    #[test]
    fn prints_grey_in_the_middle_with_deep_blacks_and_soft_highlights() {
        let paper = Print::new(&N500T).unwrap();
        let grey = |stops| print(&paper, [stops; 3])[1];
        assert_eq!(print(&paper, [0.0; 3]), [118; 3]);
        assert!((8..=20).contains(&grey(-16.0)), "{}", grey(-16.0));
        assert!((20..=45).contains(&grey(-3.0)), "{}", grey(-3.0));
        // Shadows stay apart as far down as the stock itself tells them apart.
        let shadows: Vec<_> = [-16.0, -4.0, -3.0, -2.0, -1.0].map(grey).into();
        assert!(shadows.windows(2).all(|s| s[1] >= s[0] + 2), "{shadows:?}");
        // Where the sensor clips, and where the brightest lamps end up.
        assert!((190..=230).contains(&grey(2.5)), "{}", grey(2.5));
        assert!((250..=255).contains(&grey(7.0)), "{}", grey(7.0));
        // Highlights roll off: each stop adds less than the one before.
        let steps: Vec<_> = (0..8).map(|stop| grey(f64::from(stop))).collect();
        assert!(steps.windows(3).all(|s| s[2] - s[1] <= s[1] - s[0]), "{steps:?}");
    }

    /// The layers' curves differ a little in shape, as on real film, which tints grey away from
    /// the middle.
    #[test]
    fn keeps_a_grey_ramp_rising_and_nearly_neutral() {
        let paper = Print::new(&N500T).unwrap();
        let mut last = [0; 3];
        for step in -1600..1600 {
            let print = print(&paper, [f64::from(step) / 100.0; 3]);
            assert!(print.iter().zip(last).all(|(code, last)| *code >= last), "{step}: {print:?}");
            let spread = print.iter().max().unwrap() - print.iter().min().unwrap();
            assert!(spread <= 10, "{print:?} at {step}");
            last = print;
        }
    }

    #[test]
    fn prints_light_in_one_layer_in_its_colour() {
        let paper = Print::new(&N500T).unwrap();
        for layer in 0..3 {
            let mut stops = [-2.0; 3];
            stops[layer] = 2.0;
            let print = print(&paper, stops);
            let others = (0..3).filter(|&other| other != layer).map(|other| print[other]);
            assert!(others.max().unwrap() < print[layer] / 3, "{print:?}");
        }
    }

    fn silver() -> Print {
        let paper = Look::Silver.treatment().black_and_white.as_ref().unwrap();
        Print::new(&N500T).unwrap().in_black_and_white(paper).unwrap()
    }

    #[test]
    fn prints_black_and_white_without_a_tint() {
        let silver = silver();
        assert_eq!(print(&silver, [0.0; 3]), [118; 3]);
        for at in 0..9 * 9 * 9 {
            let stops = [at / 81, at / 9 % 9, at % 9].map(|step| f64::from(step) * 2.0 - 8.0);
            let [red, green, blue] = print(&silver, stops);
            assert!(red == green && green == blue, "{red} {green} {blue} at {stops:?}");
        }
    }

    #[test]
    fn sets_tones_further_apart_in_black_and_white_than_in_colour() {
        let (color, silver) = (Print::new(&N500T).unwrap(), silver());
        let grey = |paper: &Print, stops: i32| i32::from(print(paper, [f64::from(stops); 3])[1]);
        assert!(grey(&silver, -16) < grey(&color, -16) - 5, "{}", grey(&silver, -16));
        // Shadows as well as midtones, a stop at a time.
        for stops in -4..2 {
            let [silver, color] =
                [&silver, &color].map(|paper| grey(paper, stops + 1) - grey(paper, stops));
            assert!(silver > color, "{silver} and {color} from {stops}");
        }
        let ramp: Vec<_> = (-16..16).map(|stops| grey(&silver, stops)).collect();
        assert!(ramp.is_sorted(), "{ramp:?}");
    }

    #[test]
    fn takes_any_sum() {
        let paper = Print::new(&N500T).unwrap();
        let print = |sum: u32| {
            let mut pixels = [[0; 4]];
            paper.row([&[sum], &[sum], &[sum]], &mut pixels);
            pixels[0]
        };
        assert_eq!(print(0), [255; 4]);
        assert_eq!(print(0), print(1));
        assert_eq!(print(u32::MAX), print(CLEAR));
    }
}
