//! Develops the same negatives in every look.

use std::array;

use camapp_engine::dng::Area;
use camapp_engine::film::{Average, Cut, Film, Look, Print};
use camapp_engine::grain::Developer;
use camapp_engine::neutral::Pixel;
use camapp_engine::stock::N500T;

use crate::Scan;
use crate::film::*;
use crate::light::*;

/// Develops a whole frame without grain. The stock and the print are the same for every look.
fn print(mut film: Film<&[u8]>) -> Scan {
    let cut = whole(&film);
    let mut average = Average::new(&N500T).unwrap();
    scan(&mut film, &cut, &mut average, &Print::new(&N500T).unwrap()).unwrap().0
}

fn picture(file: &[u8], look: Look) -> Scan {
    print(Film::open_with_look(file, 0.0, look).unwrap())
}

fn is_grey([red, green, blue, _]: Pixel) -> bool {
    red == green && green == blue
}

#[test]
fn develops_in_tungsten_unless_told_otherwise() {
    let file = negative((120, 80), DAYLIGHT_5500).encode(noise);
    let usual = print(Film::open(&file[..], 0.0).unwrap()).pixels;
    let [tungsten, midnight, silver] = LOOKS.map(|look| picture(&file, look).pixels);
    assert!(usual == tungsten);
    assert!(midnight != tungsten && silver != tungsten && silver != midnight);
}

#[test]
fn exposes_a_grey_card_by_look() {
    let card = |light| negative((40, 30), light).encode(grey(light, |_, _| 0.18));
    let [lamplight, daylight] = [TUNGSTEN_LIGHT, DAYLIGHT_5500].map(card);

    let [red, green, blue] = stops(&lamplight, Look::Midnight);
    assert!(green - red > 0.4 && blue - green > 0.5, "{red} {green} {blue}");
    // Not so much blue that highlights would lose their detail.
    assert!(green < 0.0 && blue < 0.6, "{red} {green} {blue}");

    let silver = stops(&lamplight, Look::Silver);
    assert!(silver.iter().all(|layer| layer.abs() < 0.01), "{silver:?}");
    // The colour of the light makes no difference between the layers.
    let [red, green, blue] = stops(&daylight, Look::Silver);
    assert!((red - green).abs().max((blue - green).abs()) < 0.01, "{red} {green} {blue}");
}

#[test]
fn prints_midnight_cold_and_keeps_its_highlights_apart() {
    // From nine stops under grey until every channel has clipped.
    const STOP: usize = 80;
    const WIDTH: usize = 14 * STOP;
    let ramp = |x: usize, _| 0.18 * (x as f64 / STOP as f64 - 9.0).exp2();
    let file = negative((WIDTH, 12), TUNGSTEN_LIGHT).encode(grey(TUNGSTEN_LIGHT, ramp));
    let scan = picture(&file, Look::Midnight);
    let row = &scan.pixels[6 * WIDTH..7 * WIDTH];
    let quarter = |stops: i32| row[((stops + 4 * 9) * STOP as i32 / 4) as usize];

    for stops in -4 * 3..=4 * 2 {
        let [red, green, blue, _] = quarter(stops);
        assert!(red < green && green < blue, "{red} {green} {blue} at {stops} quarters");
    }
    let [red, _, blue, _] = quarter(0);
    assert!(blue - red > 40, "grey prints {red} in red and {blue} in blue");

    for stops in 0..4 * 2 {
        let (here, next) = (quarter(stops), quarter(stops + 1));
        let apart = (0..3).all(|channel| next[channel] >= here[channel] + 4);
        assert!(apart, "{here:?} and {next:?} at {stops} quarters");
    }
    // A blown window stays short of the white of the paper, which is left to lamps.
    assert!(row[WIDTH - 1][2] < 250, "{:?}", row[WIDTH - 1]);
}

/// Each layer has crystals of its own, which must not colour the grain either.
#[test]
fn prints_silver_without_any_colour() {
    let file = negative((4000, 40), DAYLIGHT_5500).encode(noise);
    let mut film = Film::open_with_look(&file[..], 0.0, Look::Silver).unwrap();
    let print = Print::new(&N500T).unwrap();
    let grain = film.grain(&N500T, 2026).unwrap();
    let area = Area { left: 1000, top: 5, width: 60, height: 30 };
    let cut = Cut { area, band_rows: 16, threads: 2 };
    let mut average = Average::new(&N500T).unwrap();
    let (smooth, _) = scan(&mut film, &cut, &mut average, &print).unwrap();
    let mut crystals = Developer::new(&grain, 2).unwrap();
    let (grainy, _) = scan(&mut film, &cut, &mut crystals, &print).unwrap();
    assert!(smooth.pixels != grainy.pixels);
    for scan in [smooth, grainy] {
        assert!(scan.pixels.iter().all(|&pixel| is_grey(pixel)));
        let tones = scan.pixels.iter().map(|pixel| pixel[0]);
        let (darkest, brightest) = (tones.clone().min().unwrap(), tones.max().unwrap());
        assert!(brightest - darkest > 100, "only {darkest} to {brightest}");
    }
}

/// Paint in the red and the blue primary of sRGB, equally strong in daylight.
#[test]
fn prints_red_brighter_than_an_equal_blue_in_silver() {
    let warm = warmth(DAYLIGHT_5500.0);
    let color = blend(&DAYLIGHT.color, &TUNGSTEN.color, warm);
    let response = blend(&DAYLIGHT.response, &TUNGSTEN.response, warm);
    let paint = |xyz: [f64; 3]| {
        let samples: [u16; 3] = array::from_fn(|row| {
            let light: f64 = (0..3).map(|axis| color[row * 3 + axis] * xyz[axis]).sum();
            (0.3 * light * ANALOG_BALANCE[row] * response[row] * 65535.0).round() as u16
        });
        negative((40, 30), DAYLIGHT_5500).encode(move |x: usize, y: usize| samples[x % 2 + y % 2])
    };
    let [red, blue] = [[0.4125, 0.2127, 0.0193], [0.1804, 0.0722, 0.9503]].map(paint);

    let [red_stops, blue_stops] = [&red, &blue].map(|file| stops(file, Look::Silver)[1]);
    assert!((0.2..1.0).contains(&(red_stops - blue_stops)), "{red_stops} and {blue_stops}");

    let [red, blue] = [&red, &blue].map(|file| picture(file, Look::Silver).pixels[15 * 40 + 20][0]);
    assert!(red > blue + 5, "red prints {red} and blue {blue}");
    // Blue stays apart from the black of the paper.
    assert!(blue > 40, "blue prints {blue}");
}

/// Light in one channel alone, as from neon or an LED.
#[test]
fn shows_neon_of_any_colour_in_silver() {
    for channel in 0..3 {
        let neon = |x: usize, y: usize| if x % 2 + y % 2 == channel { 50_000 } else { 0 };
        let file = negative((40, 30), TUNGSTEN_LIGHT).encode(neon);
        let pixel = picture(&file, Look::Silver).pixels[15 * 40 + 20];
        assert!(is_grey(pixel) && pixel[0] > 100, "{pixel:?} in channel {channel}");
    }
}

#[test]
fn glows_around_a_lamp_in_the_colour_of_the_look() {
    let lamp = |x: usize, y: usize| x.abs_diff(700) < 8 && y.abs_diff(200) < 8;
    let light = grey(TUNGSTEN_LIGHT, move |x, y| if lamp(x, y) { 90.0 } else { 0.002 });
    let file = negative((1500, 400), TUNGSTEN_LIGHT).encode(light);
    for look in LOOKS {
        let scan = picture(&file, look);
        // In the lamp, in the middle of its ring, and past the end of it.
        let [core, ring, night] = [700, 715, 800].map(|x| scan.pixels[200 * 1500 + x]);
        assert!(core.iter().all(|&code| code > 240), "{core:?} in {look:?}");
        assert!(night[..3].iter().all(|&code| code < 20), "{night:?} in {look:?}");
        let [red, green, blue] = [0, 1, 2].map(|channel| i32::from(ring[channel]));
        let glows = match look {
            Look::Tungsten => red > 2 * green && red > 2 * blue,
            Look::Midnight => blue > 2 * green && blue > 2 * red,
            Look::Silver => is_grey(ring) && ring[0] > night[0] + 10,
        };
        assert!(glows, "{ring:?} in {look:?}");
    }
}

/// With real crystals. Tungsten has a test of its own.
#[test]
fn develops_the_same_grain_in_other_looks_however_the_frame_is_cut() {
    let file = negative((4000, 60), TUNGSTEN_LIGHT).encode(noise);
    let print = Print::new(&N500T).unwrap();
    for look in [Look::Midnight, Look::Silver] {
        let mut film = Film::open_with_look(&file[..], 0.0, look).unwrap();
        let grain = film.grain(&N500T, 2026).unwrap();
        // The lower right corner of the frame, at once and in parts.
        let area = Area { left: 3950, top: 10, width: 50, height: 50 };
        let mut alone = Developer::new(&grain, 1).unwrap();
        let cut = Cut { area, band_rows: 50, threads: 1 };
        let (picture, _) = scan(&mut film, &cut, &mut alone, &print).unwrap();
        let mut several = Developer::new(&grain, 3).unwrap();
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
    }
}
