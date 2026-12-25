//! Does the grain look like film? Test T6 of `docs/film.md`, on the kernel's own output.

mod analytic;
mod chart;
mod fit;

use std::f64::consts::PI;

use camapp_engine::grain::stock::{Emulsion, N500T};
use camapp_engine::grain::{CLEAR, Developer, Grain, Latent, Layer, Region};

use analytic::APERTURE;
use chart::Curve;
use fit::Clouds;

const LAYERS: [(Layer, &Curve, Clouds); 3] = [
    (Layer::Red, &chart::RED, Clouds::NearPublished),
    (Layer::Green, &chart::GREEN, Clouds::Published),
    (Layer::Blue, &chart::BLUE, Clouds::NearPublished),
];

fn emulsion(layer: Layer) -> &'static Emulsion {
    &N500T.layers[layer as usize]
}

/// Section 5's table: base density, slope for each log10 exposure, then granularity x 1000 in the
/// toe, at its peak and at mid scale.
#[test]
fn chart_readings_agree_with_the_design() {
    let table = [
        [0.21, 0.53, 5.5, 10.0, 6.3],
        [0.60, 0.61, 7.4, 14.0, 7.6],
        [0.90, 0.58, 27.0, 31.0, 19.0],
    ];
    for ((layer, curve, _), [base, slope, toe, peak, middle]) in LAYERS.into_iter().zip(table) {
        let read_slope = (curve[15][0] - curve[6][0]) / 2.25;
        let read_peak = curve.iter().map(|reading| reading[1]).fold(0.0, f64::max);
        assert!((curve[0][0] - base).abs() <= 0.02, "{layer:?} base");
        assert!((read_slope - slope).abs() <= 0.02, "{layer:?} slope {read_slope}");
        for (read, stated) in [(curve[0][1], toe), (read_peak, peak), (curve[9][1], middle)] {
            // The table keeps two figures.
            let rounding = if stated < 10.0 { 0.05 } else { 0.5 };
            assert!((read - stated).abs() <= 0.05 * stated + rounding, "{layer:?} {read} {stated}");
        }
    }
}

/// The stock is the fit rounded to four figures. What counts is that both develop alike: single
/// parameters may drift between math libraries, because the chart hardly tells some of them apart.
///
/// Run with `--nocapture` to print the fit.
#[test]
fn stock_is_the_fit_to_the_chart() {
    for (layer, curve, clouds) in LAYERS {
        let fitted = fit::fit(curve, clouds);
        println!("{layer:?} {fitted:#?}");
        for stops in (0..curve.len()).map(chart::stops) {
            let [stock, fitted] =
                [emulsion(layer), &fitted].map(|emulsion| analytic::density(emulsion, stops));
            assert!((stock[0] - fitted[0]).abs() < 1e-3, "{layer:?} {stops:+.2}: density");
            assert!((stock[1] / fitted[1] - 1.0).abs() < 2e-3, "{layer:?} {stops:+.2}: grain");
        }
    }
}

/// The crystal model's own averages, before any crystal is drawn, against the limits of T6.
#[test]
fn formulas_follow_the_chart() {
    for (layer, curve, _) in LAYERS {
        for (index, reading) in curve.iter().enumerate() {
            let stops = chart::stops(index);
            let [density, granularity] = miss(analytic::density(emulsion(layer), stops), reading);
            assert!(density.abs() <= 0.02, "{layer:?} {stops:+.2}: {density:+.3} D");
            assert!(granularity.abs() <= 0.05, "{layer:?} {stops:+.2}: {granularity:+.3}");
        }
    }
}

/// T6: at 19 exposures with at least 5,000 apertures of 48 µm, density is within 0.02 of the chart
/// and granularity within 5%. Run with `--nocapture` for the table.
///
/// Red at +2.09 stops has the least to spare. The chart jumps from 6.0 to 6.4 there and the model,
/// which can only change smoothly, reads 4.5% low.
///
/// The kernel must also land on the formulas, more closely than the chart can be read:
///
/// - Density within 0.003. Rounding centres to a phase costs the smallest clouds 0.4% of their
///   area, or 0.0025 of density.
/// - Granularity within 3%, over four of its [standard errors](measure). The corners of the measuring
///   aperture take up to 1.2% of that.
#[test]
fn developed_grain_follows_the_chart_and_the_formulas() {
    let grain = Grain::new(&N500T, 0x5219, 4000, 3000).unwrap();
    let mut developer = Developer::new(&grain, 4).unwrap();
    let mut misses = Vec::new();
    println!("layer  stops  density  against chart, formula  granularity  against chart, formula");
    for (layer, curve, _) in LAYERS {
        for (index, reading) in curve.iter().enumerate() {
            let stops = chart::stops(index);
            let measured @ [density, deviation] = measure(&grain, &mut developer, layer, stops);
            let [formula_density, formula_deviation] = analytic::density(emulsion(layer), stops);
            let chart = miss(measured, reading);
            let formula = miss(measured, &[formula_density, 1000.0 * formula_deviation]);
            println!(
                "{layer:?} {stops:+.2}  {density:.3} {:+.3} {:+.4}  {:5.2} {:+.1}% {:+.1}%",
                chart[0],
                formula[0],
                1000.0 * deviation,
                100.0 * chart[1],
                100.0 * formula[1],
            );
            assert!(formula[0].abs() <= 0.003, "{layer:?} {stops:+.2}: {:+.4} D", formula[0]);
            assert!(formula[1].abs() <= 0.03, "{layer:?} {stops:+.2}: {:+.3}", formula[1]);
            if chart[0].abs() > 0.02 || chart[1].abs() > 0.05 {
                misses.push(format!("{layer:?} at {stops:+.2} stops"));
            }
        }
    }
    assert!(misses.is_empty(), "{misses:?}");
}

/// Distance from a reading of density and granularity: absolute for density, relative for the
/// other.
fn miss([density, deviation]: [f64; 2], reading: &[f64; 2]) -> [f64; 2] {
    [density - reading[0], 1000.0 * deviation / reading[1] - 1.0]
}

/// Mean density and its standard deviation through every aperture that fits on a square of evenly
/// exposed film, 5,041 of them side by side.
///
/// An aperture is a 5 x 5 square of 9 µm pixels without its corners, as near to the round one as
/// whole pixels get. The deviation is scaled for its area, which is 6% smaller.
///
/// Moving the aperture by single pixels, instead of a whole width at a time, reads the grain in
/// between too. For an average over a square that is worth 1.5 times the apertures along each axis,
/// so the deviation has the standard error of 11,000 separate ones: 0.7%.
fn measure(grain: &Grain, developer: &mut Developer, layer: Layer, stops: f64) -> [f64; 2] {
    const WIDTH: usize = 5;
    const PIXEL: f64 = 9.0;
    const SIDE: usize = 71 * WIDTH;
    let region = Region { x: 500, y: 400, width: SIDE as u32, height: SIDE as u32 };

    let window = grain.window(layer, region);
    let codes = vec![((stops + 16.0) * 2048.0).round() as u16; window.pixels()];
    let latent = Latent::new(window, &codes, window.width as usize);
    let mut sums = vec![0; region.pixels()];
    developer.develop(layer, &latent, region, &mut sums, || Ok::<(), ()>(())).unwrap();

    // The aperture's first pixel and length in each of its rows.
    let round = [(1, 3), (0, 5), (0, 5), (0, 5), (1, 3)];
    let starts = 0..=SIDE - WIDTH;
    let densities: Vec<f64> = starts
        .clone()
        .flat_map(|top| starts.clone().map(move |left| (top, left)))
        .map(|(top, left)| {
            let rows = (top..).zip(round);
            let light: u64 = rows
                .flat_map(|(row, (start, length))| &sums[row * SIDE + left + start..][..length])
                .map(|&sum| u64::from(sum))
                .sum();
            -(light as f64 / (21.0 * f64::from(CLEAR))).log10()
        })
        .collect();
    let count = densities.len() as f64;
    let mean = densities.iter().sum::<f64>() / count;
    let variance = densities.iter().map(|density| (density - mean).powi(2)).sum::<f64>() / count;
    let area = 21.0 * PIXEL * PIXEL / (PI * APERTURE * APERTURE);
    [emulsion(layer).base + mean, (variance * area).sqrt()]
}
