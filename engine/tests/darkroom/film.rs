//! Develops whole negatives on film.

use std::cell::Cell;
use std::collections::VecDeque;
use std::{io, panic, result};

use clicada_engine::dng::{Area, Source};
use clicada_engine::film::{
    AS_SHOT, Average, CLEAR, Cut, Develop, Film, LampRecord, Latent, Look, Print,
};
use clicada_engine::grain::Developer;
use clicada_engine::neutral::Neutral;
use clicada_engine::stock::N500T;
use clicada_engine::{Error, Result};

use crate::file::*;
use crate::light::*;
use crate::{Scan, cases, develop};

type Tried = result::Result<(), Error>;

/// Published CIE 1931 x and y of black bodies.
pub const TUNGSTEN_LIGHT: (f64, [f64; 2]) = (3200.0, [0.4234, 0.3990]);
pub const DAYLIGHT_5500: (f64, [f64; 2]) = (5500.0, [0.3325, 0.3411]);
pub const DAYLIGHT_5000: (f64, [f64; 2]) = (5000.0, [0.3451, 0.3516]);
/// Close to the white LEDs of a street.
pub const LED_4000: (f64, [f64; 2]) = (4000.0, [0.3805, 0.3768]);

/// Every look in the order of [`Look::ALL`], and the light it is made for.
pub const LOOKS: [(Look, (f64, [f64; 2])); 24] = [
    (Look::Tungsten, TUNGSTEN_LIGHT),
    (Look::Midnight, TUNGSTEN_LIGHT),
    (Look::Silver, TUNGSTEN_LIGHT),
    (Look::NightCity, LED_4000),
    (Look::Daylight, DAYLIGHT_5500),
    (Look::Ochre, DAYLIGHT_5500),
    (Look::ThreeStrip, DAYLIGHT_5500),
    (Look::Portrait, DAYLIGHT_5500),
    (Look::BleachBypass, DAYLIGHT_5500),
    (Look::Lagoon, DAYLIGHT_5000),
    (Look::Instant, DAYLIGHT_5500),
    (Look::Super16, DAYLIGHT_5000),
    (Look::BlackSun, DAYLIGHT_5500),
    (Look::Ortho, DAYLIGHT_5500),
    (Look::Overcast, DAYLIGHT_5500),
    (Look::Afternoon, DAYLIGHT_5500),
    (Look::Matinee, DAYLIGHT_5500),
    (Look::TwoStrip, DAYLIGHT_5500),
    (Look::CrossProcess, DAYLIGHT_5500),
    (Look::Chrome, DAYLIGHT_5500),
    (Look::Redscale, DAYLIGHT_5500),
    (Look::Pastel, DAYLIGHT_5500),
    (Look::Velvet, DAYLIGHT_5000),
    (Look::Expired, DAYLIGHT_5500),
];

/// The balance, glow and lift of a look as it is.
pub const USUAL: (u32, f32, f32) = (0, 1.0, 0.0);

/// A negative of `width` x `height` under a known light. Values are bright when they are 65535.
pub fn negative((width, height): (usize, usize), (kelvin, light): (f64, [f64; 2])) -> TestDng {
    let mut dng = TestDng::sized(width, height, height);
    let warmth = warmth(kelvin).clamp(0.0, 1.0);
    calibrate(&mut dng, &TUNGSTEN, &DAYLIGHT, neutral(light, warmth, true));
    dng.shot.insert(tag::ORIENTATION, shorts(&[1]));
    dng.mosaic.insert(tag::WHITE_LEVEL, longs(&[65535]));
    dng
}

/// The camera's answer to grey of `strength` under a known light, at any site of an RGGB mosaic.
pub fn grey(
    (kelvin, light): (f64, [f64; 2]),
    strength: impl Fn(usize, usize) -> f64,
) -> impl Fn(usize, usize) -> u16 {
    let response = neutral(light, warmth(kelvin).clamp(0.0, 1.0), true);
    move |x, y| (strength(x, y) * response[x % 2 + y % 2] * 65535.0).round().min(65535.0) as u16
}

/// Unrelated values, a few of them at the ends of the range.
pub fn noise(x: usize, y: usize) -> u16 {
    let mut z = (y as u64 * 100_003 + x as u64).wrapping_mul(0x9e37_79b9_7f4a_7c15);
    z = (z ^ z >> 30).wrapping_mul(0xbf58_476d_1ce4_e5b9);
    // Blown patches, like lamps, that each leave one pixel blown once they are interpolated.
    if x % 11 < 3 && y % 13 < 3 {
        return u16::MAX;
    }
    if z.is_multiple_of(40) { 0 } else { (z >> 48) as u16 >> (z >> 40 & 7) }
}

/// Keeps the codes it is given and develops nothing.
#[derive(Default)]
struct Recorder([Vec<u16>; 3]);

impl Develop for Recorder {
    fn margin(&self, _frame: Area) -> usize {
        0
    }

    fn develop<E>(
        &mut self,
        latent: &Latent,
        _area: Area,
        sums: [&mut [u32]; 3],
        _check_active: impl FnMut() -> result::Result<(), E>,
    ) -> result::Result<(), E> {
        for (kept, codes) in self.0.iter_mut().zip(latent.codes) {
            kept.extend_from_slice(codes);
        }
        sums.into_iter().for_each(|sums| sums.fill(CLEAR));
        Ok(())
    }
}

/// Stands in for the grain kernel: what a pixel becomes takes its neighbours, its place on the film
/// and the edge of the frame.
struct Neighbours {
    margin: usize,
    frame: Area,
}

impl Develop for Neighbours {
    fn margin(&self, _frame: Area) -> usize {
        self.margin
    }

    fn develop<E>(
        &mut self,
        latent: &Latent,
        area: Area,
        sums: [&mut [u32]; 3],
        mut check_active: impl FnMut() -> result::Result<(), E>,
    ) -> result::Result<(), E> {
        let (held, margin) = (latent.area, self.margin as isize);
        let mirror = |at: isize, size: usize| {
            let at = at.rem_euclid(2 * size as isize) as usize;
            at.min(2 * size - 1 - at)
        };
        for (sums, codes) in sums.into_iter().zip(latent.codes) {
            assert_eq!(codes.len(), held.width * held.height);
            for (y, row) in sums.chunks_mut(area.width).enumerate() {
                check_active()?;
                for (x, sum) in row.iter_mut().enumerate() {
                    let place = [(area.left + x) as isize, (area.top + y) as isize];
                    let mut hash = place[0] as u32 * 31 + place[1] as u32;
                    for (down, across) in [(0, 0), (-1, 0), (1, 1), (0, -1), (-1, 1)] {
                        let x = mirror(place[0] + across * margin, self.frame.width);
                        let y = mirror(place[1] + down * margin, self.frame.height);
                        let code = codes[(y - held.top) * held.width + x - held.left];
                        hash = hash.wrapping_mul(0x0100_0193) ^ u32::from(code);
                    }
                    *sum = CLEAR / 16 + (hash >> 5);
                }
            }
        }
        Ok(())
    }
}

/// Develops like [`Neighbours`], but hands every area over only when it is asked to finish it.
struct Later {
    developer: Neighbours,
    begun: VecDeque<(Area, [Vec<u32>; 3])>,
}

impl Later {
    fn new(developer: Neighbours) -> Self {
        Self { developer, begun: VecDeque::new() }
    }
}

impl Develop for Later {
    fn margin(&self, frame: Area) -> usize {
        self.developer.margin(frame)
    }

    fn develop<E>(
        &mut self,
        _latent: &Latent,
        _area: Area,
        _sums: [&mut [u32]; 3],
        _check_active: impl FnMut() -> result::Result<(), E>,
    ) -> result::Result<(), E> {
        unreachable!("it always begins areas")
    }

    fn begin<E: From<Error>>(
        &mut self,
        latent: &Latent,
        area: Area,
        check_active: impl FnMut() -> result::Result<(), E>,
    ) -> result::Result<bool, E> {
        assert!(self.begun.len() < 2, "the film is too far ahead");
        let mut sums = [(); 3].map(|()| vec![0; area.width * area.height]);
        let room = sums.each_mut().map(Vec::as_mut_slice);
        self.developer.develop(latent, area, room, check_active)?;
        self.begun.push_back((area, sums));
        Ok(true)
    }

    fn finish<E: From<Error>>(
        &mut self,
        area: Area,
        sums: [&mut [u32]; 3],
        mut check_active: impl FnMut() -> result::Result<(), E>,
    ) -> result::Result<(), E> {
        check_active()?;
        let (begun, developed) = self.begun.pop_front().expect("nothing was begun");
        assert_eq!(begun, area, "finished out of order");
        for (sums, developed) in sums.into_iter().zip(&developed) {
            sums.copy_from_slice(developed);
        }
        Ok(())
    }
}

/// Tells when the grain is being developed. It still says so after a failure.
struct Watched<'a, 'g> {
    developer: &'a mut Developer<'g>,
    inside: &'a Cell<bool>,
}

impl Develop for Watched<'_, '_> {
    fn margin(&self, frame: Area) -> usize {
        self.developer.margin(frame)
    }

    fn develop<E>(
        &mut self,
        latent: &Latent,
        area: Area,
        sums: [&mut [u32]; 3],
        check_active: impl FnMut() -> result::Result<(), E>,
    ) -> result::Result<(), E> {
        self.inside.set(true);
        Develop::develop(self.developer, latent, area, sums, check_active)?;
        self.inside.set(false);
        Ok(())
    }
}

/// Develops what `cut` asks for and insists that the bands tile it, and are as many as it says.
pub fn scan(
    film: &mut Film<&[u8]>,
    cut: &Cut,
    developer: &mut impl Develop,
    print: &Print,
) -> Result<(Scan, LampRecord)> {
    let mut scan = Scan::empty(film.size(cut.area));
    let mut bands = 0;
    let place = |band: clicada_engine::film::Band| -> Tried {
        bands += 1;
        scan.place(&band);
        Ok(())
    };
    let lamps = film.develop(cut, developer, print, || Ok(()), place)?;
    assert_eq!(bands, cut.bands(), "{cut:?}");
    assert!(scan.pixels.iter().all(|pixel| pixel[3] == 255), "bands leave a gap");
    Ok((scan, lamps))
}

pub fn whole(film: &Film<&[u8]>) -> Cut {
    Cut { area: film.frame(), band_rows: 32, threads: 1 }
}

/// Develops a whole frame without grain. The stock and the print are the same for every look.
pub fn print(mut film: Film<&[u8]>) -> Scan {
    let cut = whole(&film);
    let mut average = Average::new(&N500T).unwrap();
    scan(&mut film, &cut, &mut average, &Print::new(&N500T).unwrap()).unwrap().0
}

fn latent(file: &[u8], stops: f32, look: Look) -> [Vec<u16>; 3] {
    codes(Film::open_with_look(file, stops, look).unwrap())
}

/// The codes of the red, green and blue layer over a whole frame.
pub fn codes(mut film: Film<&[u8]>) -> [Vec<u16>; 3] {
    let mut recorder = Recorder::default();
    let cut = whole(&film);
    scan(&mut film, &cut, &mut recorder, &Print::new(&N500T).unwrap()).unwrap();
    recorder.0
}

/// How many stops the layers of evenly lit film are from grey.
pub fn stops(file: &[u8], look: Look) -> [f64; 3] {
    even_stops(latent(file, 0.0, look))
}

/// The same from the codes of its layers.
pub fn even_stops(layers: [Vec<u16>; 3]) -> [f64; 3] {
    layers.map(|codes| {
        let [least, most] = [codes.iter().min().unwrap(), codes.iter().max().unwrap()];
        assert!(most - least <= 1, "an even picture ranges from {least} to {most}");
        f64::from(*most) / 2048.0 - 16.0
    })
}

/// Test T3 of the design.
#[test]
fn sees_tungsten_light_as_grey_and_daylight_as_blue() {
    let card = |light| negative((40, 30), light).encode(grey(light, |_, _| 0.18));
    let [red, green, blue] = stops(&card(TUNGSTEN_LIGHT), Look::Tungsten);
    for layer in [red, green, blue] {
        assert!(layer.abs() < 0.01, "{red} {green} {blue}");
    }
    let [red, green, blue] = stops(&card(DAYLIGHT_5500), Look::Tungsten);
    assert!((blue - green - 1.4).abs() < 0.3, "blue is {} over green", blue - green);
    assert!((red - green + 0.7).abs() < 0.3, "red is {} over green", red - green);
}

/// A camera calibrated once has the matrix of that light. Film only takes the white balance
/// when asked to.
#[test]
fn develops_a_camera_with_one_calibration() {
    let mut dng = TestDng::sized(40, 30, 30);
    dng.shot.insert(tag::COLOR_MATRIX_1, decimals(&TUNGSTEN.color));
    dng.shot.insert(tag::CAMERA_CALIBRATION_1, decimals(&diagonal(TUNGSTEN.response)));
    dng.shot.insert(tag::ANALOG_BALANCE, decimals(&ANALOG_BALANCE));
    dng.mosaic.insert(tag::WHITE_LEVEL, longs(&[65535]));
    let [x, y] = TUNGSTEN_LIGHT.1;
    let sample = {
        let response = neutral([x, y], 1.0, true); // The tungsten calibration alone
        move |x: usize, y: usize| (0.18 * response[x % 2 + y % 2] * 65535.0).round() as u16
    };
    let expected = stops(&dng.encode(sample), Look::Tungsten);
    assert!(expected.iter().all(|layer| layer.abs() < 0.01), "{expected:?}");
    dng.shot.insert(tag::AS_SHOT_NEUTRAL, rationals(&[[1, 5], [3, 5], [1, 1]]));
    assert_eq!(stops(&dng.encode(sample), Look::Tungsten), expected);

    // The neutral scan does without this matrix, so it doesn't mind if it is absent or damaged.
    let absent: Edit = |dng| drop(dng.shot.remove(&tag::COLOR_MATRIX_1));
    let damaged: Edit = |dng| drop(dng.shot.insert(tag::COLOR_MATRIX_1, decimals(&[1.0; 4])));
    for edit in [absent, damaged] {
        edit(&mut dng);
        let file = dng.encode(sample);
        assert!(Neutral::open(&file[..]).is_ok());
        let refusal = Film::open(&file[..], 0.0).err().unwrap().to_string();
        assert!(refusal.contains("ColorMatrix1"), "{refusal}");
    }
}

#[test]
fn counts_exposure_in_stops() {
    let mut dng = negative((8, 8), TUNGSTEN_LIGHT);
    let sample = grey(TUNGSTEN_LIGHT, |_, _| 0.09);
    dng.shot.insert(tag::BASELINE_EXPOSURE, signed_rationals(&[[3, 2]]));
    let file = dng.encode(sample);
    for (added, expected) in [(0.0, 0.5), (1.25, 1.75), (-3.0, -2.5)] {
        for codes in latent(&file, added, Look::Tungsten) {
            let stops = f64::from(codes[0]) / 2048.0 - 16.0;
            assert!((stops - expected).abs() < 0.01, "{stops} instead of {expected}");
        }
    }
    assert!(Film::open(&file[..], 9.0).is_err());
}

/// The pipeline's half of test T8 of the design. The second frame has cells of two pixels, and one
/// that both borders cut.
#[test]
fn develops_the_same_pixels_however_the_frame_is_cut() {
    let print = Print::new(&N500T).unwrap();
    for (size, orientation, look, (kelvin, glow, lift)) in [
        ((151, 97), 6, Look::Tungsten, USUAL),
        ((1203, 211), 1, Look::Tungsten, USUAL),
        ((151, 97), 6, Look::Midnight, USUAL),
        ((151, 97), 1, Look::Silver, USUAL),
        ((1203, 211), 1, Look::NightCity, USUAL),
        ((151, 97), 6, Look::NightCity, (2600, 2.0, 1.5)),
        ((151, 97), 6, Look::Daylight, (7500, 0.0, -2.0)),
        ((151, 97), 6, Look::NightCity, (AS_SHOT, 2.0, 1.5)),
    ] {
        let mut dng = negative(size, TUNGSTEN_LIGHT);
        dng.shot.insert(tag::ORIENTATION, shorts(&[orientation]));
        dng.mosaic.insert(tag::DEFAULT_CROP_ORIGIN, longs(&[3, 5]));
        dng.mosaic.insert(tag::DEFAULT_CROP_SIZE, longs(&[size.0 as u32 - 8, size.1 as u32 - 9]));
        let file = dng.encode(noise);
        let mut film = Film::open_adjusted(&file[..], 0.5, look, kelvin, glow, lift).unwrap();
        let frame = film.frame();
        for margin in [0, 1, 7] {
            let mut developer = Neighbours { margin, frame };
            let cut = whole(&film);
            let (picture, lamps) = scan(&mut film, &cut, &mut developer, &print).unwrap();
            assert!(lamps.clipped_pixels > 0 && lamps.strongest_stops > 1.0, "{lamps:?}");

            let Area { width, height, .. } = frame;
            let areas = [
                frame,
                Area { left: width / 3, top: height / 2, width: 29, height: 31 },
                Area { left: width - 5, top: height - 1, width: 5, height: 1 },
                Area { left: 0, top: 0, width: 1, height: 9 },
            ];
            for (area, band_rows, threads) in areas
                .into_iter()
                .flat_map(|area| [(area, 1, 1), (area, 13, 2), (area, 64, 8), (area, 999, 3)])
            {
                let cut = Cut { area, band_rows, threads };
                let (part, _) = scan(&mut film, &cut, &mut developer, &print).unwrap();
                for (at, pixel) in part.pixels.iter().enumerate() {
                    let (x, y) = (at % part.width, at / part.width);
                    let whole = if orientation == 6 {
                        // Turned clockwise, so the frame's left edge is on top and its foot left.
                        let left = height - area.top - area.height;
                        (area.left + y) * picture.width + left + x
                    } else {
                        (area.top + y) * picture.width + area.left + x
                    };
                    assert_eq!(*pixel, picture.pixels[whole], "{x}, {y} of {cut:?}");
                }
            }
        }
    }
}

/// All of test T8 of the design, on a strip as long as a real frame. Small frames would put
/// thousands of crystals in a pixel.
#[test]
fn develops_the_same_grain_however_the_frame_is_cut() {
    let file = negative((4000, 90), TUNGSTEN_LIGHT).encode(noise);
    let mut film = Film::open(&file[..], 0.0).unwrap();
    let print = Print::new(&N500T).unwrap();
    let grain = film.grain(&N500T, 2026).unwrap();
    let mut alone = Developer::new(&grain, 1).unwrap();
    // The lower right corner of the frame, developed at once.
    let corner = Area { left: 3850, top: 0, width: 150, height: 90 };
    let cut = Cut { area: corner, band_rows: 90, threads: 1 };
    let (picture, _) = scan(&mut film, &cut, &mut alone, &print).unwrap();

    let mut several = Developer::new(&grain, 3).unwrap();
    for (left, top, width, height, band_rows, threads) in [
        (0, 0, 150, 90, 64, 2),
        (0, 0, 150, 90, 7, 1),
        (31, 40, 80, 33, 13, 3),
        (149, 89, 1, 1, 1, 1),
    ] {
        let area = Area { left: corner.left + left, top, width, height };
        let cut = Cut { area, band_rows, threads };
        let (part, _) = scan(&mut film, &cut, &mut several, &print).unwrap();
        for (y, row) in part.pixels.chunks(width).enumerate() {
            let start = (top + y) * corner.width + left;
            assert!(*row == picture.pixels[start..start + width], "row {y} of {cut:?}");
        }
    }

    // Stopped among the crystals, before the first block or later on. How often the calling thread
    // asks varies with the blocks the others take, but it does so before the crystals of each of the
    // two bands and after every block of its own, of which it gets some out of nine in a band.
    let cut = Cut { area: corner, band_rows: 64, threads: 2 };
    for most in 0..3 {
        let inside = Cell::new(false);
        let mut asked = 0;
        let mut watched = Watched { developer: &mut several, inside: &inside };
        let check_active = || -> Tried {
            asked += u32::from(inside.get());
            if asked > most { Err(Error::Refused("Enough.".into())) } else { Ok(()) }
        };
        let stopped = film.develop(&cut, &mut watched, &print, check_active, |_| Ok(()));
        assert_eq!(stopped.unwrap_err().to_string(), "Enough.");
        assert!(inside.get(), "stopped before or after the grain");
        let (again, _) = scan(&mut film, &cut, &mut several, &print).unwrap();
        assert!(again.pixels == picture.pixels, "different after {most} checks");
    }

    let other = film.grain(&N500T, 2027).unwrap();
    let mut other = Developer::new(&other, 2).unwrap();
    let (other, _) = scan(&mut film, &cut, &mut other, &print).unwrap();
    let same = other.pixels.iter().zip(&picture.pixels).filter(|(a, b)| a == b).count();
    assert!(same < picture.pixels.len() / 2, "another seed left {same} pixels as they were");
}

/// Crystals for another frame would give a picture that looks right and is not.
#[test]
fn takes_only_the_grain_of_its_own_frame() {
    let open =
        |size| Film::open(&*negative(size, TUNGSTEN_LIGHT).encode(noise).leak(), 0.0).unwrap();
    let mut film = open((1000, 20));
    let print = Print::new(&N500T).unwrap();
    let area = Area { left: 0, top: 0, width: 4, height: 4 };
    let cut = Cut { area, band_rows: 4, threads: 1 };
    for other in [(1000, 18), (1002, 20)] {
        let grain = open(other).grain(&N500T, 1).unwrap();
        let mut developer = Developer::new(&grain, 1).unwrap();
        let refused = panic::catch_unwind(panic::AssertUnwindSafe(|| {
            film.develop(&cut, &mut developer, &print, || Tried::Ok(()), |_| Ok(())).is_ok()
        }));
        let message = refused.unwrap_err();
        let message = message.downcast_ref::<String>().unwrap();
        assert!(message.contains("another frame"), "{message}");
    }
    let refusal = open((998, 20)).grain(&N500T, 1).err().unwrap().to_string();
    assert!(refusal.contains("998x20"), "{refusal}");
}

#[test]
fn stops_when_told_to_and_starts_over() {
    let file = negative((60, 200), TUNGSTEN_LIGHT).encode(noise);
    let mut film = Film::open(&file[..], 0.0).unwrap();
    let print = Print::new(&N500T).unwrap();
    let mut developer = Neighbours { margin: 2, frame: film.frame() };
    let cut = Cut { threads: 2, ..whole(&film) };
    let (expected, record) = scan(&mut film, &cut, &mut developer, &print).unwrap();

    // In between bands, in the middle of a developer's work, and when a band can't be placed.
    for (checks, bands) in [(0, 9), (1, 9), (150, 9), (333, 9), (9999, 0), (9999, 3)] {
        let (mut checked, mut placed) = (0, 0);
        let count = |count: &mut i32, most| -> Tried {
            *count += 1;
            if *count > most { Err(Error::Refused("Enough.".into())) } else { Ok(()) }
        };
        let stopped = film.develop(
            &cut,
            &mut developer,
            &print,
            || count(&mut checked, checks),
            |_| count(&mut placed, bands),
        );
        assert_eq!(stopped.unwrap_err().to_string(), "Enough.");
        assert!(checked <= checks + 1 && placed <= bands + 1, "went on after it was stopped");
        let (again, lamps) = scan(&mut film, &cut, &mut developer, &print).unwrap();
        assert!(again.pixels == expected.pixels && lamps == record);
    }

    // With a developer that never asks, the film itself does before every band and row it reads.
    let mut average = Average::new(&N500T).unwrap();
    let mut checks_until = |most: usize| {
        let (checked, mut bands) = (Cell::new(0), Vec::new());
        let stopped = film.develop(
            &cut,
            &mut average,
            &print,
            || {
                checked.set(checked.get() + 1);
                match checked.get() > most {
                    true => Err(Error::Refused("Enough.".into())),
                    false => Ok(()),
                }
            },
            |_| {
                bands.push(checked.get());
                Ok(())
            },
        );
        (stopped.is_err(), checked.get(), bands)
    };
    let (stopped, checked, bands) = checks_until(usize::MAX);
    assert!(!stopped && checked == 200 + 7 && bands.len() == 7, "{checked} checks, {bands:?}");
    for most in [0, 1, 20, bands[0], bands[2] + 5, checked - 1] {
        let (stopped, checked, placed) = checks_until(most);
        assert!(stopped && checked == most + 1, "went on for {checked} checks after {most}");
        assert!(bands.starts_with(&placed) && placed.iter().all(|&at| at <= most), "{placed:?}");
    }
}

/// Whether there is one band, a last one with fewer rows, or a band for each row.
#[test]
fn prints_the_same_from_a_developer_that_finishes_later() {
    let mut dng = negative((60, 200), TUNGSTEN_LIGHT);
    let print = Print::new(&N500T).unwrap();
    for orientation in [1, 6, 7] {
        dng.shot.insert(tag::ORIENTATION, shorts(&[orientation]));
        let file = dng.encode(noise);
        let mut film = Film::open(&file[..], 0.0).unwrap();
        let neighbours = || Neighbours { margin: 2, frame: film.frame() };
        let (mut now, mut later) = (neighbours(), Later::new(neighbours()));
        let area = Area { left: 3, top: 5, width: 50, height: 131 };
        for band_rows in [1, 32, 131, 500] {
            let cut = Cut { area, band_rows, threads: 2 };
            let (expected, record) = scan(&mut film, &cut, &mut now, &print).unwrap();
            let (developed, lamps) = scan(&mut film, &cut, &mut later, &print).unwrap();
            assert!(developed.pixels == expected.pixels && lamps == record, "{cut:?}");
            assert!(later.begun.is_empty(), "bands were left over");
        }

        // Stopped while it waits for a band, between two bands and at the last one.
        let cut = Cut { area, band_rows: 32, threads: 2 };
        let expected = scan(&mut film, &cut, &mut now, &print).unwrap().0.pixels;
        for most in [0, 2, 4] {
            let mut placed = 0;
            let place = |_: clicada_engine::film::Band| -> Tried {
                placed += 1;
                if placed > most { Err(Error::Refused("Enough.".into())) } else { Ok(()) }
            };
            let stopped = film.develop(&cut, &mut later, &print, || Ok(()), place);
            assert_eq!(stopped.unwrap_err().to_string(), "Enough.");
            assert_eq!(later.begun.len(), usize::from(most < 4), "after {most} bands");
            // Whatever it had begun goes with it.
            later = Later::new(Neighbours { margin: 2, frame: film.frame() });
            let (again, _) = scan(&mut film, &cut, &mut later, &print).unwrap();
            assert!(again.pixels == expected, "after {most} bands");
        }
    }
}

/// A file on a card that is pulled out after so many reads. One thread does all the reading, so it
/// need not be safe to share.
struct Pulled<'a> {
    file: &'a [u8],
    reads: &'a Cell<usize>,
}

impl Source for Pulled<'_> {
    fn length(&self) -> io::Result<u64> {
        self.file.length()
    }

    fn read_at(&self, offset: u64, buffer: &mut [u8]) -> io::Result<()> {
        let left = self.reads.get().checked_sub(1).ok_or(io::ErrorKind::NotConnected)?;
        self.reads.set(left);
        self.file.read_at(offset, buffer)
    }
}

#[test]
fn gives_up_when_the_file_fails_and_starts_over() {
    let file = negative((60, 200), TUNGSTEN_LIGHT).encode(noise);
    let print = Print::new(&N500T).unwrap();
    let mut average = Average::new(&N500T).unwrap();
    let expected = self::print(Film::open(&file[..], 0.0).unwrap());

    let reads = Cell::new(usize::MAX);
    let mut film = Film::open(Pulled { file: &file, reads: &reads }, 0.0).unwrap();
    let cut = Cut { area: film.frame(), band_rows: 32, threads: 3 };
    for (allowed, whole) in [(0, false), (1, false), (70, false), (199, false), (200, true)] {
        reads.set(allowed);
        let mut pixels = Vec::new();
        let developed = film.develop(
            &cut,
            &mut average,
            &print,
            || Tried::Ok(()),
            |band| {
                pixels.extend_from_slice(band.pixels);
                Ok(())
            },
        );
        match developed {
            Ok(_) => assert!(whole && pixels == expected.pixels),
            Err(Error::Io(error)) => {
                assert!(!whole && error.kind() == io::ErrorKind::NotConnected);
                assert!(expected.pixels.starts_with(&pixels) && pixels.len() < 60 * 200);
            }
            Err(error) => panic!("unexpected {error:?}"),
        }
    }
}

/// A developer that wants to see everything, however large the frame.
struct Glutton(Area);

impl Develop for Glutton {
    fn margin(&self, _frame: Area) -> usize {
        usize::MAX
    }

    fn develop<E>(
        &mut self,
        latent: &Latent,
        area: Area,
        sums: [&mut [u32]; 3],
        _check_active: impl FnMut() -> result::Result<(), E>,
    ) -> result::Result<(), E> {
        assert_eq!(latent.area, self.0);
        assert!(sums.iter().all(|sums| sums.len() == area.width * area.height));
        sums.into_iter().for_each(|sums| sums.fill(CLEAR));
        Ok(())
    }
}

#[test]
fn takes_any_margin_and_no_area_beyond_the_frame() {
    let file = negative((40, 30), TUNGSTEN_LIGHT).encode(noise);
    let mut film = Film::open(&file[..], 0.0).unwrap();
    let print = Print::new(&N500T).unwrap();
    let frame = film.frame();
    let cut = Cut { area: frame, band_rows: usize::MAX, threads: 2 };
    scan(&mut film, &cut, &mut Glutton(frame), &print).unwrap();
    scan(&mut film, &Cut { band_rows: 7, ..cut }, &mut Glutton(frame), &print).unwrap();

    for area in [
        Area { width: 41, ..frame },
        Area { top: 1, ..frame },
        // Sums that wrap round to an area inside.
        Area { left: usize::MAX, width: 2, ..frame },
        Area { top: 5, height: usize::MAX - 3, ..frame },
    ] {
        let cut = Cut { area, ..whole(&film) };
        let refused = panic::catch_unwind(panic::AssertUnwindSafe(|| {
            film.develop(&cut, &mut Glutton(frame), &print, || Tried::Ok(()), |_| Ok(())).is_ok()
        }));
        let message = refused.unwrap_err();
        let message = message.downcast_ref::<String>().unwrap();
        assert!(message.contains("leaves the frame"), "{message}");
    }
}

/// Noise leaves some samples of blown light a few per cent short of white.
#[test]
fn prints_a_noisy_blown_sky_evenly() {
    let print = Print::new(&N500T).unwrap();
    let mut average = Average::new(&N500T).unwrap();
    let sky = |x: usize, y: usize| 65535 - (noise(x * 3 + 1, y * 5 + 2) >> 5);
    let file = negative((120, 90), DAYLIGHT_5500).encode(sky);
    let mut film = Film::open(&file[..], 0.0).unwrap();
    let cut = whole(&film);
    let (scan, _) = scan(&mut film, &cut, &mut average, &print).unwrap();
    for channel in 0..3 {
        let codes = scan.pixels.iter().map(|pixel| pixel[channel]);
        let (least, most) = (codes.clone().min().unwrap(), codes.max().unwrap());
        assert!(most - least < 12, "channel {channel} prints from {least} to {most}");
    }
}

/// A gain map can multiply noise below black by anything, even at a few samples. In a dark spot no
/// brighter light covers up what interpolation makes of them. Only halation carries what they lack any
/// further, and next to nothing of it.
#[test]
fn keeps_absurdly_dark_samples_to_themselves() {
    let away = |x: usize, y: usize| x.abs_diff(120).max(y.abs_diff(80));
    let print = Print::new(&N500T).unwrap();
    let mut average = Average::new(&N500T).unwrap();
    let mut picture = |gain: f32, glow: f32| {
        let mut dng = negative((240, 160), TUNGSTEN_LIGHT);
        dng.mosaic.insert(tag::BLACK_LEVEL, shorts(&[1000]));
        let list = opcode_list(&[gain_map([80, 120, 82, 122], 1, [2, 2], &[gain; 4])]);
        dng.mosaic.insert(tag::OPCODE_LIST_2, list);
        let light = grey(TUNGSTEN_LIGHT, move |x, y| if away(x, y) < 4 { 0.03 } else { 0.7 });
        let damaged = |x, y| (120..122).contains(&x) && (80..82).contains(&y);
        let file = dng.encode(|x, y| if damaged(x, y) { 0 } else { light(x, y) });
        let mut film = Film::open_adjusted(&file[..], 0.0, Look::Tungsten, 0, glow, 0.0).unwrap();
        let cut = whole(&film);
        scan(&mut film, &cut, &mut average, &print).unwrap().0
    };
    // Interpolation and scatter stay within three pixels of the damage. At 150 um a pixel, halation
    // carries that four pixels further.
    const NEAR: usize = 4;
    const GLOWING: usize = NEAR + 4;
    for (glow, reach) in [(0.0, NEAR), (1.0, GLOWING)] {
        let (real, absurd) = (picture(1.0, glow), picture(f32::MAX, glow));
        for (at, (real, absurd)) in real.pixels.iter().zip(&absurd.pixels).enumerate() {
            let away = away(at % 240, at / 240);
            let most = u8::from(away < reach);
            let same = real.iter().zip(absurd).all(|(real, absurd)| real.abs_diff(*absurd) <= most);
            assert!(away < NEAR || same, "{real:?} became {absurd:?}, {away} pixels away");
        }
    }
}

#[test]
fn prints_a_grey_ramp_that_never_falls() {
    const WIDTH: usize = 900;
    // From nine stops under grey until every channel has clipped.
    let ramp = |x: usize, _| 0.18 * ((x as f64 / WIDTH as f64 * 14.0) - 9.0).exp2();
    let file = negative((WIDTH, 12), TUNGSTEN_LIGHT).encode(grey(TUNGSTEN_LIGHT, ramp));
    let mut film = Film::open(&file[..], 0.0).unwrap();
    let mut average = Average::new(&N500T).unwrap();
    let cut = whole(&film);
    let (scan, lamps) = scan(&mut film, &cut, &mut average, &Print::new(&N500T).unwrap()).unwrap();
    assert!(lamps.clipped_pixels > 0);
    let row = &scan.pixels[6 * WIDTH..7 * WIDTH];
    for channel in 0..3 {
        let codes: Vec<_> = row.iter().map(|pixel| pixel[channel]).collect();
        assert!(codes.is_sorted(), "channel {channel}: {codes:?}");
        assert!(codes[0] < 25 && codes[WIDTH - 1] > 230, "{} to {}", codes[0], codes[WIDTH - 1]);
    }
}

/// An uneven staircase of black and white, so no two orientations look alike.
#[test]
fn lies_exactly_over_the_neutral_scan_in_every_orientation() {
    let white = |x: usize, y: usize| x < 20 + y / 2 && !(x > 12 && y < 30) || (x > 50 && y > 80);
    let files: Vec<_> = (1..=8)
        .map(|orientation| {
            let mut dng = negative((70, 110), TUNGSTEN_LIGHT);
            dng.shot.insert(tag::ORIENTATION, shorts(&[orientation]));
            dng.mosaic.insert(tag::DEFAULT_CROP_ORIGIN, longs(&[2, 5]));
            dng.mosaic.insert(tag::DEFAULT_CROP_SIZE, longs(&[64, 101]));
            dng.encode(grey(TUNGSTEN_LIGHT, |x, y| if white(x, y) { 0.5 } else { 0.001 }))
        })
        .collect();
    let print = Print::new(&N500T).unwrap();
    let mut average = Average::new(&N500T).unwrap();
    let light = |scan: &Scan| scan.pixels.iter().map(|pixel| pixel[1] > 110).collect::<Vec<_>>();
    let neutral: Vec<_> = files
        .iter()
        .map(|file| develop(&mut Neutral::open(&file[..]).unwrap()).unwrap())
        .map(|scan| ((scan.width, scan.height), light(&scan)))
        .collect();
    for (at, file) in files.iter().enumerate() {
        let mut film = Film::open(&file[..], 0.0).unwrap();
        let cut = whole(&film);
        let (scan, _) = scan(&mut film, &cut, &mut average, &print).unwrap();
        let scanned = light(&scan);
        for (other, (size, neutral)) in neutral.iter().enumerate() {
            let same_size = *size == (scan.width, scan.height);
            let differing = neutral.iter().zip(&scanned).filter(|(a, b)| a != b).count();
            // Only pixels along an edge may fall on the other side of the limit.
            let matches = same_size && differing < 150;
            assert_eq!(matches, other == at, "{differing} pixels, {} on {}", at + 1, other + 1);
        }
    }
}

#[test]
fn records_what_it_made_up_about_lamps() {
    let lamp = |x: usize, y: usize| x.abs_diff(700) < 8 && y.abs_diff(200) < 8;
    let light = grey(TUNGSTEN_LIGHT, move |x, y| if lamp(x, y) { 90.0 } else { 0.002 });
    let file = negative((1500, 400), TUNGSTEN_LIGHT).encode(light);
    let mut film = Film::open(&file[..], 0.0).unwrap();
    let print = Print::new(&N500T).unwrap();
    let mut average = Average::new(&N500T).unwrap();
    let cut = whole(&film);
    let (picture, lamps) = scan(&mut film, &cut, &mut average, &print).unwrap();
    // Interpolation blurs its outermost pixels.
    assert!((169..=225).contains(&lamps.clipped_pixels), "{lamps:?}");
    assert!(lamps.strongest_stops > 1.5 && lamps.strongest_stops <= 3.0, "{lamps:?}");
    // White and not magenta, with a warm glow a little way off.
    let [red, green, blue, _] = picture.pixels[200 * 1500 + 700];
    assert!(red.min(green).min(blue) > 245, "{red} {green} {blue}");
    let around: Vec<_> = (0..24).map(|away| picture.pixels[200 * 1500 + 710 + away]).collect();
    assert!(around.iter().any(|p| p[0] > p[2] + 10), "{around:?}");

    let beside = Area { left: 0, top: 0, width: 600, height: 400 };
    let cut = Cut { area: beside, ..whole(&film) };
    let (_, lamps) = scan(&mut film, &cut, &mut average, &print).unwrap();
    assert_eq!(lamps, LampRecord { clipped_pixels: 0, strongest_stops: 0.0 });
}

/// Whatever a file holds, film refuses it or develops it.
#[test]
fn never_panics_on_damaged_or_extreme_files() {
    let print = Print::new(&N500T).unwrap();
    let mut average = Average::new(&N500T).unwrap();
    let mut outcome = |file: &[u8], stops, look, (kelvin, glow, lift)| -> Result<()> {
        let mut film = Film::open_adjusted(file, stops, look, kelvin, glow, lift)?;
        let cut = whole(&film);
        scan(&mut film, &cut, &mut average, &print).map(|_| ())
    };
    let mut refusal = |file: &[u8], adjusted| match outcome(file, 0.0, Look::Tungsten, adjusted) {
        Ok(()) => None,
        Err(error @ Error::Refused(_)) => Some(error.to_string()),
        Err(error) => panic!("unexpected {error:?}"),
    };
    let (mut developed, mut as_shot) = (0, 0);
    let files = cases::named().into_iter().map(|(_, file)| file);
    for file in files.chain(cases::damaged().flatten()) {
        let usual = refusal(&file, USUAL);
        developed += i32::from(usual.is_none());
        // The balance as shot can only add one reason to refuse a file.
        match (usual, refusal(&file, (AS_SHOT, 1.0, 0.0))) {
            (None, None) => as_shot += 1,
            (None, Some(reason)) => assert!(reason.contains("AsShotNeutral"), "{reason}"),
            (Some(_), Some(_)) => {}
            (Some(reason), None) => panic!("only developed as shot: {reason}"),
        }
    }
    // Most are damaged beyond use, or were made for the neutral scan and lack a ColorMatrix.
    assert!(developed > 700, "only {developed} files were developed");
    assert!(as_shot > developed / 2, "only {as_shot} of {developed} were developed as shot");

    let gains = |gains: [f32; 4]| opcode_list(&[gain_map([0, 0, 20, 30], 1, [2, 2], &gains)]);
    let extremes: [(&str, Edit); 9] = [
        ("nothing else", |_| ()),
        ("under", |dng| exposed(dng, -16)),
        ("over", |dng| exposed(dng, 16)),
        ("just below white", |dng| {
            dng.mosaic.insert(tag::BLACK_LEVEL, rationals(&[[65_534_900, 1000]]));
        }),
        ("far below black", |dng| {
            dng.mosaic.insert(tag::BLACK_LEVEL, signed_rationals(&[[-2_000_000_000, 1]]));
        }),
        ("one pixel", |dng| {
            dng.mosaic.insert(tag::DEFAULT_CROP_ORIGIN, longs(&[7, 9]));
            dng.mosaic.insert(tag::DEFAULT_CROP_SIZE, longs(&[1, 1]));
        }),
        ("one row", |dng| {
            dng.mosaic.insert(tag::DEFAULT_CROP_SIZE, longs(&[30, 1]));
        }),
        ("one column", |dng| {
            dng.mosaic.insert(tag::DEFAULT_CROP_SIZE, longs(&[1, 20]));
        }),
        ("no light in one channel", |dng| {
            dng.shot.insert(tag::AS_SHOT_NEUTRAL, rationals(&[[1, 4_000_000_000], [1, 1], [1, 1]]));
        }),
    ];
    // The ends of what a photographer can adjust take turns with a look as it is.
    let mut adjustments = [USUAL, (2000, 0.0, -2.0), (7500, 2.0, 2.0)].into_iter().cycle();
    for (name, edit) in extremes {
        for list in [None, Some([f32::MAX; 4]), Some([0.0, f32::MAX, 0.0, 1.0]), Some([0.0; 4])] {
            let mut dng = negative((30, 20), TUNGSTEN_LIGHT);
            if let Some(list) = list {
                dng.mosaic.insert(tag::OPCODE_LIST_2, gains(list));
            }
            edit(&mut dng);
            for (stops, sample) in [(-8.0, 0), (0.0, 30_000), (8.0, u16::MAX)] {
                for file in [dng.encode(|_, _| sample), dng.encode(noise)] {
                    // Apart from the turns, as one of these has no neutral to balance film for.
                    match outcome(&file, stops, Look::NightCity, (AS_SHOT, 2.0, 2.0)) {
                        Ok(()) => assert_ne!(name, "no light in one channel"),
                        Err(e) => {
                            assert_eq!(name, "no light in one channel", "{e}");
                            assert!(e.to_string().contains("AsShotNeutral"), "{e}");
                        }
                    }
                    for look in Look::ALL {
                        let adjusted = adjustments.next().unwrap();
                        outcome(&file, stops, look, adjusted)
                            .unwrap_or_else(|e| panic!("{name} in {look:?} at {adjusted:?}: {e}"));
                    }
                }
            }
        }
    }
}

fn exposed(dng: &mut TestDng, stops: i32) {
    dng.shot.insert(tag::BASELINE_EXPOSURE, signed_rationals(&[[stops, 1]]));
}
