//! Guesses how bright the lamps were that clipped the sensor.
//!
//! A sensor clips about 2.5 stops above grey, and a lamp can be many stops brighter. Film takes in
//! all of it and glows. Nothing in the negative says how much is missing, so the guess goes by size:
//! lamps are small, while a blown window or sky fills its surroundings and gets nothing added.
//!
//! Two things are kept apart. Whether a pixel counts towards an area only takes that light may be
//! missing from it at all. How much it is given grows with how sure that is, up to a limit. So a lamp
//! alone in the dark, or an evenly lit area, never gets darker by getting stronger. A lamp does lose
//! what it was given once more than a little of its surroundings blows out as well.

use std::ops::Range;

use super::rows::{BATCH, Ring, mirror};
use crate::error::{Result, zeroed};

/// Half the side of the square that counts as a pixel's surroundings, in micrometres of film.
const SURROUNDINGS: f64 = 500.0;

/// The most light a lamp can be given: three stops more.
const MAX_GAIN: f32 = 8.0;

/// The share of clipped pixels around a lamp from which it counts as an area of light. A straight
/// edge of a blown sky has half, and a corner a quarter.
const AREA_SHARE: f32 = 0.25;

/// What was made up about lamps that clipped, to be recorded with the scan.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct LampRecord {
    /// How many developed pixels may miss light, because two of their channels clipped or came close.
    pub clipped_pixels: u64,
    /// The most stops of light added to one of them, up to 3.
    pub strongest_stops: f32,
}

/// Counts the clipped pixels around each pixel, for one row after another.
///
/// The counts are whole numbers, so they do not depend on where counting started.
pub struct Lamps {
    width: usize,
    height: usize,
    /// How far the surroundings reach on each side, in pixels.
    reach: usize,
    /// How surely light is missing from the pixels of the latest rows, from 0 to 1.
    missing: Ring<f32>,
    /// Clipped pixels in each column, over the rows around [`centre`](Self::centre).
    columns: Vec<u32>,
    centre: Option<usize>,
}

impl Lamps {
    /// `pitch` is the micrometres of film a pixel covers.
    pub fn new(width: usize, height: usize, pitch: f64) -> Result<Self> {
        let reach = Self::reach(pitch);
        // The row to light next takes those around it and the one that leaves them, and it can have
        // waited for the first of a whole batch.
        let missing = Ring::new(width, height.min(2 * reach + 1 + BATCH))?;
        Ok(Self { width, height, reach, missing, columns: zeroed(width)?, centre: None })
    }

    /// How many rows after a lamp must be known before its light can be guessed.
    pub fn reach(pitch: f64) -> usize {
        (SURROUNDINGS / pitch) as usize
    }

    /// Room for how surely light is missing from each pixel of `rows`, from 0 to 1. Rows are marked in
    /// order, up to a [`BATCH`] at a time, and only once the next one to light needs the first of them.
    pub fn mark(&mut self, rows: Range<usize>) -> impl Iterator<Item = &mut [f32]> {
        self.missing.put_run(rows.start as isize..rows.end as isize)
    }

    /// Adds the light missing from row `y`, whose layers follow each other in `layers`. Calls
    /// `record` with the column and gain of each pixel that may miss some.
    ///
    /// All layers of a pixel gain alike, which keeps a lamp's colour. Only one below zero stays as it
    /// is, since that is noise or light too pure for film, and not light to be made stronger. A channel that did not clip
    /// has to rise with the others: it could tell a white light just past clipping from a coloured
    /// one far past it only if the lamp's colour were known.
    ///
    /// Rows come in order, and those up to [`reach`](Self::reach) after `y` have been marked.
    pub fn light(&mut self, y: usize, layers: &mut [f32], mut record: impl FnMut(usize, f32)) {
        self.move_to(y);
        let missing = self.missing.get(y as isize);
        if missing.iter().all(|&missing| missing == 0.0) {
            return;
        }
        let reach = self.reach as isize;
        let column = |x: isize| self.columns[mirror(x, self.width)];
        let mut around: u32 = (-reach..=reach).map(column).sum();
        let area = (2 * self.reach + 1).pow(2) as f32;
        for (x, &missing) in missing.iter().enumerate() {
            if missing > 0.0 {
                let lamp = (1.0 - around as f32 / area / AREA_SHARE).max(0.0);
                let gain = 1.0 + (MAX_GAIN - 1.0) * missing * lamp;
                layers
                    .iter_mut()
                    .skip(x)
                    .step_by(self.width)
                    .for_each(|light| *light = light.max(*light * gain));
                record(x, gain);
            }
            let x = x as isize;
            around = around + column(x + reach + 1) - column(x - reach);
        }
    }

    /// Counts the rows around `y`.
    fn move_to(&mut self, y: usize) {
        let reach = self.reach as isize;
        let next = y as isize;
        let (left, joined) = match self.centre {
            Some(centre) if centre + 1 == y => {
                (next - 1 - reach..next - reach, next + reach..next + reach + 1)
            }
            _ => {
                self.columns.fill(0);
                (0..0, next - reach..next + reach + 1)
            }
        };
        self.centre = Some(y);
        for row in joined {
            let missing = self.missing.get(mirror(row, self.height) as isize);
            let columns = self.columns.iter_mut().zip(missing);
            columns.for_each(|(count, &missing)| *count += u32::from(missing > 0.0));
        }
        for row in left {
            let missing = self.missing.get(mirror(row, self.height) as isize);
            let columns = self.columns.iter_mut().zip(missing);
            columns.for_each(|(count, &missing)| *count -= u32::from(missing > 0.0));
        }
    }
}

#[cfg(test)]
mod tests {
    use std::array;

    use super::super::exposure::tests::*;
    use super::super::exposure::{LayerExposure, limit_purity};
    use super::*;
    use crate::dng::{BLUE, black_body_xyz};

    fn mark(lamps: &mut Lamps, y: usize) -> &mut [f32] {
        lamps.mark(y..y + 1).next().unwrap()
    }

    /// The layers under a light that covers a single pixel or the whole frame, once the light of
    /// lamps is added.
    fn lit(exposure: &LayerExposure, light: [f32; 3], small: bool) -> [f32; 3] {
        const WIDTH: usize = 61;
        let mut lamps = Lamps::new(WIDTH, 1, 25.0).unwrap();
        let colors = light.map(|channel| {
            array::from_fn::<_, WIDTH, _>(|x| if small && x != 30 { 0.0 } else { channel }).to_vec()
        });
        let mut layers = [0.0; 3 * WIDTH];
        exposure.row(&colors, &mut layers, mark(&mut lamps, 0));
        lamps.light(0, &mut layers, |_, _| ());
        limit_purity(&mut layers);
        [0, 1, 2].map(|layer| layers[layer * WIDTH + 30])
    }

    /// From under the first channel that clips to far past the last, one per cent at a time.
    #[test]
    fn never_darkens_or_jumps_as_a_light_gets_stronger() {
        let lights = [
            ("sodium", SODIUM),
            ("1900 K", black_body_xyz(1900.0)),
            ("2200 K", black_body_xyz(2200.0)),
            ("2700 K", black_body_xyz(2700.0)),
            ("3200 K", black_body_xyz(3200.0)),
            ("5500 K", black_body_xyz(5500.0)),
            ("9000 K", black_body_xyz(9000.0)),
        ];
        let cameras = [
            ("green clips first", camera(GREEN_FIRST)),
            ("red clips first", camera(RED_FIRST)),
            ("channels overlap", overlapping_camera()),
        ];
        for (camera_name, camera) in &cameras {
            let exposure = LayerExposure::new(camera, TUNGSTEN_KELVIN, 0.0, 0.0).unwrap();
            for ((name, light), small) in
                lights.iter().flat_map(|light| [(light, true), (light, false)])
            {
                let mut last: Option<[f32; 3]> = None;
                for step in 0..1400 {
                    let strength = 1.01f64.powi(step);
                    let raw = sensed(camera, light, strength);
                    if raw.iter().all(|&channel| channel < 0.75) {
                        continue;
                    }
                    let layers @ [red, green, blue] = lit(&exposure, raw, small);
                    let at = format!("{layers:?} after {last:?}, {name}, {camera_name}, {small}");
                    if let Some(last) = last {
                        // Where channels overlap, a pure colour that turns to white has to give up
                        // some of its strongest layer. It must not look darker.
                        let look = |[red, green, blue]: [f32; 3]| {
                            [red * 0.2126 + green * 0.7152 + blue * 0.0722; 3]
                        };
                        let (now, before) = match *camera_name {
                            "channels overlap" => (look(layers), look(last)),
                            _ => (layers, last),
                        };
                        for (now, before) in now.iter().zip(before) {
                            let stops = (now / before).log2();
                            assert!(stops > -2e-3, "{stops} stops darker: {at}");
                            assert!(stops < if small { 0.4 } else { 0.2 }, "{stops} stops: {at}");
                        }
                    }
                    if *name == "3200 K" {
                        for layer in layers {
                            assert!((layer / green).log2().abs() < 0.03, "not neutral: {at}");
                        }
                    } else if !name.starts_with(['5', '9']) {
                        // Until there is so much blue that the light must be nearly white.
                        let warm = red > green * 0.98 && green > blue * 1.05;
                        assert!(warm || raw[BLUE] > 0.3, "not warm: {at}");
                    }
                    if raw == [1.0; 3] {
                        let white = [red, blue].map(|layer| (layer / green - 1.0).abs() < 1e-3);
                        assert_eq!(white, [true; 2], "not white: {at}");
                    }
                    last = Some(layers);
                }
            }
        }
    }

    /// Lights a frame of 3 layers at 1 where `blown` says so, and returns each pixel's gain.
    fn gains(
        width: usize,
        height: usize,
        first: usize,
        blown: impl Fn(usize, usize) -> bool,
    ) -> Vec<f32> {
        // Surroundings of 11 x 11 pixels.
        let mut lamps = Lamps::new(width, height, 100.0).unwrap();
        let mut marked = first.saturating_sub(5);
        let mut gains = Vec::new();
        for y in first..height {
            while marked < height.min(y + 6) {
                let row = mark(&mut lamps, marked);
                row.iter_mut().enumerate().for_each(|(x, on)| *on = f32::from(blown(x, marked)));
                marked += 1;
            }
            let mut layers = vec![1.0; width * 3];
            lamps.light(y, &mut layers, |_, _| ());
            assert_eq!(layers[..width], layers[width..2 * width]);
            assert_eq!(layers[..width], layers[2 * width..]);
            gains.extend_from_slice(&layers[..width]);
        }
        gains
    }

    fn gain(blown_around: u32) -> f32 {
        1.0 + 7.0 * (1.0 - blown_around as f32 / 121.0 / 0.25).max(0.0)
    }

    #[test]
    fn lights_small_lamps_and_not_blown_areas() {
        let lamp = gains(31, 31, 0, |x, y| (x, y) == (15, 15));
        assert_eq!(lamp[15 * 31 + 15], gain(1));
        assert_eq!(lamp.iter().filter(|&&gain| gain != 1.0).count(), 1);

        assert!(gains(31, 31, 0, |_, _| true).iter().all(|&gain| gain == 1.0));
        // Right up to the edge of a blown sky, and the corner of a blown window.
        assert!(gains(31, 31, 0, |_, y| y < 16).iter().all(|&gain| gain == 1.0));
        assert!(gains(31, 31, 0, |x, y| x < 16 && y < 16).iter().all(|&gain| gain == 1.0));
        assert!(gains(31, 31, 0, |_, _| false).iter().all(|&gain| gain == 1.0));
    }

    /// The less sure it is that light is missing, the less is added.
    #[test]
    fn keeps_the_colour_of_a_lamp() {
        let lit = |missing: f32, light: [f32; 3]| {
            let mut lamps = Lamps::new(1, 1, 1000.0).unwrap();
            mark(&mut lamps, 0)[0] = missing;
            let mut layers = light;
            // Nothing around it counts, so the lamp fills its surroundings.
            lamps.light(0, &mut layers, |_, _| ());
            assert_eq!(layers, light);

            let mut lamps = Lamps::new(61, 1, 25.0).unwrap();
            let marked = mark(&mut lamps, 0);
            marked.fill(0.0);
            marked[30] = missing;
            let mut layers: Vec<_> = light.iter().flat_map(|&light| [light; 61]).collect();
            let mut gain = 0.0;
            lamps.light(0, &mut layers, |_, given| gain = given);
            assert_eq!([layers[29], layers[61 + 29], layers[122 + 29]], light);
            ([layers[30], layers[61 + 30], layers[122 + 30]], gain)
        };
        let (lamp, gain) = lit(1.0, [20.0; 3]);
        assert!(gain > 6.0 && lamp == [20.0 * gain; 3], "{lamp:?}");
        let (lamp, gain) = lit(0.5, [20.0, 10.0, 6.0]);
        assert!(gain > 3.0 && gain < 4.5, "{gain}");
        assert_eq!(lamp, [20.0 * gain, 10.0 * gain, 6.0 * gain]);
        assert_eq!(lit(0.0, [20.0, 10.0, 6.0]).0, [20.0, 10.0, 6.0]);
        let (lamp, gain) = lit(1.0, [20.0, 10.0, -0.1]);
        assert_eq!(lamp, [20.0 * gain, 10.0 * gain, -0.1]);
    }

    /// Counts the surroundings of every pixel from scratch.
    #[test]
    fn counts_the_same_from_any_row() {
        let blown = |x: usize, y: usize| (x * 7 + y * 13 + x * y) % 11 < 2;
        for (width, height) in [(1, 1), (3, 2), (7, 40), (40, 7), (23, 29)] {
            let whole = gains(width, height, 0, blown);
            for (x, y) in (0..height).flat_map(|y| (0..width).map(move |x| (x, y))) {
                let around = (-5..=5).flat_map(|down| (-5..=5).map(move |across| (across, down)));
                let count = around.filter(|(across, down)| {
                    blown(mirror(x as isize + across, width), mirror(y as isize + down, height))
                });
                let expected = if blown(x, y) { gain(count.count() as u32) } else { 1.0 };
                assert_eq!(whole[y * width + x], expected, "{x}, {y} of {width} x {height}");
            }
            for first in [height / 3, height - 1] {
                assert_eq!(gains(width, height, first, blown), whole[first * width..]);
            }
        }
    }
}
