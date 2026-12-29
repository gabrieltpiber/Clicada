//! What the lens lays on the film: the light each colour layer takes, with 18% grey at 1.

use std::array;

use crate::demosaic::Colors;
use crate::dng::{BLUE, CameraColor, GREEN, RED, black_body_xyz};
use crate::error::{Result, ensure};
use crate::math::{exp, log2};

/// From XYZ to the light in each layer, before balancing: the primaries of sRGB.
///
/// Film layers do not follow XYZ, so this is a choice. These sensitivities lie far enough apart
/// that 5500 K grey takes 1.25 stops more blue and 0.7 stops less red than green on film balanced
/// for 3200 K, close to the design's +1.4 and -0.7. A scan of balanced grey also needs no other
/// matrix to look right.
#[rustfmt::skip]
const XYZ_TO_LAYERS: [f64; 9] = [
     3.2404542, -1.5371385, -0.4985314,
    -0.9692660,  1.8760108,  0.0415560,
     0.0556434, -0.2040259,  1.0572252,
];

const GREY: f64 = 0.18;

/// The most stops of exposure compensation, either way.
const MAX_STOPS: f32 = 8.0;

/// A sample from here to 1 has clipped: how bright the light was is lost.
const CLIPPED: f32 = 0.99;

/// A sample from here on may have clipped. Noise leaves some of the samples in a blown area short of
/// white, so what is made up for clipped ones has to set in gradually.
const NEARLY_CLIPPED: f32 = 0.85;

/// A channel or layer that answers balanced light more weakly than this, next to the strongest, says
/// nothing.
const MIN_RESPONSE: f64 = 1e-3;

/// Turns linear camera colour into the exposure of the red, green and blue layers.
pub struct LayerExposure {
    /// Scales camera colour so balanced grey has equal channels, the strongest unchanged.
    balance: [f32; 3],
    /// From balanced camera colour to layers, row by row.
    to_layers: [f32; 9],
    /// How bright balanced light counts as where every channel has clipped. That is just enough to
    /// clip them all, unless the exposure was [matched to](Self::matched_to) another.
    blown: f32,
    /// Where this camera's balanced green channel sits between red and blue in log space:
    /// `.0` for warm highlights (`R >= B`, calibrated to linear film-layer `p = 0.40` so sunlit skin
    /// and warm highlights roll off without turning yellow or magenta on overlapping phone sensors),
    /// `.1` for cool highlights (`B > R`, following the black-body curve for this camera).
    green_share: (f64, f64),
}

impl LayerExposure {
    /// `kelvin` is the light in which the film sees grey as grey, whatever white balance the camera
    /// recorded. `baseline_exposure` is what the camera asks for and `stops` what the photographer
    /// adds.
    pub fn new(
        camera: &CameraColor,
        kelvin: u32,
        baseline_exposure: f32,
        stops: f32,
    ) -> Result<Self> {
        check_stops(stops)?;
        let response = product(&camera.from_xyz, &black_body_xyz(f64::from(kelvin)));
        ensure!(
            all_respond(&response),
            "The DNG's colour matrices don't describe a camera that sees light of {kelvin} K."
        );
        Self::balanced_for(camera, response, baseline_exposure, stops)
    }

    /// Like [`new`](Self::new), but the film sees grey as grey in the light that the camera recorded.
    /// `neutral` is the DNG's AsShotNeutral: what the camera's channels answered to grey, at any
    /// scale. It is taken as it is. No colour temperature could stand for it, as light can also be
    /// greener or pinker than a black body.
    pub fn as_shot(
        camera: &CameraColor,
        neutral: [f32; 3],
        baseline_exposure: f32,
        stops: f32,
    ) -> Result<Self> {
        check_stops(stops)?;
        let response = neutral.map(f64::from);
        // Unlike the light of a black body, this can be of any colour. If a layer hardly saw it,
        // balancing would raise next to nothing to grey.
        let layers = product(&XYZ_TO_LAYERS, &product(&camera.to_xyz, &response));
        ensure!(
            all_respond(&response) && all_respond(&layers),
            "The DNG's AsShotNeutral is too strong a colour to balance film for."
        );
        Self::balanced_for(camera, response, baseline_exposure, stops)
    }

    /// Film that sees grey as grey where the camera's channels answer it with `response`.
    fn balanced_for(
        camera: &CameraColor,
        response: [f64; 3],
        baseline_exposure: f32,
        stops: f32,
    ) -> Result<Self> {
        let strongest = response.iter().copied().fold(0.0, f64::max);
        // Balanced grey answers 1 in each channel, so rows that add up to 1 give it equal layers.
        let row = |layer: usize| -> Result<[f64; 3]> {
            let row: [f64; 3] = array::from_fn(|channel| {
                let light = array::from_fn(|axis| camera.to_xyz[axis * 3 + channel]);
                let sensitivity = array::from_fn(|axis| XYZ_TO_LAYERS[layer * 3 + axis]);
                dot(&sensitivity, &light) * response[channel]
            });
            let grey = row[0] + row[1] + row[2];
            ensure!(grey > 0.0, "The DNG's colour matrices are too coarse to expose film with.");
            Ok(row.map(|weight| weight / grey))
        };
        let rows = [row(RED)?, row(GREEN)?, row(BLUE)?];
        let stops = f64::from(baseline_exposure) + f64::from(stops);
        let exposure = exp(stops * std::f64::consts::LN_2) / GREY;
        let balance = response.map(|channel| (strongest / channel) as f32);
        let green_share = black_body_green_share(camera);
        Ok(Self {
            balance,
            to_layers: array::from_fn(|at| (rows[at / 3][at % 3] * exposure) as f32),
            blown: strongest_of(&balance),
            green_share,
        })
    }

    /// The same exposure, made as bright as `other`, which is balanced for its own light: grey in
    /// that light exposes the green layer equally in both. Without this, a balance far from it would
    /// expose the photo differently too, as another channel answers the most strongly.
    ///
    /// Light that clips every channel is as bright and as neutral in both as well.
    pub fn matched_to(self, other: &Self) -> Self {
        // The balance of a channel is the inverse of how strongly it answers that grey.
        let green = |exposure: &Self| -> f32 {
            let grey = (0..3).map(|at| exposure.balance[at] / other.balance[at]);
            grey.zip(&exposure.to_layers[3..6]).map(|(light, weight)| light * weight).sum()
        };
        let scale = green(other) / green(&self);
        // Matrices that no real camera has could leave the green layer without any of that grey.
        let scale = if scale.is_finite() && scale > 0.0 { scale } else { 1.0 };
        // Rows of layers add up to the same in both before they are scaled, so what they make of
        // blown light only stays the same if that is scaled the other way.
        Self {
            to_layers: self.to_layers.map(|weight| weight * scale),
            blown: other.blown / scale,
            ..self
        }
    }

    /// The same exposure with a filter in front of the lens. Its rows say how much a layer takes of
    /// the light that the red, the green and the blue one got before.
    pub fn through(self, filter: &[f32; 9]) -> Self {
        let to_layers = array::from_fn(|at| {
            let (row, channel) = (at / 3 * 3, at % 3);
            (0..3).map(|layer| filter[row + layer] * self.to_layers[layer * 3 + channel]).sum()
        });
        Self { to_layers, ..self }
    }

    /// Exposes a row. `layers` takes the red, the green and then the blue layer. `missing` takes how
    /// surely light is missing from a pixel because it clipped, from 0 to 1. Only its colour is made
    /// up here. How strong it was is up to [`Lamps`](super::lamps::Lamps).
    ///
    /// Noise below black stays negative, and so does light too pure for film until
    /// [`limit_purity`] has seen it.
    pub fn row(&self, colors: &Colors, layers: &mut [f32], missing: &mut [f32]) {
        self.row_with(colors, layers, missing, |light| light);
    }

    /// [Exposes](Self::row) a row behind a lens. `shares` says how much each pixel gets of its red, green
    /// and blue light. The samples as they are still tell what clipped.
    pub fn row_behind(
        &self,
        colors: &Colors,
        layers: &mut [f32],
        missing: &mut [f32],
        mut shares: impl Iterator<Item = [f32; 3]>,
    ) {
        self.row_with(colors, layers, missing, |light| {
            let shares = shares.next().expect("shares for every pixel");
            array::from_fn(|channel| light[channel] * shares[channel])
        });
    }

    #[inline(always)]
    fn row_with(
        &self,
        [red, green, blue]: &Colors,
        layers: &mut [f32],
        missing: &mut [f32],
        mut pass: impl FnMut([f32; 3]) -> [f32; 3],
    ) {
        let (layer_red, others) = layers.split_at_mut(red.len());
        let (layer_green, layer_blue) = others.split_at_mut(red.len());
        let [rr, rg, rb, gr, gg, gb, br, bg, bb] = self.to_layers;
        for (x, missing) in missing.iter_mut().enumerate() {
            let light;
            (light, *missing) = self.balanced([red[x], green[x], blue[x]]);
            let [r, g, b] = pass(light);
            layer_red[x] = rr * r + rg * g + rb * b;
            layer_green[x] = gr * r + gg * g + gb * b;
            layer_blue[x] = br * r + bg * g + bb * b;
        }
    }

    /// Balances a pixel's channels, and tells how surely light is missing.
    ///
    /// One channel can clip without a loss, as the other two tell how strong the light was. Once a
    /// second one has clipped, they no longer do: the third alone could mean a weak white light or a
    /// strong coloured one.
    #[inline(always)]
    fn balanced(&self, samples: [f32; 3]) -> ([f32; 3], f32) {
        let light = array::from_fn(|at| samples[at] * self.balance[at]);
        if samples.iter().all(|&sample| sample <= NEARLY_CLIPPED) {
            return (light, 0.0);
        }
        let [red, green, blue] = samples.map(clipped);
        let second = red.min(green).max(red.max(green).min(blue));
        (self.recover(light, [red, green, blue]), second)
    }

    /// Raises the clipped ones of three balanced channels to what the others make likely. Camera
    /// channels clip at different strengths of light, so a lamp left alone would turn magenta or
    /// green. Channels that did not clip stay as they are.
    ///
    /// No channel of the result falls when any sample rises. So whatever its colour, light never
    /// gets darker here by getting stronger. The one exception is an exposure made as bright as
    /// another whose blown light is weaker: a channel beyond that has to come down to it as the last
    /// one clips, or lamps would not be white.
    fn recover(&self, light: [f32; 3], clipped: [f32; 3]) -> [f32; 3] {
        let towards = |at: usize, goal: f32| light[at] + clipped[at] * (goal - light[at]);
        // Every channel that did not clip sets a limit to how much white light there can have been.
        // Going up to the lowest keeps balanced light grey at any strength. Where all have clipped,
        // the light counts as white that just blows them all.
        let grey = (0..3).map(|at| towards(at, self.blown)).fold(f32::INFINITY, f32::min);
        let [red, green, blue] = light.map(|channel| channel.max(grey));
        // The green of a clipped highlight lies between its red and blue at a share calibrated to
        // this camera's colour matrix. Warm highlights (`R >= B`) stay conservative so overlapping
        // phone sensors do not inflate green and stain sunlit skin yellow; cool highlights (`B > R`)
        // follow the camera's black-body curve. Using `warm_share <= cool_share` keeps `black_body`
        // continuous at `R == B` and monotonic in every channel.
        let warm = light[RED].clamp(0.0, f32::MAX);
        let cool = light[BLUE].clamp(0.0, f32::MAX);
        let black_body = if warm > 0.0 && cool > 0.0 {
            let share = if warm >= cool { self.green_share.0 } else { self.green_share.1 };
            let log_g = share * log2(f64::from(warm)) + (1.0 - share) * log2(f64::from(cool));
            exp(log_g * std::f64::consts::LN_2) as f32
        } else {
            0.0
        };
        let green = green.max(towards(GREEN, black_body));
        // Lamps are at least as red as they are green.
        let red = red.max(towards(RED, green));
        let recovered = [red, green, blue];
        if self.blown >= strongest_of(&self.balance) {
            return recovered;
        }
        let all_clipped = clipped.into_iter().fold(1.0, f32::min);
        recovered.map(|channel| channel - all_clipped * (channel - self.blown).max(0.0))
    }
}

fn check_stops(stops: f32) -> Result<()> {
    ensure!(
        stops.abs() <= MAX_STOPS,
        "The film can be exposed at most {MAX_STOPS} stops more or less."
    );
    Ok(())
}

/// Whether every channel or layer sees a light. NaN counts as not seeing it.
fn all_respond(channels: &[f64; 3]) -> bool {
    let strongest = channels.iter().copied().fold(0.0, f64::max);
    channels.iter().all(|&channel| channel > strongest * MIN_RESPONSE)
}

fn strongest_of(channels: &[f32; 3]) -> f32 {
    channels.iter().copied().fold(0.0, f32::max)
}

/// Inverse of [`XYZ_TO_LAYERS`]: from linear sRGB film layers back to CIE XYZ.
#[rustfmt::skip]
const LAYERS_TO_XYZ: [f64; 9] = [
    0.4124564, 0.3575761, 0.1804375,
    0.2126729, 0.7151522, 0.0721750,
    0.0193339, 0.1191920, 0.9503041,
];

/// Log-space green share of warm skin / terracotta in linear film-layer space (0.40 matches both
/// light and dark ColorChecker skin patches while keeping warm lamps amber rather than magenta).
const WARM_LAYER_GREEN_SHARE: f64 = 0.40;

/// Camera-space log green shares `(warm, cool)` between red and blue, invariant to white balance.
fn black_body_green_share(camera: &CameraColor) -> (f64, f64) {
    let share_between = |a: [f64; 3], b: [f64; 3]| -> Option<f64> {
        let ca = product(&camera.from_xyz, &a);
        let cb = product(&camera.from_xyz, &b);
        if !all_respond(&ca) || !all_respond(&cb) {
            return None;
        }
        let ratio = array::from_fn::<_, 3, _>(|c| ca[c] / cb[c]);
        let span = log2(ratio[RED] / ratio[BLUE]);
        if !span.is_finite() || span.abs() < 1e-3 {
            return None;
        }
        Some((log2(ratio[GREEN] / ratio[BLUE]) / span).clamp(0.25, 0.75))
    };
    let cool = share_between(black_body_xyz(2400.0), black_body_xyz(5500.0)).unwrap_or(0.5);
    let grey = product(&LAYERS_TO_XYZ, &[1.0, 1.0, 1.0]);
    let warm_ref =
        product(&LAYERS_TO_XYZ, &[2.0, exp(WARM_LAYER_GREEN_SHARE * std::f64::consts::LN_2), 1.0]);
    let warm = share_between(warm_ref, grey).unwrap_or(0.4).min(cool);
    (warm, cool)
}

/// How surely a sample has clipped, from 0 to 1.
fn clipped(sample: f32) -> f32 {
    let near = ((sample - NEARLY_CLIPPED) / (CLIPPED - NEARLY_CLIPPED)).clamp(0.0, 1.0);
    near * near
}

/// The share of the strongest layer up to which the others may fall short of it unchanged.
const FREE_PURITY: f32 = 0.8;

/// No layer falls further short than this. Real layers always catch a little of each other's light.
const MAX_PURITY: f32 = 0.95;

/// Exposures between which the limit on purity sets in. In darker light it would hardly show, since
/// 5% of that lies in the film's toe, but it would raise the noise of dark areas above zero.
const PURE_UNDER: f32 = 1.0;
const LIMITED_FROM: f32 = 4.0;

/// Limits the purity of a row of light, whose layers follow each other.
pub fn limit_purity(layers: &mut [f32]) {
    let (red, others) = layers.split_at_mut(layers.len() / 3);
    let (green, blue) = others.split_at_mut(red.len());
    for (red, (green, blue)) in red.iter_mut().zip(green.iter_mut().zip(blue)) {
        [*red, *green, *blue] = into_gamut([*red, *green, *blue]);
    }
}

/// Brings light no film could record as purely, such as that of an LED, into its reach. The matrix
/// gives such light a negative exposure in some layer. Infinite light comes back finite.
#[inline(always)]
fn into_gamut(layers: [f32; 3]) -> [f32; 3] {
    let layers = layers.map(|layer| layer.clamp(f32::MIN, f32::MAX));
    let [red, green, blue] = layers;
    let strongest = red.max(green).max(blue);
    let weakest = red.min(green).min(blue);
    if strongest <= PURE_UNDER || weakest >= strongest * (1.0 - FREE_PURITY) {
        return layers;
    }
    let strength = ((strongest - PURE_UNDER) / (LIMITED_FROM - PURE_UNDER)).min(1.0);
    layers.map(|layer| {
        let purity = 1.0 - layer / strongest;
        if purity <= FREE_PURITY {
            return layer;
        }
        // Approaches 1 as the excess grows without end.
        let excess = (purity - FREE_PURITY) / (MAX_PURITY - FREE_PURITY);
        let limited = 1.0 - 1.0 / (1.0 + excess);
        let limited = FREE_PURITY + (MAX_PURITY - FREE_PURITY) * limited;
        // Weighted one by one: next to a layer far below zero, the limit would be lost in rounding.
        layer * (1.0 - strength) + strongest * (1.0 - limited) * strength
    })
}

fn dot(a: &[f64; 3], b: &[f64; 3]) -> f64 {
    a[0] * b[0] + a[1] * b[1] + a[2] * b[2]
}

fn product(matrix: &[f64; 9], vector: &[f64; 3]) -> [f64; 3] {
    array::from_fn(|row| dot(&[matrix[row * 3], matrix[row * 3 + 1], matrix[row * 3 + 2]], vector))
}

#[cfg(test)]
pub mod tests {
    use super::super::look::{Look, Treatment};
    use super::*;

    /// The balance of the film in most of these tests.
    pub const TUNGSTEN_KELVIN: u32 = 3200;

    /// How strongly a camera's channels answer. In tungsten light green clips first in one and red
    /// in the other. Blue is last in both.
    pub const GREEN_FIRST: [f64; 3] = [0.35, 1.0, 0.7];
    pub const RED_FIRST: [f64; 3] = [0.7, 1.0, 1.2];

    /// A camera whose primaries are those of the layers.
    pub fn camera(gains: [f64; 3]) -> CameraColor {
        #[rustfmt::skip]
        let to_xyz = [
            0.4124564, 0.3575761, 0.1804375,
            0.2126729, 0.7151522, 0.0721750,
            0.0193339, 0.1191920, 0.9503041,
        ];
        CameraColor {
            from_xyz: array::from_fn(|at| XYZ_TO_LAYERS[at] * gains[at / 3]),
            to_xyz: array::from_fn(|at| to_xyz[at] / gains[at % 3]),
        }
    }

    /// A camera whose channels overlap as much as those of a phone.
    pub fn overlapping_camera() -> CameraColor {
        CameraColor {
            from_xyz: [0.75, -0.20, -0.08, -0.40, 1.25, 0.16, -0.07, 0.24, 0.50],
            #[rustfmt::skip]
            to_xyz: [
                1.456_052_8, 0.200_561_0, 0.168_788_9,
                0.468_637_5, 0.916_921_1, -0.218_432_8,
                -0.021_098_6, -0.412_043_6, 2.128_478_2,
            ],
        }
    }

    pub fn exposure() -> LayerExposure {
        LayerExposure::new(&camera(GREEN_FIRST), TUNGSTEN_KELVIN, 0.0, 0.0).unwrap()
    }

    /// XYZ of a low-pressure sodium lamp.
    pub const SODIUM: [f64; 3] = [0.569 / 0.421, 1.0, 0.01 / 0.421];

    /// What `camera` makes of `light` that gives grey this strength. Strength 1 is 18% grey under
    /// 3200 K. No sensor answers light with less than nothing.
    pub fn sensed(camera: &CameraColor, light: &[f64; 3], strength: f64) -> [f32; 3] {
        let tungsten = product(&camera.from_xyz, &black_body_xyz(3200.0));
        let strongest = tungsten.iter().copied().fold(0.0, f64::max);
        product(&camera.from_xyz, light)
            .map(|channel| (channel / strongest * GREY * strength).clamp(0.0, 1.0) as f32)
    }

    /// The camera's response to a black body that lights grey to `strength`, before it clips.
    /// Strength 1 is 18% grey under 3200 K.
    fn lit(kelvin: f64, strength: f64) -> [f32; 3] {
        let strongest = |light: &[f64; 3]| light.iter().copied().fold(0.0, f64::max);
        let tungsten = product(&camera(GREEN_FIRST).from_xyz, &black_body_xyz(3200.0));
        let light = product(&camera(GREEN_FIRST).from_xyz, &black_body_xyz(kelvin));
        light.map(|channel| (channel / strongest(&tungsten) * GREY * strength) as f32)
    }

    fn expose(exposure: &LayerExposure, light: [f32; 3]) -> ([f32; 3], bool) {
        let (mut layers, mut missing) = ([0.0; 3], [0.0]);
        exposure.row(&light.map(|channel| vec![channel.min(1.0)]), &mut layers, &mut missing);
        limit_purity(&mut layers);
        (layers, light.iter().all(|&channel| channel >= CLIPPED))
    }

    #[test]
    fn sees_grey_in_tungsten_light_as_grey() {
        let ([red, green, blue], _) = expose(&exposure(), lit(3200.0, 1.0));
        for layer in [red, green, blue] {
            assert!((layer.log2()).abs() < 1e-3, "{layer}");
        }
    }

    #[test]
    fn sees_daylight_as_blue() {
        let ([red, green, blue], _) = expose(&exposure(), lit(5500.0, 1.0));
        assert!(((red / green).log2() + 0.7).abs() < 0.1, "{}", (red / green).log2());
        assert!(((blue / green).log2() - 1.25).abs() < 0.1, "{}", (blue / green).log2());
    }

    #[test]
    fn counts_stops_from_the_camera_and_the_photographer() {
        let exposure =
            LayerExposure::new(&camera(GREEN_FIRST), TUNGSTEN_KELVIN, 1.5, -0.5).unwrap();
        let (layers, _) = expose(&exposure, lit(3200.0, 1.0));
        layers.iter().for_each(|layer| assert!((layer - 2.0).abs() < 2e-3, "{layer}"));
        for stops in [8.1, -9.0, f32::NAN, f32::INFINITY] {
            let refused = LayerExposure::new(&camera(GREEN_FIRST), TUNGSTEN_KELVIN, 0.0, stops);
            assert!(refused.is_err());
        }
    }

    #[test]
    fn exposes_tungsten_as_without_a_filter() {
        for camera in [camera(GREEN_FIRST), camera(RED_FIRST), overlapping_camera()] {
            let exposure = LayerExposure::new(&camera, TUNGSTEN_KELVIN, 0.5, 0.0).unwrap();
            let to_layers = exposure.to_layers;
            let filtered = exposure.through(&Look::Tungsten.treatment().filter);
            assert_eq!(filtered.to_layers, to_layers);
        }
    }

    /// Every channel adds to the light of black and white. If one took some away, neon of its colour
    /// would turn black, and light could get darker by getting stronger.
    #[test]
    fn adds_up_every_channel_for_black_and_white() {
        for camera in [camera(GREEN_FIRST), camera(RED_FIRST), overlapping_camera()] {
            // Not Black Sun, which is there to hold blue back.
            for look in [Look::Silver, Look::Ortho] {
                let Treatment { kelvin, filter, .. } = look.treatment();
                let exposure = LayerExposure::new(&camera, *kelvin, 0.0, 0.0).unwrap();
                let exposure = exposure.through(filter);
                let [red, green, blue] = [0, 3, 6].map(|row| &exposure.to_layers[row..row + 3]);
                assert!(red == green && green == blue, "{:?} in {look:?}", exposure.to_layers);
                assert!(red.iter().all(|&weight| weight > 0.0), "{red:?} in {look:?}");
                // Balanced grey stays where it is.
                let grey = f64::from(red.iter().sum::<f32>()) * GREY;
                assert!((grey - 1.0).abs() < 1e-5, "{grey} in {look:?}");
            }
        }
    }

    /// A grey card, lit equally strongly to the eye. The balance for tungsten raises blue 2.4 stops
    /// over red, so shares that seem to favour red can still make daylight the brighter one.
    #[test]
    fn sees_lamplight_brighter_than_equal_daylight_in_black_and_white() {
        for camera in [camera(GREEN_FIRST), camera(RED_FIRST), overlapping_camera()] {
            let exposure = LayerExposure::new(&camera, TUNGSTEN_KELVIN, 0.0, 0.0).unwrap();
            let exposure = exposure.through(&Look::Silver.treatment().filter);
            let [lamplight, daylight] = [2400.0, 5500.0].map(|kelvin| {
                let (layers, _) = expose(&exposure, sensed(&camera, &black_body_xyz(kelvin), 1.0));
                layers[GREEN].log2()
            });
            assert!(lamplight > daylight + 0.03, "{lamplight} and {daylight}");
            // Neither strays far from grey, or the light would change how a photo is exposed.
            assert!(lamplight.abs().max(daylight.abs()) < 0.2, "{lamplight} and {daylight}");
        }
    }

    /// From under grey, through every order in which channels clip, to a lamp that blows them all.
    #[test]
    fn keeps_tungsten_lamps_neutral_at_any_strength() {
        let exposure = exposure();
        let (mut last, mut blown_from) = (0.0, None);
        for step in 0..2000 {
            let strength = 1.01f64.powi(step - 300);
            let (layers @ [red, green, blue], blown) = expose(&exposure, lit(3200.0, strength));
            for layer in layers {
                assert!((layer / green).log2().abs() < 0.03, "{layers:?} at {strength}");
            }
            assert!(green >= last * 0.99, "darker at {strength}");
            last = green;
            if blown && blown_from.is_none() {
                blown_from = Some(strength);
                assert!((red - blue).abs() < 1e-3 * red);
            }
        }
        assert!(blown_from.is_some_and(|strength| strength > 1.0 / GREY));
    }

    /// Grey in the light of the look keeps its brightness while another balance tints it.
    #[test]
    fn tints_grey_without_brightening_it() {
        for camera in [camera(GREEN_FIRST), camera(RED_FIRST), overlapping_camera()] {
            let own = LayerExposure::new(&camera, 4000, 0.0, 0.0).unwrap();
            let grey = own.balance.map(|channel| 0.18 / channel);
            let mut last = f32::NEG_INFINITY;
            for kelvin in [2000, 3000, 4000, 5500, 7500] {
                let other = LayerExposure::new(&camera, kelvin, 0.0, 0.0).unwrap();
                let mut layers = [0.0; 3];
                let grey = grey.map(|channel| vec![channel]);
                other.matched_to(&own).row(&grey, &mut layers, &mut [0.0]);
                let [red, green, blue] = layers;
                assert!((green - 1.0).abs() < 1e-3, "{green} at {kelvin} K");
                let warmth = red / blue;
                assert!(warmth > last * 1.1, "{warmth} after {last} at {kelvin} K");
                last = warmth;
                if kelvin == 4000 {
                    assert!((red - 1.0).abs().max((blue - 1.0).abs()) < 1e-3, "{red} {blue}");
                }
            }
        }
    }

    /// A blown window or lamp is as white and as bright in any balance, in every look.
    #[test]
    fn keeps_blown_light_as_it_is_in_another_balance() {
        for camera in [camera(GREEN_FIRST), camera(RED_FIRST), overlapping_camera()] {
            for look in Look::ALL {
                let look = look.treatment();
                let own = || LayerExposure::new(&camera, look.kelvin, 0.0, 0.0).unwrap();
                let blown =
                    |exposure: LayerExposure| expose(&exposure.through(&look.filter), [1.0; 3]).0;
                let expected = blown(own());
                for kelvin in [2000, 2600, 3200, 4000, 5500, 7500] {
                    let other = LayerExposure::new(&camera, kelvin, 0.0, 0.0).unwrap();
                    let layers = blown(other.matched_to(&own()));
                    for (layer, expected) in layers.iter().zip(expected) {
                        let share = layer / expected;
                        assert!((share - 1.0).abs() < 1e-3, "{share} at {kelvin} K");
                    }
                }
            }
        }
    }

    /// XYZ of lights off the black body curve: greenish, as from a fluorescent tube, and pinkish.
    const TINTED: [[f64; 3]; 2] =
        [[0.38 / 0.42, 1.0, 0.20 / 0.42], [0.39 / 0.345, 1.0, 0.265 / 0.345]];

    /// What `camera` records as its neutral under `light`.
    fn recorded(camera: &CameraColor, light: &[f64; 3], scale: f64) -> [f32; 3] {
        product(&camera.from_xyz, light).map(|channel| (channel * scale) as f32)
    }

    #[test]
    fn takes_a_recorded_black_body_like_its_colour_temperature() {
        for camera in [camera(GREEN_FIRST), camera(RED_FIRST), overlapping_camera()] {
            for kelvin in [2000, 3200, 5500, 7500] {
                let light = black_body_xyz(f64::from(kelvin));
                let expected = LayerExposure::new(&camera, kelvin, 0.7, -0.2).unwrap();
                // Only the ratios between the channels count.
                for scale in [0.01, 1.0, 300.0] {
                    let neutral = recorded(&camera, &light, scale);
                    let as_shot = LayerExposure::as_shot(&camera, neutral, 0.7, -0.2).unwrap();
                    let near = |a: &[f32], b: &[f32]| {
                        let most = b.iter().fold(0.0f32, |most, value| most.max(value.abs()));
                        a.iter().zip(b).all(|(a, b)| (a - b).abs() < 1e-4 * most)
                    };
                    assert!(near(&as_shot.balance, &expected.balance), "{kelvin} K");
                    assert!(near(&as_shot.to_layers, &expected.to_layers), "{kelvin} K");
                }
            }
        }
    }

    /// The tint goes too, which no colour temperature could do. The exposure still matches the look's.
    #[test]
    fn balances_tinted_light_as_shot_at_the_exposure_of_the_look() {
        for camera in [camera(GREEN_FIRST), camera(RED_FIRST), overlapping_camera()] {
            for (light, look) in TINTED.iter().flat_map(|light| Look::ALL.map(|look| (light, look)))
            {
                let look = look.treatment();
                let own = || LayerExposure::new(&camera, look.kelvin, 0.0, 0.0).unwrap();
                let as_shot = || {
                    let neutral = recorded(&camera, light, 1.0);
                    let as_shot = LayerExposure::as_shot(&camera, neutral, 0.0, 0.0).unwrap();
                    as_shot.matched_to(&own())
                };
                // A pixel whose light neither clips nor is too pure for film.
                let layers = |exposure: &LayerExposure, light: [f32; 3]| {
                    let mut layers = [0.0; 3];
                    exposure.row(&light.map(|channel| vec![channel]), &mut layers, &mut [0.0]);
                    layers
                };

                let [red, green, blue] = layers(&as_shot(), sensed(&camera, light, 1.0));
                let apart = (red / green - 1.0).abs().max((blue / green - 1.0).abs());
                assert!(green > 0.0 && apart < 1e-3, "{red} {green} {blue} in {light:?}");

                let usual_grey = own().balance.map(|channel| 0.18 / channel);
                let green = layers(&as_shot(), usual_grey)[GREEN];
                assert!((green - 1.0).abs() < 1e-3, "{green} in {light:?}");

                // Blown light stays as it was.
                let blown =
                    |exposure: LayerExposure| expose(&exposure.through(&look.filter), [1.0; 3]).0;
                for (layer, expected) in blown(as_shot()).into_iter().zip(blown(own())) {
                    assert!((layer / expected - 1.0).abs() < 1e-3, "{layer}, not {expected}");
                }
            }
        }
    }

    #[test]
    fn refuses_a_neutral_that_film_cannot_be_balanced_for() {
        let camera = overlapping_camera();
        let sodium = recorded(&camera, &SODIUM, 1.0);
        // Every channel sees it, but it is purer than the blue layer can take.
        assert!(sodium.iter().all(|&channel| channel > 0.1), "{sodium:?}");
        for neutral in [
            sodium,
            [0.0; 3],
            [1.0, 1.0, 0.0],
            [1.0, 1.0, 1e-4],
            [-1.0, 1.0, 1.0],
            [f32::NAN, 1.0, 1.0],
            [1.0, f32::INFINITY, 1.0],
        ] {
            let refusal = LayerExposure::as_shot(&camera, neutral, 0.0, 0.0).err().unwrap();
            assert!(refusal.to_string().contains("AsShotNeutral"), "{neutral:?}: {refusal}");
        }
        for stops in [8.1, f32::NAN] {
            let neutral = recorded(&camera, &TINTED[0], 1.0);
            assert!(LayerExposure::as_shot(&camera, neutral, 0.0, stops).is_err());
        }
    }

    #[test]
    fn keeps_a_balance_finite_that_leaves_no_green() {
        for green in [[0.0; 3], [-1.0, 0.0, 0.0]] {
            let mut blind = exposure();
            blind.to_layers[3..6].copy_from_slice(&green);
            let to_layers = blind.to_layers;
            let matched = blind.matched_to(&exposure());
            assert_eq!(matched.to_layers, to_layers);
            assert_eq!(matched.blown, exposure().blown);
        }
    }

    /// The same for film balanced for any other light. Its colour decides the order in which the
    /// channels clip.
    #[test]
    fn keeps_lamps_neutral_in_the_light_the_film_is_balanced_for() {
        for (kelvin, camera) in [2000, 2700, 4000, 5500, 7500].into_iter().flat_map(|kelvin| {
            [camera(GREEN_FIRST), camera(RED_FIRST), overlapping_camera()]
                .map(|camera| (kelvin, camera))
        }) {
            let exposure = LayerExposure::new(&camera, kelvin, 0.0, 0.0).unwrap();
            let light = black_body_xyz(f64::from(kelvin));
            let mut last = 0.0;
            for step in 0..1200 {
                let raw = sensed(&camera, &light, 1.02f64.powi(step - 300));
                let (layers, blown) = expose(&exposure, raw);
                let green = layers[GREEN];
                for layer in layers {
                    let stops = (layer / green).log2().abs();
                    assert!(stops < 0.03, "{layers:?} from {raw:?} at {kelvin} K");
                }
                assert!(green >= last * 0.99, "darker from {raw:?} at {kelvin} K");
                last = green;
                assert!(step < 1199 || blown, "{raw:?} is still not blown at {kelvin} K");
            }
        }
    }

    /// Noise moves one sample at a time. Whatever the colour of the light, one per cent more or less
    /// in a channel may neither show as a jump nor darken any layer.
    #[test]
    fn does_not_jump_where_noise_crosses_the_limit() {
        for gains in [GREEN_FIRST, RED_FIRST] {
            let exposure = LayerExposure::new(&camera(gains), TUNGSTEN_KELVIN, 0.0, 0.0).unwrap();
            for at in 0..30 * 30 * 30 {
                let steps = [at / 900, at / 30 % 30, at % 30];
                let light = steps.map(|step| 0.71 + step as f32 * 0.01);
                let (layers, _) = expose(&exposure, light);
                for channel in 0..3 {
                    let mut lighter = light;
                    lighter[channel] += 0.01;
                    let (raised, _) = expose(&exposure, lighter);
                    for (raised, layer) in raised.iter().zip(layers) {
                        let stops = (raised / layer).log2();
                        assert!((-1e-4..0.23).contains(&stops), "{stops} stops from {light:?}");
                    }
                }
            }
        }
    }

    /// Green clips first in all but very warm light, and in daylight long before red does.
    #[test]
    fn finds_the_green_that_clipped_in_a_black_body() {
        let exposure = exposure();
        for kelvin in [2700.0, 3200.0, 4000.0, 5500.0] {
            let mut found = 0;
            for step in 0..400 {
                let light = lit(kelvin, 1.02f64.powi(step));
                let others = light[RED].max(light[BLUE]);
                if light[GREEN] >= CLIPPED && others < CLIPPED {
                    let (balanced, _) = exposure.balanced(light.map(|channel| channel.min(1.0)));
                    let share = balanced[GREEN] / (light[GREEN] * exposure.balance[GREEN]);
                    // Close to losing another channel, light bluer than tungsten turns grey.
                    let most = if others < NEARLY_CLIPPED { 1.05 } else { 2.0 };
                    assert!((0.85..=most).contains(&share), "{share} at {kelvin} K");
                    found += 1;
                }
            }
            assert!(found > 3, "green never clipped alone at {kelvin} K");
        }
    }

    #[test]
    fn leaves_light_alone_that_no_channel_clipped() {
        let exposure = exposure();
        let [r, g, b] = exposure.balance;
        for light in [[0.98, 0.2, 0.1], [0.3, 0.989, 0.6], [0.05, 0.1, 0.98], [-0.01, 0.0, 0.01]] {
            let expected = [light[0] * r, light[1] * g, light[2] * b];
            assert_eq!(exposure.balanced(light), (expected, 0.0));
        }
        // And light that none has nearly clipped, of any colour.
        for at in 0..17 * 17 * 17 {
            let light = [at / 289, at / 17 % 17, at % 17].map(|step| step as f32 * 0.053);
            let expected = [light[0] * r, light[1] * g, light[2] * b];
            assert_eq!(exposure.balanced(light), (expected, 0.0));
        }
        // Red neon clips red alone, and stays as red as it was.
        let neon = exposure.balanced([1.0, 0.1, 0.02]);
        assert_eq!(neon, ([r, 0.1 * g, 0.02 * b], 0.0));
    }

    /// Two channels are enough to tell how strong a light was. One is not, whatever it says.
    #[test]
    fn misses_light_once_two_channels_have_clipped() {
        let missing = |light| exposure().balanced(light).1;
        for known in [[1.0, 0.5, 0.1], [0.3, 1.0, 0.8], [0.1, 0.2, 1.0], [1.0, 0.8, -0.1]] {
            assert_eq!(missing(known), 0.0, "{known:?}");
        }
        for third in [-0.1, 0.0, 0.3, 0.8, 0.9, 1.0] {
            for lost in [[1.0, 1.0, third], [1.0, third, 1.0], [third, 1.0, 1.0]] {
                assert_eq!(missing(lost), 1.0, "{lost:?}");
            }
        }
        assert!((0.1..0.9).contains(&missing([1.0, 0.93, 0.2])));
    }

    /// Red and green clip at about the same strength, which would make every lamp yellow or green.
    #[test]
    fn keeps_warm_lamps_warm() {
        let exposure = exposure();
        let sodium = product(&camera(GREEN_FIRST).from_xyz, &SODIUM);
        for step in 0..60 {
            let strength = 1.1f64.powi(step);
            let sodium = sodium.map(|channel| (channel * strength * GREY) as f32);
            for (light, warmth) in
                [(sodium, 0.5), (lit(1900.0, strength), 0.3), (lit(2400.0, strength), 0.2)]
            {
                let (balanced, _) = exposure.balanced(light.map(|channel| channel.min(1.0)));
                let ([red, green, blue], _) = expose(&exposure, light);
                // Closer to clipping, blue says that the light is nearly white.
                if balanced[BLUE] < 0.5 {
                    let redder = (red / green).log2();
                    assert!(redder > warmth && green > blue, "{redder} at {strength}");
                }
            }
        }
    }

    /// Every hue at full purity and beyond, from far under grey to past clipping.
    #[test]
    fn keeps_led_colours_in_reach_of_the_film() {
        let exposure = exposure();
        for hue in 0..360 {
            let angle = f64::from(hue).to_radians();
            // Around the white of tungsten light in x and y, past the spectral colours.
            let [x, y] = [0.4234 + 0.45 * angle.cos(), (0.3990 + 0.45 * angle.sin()).max(0.002)];
            let light = [x / y, 1.0, (1.0 - x - y) / y];
            let camera = product(&camera(GREEN_FIRST).from_xyz, &light);
            let strongest = camera.iter().copied().fold(0.0, f64::max);
            for stop in -8..=8 {
                let strength = f64::from(stop).exp2() * GREY / strongest;
                let (layers, _) = expose(&exposure, camera.map(|c| (c * strength) as f32));
                let brightest = layers.iter().copied().fold(0.0, f32::max);
                assert!(layers.iter().all(|layer| layer.is_finite()), "{layers:?}");
                if brightest >= LIMITED_FROM {
                    let least = brightest * (1.0 - MAX_PURITY) * 0.999;
                    assert!(layers.iter().all(|&layer| layer >= least), "{layers:?} at {hue}");
                }
            }
        }
    }

    #[test]
    fn limits_purity_smoothly() {
        assert_eq!(into_gamut([4.0, 1.0, 0.9]), [4.0, 1.0, 0.9]);
        assert_eq!(into_gamut([0.2, -0.1, -5.0]), [0.2, -0.1, -5.0]);
        let mut last = f32::INFINITY;
        for step in 0..4000 {
            let [strongest, weak, _] = into_gamut([4.0, 1.0 - step as f32 * 0.01, 2.0]);
            assert_eq!(strongest, 4.0);
            assert!(weak <= last && weak > 0.2, "{weak} at {step}");
            assert!(last - weak < 0.0101 || step == 0);
            last = weak;
        }
    }

    /// Such as noise under a damaged gain map would be.
    #[test]
    fn limits_the_purity_of_absurd_light() {
        let ends = [f32::NEG_INFINITY, f32::MIN, -5.0, 0.0, 2.0, 5.0, f32::MAX, f32::INFINITY];
        for at in 0..8 * 8 * 8 {
            let light = [at / 64, at / 8 % 8, at % 8].map(|end| ends[end]);
            let limited = into_gamut(light);
            assert!(limited.iter().all(|layer| layer.is_finite()), "{limited:?} from {light:?}");
            let strongest = limited.iter().copied().fold(f32::MIN, f32::max);
            if strongest >= LIMITED_FROM {
                let least = strongest * (1.0 - MAX_PURITY) * 0.999;
                assert!(limited.iter().all(|&layer| layer >= least), "{limited:?} from {light:?}");
            }
        }
    }

    #[test]
    fn refuses_a_camera_that_does_not_see_tungsten_light() {
        let blind = CameraColor { from_xyz: [0.0; 9], ..camera(GREEN_FIRST) };
        assert!(LayerExposure::new(&blind, TUNGSTEN_KELVIN, 0.0, 0.0).is_err());
        let mut inverted = camera(GREEN_FIRST);
        inverted.from_xyz[8] = -1.0;
        assert!(LayerExposure::new(&inverted, TUNGSTEN_KELVIN, 0.0, 0.0).is_err());
    }

    /// On an overlapping phone sensor, sunlit skin clips green first while red and blue stay valid.
    /// Recovering green with a non-overlapping black-body share inflates green and suppresses blue
    /// through the colour matrix, turning the highlight sulfur-yellow instead of peach.
    #[test]
    fn keeps_clipped_skin_peach_on_overlapping_sensors() {
        let cam = overlapping_camera();
        let exposure = LayerExposure::new(&cam, 5500, 0.0, 0.0).unwrap();
        // ColorChecker light skin in linear film-layer space (R > G > B, log green share ~0.40).
        let skin_xyz = product(&LAYERS_TO_XYZ, &[0.55, 0.31, 0.21]);
        let base_raw = product(&cam.from_xyz, &skin_xyz);
        let peak = base_raw.iter().copied().fold(0.0, f64::max);
        let ([r0, g0, b0], _) = expose(&exposure, base_raw.map(|c| (c / peak * 0.7) as f32));
        let base_gb = g0 / b0;
        let base_rg = r0 / g0;

        // Brighten until green clips (1.0) while red and blue are still below full clip.
        for scale in [1.05, 1.20, 1.35] {
            let raw = base_raw.map(|c| (c / peak * scale).min(1.0) as f32);
            assert!(raw[GREEN] >= CLIPPED && raw[BLUE] < NEARLY_CLIPPED, "{raw:?}");
            let ([r, g, b], _) = expose(&exposure, raw);
            // Must stay warm peach (R > G > B) without collapsing R/G or exploding G/B into yellow.
            assert!(r > g && g > b, "lost warm skin order: {:?} at {scale}", [r, g, b]);
            assert!(
                r / g > base_rg * 0.85,
                "R/G collapsed toward yellow: {} vs base {} at {scale}",
                r / g,
                base_rg
            );
            assert!(
                g / b < base_gb * 1.15,
                "G/B spiked toward yellow: {} vs base {} at {scale}",
                g / b,
                base_gb
            );
        }
        // Hostile samples (huge gain maps -> infinity) must stay finite and never panic `exp`.
        let (extreme, _) = exposure.balanced([f32::INFINITY, 1.0, 0.5]);
        assert!(extreme[GREEN].is_finite(), "{extreme:?}");
    }
}
