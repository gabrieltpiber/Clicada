//! Transcendental functions that give the same bits on every platform.

use std::f64::consts::{LN_2, SQRT_2};

/// `e^x` from basic IEEE arithmetic only, because the system `exp` differs between platforms.
/// Relative error stays below 4e-12.
///
/// # Panics
///
/// If `|x|` is over 700, near the end of the range of an `f64`. The arguments come from the
/// constants of a film stock and a limited exposure, so getting here is a mistake in our own code.
pub fn exp(x: f64) -> f64 {
    assert!(x.abs() <= 700.0, "e^{x} is out of range");
    const HALVINGS: i32 = 12;
    let small = x / f64::from(1 << HALVINGS);
    let mut term = 1.0;
    let mut sum = 1.0;
    for n in 1..=14 {
        term *= small / f64::from(n);
        sum += term;
    }
    (0..HALVINGS).fold(sum, |power, _| power * power)
}

/// The base 2 logarithm, like [`exp`]. The error stays below 1e-9 for every positive number that
/// is not subnormal, which no `f32` or integer is once converted. Anything else gives a number
/// without meaning.
#[inline(always)]
pub fn log2(x: f64) -> f64 {
    const MANTISSA_BITS: u32 = 52;
    let bits = x.to_bits();
    // Counting from the square root of a half centres the mantissa on 1.
    let exponent = bits.wrapping_sub((SQRT_2 / 2.0).to_bits()).cast_signed() >> MANTISSA_BITS;
    let mantissa = f64::from_bits(bits.wrapping_sub((exponent << MANTISSA_BITS).cast_unsigned()));

    // ln((1 + s) / (1 - s)) = 2 (s + s^3 / 3 + s^5 / 5 + ...), with s at most 0.172 here.
    let s = (mantissa - 1.0) / (mantissa + 1.0);
    let square = s * s;
    let mut series = 1.0 / 13.0;
    for odd in [11.0, 9.0, 7.0, 5.0, 3.0, 1.0] {
        series = series * square + 1.0 / odd;
    }
    f64::from(exponent as i32) + 2.0 / LN_2 * s * series
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn matches_the_system_logarithm() {
        let mut x = f64::from(f32::MIN_POSITIVE) / 8e6;
        while x < 1e39 {
            assert!((log2(x) - x.log2()).abs() < 1e-9, "{x}: {} not {}", log2(x), x.log2());
            x *= 1.000_37;
        }
        for power in -140..=127 {
            assert_eq!(log2(2f64.powi(power)), f64::from(power));
        }
    }

    #[test]
    fn matches_the_system_exponential() {
        for step in -7000..=7000 {
            let x = f64::from(step) / 10.0;
            assert!((exp(x) / x.exp() - 1.0).abs() < 4e-12, "e^{x}");
        }
    }

    #[test]
    #[should_panic(expected = "out of range")]
    fn refuses_what_would_round_to_zero() {
        exp(-700.1);
    }
}
