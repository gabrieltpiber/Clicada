//! The slight blur of light in the emulsion itself.

use std::array;

use super::rows::mirror;

/// How far light strays in the red, green and blue layer: the standard deviation along one side, in
/// micrometres of film. The light crosses blue first and red last. A proposal, not a measurement:
/// it leaves half the contrast at 29, 33 and 38 cycles per millimetre.
const SPREAD: [f64; 3] = [6.4, 5.6, 4.9];

/// The most pixels light can stray, even at the finest pitch a DNG can have: 36 mm over 8192 pixels.
pub const MAX_REACH: usize = 5;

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
        // Passing a share to both neighbours a few times gives a bell curve of exactly this variance,
        // without needing an exponential. More than a quarter each time would hollow out its middle.
        // Red strays the furthest.
        let reach = ((2.0 * variances[0]).ceil() as usize).clamp(1, MAX_REACH);
        let weights = variances.map(|variance| {
            let share = variance / (2.0 * reach as f64);
            assert!(share <= 0.25, "light strays past {MAX_REACH} pixels of {pitch} um");
            let mut weights = [0.0; MAX_REACH + 1];
            weights[0] = 1.0;
            for _ in 0..reach {
                weights = array::from_fn(|away| {
                    let further = weights.get(away + 1).unwrap_or(&0.0);
                    // The weights are the same on both sides of the middle.
                    let beside =
                        if away == 0 { 2.0 * weights[1] } else { weights[away - 1] + further };
                    weights[away] * (1.0 - 2.0 * share) + beside * share
                });
            }
            weights.map(|weight| weight as f32)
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
        match reach {
            1 => blur_along::<1>(weights, down, blurred),
            // Frames around 4000 px on the long side.
            2 => blur_along::<2>(weights, down, blurred),
            3 => blur_along::<3>(weights, down, blurred),
            4 => blur_along::<4>(weights, down, blurred),
            MAX_REACH => blur_along::<MAX_REACH>(weights, down, blurred),
            _ => unreachable!("a reach of {reach} pixels"),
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

    /// From the finest a DNG can have to that of a single pixel, with that of a Galaxy S23 among them.
    /// Every reach occurs.
    const PITCHES: [f64; 7] = [36e3 / 8192.0, 4.8, 5.5, 36e3 / 4064.0, 9.0, 36.0, 36e3];

    #[test]
    fn weighs_like_a_bell_curve_at_any_pitch() {
        let reaches = PITCHES.map(|pitch| Scatter::new(pitch).reach);
        assert_eq!(reaches, [MAX_REACH, 4, 3, 2, 2, 1, 1]);
        for pitch in PITCHES {
            let Scatter { reach, weights } = Scatter::new(pitch);
            for (weights, spread) in weights.iter().zip(SPREAD) {
                let sum_of = |part: fn(f64) -> f64| -> f64 {
                    let sides = weights.iter().enumerate().skip(1);
                    sides.map(|(away, &it)| 2.0 * part(away as f64) * f64::from(it)).sum()
                };
                let sum = f64::from(weights[0]) + sum_of(|_| 1.0);
                assert!((sum - 1.0).abs() < 1e-6, "{sum} at {pitch}");
                let ratio = sum_of(|away| away * away) / (spread / pitch).powi(2);
                assert!((ratio - 1.0).abs() < 1e-6, "{ratio} times the variance at {pitch}");
                let (reached, beyond) = weights.split_at(reach + 1);
                assert!(reached.is_sorted_by(|near, far| near > far), "{weights:?} at {pitch}");
                assert!(reached[reach] > 0.0 && beyond.iter().all(|&weight| weight == 0.0));
            }
        }
    }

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
        // Room for the furthest reach on both sides of a point in the middle.
        const MIDDLE: usize = MAX_REACH + 1;
        const SIDE: usize = 2 * MIDDLE + 1;
        for pitch in PITCHES {
            for (layer, spread) in SPREAD.into_iter().enumerate() {
                let mut point = vec![0.0; SIDE * SIDE];
                let center = MIDDLE * SIDE + MIDDLE;
                point[center] = 1.0;
                let blurred = blur(pitch, layer, SIDE, &point);
                let light: f64 = blurred.iter().map(|&light| f64::from(light)).sum();
                assert!((light - 1.0).abs() < 1e-6, "{light}");
                let across = |at: usize| (at % SIDE) as f64 - MIDDLE as f64;
                let light = blurred.iter().enumerate();
                let variance: f64 = light.map(|(at, &l)| across(at).powi(2) * f64::from(l)).sum();
                assert!((variance.sqrt() * pitch / spread - 1.0).abs() < 1e-3, "{variance}");
                let reached = &blurred[center..=center + Scatter::new(pitch).reach];
                assert!(reached.is_sorted_by(|near, far| near > far), "{reached:?}");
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
