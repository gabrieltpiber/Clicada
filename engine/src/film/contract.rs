//! What each look promises, for the tests here and in `tests/darkroom`, which includes this file too.
//!
//! Most looks behave like [`NEGATIVE`] film. One that is meant not to says so here, in numbers with a floor
//! and a ceiling, so it can't drift further or be watered down until it is like the others. The tests also
//! fail if a look no longer needs what it asks for.
//!
//! Nobody can opt out of the rest. More light never prints darker, a grey negative prints 118 at 0 stops, no
//! lift moves the negative or the black, blown light stays as it is in any balance, and grain doesn't depend
//! on how a frame is cut.

use std::ops::RangeInclusive;

use super::Look;

#[derive(Debug, PartialEq)]
pub struct Contract {
    /// What a grey card prints in the light that the look is made for, from the camera to the print. This is
    /// where the cast of its filter shows.
    pub card: [RangeInclusive<u8>; 3],
    pub grey: Grey,
    pub latitude: Latitude,
    /// How many codes each channel of the card gains with a stop of lift.
    pub lift: [RangeInclusive<u8>; 3],
    /// What a blown window prints.
    pub blown: [RangeInclusive<u8>; 3],
    /// What the core of a lamp prints. No lamp can be whiter than the paper.
    pub lamp: [RangeInclusive<u8>; 3],
    /// How many codes a lamp can fall short of the paper's white at most, in the darkest scan.
    pub dimmed: RangeInclusive<u8>,
    /// What the night around that lamp prints: the black of the papers.
    pub black: [RangeInclusive<u8>; 3],
    pub halo: Halo,
    pub purity: Purity,
    pub balance: Balance,
}

/// How far apart the channels print within half a stop of a grey negative.
#[derive(Debug, PartialEq)]
pub enum Grey {
    /// By no more than 8 codes.
    Neutral,
    /// By so many at the most, as the papers of the channels cross there.
    Crossed(RangeInclusive<u8>),
}

/// How far from a right exposure tones stay apart.
#[derive(Debug, PartialEq)]
pub enum Latitude {
    /// By 5 codes in each stop from 4 under grey to 2 above. A stop of lift makes up for one of light, give or
    /// take 24 codes.
    Negative,
    Narrow {
        /// The stop from which the tones of each channel lie that far apart. Those below are closer. It is
        /// above -4 in one channel at least, or this would be [`Self::Negative`].
        detail_from: [i32; 3],
        /// How many codes a stop of lift falls short of one of light.
        short: RangeInclusive<i32>,
    },
}

/// The colour of the glow around a lamp, over the black.
#[derive(Debug, PartialEq)]
pub enum Halo {
    Red,
    Blue,
    /// By more than so many codes.
    White(u8),
    /// Far more green than in [`Self::Red`].
    Amber,
    /// Warm, and weaker than at night.
    Soft,
    /// The most in red and the least in blue.
    Warm,
    /// Warm too, but the black of the print swallows it. On the negative it is so many stops over the night in
    /// the red layer.
    OnNegative(RangeInclusive<f64>),
}

/// What the filter leaves of a grey card.
#[derive(Debug, PartialEq)]
pub enum Purity {
    /// A colour that film records as it is.
    Free,
    /// One so pure and bright that `into_gamut` in `exposure.rs` limits it. As that depends on how strong the
    /// light is, the layers of two cards lie so many stops further apart if one is slightly brighter. A stop
    /// further down there is nothing to limit.
    Limited(RangeInclusive<f64>),
}

/// Where a photo turns warmer as its film is balanced for cooler light.
#[derive(Debug, PartialEq)]
pub enum Balance {
    /// In the print, by more than 10 codes from one step to the next.
    OnPrint,
    /// Clearly only on the negative. The print never turns colder, and warmer by so many codes from the first
    /// step to the last.
    OnNegative(RangeInclusive<i32>),
}

const LIFT: RangeInclusive<u8> = 10..=255;
const BLOWN: RangeInclusive<u8> = 195..=249;
const LAMP: RangeInclusive<u8> = 241..=255;

/// What a look promises unless it says otherwise. Its card and its black are its own.
pub const NEGATIVE: Contract = Contract {
    card: [118..=118, 118..=118, 118..=118],
    grey: Grey::Neutral,
    latitude: Latitude::Negative,
    lift: [LIFT; 3],
    blown: [BLOWN; 3],
    lamp: [LAMP; 3],
    dimmed: 0..=29,
    black: [0..=19, 0..=19, 0..=19],
    halo: Halo::Warm,
    purity: Purity::Free,
    balance: Balance::OnPrint,
};

/// Within two codes of these.
fn near(codes: [u8; 3]) -> [RangeInclusive<u8>; 3] {
    codes.map(|code| code.saturating_sub(2)..=code.saturating_add(2))
}

fn under(limits: [u8; 3]) -> [RangeInclusive<u8>; 3] {
    limits.map(|limit| 0..=limit - 1)
}

/// The promises of `look`. A new one has to be added here before anything compiles.
pub fn of(look: Look) -> Contract {
    let negative =
        |card, black, halo| Contract { card: near(card), black: under(black), halo, ..NEGATIVE };
    match look {
        Look::Tungsten => negative([118, 118, 118], [20; 3], Halo::Red),
        Look::Midnight => negative([83, 110, 141], [20; 3], Halo::Blue),
        Look::Silver => negative([118, 118, 118], [20; 3], Halo::White(10)),
        // A dark indigo.
        Look::NightCity => negative([118, 118, 118], [18, 23, 40], Halo::Amber),
        Look::Daylight => negative([122, 118, 112], [13, 13, 15], Halo::Soft),
        Look::Ochre => negative([126, 118, 100], [22, 22, 18], Halo::Warm),
        Look::ThreeStrip => negative([118, 118, 117], [10; 3], Halo::Warm),
        Look::Portrait => negative([121, 118, 114], [26; 3], Halo::Warm),
        Look::BleachBypass => negative([118, 118, 118], [10; 3], Halo::Warm),
        Look::Lagoon => negative([121, 117, 116], [14, 30, 32], Halo::Warm),
        // A pale grey on cream paper.
        Look::Instant => Contract {
            lamp: [231..=255, 231..=255, 231..=255],
            ..negative([119, 118, 114], [42, 45, 47], Halo::Warm)
        },
        Look::Super16 => negative([118, 118, 115], [22, 25, 25], Halo::Warm),
        // Stronger than in Silver.
        Look::BlackSun => negative([118, 118, 118], [10; 3], Halo::White(20)),
        // Weaker by lamplight, as this film is made for the day.
        Look::Ortho => negative([118, 118, 118], [20; 3], Halo::White(6)),
        Look::Overcast => negative([118, 118, 116], [10; 3], Halo::Warm),
        Look::Afternoon => negative([127, 118, 108], [9; 3], Halo::Warm),
        Look::Matinee => negative([117, 119, 115], [20, 29, 21], Halo::Warm),
        Look::TwoStrip => negative([117, 118, 117], [10; 3], Halo::Warm),
        // Three papers that agree on nothing but a grey negative. That of blue is yellow.
        Look::CrossProcess => Contract {
            card: near([127, 140, 101]),
            grey: Grey::Crossed(28..=44),
            latitude: Latitude::Narrow { detail_from: [-3, -4, -4], short: 25..=32 },
            lift: [LIFT; 3],
            blown: [250..=255, 243..=251, 171..=183],
            lamp: [251..=255, 251..=255, 207..=219],
            dimmed: 30..=37,
            black: [1..=6, 21..=27, 23..=29],
            halo: Halo::OnNegative(2.8..=3.9),
            purity: Purity::Free,
            balance: Balance::OnPrint,
        },
        // As steep as a slide, and as easily under. White and grey stay clean.
        Look::Chrome => Contract {
            card: near([101, 102, 103]),
            grey: Grey::Neutral,
            latitude: Latitude::Narrow { detail_from: [-3; 3], short: 42..=56 },
            lift: [LIFT; 3],
            blown: [BLOWN; 3],
            lamp: [LAMP; 3],
            dimmed: 0..=29,
            black: [0..=3, 0..=3, 0..=3],
            halo: Halo::OnNegative(1.8..=2.9),
            purity: Purity::Free,
            balance: Balance::OnPrint,
        },
        // A world without blue, which hardly leaves the black before the light is strong.
        Look::Redscale => Contract {
            card: near([135, 56, 15]),
            grey: Grey::Neutral,
            latitude: Latitude::Narrow { detail_from: [-4, -2, 0], short: 11..=21 },
            lift: [LIFT, LIFT, 1..=6],
            blown: [226..=238, 170..=184, 106..=122],
            lamp: [246..=254, 230..=241, 194..=206],
            dimmed: 0..=29,
            black: [11..=15, 11..=15, 11..=15],
            halo: Halo::Warm,
            purity: Purity::Limited(0.04..=0.08),
            balance: Balance::OnNegative(22..=40),
        },
        // Bright, on ivory paper.
        Look::Pastel => Contract {
            card: near([160, 153, 144]),
            grey: Grey::Neutral,
            latitude: Latitude::Negative,
            lift: [LIFT; 3],
            blown: [BLOWN; 3],
            lamp: [247..=254, 241..=250, 229..=239],
            dimmed: 0..=29,
            black: [11..=16, 10..=15, 10..=15],
            halo: Halo::Warm,
            purity: Purity::Free,
            balance: Balance::OnPrint,
        },
        // Emerald to amber.
        Look::Velvet => Contract {
            card: near([128, 107, 84]),
            grey: Grey::Crossed(13..=24),
            latitude: Latitude::Narrow { detail_from: [-4, -3, -3], short: 18..=28 },
            lift: [LIFT; 3],
            blown: [240..=250, 221..=233, 173..=185],
            lamp: [251..=255, 247..=255, 216..=228],
            dimmed: 0..=29,
            black: [2..=7, 17..=23, 8..=13],
            halo: Halo::Warm,
            purity: Purity::Free,
            balance: Balance::OnPrint,
        },
        // Plum to a sallow green.
        Look::Expired => Contract {
            card: near([135, 133, 111]),
            grey: Grey::Crossed(9..=16),
            latitude: Latitude::Negative,
            lift: [LIFT; 3],
            blown: [234..=246, 231..=243, 171..=183],
            lamp: [248..=255, 249..=255, 205..=217],
            dimmed: 36..=46,
            black: [46..=54, 22..=28, 39..=47],
            halo: Halo::Warm,
            purity: Purity::Free,
            balance: Balance::OnPrint,
        },
    }
}
