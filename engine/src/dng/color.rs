//! The colour of a shot: how its camera responds to light, and which light it was.

use std::array;

use super::tiff::{Directory, Source, Tag};
use crate::error::{Error, Result, ensure, refuse};

/// 16-bit samples span 16 stops. Any more compensation would leave only black or only white.
const MAX_EXPOSURE_STOPS: f64 = 16.0;

/// XYZ of the white that forward matrices are relative to, rounded as in the DNG specification.
const D50: Vector = [0.9642, 1.0, 0.8249];

/// Below this share of the largest possible determinant, a matrix no longer tells colours apart.
const MIN_INDEPENDENCE: f64 = 1e-6;

/// Halvings that settle the light far beyond the precision of the matrices.
const BISECTIONS: usize = 40;

pub type Vector = [f64; 3];

/// Row by row.
pub type Matrix = [f64; 9];

/// How the camera sees colour under the light of a shot, before any white balance.
pub struct CameraColor {
    /// From XYZ to linear camera colour: the DNG specification's `AB * CC * CM`.
    pub from_xyz: Matrix,
    /// And back.
    pub to_xyz: Matrix,
}

/// The kelvin that Adobe's DNG SDK gives an EXIF light source, so blends agree with its own.
fn kelvin(light_source: u32) -> Option<f64> {
    let kelvin = match light_source {
        1 => 5500.0,  // Daylight
        2 => 4150.0,  // Fluorescent
        3 => 2850.0,  // Tungsten
        4 => 5500.0,  // Flash
        9 => 5500.0,  // Fine weather
        10 => 6500.0, // Cloudy weather
        11 => 7500.0, // Shade
        12 => 6400.0, // Daylight fluorescent
        13 => 5050.0, // Day white fluorescent
        14 => 4150.0, // Cool white fluorescent
        15 => 3525.0, // White fluorescent
        16 => 2925.0, // Warm white fluorescent
        17 => 2850.0, // Standard light A
        18 => 5500.0, // Standard light B
        19 => 6500.0, // Standard light C
        20 => 5500.0, // D55
        21 => 6500.0, // D65
        22 => 7500.0, // D75
        23 => 5000.0, // D50
        24 => 3200.0, // ISO studio tungsten
        _ => return None,
    };
    Some(kelvin)
}

impl<S: Source> Directory<'_, S> {
    /// The camera's red, green and blue response to a neutral.
    pub fn as_shot_neutral(&self) -> Result<[f32; 3]> {
        let response = positive(Tag::AsShotNeutral, self.colors(Tag::AsShotNeutral)?)?;
        Ok(response.map(|channel| channel as f32))
    }

    /// Exposure compensation in stops.
    pub fn baseline_exposure(&self) -> Result<f32> {
        let [stops] = self.numbers(Tag::BaselineExposure)?.unwrap_or_default();
        ensure!(stops.abs() <= MAX_EXPOSURE_STOPS, "{} is out of range.", Tag::BaselineExposure);
        Ok(stops as f32)
    }

    /// The camera's calibration. If there are two, they are blended for the light that `neutral`
    /// was shot under.
    pub fn shot_calibration(&self, neutral: [f32; 3]) -> Result<ShotCalibration> {
        for tag in [Tag::CalibrationIlluminant3, Tag::ColorMatrix3, Tag::ForwardMatrix3] {
            if self.contains(tag) {
                refuse!("The DNG has {tag}. Colour calibrated for three lights isn't supported.");
            }
        }
        let balance = self.numbers(Tag::AnalogBalance)?.unwrap_or([1.0; 3]);
        let balance = positive(Tag::AnalogBalance, balance)?;
        let response = self.camera_response(Tag::CameraCalibration1)?;
        let forward_matrix = self.white_preserving(Tag::ForwardMatrix1)?;
        let second = [Tag::CalibrationIlluminant2, Tag::ColorMatrix2, Tag::ForwardMatrix2];
        if !second.iter().any(|&tag| self.contains(tag)) {
            // Only film needs this one, so the neutral render accepts a file where it is damaged.
            let color_matrix = match self.numbers(Tag::ColorMatrix1) {
                Err(Error::Refused(_)) => None,
                read => read?,
            };
            return Ok(ShotCalibration { balance, response, color_matrix, forward_matrix });
        }

        let first = Calibration {
            mired: self.mired(Tag::CalibrationIlluminant1)?,
            color_matrix: self.colors(Tag::ColorMatrix1)?,
            response,
            forward_matrix,
        };
        let second = Calibration {
            mired: self.mired(Tag::CalibrationIlluminant2)?,
            color_matrix: self.colors(Tag::ColorMatrix2)?,
            response: self.camera_response(Tag::CameraCalibration2)?,
            forward_matrix: self.white_preserving(Tag::ForwardMatrix2)?,
        };
        ensure!(
            first.mired != second.mired,
            "{} and {} have the same colour temperature.",
            Tag::CalibrationIlluminant1,
            Tag::CalibrationIlluminant2
        );
        let (cool, warm) =
            if first.mired < second.mired { (first, second) } else { (second, first) };
        let neutral = array::from_fn(|channel| f64::from(neutral[channel]) / balance[channel]);
        let warmth = warmth(&neutral, &cool, &warm)?;
        Ok(ShotCalibration {
            balance,
            response: mix(&cool.response, &warm.response, warmth),
            color_matrix: Some(mix(&cool.color_matrix, &warm.color_matrix, warmth)),
            forward_matrix: mix(&cool.forward_matrix, &warm.forward_matrix, warmth),
        })
    }

    fn mired(&self, tag: Tag) -> Result<f64> {
        let source = self.whole(tag)?;
        match kelvin(source) {
            Some(kelvin) => Ok(1e6 / kelvin),
            None => refuse!("{tag} is light source {source}, which isn't supported."),
        }
    }

    /// A forward matrix, rescaled so camera white lands on D50, which coarse rationals only come
    /// close to.
    fn white_preserving(&self, tag: Tag) -> Result<Matrix> {
        let matrix: Matrix = self.colors(tag)?;
        let whites: Vector =
            array::from_fn(|row| matrix[row * 3] + matrix[row * 3 + 1] + matrix[row * 3 + 2]);
        ensure!(whites.iter().all(|&white| white > 0.0), "{tag} has no white point.");
        Ok(array::from_fn(|at| matrix[at] * D50[at / 3] / whites[at / 3]))
    }

    /// The diagonal of a CameraCalibration tag. Anything beside the diagonal would mix channels,
    /// which doesn't cancel out of the balanced colour. As the specification asks, a calibration
    /// made for another profile is ignored.
    fn camera_response(&self, tag: Tag) -> Result<Vector> {
        let Some(calibration): Option<Matrix> = self.numbers(tag)? else { return Ok([1.0; 3]) };
        let made_for = self.text(Tag::CameraCalibrationSignature)?;
        if made_for != self.text(Tag::ProfileCalibrationSignature)? {
            return Ok([1.0; 3]);
        }
        ensure!(
            (0..9).all(|at| at % 4 == 0 || calibration[at] == 0.0),
            "The DNG needs a {tag} that mixes channels, which isn't supported."
        );
        positive(tag, array::from_fn(|channel| calibration[channel * 4]))
    }

    fn colors<const N: usize>(&self, tag: Tag) -> Result<[f64; N]> {
        match self.numbers(tag)? {
            Some(values) => Ok(values),
            None => refuse!("The DNG has no {tag}, which its colour depends on."),
        }
    }
}

/// What the camera's maker measured under one light.
struct Calibration {
    /// The light's inverse colour temperature, in millionths per kelvin. Warmer light has more.
    mired: f64,
    /// From XYZ to the colour of a reference camera.
    color_matrix: Matrix,
    /// How strongly each channel of this camera responds compared to the reference.
    response: Vector,
    forward_matrix: Matrix,
}

/// A camera's calibration for the light of one shot.
pub struct ShotCalibration {
    /// AnalogBalance.
    balance: Vector,
    response: Vector,
    /// Can only be absent from a camera calibrated once, as two calibrations are not blended
    /// without theirs.
    color_matrix: Option<Matrix>,
    forward_matrix: Matrix,
}

impl ShotCalibration {
    /// The matrix from white-balanced camera colour to XYZ relative to D50.
    ///
    /// AnalogBalance and CameraCalibration scale the neutral and the colour alike. While they are
    /// diagonal they cancel out of the balanced colour, and only help to tell which light it was.
    pub fn forward_matrix(&self) -> [f32; 9] {
        self.forward_matrix.map(|value| value as f32)
    }

    /// The camera's colour without white balance. Unlike the forward matrix, this takes a
    /// ColorMatrix even from a camera calibrated once.
    pub fn camera_color(&self) -> Result<CameraColor> {
        let Some(color_matrix) = self.color_matrix else {
            refuse!("The DNG has no usable {}, which film depends on.", Tag::ColorMatrix1)
        };
        let gain = |channel: usize| self.balance[channel] * self.response[channel];
        let from_xyz: Matrix = array::from_fn(|at| gain(at / 3) * color_matrix[at]);
        let column = |axis| {
            solve(&from_xyz, &array::from_fn(|channel| if channel == axis { 1.0 } else { 0.0 }))
        };
        let columns = [column(0)?, column(1)?, column(2)?];
        Ok(CameraColor { from_xyz, to_xyz: array::from_fn(|at| columns[at % 3][at / 3]) })
    }
}

/// Where the light that makes `neutral` look white lies between `cool` at 0 and `warm` at 1. DNG 1.2
/// and later define the scale as linear in inverse colour temperature, ending at the calibrations.
///
/// Telling the light takes the blended matrices, and blending them takes the light. The
/// specification iterates from a guess, which can end up swinging between two answers. Halving the
/// interval looks for the same solution and always settles.
fn warmth(neutral: &Vector, cool: &Calibration, warm: &Calibration) -> Result<f64> {
    let is_warmer_than = |position: f64| {
        let response = mix(&cool.response, &warm.response, position);
        let white = solve(
            &mix(&cool.color_matrix, &warm.color_matrix, position),
            &array::from_fn(|channel| neutral[channel] / response[channel]),
        )?;
        is_warmer(&white, cool.mired + (warm.mired - cool.mired) * position)
    };
    if !is_warmer_than(0.0)? {
        return Ok(0.0);
    }
    if is_warmer_than(1.0)? {
        return Ok(1.0);
    }
    let (mut low, mut high) = (0.0, 1.0);
    for _ in 0..BISECTIONS {
        let middle = (low + high) / 2.0;
        if is_warmer_than(middle)? {
            low = middle;
        } else {
            high = middle;
        }
    }
    Ok(low)
}

/// Whether a light of colour `xyz` has a lower correlated temperature than `mired`. Lights of one
/// correlated temperature lie on a line that crosses the black body curve at a right angle in the
/// CIE 1960 diagram, so this asks on which side of that line the light falls.
fn is_warmer(xyz: &Vector, mired: f64) -> Result<bool> {
    let [x, y, z] = xyz;
    let sum = x + 15.0 * y + 3.0 * z;
    ensure!(
        *y > 0.0 && sum > 0.0,
        "{} and the DNG's colour matrices don't describe a visible light.",
        Tag::AsShotNeutral
    );
    let [u, v] = black_body(mired);
    let [cooler_u, cooler_v] = black_body(mired - 1.0);
    let [warmer_u, warmer_v] = black_body(mired + 1.0);
    let across = (4.0 * x / sum - u) * (warmer_u - cooler_u);
    let up = (6.0 * y / sum - v) * (warmer_v - cooler_v);
    Ok(across + up > 0.0)
}

/// XYZ of a black body's light at `kelvin`, with a Y of 1.
pub fn black_body_xyz(kelvin: f64) -> Vector {
    let [u, v] = black_body(1e6 / kelvin);
    [1.5 * u / v, 1.0, (4.0 - u - 10.0 * v) / (2.0 * v)]
}

/// CIE 1960 u and v of a black body, as approximated by Krystek (1985) from 1000 K to 15000 K.
fn black_body(mired: f64) -> [f64; 2] {
    let t = 1e6 / mired;
    [
        (0.860117757 + 1.54118254e-4 * t + 1.28641212e-7 * t * t)
            / (1.0 + 8.42420235e-4 * t + 7.08145163e-7 * t * t),
        (0.317398726 + 4.22806245e-5 * t + 4.20481691e-8 * t * t)
            / (1.0 - 2.89741816e-5 * t + 1.61456053e-7 * t * t),
    ]
}

fn positive(tag: Tag, values: Vector) -> Result<Vector> {
    ensure!(values.iter().all(|&value| value > 0.0), "{tag} is out of range.");
    Ok(values)
}

fn mix<const N: usize>(from: &[f64; N], to: &[f64; N], position: f64) -> [f64; N] {
    array::from_fn(|at| from[at] * (1.0 - position) + to[at] * position)
}

/// The vector that `matrix` turns into `result`.
fn solve(matrix: &Matrix, result: &Vector) -> Result<Vector> {
    let whole = determinant(matrix);
    let (rows, _) = matrix.as_chunks::<3>();
    let largest: f64 = rows.iter().map(|[a, b, c]| (a * a + b * b + c * c).sqrt()).product();
    ensure!(
        whole.abs() > largest * MIN_INDEPENDENCE,
        "The DNG's colour matrices can't be inverted."
    );
    Ok(array::from_fn(|column| {
        let replaced = |at| if at % 3 == column { result[at / 3] } else { matrix[at] };
        determinant(&array::from_fn(replaced)) / whole
    }))
}

fn determinant(m: &Matrix) -> f64 {
    m[0] * (m[4] * m[8] - m[5] * m[7]) - m[1] * (m[3] * m[8] - m[5] * m[6])
        + m[2] * (m[3] * m[7] - m[4] * m[6])
}
