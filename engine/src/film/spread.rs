//! Everything that carries light from one place on the film to another: clipped lamps, scatter in the
//! emulsion, halation and mist. It works on linear light, over a window of rows that moves down the
//! frame.

use std::array;
use std::ops::Range;

use super::exposure::limit_purity;
use super::halation::{Glow, Halation};
use super::lamps::{LampRecord, Lamps};
use super::latent;
use super::lens::Veiling;
use super::look::Treatment;
use super::rows::{BATCH, Ring, mirror, mirrored};
use super::scatter::{MAX_REACH, Scatter};
use crate::dng::Area;
use crate::error::{Result, zeroed};
use crate::grain::FILM_LENGTH;
use crate::math::log2;
use crate::workers::share;

/// How many neighbouring rows a worker exposes before it asks for more. With more of them, fewer rows
/// of the mosaic are turned into light by two workers, but the last worker keeps the others waiting
/// for longer.
const NEIGHBOURS: usize = 8;

/// How light spreads over one frame.
pub struct Optics {
    width: usize,
    height: usize,
    /// Micrometres of film that a pixel covers.
    pitch: f64,
    scatter: Scatter,
    /// What strays in the lens, before any of it gets to the film.
    veils: Vec<Veiling>,
    /// The glows of the film, in the order in which light takes them up.
    halations: Vec<Halation>,
    /// The [least light](Treatment::least_glowing) that glows.
    least_glowing: f32,
}

impl Optics {
    /// Every glow is `strength` times that of the look's halo. At 0 there is none, and no work for
    /// it.
    pub fn new(width: usize, height: usize, look: &Treatment, strength: f64) -> Result<Self> {
        let pitch = f64::from(FILM_LENGTH) / width.max(height) as f64;
        let halos = look.halos.iter().filter(|_| strength > 0.0);
        let halations = halos
            .map(|halo| Halation::new(width, height, pitch, halo, strength))
            .collect::<Result<_>>()?;
        let scatter = Scatter::new(pitch);
        let least_glowing = look.least_glowing();
        Ok(Self { width, height, pitch, scatter, veils: Vec::new(), halations, least_glowing })
    }

    /// The same behind a lens that strays light in these ways, before the film does anything with it.
    pub fn behind(self, veils: Vec<Veiling>) -> Self {
        Self { veils, ..self }
    }

    /// Every glow, that of the lens first.
    fn glowing(&self) -> impl Iterator<Item = &Halation> {
        self.veils.iter().map(|veil| &veil.halation).chain(&self.halations)
    }

    /// The rows of light that `rows` of the frame need.
    fn sources(&self, rows: &Range<usize>) -> Range<usize> {
        let reach = self.scatter.reach as isize;
        let near = rows.start as isize - reach..rows.end as isize + reach;
        let far = self.glowing().map(|halation| halation.sources(rows));
        far.fold(mirrored(near, self.height), |all, far| {
            all.start.min(far.start)..all.end.max(far.end)
        })
    }

    /// The most rows that a glow reaches on either side.
    fn reach(&self) -> usize {
        self.glowing().map(Halation::reach).max().unwrap_or(0)
    }

    /// The rows whose clipped pixels decide how brightly the lamps in `rows` shine.
    fn surroundings(&self, rows: &Range<usize>) -> Range<usize> {
        let reach = Lamps::reach(self.pitch) as isize;
        mirrored(rows.start as isize - reach..rows.end as isize + reach, self.height)
    }
}

/// Memory of one thread.
pub struct Scratch {
    /// Room for a row of pixels with a margin, or a row of cells.
    row: Vec<f32>,
    /// Room for a row of light that has spread.
    light: Vec<f32>,
}

impl Scratch {
    pub fn new(optics: &Optics) -> Result<Self> {
        let cells = optics.glowing().map(Halation::columns);
        let row = cells.fold(optics.width + 2 * MAX_REACH, usize::max);
        Ok(Self { row: zeroed(row)?, light: zeroed(optics.width)? })
    }
}

/// The light on the rows around those being developed.
pub struct Spread<'a> {
    optics: &'a Optics,
    /// Where lamps are recorded.
    area: Area,
    /// Light before it spreads, one layer after another in each row.
    light: Ring<f32>,
    lamps: Lamps,
    /// One for each that the optics have, in their [order](Optics::glowing).
    glows: Vec<Glow>,
    /// The most rows to read at a time, so that those still needed are held.
    batch: usize,
    /// The next rows to read, and to complete with the light of lamps.
    unread: usize,
    unlit: usize,
    record: LampRecord,
}

impl<'a> Spread<'a> {
    /// For developing `rows` of the frame, at most `step` at a time. Lamps are recorded in `area`.
    pub fn new(optics: &'a Optics, rows: &Range<usize>, step: usize, area: Area) -> Result<Self> {
        let sources = optics.sources(rows);
        // A step's rows and those that scatter into them, then the rows below whose glow reaches
        // them, and then the surroundings of the lamps in those.
        let ahead = optics.reach();
        let held = step + 2 * optics.scatter.reach + ahead + Lamps::reach(optics.pitch);
        let glows = optics.glowing().map(|halation| Glow::new(halation, rows, step, ahead));
        Ok(Self {
            light: Ring::new(optics.width * 3, held.min(optics.height))?,
            lamps: Lamps::new(optics.width, optics.height, optics.pitch)?,
            glows: glows.collect::<Result<_>>()?,
            batch: step.min(BATCH),
            unread: optics.surroundings(&sources).start,
            unlit: sources.start,
            record: LampRecord { clipped_pixels: 0, strongest_stops: 0.0 },
            optics,
            area,
        })
    }

    /// Goes on with making `rows` ready to develop. Returns the rows of light it takes next, for the
    /// caller to [expose](Self::expose). Once there are none, the rows only need to
    /// [glow](Self::glow).
    ///
    /// Successive runs of `rows` move down the frame. So does the light they take, each row once.
    pub fn advance(&mut self, rows: &Range<usize>) -> Option<Range<usize>> {
        let sources = self.optics.sources(rows);
        while self.unlit < sources.end {
            if self.unread < self.optics.surroundings(&(self.unlit..self.unlit + 1)).end {
                let last = self.optics.surroundings(&sources).end;
                return Some(self.unread..last.min(self.unread + self.batch));
            }
            self.light_lamps(self.unlit);
            self.unlit += 1;
        }
        None
    }

    /// Takes in the rows that [`advance`](Self::advance) asked for. `expose` fills one with its light
    /// and with how surely light is missing from each pixel. It gets neighbouring rows in order, on
    /// any thread.
    pub fn expose<W: Send>(
        &mut self,
        rows: Range<usize>,
        workers: &mut [W],
        expose: impl Fn(&mut W, usize, &mut [f32], &mut [f32]) + Sync,
    ) {
        self.unread = rows.end;
        let light = self.light.put_run(rows.start as isize..rows.end as isize);
        let mut room = rows.clone().zip(light.zip(self.lamps.mark(rows.clone())));
        let parts = (0..rows.len().div_ceil(NEIGHBOURS))
            .map(|_| array::from_fn::<_, NEIGHBOURS, _>(|_| room.next()));
        share(workers, parts, |worker, part| {
            for (y, (light, missing)) in part.into_iter().flatten() {
                expose(worker, y, light, missing);
            }
        });
    }

    /// Adds the light of lamps to row `y`, and lets it glow.
    fn light_lamps(&mut self, y: usize) {
        let Self { optics, area, light, lamps, glows, record, .. } = self;
        let recorded = (area.top..area.top + area.height).contains(&y);
        let row = light.get_mut(y as isize);
        lamps.light(y, row, |x, gain| {
            if recorded && (area.left..area.left + area.width).contains(&x) {
                record.clipped_pixels += 1;
                let stops = log2(f64::from(gain)) as f32;
                record.strongest_stops = record.strongest_stops.max(stops);
            }
        });
        limit_purity(row);
        for (halation, glow) in optics.glowing().zip(glows) {
            glow.add(halation, y, row, optics.least_glowing);
        }
    }

    /// Works out the glow over `rows`, which leaves them ready to develop. `scratch` finds a worker's
    /// memory for it.
    pub fn glow<W: Send>(
        &mut self,
        rows: &Range<usize>,
        workers: &mut [W],
        scratch: impl Fn(&mut W) -> &mut Scratch + Sync,
    ) {
        for (halation, glow) in self.optics.glowing().zip(&mut self.glows) {
            glow.spread(halation, rows, workers, |worker| &mut scratch(worker).row);
        }
    }

    /// The codes for the light on the three layers of a prepared row, from column `left` on.
    pub fn codes(&self, y: usize, left: usize, scratch: &mut Scratch, codes: [&mut [u16]; 3]) {
        let Scratch { row, light } = scratch;
        for (layer, codes) in codes.into_iter().enumerate() {
            let light = &mut light[..codes.len()];
            self.light(layer, y, left, row, light);
            codes.iter_mut().zip(light).for_each(|(code, light)| *code = latent::code(*light));
        }
    }

    /// That light itself, once it has spread. Noise stays negative.
    fn light(&self, layer: usize, y: usize, left: usize, scratch: &mut [f32], light: &mut [f32]) {
        let &Self { optics: Optics { width, height, scatter, veils, halations, .. }, .. } = self;
        let row = |away: isize| {
            let row = self.light.get(mirror(y as isize + away, *height) as isize);
            &row[layer * width..][..*width]
        };
        scatter.row(layer, row, left, scratch, light);
        let (strayed, glows) = self.glows.split_at(veils.len());
        for (veil, glow) in veils.iter().zip(strayed) {
            veil.mix(glow, layer, y, left, scratch, light);
        }
        for (halation, glow) in halations.iter().zip(glows) {
            halation.mix(glow, layer, y, left, scratch, light);
        }
    }

    /// What was made up about the lamps so far.
    pub fn lamps(&self) -> LampRecord {
        self.record
    }
}

#[cfg(test)]
mod tests {
    use super::super::exposure::LayerExposure;
    use super::super::exposure::tests::{GREEN_FIRST, camera, exposure, overlapping_camera};
    use super::super::look::Look;
    use super::*;
    use crate::dng::CameraColor;

    /// A picture of three layers.
    type Picture = Vec<Vec<f32>>;

    /// Spreads light over `rows` of a frame in steps of `step`, as in a `look` whose glow is
    /// `strength` times as strong. `source` gives the light of a pixel in the three layers, and
    /// whether it is a lamp that clipped.
    fn spread_in(
        (look, strength): (Look, f64),
        [width, height]: [usize; 2],
        rows: Range<usize>,
        step: usize,
        threads: usize,
        source: impl Fn(usize, usize) -> ([f32; 3], bool) + Sync,
    ) -> (Picture, LampRecord) {
        let optics = Optics::new(width, height, look.treatment(), strength).unwrap();
        let area = Area { left: 0, top: rows.start, width, height: rows.len() };
        let mut spread = Spread::new(&optics, &rows, step, area).unwrap();
        let mut workers: Vec<_> = (0..threads).map(|_| Scratch::new(&optics).unwrap()).collect();
        let mut picture = vec![Vec::new(); 3];
        for first in rows.clone().step_by(step) {
            let band = first..rows.end.min(first + step);
            let expose = |_: &mut Scratch, y, light: &mut [f32], missing: &mut [f32]| {
                for x in 0..width {
                    let (layers, lamp) = source(x, y);
                    missing[x] = f32::from(lamp);
                    (0..3).for_each(|layer| light[layer * width + x] = layers[layer]);
                }
            };
            while let Some(rows) = spread.advance(&band) {
                spread.expose(rows, &mut workers, expose);
            }
            spread.glow(&band, &mut workers, |scratch| scratch);
            for y in band {
                for (layer, picture) in picture.iter_mut().enumerate() {
                    let mut row = vec![0.0; width];
                    spread.light(layer, y, 0, &mut workers[0].row, &mut row);
                    picture.extend(row);
                }
            }
        }
        (picture, spread.lamps())
    }

    fn spread(
        size: [usize; 2],
        rows: Range<usize>,
        step: usize,
        threads: usize,
        source: impl Fn(usize, usize) -> ([f32; 3], bool) + Sync,
    ) -> (Picture, LampRecord) {
        spread_in((Look::Tungsten, 1.0), size, rows, step, threads, source)
    }

    fn total(layer: &[f32]) -> f64 {
        layer.iter().map(|&light| f64::from(light)).sum()
    }

    /// SplitMix64.
    fn random(seed: u64) -> u64 {
        let mut z = seed.wrapping_mul(0x9e37_79b9_7f4a_7c15);
        z = (z ^ z >> 30).wrapping_mul(0xbf58_476d_1ce4_e5b9);
        z = (z ^ z >> 27).wrapping_mul(0x94d0_49bb_1331_11eb);
        z ^ z >> 31
    }

    /// Test T2 of the design. Read noise of 1% of full scale, as strong as grey four stops down.
    #[test]
    fn keeps_the_mean_of_a_dark_frame_at_zero() {
        const SIDE: usize = 600;
        let exposure = exposure();
        // The sum of twelve even draws is close to a bell curve of deviation 1.
        let noise = |x: usize, y: usize, channel: usize| {
            let draw = |at| random(((y * SIDE + x) * 36 + channel * 12 + at) as u64) as f32;
            let sum: f32 = (0..12).map(|at| draw(at) / u64::MAX as f32).sum();
            (sum - 6.0) * 0.01
        };
        let (mut before, mut negative) = ([0.0; 3], 0);
        let (picture, lamps) = spread([SIDE, SIDE], 0..SIDE, 32, 2, |x, y| {
            let colors = [0, 1, 2].map(|channel| vec![noise(x, y, channel)]);
            let (mut layers, mut missing) = ([0.0; 3], [0.0]);
            exposure.row(&colors, &mut layers, &mut missing);
            (layers, missing[0] > 0.0)
        });
        assert_eq!(lamps.clipped_pixels, 0);
        let count = (SIDE * SIDE) as f64;
        for (layer, light) in picture.iter().enumerate() {
            let mean = total(light) / count;
            // Of independent pixels: blurring only widens it. The noise itself is as wide.
            let colors: Vec<_> = (0..SIDE * SIDE)
                .map(|at| {
                    let light = [0, 1, 2].map(|channel| vec![noise(at % SIDE, at / SIDE, channel)]);
                    let mut layers = [0.0; 3];
                    exposure.row(&light, &mut layers, &mut [0.0]);
                    f64::from(layers[layer])
                })
                .collect();
            before[layer] = colors.iter().sum::<f64>() / count;
            let variance = colors.iter().map(|light| light * light).sum::<f64>() / count;
            let error = (variance / count).sqrt();
            assert!(mean.abs() < 3.0 * error, "layer {layer}: {mean}, error {error}");
            assert!((mean - before[layer]).abs() < error * 0.1, "spreading moved the mean");
            negative += light.iter().filter(|&&light| light < 0.0).count();
        }
        assert!(negative > SIDE * SIDE, "the noise was cut off at black");
    }

    /// The design's glow: 2% of the light, most of it red, from 0.24 to 1 mm around a point.
    #[test]
    fn rings_a_point_of_light() {
        const SIZE: [usize; 2] = [2000, 401];
        const POINT: [usize; 2] = [1001, 201];
        const LIGHT: f32 = 1e6;
        let point = |x, y| (if [x, y] == POINT { [LIGHT; 3] } else { [0.0; 3] }, false);
        let (picture, _) = spread(SIZE, 0..SIZE[1], 64, 2, point);

        let shares = [0.02 * 3.0 / 1.3, 0.02 * 3.0 * 0.25 / 1.3, 0.02 * 3.0 * 0.05 / 1.3];
        for (light, share) in picture.iter().zip(shares) {
            let pixels = light.iter().enumerate().map(|(at, &light)| {
                let across = (at % SIZE[0]) as f64 - POINT[0] as f64;
                let down = (at / SIZE[0]) as f64 - POINT[1] as f64;
                (across.hypot(down) * 18.0, f64::from(light)) // Micrometres
            });
            let pixels: Vec<_> = pixels.collect();
            let within = |radii: Range<f64>| -> (f64, f64) {
                let ring = pixels.iter().filter(|(radius, _)| radii.contains(radius));
                let ring: Vec<_> = ring.map(|(_, light)| light).collect();
                let sum: f64 = ring.iter().copied().sum();
                (sum, sum / ring.len() as f64)
            };
            let (all, _) = within(0.0..f64::INFINITY);
            assert!((all / f64::from(LIGHT) - 1.0).abs() < 1e-4, "light was gained or lost: {all}");
            let (glow, _) = within(100.0..f64::INFINITY);
            assert!((glow / f64::from(LIGHT) / share - 1.0).abs() < 0.01, "{glow} glows");
            // Around the point itself, give or take half a pixel for the cells of two.
            for (axis, at) in [(0, POINT[0]), (1, POINT[1])] {
                let glowing = pixels.iter().zip(light.iter().enumerate());
                let glowing = glowing.filter(|((radius, _), _)| *radius > 100.0);
                let moment = glowing.map(|((_, light), (index, _))| {
                    light * ([index % SIZE[0], index / SIZE[0]][axis] as f64 - at as f64)
                });
                let away = moment.sum::<f64>() / glow;
                assert!(away.abs() < 0.55, "the glow lies {away} pixels off");
            }

            // Dark near the point, brightest right after the inner radius, then ever weaker.
            let ring = |from: f64| within(from..from + 36.0).1;
            assert!(ring(100.0) == 0.0, "{}", ring(100.0));
            assert_eq!(within(1000.0..1e9).0, 0.0);
            let peak = ring(270.0);
            assert!(ring(162.0) < peak * 0.05 && ring(216.0) < peak * 0.7);
            let falling: Vec<_> =
                (0..18).map(|step| ring(270.0 + 36.0 * f64::from(step))).collect();
            assert!(falling.windows(2).all(|pair| pair[1] < pair[0]), "{falling:?}");
            assert!(ring(900.0) < peak * 0.05);
        }
    }

    /// The mist of Night City starts at the lamp itself, goes on past the ring of halation, and
    /// ends 3 mm away. Neither gains or loses light.
    #[test]
    fn veils_a_point_of_light_beyond_its_ring() {
        const SIZE: [usize; 2] = [2000, 401];
        const POINT: [usize; 2] = [1001, 201];
        const LIGHT: f32 = 1e6;
        let point = |x, y| (if [x, y] == POINT { [LIGHT; 3] } else { [0.0; 3] }, false);
        let row = |strength| {
            let look = (Look::NightCity, strength);
            // The rows around the lamp are enough, and take every row that glows in them.
            let (picture, _) = spread_in(look, SIZE, 195..208, 5, 2, point);
            // By distance in pixels of 18 um, on the lamp's own row.
            picture
                .into_iter()
                .map(|layer| layer[6 * SIZE[0]..][POINT[0]..SIZE[0]].to_vec())
                .collect::<Vec<_>>()
        };
        let [none, once, twice] = [0.0, 1.0, 2.0].map(row);
        for layer in 0..3 {
            let (none, once, twice) = (&none[layer], &once[layer], &twice[layer]);
            assert!(none[3..].iter().all(|&light| light == 0.0), "glows without a glow");
            assert!(once[0] < none[0] && twice[0] < once[0], "the glow came from nowhere");
            // Closer than the ring, in it, and in the veil past its end.
            for away in [6, 16, 40, 70, 110] {
                let ratio = twice[away] / once[away];
                assert!(once[away] > 0.0 && (1.7..2.01).contains(&ratio), "{ratio} at {away}");
            }
            // There is next to no blue in the ring.
            assert!(once[16] > once[6] || layer == 2, "no ring in layer {layer}");
            assert!(once[16] > once[40] && once[40] > once[70] && once[70] > once[110]);
            assert_eq!(twice[3000 / 18 + 1..].iter().copied().fold(0.0, f32::max), 0.0);
        }
        // Red and amber, not white.
        for away in [16, 70] {
            let [red, green, blue] = [0, 1, 2].map(|layer| once[layer][away]);
            assert!(red > green * 1.5 && green > blue * 1.5, "{red} {green} {blue} at {away}");
        }
    }

    /// The irradiation of Daylight starts at the lamp itself and fades before the ring of halation is
    /// over. Both are warm, and neither gains or loses light.
    #[test]
    fn hugs_a_point_of_light_by_day() {
        const SIZE: [usize; 2] = [2000, 401];
        const POINT: [usize; 2] = [1001, 201];
        const LIGHT: f32 = 1e6;
        let point = |x, y| (if [x, y] == POINT { [LIGHT; 3] } else { [0.0; 3] }, false);
        let (picture, _) = spread_in((Look::Daylight, 1.0), SIZE, 0..SIZE[1], 64, 2, point);
        // By distance in pixels of 18 um, on the lamp's own row.
        let rows =
            [0, 1, 2].map(|layer: usize| &picture[layer][POINT[1] * SIZE[0]..][POINT[0]..SIZE[0]]);
        for (layer, row) in picture.iter().zip(rows) {
            let all = total(layer) / f64::from(LIGHT);
            assert!((all - 1.0).abs() < 1e-4, "light was gained or lost: {all}");
            // No gap between the lamp and the ring, unlike in Tungsten.
            assert!(row[2..12].is_sorted_by(|near, far| near > far), "{:?}", &row[2..12]);
            // Strongest next to the lamp, weaker in the ring, and weaker still past the irradiation.
            assert!(row[4] > row[16] * 3.0 && row[16] > row[25] && row[25] > row[40]);
            assert!(row[40] > 0.0);
            assert!(row[1000 / 18 + 1..].iter().all(|&light| light == 0.0));
        }
        for away in [4, 16, 25] {
            let [red, green, blue] = rows.map(|row| row[away]);
            assert!(red > green * 1.2 && green > blue * 1.2, "{red} {green} {blue} at {away}");
        }
        // Next to the lamp it is paler than in the ring, where hardly any blue gets to.
        let [near, ring] = [4, 25].map(|away| rows[2][away] / rows[0][away]);
        assert!(near > ring * 2.0, "{near} and {ring}");
    }

    #[test]
    fn leaves_evenly_lit_film_alone() {
        for (look, size) in [Look::Tungsten, Look::NightCity, Look::Daylight]
            .into_iter()
            .flat_map(|look| [[1, 1], [2, 3], [90, 40], [1300, 70]].map(|size| (look, size)))
        {
            let even = |_, _| ([5.0, 1.0, 1.25], false);
            let (picture, _) = spread_in((look, 2.0), size, 0..size[1], 16, 1, even);
            for (layer, expected) in picture.iter().zip([5.0, 1.0, 1.25]) {
                for light in layer {
                    assert!((light / expected - 1.0).abs() < 1e-4, "{light} at {size:?}");
                }
            }
        }
    }

    /// The matrix makes light in some layers negative, which must not take light from pixels around.
    #[test]
    fn brings_pure_light_into_reach_before_it_spreads() {
        let neon = |x: usize, _| ([[40.0, -9.0, -2.0], [0.0; 3]][x % 2], false);
        let (picture, _) = spread([90, 40], 0..40, 16, 1, neon);
        assert!(picture.iter().flatten().all(|&light| light > 0.0), "{picture:?}");
    }

    /// The filter of Night City takes blue away from red light. In light too dark for the limit on
    /// purity that leaves less than none, which must not put out a blue sign nearby.
    #[test]
    fn takes_no_light_from_the_surroundings_of_a_dark_red() {
        let lit = next_to_light_below_none(Look::NightCity, &camera(GREEN_FIRST), [0.05, 0.0, 0.0]);
        for [lit, unlit] in lit {
            // Red does glow there.
            assert!(lit[0][EDGE + 20] > unlit[0][EDGE + 20]);
        }
    }

    /// The orange filter of Black Sun leaves nothing of a blue sign. A camera whose channels overlap
    /// makes that less than nothing in every layer, however strong the sign.
    #[test]
    fn takes_no_light_from_the_surroundings_of_a_blue_sign_in_black_and_white() {
        for blue in [0.05, 0.8] {
            next_to_light_below_none(Look::BlackSun, &overlapping_camera(), [0.0, 0.0, blue]);
        }
    }

    const SIZE: [usize; 2] = [1000, 40];
    /// The column at which the light ends.
    const EDGE: usize = 500;

    /// What lies next to light that some layer takes in as less than none, and next to the dark: first
    /// a wall without any light, and then a blue sign. Makes sure that the light darkens neither.
    fn next_to_light_below_none(
        look: Look,
        camera: &CameraColor,
        sample: [f32; 3],
    ) -> [[Picture; 2]; 2] {
        let Treatment { kelvin, filter, .. } = look.treatment();
        let exposure = LayerExposure::new(camera, *kelvin, 0.0, 0.0).unwrap().through(filter);
        let mut light = [0.0; 3];
        exposure.row(&sample.map(|channel| vec![channel]), &mut light, &mut [0.0]);
        let ends = light.iter().fold([0.0f32; 2], |[least, most], &l| [least.min(l), most.max(l)]);
        assert!(ends[0] < -0.05 && ends[1] < 1.0, "{light:?}");

        [[0.0; 3], [0.02, 0.05, 0.4]].map(|sign| {
            let next_to = |light: [f32; 3]| {
                let source = |x, _| (if x < EDGE { light } else { sign }, false);
                spread_in((look, 2.0), SIZE, 0..SIZE[1], 16, 1, source).0
            };
            let (lit, unlit) = (next_to(light), next_to([0.0; 3]));
            for (layer, (lit, unlit)) in lit.iter().zip(&unlit).enumerate() {
                for (at, (lit, unlit)) in lit.iter().zip(unlit).enumerate() {
                    // Closer than this, light also scatters inside the emulsion.
                    if at % SIZE[0] >= EDGE + MAX_REACH {
                        assert!(lit >= unlit, "{lit} instead of {unlit} in layer {layer} at {at}");
                        assert!(*lit >= 0.0, "{lit} in layer {layer} at {at}");
                    }
                }
            }
            [lit, unlit]
        })
    }

    /// A filter is only safe for the light around a pure primary if no layer loses light to it, and
    /// some layer takes it in. Every other look has to take in noise under black as it is, or its
    /// glow would turn that into light.
    #[test]
    fn lets_noise_under_black_glow_unless_the_filter_takes_away_or_blinds() {
        for look in Look::ALL {
            let [rr, rg, rb, gr, gg, gb, br, bg, bb] = look.treatment().filter;
            // What the three layers take of each primary.
            let primaries = [[rr, gr, br], [rg, gg, bg], [rb, gb, bb]];
            let safe = primaries.iter().all(|layers| {
                layers.iter().all(|&share| share >= 0.0) && layers.iter().any(|&share| share > 0.0)
            });

            let noise = |x, _| ([if x < EDGE { -0.05 } else { 0.0 }; 3], false);
            let (picture, _) = spread_in((look, 1.0), SIZE, 0..SIZE[1], 16, 1, noise);
            for (layer, light) in picture.iter().enumerate() {
                // In the glow, and out of reach of the scatter.
                let glow = light[SIZE[1] / 2 * SIZE[0] + EDGE + 20];
                assert_eq!(glow < 0.0, safe, "{glow} in layer {layer} of {look:?}");
            }
        }
    }

    /// A lamp is lifted as one, so it stays as neutral as it was.
    #[test]
    fn lights_up_a_lamp_and_records_it() {
        let lamp = |x: usize, y: usize| x.abs_diff(300) < 2 && y.abs_diff(200) < 2;
        let source = |x, y| if lamp(x, y) { ([20.0; 3], true) } else { ([0.01; 3], false) };
        let (picture, record) = spread([600, 400], 0..400, 32, 1, source);
        assert_eq!(record.clipped_pixels, 9);
        assert!(record.strongest_stops > 2.5 && record.strongest_stops <= 3.0, "{record:?}");
        let middle = [0, 1, 2].map(|layer: usize| picture[layer][200 * 600 + 300]);
        assert!(middle.iter().all(|light| (60.0..160.0).contains(light)), "{middle:?}");
        // The core gives up what glows, which is the most in red.
        assert!((middle[0] / middle[2] - 1.0).abs() < 0.05);
        // Outside the ring, everything is as dark as before.
        assert!((picture[0][10] - 0.01).abs() < 1e-6);

        let (_, sky) = spread([600, 400], 0..400, 32, 1, |_, y| ([20.0; 3], y < 200));
        assert_eq!(sky, LampRecord { clipped_pixels: 600 * 200, strongest_stops: 0.0 });
    }

    /// The same bits for any part of a frame, step and number of threads. The sizes cover frames
    /// narrower than the glow, cells of one to nine pixels, and cells cut by every border. Night City
    /// and Daylight have two glows that reach differently far, and at strength 0 there is none.
    #[test]
    fn does_not_depend_on_how_the_frame_is_divided() {
        let noise = |x: usize, y: usize| {
            let draw = random((y * 10_000 + x) as u64);
            if draw.is_multiple_of(97) {
                return ([30.0; 3], true);
            }
            let light = |shift: u32| ((draw >> shift) & 0xffff) as f32 / 65536.0 - 0.1;
            ([light(0), light(16), light(32)], false)
        };
        let sizes =
            [[1, 1], [3, 2], [40, 61], [113, 90], [7, 700], [1001, 160], [160, 1003], [2003, 131]];
        let looks = [
            (Look::Tungsten, 1.0),
            (Look::NightCity, 1.0),
            (Look::NightCity, 0.0),
            (Look::Daylight, 1.0),
        ];
        for (look, size @ [width, height]) in
            looks.into_iter().flat_map(|look| sizes.map(|size| (look, size)))
        {
            let (whole, _) = spread_in(look, size, 0..height, height, 1, noise);
            for (from, to, step, threads) in [
                (0, height, 1, 1),
                (0, height, 7, 3),
                (0, height, 32, 8),
                (height / 2, height, 5, 2),
                (height / 3, height / 3 + 1, 1, 1),
                (height - 1, height, 1, 2),
            ] {
                let (part, _) = spread_in(look, size, from..to, step, threads, noise);
                for (part, whole) in part.iter().zip(&whole) {
                    let whole = &whole[from * width..to * width];
                    let same = part.iter().zip(whole).all(|(a, b)| a.to_bits() == b.to_bits());
                    assert!(
                        same,
                        "rows {from} to {to} of {size:?} by {step} on {threads}, {look:?}"
                    );
                }
            }
        }
    }
}
