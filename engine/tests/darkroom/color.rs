//! Reads the colour of negatives whose light is known, because the test computes their neutral.

use std::array;

use clicada_engine::dng::Dng;

use crate::file::{TestDng, decimals, shorts, tag, text};
use crate::light::*;

#[test]
fn blends_two_calibrations_by_inverse_colour_temperature() {
    for (kelvin, light) in LIGHTS {
        let warmth = warmth(kelvin);
        let expected = blend(&on_d50(DAYLIGHT.forward), &on_d50(TUNGSTEN.forward), warmth);
        for (first, second) in [(TUNGSTEN, DAYLIGHT), (DAYLIGHT, TUNGSTEN)] {
            let dng = calibrated(&first, &second, neutral(light, warmth, true));
            assert_near(&forward_matrix(&dng), &expected, 1e-3);
        }
    }
}

#[test]
fn uses_the_closest_calibration_for_light_beyond_both() {
    let candle = neutral([0.5267, 0.4133], 1.0, true); // 2000 K
    let dng = calibrated(&TUNGSTEN, &DAYLIGHT, candle);
    assert_near(&forward_matrix(&dng), &on_d50(TUNGSTEN.forward), 1e-6);
    let sky = neutral([0.2807, 0.2884], 0.0, true); // 10000 K
    let dng = calibrated(&TUNGSTEN, &DAYLIGHT, sky);
    assert_near(&forward_matrix(&dng), &on_d50(DAYLIGHT.forward), 1e-6);
}

#[test]
fn ignores_a_calibration_made_for_another_profile() {
    let (kelvin, light) = LIGHTS[0];
    let warmth = warmth(kelvin);
    let mut dng = calibrated(&TUNGSTEN, &DAYLIGHT, neutral(light, warmth, false));
    dng.shot.insert(tag::CAMERA_CALIBRATION_SIGNATURE, text(b"maker\0"));
    dng.shot.insert(tag::CAMERA_CALIBRATION_1, decimals(&[1.0; 9])); // It would mix channels.
    let expected = blend(&on_d50(DAYLIGHT.forward), &on_d50(TUNGSTEN.forward), warmth);
    assert_near(&forward_matrix(&dng), &expected, 1e-3);

    dng.shot.insert(tag::PROFILE_CALIBRATION_SIGNATURE, text(b"maker\0"));
    let refusal = Dng::open(&dng.encode(|_, _| 0)[..]).err().unwrap().to_string();
    assert!(refusal.contains("CameraCalibration1"), "{refusal}");
}

/// A diagonal calibration and the analog balance cancel out of balanced colour.
#[test]
fn keeps_the_matrix_of_a_single_calibration() {
    let mut dng = TestDng::new();
    let expected = forward_matrix(&dng);
    dng.shot.insert(tag::CALIBRATION_ILLUMINANT_1, shorts(&[21]));
    dng.shot.insert(tag::COLOR_MATRIX_1, decimals(&DAYLIGHT.color));
    dng.shot.insert(tag::CAMERA_CALIBRATION_1, decimals(&diagonal(DAYLIGHT.response)));
    dng.shot.insert(tag::ANALOG_BALANCE, decimals(&ANALOG_BALANCE));
    assert_eq!(forward_matrix(&dng), expected);
}

fn calibrated(first: &Profile, second: &Profile, neutral: [f64; 3]) -> TestDng {
    let mut dng = TestDng::new();
    calibrate(&mut dng, first, second, neutral);
    dng
}

fn forward_matrix(dng: &TestDng) -> [f32; 9] {
    Dng::open(&dng.encode(|_, _| 0)[..]).unwrap().forward_matrix
}

/// Scales each row to add up to the matching part of D50.
fn on_d50(matrix: [f64; 9]) -> [f64; 9] {
    let white = [0.9642, 1.0, 0.8249];
    let sum = |row: usize| matrix[row * 3..][..3].iter().sum::<f64>();
    array::from_fn(|at| matrix[at] * white[at / 3] / sum(at / 3))
}

fn assert_near(actual: &[f32; 9], expected: &[f64; 9], tolerance: f64) {
    let near = |(actual, expected): (&f32, &f64)| (f64::from(*actual) - expected).abs() < tolerance;
    assert!(actual.iter().zip(expected).all(near), "{actual:?} is not near {expected:?}");
}
