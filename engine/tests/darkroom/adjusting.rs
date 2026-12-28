//! Adjusts looks: exposure, white point, glow and the lift of the scan.

use clicada_engine::film::{Film, Look};

use crate::Scan;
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

/// The balance says nothing about light whose colour is lost, and must not dim it.
#[test]
fn keeps_a_blown_window_white_in_any_balance() {
    for (look, light) in LOOKS {
        let file = negative((40, 30), light).encode(|_, _| u16::MAX);
        let window = |kelvin| middle(&print(adjusted(&file, 0.0, look, (kelvin, 1.0, 0.0))));
        let usual = window(0);
        for kelvin in [2000, 2700, 3200, 4000, 5500, 7500] {
            let other = window(kelvin);
            let same = other.iter().zip(usual).all(|(other, usual)| other.abs_diff(usual) <= 1);
            assert!(same, "{other:?} instead of {usual:?} at {kelvin} K in {look:?}");
        }
    }
}

/// Much further down, blue is as good as white and cannot get ahead of red any more.
#[test]
fn turns_a_photo_warmer_with_the_balance() {
    for look in Look::ALL {
        let mut last: Option<i32> = None;
        for kelvin in [2700, 3200, 4000, 5500, 7500] {
            let [red, green, blue] = card(LED_4000, 0.0, look, (kelvin, 1.0, 0.0));
            if look.is_black_and_white() {
                assert!(red == green && green == blue, "{red} {green} {blue} at {kelvin} K");
                continue;
            }
            let warmth = i32::from(red) - i32::from(blue);
            let warmer = last.is_none_or(|last| warmth > last + 10);
            assert!(warmer, "{warmth} after {last:?} at {kelvin} K in {look:?}");
            last = Some(warmth);
        }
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
        assert!(ring.windows(2).all(|ring| ring[1] > ring[0] + 4), "{ring:?} in {look:?}");
        // No lamp can be whiter than the paper, and that of Instant is cream.
        let white = if look == Look::Instant { 225 } else { 235 };
        for scan in [&none, &once, &twice] {
            assert!(at(scan, 700).iter().all(|&code| code > white), "the lamp faded in {look:?}");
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
        let brighter = |pair: &[[u8; 3]]| (0..3).all(|at| pair[1][at] >= pair[0][at] + 10);
        assert!(cards.windows(2).all(brighter), "{cards:?} in {look:?}");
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
        assert!((made_up - usual).abs() < 25, "{made_up} instead of {usual} in {look:?}");
    }
}

#[test]
fn refuses_adjustments_out_of_range() {
    let file = negative((8, 8), TUNGSTEN_LIGHT).encode(noise);
    let open = |(kelvin, glow, lift)| {
        Film::open_adjusted(&file[..], 0.0, Look::NightCity, kelvin, glow, lift)
    };
    for edge in [(2000, 0.0, -2.0), (7500, 2.0, 2.0), (0, -0.0, -0.0)] {
        assert!(open(edge).is_ok(), "{edge:?}");
    }
    for (adjustments, reason) in [
        ((1, 1.0, 0.0), "from 2000 K to 7500 K"),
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
