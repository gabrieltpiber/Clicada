//! Develops regions of an upright scan on their own. Each must have the very pixels that the whole
//! scan has there, or a microscope would show another photo.

use clicada_engine::dng::Area;
use clicada_engine::film::{Average, Cut, Develop, Film, Look, Print};
use clicada_engine::grain::Developer;
use clicada_engine::neutral::{Neutral, Pixel};
use clicada_engine::stock::N500T;
use clicada_engine::{Error, Result};

use crate::file::*;
use crate::film::*;
use crate::{Scan, develop};

/// Full of noise and lamps, with a crop that starts at an odd site and ends short of the mosaic.
pub fn turned_negative((width, height): (usize, usize), orientation: u16) -> Vec<u8> {
    let mut dng = negative((width, height), TUNGSTEN_LIGHT);
    dng.shot.insert(tag::ORIENTATION, shorts(&[orientation]));
    dng.mosaic.insert(tag::DEFAULT_CROP_ORIGIN, longs(&[3, 5]));
    dng.mosaic.insert(tag::DEFAULT_CROP_SIZE, longs(&[width as u32 - 8, height as u32 - 9]));
    dng.encode(noise)
}

/// In every corner, across the middle, across the seams of bands and blocks, along whole sides, and
/// single pixels.
fn regions(width: usize, height: usize) -> Vec<Area> {
    let (across, down) = (width.min(29), height.min(23));
    let (right, bottom) = (width - across, height - down);
    let places = [
        (0, 0),
        (right, 0),
        (0, bottom),
        (right, bottom),
        (right / 2, bottom / 2),
        (right.min(57), bottom.min(57)),
    ];
    let patch = |(left, top)| Area { left, top, width: across, height: down };
    let others = [
        Area { left: 0, top: height / 3, width, height: 1 },
        Area { left: width / 3, top: 0, width: 1, height },
        Area { left: width - 1, top: height - 1, width: 1, height: 1 },
        Area { left: width / 2, top: height / 2, width: 1, height: 1 },
    ];
    places.into_iter().map(patch).chain(others).collect()
}

pub fn cropped(whole: &Scan, Area { left, top, width, height }: Area) -> Vec<Pixel> {
    let rows = whole.pixels.chunks(whole.width).skip(top).take(height);
    rows.flat_map(|row| &row[left..left + width]).copied().collect()
}

pub fn assert_regions_match(what: &str, whole: &Scan, mut develop: impl FnMut(Area) -> Scan) {
    for region in regions(whole.width, whole.height) {
        let scan = develop(region);
        assert_eq!((scan.width, scan.height), (region.width, region.height), "{what}");
        let expected = cropped(whole, region);
        let differing = scan.pixels.iter().zip(&expected).filter(|(a, b)| a != b).count();
        assert_eq!(differing, 0, "pixels differ in {region:?}, {what}");
    }
}

/// Cut into bands and shared between threads as on a phone, and so unlike a whole scan.
pub fn film_region(
    film: &mut Film<&[u8]>,
    region: Area,
    developer: &mut impl Develop,
    print: &Print,
) -> Scan {
    let cut = Cut { area: film.sensor_area(region).unwrap(), band_rows: 64, threads: 3 };
    scan(film, &cut, developer, print).unwrap().0
}

pub fn neutral_region(neutral: &mut Neutral<&[u8]>, region: Area) -> Result<Scan> {
    let mut scan = Scan::empty((region.width, region.height));
    let mut bands = 0;
    neutral.develop_region(region, |band| {
        bands += 1;
        scan.place(&band);
        Ok::<_, Error>(())
    })?;
    assert_eq!(bands, neutral.bands(region)?, "{region:?}");
    assert!(scan.pixels.iter().all(|pixel| pixel[3] == 255), "bands leave a gap");
    Ok(scan)
}

#[test]
fn develops_neutral_regions_like_the_whole_scan() {
    for orientation in 1..=8 {
        let file = turned_negative((203, 151), orientation);
        let mut neutral = Neutral::open(&file[..]).unwrap();
        let whole = develop(&mut neutral).unwrap();
        assert_regions_match(&format!("orientation {orientation}"), &whole, |region| {
            neutral_region(&mut neutral, region).unwrap()
        });
    }
}

/// The glow is worked out in cells of two pixels here, and the mist of Night City in cells of five
/// that reach a hundred pixels far.
///
/// The first five looks go through every orientation. The film collection only brings other numbers
/// to the same stages, so to save time each of its looks takes one upright orientation and one on
/// its side. Every orientation still gets at least two of them.
#[test]
fn develops_film_regions_like_the_whole_scan() {
    let print = Print::new(&N500T).unwrap();
    let mut average = Average::new(&N500T).unwrap();
    for orientation in 1..=8 {
        let file = turned_negative((1203, 211), orientation);
        for (at, look) in Look::ALL.into_iter().enumerate() {
            if at >= 5 && at % 4 != usize::from(orientation) % 4 {
                continue;
            }
            let mut film = Film::open_adjusted(&file[..], 0.5, look, 0, 2.0, 0.5).unwrap();
            let cut = whole(&film);
            let (whole, lamps) = scan(&mut film, &cut, &mut average, &print).unwrap();
            assert!(lamps.clipped_pixels > 0 && lamps.strongest_stops > 1.0, "{lamps:?}");
            let what = format!("{look:?} in orientation {orientation}");
            assert_regions_match(&what, &whole, |region| {
                film_region(&mut film, region, &mut average, &print)
            });
        }
    }
}

/// On a strip as long as a real frame, as every pixel of a smaller one holds more crystals. Crystals
/// take long, so the test above is the one that goes through every look.
#[test]
fn develops_the_grain_of_a_region_like_the_whole_scan() {
    let print = Print::new(&N500T).unwrap();
    for orientation in [1, 3, 6, 8] {
        let file = turned_negative((4000, 40), orientation);
        // The crystals of Super 16 are larger, and reach a region from further away.
        for look in [Look::Tungsten, Look::NightCity, Look::Silver, Look::Super16] {
            let mut film = Film::open_with_look(&file[..], 0.0, look).unwrap();
            let grain = film.grain(&N500T, 2026).unwrap();
            let mut developer = Developer::new(&grain, 3).unwrap();
            let cut = Cut { band_rows: 13, threads: 2, ..whole(&film) };
            let (whole, _) = scan(&mut film, &cut, &mut developer, &print).unwrap();
            let what = format!("grain of {look:?} in orientation {orientation}");
            assert_regions_match(&what, &whole, |region| {
                film_region(&mut film, region, &mut developer, &print)
            });
        }
    }
}

/// Zero is a seed like any other, and doesn't stand for film without grain.
#[test]
fn develops_real_grain_from_seed_zero() {
    let print = Print::new(&N500T).unwrap();
    let file = turned_negative((4000, 40), 6);
    let mut film = Film::open_with_look(&file[..], 0.0, Look::Tungsten).unwrap();
    let grain = film.grain(&N500T, 0).unwrap();
    let mut developer = Developer::new(&grain, 3).unwrap();
    let cut = whole(&film);
    let (whole, _) = scan(&mut film, &cut, &mut developer, &print).unwrap();
    let region = Area { left: 4, top: 1990, width: 23, height: 29 };
    let grainy = film_region(&mut film, region, &mut developer, &print);
    assert!(grainy.pixels == cropped(&whole, region), "differs from the whole scan");
    let mut average = Average::new(&N500T).unwrap();
    let smooth = film_region(&mut film, region, &mut average, &print);
    assert!(grainy.pixels != smooth.pixels, "there is no grain");
}

/// Light reaches a region from beyond its border, so mirroring it there would show.
#[test]
fn glows_from_a_lamp_outside_the_region() {
    let print = Print::new(&N500T).unwrap();
    let mut average = Average::new(&N500T).unwrap();
    // 36 pixels of 30 um from the lamp's edge: past the ring of halation, and well inside the mist.
    let region = Area { left: 644, top: 90, width: 24, height: 24 };
    let mut develop = |lamp: bool| {
        let lit = move |x: usize, y: usize| lamp && x.abs_diff(600) < 8 && y.abs_diff(100) < 8;
        let light = grey(TUNGSTEN_LIGHT, move |x, y| if lit(x, y) { 90.0 } else { 0.002 });
        let file = negative((1200, 200), TUNGSTEN_LIGHT).encode(light);
        let mut film = Film::open_adjusted(&file[..], 0.0, Look::NightCity, 0, 2.0, 0.0).unwrap();
        let cut = whole(&film);
        let (whole, _) = scan(&mut film, &cut, &mut average, &print).unwrap();
        let part = film_region(&mut film, region, &mut average, &print);
        assert!(part.pixels == cropped(&whole, region), "differs with a lamp: {lamp}");
        part.pixels.iter().map(|pixel| u64::from(pixel[0])).sum::<u64>()
    };
    let (dark, lit) = (develop(false), develop(true));
    assert!(lit > dark, "no mist reaches the region: {lit} after {dark}");
}

#[test]
fn refuses_regions_outside_the_scan() {
    for orientation in [1, 6] {
        let file = turned_negative((60, 40), orientation);
        let film = Film::open(&file[..], 0.0).unwrap();
        let mut neutral = Neutral::open(&file[..]).unwrap();
        let (width, height) = neutral.size();
        assert_eq!(film.size(film.frame()), (width, height));
        let whole = Area { left: 0, top: 0, width, height };
        assert_eq!(film.sensor_area(whole).unwrap(), film.frame());
        for (region, reason) in [
            (Area { width: 0, ..whole }, "empty"),
            (Area { height: 0, ..whole }, "empty"),
            (Area { left: 1, ..whole }, "leaves"),
            (Area { top: 1, ..whole }, "leaves"),
            // A side that fits the sensor, but not once it is upright.
            (Area { width: width.max(height), height: width.max(height), ..whole }, "leaves"),
            (Area { left: usize::MAX, ..whole }, "leaves"),
            (Area { top: 1, height: usize::MAX, ..whole }, "leaves"),
        ] {
            let refused = neutral.develop_region(region, |_| -> Result<()> {
                panic!("a band of {region:?} was developed")
            });
            for refusal in [
                refused.unwrap_err(),
                neutral.bands(region).unwrap_err(),
                film.sensor_area(region).unwrap_err(),
            ] {
                assert!(matches!(&refusal, Error::Refused(_)), "{refusal:?}");
                assert!(refusal.to_string().contains(reason), "{refusal} for {region:?}");
            }
        }
        // It still develops what lies inside.
        assert!(develop(&mut neutral).is_ok());
    }
}
