//! Develops grain on the GPU, to the same sums as the processor.
//!
//! This only ever makes a render faster. If the GPU can't be used, there is no [`GpuDeveloper`]. If it
//! fails later, [`Error::Accelerator`] says so, and the processor can develop the photo from the start.

mod bench;
mod buffer;
mod device;
mod vulkan;

use std::result;
use std::sync::{Arc, Mutex, MutexGuard, PoisonError, TryLockError};
use std::time::{Duration, Instant};

use clicada_engine::dng::Area;
use clicada_engine::film::{Develop, Latent};
use clicada_engine::grain::gpu::{Input, Packed};
use clicada_engine::grain::{Grain, Region};
use clicada_engine::{Error, Result};

use crate::log::log;
use bench::{Bench, PLACES, STUCK, Shape};
use device::Gpu;

/// Rows in a band. The dye alone takes 512 bytes for each pixel, so more rows take memory from the rest
/// of the app, and keep the GPU from drawing the screen for longer.
pub const BAND_ROWS: usize = 32;

/// How often a wait for the GPU looks whether anybody still wants the photo.
const GLANCE: Duration = Duration::from_millis(5);

enum State {
    /// Nobody has needed it yet.
    Closed,
    Open(Arc<Gpu>),
    /// It isn't one that is known to work, or it failed. That stays so until the app starts again.
    Unusable,
}

static STATE: Mutex<State> = Mutex::new(State::Closed);

/// Held for as long as a photo develops on the GPU.
static TURN: Mutex<()> = Mutex::new(());

/// Opens the GPU, unless it already is. There is none if it can't be used.
fn open() -> Option<Arc<Gpu>> {
    // A panic can't leave the state half changed.
    let mut state = STATE.lock().unwrap_or_else(PoisonError::into_inner);
    if let State::Closed = *state {
        *state = match Gpu::open() {
            Ok(gpu) => State::Open(Arc::new(gpu)),
            Err(error) => {
                log(&format!("Grain stays on the processor: {error}"));
                State::Unusable
            }
        };
    }
    match &*state {
        State::Open(gpu) => Some(gpu.clone()),
        _ => None,
    }
}

/// Has every photo from now on developed on the processor.
fn give_up(why: &str) {
    log(&format!("Grain goes back to the processor, as the GPU failed: {why}"));
    *STATE.lock().unwrap_or_else(PoisonError::into_inner) = State::Unusable;
}

/// Gives up on a GPU that has just failed.
fn or_give_up<T>(result: Result<T>) -> Result<T> {
    if let Err(Error::Accelerator(why)) = &result {
        give_up(why);
    }
    result
}

/// Whether grain can develop on the GPU, as far as anybody knows.
pub fn usable() -> bool {
    open().is_some()
}

/// Develops the grain of one photograph.
pub struct GpuDeveloper {
    packed: Packed,
    bench: Bench,
    /// What the shaders get for one band.
    input: Input,
    /// How many bands were begun, and how many of those were finished.
    begun: usize,
    finished: usize,
    /// Dropped last, when the GPU has nothing left of this photo.
    _turn: MutexGuard<'static, ()>,
}

impl GpuDeveloper {
    /// For bands of `width` pixels and up to [`BAND_ROWS`] rows. There is none if the GPU can't be used,
    /// is busy with another photo or has too little memory left.
    pub fn new(grain: &Grain, width: usize) -> Option<Self> {
        let gpu = open()?;
        let turn = match TURN.try_lock() {
            Ok(turn) => turn,
            Err(TryLockError::Poisoned(poisoned)) => poisoned.into_inner(),
            Err(TryLockError::WouldBlock) => return None,
        };
        let made = Packed::new(grain).and_then(|packed| {
            let input = packed.input(width as u32, BAND_ROWS as u32)?;
            let bench = Bench::new(gpu, &packed, input.room(), width * BAND_ROWS)?;
            Ok((packed, input, bench))
        });
        let (packed, input, bench) = match made {
            Ok(made) => made,
            // The next photo may find enough memory again.
            Err(error) => {
                log(&format!("The processor develops this grain: {error}"));
                return None;
            }
        };
        Some(Self { packed, bench, input, begun: 0, finished: 0, _turn: turn })
    }

    fn submit(&mut self, latent: &Latent, area: Region) -> Result<()> {
        let groups = self.packed.dispatch(latent.layers(), area, &mut self.input);
        let shape = Shape { width: area.width, height: area.height, groups };
        self.bench.submit(self.begun % PLACES, shape, self.input.words())?;
        self.begun += 1;
        Ok(())
    }
}

impl Develop for GpuDeveloper {
    fn margin(&self, frame: Area) -> usize {
        assert_eq!(self.packed.frame(), frame.into(), "the crystals belong to another frame");
        self.packed.reach() as usize
    }

    fn develop<E>(
        &mut self,
        _latent: &Latent,
        _area: Area,
        _sums: [&mut [u32]; 3],
        _check_active: impl FnMut() -> result::Result<(), E>,
    ) -> result::Result<(), E> {
        unreachable!("it begins every area")
    }

    fn begin<E: From<Error>>(
        &mut self,
        latent: &Latent,
        area: Area,
        mut check_active: impl FnMut() -> result::Result<(), E>,
    ) -> result::Result<bool, E> {
        check_active()?;
        or_give_up(self.submit(latent, area.into()))?;
        Ok(true)
    }

    fn finish<E: From<Error>>(
        &mut self,
        _area: Area,
        sums: [&mut [u32]; 3],
        mut check_active: impl FnMut() -> result::Result<(), E>,
    ) -> result::Result<(), E> {
        assert!(self.finished < self.begun, "nothing was begun");
        let at = self.finished % PLACES;
        let started = Instant::now();
        loop {
            check_active()?;
            if or_give_up(self.bench.wait(at, GLANCE))? {
                break;
            }
            if started.elapsed() > STUCK {
                self.bench.abandon();
                or_give_up(Err(Error::Accelerator("it is stuck".into())))?;
            }
        }
        self.bench.copy_sums(at, sums);
        self.finished += 1;
        Ok(())
    }
}
