//! Symmetric blurs, one axis after the other.

/// The weight of the centre and of each step away from it.
pub struct Blur(Vec<f32>);

impl Blur {
    /// A Gaussian of this variance, in squared steps of the grid. A narrow one becomes three weights
    /// of the same variance, as a Gaussian sampled that sparsely would have another.
    pub fn new(variance: f64) -> Self {
        if variance < 1e-3 {
            return Self(vec![1.0]);
        }
        if variance < 0.5 {
            return Self(vec![(1.0 - variance) as f32, (variance / 2.0) as f32]);
        }
        let reach = (3.0 * variance.sqrt()).ceil() as usize;
        let weight = |step: usize| (-((step * step) as f64) / (2.0 * variance)).exp();
        let whole = 1.0 + 2.0 * (1..=reach).map(weight).sum::<f64>();
        Self((0..=reach).map(|step| (weight(step) / whole) as f32).collect())
    }

    /// Steps that it carries anything.
    pub fn reach(&self) -> usize {
        self.0.len() - 1
    }

    /// Blurs rows of `width`. Within [`reach`](Self::reach) of an edge the grid becomes 0, so
    /// whatever matters needs a margin. `spare` is at least as large as the grid.
    pub fn apply(&self, grid: &mut [f32], spare: &mut [f32], width: usize) {
        let reach = self.reach();
        if reach == 0 {
            return;
        }
        let spare = &mut spare[..grid.len()];
        for (to, from) in spare.chunks_exact_mut(width).zip(grid.chunks_exact(width)) {
            to.fill(0.0);
            self.gather(&mut to[reach..width - reach], from, reach, 1);
        }
        let rows = grid.len() / width;
        for (y, to) in grid.chunks_exact_mut(width).enumerate() {
            if (reach..rows - reach).contains(&y) {
                self.gather(to, spare, y * width, width);
            } else {
                to.fill(0.0);
            }
        }
    }

    /// Writes the blurred cells of `from`, from `at` on. Neighbours are `step` apart.
    fn gather(&self, to: &mut [f32], from: &[f32], at: usize, step: usize) {
        let count = to.len();
        let line = |at: usize| &from[at..][..count];
        for (to, from) in to.iter_mut().zip(line(at)) {
            *to = self.0[0] * from;
        }
        for (away, &weight) in self.0.iter().enumerate().skip(1) {
            let pairs = line(at - away * step).iter().zip(line(at + away * step));
            for (to, (before, after)) in to.iter_mut().zip(pairs) {
                *to += weight * (before + after);
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn spreads_a_point_as_far_as_asked_and_loses_nothing() {
        const SIDE: usize = 81;
        for variance in [0.2, 0.7, 4.0, 30.0] {
            let mut grid = vec![0.0; SIDE * SIDE];
            grid[SIDE * SIDE / 2] = 1.0;
            Blur::new(variance).apply(&mut grid, &mut vec![0.0; SIDE * SIDE], SIDE);
            let moment = |power: i32| -> f64 {
                let across = |at: usize| (at % SIDE) as f64 - (SIDE / 2) as f64;
                let cells = grid.iter().enumerate();
                cells.map(|(at, &cell)| f64::from(cell) * across(at).powi(power)).sum()
            };
            assert!((moment(0) - 1.0).abs() < 1e-5);
            assert!((moment(2) / variance - 1.0).abs() < 0.04, "{} of {variance}", moment(2));
        }
    }
}
