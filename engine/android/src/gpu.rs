//! Develops grain on the GPU, to the same sums as the processor.
//!
//! This only ever makes a render faster. If the GPU can't be used, there is no [`GpuDeveloper`]. If it
//! fails later, [`Error::Accelerator`] says so, and the processor can develop the photo from the start.
//!
//! Crystals only take Vulkan, on the GPUs they were measured on. Clouds take Vulkan or OpenGL ES on any,
//! which is why somebody has to [`probe`](probe::probe) them first.

mod bench;
mod buffer;
mod device;
mod egl;
mod gles;
pub mod probe;
mod vulkan;

use std::result;
use std::sync::{Arc, Mutex, MutexGuard, PoisonError, TryLockError};
use std::time::{Duration, Instant};

use clicada_engine::dng::Area;
use clicada_engine::film::{Develop, Latent};
use clicada_engine::grain::clouds::{Clouds, Exposure};
use clicada_engine::grain::gpu::{DYE_WORDS, Input, Packed, SCAN_SIDE, Stamping};
use clicada_engine::grain::{Grain, Region};
use clicada_engine::{Error, Result};

use crate::log::log;
use bench::VulkanBench;
use device::{Gpu, Shaders};
use gles::{Gles, GlesBench};

/// Rows in a band of crystals. Their dye alone takes 512 bytes for each pixel, so more rows take memory
/// from the rest of the app, and keep the GPU from drawing the screen for longer.
pub const BAND_ROWS: usize = 32;

/// How often a wait for the GPU looks whether anybody still wants the photo.
const GLANCE: Duration = Duration::from_millis(5);

/// The GPU should be done with a band in a fraction of a second, even when it is hot.
const STUCK: Duration = Duration::from_secs(10);

/// Bands that the GPU can have at once.
const PLACES: usize = 2;

/// The interfaces to a GPU.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Api {
    Vulkan,
    Gles,
}

/// Where a photo develops for as long as it takes, with room for two bands. The processor fills and empties
/// one place while the GPU is at the other.
trait Bench {
    /// Hands the GPU a band of so many `pixels`, which it develops after those it already has. Whatever was
    /// in the place before must be [done](Self::wait).
    fn submit(&mut self, at: usize, input: &[u32], pixels: usize, work: &[Work]) -> Result<()>;

    /// Waits up to `patience` for the GPU to be done with a place, and returns whether it is.
    fn wait(&mut self, at: usize, patience: Duration) -> Result<bool>;

    /// Copies the sums of the band that was last [done](Self::wait) in a place.
    fn copy_sums(&mut self, at: usize, sums: [&mut [u32]; 3]) -> Result<()>;

    /// Has nobody wait for the GPU again, as it is stuck.
    fn abandon(&mut self);
}

/// How many words the buffers of a [`Bench`] hold, and what is in the first one.
struct Room<'a> {
    tables: &'a [u32],
    input: usize,
    /// For each pixel of a band, there are three sums.
    pixels: usize,
    scratch: usize,
}

/// Something that the GPU does for a band without letting the screen in between, so each has to be short.
#[derive(Clone, Copy, Debug)]
enum Work {
    /// Fills the scratch buffer with zeros. All that follows waits for it.
    Clear,
    Run {
        /// Its place among the programs of the crystals, or in [`Clouds::programs`].
        program: usize,
        push: [u32; 2],
        groups: [u32; 2],
        /// Whether it needs what came before.
        waits: bool,
    },
}

/// Something that takes long to open and stays open, unless it fails.
struct Slot<T>(Mutex<State<T>>);

enum State<T> {
    /// Nobody has needed it yet.
    Closed,
    Open(Arc<T>),
    /// It can't be used here, or it failed. That stays so until the app starts again.
    Unusable,
}

impl<T> Slot<T> {
    const fn new() -> Self {
        Self(Mutex::new(State::Closed))
    }

    /// What is in it, unless that can't be used. The first call opens it.
    fn open(&self, what: &str, open: impl FnOnce() -> Result<T>) -> Option<Arc<T>> {
        // A panic can't leave the state half changed.
        let mut state = self.0.lock().unwrap_or_else(PoisonError::into_inner);
        if let State::Closed = *state {
            *state = match open() {
                Ok(it) => State::Open(Arc::new(it)),
                Err(error) => {
                    log(&format!("There are no {what}: {error}"));
                    State::Unusable
                }
            };
        }
        match &*state {
            State::Open(it) => Some(it.clone()),
            _ => None,
        }
    }

    fn close_for_good(&self) {
        *self.0.lock().unwrap_or_else(PoisonError::into_inner) = State::Unusable;
    }
}

static CRYSTALS: Slot<Gpu> = Slot::new();
static VULKAN_CLOUDS: Slot<Gpu> = Slot::new();
static GLES_CLOUDS: Slot<Gles> = Slot::new();

/// Held for as long as a photo develops on the GPU, whatever its grain.
static TURN: Mutex<()> = Mutex::new(());

fn open_crystals() -> Option<Arc<Gpu>> {
    CRYSTALS.open("crystals on Vulkan", || Gpu::open(Shaders::Crystals))
}

fn open_vulkan_clouds() -> Option<Arc<Gpu>> {
    VULKAN_CLOUDS.open("clouds on Vulkan", || Gpu::open(Shaders::Clouds))
}

fn open_gles_clouds() -> Option<Arc<Gles>> {
    GLES_CLOUDS.open("clouds on OpenGL ES", Gles::open)
}

/// Whether crystals can develop on the GPU, as far as anybody knows.
pub fn usable() -> bool {
    open_crystals().is_some()
}

/// Whether clouds can develop with `api`, as far as anybody knows. Says nothing about whether they come out
/// right, which takes a [`probe`](probe::probe).
pub fn clouds_usable(api: Api) -> bool {
    match api {
        Api::Vulkan => open_vulkan_clouds().is_some(),
        Api::Gles => open_gles_clouds().is_some(),
    }
}

/// The grain that a developer is for, and what the shaders get of it for one band.
enum Kernel {
    Crystals(Packed, Input),
    Clouds(Clouds, Exposure),
}

/// Develops the grain of one photograph. It has to stay on the thread that made it.
pub struct GpuDeveloper {
    kernel: Kernel,
    api: Api,
    bench: Box<dyn Bench>,
    /// How many bands were begun, and how many of those were finished.
    begun: usize,
    finished: usize,
    /// How long to wait for a band before the GPU counts as stuck.
    patience: Duration,
    /// Dropped last, when the GPU has nothing left of this photo.
    _turn: MutexGuard<'static, ()>,
}

/// The GPU, unless another photo has it.
fn take_turn() -> Option<MutexGuard<'static, ()>> {
    match TURN.try_lock() {
        Ok(turn) => Some(turn),
        Err(TryLockError::Poisoned(poisoned)) => Some(poisoned.into_inner()),
        Err(TryLockError::WouldBlock) => None,
    }
}

impl GpuDeveloper {
    /// For bands of `width` pixels and up to [`BAND_ROWS`] rows. There is none if the GPU can't be used,
    /// is busy with another photo or has too little memory left.
    pub fn crystals(grain: &Grain, width: usize) -> Option<Self> {
        let gpu = open_crystals()?;
        let turn = take_turn()?;
        let make = || {
            let packed = Packed::new(grain)?;
            let input = packed.input(width as u32, BAND_ROWS as u32)?;
            let pixels = width * BAND_ROWS;
            let room = Room {
                tables: &packed.tables,
                input: input.room(),
                pixels,
                scratch: pixels * DYE_WORDS,
            };
            let bench: Box<dyn Bench> =
                Box::new(VulkanBench::new(gpu.clone(), gpu.programs(None)?, &room)?);
            Ok((Kernel::Crystals(packed, input), bench))
        };
        Self::of(Api::Vulkan, make(), turn)
    }

    /// For bands of up to `width` x `rows` pixels. There is none for the same reasons.
    pub fn clouds(api: Api, clouds: &Clouds, width: usize, rows: usize) -> Option<Self> {
        let turn = take_turn()?;
        let exposure = Exposure::new(clouds, width as u32, rows as u32);
        let make = |exposure: Exposure| {
            let room = Room {
                tables: clouds.tables(),
                input: exposure.room(),
                pixels: width * rows,
                scratch: clouds.scratch_words(width as u32, rows as u32),
            };
            let absent = || Error::Accelerator("it can't be used".into());
            // What doesn't compile now never will.
            let bench: Box<dyn Bench> = match api {
                Api::Vulkan => {
                    let gpu = open_vulkan_clouds().ok_or_else(absent)?;
                    let programs = gpu.programs(Some(clouds.programs()));
                    let programs = programs.inspect_err(|_| VULKAN_CLOUDS.close_for_good())?;
                    Box::new(VulkanBench::new(gpu, programs, &room)?)
                }
                Api::Gles => {
                    let gles = open_gles_clouds().ok_or_else(absent)?;
                    let mut bench = GlesBench::new(gles, &room)?;
                    let compiled = bench.compile(clouds.programs());
                    compiled.inspect_err(|_| GLES_CLOUDS.close_for_good())?;
                    Box::new(bench)
                }
            };
            Ok((Kernel::Clouds(clouds.clone(), exposure), bench))
        };
        Self::of(api, exposure.and_then(make), turn)
    }

    fn of(
        api: Api,
        made: Result<(Kernel, Box<dyn Bench>)>,
        turn: MutexGuard<'static, ()>,
    ) -> Option<Self> {
        match made {
            Ok((kernel, bench)) => Some(Self {
                kernel,
                api,
                bench,
                begun: 0,
                finished: 0,
                patience: STUCK,
                _turn: turn,
            }),
            // The next photo may find enough memory again.
            Err(error) => {
                log(&format!("{api:?} doesn't develop this grain: {error}"));
                None
            }
        }
    }

    fn submit(&mut self, latent: &Latent, area: Region) -> Result<()> {
        let at = self.begun % PLACES;
        let (words, work): (_, Vec<_>) = match &mut self.kernel {
            Kernel::Crystals(packed, input) => {
                let groups = packed.dispatch(latent.layers(), area, input);
                (input.words(), crystal_work(packed, area, groups))
            }
            Kernel::Clouds(clouds, exposure) => {
                exposure.fill(clouds, latent.layers(), area);
                let run = |it: clicada_engine::grain::clouds::gpu::Dispatch| Work::Run {
                    program: it.program,
                    push: [it.layer, it.first_row],
                    groups: it.groups,
                    waits: it.waits,
                };
                (exposure.words(), clouds.plan(area).into_iter().map(run).collect())
            }
        };
        self.bench.submit(at, words, area.pixels(), &work)?;
        self.begun += 1;
        Ok(())
    }

    /// Has every photo from now on developed without a GPU that has just failed.
    fn or_give_up<T>(&self, result: Result<T>) -> Result<T> {
        if let Err(Error::Accelerator(why)) = &result {
            log(&format!("{:?} failed, so grain goes on without it: {why}", self.api));
            match (&self.kernel, self.api) {
                (Kernel::Crystals(..), _) => CRYSTALS.close_for_good(),
                (_, Api::Vulkan) => VULKAN_CLOUDS.close_for_good(),
                (_, Api::Gles) => GLES_CLOUDS.close_for_good(),
            }
        }
        result
    }
}

/// What the GPU does for each band of crystals. More than one slab at a time already shows on the screen of a
/// Galaxy S23.
fn crystal_work(packed: &Packed, area: Region, groups: [u32; 2]) -> Vec<Work> {
    let mut work = Vec::new();
    for layer in 0..3 {
        work.push(Work::Clear);
        for (slab, stamping) in (0..).zip(packed.slabs(layer as usize)) {
            let program = match stamping {
                Stamping::Direct => 0,
                Stamping::Queued => 1,
            };
            // These need not wait for each other, as every slab has dye of its own.
            work.push(Work::Run { program, push: [layer, slab], groups, waits: false });
        }
        let groups = [area.width, area.height].map(|side| side.div_ceil(SCAN_SIDE));
        work.push(Work::Run { program: 2, push: [layer, 0], groups, waits: true });
    }
    work
}

impl Develop for GpuDeveloper {
    fn margin(&self, frame: Area) -> usize {
        let (own, reach) = match &self.kernel {
            Kernel::Crystals(packed, _) => (packed.frame(), packed.reach()),
            Kernel::Clouds(clouds, _) => (clouds.frame(), clouds.reach()),
        };
        assert_eq!(own, frame.into(), "the grain belongs to another frame");
        reach as usize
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
        let submitted = self.submit(latent, area.into());
        self.or_give_up(submitted)?;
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
            let waited = self.bench.wait(at, GLANCE);
            if self.or_give_up(waited)? {
                break;
            }
            if started.elapsed() > self.patience {
                self.bench.abandon();
                self.or_give_up(Err(Error::Accelerator("it is stuck".into())))?;
            }
        }
        let copied = self.bench.copy_sums(at, sums);
        self.or_give_up(copied)?;
        self.finished += 1;
        Ok(())
    }
}
