//! The latent: how much light each layer took, in the codes every developer reads.

use super::math::log2;
use crate::dng::Area;

/// Codes per stop.
pub const STEPS: f64 = 2048.0;

/// Stops from 18% grey to code 0. The codes end as far above grey.
pub const DEPTH: f64 = 16.0;

/// The exposure of part of the frame.
///
/// Codes count 1/2048 stop up from 16 stops under 18% grey, which is 32768. Code 0 also stands for
/// no light at all, and 65535 for anything brighter.
#[derive(Clone, Copy)]
pub struct Latent<'a> {
    /// The pixels held, in the frame's coordinates: those to develop and the margin asked for, as
    /// far as the frame reaches.
    pub area: Area,
    /// The red, green and blue layer, each row by row without gaps.
    pub codes: [&'a [u16]; 3],
}

/// The code of an exposure, where 1 is 18% grey.
#[inline(always)]
pub fn code(exposure: f32) -> u16 {
    // Numbers that are not positive, or not numbers, become the smallest one: far below code 0.
    let light = f64::from(exposure.max(f32::MIN_POSITIVE));
    // The conversion rounds down and clamps.
    ((log2(light) + DEPTH) * STEPS + 0.5) as u16
}

/// The exposure in stops from 18% grey that a code stands for.
pub fn stops(code: u16) -> f64 {
    f64::from(code) / STEPS - DEPTH
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn counts_stops_from_grey() {
        assert_eq!(code(1.0), 32768);
        assert_eq!(code(2.0), 34816);
        assert_eq!(code(0.5), 30720);
        assert_eq!(code(2f32.powi(-16)), 0);
        assert_eq!(code(2f32.powf(1.5 / 2048.0)), 32770);
        for at in [1, 1000, 32769, 65534] {
            assert_eq!(code(2f64.powf(stops(at)) as f32), at);
        }
    }

    #[test]
    fn clamps_whatever_is_not_an_exposure() {
        for dark in [0.0, -0.0, -1.0, f32::MIN, f32::NEG_INFINITY, f32::NAN, 1e-45, 1e-9] {
            assert_eq!(code(dark), 0, "{dark}");
        }
        for bright in [65536.0, 1e30, f32::MAX, f32::INFINITY] {
            assert_eq!(code(bright), 65535, "{bright}");
        }
    }

    /// Every number from 1 to 4, over two joints of the mantissa.
    #[test]
    fn never_falls_as_exposure_rises() {
        let bits = 1f32.to_bits()..=4f32.to_bits();
        let mut last = 0;
        let mut checksum = 0xcbf2_9ce4_8422_2325u64;
        for exposure in bits.map(f32::from_bits) {
            let code = code(exposure);
            assert!(code == last || code == last + 1 || last == 0, "{exposure}");
            last = code;
            checksum = (checksum ^ u64::from(code)).wrapping_mul(0x100_0000_01b3);
        }
        assert_eq!(last, 36864);
        // The same on every platform, or a microscope would not find the grain of its scan.
        assert_eq!(checksum, 0x3999_a7c6_3d94_5357);
    }
}
