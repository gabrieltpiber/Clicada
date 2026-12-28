//! Prototype D, and the last step of E: the scanner's soft aperture and light that strays on its way.

use std::result;

use clicada_engine::dng::Area;
use clicada_engine::film::{Develop, Latent};

use crate::blur::Blur;
use crate::tiles::share;

/// Standard deviation of the aperture, on top of the square pixel that the grain is summed over.
const APERTURE_UM: f64 = 4.0;
/// The share of light that strays, and how far.
const STRAY: f32 = 0.08;
const STRAY_UM: f64 = 15.0;

/// Scans what another developer made. It mixes the light that gets through neighbouring pixels, so an
/// even area keeps its brightness. Edges in the picture get softer along with the grain.
pub struct Scanned<D> {
    film: D,
    frame: Area,
    aperture: Blur,
    stray: Blur,
    /// One for each thread. A layer is the least that one can scan, so more than three are no use.
    workers: Vec<()>,
}

impl<D> Scanned<D> {
    pub fn new(film: D, frame: Area, pixel_um: f64, threads: usize) -> Self {
        let blur = |um: f64| Blur::new((um / pixel_um).powi(2));
        let workers = vec![(); threads.min(3)];
        Self { film, frame, aperture: blur(APERTURE_UM), stray: blur(STRAY_UM), workers }
    }

    fn reach(&self) -> usize {
        self.aperture.reach() + self.stray.reach()
    }

    /// Scans `held`, which is `area` and its surroundings as far as the frame goes.
    fn scan(&self, light: &[u32], held: Area, area: Area, sums: &mut [u32]) {
        let reach = self.reach();
        let (width, height) = (area.width + 2 * reach, area.height + 2 * reach);
        // What lies at the edge of the frame goes on beyond it.
        let inside = |at: usize, start: usize, held: usize, size: usize| {
            (start + at).saturating_sub(reach).clamp(held, held + size - 1) - held
        };
        let mut sharp = Vec::with_capacity(width * height);
        for y in 0..height {
            let row = &light[inside(y, area.top, held.top, held.height) * held.width..];
            sharp.extend(
                (0..width).map(|x| row[inside(x, area.left, held.left, held.width)] as f32),
            );
        }
        let mut spare = vec![0.0; sharp.len()];
        self.aperture.apply(&mut sharp, &mut spare, width);
        let mut stray = sharp.clone();
        self.stray.apply(&mut stray, &mut spare, width);
        for (y, sums) in sums.chunks_exact_mut(area.width).enumerate() {
            let at = (y + reach) * width + reach;
            for (sum, (sharp, stray)) in sums.iter_mut().zip(sharp[at..].iter().zip(&stray[at..])) {
                *sum = (sharp + (stray - sharp) * STRAY) as u32;
            }
        }
    }
}

impl<D: Develop + Sync> Develop for Scanned<D> {
    fn margin(&self, frame: Area) -> usize {
        assert_eq!(frame, self.frame, "made for another frame");
        self.film.margin(frame) + self.reach()
    }

    fn develop<E>(
        &mut self,
        latent: &Latent,
        area: Area,
        sums: [&mut [u32]; 3],
        check_active: impl FnMut() -> result::Result<(), E>,
    ) -> result::Result<(), E> {
        let reach = self.reach();
        let (left, top) = (area.left.saturating_sub(reach), area.top.saturating_sub(reach));
        let right = (area.left + area.width + reach).min(self.frame.width);
        let bottom = (area.top + area.height + reach).min(self.frame.height);
        let held = Area { left, top, width: right - left, height: bottom - top };
        let mut light = [(); 3].map(|()| vec![0; held.width * held.height]);
        self.film.develop(latent, held, light.each_mut().map(Vec::as_mut_slice), check_active)?;
        let mut workers = std::mem::take(&mut self.workers);
        share(&mut workers, light.iter().zip(sums), |(), (light, sums)| {
            self.scan(light, held, area, sums);
        });
        self.workers = workers;
        Ok(())
    }
}
