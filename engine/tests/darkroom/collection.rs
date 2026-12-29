//! The character of the looks in the film collection.
//!
//! Every look photographs the same surfaces by day, balanced for that day and without a glow, so
//! only its layers and its print can tell it apart. Most of what is asked of a look is a comparison
//! with [`Look::Daylight`], the plain film for the same light.
//!
//! The limits lie well inside what the looks print today, so that they can still be tuned. They
//! come from what a look is meant to be, and none pins a colour.

use std::{array, result};

use clicada_engine::dng::Area;
use clicada_engine::film::{Cut, Develop, Film, Latent, Look, Print};
use clicada_engine::grain::Developer;
use clicada_engine::stock::N500T;

use crate::contract::{self, Contract, Halo, NEGATIVE};
use crate::film::*;
use crate::light::*;

/// The colour of a surface as CIE 1931 x and y, and how bright it is next to white.
type Surface = ([f64; 2], f64);

const SKY: Surface = ([0.255, 0.265], 0.18);
const FOLIAGE: Surface = ([0.35, 0.44], 0.18);
const SAND: Surface = ([0.38, 0.375], 0.4);
const RED: Surface = ([0.5, 0.33], 0.12);
const GREEN: Surface = ([0.31, 0.5], 0.15);
const BLUE: Surface = ([0.2, 0.18], 0.1);
/// From fair to deep.
const SKIN: [Surface; 3] = [([0.38, 0.355], 0.45), ([0.39, 0.36], 0.3), ([0.41, 0.37], 0.08)];
const NO_LIGHT: Surface = (DAYLIGHT_5500.1, 0.0);

/// A grey surface so many stops brighter than a grey card.
fn grey_at(stops: f64) -> Surface {
    (DAYLIGHT_5500.1, 0.18 * stops.exp2())
}

/// A photo by day, balanced for that and without a glow.
fn by_day(file: &[u8], stops: f32, look: Look) -> Film<&[u8]> {
    Film::open_adjusted(file, stops, look, DAYLIGHT_5500.0 as u32, 0.0, 0.0).unwrap()
}

/// What a look prints of surfaces side by side, each wide enough for a middle of its own colour.
fn photograph<const N: usize>(look: Look, surfaces: [Surface; N]) -> [[u8; 3]; N] {
    const SIDE: usize = 24;
    let light = surfaces.map(|(color, strength)| colored(DAYLIGHT_5500, color, strength));
    let sample = |x: usize, y: usize| (light[x / SIDE][x % 2 + y % 2] * 65535.0).round() as u16;
    let file = negative((N * SIDE, SIDE), DAYLIGHT_5500).encode(sample);
    let scan = print(by_day(&file, 0.0, look));
    array::from_fn(|at| {
        let [red, green, blue, _] = scan.pixels[SIDE / 2 * scan.width + at * SIDE + SIDE / 2];
        [red, green, blue]
    })
}

/// The same in CIE L*a*b*, where equal distances look about equally far apart.
fn measure<const N: usize>(look: Look, surfaces: [Surface; N]) -> [Lab; N] {
    photograph(look, surfaces).map(Lab::of)
}

#[derive(Clone, Copy, Debug)]
struct Lab {
    lightness: f64,
    /// From green to red.
    a: f64,
    /// From blue to yellow.
    b: f64,
}

impl Lab {
    fn of(srgb: [u8; 3]) -> Self {
        let [red, green, blue] = srgb.map(|code| {
            let code = f64::from(code) / 255.0;
            if code <= 0.04045 { code / 12.92 } else { ((code + 0.055) / 1.055).powf(2.4) }
        });
        let x = 0.4124564 * red + 0.3575761 * green + 0.1804375 * blue;
        let y = 0.2126729 * red + 0.7151522 * green + 0.0721750 * blue;
        let z = 0.0193339 * red + 0.1191920 * green + 0.9503041 * blue;
        let [x, y, z] = [x / 0.95047, y, z / 1.08883].map(|share| {
            if share > 216.0 / 24389.0 {
                share.cbrt()
            } else {
                (24389.0 / 27.0 * share + 16.0) / 116.0
            }
        });
        Self { lightness: 116.0 * y - 16.0, a: 500.0 * (x - y), b: 200.0 * (y - z) }
    }

    /// How far it is from grey.
    fn chroma(self) -> f64 {
        self.a.hypot(self.b)
    }

    /// In degrees: red is near 30, yellow near 90, green near 140 and blue near 290.
    fn hue(self) -> f64 {
        self.b.atan2(self.a).to_degrees().rem_euclid(360.0)
    }

    /// How differently coloured two surfaces are, however bright.
    fn colour_apart(self, other: Self) -> f64 {
        (self.a - other.a).hypot(self.b - other.b)
    }
}

#[test]
fn keeps_every_look_in_its_place() {
    assert_eq!(LOOKS.map(|(look, _)| look), Look::ALL);
}

/// A card under its own light, through the filter and all that follows. Prints of a grey negative can't tell
/// what the filter does.
#[test]
fn prints_a_grey_card_with_the_cast_of_the_look() {
    for (look, light) in LOOKS {
        let file = negative((40, 30), light).encode(grey(light, |_, _| 0.18));
        let scan = print(Film::open_with_look(&file[..], 0.0, look).unwrap());
        let [red, green, blue, _] = scan.pixels[15 * 40 + 20];
        let card = [red, green, blue];
        let promised = contract::of(look).card;
        let kept = promised.iter().zip(card).all(|(promised, code)| promised.contains(&code));
        assert!(kept, "a grey card is {card:?} in {look:?}");
    }
}

/// What the looks up to [`Look::TwoStrip`] have promised since they were released: a grey card within two codes
/// of these, a black below these, and the colour of the glow. It says so again on purpose, as a contract that
/// is only held against itself could be relaxed along with its look.
#[rustfmt::skip]
const FIRST_LOOKS: [(Look, [u8; 3], [u8; 3], Halo); 18] = [
    (Look::Tungsten, [118, 118, 118], [20, 20, 20], Halo::Red),
    (Look::Midnight, [83, 110, 141], [20, 20, 20], Halo::Blue),
    (Look::Silver, [118, 118, 118], [20, 20, 20], Halo::White(10)),
    (Look::NightCity, [118, 118, 118], [18, 23, 40], Halo::Amber),
    (Look::Daylight, [122, 118, 112], [13, 13, 15], Halo::Soft),
    (Look::Ochre, [126, 118, 100], [22, 22, 18], Halo::Warm),
    (Look::ThreeStrip, [118, 118, 117], [10, 10, 10], Halo::Warm),
    (Look::Portrait, [121, 118, 114], [26, 26, 26], Halo::Warm),
    (Look::BleachBypass, [118, 118, 118], [10, 10, 10], Halo::Warm),
    (Look::Lagoon, [121, 117, 116], [14, 30, 32], Halo::Warm),
    (Look::Instant, [119, 118, 114], [42, 45, 47], Halo::Warm),
    (Look::Super16, [118, 118, 115], [22, 25, 25], Halo::Warm),
    (Look::BlackSun, [118, 118, 118], [10, 10, 10], Halo::White(20)),
    (Look::Ortho, [118, 118, 118], [20, 20, 20], Halo::White(6)),
    (Look::Overcast, [118, 118, 116], [10, 10, 10], Halo::Warm),
    (Look::Afternoon, [127, 118, 108], [9, 9, 9], Halo::Warm),
    (Look::Matinee, [117, 119, 115], [20, 29, 21], Halo::Warm),
    (Look::TwoStrip, [117, 118, 117], [10, 10, 10], Halo::Warm),
];

/// None of the first looks gets a new exemption because a later one needs it.
#[test]
fn holds_the_first_looks_to_all_that_a_negative_does() {
    assert_eq!(FIRST_LOOKS.map(|(look, ..)| look), Look::ALL[..18]);
    for (look, card, black, halo) in FIRST_LOOKS {
        let promised = Contract {
            card: card.map(|code| code - 2..=code + 2),
            black: black.map(|limit| 0..=limit - 1),
            halo,
            // The paper of Instant is cream.
            lamp: if look == Look::Instant {
                [231..=255, 231..=255, 231..=255]
            } else {
                NEGATIVE.lamp
            },
            ..NEGATIVE
        };
        assert_eq!(contract::of(look), promised, "{look:?}");
    }
}

/// Sand turns golden and sunlit stone warm, while cool colours are muted.
#[test]
fn prints_ochre_with_golden_sand_and_muted_skies() {
    let surfaces = [SAND, SKY, BLUE, grey_at(1.5)];
    let [sand, sky, blue, stone] = measure(Look::Ochre, surfaces);
    let [plain_sand, plain_sky, plain_blue, plain_stone] = measure(Look::Daylight, surfaces);
    assert!(sky.chroma() < 0.8 * plain_sky.chroma(), "{sky:?} after {plain_sky:?}");
    assert!(blue.chroma() < 0.9 * plain_blue.chroma(), "{blue:?} after {plain_blue:?}");
    assert!(sand.chroma() > 1.2 * plain_sand.chroma(), "{sand:?} after {plain_sand:?}");
    // Between orange and yellow.
    assert!((65.0..95.0).contains(&sand.hue()), "{sand:?} at {}", sand.hue());
    assert!(stone.b > plain_stone.b + 4.0, "{stone:?} after {plain_stone:?}");
}

/// Richer primaries that also lie further from each other. Grey does not take part.
#[test]
fn prints_three_strip_with_rich_primaries_far_apart() {
    let surfaces = [RED, GREEN, BLUE, grey_at(0.0), NO_LIGHT];
    let rich = measure(Look::ThreeStrip, surfaces);
    let plain = measure(Look::Daylight, surfaces);
    for at in 0..3 {
        let (rich_one, plain_one) = (rich[at], plain[at]);
        assert!(rich_one.chroma() > 1.15 * plain_one.chroma(), "{rich_one:?} after {plain_one:?}");
        let apart = |print: &[Lab; 5]| print[at].colour_apart(print[(at + 1) % 3]);
        let (rich, plain) = (apart(&rich), apart(&plain));
        assert!(rich > 1.15 * plain, "{rich} apart instead of {plain}, from primary {at} on");
    }
    assert!(rich[3].chroma() < 4.0, "a grey card is {:?}", rich[3]);
    assert!(rich[4].lightness < plain[4].lightness, "{:?} is no dense black", rich[4]);
}

#[test]
fn prints_portrait_with_warm_skin_and_gentle_highlights() {
    let surfaces = [SKIN[0], SKIN[1], SKIN[2], RED, grey_at(0.0), grey_at(1.0), grey_at(2.0)];
    let codes = photograph(Look::Portrait, surfaces);
    let print @ [fair, medium, deep, red, card, ..] = codes.map(Lab::of);
    for (skin, [red, green, blue]) in [fair, medium, deep].into_iter().zip(codes) {
        assert!(red > green && green > blue, "skin is {red} {green} {blue}");
        // Neither pink nor yellow.
        assert!((40.0..70.0).contains(&skin.hue()), "{skin:?} at {}", skin.hue());
        assert!(skin.chroma() > card.chroma() + 5.0, "{skin:?} is as grey as {card:?}");
    }
    assert!(fair.lightness > medium.lightness + 4.0 && medium.lightness > deep.lightness + 15.0);

    let plain = measure(Look::Daylight, surfaces);
    assert!(red.chroma() < 0.95 * plain[3].chroma(), "{red:?} after {:?}", plain[3]);
    // Highlights rise less steeply from grey, but still stand apart.
    let rise = |print: &[Lab; 7]| print[6].lightness - print[4].lightness;
    let hard = measure(Look::ThreeStrip, surfaces);
    let [gentle, plain, hard] = [&print, &plain, &hard].map(rise);
    assert!(gentle < plain && gentle < hard - 1.0, "{gentle} after {plain} and {hard}");
    assert!(print[6].lightness > print[5].lightness + 8.0, "{print:?}");
}

/// Silver takes colour away and adds contrast, where fading would take both.
#[test]
fn prints_bleach_bypass_with_little_colour_and_full_contrast() {
    let surfaces = [SKY, FOLIAGE, RED, GREEN, BLUE, SKIN[1], grey_at(-2.0), grey_at(2.0), NO_LIGHT];
    let print = measure(Look::BleachBypass, surfaces);
    let plain = measure(Look::Daylight, surfaces);
    for (print, plain) in print.iter().zip(&plain).take(6) {
        let share = print.chroma() / plain.chroma();
        assert!((0.2..0.85).contains(&share), "{print:?} after {plain:?}");
    }
    let contrast = |print: &[Lab; 9]| print[7].lightness - print[6].lightness;
    let (hard, usual) = (contrast(&print), contrast(&plain));
    assert!(hard > usual + 4.0, "a contrast of {hard} after {usual}");
    assert!(print[8].lightness < plain[8].lightness - 1.5, "{:?} is no dense black", print[8]);
}

/// Two tints at once, which no balance could give.
#[test]
fn prints_lagoon_with_cyan_shadows_and_warm_highlights() {
    let surfaces = [grey_at(-3.0), grey_at(1.0), grey_at(2.0), SKIN[1], SKY];
    let [shadow, highlights @ .., skin, sky] = photograph(Look::Lagoon, surfaces);
    let [red, green, blue] = shadow;
    assert!(green > red + 6 && blue > red + 6, "a shadow is {shadow:?}");
    assert!(green.abs_diff(blue) < 8, "a shadow is {shadow:?} and not cyan");
    for highlight in highlights {
        assert!(highlight[0] > highlight[2] + 6, "a highlight is {highlight:?}");
    }
    assert!(skin[0] > skin[1] + 20 && skin[1] > skin[2] + 5, "skin is {skin:?}");

    let (sky, [plain_sky]) = (Lab::of(sky), measure(Look::Daylight, [SKY]));
    // Away from blue and towards green.
    assert!(sky.hue() < plain_sky.hue() - 10.0, "{sky:?} after {plain_sky:?}");
}

#[test]
fn prints_instant_softly_on_warm_paper_with_raised_shadows() {
    let surfaces = [RED, GREEN, BLUE, SKY, NO_LIGHT, grey_at(-2.0), grey_at(2.0)];
    let instant = measure(Look::Instant, surfaces);
    let plain = measure(Look::Daylight, surfaces);
    for (faded, plain) in instant.iter().zip(&plain).take(4) {
        assert!(faded.chroma() < 0.8 * plain.chroma(), "{faded:?} after {plain:?}");
    }
    let (black, plain_black) = (instant[4].lightness, plain[4].lightness);
    // Pale, and still darker than anything with light on it.
    assert!(black > plain_black + 5.0 && black < instant[5].lightness - 5.0, "{black}");
    let contrast = |tones: &[Lab; 7]| tones[6].lightness - tones[5].lightness;
    let (soft, usual) = (contrast(&instant), contrast(&plain));
    assert!(soft < usual - 3.0, "a contrast of {soft} after {usual}");

    // So much light that nothing but the paper is left.
    let window = negative((40, 30), DAYLIGHT_5500).encode(|_, _| u16::MAX);
    let paper = |look| {
        let [red, green, blue, _] = print(by_day(&window, 8.0, look)).pixels[15 * 40 + 20];
        [red, green, blue]
    };
    let ([red, green, blue], white) = (paper(Look::Instant), paper(Look::Daylight));
    assert!(red >= green && green > blue && red > blue + 4, "the paper is {red} {green} {blue}");
    assert!(blue > 225 && blue < white[2], "the paper is {red} {green} {blue} after {white:?}");
}

/// Greens lose much of their colour but stay green, and red turns from crimson to brick.
#[test]
fn prints_super_16_with_subdued_greens_and_brick_reds() {
    let surfaces = [FOLIAGE, GREEN, RED];
    let [foliage, green, red] = measure(Look::Super16, surfaces);
    let [plain_foliage, plain_green, plain_red] = measure(Look::Daylight, surfaces);
    for (print, plain) in [(foliage, plain_foliage), (green, plain_green)] {
        assert!(print.chroma() < 0.8 * plain.chroma(), "{print:?} after {plain:?}");
        // Paler, and still green.
        assert!((100.0..160.0).contains(&print.hue()), "{print:?} at {}", print.hue());
    }
    assert!(red.chroma() < 0.95 * plain_red.chroma(), "{red:?} after {plain_red:?}");
    let (hue, plain_hue) = (red.hue(), plain_red.hue());
    assert!(hue > plain_hue + 8.0 && hue < 60.0, "red is at {hue} after {plain_hue}");
}

/// What visible light alone can do: an orange filter holds back a sky and lets leaves through. No
/// infrared is on the negative, so leaves as bright as the sky print paler than it, but not white.
#[test]
fn prints_black_sun_with_dark_skies_behind_paler_foliage() {
    let surfaces = [SKY, BLUE, FOLIAGE, grey_at(0.0), grey_at(-2.0), grey_at(1.0), NO_LIGHT];
    let print = photograph(Look::BlackSun, surfaces);
    assert!(print.iter().all(|[red, green, blue]| red == green && green == blue), "{print:?}");
    let [sky, deep_sky, foliage, card, shadow, light, black] = print.map(|[tone, ..]| tone);
    let silver = photograph(Look::Silver, surfaces).map(|[tone, ..]| tone);
    // The sky, the foliage and the card are equally bright to the eye.
    assert!(foliage > sky + 5 && card > sky + 10, "sky {sky}, foliage {foliage}, card {card}");
    // In infrared, leaves would come out close to white. A grey card prints 118.
    assert!(foliage < 160, "foliage is {foliage}, next to a card of {card}");
    // Silver takes in more blue, and prints the two the other way round.
    let gain = |foliage: u8, sky: u8| i32::from(foliage) - i32::from(sky);
    assert!(gain(foliage, sky) > gain(silver[2], silver[0]) + 8, "{print:?} after {silver:?}");
    assert!(sky + 6 < silver[0] && deep_sky + 15 < silver[1], "{print:?} after {silver:?}");
    // Dark is not the same as black.
    assert!(deep_sky > black + 10, "a deep sky is {deep_sky} on {black}");
    assert!(light - shadow > silver[5] - silver[4], "{print:?} is softer than {silver:?}");
}

/// Film that hardly sees red, which is more than a darker print of Silver or Black Sun: reds sink
/// while blues rise, and grey stays where it is.
#[test]
fn prints_ortho_with_dark_reds_under_pale_skies() {
    /// The red primary of sRGB, about as pure as paint gets.
    const PURE_RED: Surface = ([0.64, 0.33], 0.1);
    let surfaces = [SKY, BLUE, RED, PURE_RED, SKIN[1], grey_at(0.0), grey_at(2.0), NO_LIGHT];
    let print = photograph(Look::Ortho, surfaces);
    assert!(print.iter().all(|[red, green, blue]| red == green && green == blue), "{print:?}");
    let [sky, deep_sky, red, pure_red, skin, card, cloud, black] = print.map(|[tone, ..]| tone);
    for other in [Look::Silver, Look::BlackSun] {
        let usual = photograph(other, surfaces).map(|[tone, ..]| tone);
        let what = format!("{print:?} after {usual:?} in {other:?}");
        assert!(sky > usual[0] + 15 && deep_sky > usual[1] + 35, "{what}");
        assert!(red + 40 < usual[2] && pure_red + 60 < usual[3], "{what}");
        assert!(skin + 10 < usual[4] && card.abs_diff(usual[5]) < 6, "{what}");
    }
    // The sky is as bright to the eye as the card, and the blue less bright than the red.
    assert!(sky > card + 10 && deep_sky > red + 35, "{print:?}");
    // Clouds still stand out from the sky, and skin from the reds in it. Even the purest red is not
    // lost in the black.
    assert!(cloud > sky + 30 && skin > red + 40, "{print:?}");
    assert!(red > pure_red + 10 && pure_red > black + 15, "{print:?}");
}

/// Quieter in its blues and greens alone. Bleach Bypass takes as much from skin, and more from reds.
#[test]
fn prints_overcast_with_muted_cool_colours_and_rich_shadows() {
    let surfaces =
        [SKY, FOLIAGE, BLUE, GREEN, SKIN[1], RED, grey_at(-3.0), grey_at(-2.0), NO_LIGHT];
    let print = measure(Look::Overcast, surfaces);
    let plain = measure(Look::Daylight, surfaces);
    for (muted, plain) in print.iter().zip(&plain).take(4) {
        let share = muted.chroma() / plain.chroma();
        assert!((0.4..0.85).contains(&share), "{muted:?} after {plain:?}");
    }
    // Rich, but the darkest shadows still stand out from the black.
    for (deep, plain) in print.iter().zip(&plain).skip(6) {
        assert!(deep.lightness < plain.lightness - 0.8, "{deep:?} after {plain:?}");
    }
    assert!(print[6].lightness > print[8].lightness + 2.0, "{print:?}");

    let codes = photograph(Look::Overcast, SKIN);
    for (skin, [red, green, blue]) in codes.map(Lab::of).into_iter().zip(codes) {
        assert!(red > green && green > blue, "skin is {red} {green} {blue}");
        assert!((40.0..70.0).contains(&skin.hue()), "{skin:?} at {}", skin.hue());
    }
    let [silver_skin, silver_red] = measure(Look::BleachBypass, [SKIN[1], RED]);
    assert!(print[4].chroma() > 1.4 * silver_skin.chroma(), "{:?} is pale", print[4]);
    assert!(print[5].chroma() > 1.2 * silver_red.chroma(), "{:?} is pale", print[5]);
}

/// The warmth comes with the light. Ochre has as much of it in its shadows and more in its greys, and
/// Instant fades its blacks.
#[test]
fn prints_afternoon_with_amber_highlights_over_deep_blacks() {
    let surfaces = [grey_at(2.0), grey_at(3.0), grey_at(-3.0), grey_at(-2.0), NO_LIGHT];
    let amber = measure(Look::Afternoon, surfaces);
    for other in [Look::Daylight, Look::Ochre, Look::Instant] {
        let usual = measure(other, surfaces);
        assert!(amber[4].lightness < usual[4].lightness - 0.8, "{:?} in {other:?}", usual[4]);
        for (amber, usual) in amber.iter().zip(&usual).take(2) {
            assert!(
                amber.chroma() > usual.chroma() + 1.0,
                "{amber:?} after {usual:?} in {other:?}"
            );
        }
    }
    for highlight in &amber[..2] {
        // Between orange and yellow, as sunlight is late in the day.
        assert!((60.0..90.0).contains(&highlight.hue()), "{highlight:?} at {}", highlight.hue());
        assert!(highlight.chroma() > 8.0, "{highlight:?} is pale");
    }
    let ochre = measure(Look::Ochre, surfaces);
    for (at, shadow) in amber.iter().enumerate().skip(2) {
        assert!(shadow.chroma() < 3.0, "{shadow:?} is tinted");
        assert!(at == 4 || ochre[at].chroma() > shadow.chroma() + 3.0, "{shadow:?} in Ochre");
    }
    // The two trade places between a grey card and a highlight, so neither passes for the other.
    let warmth = |look| {
        photograph(look, [grey_at(0.0), grey_at(2.0)])
            .map(|[red, _, blue]| i32::from(red) - i32::from(blue))
    };
    let ([card, bright], [ochre_card, ochre_bright]) =
        (warmth(Look::Afternoon), warmth(Look::Ochre));
    assert!(ochre_card >= card + 6, "a grey card is {card} warm after {ochre_card} in Ochre");
    assert!(
        bright >= ochre_bright + 6,
        "a highlight is {bright} warm after {ochre_bright} in Ochre"
    );

    // Contrast lies between the tones, not only at their ends.
    let faded = measure(Look::Instant, surfaces);
    let contrast = |tones: &[Lab; 5]| tones[0].lightness - tones[3].lightness;
    assert!(contrast(&amber) > contrast(&faded) + 8.0, "{amber:?} after {faded:?}");
    assert!(contrast(&amber) > contrast(&ochre) + 4.0, "{amber:?} after {ochre:?}");
}

/// The green of its shadows sets it apart from Portrait, which is about as gentle, and from the cyan of
/// Lagoon.
#[test]
fn prints_matinee_with_soft_cinema_greens_and_gentle_highlights() {
    let surfaces = [FOLIAGE, GREEN, SKY, grey_at(-3.0), grey_at(0.0), grey_at(2.0), grey_at(1.0)];
    let print = measure(Look::Matinee, surfaces);
    let plain = measure(Look::Daylight, surfaces);
    for (soft, plain) in print.iter().zip(&plain).take(3) {
        assert!(soft.chroma() < 0.8 * plain.chroma(), "{soft:?} after {plain:?}");
    }
    for (soft, plain) in print.iter().zip(&plain).take(2) {
        // A little cooler, and still green.
        let (hue, plain_hue) = (soft.hue(), plain.hue());
        assert!(hue > plain_hue + 3.0 && hue < 160.0, "{soft:?} at {hue} after {plain_hue}");
    }
    assert!((130.0..170.0).contains(&print[3].hue()), "{:?} at {}", print[3], print[3].hue());
    assert!(print[3].chroma() > 3.0, "{:?} has no green", print[3]);
    let [cyan] = measure(Look::Lagoon, [grey_at(-3.0)]);
    assert!(cyan.hue() > print[3].hue() + 40.0, "{:?} is as cyan as {cyan:?}", print[3]);

    // Shadows are open and highlights rise less, but still stand apart.
    assert!(print[3].lightness > plain[3].lightness + 2.0, "{:?} is closed", print[3]);
    let rise = |print: &[Lab; 7]| print[5].lightness - print[4].lightness;
    let (gentle, usual) = (rise(&print), rise(&plain));
    assert!(gentle < usual - 0.5, "{gentle} after {usual}");
    assert!(print[5].lightness > print[6].lightness + 8.0, "{print:?}");

    let codes = photograph(Look::Matinee, SKIN);
    for (skin, [red, green, blue]) in codes.map(Lab::of).into_iter().zip(codes) {
        assert!(red > green && green > blue, "skin is {red} {green} {blue}");
        assert!((40.0..70.0).contains(&skin.hue()), "{skin:?} at {}", skin.hue());
        assert!(skin.chroma() > print[4].chroma() + 5.0, "{skin:?} is as grey as a card");
    }
}

/// All colours gather around two: that of a face, and the blue-green that leaves and skies share.
#[test]
fn prints_two_strip_with_warm_faces_against_blue_green_foliage() {
    let surfaces = [SKIN[1], FOLIAGE, SKY, GREEN, BLUE, SKIN[0], SKIN[2]];
    let print @ [face, foliage, sky, green, blue, ..] = measure(Look::TwoStrip, surfaces);
    let plain @ [plain_face, plain_foliage, plain_sky, plain_green, plain_blue, ..] =
        measure(Look::Daylight, surfaces);
    for (at, plain) in [(0, plain[0]), (5, plain[5]), (6, plain[6])] {
        let skin = print[at];
        assert!((30.0..60.0).contains(&skin.hue()), "{skin:?} at {}", skin.hue());
        assert!(skin.chroma() > 0.85 * plain.chroma(), "{skin:?} after {plain:?}");
    }
    // Foliage turns to jade and the sky to turquoise, from either side.
    assert!((155.0..200.0).contains(&foliage.hue()), "{foliage:?} at {}", foliage.hue());
    assert!((200.0..245.0).contains(&sky.hue()), "{sky:?} at {}", sky.hue());
    for (green, blue, plain_green, plain_blue) in
        [(foliage, sky, plain_foliage, plain_sky), (green, blue, plain_green, plain_blue)]
    {
        let (near, far) = (blue.hue() - green.hue(), plain_blue.hue() - plain_green.hue());
        assert!(near < 0.6 * far, "{near} degrees apart after {far}");
        assert!(green.colour_apart(blue) < 0.6 * plain_green.colour_apart(plain_blue));
    }
    // Red is on a strip of its own, so a face stands out from both, almost opposite to leaves.
    let opposite = |face: Lab, leaves: Lab| (leaves.hue() - face.hue()).abs();
    let (far, usual) = (opposite(face, foliage), opposite(plain_face, plain_foliage));
    assert!(far > usual + 40.0, "{far} degrees apart after {usual}");
    assert!(face.colour_apart(sky) > 25.0 && face.colour_apart(foliage) > 25.0, "{print:?}");

    // Pure colours keep to the same two sides, and none is lost in the black or the white.
    let primaries = photograph(Look::TwoStrip, [RED, GREEN, BLUE]);
    for primary in primaries {
        assert!(primary.iter().all(|code| (10..=245).contains(code)), "{primary:?} clips");
    }
    let [[red, green, blue], leaf, water] = primaries;
    assert!(red > green + 100 && red > blue + 100, "red is {red} {green} {blue}");
    let [red, leaf_hue, water_hue] = primaries.map(|primary| Lab::of(primary).hue());
    assert!((20.0..55.0).contains(&red), "red is at {red}");
    assert!(leaf[1] > leaf[0] + 60 && leaf[1] >= leaf[2], "green is {leaf:?}");
    assert!((155.0..205.0).contains(&leaf_hue), "{leaf:?} at {leaf_hue}");
    assert!(water[2] > water[1] + 15 && water[1] > water[0] + 40, "blue is {water:?}");
    assert!((225.0..plain_blue.hue() - 20.0).contains(&water_hue), "{water:?} at {water_hue}");

    let greys = [-3.0, -2.0, -1.0, 0.0, 1.0, 2.0].map(grey_at);
    for grey in measure(Look::TwoStrip, greys) {
        assert!(grey.chroma() < 5.0, "grey is {grey:?}");
    }
    let [card] = measure(Look::TwoStrip, [grey_at(0.0)]);
    assert!(card.chroma() < 2.0, "a grey card is {card:?}");
}

/// Shadows one way, highlights the other and colours louder than either strip film or slide: all that one bath
/// does to a film meant for another.
#[test]
fn prints_cross_process_with_teal_shadows_under_yellow_highlights() {
    let surfaces = [RED, GREEN, FOLIAGE, SKY, grey_at(-2.0), grey_at(0.0), grey_at(1.5)];
    let codes = photograph(Look::CrossProcess, surfaces);
    let print = codes.map(Lab::of);
    let plain = measure(Look::Daylight, surfaces);
    for (loud, plain) in print.iter().zip(&plain).take(3) {
        assert!(loud.chroma() > 1.35 * plain.chroma(), "{loud:?} after {plain:?}");
    }
    assert!((170.0..215.0).contains(&print[3].hue()), "the sky is {:?}", codes[3]);
    let [_, _, _, _, [red, green, blue], card, light] = codes;
    assert!(green > red + 20 && blue > red + 20, "a shadow is {red} {green} {blue}");
    assert!(light[0].min(light[1]) > light[2] + 50, "a highlight is {light:?}");
    // Even a card turns, which no other look allows itself.
    assert!((15.0..32.0).contains(&print[5].chroma()), "a grey card is {card:?}");
    assert!((100.0..140.0).contains(&print[5].hue()), "a grey card is {card:?}");
}

/// Harder than Three-Strip from end to end, over a denser black, and grey stays clean.
#[test]
fn prints_chrome_with_the_contrast_of_a_slide() {
    let surfaces =
        [RED, BLUE, SKY, grey_at(-2.0), grey_at(0.0), grey_at(2.0), NO_LIGHT, grey_at(-1.0)];
    let slide = measure(Look::Chrome, surfaces);
    let contrast = |print: &[Lab; 8]| print[5].lightness - print[3].lightness;
    for other in [Look::Daylight, Look::ThreeStrip, Look::BleachBypass] {
        let usual = measure(other, surfaces);
        let (hard, soft) = (contrast(&slide), contrast(&usual));
        assert!(hard > soft + 10.0, "a contrast of {hard} after {soft} in {other:?}");
        assert!(slide[6].lightness < usual[6].lightness - 0.5, "{:?} in {other:?}", usual[6]);
        for (deep, usual) in slide.iter().zip(&usual).take(3) {
            assert!(deep.chroma() > 1.15 * usual.chroma(), "{deep:?} after {usual:?} in {other:?}");
        }
    }
    assert!(slide[4].chroma() < 3.0, "a grey card is {:?}", slide[4]);
    // Dense, but a shadow a stop down is no hole.
    assert!(slide[7].lightness > slide[6].lightness + 10.0, "{slide:?}");
}

/// Whatever its colour, everything lies between ember and amber. More light moves it from one to the other.
#[test]
fn prints_redscale_from_ember_to_amber() {
    let surfaces = [SKY, FOLIAGE, SAND, RED, BLUE, SKIN[0], SKIN[1], SKIN[2]];
    let codes = photograph(Look::Redscale, surfaces);
    for (print, [red, green, blue]) in codes.map(Lab::of).into_iter().zip(codes) {
        assert!(red > green + 40 && green > blue, "{red} {green} {blue}");
        assert!((30.0..75.0).contains(&print.hue()), "{print:?} at {}", print.hue());
    }
    let greys = [-2.0, -1.0, 0.0, 1.0, 2.0].map(grey_at);
    let ramp = measure(Look::Redscale, greys);
    assert!(ramp.windows(2).all(|pair| pair[1].hue() > pair[0].hue() + 4.0), "{ramp:?}");
    assert!(ramp[2].chroma() > 40.0, "a grey card is {:?}", ramp[2]);
    // Blue paint is dark and red, and not a hole in the picture.
    let [paint, black] = measure(Look::Redscale, [BLUE, NO_LIGHT]);
    assert!(paint.lightness > black.lightness + 12.0, "{paint:?} on {black:?}");
}

/// Pale colours are all that Instant has too. Here they stand on a firm black and are clearly brighter.
#[test]
fn prints_pastel_in_coral_sage_and_powder_blue() {
    let surfaces = [RED, FOLIAGE, SKY, BLUE, NO_LIGHT, grey_at(-2.0), grey_at(2.0)];
    let print @ [coral, sage, powder, blue, black, shadow, light] = measure(Look::Pastel, surfaces);
    let plain = measure(Look::Daylight, surfaces);
    for (pale, plain) in print.iter().zip(&plain).take(4) {
        assert!(pale.chroma() < 0.95 * plain.chroma(), "{pale:?} after {plain:?}");
        assert!(pale.lightness > plain.lightness + 10.0, "{pale:?} after {plain:?}");
    }
    // Still colours, each with a place of its own.
    assert!((25.0..42.0).contains(&coral.hue()) && coral.chroma() > 40.0, "{coral:?}");
    assert!((110.0..145.0).contains(&sage.hue()) && sage.chroma() > 18.0, "{sage:?}");
    assert!((215.0..245.0).contains(&powder.hue()) && powder.chroma() > 16.0, "{powder:?}");
    assert!((240.0..275.0).contains(&blue.hue()), "{blue:?} at {}", blue.hue());
    let [faded] = measure(Look::Instant, [NO_LIGHT]);
    assert!(black.lightness < faded.lightness - 8.0 && black.chroma() < 2.0, "{black:?}");
    assert!(shadow.lightness > plain[5].lightness + 8.0, "{shadow:?} is closed");
    assert!((4.0..14.0).contains(&light.b) && light.a.abs() < 4.0, "{light:?} isn't ivory");
}

/// Green in the dark where Lagoon is cyan, and wine where Super 16 is brick.
#[test]
fn prints_velvet_with_emerald_shadows_and_wine_reds() {
    let surfaces = [grey_at(-3.0), grey_at(2.0), RED, FOLIAGE, SKIN[1], SKY];
    let print @ [shadow, light, wine, leaves, skin, sky] = measure(Look::Velvet, surfaces);
    let plain = measure(Look::Daylight, surfaces);
    assert!((140.0..175.0).contains(&shadow.hue()), "{shadow:?} at {}", shadow.hue());
    let [cyan] = measure(Look::Lagoon, surfaces[..1].try_into().unwrap());
    assert!(cyan.hue() > shadow.hue() + 40.0, "{shadow:?} is as cyan as {cyan:?}");
    // Dark as well, unlike the open greens of Matinee.
    let [open] = measure(Look::Matinee, surfaces[..1].try_into().unwrap());
    assert!(shadow.lightness < open.lightness - 3.0, "{shadow:?} after {open:?}");
    assert!((65.0..95.0).contains(&light.hue()) && light.chroma() > 18.0, "{light:?} isn't amber");

    assert!(wine.chroma() > 1.2 * plain[2].chroma(), "{wine:?} after {:?}", plain[2]);
    let [brick] = measure(Look::Super16, [RED]);
    assert!((20.0..40.0).contains(&wine.hue()), "{wine:?} at {}", wine.hue());
    assert!(brick.hue() > wine.hue(), "{wine:?} is as much of a brick as {brick:?}");
    assert!(leaves.lightness < plain[3].lightness - 1.0, "{leaves:?} after {:?}", plain[3]);
    assert!((40.0..70.0).contains(&skin.hue()), "{skin:?} at {}", skin.hue());
    assert!(sky.hue() < plain[5].hue() - 30.0, "{print:?} after {plain:?}");
}

/// Fading alone would leave the black grey, as in Instant. Here every layer has aged in its own way.
#[test]
fn prints_expired_with_plum_shadows_and_sallow_highlights() {
    let surfaces = [NO_LIGHT, grey_at(-2.0), grey_at(1.5), RED, BLUE, SKY, GREEN];
    let codes = photograph(Look::Expired, surfaces);
    let print @ [black, shadow, light, ..] = codes.map(Lab::of);
    let plain = measure(Look::Daylight, surfaces);
    let [[red, green, blue], ..] = codes;
    assert!(red > blue && blue > green + 10, "the black is {red} {green} {blue}");
    for plum in [black, shadow] {
        assert!((315.0..350.0).contains(&plum.hue()) && plum.chroma() > 8.0, "{plum:?}");
    }
    assert!(black.lightness > plain[0].lightness + 6.0, "{black:?} after {:?}", plain[0]);
    // Yellow with a touch of green, where the paper of Pastel and Afternoon only gets warmer.
    assert!((97.0..115.0).contains(&light.hue()) && light.chroma() > 18.0, "{light:?}");
    for (faded, plain) in print.iter().zip(&plain).skip(3) {
        assert!(faded.chroma() < 0.95 * plain.chroma(), "{faded:?} after {plain:?}");
    }
}

/// Develops with real crystals and keeps the light that gets through the green layer.
struct Negative<'a, 'g> {
    developer: &'a mut Developer<'g>,
    green: Vec<u32>,
}

impl Develop for Negative<'_, '_> {
    fn margin(&self, frame: Area) -> usize {
        self.developer.margin(frame)
    }

    fn develop<E>(
        &mut self,
        latent: &Latent,
        area: Area,
        [red, green, blue]: [&mut [u32]; 3],
        check_active: impl FnMut() -> result::Result<(), E>,
    ) -> result::Result<(), E> {
        let sums = [red, &mut *green, blue];
        Develop::develop(self.developer, latent, area, sums, check_active)?;
        self.green.extend_from_slice(green);
        Ok(())
    }
}

/// The grain of an evenly lit negative.
struct Grain {
    /// Stops of light that the film holds back on average.
    density: f64,
    /// How far pixels stray from that.
    deviation: f64,
    /// How alike neighbours are: 0 if they have nothing in common, and 1 if they are the same.
    alike: f64,
}

/// Exposes the green layer to grey, whatever the look adds to that, as grain depends on it.
fn grain(look: Look) -> Grain {
    const SIDE: usize = 160;
    let light = || grey(DAYLIGHT_5500, |_, _| 0.18);
    let card = negative((40, 30), DAYLIGHT_5500).encode(light());
    let [_, extra, _] = even_stops(codes(by_day(&card, 0.0, look)));

    // As long as a real frame, as every pixel of a smaller one holds more crystals.
    let file = negative((4000, 200), DAYLIGHT_5500).encode(light());
    let mut film = by_day(&file, -extra as f32, look);
    let grain = film.grain(&N500T, 2026).unwrap();
    let mut developer = Developer::new(&grain, 2).unwrap();
    let mut negative = Negative { developer: &mut developer, green: Vec::new() };
    let area = Area { left: 1500, top: 20, width: SIDE, height: SIDE };
    let cut = Cut { area, band_rows: 64, threads: 2 };
    scan(&mut film, &cut, &mut negative, &Print::new(&N500T).unwrap()).unwrap();

    let held: Vec<f64> = negative.green.iter().map(|&sum| 30.0 - f64::from(sum).log2()).collect();
    assert_eq!(held.len(), SIDE * SIDE);
    let count = held.len() as f64;
    // Of the average light, as an average of densities would count rough grain as denser.
    let light = negative.green.iter().map(|&sum| f64::from(sum)).sum::<f64>() / count;
    let density = 30.0 - light.log2();
    let middle = held.iter().sum::<f64>() / count;
    let variance = held.iter().map(|held| (held - middle).powi(2)).sum::<f64>() / count;
    let pairs = held.chunks(SIDE).flat_map(|row| row.windows(2));
    let products = pairs.map(|pair| (pair[0] - middle) * (pair[1] - middle));
    let shared = products.sum::<f64>() / (SIDE * (SIDE - 1)) as f64;
    Grain { density, deviation: variance.sqrt(), alike: shared / variance }
}

/// The crystals themselves are larger, and the picture is not just rougher: as much dye lies on the
/// film, in fewer and wider clouds that more often reach into the next pixel.
#[test]
fn develops_super_16_with_coarser_crystals_than_the_long_frame() {
    let [coarse, fine] = [Look::Super16, Look::Daylight].map(grain);
    let (density, plain) = (coarse.density, fine.density);
    assert!((density / plain - 1.0).abs() < 0.02, "{density} stops held instead of {plain}");
    // The formulas of the design say 2.4 times for clouds 2.9 times as wide, as a pixel evens out
    // less of them.
    let ratio = coarse.deviation / fine.deviation;
    assert!((1.8..2.9).contains(&ratio), "{ratio} times the grain");
    let (alike, plain) = (coarse.alike, fine.alike);
    assert!(alike > plain + 0.05, "neighbours share {alike} after {plain}");
}

/// Its grain has grown on a frame of the usual size, so it lies between that of a fresh film and that of a
/// small gauge. As much dye is on the film as ever.
#[test]
fn develops_expired_with_grown_crystals() {
    let [grown, fresh, small] = [Look::Expired, Look::Daylight, Look::Super16].map(grain);
    let (density, plain) = (grown.density, fresh.density);
    assert!((density / plain - 1.0).abs() < 0.02, "{density} stops held instead of {plain}");
    let ratio = grown.deviation / fresh.deviation;
    assert!((1.25..1.7).contains(&ratio), "{ratio} times the grain");
    assert!(small.deviation > 1.3 * grown.deviation, "as coarse as Super 16");
}
