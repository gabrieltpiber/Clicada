//! Finds out whether a way to develop clouds works on this phone, and how fast it is.

use std::hash::{DefaultHasher, Hash, Hasher};
use std::result;
use std::sync::OnceLock;
use std::time::{Duration, Instant};

use clicada_engine::dng::Area;
use clicada_engine::film::{Develop, Latent};
use clicada_engine::grain::SUPER16_COARSENESS;
use clicada_engine::grain::clouds::{CloudDeveloper, Clouds};
use clicada_engine::stock::N500T;
use clicada_engine::{Error, Result};

use super::{Api, GpuDeveloper, clouds_usable};
use crate::log::log;

/// A GPU that takes longer for a band of a trial is of no use.
const PATIENCE: Duration = Duration::from_secs(3);

/// Bands that a GPU develops against the clock, after one that wakes it up.
const LAPS: usize = 4;

/// Of a frame as large as a photo of 12 MP.
const FRAME: [u32; 2] = [4000, 3000];

/// How coarse the grain is and where to develop it. The first one is against the clock. The others are only
/// there to be right: the grain of Super 16, with its few samples in a pixel, and a corner of the frame.
const TRIALS: [(f64, Area); 3] = [
    (1.0, Area { left: 700, top: 900, width: 1200, height: 128 }),
    (SUPER16_COARSENESS, Area { left: 1201, top: 77, width: 300, height: 40 }),
    (1.0, Area { left: 3950, top: 2960, width: 50, height: 40 }),
];

type Sums = [Vec<u32>; 3];

/// What came of a trial.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Verdict {
    /// All was right. A megapixel takes so many microseconds.
    Right(u64),
    /// It can't be used, or got a pixel wrong.
    Useless,
    /// Another photo has the GPU or its memory, so nobody knows.
    Busy,
}

/// One of the [`TRIALS`], with light that has every level next to every other somewhere.
struct Trial {
    clouds: Clouds,
    area: Area,
    held: Area,
    codes: [Vec<u16>; 3],
}

impl Trial {
    fn new((by, area): (f64, Area)) -> Result<Self> {
        let clouds = Clouds::new(&N500T, by, 0x5219_0C1D_CA3A_99B1, FRAME[0], FRAME[1])?;
        let reach = clouds.reach() as usize;
        let (left, top) = (area.left.saturating_sub(reach), area.top.saturating_sub(reach));
        let [right, bottom] = [area.left + area.width, area.top + area.height];
        let held = Area {
            left,
            top,
            width: (right + reach).min(FRAME[0] as usize) - left,
            height: (bottom + reach).min(FRAME[1] as usize) - top,
        };
        let codes = [0usize, 1, 2].map(|layer| {
            let code = |at: usize| {
                let (x, y) = (at % held.width, at / held.width);
                // Mostly smooth, from eight stops under grey to eight above it, with hard edges in between.
                let step = if (x / 23 + y / 17 + layer) % 5 == 0 { 9000 } else { 0 };
                (16384 + (x * 20 + y * 97 + layer * 5000) % 32768 + step) as u16
            };
            (0..held.width * held.height).map(code).collect()
        });
        Ok(Self { clouds, area, held, codes })
    }

    fn latent(&self) -> Latent<'_> {
        Latent { area: self.held, codes: self.codes.each_ref().map(Vec::as_slice) }
    }

    fn blank(&self) -> Sums {
        [(); 3].map(|()| vec![0; self.area.width * self.area.height])
    }

    /// Returns a fingerprint of the sums, and how long they took.
    fn on_processor<E: From<Error>>(
        &self,
        threads: usize,
        check_active: impl FnMut() -> result::Result<(), E>,
    ) -> result::Result<(u64, Duration), E> {
        let Area { width, height, .. } = self.area;
        let mut developer =
            CloudDeveloper::new(&self.clouds, width as u32, height as u32, threads)?;
        let mut sums = self.blank();
        let started = Instant::now();
        developer.develop(&self.latent(), self.area, borrow(&mut sums), check_active)?;
        Ok((fingerprint(&sums), started.elapsed()))
    }
}

fn borrow(sums: &mut Sums) -> [&mut [u32]; 3] {
    sums.each_mut().map(Vec::as_mut_slice)
}

fn fingerprint(sums: &Sums) -> u64 {
    let mut hasher = DefaultHasher::new();
    sums.hash(&mut hasher);
    hasher.finish()
}

/// The fingerprints that every way has to come to, once the processor has worked them out.
static EXPECTED: OnceLock<[u64; TRIALS.len()]> = OnceLock::new();

/// Tries `api`, or the processor on so many threads if there is none. The error is that of `check_active`, or
/// one that says nothing about `api`.
pub fn probe<E: From<Error>>(
    api: Option<Api>,
    threads: usize,
    mut check_active: impl FnMut() -> result::Result<(), E>,
) -> result::Result<Verdict, E> {
    let trials = TRIALS.into_iter().map(Trial::new).collect::<Result<Vec<_>>>()?;
    let pace = |taken: Duration| {
        let Area { width, height, .. } = trials[0].area;
        Verdict::Right((taken.as_secs_f64() * 1e12 / (width * height) as f64) as u64)
    };
    let on_processor = |check_active: &mut dyn FnMut() -> result::Result<(), E>| {
        let mut expected = [0; TRIALS.len()];
        let mut taken = Duration::ZERO;
        // The one against the clock comes last, when all cores are awake.
        for (at, trial) in trials.iter().enumerate().rev() {
            (expected[at], taken) = trial.on_processor(threads, &mut *check_active)?;
        }
        Ok::<_, E>((*EXPECTED.get_or_init(|| expected), taken))
    };
    let Some(api) = api else {
        return Ok(pace(on_processor(&mut check_active)?.1));
    };
    let expected = match EXPECTED.get() {
        Some(expected) => *expected,
        None => on_processor(&mut check_active)?.0,
    };
    let mut fastest = Duration::MAX;
    for (at, (trial, expected)) in trials.iter().zip(expected).enumerate() {
        let Area { width, height, .. } = trial.area;
        let Some(mut developer) = GpuDeveloper::clouds(api, &trial.clouds, width, height) else {
            return Ok(if clouds_usable(api) { Verdict::Busy } else { Verdict::Useless });
        };
        developer.patience = PATIENCE;
        let mut sums = trial.blank();
        for lap in 0..if at == 0 { 1 + LAPS } else { 1 } {
            let started = Instant::now();
            let developed = developer
                .begin(&trial.latent(), trial.area, || check_active().map_err(Stopped::ByCaller))
                .and_then(|_| {
                    let check_active = || check_active().map_err(Stopped::ByCaller);
                    developer.finish(trial.area, borrow(&mut sums), check_active)
                });
            match developed {
                Ok(()) => {}
                Err(Stopped::ByCaller(reason)) => return Err(reason),
                // It has said why in the log.
                Err(Stopped::ByGpu(_)) => return Ok(Verdict::Useless),
            }
            if at == 0 && lap > 0 {
                fastest = started.elapsed().min(fastest);
            }
            // The sums decide every pixel, so none of them may differ.
            if fingerprint(&sums) != expected {
                log(&format!("{api:?} gets clouds wrong, in lap {lap} of trial {at}"));
                return Ok(Verdict::Useless);
            }
        }
    }
    Ok(pace(fastest))
}

/// Tells why a trial ended early.
enum Stopped<E> {
    ByCaller(E),
    ByGpu(#[expect(dead_code, reason = "the log has it")] Error),
}

impl<E> From<Error> for Stopped<E> {
    fn from(error: Error) -> Self {
        Self::ByGpu(error)
    }
}
