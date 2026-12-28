//! The camera a photo is taken with, as far as it isn't the phone: a body that takes one gauge of film,
//! a lens, how far that is zoomed in, and the shape that the picture is cut to.
//!
//! Nothing here is about colour. A [`Look`](crate::film::Look) decides that, on any body.

use crate::dng::{Area, Dng, Source};
use crate::error::{Result, ensure};
use crate::grain::{HALF_FRAME_COARSENESS, MEDIUM_COARSENESS, SUPER16_COARSENESS};
use crate::upright::Upright;

/// The focal length at which a kit takes in as much of the photo as its [`Aspect`] allows.
const WIDEST_MM: u32 = 35;
const FOCALS_MM: [u32; 3] = [WIDEST_MM, 50, 70];

/// A camera body, named after the film it takes. That only decides how coarse the grain is. The shape of the
/// picture is up to the [`Aspect`].
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Body {
    /// 16 mm cinema film.
    Super16,
    /// 35 mm film with two pictures in the place of one.
    HalfFrame,
    /// 35 mm film.
    FullFrame,
    /// 120 roll film.
    MediumFormat,
}

/// The shape that a picture is cut to. All but [`Self::Square`] turn with the photo.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Aspect {
    /// That of the photo itself, so nothing is cut off.
    Full,
    ThreeTwo,
    FourFive,
    Square,
    Wide,
}

/// A lens. How each one draws is in `film/lens.rs`.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Optic {
    /// Leaves the light as the phone saw it.
    Standard,
    /// Strays some of the light, which shows as a veil around anything bright.
    SoftFocus,
    /// Loses light towards the corners, and blue the most.
    VintageCompact,
    /// Sharp in the middle alone, and dark in the corners.
    PlasticGlass,
}

impl Body {
    /// The app knows bodies by their places in this, so new ones go at the end and none ever moves.
    pub const ALL: [Self; 4] =
        [Self::Super16, Self::HalfFrame, Self::FullFrame, Self::MediumFormat];

    /// How many times as [coarse](crate::stock::Stock::coarser) as on 35 mm film its grain is, once
    /// its pictures are as large.
    pub(crate) fn coarseness(self) -> f64 {
        match self {
            Self::Super16 => SUPER16_COARSENESS,
            Self::HalfFrame => HALF_FRAME_COARSENESS,
            Self::FullFrame => 1.0,
            Self::MediumFormat => MEDIUM_COARSENESS,
        }
    }
}

impl Aspect {
    /// Like [`Body::ALL`].
    pub const ALL: [Self; 5] =
        [Self::Full, Self::ThreeTwo, Self::FourFive, Self::Square, Self::Wide];

    /// Width to height of an upright picture, or nothing if that is up to the photo. CameraKit.kt has the
    /// same.
    fn ratio(self, landscape: bool) -> Option<[usize; 2]> {
        let [long, short] = match self {
            Self::Full => return None,
            Self::ThreeTwo => [3, 2],
            Self::FourFive => [5, 4],
            Self::Square => [1, 1],
            Self::Wide => [16, 9],
        };
        Some(if landscape { [long, short] } else { [short, long] })
    }
}

impl Optic {
    /// Like [`Body::ALL`].
    pub const ALL: [Self; 4] =
        [Self::Standard, Self::SoftFocus, Self::VintageCompact, Self::PlasticGlass];
}

/// A body with a lens on it, and the shape that its pictures are cut to.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Kit {
    pub(crate) body: Body,
    pub(crate) optic: Optic,
    focal_mm: u32,
    aspect: Aspect,
}

impl Kit {
    /// `focal_mm` is 35, 50 or 70. The longer ones see that much less of the photo. Its pixels stay as
    /// they are, so the scan gets smaller.
    pub fn new(body: Body, optic: Optic, focal_mm: u32, aspect: Aspect) -> Result<Self> {
        ensure!(FOCALS_MM.contains(&focal_mm), "No lens has a focal length of {focal_mm} mm.");
        Ok(Self { body, optic, focal_mm, aspect })
    }

    /// What it takes in of an upright photo of this size: the largest rectangle of its aspect around
    /// the middle, zoomed in.
    fn frame(&self, (width, height): (usize, usize)) -> Area {
        let fitted = match self.aspect.ratio(width >= height) {
            None => [width, height],
            Some([across, down]) if width * down <= height * across => {
                [width, width * down / across]
            }
            Some([across, down]) => [height * across / down, height],
        };
        let zoomed = |side: usize| (side * WIDEST_MM as usize / self.focal_mm as usize).max(1);
        let [across, down] = fitted.map(zoomed);
        Area { left: (width - across) / 2, top: (height - down) / 2, width: across, height: down }
    }

    /// Leaves of the photo's crop what this takes in. Everything after that takes it for the whole photo.
    pub(crate) fn crop<S: Source>(&self, dng: &mut Dng<S>) -> Result<()> {
        let upright = Upright::new(dng.orientation, dng.crop.width, dng.crop.height);
        let area = upright.sensor_area(self.frame(upright.size()))?;
        let (left, top) = (dng.crop.left + area.left, dng.crop.top + area.top);
        dng.crop = Area { left, top, ..area };
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn frame(body: Body, aspect: Aspect, focal_mm: u32, size: (usize, usize)) -> [usize; 4] {
        let kit = Kit::new(body, Optic::Standard, focal_mm, aspect).unwrap();
        let Area { left, top, width, height } = kit.frame(size);
        [left, top, width, height]
    }

    /// The app passes their places as numbers, so a changed order would take photos with another camera. The
    /// enums of CameraKit.kt have the same one.
    #[test]
    fn keeps_every_body_lens_and_aspect_in_its_place() {
        assert_eq!(format!("{:?}", Body::ALL), "[Super16, HalfFrame, FullFrame, MediumFormat]");
        let optics = "[Standard, SoftFocus, VintageCompact, PlasticGlass]";
        assert_eq!(format!("{:?}", Optic::ALL), optics);
        assert_eq!(format!("{:?}", Aspect::ALL), "[Full, ThreeTwo, FourFive, Square, Wide]");
    }

    #[test]
    fn cuts_nothing_off_the_full_sensor() {
        for (width, height) in
            [(4080, 3060), (3060, 4080), (6000, 4000), (4000, 6000), (3000, 3000), (4079, 3061)]
        {
            for body in Body::ALL {
                let whole = [0, 0, width, height];
                assert_eq!(frame(body, Aspect::Full, 35, (width, height)), whole, "{body:?}");
            }
        }
    }

    /// CameraKitTest.kt has the same shapes for the other side.
    #[test]
    fn takes_in_the_largest_frame_of_its_aspect_however_it_is_held() {
        for (aspect, [left, top, width, height]) in [
            (Aspect::Full, [0, 0, 4080, 3060]),
            (Aspect::ThreeTwo, [0, 170, 4080, 2720]),
            (Aspect::FourFive, [127, 0, 3825, 3060]),
            (Aspect::Square, [510, 0, 3060, 3060]),
            (Aspect::Wide, [0, 382, 4080, 2295]),
        ] {
            for body in Body::ALL {
                let what = format!("{aspect:?} on {body:?}");
                let lying = frame(body, aspect, 35, (4080, 3060));
                assert_eq!(lying, [left, top, width, height], "{what}");
                // Standing, it is the same frame on its side, and no less of the photo.
                let standing = frame(body, aspect, 35, (3060, 4080));
                assert_eq!(standing, [top, left, height, width], "{what}");
            }
        }
    }

    /// Of a photo that is wider than 4:3, the wide shapes take in the whole width or height too.
    #[test]
    fn fits_its_aspect_into_photos_of_other_shapes() {
        for (aspect, size, expected) in [
            (Aspect::ThreeTwo, (6000, 4000), [0, 0, 6000, 4000]),
            (Aspect::ThreeTwo, (4000, 2250), [312, 0, 3375, 2250]),
            (Aspect::Wide, (4000, 2250), [0, 0, 4000, 2250]),
            (Aspect::Wide, (4000, 1000), [1111, 0, 1777, 1000]),
            // A square photo counts as lying.
            (Aspect::ThreeTwo, (3000, 3000), [0, 500, 3000, 2000]),
        ] {
            assert_eq!(
                frame(Body::FullFrame, aspect, 35, size),
                expected,
                "{aspect:?} of {size:?}"
            );
        }
    }

    #[test]
    fn zooms_into_the_middle() {
        for (aspect, focal_mm, expected) in [
            (Aspect::Full, 50, [612, 459, 2856, 2142]),
            (Aspect::Full, 70, [1020, 765, 2040, 1530]),
            (Aspect::ThreeTwo, 50, [612, 578, 2856, 1904]),
            (Aspect::ThreeTwo, 70, [1020, 850, 2040, 1360]),
            (Aspect::Square, 50, [969, 459, 2142, 2142]),
            (Aspect::Square, 70, [1275, 765, 1530, 1530]),
        ] {
            let found = frame(Body::FullFrame, aspect, focal_mm, (4080, 3060));
            assert_eq!(found, expected, "{aspect:?} at {focal_mm} mm");
        }
        assert_eq!(frame(Body::Super16, Aspect::Full, 70, (3060, 4080)), [765, 1020, 1530, 2040]);
    }

    #[test]
    fn stays_inside_photos_of_any_size() {
        let sizes = (1..30).flat_map(|width| (1..30).map(move |height| (width, height)));
        for (width, height) in sizes {
            for (body, aspect) in
                Body::ALL.into_iter().flat_map(|body| Aspect::ALL.map(|aspect| (body, aspect)))
            {
                for focal_mm in FOCALS_MM {
                    let what = format!("{body:?} {aspect:?} {focal_mm} of {width}x{height}");
                    let [left, top, across, down] = frame(body, aspect, focal_mm, (width, height));
                    assert!(across > 0 && down > 0, "{what} sees nothing");
                    assert!(left + across <= width && top + down <= height, "{what}");
                }
            }
        }
    }

    #[test]
    fn refuses_lenses_that_nobody_has() {
        for focal_mm in [0, 34, 36, 71, u32::MAX] {
            let kit = Kit::new(Body::FullFrame, Optic::Standard, focal_mm, Aspect::Full);
            assert!(kit.is_err(), "{focal_mm}");
        }
    }
}
