//! Turns linear camera colour into opaque sRGB.

use std::array;
use std::sync::LazyLock;

use crate::demosaic::Colors;
use crate::error::{Result, ensure};
use crate::upright::Pixel;

/// The white that [`D50_TO_SRGB`] turns into equal red, green and blue. The DNG's own D50 is
/// rounded differently.
const D50: [f32; 3] = [0.96422, 1.0, 0.82521];

/// XYZ relative to D50, Bradford adapted to the D65 white of linear sRGB.
#[rustfmt::skip]
const D50_TO_SRGB: [f32; 9] = [
    3.133856, -1.6168667, -0.4906146,
    -0.9787684, 1.9161415, 0.033454,
    0.0719453, -0.2289914, 1.4052427,
];

const TRANSFER_STEPS: usize = 16384;

/// The sRGB code of every step of linear light.
static TRANSFER: LazyLock<[u8; TRANSFER_STEPS + 1]> = LazyLock::new(|| {
    array::from_fn(|step| {
        let linear = step as f64 / TRANSFER_STEPS as f64;
        let encoded = if linear <= 0.0031308 {
            linear * 12.92
        } else {
            1.055 * linear.powf(1.0 / 2.4) - 0.055
        };
        (encoded * 255.0).round() as u8
    })
});

/// As-shot white balance, the camera's forward matrix and its baseline exposure, with no tone curve
/// or look on top.
pub struct NeutralColor {
    balance: [f32; 3],
    /// Row by row.
    to_srgb: [f32; 9],
}

impl NeutralColor {
    /// Takes what a [`Dng`](crate::dng::Dng) holds: a positive `neutral`, and stops that a float
    /// has room for.
    pub fn new(
        neutral: [f32; 3],
        forward_matrix: [f32; 9],
        baseline_exposure: f32,
    ) -> Result<Self> {
        // The strongest channel keeps unit gain, so every channel of a clipped highlight reaches 1.
        let strongest = neutral.iter().copied().fold(0.0, f32::max);
        let balance = neutral.map(|response| strongest / response);

        let whites: [f32; 3] = array::from_fn(|row| {
            forward_matrix[row * 3] + forward_matrix[row * 3 + 1] + forward_matrix[row * 3 + 2]
        });
        // A matrix can have a white point in double precision and lose it to rounding here.
        ensure!(whites.iter().all(|&white| white > 0.0), "Forward matrix has no white point");
        // Rescaling makes camera white land exactly on this D50, so neutrals stay neutral.
        let to_d50: [f32; 9] =
            array::from_fn(|at| forward_matrix[at] * D50[at / 3] / whites[at / 3]);

        let exposure = 2f64.powf(f64::from(baseline_exposure)) as f32;
        let to_srgb = array::from_fn(|at| {
            let (row, column) = (at / 3 * 3, at % 3);
            exposure
                * (D50_TO_SRGB[row] * to_d50[column]
                    + D50_TO_SRGB[row + 1] * to_d50[column + 3]
                    + D50_TO_SRGB[row + 2] * to_d50[column + 6])
        });
        Ok(Self { balance, to_srgb })
    }

    /// The balanced light of each sample of `colors`, which [`encode`](Self::encode) turns into pixels.
    /// `light` takes the red, the green and then the blue one.
    ///
    /// # Panics
    ///
    /// If `light` doesn't have room for exactly these three.
    pub fn light(&self, [red, green, blue]: &Colors, light: &mut [f32]) {
        assert_eq!(light.len(), red.len() * 3, "light for another number of samples");
        let (light_red, others) = light.split_at_mut(red.len());
        let (light_green, light_blue) = others.split_at_mut(red.len());
        for (x, ((&red, &green), &blue)) in red.iter().zip(green).zip(blue).enumerate() {
            [light_red[x], light_green[x], light_blue[x]] = self.balanced([red, green, blue]);
        }
    }

    /// Writes a pixel for each one of balanced `light`, whose colours follow each other.
    ///
    /// # Panics
    ///
    /// If there isn't exactly one pixel for each.
    pub fn encode(&self, light: &[f32], pixels: &mut [Pixel]) {
        assert_eq!(light.len(), pixels.len() * 3, "light for another number of pixels");
        let transfer = &*TRANSFER;
        let (red, others) = light.split_at(pixels.len());
        let (green, blue) = others.split_at(pixels.len());
        for (pixel, ((&red, &green), &blue)) in
            pixels.iter_mut().zip(red.iter().zip(green).zip(blue))
        {
            *pixel = self.encoded(transfer, [red, green, blue]);
        }
    }

    /// Clipping balanced channels together keeps blown highlights white instead of magenta.
    #[inline(always)]
    fn balanced(&self, samples: [f32; 3]) -> [f32; 3] {
        array::from_fn(|channel| (samples[channel] * self.balance[channel]).min(1.0))
    }

    #[inline(always)]
    fn encoded(&self, transfer: &[u8; TRANSFER_STEPS + 1], [r, g, b]: [f32; 3]) -> Pixel {
        let [rr, rg, rb, gr, gg, gb, br, bg, bb] = self.to_srgb;
        [
            transfer[step(rr * r + rg * g + rb * b)],
            transfer[step(gr * r + gg * g + gb * b)],
            transfer[step(br * r + bg * g + bb * b)],
            u8::MAX,
        ]
    }
}

/// The nearest step of [`TRANSFER`].
fn step(linear: f32) -> usize {
    (linear.clamp(0.0, 1.0) * TRANSFER_STEPS as f32 + 0.5) as usize
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Published linear sRGB to D50 XYZ matrix: a camera whose primaries are exactly sRGB.
    #[rustfmt::skip]
    const SRGB_CAMERA: [f32; 9] = [
        0.4360747, 0.3850649, 0.1430804,
        0.2225045, 0.7168786, 0.0606169,
        0.0139322, 0.0971045, 0.7141733,
    ];

    /// ForwardMatrix1 as Camera2 writes it, whose rows only approximately add up to D50.
    fn coarse_camera() -> [f32; 9] {
        [446.0, 394.0, 146.0, 227.0, 734.0, 62.0, 14.0, 99.0, 731.0].map(|value| value / 1024.0)
    }

    fn coarse(neutral: [f32; 3], exposure: f32) -> NeutralColor {
        NeutralColor::new(neutral, coarse_camera(), exposure).unwrap()
    }

    fn develop(color: &NeutralColor, light: [f32; 3]) -> Pixel {
        let (mut balanced, mut pixels) = ([0.0; 3], [[0; 4]]);
        color.light(&light.map(|channel| vec![channel]), &mut balanced);
        color.encode(&balanced, &mut pixels);
        pixels[0]
    }

    #[test]
    fn encodes_known_srgb_values() {
        let color = NeutralColor::new([1.0; 3], SRGB_CAMERA, 0.0).unwrap();
        assert_eq!(develop(&color, [0.0; 3]), [0, 0, 0, 255]);
        assert_eq!(develop(&color, [0.18; 3]), [118, 118, 118, 255]);
        assert_eq!(develop(&color, [1.0; 3]), [255, 255, 255, 255]);
        assert_eq!(develop(&color, [0.5, 0.18, 0.0]), [188, 118, 0, 255]);
        assert_eq!(develop(&color, [0.0, 0.5, 0.18]), [0, 188, 118, 255]);
    }

    #[test]
    fn renders_the_as_shot_neutral_grey() {
        let color = coarse([0.5, 1.0, 0.6], 0.0);
        assert_eq!(develop(&color, [0.09, 0.18, 0.108]), [118, 118, 118, 255]);
    }

    #[test]
    fn ignores_the_scale_of_the_neutral() {
        assert_eq!(develop(&coarse([255.0; 3], 0.0), [0.18; 3]), [118, 118, 118, 255]);
    }

    #[test]
    fn keeps_clipped_highlights_white() {
        let color = coarse([0.5, 1.0, 0.6], 0.0);
        assert_eq!(develop(&color, [1.0; 3]), [255; 4]);
        assert_eq!(develop(&color, [1.7, 1.4, 1.5]), [255; 4]);
    }

    #[test]
    fn applies_baseline_exposure_in_stops() {
        assert_eq!(develop(&coarse([1.0; 3], 1.0), [0.18; 3]), [162, 162, 162, 255]);
        assert_eq!(develop(&coarse([1.0; 3], -1.0), [0.36; 3]), [118, 118, 118, 255]);
        assert_eq!(develop(&coarse([1.0; 3], 4.0), [0.18; 3]), [255; 4]);
    }

    #[test]
    fn develops_less_than_no_light_as_black() {
        let color = coarse([1.0; 3], 0.0);
        assert_eq!(develop(&color, [-0.01, -0.02, -0.01]), [0, 0, 0, 255]);
    }

    /// Room for four, which would otherwise pass for three with some light left over.
    #[test]
    #[should_panic(expected = "light for another number of samples")]
    fn does_not_balance_into_light_of_another_length() {
        let colors = [vec![0.1; 3], vec![0.1; 3], vec![0.1; 3]];
        coarse([1.0; 3], 0.0).light(&colors, &mut [0.0; 12]);
    }

    #[test]
    #[should_panic(expected = "light for another number of pixels")]
    fn does_not_encode_light_of_another_length() {
        coarse([1.0; 3], 0.0).encode(&[0.1; 12], &mut [[0; 4]; 3]);
    }

    #[test]
    fn refuses_a_matrix_without_a_white_point() {
        assert!(NeutralColor::new([1.0; 3], [0.0; 9], 0.0).is_err());
    }
}
