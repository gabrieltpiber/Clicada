//! Kodak's published curves for VISION3 500T 5219, the plausibility check named in the design.
//!
//! Read from the vector artwork of the "Diffuse rms Granularity Curves" chart in data sheet
//! H-1-5219t, by interpolating each plotted line at 19 even steps of log exposure and scaling by
//! the printed axis ticks. Granularity is the standard deviation of density x 1000 through a
//! 48 µm aperture.

/// `[density, granularity]` at each of the [`stops`].
pub type Curve = [[f64; 2]; 19];

/// Stops from 18% grey of the reading at `index`.
///
/// This chart has a relative exposure axis. Sliding its density curves over the sheet's
/// "Characteristic Curves", which are marked in camera stops, puts grey at 2.370 for all three
/// layers (red 2.380, green 2.360, blue 2.370).
pub fn stops(index: usize) -> f64 {
    let log_exposure = 0.25 * (index + 1) as f64;
    (log_exposure - 2.370) * std::f64::consts::LOG2_10
}

pub const RED: Curve = [
    [0.213, 5.40],
    [0.213, 5.50],
    [0.217, 5.70],
    [0.232, 6.90],
    [0.275, 8.88],
    [0.382, 10.50],
    [0.522, 9.00],
    [0.645, 7.39],
    [0.780, 6.90],
    [0.918, 6.29],
    [1.050, 6.00],
    [1.198, 6.40],
    [1.328, 6.40],
    [1.468, 6.00],
    [1.585, 6.00],
    [1.705, 5.70],
    [1.811, 5.40],
    [1.896, 5.29],
    [1.958, 5.10],
];

pub const GREEN: Curve = [
    [0.600, 7.49],
    [0.600, 7.49],
    [0.606, 7.99],
    [0.624, 9.60],
    [0.680, 12.67],
    [0.808, 13.77],
    [0.972, 11.00],
    [1.124, 9.28],
    [1.299, 8.88],
    [1.462, 7.59],
    [1.598, 7.10],
    [1.739, 7.49],
    [1.882, 8.09],
    [2.061, 8.28],
    [2.220, 7.89],
    [2.366, 7.59],
    [2.491, 6.99],
    [2.590, 6.60],
    [2.662, 6.00],
];

pub const BLUE: Curve = [
    [0.902, 27.14],
    [0.899, 27.70],
    [0.912, 27.49],
    [0.945, 29.40],
    [1.016, 30.87],
    [1.127, 31.04],
    [1.274, 28.57],
    [1.427, 23.79],
    [1.584, 20.49],
    [1.729, 19.26],
    [1.875, 19.16],
    [2.028, 19.66],
    [2.166, 20.17],
    [2.328, 19.97],
    [2.466, 19.46],
    [2.603, 16.67],
    [2.727, 14.80],
    [2.829, 13.18],
    [2.905, 11.59],
];
