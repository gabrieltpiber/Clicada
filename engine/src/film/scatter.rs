//! The slight blur of light in the emulsion itself.

use super::rows::mirror;

/// How far light strays in the red, green and blue layer: the standard deviation along one side, in
/// micrometres of film. The light crosses blue first and red last. A proposal, not a measurement:
/// it leaves half the contrast at 47, 54 and 63 cycles per millimetre.
const SPREAD: [f64; 3] = [4.0, 3.5, 3.0];

/// The most pixels light can stray, even at the finest pitch a DNG can have: 36 mm over 8192 pixels.
pub const MAX_REACH: usize = 2;

/// Blurs with a small bell curve along both sides.
pub struct Scatter {
    /// Pixels it reaches on each side.
    pub reach: usize,
    /// For each layer, the weight of the pixel itself and then of its neighbours on either side.
    weights: [[f32; MAX_REACH + 1]; 3],
}

impl Scatter {
    /// `pitch` is the micrometres of film a pixel covers.
    pub fn new(pitch: f64) -> Self {
        // Along one side, in pixels squared.
        let variances = SPREAD.map(|spread| (spread / pitch) * (spread / pitch));
        // Passing a share to both neighbours, once or twice, gives a bell curve without needing an
        // exponential. More than a quarter each time would hollow out its middle.
        let reach = if variances[0] <= 0.5 { 1 } else { MAX_REACH };
        let weights = variances.map(|variance| {
            let share = variance / (2.0 * reach as f64);
            let once = [1.0 - 2.0 * share, share, 0.0];
            let twice =
                [once[0] * once[0] + 2.0 * share * share, 2.0 * once[0] * share, share * share];
            (if reach == 1 { once } else { twice }).map(|weight| weight as f32)
        });
        Self { reach, weights }
    }

    /// Blurs one layer of a row, from column `left` on, into `blurred`. `row` gives whole rows of
    /// the layer by their distance from this one. `scratch` has room for a row and
    /// [`MAX_REACH`] on both sides.
    pub fn row<'a>(
        &self,
        layer: usize,
        row: impl Fn(isize) -> &'a [f32],
        left: usize,
        scratch: &mut [f32],
        blurred: &mut [f32],
    ) {
        let weights = &self.weights[layer];
        let here = row(0);
        let reach = self.reach;
        let down = &mut scratch[reach..][..here.len()];
        down.iter_mut().zip(here).for_each(|(sum, light)| *sum = light * weights[0]);
        for (away, weight) in (1..=reach as isize).zip(&weights[1..]) {
            let beside = row(-away).iter().zip(row(away));
            for (sum, (above, below)) in down.iter_mut().zip(beside) {
                *sum += (above + below) * weight;
            }
        }
        for away in 1..=reach {
            let last = here.len() - 1;
            scratch[reach - away] = scratch[reach + mirror(-(away as isize), here.len())];
            scratch[reach + last + away] =
                scratch[reach + mirror((last + away) as isize, here.len())];
        }
        let down = &scratch[left..][..blurred.len() + 2 * reach];
        if reach == 1 {
            blur_along::<1>(weights, down, blurred);
        } else {
            blur_along::<MAX_REACH>(weights, down, blurred);
        }
    }
}

/// Blurs along a row. `light` starts `REACH` pixels before `blurred` and ends as many after it. A
/// reach known in advance lets the compiler work on many pixels at once.
fn blur_along<const REACH: usize>(
    weights: &[f32; MAX_REACH + 1],
    light: &[f32],
    blurred: &mut [f32],
) {
    for (blurred, light) in blurred.iter_mut().zip(light.windows(2 * REACH + 1)) {
        *blurred = (1..=REACH).fold(light[REACH] * weights[0], |sum, away| {
            sum + (light[REACH - away] + light[REACH + away]) * weights[away]
        });
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Blurs a whole picture of one layer.
    fn blur(pitch: f64, layer: usize, width: usize, picture: &[f32]) -> Vec<f32> {
        let scatter = Scatter::new(pitch);
        let height = picture.len() / width;
        let mut scratch = vec![f32::NAN; width + 2 * MAX_REACH];
        let mut blurred = vec![0.0; picture.len()];
        for (y, blurred) in blurred.chunks_mut(width).enumerate() {
            let row = |away| &picture[mirror(y as isize + away, height) * width..][..width];
            scatter.row(layer, row, 0, &mut scratch, blurred);
            // The same from any column on.
            let mut part = vec![0.0; width - width / 2];
            scatter.row(layer, row, width / 2, &mut scratch, &mut part);
            assert_eq!(part, blurred[width / 2..]);
        }
        blurred
    }

    #[test]
    fn spreads_as_far_on_film_at_any_pitch() {
        for pitch in [36e3 / 8192.0, 5.5, 9.0, 36.0] {
            for (layer, spread) in SPREAD.into_iter().enumerate() {
                let mut point = vec![0.0; 81];
                point[4 * 9 + 4] = 1.0;
                let blurred = blur(pitch, layer, 9, &point);
                let light: f64 = blurred.iter().map(|&light| f64::from(light)).sum();
                assert!((light - 1.0).abs() < 1e-6, "{light}");
                let across = |at: usize| (at % 9) as f64 - 4.0;
                let light = blurred.iter().enumerate();
                let variance: f64 = light.map(|(at, &l)| across(at).powi(2) * f64::from(l)).sum();
                assert!((variance.sqrt() * pitch / spread - 1.0).abs() < 1e-3, "{variance}");
                assert!(blurred[40] > blurred[41] && blurred[41] > blurred[42]);
            }
        }
    }

    #[test]
    fn keeps_flat_light_flat_up_to_the_border() {
        for (width, height) in [(1, 1), (2, 1), (1, 3), (5, 4)] {
            for light in blur(4.4, 0, width, &vec![3.0; width * height]) {
                assert!((light - 3.0).abs() < 1e-5, "{light}");
            }
        }
    }
}
