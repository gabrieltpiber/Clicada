//! The looks a photo can be developed in.
//!
//! All of them share one stock, its crystals and its scan. A look only sets numbers that every
//! stage works with anyway, so no stage has to ask which look it is developing. They are CamApp's
//! own proposals. None is modelled on a film that is sold.

use super::print::Paper;

/// How a night should look.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Look {
    /// Lamplight is grey, daylight is blue, and lamps glow red.
    Tungsten,
    /// Lamplight turns to cold steel, red sinks into the dark, and lamps glow blue.
    Midnight,
    /// Black and white, with deep blacks and shadows that stay apart. Lamps glow white.
    Silver,
}

/// What sets a look apart from the others.
pub struct Treatment {
    /// The filter in front of the lens: how much each layer takes of the light that the red, the
    /// green and the blue one would get without it, row by row.
    pub filter: [f32; 9],
    /// How halation divides between the red, green and blue layer. Only the proportions count.
    pub glow: [f64; 3],
    /// The paper for a print in black and white. Without one, the photo prints in colour.
    pub black_and_white: Option<Paper>,
}

impl Look {
    pub(super) fn treatment(self) -> &'static Treatment {
        match self {
            Self::Tungsten => &TUNGSTEN,
            Self::Midnight => &MIDNIGHT,
            Self::Silver => &SILVER,
        }
    }
}

#[rustfmt::skip]
static TUNGSTEN: Treatment = Treatment {
    filter: [
        1.0, 0.0, 0.0,
        0.0, 1.0, 0.0,
        0.0, 0.0, 1.0,
    ],
    // Red lies next to the base, where the light comes back from.
    glow: [1.0, 0.25, 0.05],
    black_and_white: None,
};

#[rustfmt::skip]
static MIDNIGHT: Treatment = Treatment {
    // Mostly takes light away. Half a stop more blue is little enough for highlights to keep their
    // detail, and for the noise of a sensor that sees little blue in lamplight.
    filter: [
        0.62, 0.0, 0.0,
        0.0,  0.9, 0.0,
        0.0,  0.0, 1.4,
    ],
    // As if the film were coated the other way round, with blue next to the base.
    glow: [0.05, 0.25, 1.0],
    black_and_white: None,
};

#[rustfmt::skip]
static SILVER: Treatment = Treatment {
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
    glow: [1.0, 1.0, 1.0],
    // The deeper black adds contrast all the way up. The softer bend keeps it from closing up the
    // shadows.
    black_and_white: Some(Paper { black: 2.8, bend: 1.6 }),
};
