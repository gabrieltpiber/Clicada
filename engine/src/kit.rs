//! The camera a photo is taken with, as far as it isn't the phone: a body that takes one format of film,
//! a lens, and how far that is zoomed in.
//!
//! Nothing here is about colour. A [`Look`](crate::film::Look) decides that, on any body.

use crate::dng::{Area, Dng, Source};
use crate::error::{Result, ensure};
use crate::grain::{HALF_FRAME_COARSENESS, MEDIUM_COARSENESS, SUPER16_COARSENESS};
use crate::upright::Upright;

/// The focal length at which a kit takes in as much of the photo as its format allows.
const WIDEST_MM: u32 = 35;
const FOCALS_MM: [u32; 3] = [WIDEST_MM, 50, 70];

/// A camera body, named after the film it takes.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Body {
    /// Always wide, however it is held.
    Super16,
    /// Two upright pictures share a frame of 35 mm film, so it is upright however it is held.
    HalfFrame,
    /// 35 mm film, turned as the photo is.
    FullFrame,
    /// Square.
    MediumFormat,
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

    /// Width to height of its pictures, upright. CameraKit.kt has the same.
    fn aspect(self, landscape: bool) -> [usize; 2] {
        match self {
            Self::Super16 => [5, 3],
            Self::HalfFrame => [3, 4],
            Self::FullFrame if landscape => [3, 2],
            Self::FullFrame => [2, 3],
            Self::MediumFormat => [1, 1],
        }
    }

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

impl Optic {
    /// Like [`Body::ALL`].
    pub const ALL: [Self; 4] =
        [Self::Standard, Self::SoftFocus, Self::VintageCompact, Self::PlasticGlass];
}

/// A body with a lens on it.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Kit {
    pub(crate) body: Body,
    pub(crate) optic: Optic,
    focal_mm: u32,
}

impl Kit {
    /// `focal_mm` is 35, 50 or 70. The longer ones see that much less of the photo. Its pixels stay as
    /// they are, so the scan gets smaller.
    pub fn new(body: Body, optic: Optic, focal_mm: u32) -> Result<Self> {
        ensure!(FOCALS_MM.contains(&focal_mm), "No lens has a focal length of {focal_mm} mm.");
        Ok(Self { body, optic, focal_mm })
    }

    /// What it takes in of an upright photo of this size: the largest rectangle of its format around
    /// the middle, zoomed in.
    fn frame(&self, (width, height): (usize, usize)) -> Area {
        let [across, down] = self.body.aspect(width >= height);
        let fitted = if width * down <= height * across {
            [width, width * down / across]
        } else {
            [height * across / down, height]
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

    fn frame(body: Body, focal_mm: u32, size: (usize, usize)) -> [usize; 4] {
        let kit = Kit::new(body, Optic::Standard, focal_mm).unwrap();
        let Area { left, top, width, height } = kit.frame(size);
        [left, top, width, height]
    }

    /// The app passes their places as numbers, so a changed order would take photos with another camera. The
    /// enums of CameraKit.kt have the same one.
    #[test]
    fn keeps_every_body_and_lens_in_its_place() {
        assert_eq!(format!("{:?}", Body::ALL), "[Super16, HalfFrame, FullFrame, MediumFormat]");
        let optics = "[Standard, SoftFocus, VintageCompact, PlasticGlass]";
        assert_eq!(format!("{:?}", Optic::ALL), optics);
    }

    /// CameraKitTest.kt has the same formats for the other side.
    #[test]
    fn takes_in_the_largest_frame_of_its_format() {
        let (lying, standing) = ((4080, 3060), (3060, 4080));
        for (body, across, upright) in [
            (Body::Super16, [0, 306, 4080, 2448], [0, 1122, 3060, 1836]),
            (Body::HalfFrame, [892, 0, 2295, 3060], [0, 0, 3060, 4080]),
            (Body::FullFrame, [0, 170, 4080, 2720], [170, 0, 2720, 4080]),
            (Body::MediumFormat, [510, 0, 3060, 3060], [0, 510, 3060, 3060]),
        ] {
            assert_eq!(frame(body, 35, lying), across, "{body:?}");
            assert_eq!(frame(body, 35, standing), upright, "{body:?}");
        }
    }

    #[test]
    fn zooms_into_the_middle() {
        assert_eq!(frame(Body::FullFrame, 50, (4080, 3060)), [612, 578, 2856, 1904]);
        assert_eq!(frame(Body::FullFrame, 70, (4080, 3060)), [1020, 850, 2040, 1360]);
    }

    #[test]
    fn stays_inside_photos_of_any_size() {
        for (width, height) in (1..30).flat_map(|width| (1..30).map(move |height| (width, height)))
        {
            for (body, focal_mm) in
                Body::ALL.into_iter().flat_map(|body| FOCALS_MM.map(|focal_mm| (body, focal_mm)))
            {
                let [left, top, across, down] = frame(body, focal_mm, (width, height));
                assert!(across > 0 && down > 0, "{body:?} sees nothing of {width}x{height}");
                assert!(left + across <= width && top + down <= height, "{body:?}");
            }
        }
    }

    #[test]
    fn refuses_lenses_that_nobody_has() {
        for focal_mm in [0, 34, 36, 71, u32::MAX] {
            assert!(Kit::new(Body::FullFrame, Optic::Standard, focal_mm).is_err(), "{focal_mm}");
        }
    }
}
