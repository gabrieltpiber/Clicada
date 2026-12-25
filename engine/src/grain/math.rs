//! Transcendental functions that give the same bits on every platform.

/// `e^x` from basic IEEE arithmetic only, because the system `exp` differs between platforms.
/// Relative error stays below 4e-12.
///
/// # Panics
///
/// If `|x|` is over 700, near the end of the range of an `f64`. The arguments come from the
/// constants of a film stock, so getting here is a mistake in our own code.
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

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn agrees_with_the_system() {
        for x in (-7000..=7000).map(|tenths| f64::from(tenths) / 10.0) {
            assert!((exp(x) / x.exp() - 1.0).abs() < 4e-12, "e^{x}");
        }
    }

    #[test]
    #[should_panic(expected = "out of range")]
    fn refuses_what_would_round_to_zero() {
        exp(-700.1);
    }
}
