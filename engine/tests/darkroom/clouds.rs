//! Develops negatives with soft clouds of dye instead of crystals.

use clicada_engine::Error;
use clicada_engine::dng::Area;
use clicada_engine::film::{Average, Cut, Develop, Film, Look, Print};
use clicada_engine::grain::Developer;
use clicada_engine::grain::clouds::CloudDeveloper;
use clicada_engine::kit::{Aspect, Body, Kit, Optic};
use clicada_engine::stock::N500T;

use crate::Scan;
use crate::film::*;
use crate::regions::{cropped, film_region, turned_negative};

fn developer(film: &Film<&[u8]>, seed: u64, area: Area, threads: usize) -> CloudDeveloper {
    let clouds = film.clouds(&N500T, seed).unwrap();
    CloudDeveloper::new(&clouds, area.width as u32, area.height as u32, threads).unwrap()
}

fn mean(scan: &Scan) -> [f64; 3] {
    let count = scan.pixels.len() as f64;
    [0, 1, 2].map(|at| scan.pixels.iter().map(|pixel| f64::from(pixel[at])).sum::<f64>() / count)
}

#[test]
fn develops_the_same_clouds_in_every_look_however_the_frame_is_cut() {
    let file = negative((4000, 60), TUNGSTEN_LIGHT).encode(noise);
    let print = Print::new(&N500T).unwrap();
    for look in Look::ALL {
        let mut film = Film::open_with_look(&file[..], 0.0, look).unwrap();
        // The lower right corner of the frame, at once and in parts.
        let area = Area { left: 3950, top: 10, width: 50, height: 50 };
        let cut = Cut { area, band_rows: 50, threads: 1 };
        let mut alone = developer(&film, 2026, area, 1);
        let (picture, _) = scan(&mut film, &cut, &mut alone, &print).unwrap();
        let mut several = developer(&film, 2026, area, 3);
        for (left, top, width, height, band_rows, threads) in
            [(0, 0, 50, 50, 7, 3), (13, 21, 30, 20, 64, 2), (49, 49, 1, 1, 1, 1)]
        {
            let area = Area { left: area.left + left, top: area.top + top, width, height };
            let cut = Cut { area, band_rows, threads };
            let (part, _) = scan(&mut film, &cut, &mut several, &print).unwrap();
            for (y, row) in part.pixels.chunks(width).enumerate() {
                let start = (top + y) * 50 + left;
                assert!(*row == picture.pixels[start..start + width], "row {y} of {cut:?}");
            }
        }
        let mut other = developer(&film, 2027, area, 2);
        let (other, _) = scan(&mut film, &cut, &mut other, &print).unwrap();
        assert!(other.pixels != picture.pixels, "{look:?} ignores its seed");
        if look.is_black_and_white() {
            let grey = |pixel: &[u8; 4]| pixel[0] == pixel[1] && pixel[1] == pixel[2];
            assert!(picture.pixels.iter().all(grey), "{look:?} has a colour");
        }
    }
}

/// Grain may not make a photo brighter or colour it by more than crystals do.
#[test]
fn keeps_the_brightness_of_a_grey_card() {
    let file = negative((4000, 3000), DAYLIGHT_5500).encode(grey(DAYLIGHT_5500, |_, _| 0.18));
    let print = Print::new(&N500T).unwrap();
    let kit = |body| Some(Kit::new(body, Optic::Standard, 35, Aspect::Full).unwrap());
    for (look, kit) in [
        (Look::Daylight, None),
        (Look::Super16, None),
        (Look::Daylight, kit(Body::Super16)),
        (Look::Daylight, kit(Body::HalfFrame)),
        (Look::NightCity, kit(Body::MediumFormat)),
        (Look::Expired, None),
        (Look::Expired, kit(Body::Super16)),
    ] {
        let mut film = Film::open_with_kit(&file[..], 0.0, look, 0, 1.0, 0.0, kit).unwrap();
        let area = Area { left: 1700, top: 1300, width: 200, height: 200 };
        let cut = Cut { area, band_rows: 64, threads: 4 };
        let mut average = Average::new(&N500T).unwrap();
        let smooth = mean(&scan(&mut film, &cut, &mut average, &print).unwrap().0);
        let mut soft = developer(&film, 1, area, 4);
        let clouds = mean(&scan(&mut film, &cut, &mut soft, &print).unwrap().0);
        let grain = film.grain(&N500T, 1).unwrap();
        let mut hard = Developer::new(&grain, 4).unwrap();
        let crystals = mean(&scan(&mut film, &cut, &mut hard, &print).unwrap().0);
        println!(
            "{look:?} {kit:?}: {smooth:.1?} smooth, {clouds:.1?} clouds, {crystals:.1?} crystals"
        );
        for at in 0..3 {
            let shift = (clouds[at] - smooth[at]).abs();
            let allowed = 1.0 + (crystals[at] - smooth[at]).abs();
            assert!(shift < allowed, "{look:?} {kit:?}: {clouds:?} for {smooth:?}");
        }
    }
}

#[test]
fn develops_every_format_like_the_whole_scan() {
    let print = Print::new(&N500T).unwrap();
    for (look, orientation, body, aspect, size) in [
        (6, Body::Super16, Aspect::Wide, (640, 1050)),
        (1, Body::MediumFormat, Aspect::Square, (1040, 1020)),
        (3, Body::HalfFrame, Aspect::Full, (780, 1040)),
    ]
    .into_iter()
    // The coarsest grain there is on a small gauge.
    .flat_map(|(orientation, body, aspect, size)| {
        [Look::Daylight, Look::Expired].map(|look| (look, orientation, body, aspect, size))
    }) {
        let file = turned_negative(size, orientation);
        let kit = Some(Kit::new(body, Optic::PlasticGlass, 35, aspect).unwrap());
        let mut film = Film::open_with_kit(&file[..], 0.0, look, 0, 1.0, 0.0, kit).unwrap();
        let (width, height) = film.size(film.frame());
        let around = Area { left: width - 90, top: height / 3, width: 90, height: 80 };
        // Turned, it can be as wide as it is high.
        let room = Area { width: 90, height: 90, ..around };
        let mut developer = developer(&film, 2026, room, 3);
        let around = film_region(&mut film, around, &mut developer, &print);
        let inside = Area { left: width - 71, top: height / 3 + 9, width: 33, height: 41 };
        let inside = film_region(&mut film, inside, &mut developer, &print);
        let expected = Area { left: 19, top: 9, width: 33, height: 41 };
        assert!(inside.pixels == cropped(&around, expected), "{look:?} on {body:?}");
    }
}

#[test]
fn stops_wherever_the_caller_gives_up() {
    let file = negative((4000, 60), TUNGSTEN_LIGHT).encode(noise);
    let print = Print::new(&N500T).unwrap();
    let mut film = Film::open_with_look(&file[..], 0.0, Look::Super16).unwrap();
    let area = film.frame();
    let cut = Cut { area, band_rows: 30, threads: 3 };
    let mut developer = developer(&film, 1, area, 3);
    let mut run = |developer: &mut CloudDeveloper, last: usize| {
        let mut count = 0;
        let check = || {
            count += 1;
            if count == last { Err(Error::Accelerator("enough".into())) } else { Ok(()) }
        };
        (film.develop(&cut, developer, &print, check, |_| Ok(())).is_err(), count)
    };
    let (failed, all) = run(&mut developer, usize::MAX);
    // A busy PC checks more often, but never less than this.
    assert!(!failed && all > 10, "only {all} checks");
    for last in [1, 2, 5, 10] {
        assert_eq!(run(&mut developer, last), (true, last));
    }
}

#[test]
fn refuses_a_photo_too_small_for_grain() {
    let file = negative((998, 20), TUNGSTEN_LIGHT).encode(noise);
    let film = Film::open_with_look(&file[..], 0.0, Look::Tungsten).unwrap();
    assert!(film.clouds(&N500T, 1).is_err());
}

/// The margin belongs to a frame, and clouds of another one would be of another size.
#[test]
#[should_panic(expected = "another frame")]
fn only_develops_its_own_frame() {
    let file = negative((4000, 60), TUNGSTEN_LIGHT).encode(noise);
    let film = Film::open_with_look(&file[..], 0.0, Look::Tungsten).unwrap();
    let area = Area { left: 0, top: 0, width: 50, height: 50 };
    developer(&film, 1, area, 1).margin(Area { width: 3000, ..film.frame() });
}
