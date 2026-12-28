//! Develops the same negatives in every look.

use std::array;

use clicada_engine::dng::Area;
use clicada_engine::film::{Average, Cut, Film, Look, Print};
use clicada_engine::grain::Developer;
use clicada_engine::neutral::Pixel;
use clicada_engine::stock::N500T;

use crate::Scan;
use crate::film::*;
use crate::light::*;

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
    let looks = Look::ALL.map(|look| picture(&file, look).pixels);
    assert!(usual == looks[0]);
    for (at, look) in looks.iter().enumerate() {
        assert!(!looks[..at].contains(look), "{:?} is like another look", Look::ALL[at]);
    }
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
fn prints_black_and_white_without_any_colour() {
    let file = negative((4000, 40), DAYLIGHT_5500).encode(noise);
    let print = Print::new(&N500T).unwrap();
    let mut average = Average::new(&N500T).unwrap();
    let looks: Vec<_> = Look::ALL.into_iter().filter(|look| look.is_black_and_white()).collect();
    assert_eq!(looks, [Look::Silver, Look::BlackSun, Look::Ortho]);
    for look in looks {
        let mut film = Film::open_with_look(&file[..], 0.0, look).unwrap();
        let grain = film.grain(&N500T, 2026).unwrap();
        let area = Area { left: 1000, top: 5, width: 60, height: 30 };
        let cut = Cut { area, band_rows: 16, threads: 2 };
        let (smooth, _) = scan(&mut film, &cut, &mut average, &print).unwrap();
        let mut crystals = Developer::new(&grain, 2).unwrap();
        let (grainy, _) = scan(&mut film, &cut, &mut crystals, &print).unwrap();
        assert!(smooth.pixels != grainy.pixels, "{look:?} has no grain");
        for scan in [smooth, grainy] {
            assert!(scan.pixels.iter().all(|&pixel| is_grey(pixel)), "{look:?} has a colour");
            let tones = scan.pixels.iter().map(|pixel| pixel[0]);
            let (darkest, brightest) = (tones.clone().min().unwrap(), tones.max().unwrap());
            assert!(brightest - darkest > 100, "only {darkest} to {brightest} in {look:?}");
        }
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
    for look in Look::ALL {
        let scan = picture(&file, look);
        // In the lamp, in the middle of its ring, and past the end of it.
        let [core, ring, night] = [700, 715, 800].map(|x| scan.pixels[200 * 1500 + x]);
        // No lamp can be whiter than the paper, and that of Instant is cream.
        let white = if look == Look::Instant { 230 } else { 240 };
        assert!(core.iter().all(|&code| code > white), "{core:?} in {look:?}");
        // The black of the papers: a dark indigo in Night City, and a pale grey in Instant.
        let limits = match look {
            Look::NightCity => [18, 23, 40],
            Look::Daylight => [13, 13, 15],
            Look::Tungsten | Look::Midnight | Look::Silver | Look::Ortho => [20; 3],
            Look::Ochre => [22, 22, 18],
            Look::ThreeStrip | Look::BleachBypass | Look::BlackSun => [10; 3],
            Look::Portrait => [26; 3],
            Look::Lagoon => [14, 30, 32],
            Look::Instant => [42, 45, 47],
            Look::Super16 => [22, 25, 25],
            Look::Overcast | Look::TwoStrip => [10; 3],
            Look::Afternoon => [9; 3],
            Look::Matinee => [20, 29, 21],
        };
        let dark = night.iter().zip(limits).all(|(&code, limit)| code < limit);
        assert!(dark, "{night:?} in {look:?}");
        let [red, green, blue] = [0, 1, 2].map(|channel| i32::from(ring[channel]));
        let glows = match look {
            Look::Tungsten => red > 2 * green && red > 2 * blue,
            Look::Midnight => blue > 2 * green && blue > 2 * red,
            Look::Silver => is_grey(ring) && ring[0] > night[0] + 10,
            // Weaker by lamplight, as this film is made for the day.
            Look::Ortho => is_grey(ring) && ring[0] > night[0] + 6,
            // Amber: far more green than in the red ring of Tungsten.
            Look::NightCity => red > green + 40 && green > i32::from(night[1]) + 25 && green > blue,
            // Warm, and weaker than at night.
            Look::Daylight => {
                (20..40).contains(&(red - i32::from(night[0]))) && red > green && green > blue
            }
            // White, and stronger than in Silver.
            Look::BlackSun => is_grey(ring) && ring[0] > night[0] + 20,
            // The most in red and the least in blue, on top of whatever tint the dark has.
            Look::Ochre
            | Look::ThreeStrip
            | Look::Portrait
            | Look::BleachBypass
            | Look::Lagoon
            | Look::Instant
            | Look::Super16
            | Look::Overcast
            | Look::Afternoon
            | Look::Matinee
            | Look::TwoStrip => {
                let [red, green, blue] =
                    [0, 1, 2].map(|channel| i32::from(ring[channel]) - i32::from(night[channel]));
                red > green && green >= blue && red > 5
            }
        };
        assert!(glows, "{ring:?} in {look:?}");
    }
}

/// Whether each channel is at least so much brighter than the one after it.
fn falls([first, second, third]: [u8; 3], [more, much_more]: [u8; 2]) -> bool {
    first >= second.saturating_add(more) && second >= third.saturating_add(much_more)
}

const PINK: [f64; 2] = [0.42, 0.245];
const BLUE: [f64; 2] = [0.168, 0.111];
const MOONLIGHT: [f64; 2] = [0.31, 0.32];
const LAMPLIGHT_2700: [f64; 2] = [0.4599, 0.4106];

/// A street under white LEDs and a moonlit sky, with a pavement as bright as a grey card, a pink and
/// a blue sign, a lit window and a lamp that clips.
fn street() -> Vec<u8> {
    let white = LED_4000.1;
    let [wall, sky, pavement, pink, blue, window, lamp] = [
        (white, 0.18 / 16.0),
        (MOONLIGHT, 0.18 / 8.0),
        (white, 0.18),
        (PINK, 0.12),
        (BLUE, 0.06),
        (LAMPLIGHT_2700, 0.25),
        (LAMPLIGHT_2700, 40.0),
    ]
    .map(|(color, strength)| colored(LED_4000, color, strength));
    negative((900, 600), LED_4000).encode(move |x, y| {
        let near = |at: usize, reach| x.abs_diff(at) < reach && y.abs_diff(300) < reach;
        let light = if y < 150 {
            sky
        } else if y >= 450 {
            pavement
        } else if near(130, 30) {
            pink
        } else if near(250, 30) {
            blue
        } else if near(670, 30) {
            window
        } else if near(450, 6) {
            lamp
        } else {
            wall
        };
        (light[x % 2 + y % 2] * 65535.0).round() as u16
    })
}

/// The look's signature, and that it is not one tint over everything.
#[test]
fn paints_a_street_in_the_colours_of_night_city() {
    let file = street();
    let at = |scan: &Scan, x: usize, y: usize| {
        let [red, green, blue, _] = scan.pixels[y * 900 + x];
        [red, green, blue]
    };
    let city = picture(&file, Look::NightCity);

    let [red, green, blue] = at(&city, 450, 60);
    assert!(falls([blue, green, red], [25, 5]), "the sky is {red} {green} {blue}");
    let [red, green, blue] = at(&city, 300, 420);
    assert!(blue > red + 12 && blue > green + 8, "the wall is {red} {green} {blue}");
    assert!((28..50).contains(&blue) && red < 28, "the wall is {red} {green} {blue}");

    // Grey stays grey, and as bright as it was exposed.
    let pavement = at(&city, 450, 560);
    assert!(pavement.iter().all(|code| (112..=124).contains(code)), "{pavement:?}");

    // Pink stays on the red side of purple, and blue does not wash out to lavender.
    let [pink, blue] = [130, 250].map(|x| at(&city, x, 300));
    assert!(pink[0] > pink[2] && pink[2] > pink[1] + 90, "the pink sign is {pink:?}");
    assert!(blue[2] > 180 && blue[0].max(blue[1]) < 90, "the blue sign is {blue:?}");
    let tungsten = picture(&file, Look::Tungsten);
    let [plain_pink, plain_blue] = [130, 250].map(|x| at(&tungsten, x, 300));
    assert!(plain_pink[2] > plain_pink[0] && plain_blue[0] > blue[0] + 25);

    let window = at(&city, 670, 300);
    assert!(falls(window, [25, 40]), "the window is {window:?}");
    let core = at(&city, 450, 300);
    assert!(core.iter().all(|&code| code > 228), "the lamp is {core:?}");
    // Between its edge and the wall.
    let glow = at(&city, 459, 300);
    assert!(falls(glow, [25, 5]) && glow[0] > 80, "the lamp glows {glow:?}");
}

/// Grey under the light that a look is made for, from nine stops under a grey card until every
/// channel has clipped.
#[test]
fn keeps_shadows_and_highlights_apart_in_the_new_looks() {
    const STOP: usize = 70;
    const WIDTH: usize = 14 * STOP;
    let ramp = |x: usize, _| 0.18 * (x as f64 / STOP as f64 - 9.0).exp2();
    // Tungsten, Midnight and Silver have tests of their own.
    for (look, light) in LOOKS.into_iter().skip(3) {
        let file = negative((WIDTH, 12), light).encode(grey(light, ramp));
        let scan = picture(&file, look);
        let row = &scan.pixels[6 * WIDTH..7 * WIDTH];
        // A step of a sample can move the darkest codes by one.
        let rises = row.windows(2).all(|pair| (0..3).all(|at| pair[1][at] + 1 >= pair[0][at]));
        assert!(rises, "{look:?} gets darker as light gets stronger");

        let at = |stops: i32| row[((stops + 9) * STOP as i32) as usize];
        for stops in -4..2 {
            let (here, next) = (at(stops), at(stops + 1));
            let apart = (0..3).all(|channel| next[channel] >= here[channel] + 5);
            assert!(apart, "{here:?} and {next:?} at {stops} in {look:?}");
        }
        // A blown window stays short of white, and never turns cold.
        let ([_, green, blue, _], blown) = (row[0], row[WIDTH - 1]);
        assert!(blown[..3].iter().all(|code| (195..250).contains(code)), "{blown:?} in {look:?}");
        assert!(blown[0] >= blown[2], "{blown:?} in {look:?}");
        if matches!(look, Look::NightCity | Look::Daylight) {
            // The toe of the night is lifted, but not to a fog. That of the day is clean.
            let toe = if look == Look::Daylight { 8..=13 } else { 16..=24 };
            assert!(toe.contains(&green) && blue < 45, "{:?} in {look:?}", row[0]);
            // Highlights end close to neutral.
            assert!(blown[0] - blown[2] < 25, "{blown:?} in {look:?}");
        }
    }
}

/// Plain colours by day, for everyday photos.
#[test]
fn develops_daylight_in_natural_colours() {
    let develop = |color, strength, look| {
        let light = colored(DAYLIGHT_5500, color, strength);
        let sample = move |x: usize, y: usize| (light[x % 2 + y % 2] * 65535.0).round() as u16;
        let file = negative((40, 30), DAYLIGHT_5500).encode(sample);
        let [red, green, blue, _] = picture(&file, look).pixels[15 * 40 + 20];
        [red, green, blue]
    };
    let day = |color, strength| develop(color, strength, Look::Daylight);

    let card = day(DAYLIGHT_5500.1, 0.18);
    assert!(card.iter().all(|code| (108..=126).contains(code)), "a grey card is {card:?}");
    assert!(card[0] >= card[1] && card[1] >= card[2], "a grey card is {card:?}");
    let [red, green, blue] = day([0.255, 0.265], 0.36);
    assert!(falls([blue, green, red], [15, 15]), "the sky is {red} {green} {blue}");
    let [red, green, blue] = day([0.35, 0.44], 0.09);
    assert!(falls([green, red, blue], [20, 10]), "grass is {red} {green} {blue}");
    let skin = day([0.39, 0.36], 0.3);
    assert!(falls(skin, [20, 10]) && skin[0] < 200, "skin is {skin:?}");

    // Shadows are a little more open than on the night film, in spite of the deeper black, and as neutral as they can be.
    let shade = day(DAYLIGHT_5500.1, 0.18 / 8.0);
    let night = develop(DAYLIGHT_5500.1, 0.18 / 8.0, Look::Tungsten);
    assert!(shade[1] > night[1] + 2, "shade is {shade:?} and was {night:?}");
    assert!(shade.iter().max().unwrap() - shade.iter().min().unwrap() < 10, "{shade:?}");
}

/// With real crystals. Tungsten has a test of its own.
#[test]
fn develops_the_same_grain_in_other_looks_however_the_frame_is_cut() {
    let file = negative((4000, 60), TUNGSTEN_LIGHT).encode(noise);
    let print = Print::new(&N500T).unwrap();
    for look in Look::ALL.into_iter().filter(|&look| look != Look::Tungsten) {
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
