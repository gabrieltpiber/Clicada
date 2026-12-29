//! Scans the developed negative and prints it as sRGB.
//!
//! The print is clicada's own starting look. It has not been compared with scans or prints of real
//! film.

use std::array;
use std::f64::consts::{LN_2, LN_10, LOG10_2};
use std::sync::Arc;

use super::average::transmittance;
use crate::cache::Cache;
use crate::error::{Result, zeroed};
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
const COLOR: Paper = Paper { black: 2.35, bend: 1.7, base: 0.0 };

/// The print that every look in colour starts from.
#[rustfmt::skip]
const PLAIN: Grade = Grade {
    extra_stops: 0.0,
    separation: [
        1.0, 0.0, 0.0,
        0.0, 1.0, 0.0,
        0.0, 0.0, 1.0,
    ],
    papers: [COLOR; 3],
};

/// The highest density in the table, relative to grey's. The stock stays below 2.8.
const HIGHEST: f64 = 5.0;
const STEPS: usize = 1 << 14;

/// How a look prints its negative.
pub enum Finish {
    /// As [`Print::new`] does.
    Plain,
    Graded(Grade),
    BlackAndWhite(Paper),
}

impl Finish {
    /// How much more light the film gets than the photo asks for, in stops.
    pub fn extra_stops(&self) -> f32 {
        match self {
            Self::Graded(grade) => grade.extra_stops,
            Self::Plain | Self::BlackAndWhite(_) => 0.0,
        }
    }
}

/// What gives a print in colour its character. Grey prints as grey, and as bright, in all of them.
pub struct Grade {
    /// Stops of light that the film gets on top, and that the print takes off again. They lift the
    /// shadows out of the toe of the stock, where it no longer tells them apart.
    pub extra_stops: f32,
    /// Separates the layers further than [`UNMIX`] does. Its rows add up to 1 as well.
    pub separation: [f64; 9],
    /// The paper of the red, green and blue channel. All papers print grey alike, so where they
    /// differ, they tint the shadows and highlights and leave the midtones natural.
    pub papers: [Paper; 3],
}

/// How a paper answers to light.
#[derive(Clone, Copy, PartialEq)]
pub struct Paper {
    /// Density of its darkest black.
    pub black: f64,
    /// The bend of its curve. More of it deepens the shadows and brightens the highlights.
    pub bend: f64,
    /// Density of the paper itself, under any dye. White has none. Cream has the most in blue.
    pub base: f64,
}

impl Paper {
    /// How bright the paper is where the negative has this density, relative to grey's. A dense
    /// negative keeps light from the paper, which leaves it [white](Self::white).
    fn brightness(&self, density: f64) -> f64 {
        if density <= 0.0 {
            return exp(-LN_10 * self.black);
        }
        // Grey and black are as dense as on white paper, so the dye makes up for the base.
        let [grey, black] = [-log2(GREY) * LOG10_2, self.black].map(|density| density - self.base);
        let bent = exp(self.bend * LN_2 * log2(density));
        let dye = black * exp(-LN_2 * log2(black / grey) * bent);
        exp(-LN_10 * (self.base + dye))
    }

    /// How bright the paper is without any dye.
    fn white(&self) -> f64 {
        exp(-LN_10 * self.base)
    }
}

/// The sRGB codes of the red, green and blue channel at each step of the negative's density.
type Codes = Vec<[u8; 3]>;

/// The latest codes, 48 KiB each: the plain print that every render starts from, and those of the
/// last few looks and lifts.
static CODES: Cache<([Paper; 3], f32), Codes, 4> = Cache::new();

/// The codes for a scan of the papers that is `lift` stops brighter.
fn codes(papers: &[Paper; 3], lift: f32) -> Result<Arc<Codes>> {
    CODES.get((*papers, lift), || work_out_codes(papers, lift))
}

fn work_out_codes(papers: &[Paper; 3], lift: f32) -> Result<Codes> {
    let steps = STEPS as f64 / HIGHEST;
    let gain = exp(LN_2 * f64::from(lift));
    let mut codes: Codes = zeroed(STEPS + 1)?;
    for (channel, paper) in papers.iter().enumerate() {
        if let Some(same) = papers[..channel].iter().position(|other| other == paper) {
            codes.iter_mut().for_each(|codes| codes[channel] = codes[same]);
            continue;
        }
        let ends = [paper.brightness(0.0), paper.white()];
        for (step, codes) in codes.iter_mut().enumerate() {
            let brightness = lifted(paper.brightness(step as f64 / steps), ends, gain);
            codes[channel] = (srgb(brightness) * 255.0).round() as u8;
        }
    }
    Ok(codes)
}

/// Makes the scan of a paper `gain` times as bright.
///
/// Shadows get all of that, grey nearly all, and what is brighter ever less. The `black` and the
/// `white` of the paper stay where they are, so lamps and the dark keep their character.
fn lifted(brightness: f64, [black, white]: [f64; 2], gain: f64) -> f64 {
    if gain == 1.0 {
        return brightness;
    }
    let above = (brightness - black) / (white - black);
    let raised = above * gain / (1.0 + (gain * gain - 1.0) * above * above).sqrt();
    black + (white - black) * raised
}

/// The scanner and the paper, set up for one stock.
pub struct Print {
    /// From the stops of light that the red, green and blue layer hold back to steps of
    /// [`codes`](Self::codes), row by row.
    to_steps: [f32; 9],
    /// The step at which clear film would print.
    clear: [f32; 3],
    /// The sRGB codes at each step.
    codes: Arc<Codes>,
    /// To print the same negative in another way.
    stock: Stock,
    /// Whether this is the print that [`new`](Self::new) makes.
    plain: bool,
}

impl Print {
    pub fn new(stock: &Stock) -> Result<Self> {
        Ok(Self { plain: true, ..Self::graded(stock, &PLAIN, 0.0)? })
    }

    /// The print that `finish` asks for of the same stock, with a scan `lift` stops brighter. How
    /// this one is finished makes no difference. Returns nothing if it is like that already.
    pub(super) fn finished(&self, finish: &Finish, lift: f32) -> Result<Option<Self>> {
        match finish {
            Finish::Plain if lift == 0.0 && self.plain => Ok(None),
            Finish::Plain if lift == 0.0 => Self::new(&self.stock).map(Some),
            Finish::Plain => Self::graded(&self.stock, &PLAIN, lift).map(Some),
            Finish::Graded(grade) => Self::graded(&self.stock, grade, lift).map(Some),
            Finish::BlackAndWhite(paper) => {
                Self::in_black_and_white(&self.stock, paper, lift).map(Some)
            }
        }
    }

    fn graded(stock: &Stock, grade: &Grade, lift: f32) -> Result<Self> {
        let (to_steps, clear) = scanner(stock, grade);
        Ok(Self {
            to_steps,
            clear,
            codes: codes(&grade.papers, lift)?,
            stock: *stock,
            plain: false,
        })
    }

    /// The scan of the plain print, printed in black and white on `paper`.
    ///
    /// Every channel prints the mean of all three, so they are equal to the last bit. Each layer has
    /// crystals of its own, which would colour the grain if the channels were kept apart.
    fn in_black_and_white(stock: &Stock, paper: &Paper, lift: f32) -> Result<Self> {
        let (to_steps, clear) = scanner(stock, &PLAIN);
        let mean = |channels: [f32; 3]| channels.iter().sum::<f32>() / 3.0;
        let layers: [f32; 3] =
            array::from_fn(|layer| mean(array::from_fn(|row| to_steps[row * 3 + layer])));
        Ok(Self {
            to_steps: array::from_fn(|at| layers[at % 3]),
            clear: [mean(clear); 3],
            codes: codes(&[*paper; 3], lift)?,
            stock: *stock,
            plain: false,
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
                self.code(0, clear_r + rr * r + rg * g + rb * b),
                self.code(1, clear_g + gr * r + gg * g + gb * b),
                self.code(2, clear_b + br * r + bg * g + bb * b),
                u8::MAX,
            ];
        }
    }

    fn code(&self, channel: usize, step: f32) -> u8 {
        // Casting takes anything below 0 to 0.
        self.codes[((step + 0.5) as usize).min(STEPS)][channel]
    }
}

/// The [`to_steps`](Print::to_steps) and [`clear`](Print::clear) film of a print of `stock`. They come
/// from nothing but the stock and the grade.
fn scanner(stock: &Stock, grade: &Grade) -> ([f32; 9], [f32; 3]) {
    // Unexposed film is a little darker than its clear base, as some crystals always develop.
    // The scan takes both off, so the density of the base itself makes no difference.
    let fog = stock.layers.each_ref().map(|layer| stops_held(transmittance(layer, -16.0)));
    let grey: [f64; 3] = array::from_fn(|layer| {
        let stops = f64::from(grade.extra_stops);
        stops_held(transmittance(&stock.layers[layer], stops)) - fog[layer]
    });
    let steps = STEPS as f64 / HIGHEST;
    let to_steps: [f64; 9] = array::from_fn(|at| {
        let (row, layer) = (at / 3 * 3, at % 3);
        let unmixed: f64 =
            (0..3).map(|from| grade.separation[row + from] * UNMIX[from * 3 + layer]).sum();
        unmixed / grey[layer] * steps
    });
    let clear = array::from_fn(|row| {
        -(0..3).map(|layer| to_steps[row * 3 + layer] * fog[layer]).sum::<f64>() as f32
    });
    let to_steps = to_steps.map(|value| value as f32);
    (to_steps, clear)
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
    use crate::film::contract::{self, Grey};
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

    fn finished(look: Look, lift: f32) -> Print {
        let plain = Print::new(&N500T).unwrap();
        plain.finished(&look.treatment().finish, lift).unwrap().unwrap_or(plain)
    }

    fn silver() -> Print {
        finished(Look::Silver, 0.0)
    }

    /// What a grey ramp prints, from 16 stops under grey to as many above it.
    fn ramp(look: Look, lift: f32) -> impl Iterator<Item = (f64, [u8; 3])> {
        let paper = finished(look, lift);
        let extra = f64::from(look.treatment().finish.extra_stops());
        let stops = (-1600..1600).map(|step| f64::from(step) / 100.0);
        stops.map(move |stops| (stops, print(&paper, [stops + extra; 3])))
    }

    /// Looks can tint the dark and the light, but have to leave what lies between alone, unless they promise
    /// to cross there.
    #[test]
    fn prints_grey_as_grey_in_every_look() {
        const NEUTRAL: u8 = 8;
        for look in Look::ALL {
            let mut last = [0; 3];
            let mut widest = 0;
            for (stops, print) in ramp(look, 0.0) {
                assert!(print.iter().zip(last).all(|(code, last)| *code >= last), "{print:?}");
                last = print;
                if stops == 0.0 {
                    assert_eq!(print, [118; 3], "{look:?}");
                }
                if stops.abs() < 0.5 {
                    widest = widest.max(print.iter().max().unwrap() - print.iter().min().unwrap());
                }
            }
            match contract::of(look).grey {
                Grey::Neutral => assert!(widest <= NEUTRAL, "{widest} apart in {look:?}"),
                Grey::Crossed(spread) => {
                    assert!(*spread.start() > NEUTRAL, "{look:?} doesn't have to cross");
                    assert!(spread.contains(&widest), "{widest} apart in {look:?}");
                }
            }
        }
    }

    /// Unexposed film prints a clean black by day, and shadows stay apart right above it.
    #[test]
    fn prints_daylight_from_a_clean_black() {
        let prints: Vec<_> = ramp(Look::Daylight, 0.0).map(|(_, print)| print).collect();
        let at = |stops: i32| prints[((16 + stops) * 100) as usize];
        let black = at(-16);
        assert!(black.iter().all(|code| (9..=13).contains(code)), "{black:?}");
        assert_eq!(at(0), [118; 3]);
        for stops in -5..0 {
            let (here, next) = (at(stops), at(stops + 1));
            let apart = (0..3).all(|channel| next[channel] >= here[channel] + 3);
            assert!(apart, "{here:?} and {next:?} at {stops}");
        }
    }

    #[test]
    fn keeps_a_print_that_a_look_does_not_change() {
        let plain = Print::new(&N500T).unwrap();
        for look in [Look::Tungsten, Look::Midnight] {
            let finish = &look.treatment().finish;
            assert!(plain.finished(finish, 0.0).unwrap().is_none(), "{look:?}");
            assert!(plain.finished(finish, 0.1).unwrap().is_some(), "{look:?}");
        }
    }

    /// However a print is finished already, the next finish starts from the stock.
    #[test]
    fn finishes_a_print_alike_whatever_it_was_before() {
        let plain = Print::new(&N500T).unwrap();
        let parts = |print: &Print| (print.to_steps, print.clear, print.codes.clone());
        let used = Look::ALL.map(|look| (look, finished(look, 1.0)));
        for after in Look::ALL {
            let finish = &after.treatment().finish;
            for lift in [0.0, 0.5] {
                let once = parts(&finished(after, lift));
                for (before, used) in &used {
                    let twice = used.finished(finish, lift).unwrap().unwrap();
                    assert!(parts(&twice) == once, "{after:?} after {before:?}");
                }
            }
        }
        // Back to where it started, after which there is nothing left to do.
        let back = finished(Look::NightCity, 0.0).finished(&Finish::Plain, 0.0).unwrap().unwrap();
        assert!(parts(&back) == parts(&plain));
        assert!(back.finished(&Finish::Plain, 0.0).unwrap().is_none());
    }

    #[test]
    fn lifts_the_scan_between_its_black_and_its_white() {
        for look in Look::ALL {
            let steps = [-2.0, -1.0, 0.0, 1.0, 2.0]
                .map(|lift| ramp(look, lift).map(|(_, print)| print).collect::<Vec<_>>());
            let papers = match &look.treatment().finish {
                Finish::Plain => PLAIN.papers,
                Finish::Graded(grade) => grade.papers,
                Finish::BlackAndWhite(paper) => [*paper; 3],
            };
            let white = papers.map(|paper| (srgb(paper.white()) * 255.0).round() as u8);
            let mut dimmest = 0;
            for prints in steps.windows(2) {
                let (darker, lighter) = (&prints[0], &prints[1]);
                assert_eq!(darker[0], lighter[0], "the black moved in {look:?}");
                assert!(lighter.is_sorted_by(|a, b| (0..3).all(|at| a[at] <= b[at])), "{look:?}");
                let above =
                    |stops: usize| (darker[(16 + stops) * 100], lighter[(16 + stops) * 100]);
                for channel in 0..3 {
                    let (darker, lighter) = above(0);
                    // A paper whose black is pale leaves grey less room below it.
                    assert!(lighter[channel] > darker[channel] + 15, "grey in {look:?}");
                    // A white lamp stays as white as its paper, however dark the scan.
                    let (darker, lighter) = above(15);
                    assert!((darker[channel]..=white[channel]).contains(&lighter[channel]));
                    dimmest = dimmest.max(white[channel] - darker[channel]);
                }
            }
            let dimmed = contract::of(look).dimmed;
            assert!(dimmed.contains(&dimmest), "{dimmest} under the paper in {look:?}");
        }
    }

    #[test]
    fn counts_the_lift_in_stops() {
        let black = COLOR.brightness(0.0);
        for lift in [-2.0, -1.0, 1.0, 2.0] {
            let gain = exp(LN_2 * lift);
            let ends = [black, 1.0];
            let stops = |brightness| log2(lifted(brightness, ends, gain) / brightness);
            let (shadow, grey) = (stops(GREY / 16.0), stops(GREY));
            assert!((grey / lift - 1.0).abs() < 0.2, "{grey} instead of {lift}");
            // The black of the paper takes its share of a shadow and stays as it is.
            assert!((0.4..1.0).contains(&(shadow / lift)), "{shadow} of {lift}");
            assert_eq!(lifted(black, ends, gain), black);
            assert!((lifted(1.0, ends, gain) - 1.0).abs() < 1e-12);
            // The opposite lift takes it back.
            for brightness in [0.01, GREY, 0.5, 0.95] {
                let back = lifted(lifted(brightness, ends, gain), ends, 1.0 / gain);
                assert!((back - brightness).abs() < 1e-9, "{back} from {brightness}");
            }
        }
    }

    /// The base takes light from the highlights alone, and no lift brings it back.
    #[test]
    fn prints_highlights_no_brighter_than_the_paper_itself() {
        let cream = Paper { base: 0.05, ..COLOR };
        assert_eq!(COLOR.white(), 1.0);
        assert_eq!(cream.brightness(0.0), COLOR.brightness(0.0));
        assert!((cream.brightness(1.0) - GREY).abs() < 1e-9);
        let white = cream.white();
        assert!((white - 10f64.powf(-0.05)).abs() < 1e-9);
        let lamp = cream.brightness(HIGHEST);
        assert!(lamp <= white && lamp > white * 0.99, "{lamp} on {white}");
        for gain in [0.25, 4.0] {
            let lifted = lifted(white, [cream.brightness(0.0), white], gain);
            assert!((lifted - white).abs() < 1e-12, "{lifted} instead of {white}");
        }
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
