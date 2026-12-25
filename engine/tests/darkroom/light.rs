//! Negatives shot under a known light by a camera that was calibrated for two.

use std::array;

use crate::file::{TestDng, decimals, rationals, shorts, tag};

/// What a camera's maker measured under one light. The two below differ a lot, so any blend shows.
pub struct Profile {
    pub source: u16,
    pub kelvin: f64,
    pub color: [f64; 9],
    pub response: [f64; 3],
    pub forward: [f64; 9],
}

pub const TUNGSTEN: Profile = Profile {
    source: 17, // Standard light A
    kelvin: 2850.0,
    color: [1.10, -0.45, -0.05, -0.40, 1.25, 0.15, -0.05, 0.20, 0.45],
    response: [1.10, 1.0, 0.90],
    forward: [0.70, 0.20, 0.06, 0.30, 0.75, -0.05, 0.05, -0.20, 1.00],
};

pub const DAYLIGHT: Profile = Profile {
    source: 21, // D65
    kelvin: 6500.0,
    color: [0.85, -0.25, -0.10, -0.45, 1.30, 0.10, -0.10, 0.25, 0.60],
    response: [0.95, 1.0, 1.05],
    forward: [0.45, 0.40, 0.12, 0.20, 0.90, -0.10, 0.02, 0.05, 0.75],
};

pub const ANALOG_BALANCE: [f64; 3] = [1.5, 1.0, 1.25];

/// Published CIE 1931 x and y of lights by correlated colour temperature. D50 lies off the black
/// body curve.
pub const LIGHTS: [(f64, [f64; 2]); 3] =
    [(3000.0, [0.4369, 0.4041]), (4000.0, [0.3805, 0.3768]), (5003.0, [0.3457, 0.3585])];

/// Where `kelvin` lies between daylight at 0 and tungsten at 1.
pub fn warmth(kelvin: f64) -> f64 {
    (1.0 / kelvin - 1.0 / DAYLIGHT.kelvin) / (1.0 / TUNGSTEN.kelvin - 1.0 / DAYLIGHT.kelvin)
}

/// The camera's response to a light, following the specification from x and y to a neutral.
/// `calibrated` says whether this camera's own response counts.
pub fn neutral([x, y]: [f64; 2], warmth: f64, calibrated: bool) -> [f64; 3] {
    let raw = response([x, y], warmth, calibrated);
    let strongest = raw.iter().copied().fold(f64::MIN, f64::max);
    raw.map(|channel| channel / strongest)
}

/// The camera's response to a colour of CIE 1931 x and y, in a photo taken under a known light. It is
/// `strength` times as bright to the eye as the strongest white in that light that does not clip.
pub fn colored((kelvin, light): (f64, [f64; 2]), color: [f64; 2], strength: f64) -> [f64; 3] {
    let warmth = warmth(kelvin).clamp(0.0, 1.0);
    let white = response(light, warmth, true).into_iter().fold(f64::MIN, f64::max);
    response(color, warmth, true).map(|channel| (channel / white * strength).clamp(0.0, 1.0))
}

fn response([x, y]: [f64; 2], warmth: f64, calibrated: bool) -> [f64; 3] {
    let xyz = [x / y, 1.0, (1.0 - x - y) / y];
    let color = blend(&DAYLIGHT.color, &TUNGSTEN.color, warmth);
    let response = blend(&DAYLIGHT.response, &TUNGSTEN.response, warmth);
    array::from_fn(|row| {
        let reference: f64 = (0..3).map(|column| color[row * 3 + column] * xyz[column]).sum();
        reference * ANALOG_BALANCE[row] * if calibrated { response[row] } else { 1.0 }
    })
}

/// Gives `dng` a neutral and both calibrations.
pub fn calibrate(dng: &mut TestDng, first: &Profile, second: &Profile, neutral: [f64; 3]) {
    let neutral = neutral.map(|channel| [(channel * 1e6).round() as u32, 1_000_000]);
    dng.shot.extend([
        (tag::AS_SHOT_NEUTRAL, rationals(&neutral)),
        (tag::ANALOG_BALANCE, decimals(&ANALOG_BALANCE)),
        (tag::CALIBRATION_ILLUMINANT_1, shorts(&[first.source])),
        (tag::CALIBRATION_ILLUMINANT_2, shorts(&[second.source])),
        (tag::COLOR_MATRIX_1, decimals(&first.color)),
        (tag::COLOR_MATRIX_2, decimals(&second.color)),
        (tag::CAMERA_CALIBRATION_1, decimals(&diagonal(first.response))),
        (tag::CAMERA_CALIBRATION_2, decimals(&diagonal(second.response))),
        (tag::FORWARD_MATRIX_1, decimals(&first.forward)),
        (tag::FORWARD_MATRIX_2, decimals(&second.forward)),
    ]);
}

pub fn diagonal(values: [f64; 3]) -> [f64; 9] {
    array::from_fn(|at| if at % 4 == 0 { values[at / 4] } else { 0.0 })
}

pub fn blend<const N: usize>(cool: &[f64; N], warm: &[f64; N], warmth: f64) -> [f64; N] {
    array::from_fn(|at| cool[at] + (warm[at] - cool[at]) * warmth)
}
