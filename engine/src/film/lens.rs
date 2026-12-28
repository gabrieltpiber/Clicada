//! How the lens of a [`Kit`](crate::kit::Kit) draws. It works on linear light, before any film gets it,
//! and does the same in the neutral scan.
//!
//! The phone's own lens has already been corrected by then, so this adds to a clean picture. All of these
//! numbers are Clicada's own proposals. None was measured on a lens. Distances are in micrometres of a
//! frame that is 36 mm long on every body, so a lens draws alike on all of them.

use std::ops::Range;
use std::sync::Arc;

use super::halation::{Glow, Halation, Halo, Shape};
use super::rows::Ring;
use crate::error::{Result, collect, zeroed};
use crate::grain::FILM_LENGTH;
use crate::kit::Optic;

/// What sets a lens apart from a perfect one.
struct Glass {
    /// How quickly the red, green and blue light falls off towards the corners. A corner gets
    /// `1 / (1 + falloff)²` of it.
    falloff: Option<[f32; 3]>,
    veils: &'static [Veil],
}

/// Light that the lens strays.
struct Veil {
    halo: Halo,
    /// Where it sets in and where it has its full share, by the square of the distance from the middle.
    /// A corner is at 1. Without this it is the same everywhere.
    rim: Option<Range<f32>>,
}

/// A lens strays every colour alike.
const ALL_ALIKE: [f64; 3] = [1.0; 3];

static STANDARD: Glass = Glass { falloff: None, veils: &[] };

/// Every tone strays as much, but only bright ones leave enough to be seen around them. A little over
/// half of the light stays where it was, so there is still a sharp picture under the veil.
static SOFT_FOCUS: Glass = Glass {
    falloff: None,
    veils: &[
        Veil {
            halo: Halo { share: 0.28, layers: ALL_ALIKE, shape: Shape::veil(110.0, 500.0, 1000) },
            rim: None,
        },
        Veil {
            halo: Halo { share: 0.22, layers: ALL_ALIKE, shape: Shape::veil(500.0, 2200.0, 250) },
            rim: None,
        },
    ],
};

/// Almost a stop less light in the corners, which are half a stop warmer.
static VINTAGE_COMPACT: Glass = Glass { falloff: Some([0.25, 0.36, 0.52]), veils: &[] };

/// The corners keep nothing sharp. The finer veil sets in first, so that the picture softens gradually on
/// its way there.
static PLASTIC_GLASS: Glass = Glass {
    falloff: Some([0.55, 0.58, 0.62]),
    veils: &[
        Veil {
            halo: Halo { share: 1.0, layers: ALL_ALIKE, shape: Shape::veil(45.0, 200.0, 2000) },
            rim: Some(0.08..0.5),
        },
        Veil {
            halo: Halo { share: 0.9, layers: ALL_ALIKE, shape: Shape::veil(130.0, 560.0, 1000) },
            rim: Some(0.3..0.95),
        },
    ],
};

fn glass(optic: Optic) -> &'static Glass {
    match optic {
        Optic::Standard => &STANDARD,
        Optic::SoftFocus => &SOFT_FOCUS,
        Optic::VintageCompact => &VINTAGE_COMPACT,
        Optic::PlasticGlass => &PLASTIC_GLASS,
    }
}

/// The squares of distances from the middle of a frame, where that of a corner is 1.
struct Radii {
    /// The part that comes from the column, and the one that comes from the row.
    columns: Vec<f32>,
    rows: Vec<f32>,
}

impl Radii {
    fn new(width: usize, height: usize) -> Result<Self> {
        let whole = (width * width + height * height) as f32;
        let axis = |size: usize| {
            // From the middle of the frame to that of the pixel, in half pixels.
            let away = move |at: usize| (2 * at + 1).abs_diff(size);
            collect((0..size).map(move |at| (away(at) * away(at)) as f32 / whole))
        };
        Ok(Self { columns: axis(width)?, rows: axis(height)? })
    }

    fn row(&self, y: usize, left: usize) -> impl Iterator<Item = f32> {
        let down = self.rows[y];
        self.columns[left..].iter().map(move |across| across + down)
    }
}

/// How much of a glow each pixel gets, growing towards the corners.
struct Rim {
    radii: Arc<Radii>,
    range: Range<f32>,
}

impl Rim {
    /// For the pixels of row `y` from column `left` on, from 0 to 1.
    fn row(&self, y: usize, left: usize) -> impl Iterator<Item = f32> {
        let Range { start, end } = self.range;
        self.radii.row(y, left).map(move |square| {
            let past = ((square - start) / (end - start)).clamp(0.0, 1.0);
            past * past * (3.0 - 2.0 * past)
        })
    }
}

/// A [`Veil`] for one size of frame.
pub struct Veiling {
    /// How the light strays, wherever it does.
    pub halation: Halation,
    rim: Option<Rim>,
}

impl Veiling {
    /// [Mixes](Halation::mix) the stray light into one colour of row `y`, from column `left` on.
    pub fn mix(
        &self,
        glow: &Glow,
        color: usize,
        y: usize,
        left: usize,
        scratch: &mut [f32],
        light: &mut [f32],
    ) {
        let Self { halation, rim } = self;
        match rim {
            None => halation.mix(glow, color, y, left, scratch, light),
            Some(rim) => {
                let pixels = light.iter_mut().zip(rim.row(y, left));
                halation.mix_parts(glow, color, y, left, scratch, pixels);
            }
        }
    }
}

/// How the light of a lens falls off.
pub struct Falloff {
    radii: Arc<Radii>,
    colors: [f32; 3],
}

impl Falloff {
    /// The share of its red, green and blue light that each pixel of row `y` gets, from column `left` on.
    pub fn row(&self, y: usize, left: usize) -> impl Iterator<Item = [f32; 3]> {
        self.radii.row(y, left).map(|square| {
            self.colors.map(|falloff| {
                let away = 1.0 + falloff * square;
                1.0 / (away * away)
            })
        })
    }

    /// Leaves of the `light` of row `y`, from column `left` on, what gets through. Its colours follow each
    /// other.
    pub fn dim(&self, y: usize, left: usize, light: &mut [f32]) {
        let width = light.len() / 3;
        let (red, others) = light.split_at_mut(width);
        let (green, blue) = others.split_at_mut(width);
        let pixels = red.iter_mut().zip(green).zip(blue);
        for (((red, green), blue), shares) in pixels.zip(self.row(y, left)) {
            *red *= shares[0];
            *green *= shares[1];
            *blue *= shares[2];
        }
    }
}

/// A lens in front of one size of frame.
pub struct Lens {
    width: usize,
    height: usize,
    pub falloff: Option<Falloff>,
    /// In the order in which light takes them up.
    pub veils: Vec<Veiling>,
}

impl Lens {
    /// There is none if the light stays as it is.
    pub fn new(optic: Optic, width: usize, height: usize) -> Result<Option<Self>> {
        let Glass { falloff, veils } = glass(optic);
        if falloff.is_none() && veils.is_empty() {
            return Ok(None);
        }
        let pitch = f64::from(FILM_LENGTH) / width.max(height) as f64;
        let radii = Arc::new(Radii::new(width, height)?);
        let veil = |veil: &Veil| -> Result<Veiling> {
            let halation = Halation::new(width, height, pitch, &veil.halo, 1.0)?;
            let rim = |range: &Range<f32>| Rim { radii: radii.clone(), range: range.clone() };
            Ok(Veiling { halation, rim: veil.rim.as_ref().map(rim) })
        };
        let veils = veils.iter().map(veil).collect::<Result<_>>()?;
        let falloff = falloff.map(|colors| Falloff { radii, colors });
        Ok(Some(Self { width, height, falloff, veils }))
    }

    /// The glow of every veil.
    fn halations(&self) -> impl Iterator<Item = &Halation> {
        self.veils.iter().map(|veil| &veil.halation)
    }

    /// The rows of light that `rows` of the frame need.
    fn sources(&self, rows: &Range<usize>) -> Range<usize> {
        let far = self.halations().map(|halation| halation.sources(rows));
        far.fold(rows.clone(), |all, far| all.start.min(far.start)..all.end.max(far.end))
    }
}

/// The light of a frame on its way through a lens, a few rows at a time and on one thread. Film does this
/// in its [`Spread`](super::spread::Spread) instead.
pub struct Passage<'a> {
    lens: &'a Lens,
    /// Light before it strays, one colour after another in each row.
    light: Ring<f32>,
    /// One for each of the lens's veils.
    glows: Vec<Glow>,
    unread: usize,
    scratch: Vec<f32>,
}

impl<'a> Passage<'a> {
    /// For `rows` of the frame, at most `step` at a time.
    pub fn new(lens: &'a Lens, rows: &Range<usize>, step: usize) -> Result<Self> {
        let ahead = lens.halations().map(Halation::reach).max().unwrap_or(0);
        let glows = lens.halations().map(|halation| Glow::new(halation, rows, step, ahead));
        let columns = lens.halations().map(Halation::columns).max().unwrap_or(0);
        Ok(Self {
            light: Ring::new(lens.width * 3, (step + ahead).min(lens.height))?,
            glows: glows.collect::<Result<_>>()?,
            unread: lens.sources(rows).start,
            scratch: zeroed(columns)?,
            lens,
        })
    }

    /// Makes `rows` ready. `read` fills a row of the frame with light. Successive runs of `rows` move
    /// down the frame, and so do the rows that are read, each of them once.
    pub fn advance(
        &mut self,
        rows: &Range<usize>,
        mut read: impl FnMut(usize, &mut [f32]) -> Result<()>,
    ) -> Result<()> {
        let Self { lens, light, glows, unread, scratch } = self;
        for y in *unread..lens.sources(rows).end {
            let row = light.put(y as isize);
            read(y, row)?;
            if let Some(falloff) = &lens.falloff {
                falloff.dim(y, 0, row);
            }
            for (halation, glow) in lens.halations().zip(&mut *glows) {
                glow.add(halation, y, row, f32::NEG_INFINITY);
            }
            *unread = y + 1;
        }
        for (halation, glow) in lens.halations().zip(glows) {
            glow.spread(halation, rows, &mut [&mut scratch[..]], |scratch| scratch);
        }
        Ok(())
    }

    /// The light of a ready row from column `left` on, one colour after another.
    pub fn row(&mut self, y: usize, left: usize, light: &mut [f32]) {
        let Self { lens, light: held, glows, scratch, .. } = self;
        let row = held.get(y as isize);
        let width = light.len() / 3;
        for (color, light) in light.chunks_mut(width).enumerate() {
            light.copy_from_slice(&row[color * lens.width + left..][..width]);
            for (veil, glow) in lens.veils.iter().zip(&*glows) {
                veil.mix(glow, color, y, left, scratch, light);
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const SIZE: [usize; 2] = [1000, 700];

    /// Takes a grey picture through a lens, in steps of so many rows.
    fn seen(
        optic: Optic,
        rows: Range<usize>,
        step: usize,
        source: impl Fn(usize, usize) -> f32,
    ) -> Vec<Vec<f32>> {
        let [width, height] = SIZE;
        let lens = Lens::new(optic, width, height).unwrap().expect("a lens that does something");
        let mut passage = Passage::new(&lens, &rows, step).unwrap();
        let mut picture = Vec::new();
        for first in rows.clone().step_by(step) {
            let band = first..rows.end.min(first + step);
            let read = |y: usize, row: &mut [f32]| {
                row.iter_mut().enumerate().for_each(|(at, light)| *light = source(at % width, y));
                Ok(())
            };
            passage.advance(&band, read).unwrap();
            for y in band {
                let mut row = vec![0.0; width * 3];
                passage.row(y, 0, &mut row);
                picture.push(row);
            }
        }
        picture
    }

    #[test]
    fn leaves_the_light_to_a_standard_lens() {
        assert!(Lens::new(Optic::Standard, 1000, 700).unwrap().is_none());
    }

    #[test]
    fn strays_light_without_losing_any() {
        let even = seen(Optic::SoftFocus, 0..SIZE[1], 32, |_, _| 0.5);
        assert!(even.iter().flatten().all(|light| (light - 0.5).abs() < 1e-4));

        let lamp = |x: usize, y: usize| x.abs_diff(500) < 4 && y.abs_diff(350) < 4;
        let lit = seen(Optic::SoftFocus, 0..SIZE[1], 32, |x, y| if lamp(x, y) { 9.0 } else { 0.0 });
        let row = &lit[350];
        assert!(row[500] > 9.0 * 0.5 && row[500] < 9.0 * 0.95, "{}", row[500]);
        assert!(row[508] > row[520] && row[520] > row[540] && row[540] > 0.0);
        assert_eq!(row[600], 0.0);
        let total: f64 = lit.iter().flat_map(|row| &row[..SIZE[0]]).copied().map(f64::from).sum();
        assert!((total / (49.0 * 9.0) - 1.0).abs() < 1e-3, "light was gained or lost: {total}");
    }

    #[test]
    fn falls_off_warm_towards_the_corners() {
        let picture = seen(Optic::VintageCompact, 0..SIZE[1], 64, |_, _| 1.0);
        let at = |x: usize, y: usize| [0, 1, 2].map(|color| picture[y][color * SIZE[0] + x]);
        assert!(at(500, 350).iter().all(|light| *light > 0.999));
        let corner = at(0, 0);
        assert!((0.45..0.6).contains(&corner[1]), "{corner:?}");
        assert!(corner[0] > corner[1] * 1.1 && corner[1] > corner[2] * 1.1, "{corner:?}");
        // It is the same in every corner.
        for [x, y] in [[999, 0], [0, 699], [999, 699]] {
            assert_eq!(at(x, y), corner);
        }
        assert!(at(250, 350)[2] > at(100, 350)[2]);
    }

    /// Fine stripes keep their contrast in the middle and lose it towards the rim.
    #[test]
    fn softens_the_rim_and_not_the_middle() {
        let stripes = |x: usize, _| if (x / 2).is_multiple_of(2) { 1.0 } else { 0.0 };
        let picture = seen(Optic::PlasticGlass, 0..SIZE[1], 64, stripes);
        let contrast = |x: usize, y: usize| {
            let part = &picture[y][x..x + 12];
            let most = part.iter().copied().fold(0.0, f32::max);
            let least = part.iter().copied().fold(f32::INFINITY, f32::min);
            (most - least) / (most + least)
        };
        assert!(contrast(494, 350) > 0.999);
        assert!(contrast(200, 350) < contrast(350, 350));
        assert!(contrast(4, 4) < 0.2, "{} in the corner", contrast(4, 4));
        // The corners are dark too: half of the light falls on the stripes, and little of it arrives.
        assert!(picture[4][4..16].iter().sum::<f32>() / 12.0 < 0.25);
    }

    #[test]
    fn does_not_depend_on_how_the_frame_is_divided() {
        let noise = |x: usize, y: usize| ((x * 7919 + y * 104_729) % 1013) as f32 / 1013.0;
        for optic in [Optic::SoftFocus, Optic::VintageCompact, Optic::PlasticGlass] {
            let whole = seen(optic, 0..SIZE[1], SIZE[1], noise);
            for (rows, step) in [(0..SIZE[1], 32), (0..9, 1), (311..340, 7), (695..700, 32)] {
                let part = seen(optic, rows.clone(), step, noise);
                assert!(part == whole[rows.clone()], "{optic:?}, rows {rows:?} by {step}");
            }
        }
    }
}
