//! Photos as other cameras would have taken them: cut to an aspect, drawn by a lens, and with the grain of a
//! format.

use clicada_engine::dng::Area;
use clicada_engine::film::{Average, Film, Look, Print};
use clicada_engine::grain::Developer;
use clicada_engine::kit::{Aspect, Body, Kit, Optic};
use clicada_engine::neutral::Neutral;
use clicada_engine::stock::N500T;

use crate::film::*;
use crate::regions::*;
use crate::{Scan, develop};

fn kit(body: Body, optic: Optic, focal_mm: u32, aspect: Aspect) -> Option<Kit> {
    Some(Kit::new(body, optic, focal_mm, aspect).unwrap())
}

fn film(file: &[u8], look: Look, kit: Option<Kit>) -> Film<&[u8]> {
    Film::open_with_kit(file, 0.0, look, 0, 1.0, 0.0, kit).unwrap()
}

fn neutral(file: &[u8], kit: Option<Kit>) -> Scan {
    develop(&mut Neutral::open_with_kit(file, kit).unwrap()).unwrap()
}

/// A standard lens changes no pixel of what a kit sees, and neither does its body.
#[test]
fn crops_the_neutral_scan_around_the_middle() {
    for orientation in 1..=8 {
        let file = turned_negative((203, 151), orientation);
        let whole = develop(&mut Neutral::open(&file[..]).unwrap()).unwrap();
        // The crop of the file is 195 x 142.
        let (lying, standing) = (
            [(195, 142), (195, 130), (177, 142), (142, 142), (195, 109)],
            [(142, 195), (130, 195), (142, 177), (142, 142), (109, 195)],
        );
        let sizes = if orientation < 5 { lying } else { standing };
        for (at, (aspect, full)) in Aspect::ALL.into_iter().zip(sizes).enumerate() {
            let body = Body::ALL[(at + usize::from(orientation)) % 4];
            for focal_mm in [35, 50, 70] {
                let scan = neutral(&file, kit(body, Optic::Standard, focal_mm, aspect));
                let size = [full.0, full.1].map(|side| side * 35 / focal_mm as usize);
                assert_eq!([scan.width, scan.height], size, "{aspect:?} at {focal_mm} mm");
                let seen = Area {
                    left: (whole.width - scan.width) / 2,
                    top: (whole.height - scan.height) / 2,
                    width: scan.width,
                    height: scan.height,
                };
                assert!(
                    scan.pixels == cropped(&whole, seen),
                    "{aspect:?} on {body:?} in {orientation}"
                );
            }
        }
    }
}

#[test]
fn develops_the_neutral_regions_of_every_lens_like_the_whole_scan() {
    for orientation in 1..=8 {
        let file = turned_negative((603, 451), orientation);
        for (at, optic) in Optic::ALL.into_iter().enumerate() {
            let body = Body::ALL[(at + usize::from(orientation)) % 4];
            let aspect = Aspect::ALL[(at + usize::from(orientation)) % 5];
            let mut neutral =
                Neutral::open_with_kit(&file[..], kit(body, optic, 50, aspect)).unwrap();
            let whole = develop(&mut neutral).unwrap();
            let what =
                format!("{aspect:?} on {body:?} with {optic:?} in orientation {orientation}");
            assert_regions_match(&what, &whole, |region| {
                neutral_region(&mut neutral, region).unwrap()
            });
        }
    }
}

#[test]
fn develops_the_film_regions_of_every_lens_like_the_whole_scan() {
    let print = Print::new(&N500T).unwrap();
    let mut average = Average::new(&N500T).unwrap();
    for orientation in 1..=8 {
        let file = turned_negative((1003, 451), orientation);
        for (at, optic) in Optic::ALL.into_iter().enumerate() {
            let body = Body::ALL[(at + usize::from(orientation)) % 4];
            let aspect = Aspect::ALL[(at + usize::from(orientation)) % 5];
            // One glow of its own, and two.
            for look in [Look::Daylight, Look::NightCity] {
                let mut film = film(&file, look, kit(body, optic, 35, aspect));
                let cut = whole(&film);
                let (whole, _) = scan(&mut film, &cut, &mut average, &print).unwrap();
                let what =
                    format!("{look:?}, {aspect:?} on {body:?} with {optic:?} in {orientation}");
                assert_regions_match(&what, &whole, |region| {
                    film_region(&mut film, region, &mut average, &print)
                });
            }
        }
    }
}

#[test]
fn develops_the_grain_of_every_format_like_the_whole_scan() {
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
        let kit = kit(body, Optic::PlasticGlass, 35, aspect);
        let mut film = film(&file, look, kit);
        let grain = film.grain(&N500T, 2026).unwrap();
        let mut developer = Developer::new(&grain, 3).unwrap();
        let (width, height) = film.size(film.frame());
        let around = Area { left: width - 90, top: height / 3, width: 90, height: 80 };
        let around = film_region(&mut film, around, &mut developer, &print);
        let inside = Area { left: width - 71, top: height / 3 + 9, width: 33, height: 41 };
        let inside = film_region(&mut film, inside, &mut developer, &print);
        let expected = Area { left: 19, top: 9, width: 33, height: 41 };
        assert!(inside.pixels == cropped(&around, expected), "{look:?} on {body:?}");
    }
}

/// How much the grain of a grey card varies, in codes of the finished scan. The photo is as large as a real
/// one, whose pixels are small enough to tell crystals of different sizes apart.
fn graininess(look: Look, kit: Option<Kit>) -> f64 {
    let file = negative((3000, 3000), DAYLIGHT_5500).encode(grey(DAYLIGHT_5500, |_, _| 0.18));
    let mut film = film(&file, look, kit);
    let grain = film.grain(&N500T, 5).unwrap();
    let mut developer = Developer::new(&grain, 4).unwrap();
    let region = Area { left: 380, top: 480, width: 128, height: 128 };
    let print = Print::new(&N500T).unwrap();
    let card = film_region(&mut film, region, &mut developer, &print);
    let greens = || card.pixels.iter().map(|pixel| f64::from(pixel[1]));
    let count = card.pixels.len() as f64;
    let mean = greens().sum::<f64>() / count;
    (greens().map(|green| (green - mean).powi(2)).sum::<f64>() / count).sqrt()
}

#[test]
fn has_the_grain_of_its_format() {
    let on = |look, body| graininess(look, kit(body, Optic::Standard, 35, Aspect::Full));
    let [super16, half, full, medium] = Body::ALL.map(|body| on(Look::Daylight, body));
    let found = format!("{super16} {half} {full} {medium}");
    assert!(super16 > half * 1.4 && half > full * 1.2 && full > medium * 1.1, "{found}");
    // 35 mm film is what the looks are made for.
    assert_eq!(full, graininess(Look::Daylight, None));

    // The look of Super 16 gets its coarse grain from the format, and never twice.
    let plain = graininess(Look::Super16, None);
    assert_eq!(on(Look::Super16, Body::Super16), plain);
    assert!(on(Look::Super16, Body::FullFrame) < plain * 0.6);
}

/// What an emulsion has grown is not a matter of its gauge, so every body adds to it. The most that any look
/// and any body come to is still grain and no blur, with crystals as with clouds.
#[test]
fn grows_the_grain_of_expired_on_every_format() {
    let on = |look, body| graininess(look, kit(body, Optic::Standard, 35, Aspect::Full));
    for body in Body::ALL {
        let ratio = on(Look::Expired, body) / on(Look::Daylight, body);
        // Its print has another contrast, so this is only about how much more it is.
        assert!((1.15..2.2).contains(&ratio), "{ratio} times as grainy on {body:?}");
    }
    let [small, half, full, medium] = Body::ALL.map(|body| on(Look::Expired, body));
    let found = format!("{small} {half} {full} {medium}");
    assert!(small > half * 1.2 && half > full * 1.2 && full > medium * 1.1, "{found}");
    assert_eq!(full, graininess(Look::Expired, None));
}

/// The aspect cuts the picture and not the film: what is left of it has the very same crystals wherever the
/// long side stays, and grain as coarse anywhere else.
#[test]
fn grain_does_not_depend_on_how_the_frame_is_cut() {
    for (look, body) in [(Look::Expired, Body::Super16), (Look::Daylight, Body::FullFrame)] {
        let on = |aspect| graininess(look, kit(body, Optic::Standard, 35, aspect));
        let full = on(Aspect::Full);
        // The photo is square.
        assert_eq!(on(Aspect::Square), full, "{look:?}");
        for aspect in [Aspect::ThreeTwo, Aspect::FourFive, Aspect::Wide] {
            let share = on(aspect) / full;
            assert!((0.9..1.1).contains(&share), "{share} of the grain in {aspect:?} on {look:?}");
        }
    }
}

/// The brightness of a grey card with one lamp, by the place of a pixel. All on the neutral scan or in
/// a look.
fn card(look: Option<Look>, optic: Optic) -> Scan {
    let lamp = |x: usize, y: usize| x.abs_diff(500) < 10 && y.abs_diff(300) < 10;
    let light = grey(DAYLIGHT_5500, |x, y| if lamp(x, y) { 9.0 } else { 0.05 });
    let file = negative((1000, 600), DAYLIGHT_5500).encode(light);
    let kit = kit(Body::Super16, optic, 35, Aspect::Full);
    match look {
        None => neutral(&file, kit),
        Some(look) => print(film(&file, look, kit)),
    }
}

#[test]
fn draws_with_its_lens_on_film_and_without() {
    for look in [None, Some(Look::Daylight), Some(Look::Super16), Some(Look::Silver)] {
        let [standard, soft, vintage, plastic] = Optic::ALL.map(|optic| card(look, optic));
        let at = |scan: &Scan, x: usize, y: usize| scan.pixels[y * scan.width + x].map(i32::from);
        let [corner, middle, beside] = [(3, 3), (420, 300), (484, 300)];
        let green = |scan: &Scan, (x, y): (usize, usize)| at(scan, x, y)[1];

        // The veil of a lamp reaches further than the lamp, and not across the frame.
        assert!(
            green(&soft, beside) > green(&standard, beside) + 4,
            "{look:?}: {:?} {:?}",
            at(&soft, 484, 300),
            at(&standard, 484, 300)
        );
        assert!((green(&soft, corner) - green(&standard, corner)).abs() <= 1, "{look:?}");

        for dark in [&vintage, &plastic] {
            assert!(green(dark, corner) < green(&standard, corner) - 8, "{look:?}");
            assert!((green(dark, middle) - green(&standard, middle)).abs() <= 8, "{look:?}");
        }
        let warmth = |scan: &Scan| {
            let [red, _, blue, _] = at(scan, corner.0, corner.1);
            red - blue
        };
        if look == Some(Look::Silver) {
            assert_eq!(warmth(&vintage), warmth(&standard), "black and white took on a colour");
        } else {
            assert!(warmth(&vintage) > warmth(&standard) + 4, "{look:?}");
        }
    }
}

/// Without a kit, and with one that sees everything through a perfect lens, a photo is what it always was.
#[test]
fn changes_nothing_that_nobody_asked_for() {
    let file = turned_negative((608, 459), 1); // Its crop is 600 x 450, the format of a phone.
    let same = |look, kit| print(film(&file, look, kit)).pixels;
    for look in Look::ALL {
        let usual = print(Film::open_with_look(&file[..], 0.0, look).unwrap()).pixels;
        assert!(same(look, None) == usual, "{look:?} without a kit");
        assert!(
            same(look, kit(Body::FullFrame, Optic::Standard, 35, Aspect::Full)) == usual,
            "{look:?}"
        );
    }
}

#[test]
fn refuses_grain_on_what_little_a_long_lens_sees() {
    let file = turned_negative((1508, 1009), 1);
    let refused = |focal_mm| {
        let kit = kit(Body::FullFrame, Optic::Standard, focal_mm, Aspect::Full);
        film(&file, Look::Daylight, kit).check_grain().is_err()
    };
    assert_eq!([35, 50, 70].map(refused), [false, false, true]);
}
