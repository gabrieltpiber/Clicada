//! What the crystal model should average to, from the formulas in section 6 of the design.

use std::f64::consts::{LN_10, PI};

use camapp_engine::grain::stock::{CrystalClass, Emulsion, SLABS};

/// Radius of Kodak's microdensitometer aperture, in micrometres.
pub const APERTURE: f64 = 24.0;

/// Distance between samples in the design's reference frame, 4,000 pixels across 36 mm.
const PITCH: f64 = 9.0 / 16.0;

/// Mean density and its standard deviation through [`APERTURE`], on evenly exposed film.
///
/// The deviation is the design's, without three simplifications that together hide up to 8% of it:
///
/// - Light crosses all slabs in turn, so their transmittances multiply. The design adds up the
///   variances of single slabs, which is only the first term of that product.
/// - The kernel sees film on a grid of samples, and the slowest clouds are about one sample wide.
///   The design integrates over continuous film.
/// - Two points some way apart fit less often inside an aperture of finite size.
pub fn density(emulsion: &Emulsion, stops: f64) -> [f64; 2] {
    let classes = [0, 1, 2].map(|index| Slab::new(&emulsion.classes[index], stops));
    let stack = |each: &dyn Fn(&Slab) -> f64| -> f64 {
        classes.iter().zip(SLABS).map(|(slab, slabs)| each(slab).powi(slabs as i32)).product()
    };
    let density = emulsion.base - stack(&|slab| slab.transmittance).log10();

    let widest = classes.iter().map(|slab| slab.radius).fold(0.0, f64::max);
    let reach = (2.0 * widest / PITCH) as u32;
    let covariance = |x: u32, y: u32| {
        let apart = f64::from(x).hypot(f64::from(y)) * PITCH;
        if apart > 2.0 * widest {
            return 0.0;
        }
        (stack(&|slab| 1.0 + slab.covariance(apart)) - 1.0) * overlap(apart / APERTURE)
    };
    // Turning and mirroring this eighth of the plane covers every offset between two samples but
    // none at all. Offsets on its two edges are their own mirror image.
    let eighth = (1..=reach).flat_map(|x| (0..=x).map(move |y| (x, y)));
    let images = |x, y| if y == 0 || y == x { 4.0 } else { 8.0 };
    let total =
        covariance(0, 0) + eighth.map(|(x, y)| images(x, y) * covariance(x, y)).sum::<f64>();
    let variance = total * PITCH * PITCH / (PI * APERTURE * APERTURE);
    [density, variance.sqrt() / LN_10]
}

/// One slab of a crystal class at one exposure.
struct Slab {
    radius: f64,
    /// `ν`: how many clouds cover a point on average.
    clouds: f64,
    transmittance: f64,
    /// How much a cloud changes the light at a point, relative to the mean, squared.
    contrast: f64,
}

impl Slab {
    fn new(class: &CrystalClass, stops: f64) -> Self {
        let clouds = class.crystals * class.developed(stops) * PI * class.radius * class.radius;
        // `1 − 10^−d`: the share of light a cloud takes.
        let dye = 1.0 - 10f64.powf(-class.density);
        let transmittance = 1.0 + (-clouds).exp_m1() * dye;
        let contrast = (dye / transmittance).powi(2) * (-2.0 * clouds).exp();
        Self { radius: class.radius, clouds, transmittance, contrast }
    }

    /// How the transmittances of two points `apart` micrometres vary together, relative to the
    /// mean squared.
    fn covariance(&self, apart: f64) -> f64 {
        if apart >= 2.0 * self.radius {
            return 0.0;
        }
        self.contrast * (self.clouds * overlap(apart / self.radius)).exp_m1()
    }
}

/// `s(u)`: the shared fraction of two equal disks with centres `u` radii apart.
fn overlap(u: f64) -> f64 {
    let half = (u / 2.0).min(1.0);
    2.0 / PI * (half.acos() - half * (1.0 - half * half).sqrt())
}
