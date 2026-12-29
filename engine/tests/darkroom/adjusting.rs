//! Adjusts looks: exposure, white point, glow and the lift of the scan.

use clicada_engine::film::{AS_SHOT, Film, Look};

use crate::Scan;
use crate::contract::{self, Balance, Halo, Latitude, Purity};
use crate::file::*;
use crate::film::*;
use crate::light::*;

fn adjusted(
    file: &[u8],
    stops: f32,
    look: Look,
    (kelvin, glow, lift): (u32, f32, f32),
) -> Film<&[u8]> {
    Film::open_adjusted(file, stops, look, kelvin, glow, lift).unwrap()
}

/// What a grey card prints under `light`, in the middle of the frame.
fn card(light: (f64, [f64; 2]), stops: f32, look: Look, adjustments: (u32, f32, f32)) -> [u8; 3] {
    let file = negative((40, 30), light).encode(grey(light, |_, _| 0.18));
    middle(&print(adjusted(&file, stops, look, adjustments)))
}

fn middle(scan: &Scan) -> [u8; 3] {
    let [red, green, blue, _] = scan.pixels[scan.height / 2 * scan.width + scan.width / 2];
    [red, green, blue]
}

#[test]
fn leaves_a_look_as_it_is_by_default() {
    let file = negative((120, 80), DAYLIGHT_5500).encode(noise);
    for (look, (kelvin, _)) in LOOKS {
        let usual = print(Film::open_with_look(&file[..], 0.5, look).unwrap()).pixels;
        assert!(print(adjusted(&file, 0.5, look, USUAL)).pixels == usual, "{look:?}");
        // Asking for the balance that a look has anyway makes no difference either.
        let same = adjusted(&file, 0.5, look, (kelvin as u32, 1.0, 0.0));
        assert!(print(same).pixels == usual, "{look:?}");
    }
}

#[test]
fn balances_the_film_for_the_light_it_is_told() {
    for light in [LIGHTS[0], TUNGSTEN_LIGHT, LED_4000, DAYLIGHT_5500] {
        let file = negative((40, 30), light).encode(grey(light, |_, _| 0.18));
        let film = adjusted(&file, 0.0, Look::Tungsten, (light.0 as u32, 1.0, 0.0));
        let [red, green, blue] = even_stops(codes(film));
        let apart = (red - green).abs().max((blue - green).abs());
        assert!(apart < 0.03, "{red} {green} {blue} in {} K", light.0);
        // About as bright as under the lamps that the look is made for.
        assert!(green.abs() < 0.4, "{green} stops from grey in {} K", light.0);
    }
}

/// Lights off the black body curve: greenish, as from a fluorescent tube, and pinkish.
const TINTED: [(f64, [f64; 2]); 2] = [(4000.0, [0.38, 0.42]), (4000.0, [0.39, 0.345])];

/// How many stops the red and the blue layer are over the green one.
fn over_green([red, green, blue]: [f64; 3]) -> [f64; 2] {
    [red - green, blue - green]
}

#[test]
fn balances_tinted_light_only_as_shot() {
    for light in TINTED {
        let file = negative((40, 30), light).encode(grey(light, |_, _| 0.18));
        let layers =
            |kelvin| even_stops(codes(adjusted(&file, 0.0, Look::Tungsten, (kelvin, 1.0, 0.0))));
        let apart = |kelvin| {
            let [red, blue] = over_green(layers(kelvin));
            red.abs().max(blue.abs())
        };
        assert!(apart(AS_SHOT) < 0.01, "{} in {light:?}", apart(AS_SHOT));
        // Neither the look nor any colour temperature gets the tint out.
        for kelvin in [0].into_iter().chain((2000..=7500).step_by(500)) {
            assert!(apart(kelvin) > 0.2, "{} at {kelvin} K in {light:?}", apart(kelvin));
        }
        // Matching the exposure keeps green the same in any light that doesn't clip, as every balance
        // weighs the camera's channels alike for it. So 0.01 stops, or 20 codes, is only for rounding.
        // Without the match, green would be about 0.3 stops off in the first light and 0.2 in the
        // second.
        let [usual, as_shot] = [0, AS_SHOT].map(|kelvin| layers(kelvin)[1]);
        assert!((as_shot - usual).abs() < 0.01, "green is {as_shot}, not {usual}, in {light:?}");
    }
}

/// Grey as shot is what grey is in the light of the look: tinted by its filter and by nothing else. Only if
/// that makes it so pure that film can't record it, the limit on purity adds to the tint of a bright one.
#[test]
fn keeps_the_filter_of_a_look_as_shot() {
    for (look, own_light) in LOOKS {
        // How far the layers of tinted cards of this strength lie from those of an untinted one.
        let furthest = |strength: f64| {
            let card = |light| negative((40, 30), light).encode(grey(light, |_, _| strength));
            let expected = over_green(stops(&card(own_light), look));
            let off = TINTED.map(|light| {
                let file = card(light);
                let film = adjusted(&file, 0.0, look, (AS_SHOT, 1.0, 0.0));
                let [red, blue] = over_green(even_stops(codes(film)));
                (red - expected[0]).abs().max((blue - expected[1]).abs())
            });
            off[0].max(off[1])
        };
        let off = furthest(0.18);
        match contract::of(look).purity {
            Purity::Free => assert!(off < 0.05, "{off} stops off in {look:?}"),
            Purity::Limited(stops) => assert!(stops.contains(&off), "{off} stops off in {look:?}"),
        }
        // A stop under the card, no filter makes light that the limit reaches.
        let off = furthest(0.09);
        assert!(off < 0.01, "{off} stops off a stop under grey in {look:?}");
    }
}

/// With one calibration the neutral moves nothing but the balance. The one here is far too green for
/// any lamp, so an estimate of its colour temperature could not make grey of it.
#[test]
fn takes_the_neutral_from_the_file_as_shot() {
    let mut dng = TestDng::sized(40, 30, 30);
    dng.shot.insert(tag::COLOR_MATRIX_1, decimals(&TUNGSTEN.color));
    dng.shot.insert(tag::CAMERA_CALIBRATION_1, decimals(&diagonal(TUNGSTEN.response)));
    dng.shot.insert(tag::ANALOG_BALANCE, decimals(&ANALOG_BALANCE));
    dng.mosaic.insert(tag::WHITE_LEVEL, longs(&[65535]));
    let recorded: [f64; 3] = [0.5, 1.0, 0.625];
    let encode = |dng: &TestDng| {
        dng.encode(|x, y| (0.18 * recorded[x % 2 + y % 2] * 65535.0).round() as u16)
    };
    let layers = |dng: &TestDng, kelvin| {
        let file = encode(dng);
        over_green(even_stops(codes(adjusted(&file, 0.0, Look::Tungsten, (kelvin, 1.0, 0.0)))))
    };
    let [usual, manual] = [0, 5500].map(|kelvin| layers(&dng, kelvin));
    let as_shot = layers(&dng, AS_SHOT);
    assert!(as_shot.iter().all(|stops| stops.abs() < 0.01), "{as_shot:?}");

    // The same samples, but the camera took a redder light for white.
    dng.shot.insert(tag::AS_SHOT_NEUTRAL, rationals(&[[1, 1], [1, 1], [5, 8]]));
    assert_eq!([0, 5500].map(|kelvin| layers(&dng, kelvin)), [usual, manual]);
    let [red, _] = layers(&dng, AS_SHOT);
    assert!(red < -0.5, "red is {red} stops over green");

    // White that one channel hardly saw. Only film balanced for it has to refuse.
    dng.shot.insert(tag::AS_SHOT_NEUTRAL, rationals(&[[1, 1], [1, 1], [1, 10_000]]));
    let file = encode(&dng);
    let open = |kelvin| Film::open_adjusted(&file[..], 0.0, Look::Tungsten, kelvin, 1.0, 0.0);
    assert!(open(0).is_ok() && open(5500).is_ok());
    let refusal = open(AS_SHOT).err().unwrap().to_string();
    assert!(refusal.contains("AsShotNeutral"), "{refusal}");
}

/// The balance says nothing about light whose colour is lost, and must not dim it.
#[test]
fn keeps_a_blown_window_white_in_any_balance() {
    for (look, light) in LOOKS {
        let file = negative((40, 30), light).encode(|_, _| u16::MAX);
        let window = |kelvin| middle(&print(adjusted(&file, 0.0, look, (kelvin, 1.0, 0.0))));
        let usual = window(0);
        for kelvin in [AS_SHOT, 2000, 2700, 3200, 4000, 5500, 7500] {
            let other = window(kelvin);
            let same = other.iter().zip(usual).all(|(other, usual)| other.abs_diff(usual) <= 1);
            assert!(same, "{other:?} instead of {usual:?} at {kelvin} K in {look:?}");
        }
    }
}

/// Much further down, blue is as good as white and cannot get ahead of red any more.
#[test]
fn turns_a_photo_warmer_with_the_balance() {
    // A stop under the card, as the limit on purity would blur what follows in Redscale.
    let file = negative((40, 30), LED_4000).encode(grey(LED_4000, |_, _| 0.09));
    for look in Look::ALL {
        let kelvins = [2700, 3200, 4000, 5500, 7500];
        let cards = kelvins.map(|kelvin| card(LED_4000, 0.0, look, (kelvin, 1.0, 0.0)));
        if look.is_black_and_white() {
            assert!(cards.iter().all(|[red, green, blue]| red == green && green == blue));
            continue;
        }
        let warmth = cards.map(|[red, _, blue]| i32::from(red) - i32::from(blue));
        let least = match contract::of(look).balance {
            Balance::OnPrint => 11,
            Balance::OnNegative(gain) => {
                let warmer = warmth[4] - warmth[0];
                assert!(gain.contains(&warmer), "{warmth:?} in {look:?}");
                let clear = warmth.windows(2).all(|pair| pair[1] > pair[0] + 10);
                assert!(!clear, "{warmth:?} shows clearly in {look:?}");
                0
            }
        };
        let warmer = warmth.windows(2).all(|pair| pair[1] >= pair[0] + least);
        assert!(warmer, "{warmth:?} in {look:?}");
        // Whatever the print makes of it, red gains on blue in the negative.
        let warmth = kelvins.map(|kelvin| {
            let film = adjusted(&file, 0.0, look, (kelvin, 1.0, 0.0));
            let [red, _, blue] = even_stops(codes(film));
            red - blue
        });
        let warmer = warmth.windows(2).all(|pair| pair[1] > pair[0] + 0.2);
        assert!(warmer, "{warmth:?} on the negative in {look:?}");
    }
}

#[test]
fn glows_as_strongly_as_it_is_told() {
    let lamp = |x: usize, y: usize| x.abs_diff(700) < 8 && y.abs_diff(200) < 8;
    let light = grey(TUNGSTEN_LIGHT, move |x, y| if lamp(x, y) { 90.0 } else { 0.002 });
    let file = negative((1500, 400), TUNGSTEN_LIGHT).encode(light);
    for look in Look::ALL {
        let [none, once, twice] =
            [0.0, 1.0, 2.0].map(|glow| print(adjusted(&file, 0.0, look, (0, glow, 0.0))));
        let at = |scan: &Scan, x: usize| scan.pixels[200 * 1500 + x];
        // From just outside the lamp, without a glow it is as dark as anywhere.
        let night = at(&none, 1400);
        assert!((712..900).all(|x| at(&none, x) == night), "a glow is left in {look:?}");
        let brightest = |scan: &Scan, x: usize| *at(scan, x)[..3].iter().max().unwrap();
        let ring = [&none, &once, &twice].map(|scan| brightest(scan, 715));
        let grows = ring.windows(2).all(|ring| ring[1] > ring[0] + 4);
        let contract = contract::of(look);
        if let Halo::OnNegative(_) = contract.halo {
            // Next to nothing at its usual strength, and at twice that no more than a dark stain.
            let swallowed = ring[1] <= ring[0] + 4 && ring[2] <= ring[0] + 12;
            assert!(swallowed, "{ring:?} shows in the print of {look:?}");
            let layers =
                [0.0, 1.0, 2.0].map(|glow| codes(adjusted(&file, 0.0, look, (0, glow, 0.0))));
            for layer in 0..3 {
                let ring = layers.each_ref().map(|layers| layers[layer][200 * 1500 + 715]);
                let grows = ring.windows(2).all(|ring| ring[1] > ring[0] + 1024);
                assert!(grows, "{ring:?} in codes of 1/2048 stop in {look:?}");
            }
        } else {
            assert!(grows, "{ring:?} in {look:?}");
        }
        for scan in [&none, &once, &twice] {
            // What glows is missing here, so a little less will do.
            let core = at(scan, 700);
            let bright =
                contract.lamp.iter().zip(core).all(|(lamp, code)| code >= lamp.start() - 5);
            assert!(bright, "the lamp faded to {core:?} in {look:?}");
        }
        // Past the end of the ring there is mist, but only in Night City and Instant.
        let veil = at(&twice, 752);
        match look {
            Look::NightCity => assert!(veil[0] > night[0] + 3, "{veil:?} on {night:?}"),
            // Its pale black hides most of the mist, so look for that on the negative.
            Look::Instant => {
                for layer in codes(adjusted(&file, 0.0, look, (0, 2.0, 0.0))) {
                    let [veil, night] = [752, 1400].map(|x| layer[200 * 1500 + x]);
                    assert!(veil > night + 1024, "{veil} on {night}, in codes of 1/2048 stop");
                }
            }
            _ => {
                let dark = veil.iter().zip(night).all(|(veil, night)| veil.abs_diff(night) <= 1);
                assert!(dark, "{veil:?} on {night:?} in {look:?}");
            }
        }
    }
}

#[test]
fn lifts_the_scan_and_not_the_negative() {
    let file = negative((120, 80), TUNGSTEN_LIGHT).encode(noise);
    let black = negative((40, 30), TUNGSTEN_LIGHT).encode(|_, _| 0);
    for (look, light) in LOOKS {
        let negative = |stops, lift| codes(adjusted(&file, stops, look, (0, 1.0, lift)));
        assert!(negative(0.0, 2.0) == negative(0.0, 0.0), "the lift exposed {look:?}");
        assert!(negative(1.0, 0.0) != negative(0.0, 0.0), "a stop did not expose {look:?}");

        let lifts = [-2.0, -1.0, 0.0, 1.0, 2.0];
        let cards = lifts.map(|lift| card(light, 0.0, look, (0, 1.0, lift)));
        let gained = contract::of(look).lift;
        for pair in cards.windows(2) {
            let mut channels = gained.iter().zip(pair[0].into_iter().zip(pair[1]));
            let brighter = channels.all(|(gained, (dark, light))| gained.contains(&(light - dark)));
            assert!(brighter, "{cards:?} in {look:?}");
        }
        let blacks = lifts.map(|lift| middle(&print(adjusted(&black, 0.0, look, (0, 1.0, lift)))));
        assert!(blacks.iter().all(|black| *black == blacks[0]), "{blacks:?} in {look:?}");
        if look.is_black_and_white() {
            let grey = |[red, green, blue]: &[u8; 3]| red == green && green == blue;
            assert!(cards.iter().all(grey), "{cards:?}");
        }
    }
}

/// A thin negative, scanned brighter to make up for it.
#[test]
fn makes_up_for_less_light_with_a_brighter_scan() {
    for (look, light) in LOOKS {
        let green = |stops, lift| i32::from(card(light, stops, look, (0, 1.0, lift))[1]);
        let (usual, under, made_up) = (green(0.0, 0.0), green(-1.0, 0.0), green(-1.0, 1.0));
        assert!(under < usual - 25, "{under} instead of {usual} in {look:?}");
        assert!(made_up > under + 10, "{made_up} after {under} in {look:?}");
        let short = match contract::of(look).latitude {
            Latitude::Negative => -24..=24,
            Latitude::Narrow { short, .. } => short,
        };
        assert!(short.contains(&(usual - made_up)), "{made_up} instead of {usual} in {look:?}");
    }
}

#[test]
fn refuses_adjustments_out_of_range() {
    let file = negative((8, 8), TUNGSTEN_LIGHT).encode(noise);
    let open = |(kelvin, glow, lift)| {
        Film::open_adjusted(&file[..], 0.0, Look::NightCity, kelvin, glow, lift)
    };
    for edge in [(2000, 0.0, -2.0), (7500, 2.0, 2.0), (0, -0.0, -0.0), (AS_SHOT, 1.0, 0.0)] {
        assert!(open(edge).is_ok(), "{edge:?}");
    }
    for (adjustments, reason) in [
        ((2, 1.0, 0.0), "from 2000 K to 7500 K"),
        ((1999, 1.0, 0.0), "from 2000 K to 7500 K"),
        ((7501, 1.0, 0.0), "from 2000 K to 7500 K"),
        ((u32::MAX, 1.0, 0.0), "from 2000 K to 7500 K"),
        ((0, -0.01, 0.0), "at most 2 times"),
        ((0, 2.01, 0.0), "at most 2 times"),
        ((0, f32::NAN, 0.0), "at most 2 times"),
        ((0, 1.0, -2.01), "at most 2 stops"),
        ((0, 1.0, 2.01), "at most 2 stops"),
        ((0, 1.0, f32::NAN), "at most 2 stops"),
        ((0, 1.0, f32::INFINITY), "at most 2 stops"),
    ] {
        let refusal = open(adjustments).err().unwrap().to_string();
        assert!(refusal.contains(reason), "{adjustments:?}: {refusal}");
    }
}
