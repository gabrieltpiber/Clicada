//! The looks a photo can be developed in.
//!
//! All of them share one stock and its scan. A look only sets numbers that every stage works with
//! anyway, so no stage has to ask which look it is developing. They are clicada's own proposals. Some
//! are named after a process or a format, whose workings they borrow, but none is modelled on a film
//! that is sold or has been compared with one.

use super::halation::{BASE, Halo, IRRADIATION, MIST};
use super::print::{Finish, Grade, Paper};
use crate::grain::SUPER16_COARSENESS;

/// How a photo should look.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Look {
    /// Lamplight is grey, daylight is blue, and lamps glow red.
    Tungsten,
    /// Lamplight turns to cold steel, red sinks into the dark, and lamps glow blue.
    Midnight,
    /// Black and white, with deep blacks and shadows that stay apart. Lamps glow white.
    Silver,
    /// The dark turns indigo, and lamplight amber. Lamps glow red under a wide amber veil, and pink
    /// and blue neon keep their colours. Grey stays grey in between.
    NightCity,
    /// For the day: natural colours, a little warm, with clean blacks and a soft, warm
    /// glow that hugs bright edges.
    Daylight,
    /// Sand and sunlit stone turn ochre and keep their detail, while skies and other cool colours
    /// pale.
    Ochre,
    /// Three strips of film, one for each primary, printed as three dyes: rich, clean primaries and
    /// dense blacks.
    ThreeStrip,
    /// Gentle contrast and warm skin, whose reds are held back.
    Portrait,
    /// The silver stays in the film with the dyes: black shadows, hard light and little colour.
    BleachBypass,
    /// Shadows and skies turn to a green-blue lagoon, next to warm skin and highlights.
    Lagoon,
    /// Faded colours on a soft, creamy paper whose black is a dark grey.
    Instant,
    /// A frame a third as long as the others, so its grain is almost three times as coarse. Greens
    /// are subdued, and reds earthy.
    Super16,
    /// Black and white through an orange filter: blue skies go dark, leaves keep their tone, and lamps
    /// have a wide white glow. All of it is visible light. The photo holds no infrared to print.
    BlackSun,
    /// Black and white on film that hardly sees red: lips and red cloth go dark, blue skies pale, and
    /// lamps glow white.
    Ortho,
    /// A grey day in quiet colours: blues and greens are held back, shadows are rich, and skin stays
    /// natural.
    Overcast,
    /// The light late in the day: highlights turn amber over deep, neutral blacks.
    Afternoon,
    /// Soft greens and open shadows, as in a cinema, under highlights that ease off gently.
    Matinee,
    /// Two strips of film, one for red and orange and one that green and blue share: warm faces stand
    /// out from leaves and skies that lie close together, between green and blue.
    TwoStrip,
}

/// What sets a look apart from the others.
pub struct Treatment {
    /// The colour temperature of the light in which the film sees grey as grey, unless the
    /// photographer picks another.
    pub kelvin: u32,
    /// The filter in front of the lens and between the layers: how much each layer takes of the light
    /// that the red, the green and the blue one would get without it, row by row.
    pub filter: [f32; 9],
    /// The glows around light.
    pub halos: &'static [Halo],
    /// How many times as [coarse](crate::stock::Stock::coarser) as the stock's the grain is.
    pub coarseness: f64,
    /// How the negative is printed.
    pub finish: Finish,
}

impl Treatment {
    /// The least light in a layer that glows. Anything darker counts as this much.
    ///
    /// Noise glows as it is, so that it still evens out to nothing. Two kinds of filter can leave a
    /// lit pixel with far less than none, though, and that must not put out the light around it: one
    /// that takes light of one layer away from another, and one that keeps a primary from every layer.
    /// Pure light of that primary has less than none in the others, and no layer is left to tell how
    /// strong it was.
    pub fn least_glowing(&self) -> f32 {
        let takes_away = self.filter.iter().any(|&share| share < 0.0);
        let is_blind = (0..3)
            .any(|primary| self.filter.iter().skip(primary).step_by(3).all(|&share| share == 0.0));
        if takes_away || is_blind { 0.0 } else { f32::NEG_INFINITY }
    }
}

impl Look {
    /// The app knows looks by their places in this, so new ones go at the end and none ever moves.
    pub const ALL: [Self; 18] = [
        Self::Tungsten,
        Self::Midnight,
        Self::Silver,
        Self::NightCity,
        Self::Daylight,
        Self::Ochre,
        Self::ThreeStrip,
        Self::Portrait,
        Self::BleachBypass,
        Self::Lagoon,
        Self::Instant,
        Self::Super16,
        Self::BlackSun,
        Self::Ortho,
        Self::Overcast,
        Self::Afternoon,
        Self::Matinee,
        Self::TwoStrip,
    ];

    /// The colour temperature of the light that its film is balanced for on its own.
    pub fn kelvin(self) -> u32 {
        self.treatment().kelvin
    }

    /// Whether it prints greys alone, whatever the colour of the light.
    pub fn is_black_and_white(self) -> bool {
        matches!(self.treatment().finish, Finish::BlackAndWhite(_))
    }

    pub(super) fn treatment(self) -> &'static Treatment {
        match self {
            Self::Tungsten => &TUNGSTEN,
            Self::Midnight => &MIDNIGHT,
            Self::Silver => &SILVER,
            Self::NightCity => &NIGHT_CITY,
            Self::Daylight => &DAYLIGHT,
            Self::Ochre => &OCHRE,
            Self::ThreeStrip => &THREE_STRIP,
            Self::Portrait => &PORTRAIT,
            Self::BleachBypass => &BLEACH_BYPASS,
            Self::Lagoon => &LAGOON,
            Self::Instant => &INSTANT,
            Self::Super16 => &SUPER_16,
            Self::BlackSun => &BLACK_SUN,
            Self::Ortho => &ORTHO,
            Self::Overcast => &OVERCAST,
            Self::Afternoon => &AFTERNOON,
            Self::Matinee => &MATINEE,
            Self::TwoStrip => &TWO_STRIP,
        }
    }
}

#[rustfmt::skip]
static TUNGSTEN: Treatment = Treatment {
    kelvin: 3200,
    filter: [
        1.0, 0.0, 0.0,
        0.0, 1.0, 0.0,
        0.0, 0.0, 1.0,
    ],
    // Red lies next to the base, where the light comes back from.
    halos: &[Halo { share: 0.02, layers: [1.0, 0.25, 0.05], shape: BASE }],
    coarseness: 1.0,
    finish: Finish::Plain,
};

#[rustfmt::skip]
static MIDNIGHT: Treatment = Treatment {
    kelvin: 3200,
    // Mostly takes light away. Half a stop more blue is little enough for highlights to keep their
    // detail, and for the noise of a sensor that sees little blue in lamplight.
    filter: [
        0.62, 0.0, 0.0,
        0.0,  0.9, 0.0,
        0.0,  0.0, 1.4,
    ],
    // As if the film were coated the other way round, with blue next to the base.
    halos: &[Halo { share: 0.02, layers: [0.05, 0.25, 1.0], shape: BASE }],
    coarseness: 1.0,
    finish: Finish::Plain,
};

#[rustfmt::skip]
static SILVER: Treatment = Treatment {
    kelvin: 3200,
    // Every layer takes the same light. It leans towards red, which lifts lamps and skin off a blue
    // sky, and takes the least of blue, where lamplight leaves the most noise.
    //
    // These are shares of light already balanced for 3200 K, whose linear sRGB is 1.68, 0.87 and
    // 0.32. Balancing divides by that, so in terms of sRGB they weigh 0.58 / 1.68, 0.33 / 0.87 and
    // 0.09 / 0.32, or 34%, 38% and 28%: red prints 0.3 stops over an equal blue. A blue share of
    // 0.15 looks small, but would outweigh a red one of 0.35 by more than a stop.
    //
    // Much less blue or green would subtract that light in cameras whose channels overlap, and neon
    // of that colour would turn black.
    filter: [
        0.58, 0.33, 0.09,
        0.58, 0.33, 0.09,
        0.58, 0.33, 0.09,
    ],
    halos: &[Halo { share: 0.02, layers: [1.0, 1.0, 1.0], shape: BASE }],
    coarseness: 1.0,
    // The deeper black adds contrast all the way up. The softer bend keeps it from closing up the
    // shadows.
    finish: Finish::BlackAndWhite(Paper { black: 2.8, bend: 1.6, base: 0.0 }),
};

#[rustfmt::skip]
static NIGHT_CITY: Treatment = Treatment {
    // Between lamplight and daylight, like the white LEDs of a street. Older lamps turn amber.
    kelvin: 4000,
    // Balancing for a light warmer than daylight adds blue, which would turn pink neon purple. Red
    // light takes some of it back. Rows add up to 1, so grey stays grey.
    filter: [
         1.0,  0.0,  0.0,
         0.0,  1.0,  0.0,
        -0.2,  0.2,  1.0,
    ],
    halos: &[
        Halo { share: 0.025, layers: [1.0, 0.28, 0.04], shape: BASE },
        Halo { share: 0.1, layers: [1.0, 0.6, 0.25], shape: MIST },
    ],
    coarseness: 1.0,
    finish: Finish::Graded(Grade {
        extra_stops: 0.7,
        // Blue holds back red and green the most. Blue signs are so strong that they expose every
        // layer, and would print lavender.
        separation: [
             1.24, -0.04, -0.20,
            -0.04,  1.14, -0.10,
            -0.01, -0.07,  1.08,
        ],
        // The lighter black of blue lifts the toe into indigo. Its stronger bend makes up for most
        // of that around grey, and leaves highlights only a little warm.
        papers: [
            Paper { black: 2.35, bend: 1.9, base: 0.0 },
            Paper { black: 2.2, bend: 2.0, base: 0.0 },
            Paper { black: 1.8, bend: 2.15, base: 0.0 },
        ],
    }),
};

#[rustfmt::skip]
static DAYLIGHT: Treatment = Treatment {
    kelvin: 5500,
    // A tenth of a stop warmer, on either side.
    filter: [
        1.06, 0.0, 0.0,
        0.0,  1.0, 0.0,
        0.0,  0.0, 0.92,
    ],
    halos: &[
        Halo { share: 0.018, layers: [1.0, 0.35, 0.08], shape: BASE },
        // Paler than the ring, as light that has not crossed all layers is less red.
        Halo { share: 0.04, layers: [1.0, 0.72, 0.45], shape: IRRADIATION },
    ],
    coarseness: 1.0,
    finish: Finish::Graded(Grade {
        extra_stops: 1.0,
        // Little enough for colours to stay natural.
        separation: [
             1.08, -0.05, -0.03,
            -0.02,  1.05, -0.03,
            -0.01, -0.06,  1.07,
        ],
        // Deep enough for a clean black. The extra light keeps the shadows above it apart.
        papers: [
            Paper { black: 2.52, bend: 1.94, base: 0.0 },
            Paper { black: 2.50, bend: 1.94, base: 0.0 },
            Paper { black: 2.44, bend: 1.92, base: 0.0 },
        ],
    }),
};

#[rustfmt::skip]
static OCHRE: Treatment = Treatment {
    kelvin: 5500,
    // As if the yellow filter under the blue layer were thin, the other two take some blue as well.
    // That mutes a sky, whose red is weak, and hardly shows in sand. Red also takes a little green,
    // which warms leaves. Less light for blue makes everything warmer, sunlit stone and sand included.
    filter: [
        0.98, 0.06, 0.08,
        0.0,  0.92, 0.08,
        0.0,  0.04, 0.73,
    ],
    halos: &[Halo { share: 0.015, layers: [1.0, 0.45, 0.1], shape: BASE }],
    coarseness: 1.0,
    finish: Finish::Graded(Grade {
        extra_stops: 1.2,
        // Gives warm colours back what they lost to the filter, and more.
        separation: [
             1.1,  -0.06, -0.04,
             0.0,   1.0,   0.0,
            -0.04, -0.1,   1.14,
        ],
        // Softer than Daylight, so that sunlit stone keeps its texture. The deeper black of blue
        // leaves even the shadows warm.
        papers: [
            Paper { black: 2.2, bend: 2.15, base: 0.0 },
            Paper { black: 2.2, bend: 2.15, base: 0.0 },
            Paper { black: 2.3, bend: 2.11, base: 0.0 },
        ],
    }),
};

#[rustfmt::skip]
static THREE_STRIP: Treatment = Treatment {
    kelvin: 5500,
    // Each strip has a filter of its own, and so sees less of the light of the others than layers on
    // one film do. Rows add up to 1, so grey stays grey.
    filter: [
         1.1,  -0.08, -0.02,
        -0.05,  1.1,  -0.05,
        -0.02, -0.06,  1.08,
    ],
    halos: &[Halo { share: 0.012, layers: [1.0, 0.6, 0.4], shape: BASE }],
    coarseness: 1.0,
    finish: Finish::Graded(Grade {
        extra_stops: 0.5,
        // Reds and blues gain more than greens, which would turn to neon.
        separation: [
             1.18, -0.1,  -0.08,
            -0.04,  1.06, -0.02,
            -0.02, -0.12,  1.14,
        ],
        // Three full dyes on top of each other.
        papers: [Paper { black: 2.8, bend: 1.8, base: 0.0 }; 3],
    }),
};

#[rustfmt::skip]
static PORTRAIT: Treatment = Treatment {
    kelvin: 5500,
    // Green and blue take a little of the light next to them in the spectrum. That matters most where
    // they get the least of their own, in lips and flushed cheeks, and hardly in anything pale.
    filter: [
        1.05, 0.0,  0.0,
        0.06, 0.94, 0.0,
        0.02, 0.06, 0.86,
    ],
    halos: &[Halo { share: 0.015, layers: [1.0, 0.55, 0.3], shape: BASE }],
    coarseness: 1.0,
    finish: Finish::Graded(Grade {
        // Far up the curve of the stock, where it is softer, and on the softest of the white papers.
        extra_stops: 1.2,
        separation: [
            1.0, 0.0, 0.0,
            0.0, 1.0, 0.0,
            0.0, 0.0, 1.0,
        ],
        papers: [
            Paper { black: 2.1, bend: 2.15, base: 0.0 },
            Paper { black: 2.1, bend: 2.15, base: 0.0 },
            Paper { black: 2.1, bend: 2.13, base: 0.0 },
        ],
    }),
};

#[rustfmt::skip]
static BLEACH_BYPASS: Treatment = Treatment {
    kelvin: 5500,
    filter: [
        1.0, 0.0, 0.0,
        0.0, 1.0, 0.0,
        0.0, 0.0, 1.0,
    ],
    halos: &[Halo { share: 0.02, layers: [1.0, 0.7, 0.5], shape: BASE }],
    coarseness: 1.0,
    finish: Finish::Graded(Grade {
        extra_stops: 0.3,
        // Silver develops along with the dye of every layer and holds back all colours alike. Half
        // of what a channel prints is that silver: the mean of the three layers.
        separation: [
            2.0 / 3.0, 1.0 / 6.0, 1.0 / 6.0,
            1.0 / 6.0, 2.0 / 3.0, 1.0 / 6.0,
            1.0 / 6.0, 1.0 / 6.0, 2.0 / 3.0,
        ],
        // It also comes on top of the dyes, which makes blacks deeper and contrast stronger.
        papers: [Paper { black: 2.9, bend: 1.74, base: 0.0 }; 3],
    }),
};

#[rustfmt::skip]
static LAGOON: Treatment = Treatment {
    // A little cooler by day than the other looks for it.
    kelvin: 5000,
    filter: [
        1.04, 0.0,  0.0,
        0.0,  1.0,  0.0,
        0.0,  0.08, 0.88,
    ],
    halos: &[Halo { share: 0.02, layers: [1.0, 0.5, 0.2], shape: BASE }],
    coarseness: 1.0,
    finish: Finish::Graded(Grade {
        extra_stops: 0.8,
        // Green and blue go together, which turns skies to cyan and leaves to blue-green. Red goes
        // against both, and keeps skin apart from them.
        separation: [
            1.16, -0.08, -0.08,
            0.0,   0.9,   0.1,
            0.0,   0.14,  0.86,
        ],
        // Only red gets a deep black, so shadows turn cyan. The dark of Night City is indigo, as
        // green is deep there too.
        papers: [
            Paper { black: 2.6, bend: 1.85, base: 0.0 },
            Paper { black: 2.0, bend: 2.15, base: 0.0 },
            Paper { black: 1.95, bend: 2.05, base: 0.0 },
        ],
    }),
};

#[rustfmt::skip]
static INSTANT: Treatment = Treatment {
    kelvin: 5500,
    filter: [
        1.04, 0.0,  0.0,
        0.0,  1.0,  0.0,
        0.0,  0.06, 0.86,
    ],
    // The veil of a simple lens.
    halos: &[
        Halo { share: 0.01, layers: [1.0, 0.5, 0.25], shape: BASE },
        Halo { share: 0.08, layers: [1.0, 0.8, 0.6], shape: MIST },
    ],
    coarseness: 1.0,
    finish: Finish::Graded(Grade {
        extra_stops: 1.0,
        // Dyes that run into each other lose a quarter of their colour.
        separation: [
            5.0 / 6.0,  1.0 / 12.0, 1.0 / 12.0,
            1.0 / 12.0, 5.0 / 6.0,  1.0 / 12.0,
            1.0 / 12.0, 1.0 / 12.0, 5.0 / 6.0,
        ],
        // Cream where nothing is printed, and a cold grey where everything is.
        papers: [
            Paper { black: 1.75, bend: 2.45, base: 0.01 },
            Paper { black: 1.7, bend: 2.45, base: 0.02 },
            Paper { black: 1.65, bend: 2.45, base: 0.04 },
        ],
    }),
};

#[rustfmt::skip]
static SUPER_16: Treatment = Treatment {
    kelvin: 5000,
    // Red and green layers that see much of each other's light: leaves lose colour but stay green, and
    // red turns towards brick.
    filter: [
        0.88, 0.12, 0.0,
        0.12, 0.88, 0.0,
        0.0,  0.12, 0.84,
    ],
    halos: &[Halo { share: 0.025, layers: [1.0, 0.35, 0.08], shape: BASE }],
    // Only the grain is that of the short frame. The glow and the sharpness are still those of the
    // long one.
    coarseness: SUPER16_COARSENESS,
    finish: Finish::Graded(Grade {
        extra_stops: 0.6,
        // Green gives up most of its colour, and red keeps its own.
        separation: [
            1.08, -0.04, -0.04,
            0.08,  0.84,  0.08,
            0.0,   0.06,  0.94,
        ],
        papers: [
            Paper { black: 2.3, bend: 1.95, base: 0.0 },
            Paper { black: 2.15, bend: 2.0, base: 0.0 },
            Paper { black: 2.2, bend: 1.88, base: 0.0 },
        ],
    }),
};

#[rustfmt::skip]
static BLACK_SUN: Treatment = Treatment {
    kelvin: 5500,
    // An orange filter: no blue at all, which darkens the sky, and enough green to keep leaves near
    // the tone they have to the eye. More red would darken both. Leaves only shine in infrared, which
    // phone cameras filter out.
    filter: [
        0.6, 0.4, 0.0,
        0.6, 0.4, 0.0,
        0.6, 0.4, 0.0,
    ],
    // Film without a backing to stop halation.
    halos: &[Halo { share: 0.05, layers: [1.0, 1.0, 1.0], shape: BASE }],
    coarseness: 1.0,
    finish: Finish::BlackAndWhite(Paper { black: 3.2, bend: 1.48, base: 0.0 }),
};

#[rustfmt::skip]
static ORTHO: Treatment = Treatment {
    kelvin: 5500,
    // Green and blue make the picture, so red paint goes dark, and a blue sky comes out paler than a
    // grey card.
    //
    // The little red is there for detail. The green and the blue layer lose light to the red channel
    // of a camera whose channels overlap. Without any red, strong reds would come to less than no
    // light and print as one flat black. By day, this much makes up for that with the colour matrices
    // of a Galaxy S23, and of the cameras in the tests.
    filter: [
        0.12, 0.5, 0.38,
        0.12, 0.5, 0.38,
        0.12, 0.5, 0.38,
    ],
    halos: &[Halo { share: 0.03, layers: [1.0, 1.0, 1.0], shape: BASE }],
    coarseness: 1.0,
    // A little softer in the dark than Silver, as that is where reds and deep skin end up.
    finish: Finish::BlackAndWhite(Paper { black: 2.7, bend: 1.62, base: 0.0 }),
};

#[rustfmt::skip]
static OVERCAST: Treatment = Treatment {
    kelvin: 5500,
    // The red layer takes a tenth of its light from blue. That greys a sky, which has little red of its
    // own, and hardly shows in skin.
    filter: [
        0.9,  0.0,  0.1,
        0.04, 0.88, 0.08,
        0.0,  0.12, 0.86,
    ],
    halos: &[Halo { share: 0.012, layers: [1.0, 0.5, 0.25], shape: BASE }],
    coarseness: 1.0,
    finish: Finish::Graded(Grade {
        // Little enough for shadows to stay down.
        extra_stops: 0.5,
        // Green and blue give up colour to each other. Red keeps its own, which is most of what skin
        // has. Bleach Bypass mutes all three alike.
        separation: [
            0.98, 0.02, 0.0,
            0.06, 0.83, 0.11,
            0.0,  0.17, 0.83,
        ],
        papers: [
            Paper { black: 2.68, bend: 1.84, base: 0.0 },
            Paper { black: 2.66, bend: 1.84, base: 0.0 },
            Paper { black: 2.62, bend: 1.82, base: 0.0 },
        ],
    }),
};

#[rustfmt::skip]
static AFTERNOON: Treatment = Treatment {
    kelvin: 5500,
    // Only a little warm, so that grey stays far closer to neutral than in Ochre. The papers add the
    // amber where it is bright.
    filter: [
        1.07, 0.02, 0.0,
        0.0,  1.0,  0.0,
        0.0,  0.02, 0.85,
    ],
    halos: &[
        Halo { share: 0.02, layers: [1.0, 0.45, 0.08], shape: BASE },
        // Stronger and warmer than in Daylight, so bright edges glow amber.
        Halo { share: 0.055, layers: [1.0, 0.7, 0.25], shape: IRRADIATION },
    ],
    coarseness: 1.0,
    finish: Finish::Graded(Grade {
        extra_stops: 0.55,
        separation: [
             1.12, -0.06, -0.06,
            -0.02,  1.04, -0.02,
            -0.02, -0.04,  1.06,
        ],
        // Red bends the most and blue the least, so blue lags behind in highlights, which turn amber.
        // That alone would leave shadows blue, which the filter and a black nearly as deep as that of the
        // others take back. The paper is only just off white, as more would tint lamps.
        papers: [
            Paper { black: 2.75, bend: 2.04, base: 0.0 },
            Paper { black: 2.75, bend: 1.89, base: 0.005 },
            Paper { black: 2.7, bend: 1.7, base: 0.01 },
        ],
    }),
};

#[rustfmt::skip]
static MATINEE: Treatment = Treatment {
    kelvin: 5500,
    filter: [
        0.97, 0.03, 0.0,
        0.0,  1.0,  0.02,
        0.0,  0.08, 0.86,
    ],
    halos: &[
        Halo { share: 0.018, layers: [1.0, 0.45, 0.15], shape: BASE },
        // Nearly white, like the light of a projector on its screen.
        Halo { share: 0.045, layers: [1.0, 0.88, 0.65], shape: IRRADIATION },
    ],
    coarseness: 1.0,
    finish: Finish::Graded(Grade {
        extra_stops: 1.0,
        // Leaves lose colour to the blue next to them, which makes them softer and cooler. Red stays
        // out of it, for the sake of skin.
        separation: [
            0.98, 0.0,  0.02,
            0.04, 0.88, 0.08,
            0.0,  0.14, 0.86,
        ],
        // Green has the lightest black, so the dark turns green, where that of Lagoon is cyan. All
        // three are pale enough to keep shadows open, and rise gently to a paper just off white.
        papers: [
            Paper { black: 2.28, bend: 2.0, base: 0.01 },
            Paper { black: 2.02, bend: 2.17, base: 0.005 },
            Paper { black: 2.24, bend: 2.0, base: 0.016 },
        ],
    }),
};

#[rustfmt::skip]
static TWO_STRIP: Treatment = Treatment {
    kelvin: 5500,
    // The strip for green and blue sees both, so each of their layers takes some of the other's light.
    // Not half of it: leaves reflect so little blue that they would turn brown.
    filter: [
        1.0, 0.0, 0.0,
        0.0, 0.9, 0.1,
        0.0, 0.2, 0.78,
    ],
    halos: &[
        Halo { share: 0.02, layers: [1.0, 0.45, 0.35], shape: BASE },
        Halo { share: 0.03, layers: [1.0, 0.65, 0.55], shape: IRRADIATION },
    ],
    coarseness: 1.0,
    finish: Finish::Graded(Grade {
        extra_stops: 0.6,
        // Two dyes set red against green, and what blue prints comes mostly from green. That takes
        // leaves to jade and skies to turquoise. Blue also loses to red, or skin would turn pink. And
        // red follows blue a little: yellowish leaves have next to none, so they lose red and stay
        // green.
        separation: [
             1.1,  -0.4,  0.3,
            -0.12,  0.98, 0.14,
            -0.26,  0.72, 0.54,
        ],
        // One paper for all keeps grey neutral from the shadows to the highlights.
        papers: [Paper { black: 2.65, bend: 1.85, base: 0.0 }; 3],
    }),
};

#[cfg(test)]
mod tests {
    use super::*;

    /// LookTest.kt has the same table for the other side.
    #[test]
    fn keeps_the_places_and_balances_that_the_app_knows() {
        let known = [
            (Look::Tungsten, 3200),
            (Look::Midnight, 3200),
            (Look::Silver, 3200),
            (Look::NightCity, 4000),
            (Look::Daylight, 5500),
            (Look::Ochre, 5500),
            (Look::ThreeStrip, 5500),
            (Look::Portrait, 5500),
            (Look::BleachBypass, 5500),
            (Look::Lagoon, 5000),
            (Look::Instant, 5500),
            (Look::Super16, 5000),
            (Look::BlackSun, 5500),
            (Look::Ortho, 5500),
            (Look::Overcast, 5500),
            (Look::Afternoon, 5500),
            (Look::Matinee, 5500),
            (Look::TwoStrip, 5500),
        ];
        assert_eq!(Look::ALL.map(|look| (look, look.kelvin())), known);
    }
}
