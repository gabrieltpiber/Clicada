//! Fits an emulsion to a published curve, to supply the parameters the design leaves out.
//!
//! The design gives cloud densities and radii for the green layer only. Everything else is found
//! here by damped least squares (Levenberg-Marquardt) over 19 parameters: the base density and
//! six per crystal class.

use std::f64::consts::PI;

use camapp_engine::grain::stock::{CrystalClass, Emulsion};

use crate::analytic;
use crate::chart::{self, Curve};

/// Cloud densities and radii (µm) the design publishes for the green layer.
const DENSITY: [f64; 3] = [0.13, 0.12, 0.17];
const RADIUS: [f64; 3] = [3.9, 1.7, 0.77];

/// How far a cloud may stray from the published green values.
#[derive(Clone, Copy, PartialEq)]
pub enum Clouds {
    /// Use them exactly.
    Published,
    /// Prefer them. The chart fixes a cloud's density times its area, not its size, so without
    /// this pull the red and blue fits wander off to implausible crystals.
    NearPublished,
}

pub fn fit(curve: &Curve, clouds: Clouds) -> Emulsion {
    let start = start(curve);
    let free = |index: usize| clouds == Clouds::NearPublished || !is_cloud_size(index);
    let misses = |point: &[f64]| misses(point, &start, curve);

    let mut point = start.clone();
    let mut residuals = misses(&point);
    let mut damping = 1e-2;
    while damping < 1e12 {
        let slopes: Vec<Vec<f64>> = (0..point.len())
            .map(|index| {
                const NUDGE: f64 = 1e-5;
                let mut nudged = point.clone();
                nudged[index] += NUDGE;
                let changed = misses(&nudged);
                let slope = changed.iter().zip(&residuals).map(|(new, old)| (new - old) / NUDGE);
                slope.map(|slope| if free(index) { slope } else { 0.0 }).collect()
            })
            .collect();
        let mut normal: Vec<Vec<f64>> =
            slopes.iter().map(|a| slopes.iter().map(|b| dot(a, b)).collect()).collect();
        for (index, row) in normal.iter_mut().enumerate() {
            row[index] = row[index] * (1.0 + damping) + f64::MIN_POSITIVE;
        }
        let downhill = slopes.iter().map(|slope| -dot(slope, &residuals)).collect();
        let step = solve(normal, downhill);
        let next: Vec<f64> = point.iter().zip(&step).map(|(at, step)| at + step).collect();
        let next_residuals = misses(&next);

        let (cost, next_cost) =
            (dot(&residuals, &residuals), dot(&next_residuals, &next_residuals));
        if next_cost < cost {
            (point, residuals) = (next, next_residuals);
            damping *= 0.3;
            if cost - next_cost < 1e-9 * cost {
                break;
            }
        } else {
            damping *= 4.0;
        }
    }
    emulsion(&point)
}

fn start(curve: &Curve) -> Vec<f64> {
    // Clouds per point at full development, midpoint, spread and fog of each class.
    let classes = [[4.0, -2.0, 0.6, 0.02], [4.0, 0.7, 1.0, 0.005], [2.5, 5.6, 2.0, 0.002]];
    let mut point = vec![curve[0][0] - 0.05];
    for (class, [clouds, midpoint, spread, fog]) in classes.into_iter().enumerate() {
        point.extend([f64::ln(clouds), midpoint, spread.ln(), fog.ln()]);
        point.extend([RADIUS[class].ln(), DENSITY[class].ln()]);
    }
    point
}

/// Whether a parameter is the radius or density of a cloud.
fn is_cloud_size(index: usize) -> bool {
    index > 0 && (index - 1) % 6 >= 4
}

fn emulsion(point: &[f64]) -> Emulsion {
    let class = |index: usize| {
        let [clouds, midpoint, spread, fog, radius, density] = point[1 + 6 * index..][..6] else {
            unreachable!()
        };
        CrystalClass {
            density: density.exp(),
            radius: radius.exp(),
            crystals: clouds.exp() / (PI * (2.0 * radius).exp()),
            midpoint,
            spread: spread.exp(),
            fog: fog.exp(),
        }
    };
    Emulsion { base: point[0], classes: [class(0), class(1), class(2)] }
}

/// Distances from the chart in units of the documented tolerance (0.02 D and 5% granularity), then
/// distances from the starting point in units of one e-fold or 0.05 D of base.
///
/// That pull holds only what the chart cannot tell apart: base from fog, a cloud's density from its
/// area, and how many clouds belong to which class. Without it the red base turns negative, fog
/// vanishes from whole classes and the fast blue crystals end up slower than the medium ones.
/// Midpoints and spreads give the curves their shape and move freely.
fn misses(point: &[f64], start: &[f64], curve: &Curve) -> Vec<f64> {
    let emulsion = emulsion(point);
    let mut misses = Vec::new();
    for (index, [density, granularity]) in curve.iter().enumerate() {
        let [mean, deviation] = analytic::density(&emulsion, chart::stops(index));
        misses.push((mean - density) / 0.02);
        misses.push((1000.0 * deviation / granularity).ln() / 0.05);
    }
    misses.push((point[0] - start[0]) / 0.05);
    let is_shape = |index: &usize| matches!((index - 1) % 6, 1 | 2);
    let held = (1..point.len()).filter(|index| !is_shape(index));
    misses.extend(held.map(|index| point[index] - start[index]));
    misses
}

fn dot(a: &[f64], b: &[f64]) -> f64 {
    a.iter().zip(b).map(|(a, b)| a * b).sum()
}

/// Gaussian elimination with partial pivoting.
fn solve(mut matrix: Vec<Vec<f64>>, mut values: Vec<f64>) -> Vec<f64> {
    let size = values.len();
    for column in 0..size {
        let pivot = (column..size)
            .max_by(|&a, &b| matrix[a][column].abs().total_cmp(&matrix[b][column].abs()))
            .unwrap();
        matrix.swap(column, pivot);
        values.swap(column, pivot);
        let pivot_row = matrix[column].clone();
        for row in 0..size {
            if row != column {
                let factor = matrix[row][column] / pivot_row[column];
                for (value, pivot) in matrix[row].iter_mut().zip(&pivot_row) {
                    *value -= factor * pivot;
                }
                values[row] -= factor * values[column];
            }
        }
    }
    (0..size).map(|index| values[index] / matrix[index][index]).collect()
}
