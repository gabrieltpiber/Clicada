//! The looks a photo can be developed in.
//!
//! All of them share one stock, its crystals and its scan. A look only sets numbers that every
//! stage works with anyway, so no stage has to ask which look it is developing. They are CamApp's
//! own proposals. None is modelled on a film that is sold.

use super::halation::{BASE, Halo, MIST};
use super::print::{Finish, Grade, Paper};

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
    /// For the day: natural colours, a little warm, with open shadows and hardly any glow.
    Daylight,
}

/// What sets a look apart from the others.
pub struct Treatment {
    /// The colour temperature of the light in which the film sees grey as grey, unless the
    /// photographer picks another.
    pub kelvin: u32,
    /// The filter in front of the lens: how much each layer takes of the light that the red, the
    /// green and the blue one would get without it, row by row.
    pub filter: [f32; 9],
    /// The glows around light.
    pub halos: &'static [Halo],
    /// How the negative is printed.
    pub finish: Finish,
}

impl Treatment {
    /// The least light in a layer that glows. Anything darker counts as this much.
    ///
    /// Noise glows as it is, so that it still evens out to nothing. A filter that takes light of one
    /// layer away from another can leave a lit pixel with far less than none, though, and that must
    /// not put out the light around it.
    pub fn least_glowing(&self) -> f32 {
        if self.filter.iter().any(|&share| share < 0.0) { 0.0 } else { f32::NEG_INFINITY }
    }
}

impl Look {
    pub const ALL: [Self; 5] =
        [Self::Tungsten, Self::Midnight, Self::Silver, Self::NightCity, Self::Daylight];

    pub(super) fn treatment(self) -> &'static Treatment {
        match self {
            Self::Tungsten => &TUNGSTEN,
            Self::Midnight => &MIDNIGHT,
            Self::Silver => &SILVER,
            Self::NightCity => &NIGHT_CITY,
            Self::Daylight => &DAYLIGHT,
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
    // The deeper black adds contrast all the way up. The softer bend keeps it from closing up the
    // shadows.
    finish: Finish::BlackAndWhite(Paper { black: 2.8, bend: 1.6 }),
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
            Paper { black: 2.35, bend: 1.9 },
            Paper { black: 2.2, bend: 2.0 },
            Paper { black: 1.8, bend: 2.15 },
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
    halos: &[Halo { share: 0.01, layers: [1.0, 0.35, 0.08], shape: BASE }],
    finish: Finish::Graded(Grade {
        extra_stops: 1.0,
        separation: [
            1.0, 0.0, 0.0,
            0.0, 1.0, 0.0,
            0.0, 0.0, 1.0,
        ],
        papers: [
            Paper { black: 2.2, bend: 2.1 },
            Paper { black: 2.2, bend: 2.1 },
            Paper { black: 2.1, bend: 2.05 },
        ],
    }),
};
