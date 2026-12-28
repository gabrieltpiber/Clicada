//! Shares a prototype's work between threads, and places its crystals.

use std::result;
use std::sync::Mutex;
use std::thread;

use clicada_engine::dng::Area;
use clicada_engine::film::{Develop, Latent};

/// Develops small squares of one layer.
pub trait Kernel: Sync {
    /// Pixels along a side of the squares.
    const TILE: usize;
    /// Memory of one thread.
    type Scratch: Send;

    fn scratch(&self) -> Self::Scratch;

    /// How far outside a square its crystals can lie, in pixels.
    fn reach(&self) -> usize;

    /// Writes the sums of `tile`, at most [`TILE`](Self::TILE) a side, row by row into `sums`.
    fn develop(&self, scratch: &mut Self::Scratch, exposed: &Exposed, tile: Area, sums: &mut [u32]);
}

/// The light on one layer.
pub struct Exposed<'a> {
    pub layer: usize,
    latent: &'a Latent<'a>,
    frame: Area,
}

impl Exposed<'_> {
    /// The code at a pixel. Beyond the frame it is mirrored, like in the engine.
    pub fn code(&self, x: i32, y: i32) -> u16 {
        let mirror = |at: i32, size: usize| {
            let size = size as i32;
            let at = at.rem_euclid(2 * size);
            at.min(2 * size - 1 - at) as usize
        };
        let Area { left, top, width, .. } = self.latent.area;
        let (x, y) = (mirror(x, self.frame.width) - left, mirror(y, self.frame.height) - top);
        self.latent.codes[self.layer][y * width + x]
    }
}

/// Does `work` on every job, on as many threads as there are `workers`. The calling thread waits.
pub fn share<W: Send, J>(
    workers: &mut [W],
    jobs: impl Iterator<Item = J> + Send,
    work: impl Fn(&mut W, J) + Sync,
) {
    let jobs = Mutex::new(jobs);
    let work_on = |worker: &mut W| {
        loop {
            // A statement of its own, so that nobody waits for the lock meanwhile.
            let job = jobs.lock().unwrap().next();
            let Some(job) = job else { break };
            work(worker, job);
        }
    };
    let work_on = &work_on;
    thread::scope(|scope| {
        // Joined one by one, as Android frees a thread's memory only then.
        let started: Vec<_> =
            workers.iter_mut().map(|worker| scope.spawn(move || work_on(worker))).collect();
        for thread in started {
            thread.join().unwrap();
        }
    });
}

pub struct Tiled<K: Kernel> {
    kernel: K,
    /// The memory of each thread, and room for the sums of a tile.
    workers: Vec<(K::Scratch, Vec<u32>)>,
    frame: Area,
}

impl<K: Kernel> Tiled<K> {
    pub fn new(kernel: K, frame: Area, threads: usize) -> Self {
        let worker = |_| (kernel.scratch(), vec![0; K::TILE * K::TILE]);
        let workers = (0..threads).map(worker).collect();
        Self { kernel, workers, frame }
    }
}

impl<K: Kernel> Develop for Tiled<K> {
    fn margin(&self, frame: Area) -> usize {
        assert_eq!(frame, self.frame, "made for another frame");
        self.kernel.reach()
    }

    fn develop<E>(
        &mut self,
        latent: &Latent,
        area: Area,
        sums: [&mut [u32]; 3],
        mut check_active: impl FnMut() -> result::Result<(), E>,
    ) -> result::Result<(), E> {
        check_active()?;
        let Self { kernel, workers, frame } = self;
        let (kernel, frame) = (&*kernel, *frame);
        let (across, down) = (area.width.div_ceil(K::TILE), area.height.div_ceil(K::TILE));
        let sums = sums.map(Mutex::new);
        share(workers, 0..3 * across * down, |(scratch, developed), job| {
            let (layer, at) = (job / (across * down), job % (across * down));
            let (x, y) = (at % across * K::TILE, at / across * K::TILE);
            let tile = Area {
                left: area.left + x,
                top: area.top + y,
                width: K::TILE.min(area.width - x),
                height: K::TILE.min(area.height - y),
            };
            let exposed = Exposed { layer, latent, frame };
            let developed = &mut developed[..tile.width * tile.height];
            kernel.develop(scratch, &exposed, tile, developed);
            let mut sums = sums[layer].lock().unwrap();
            for (row, from) in developed.chunks(tile.width).enumerate() {
                sums[(y + row) * area.width + x..][..tile.width].copy_from_slice(from);
            }
        });
        check_active()
    }
}

/// The random numbers of the crystals of one kind in one pixel. They depend on the seed and the place
/// alone: exposure decides how many crystals there are, not where they lie.
pub struct Draws {
    keys: [u32; 2],
    pub count: u32,
    pub dither: u32,
}

impl Draws {
    /// `kind` tells layers, sizes and slabs apart.
    pub fn new(seed: u64, kind: u32, x: i32, y: i32) -> Self {
        let place = u64::from(x.cast_unsigned()) << 32 | u64::from(y.cast_unsigned());
        let key = mix(mix(seed ^ mix(u64::from(kind))) ^ place);
        let draw = mix(key);
        let halves = |word: u64| [word as u32, (word >> 32) as u32];
        let [count, dither] = halves(draw);
        Self { keys: halves(key), count, dither }
    }

    /// Where in the pixel a crystal lies, in 1/65536 of its side.
    #[inline(always)]
    pub fn place(&self, crystal: u32) -> [u32; 2] {
        let mut word = crystal.wrapping_mul(0x9E37_79B9).wrapping_add(self.keys[0]);
        word = (word ^ word >> 16).wrapping_mul(0x85EB_CA6B) ^ self.keys[1];
        word = (word ^ word >> 13).wrapping_mul(0xC2B2_AE35);
        word ^= word >> 16;
        [word >> 16, word & 0xFFFF]
    }
}

/// The finaliser of SplitMix64.
pub fn mix(word: u64) -> u64 {
    let word = word.wrapping_add(0x9E37_79B9_7F4A_7C15);
    let word = (word ^ word >> 30).wrapping_mul(0xBF58_476D_1CE4_E5B9);
    let word = (word ^ word >> 27).wrapping_mul(0x94D0_49BB_1331_11EB);
    word ^ word >> 31
}

#[cfg(test)]
mod tests {
    use std::sync::atomic::{AtomicUsize, Ordering};
    use std::time::Duration;

    use super::*;

    #[test]
    fn works_on_no_more_threads_than_there_are_workers() {
        for threads in [1, 2, 5] {
            let [busy, most, done] = [(); 3].map(|()| AtomicUsize::new(0));
            share(&mut vec![(); threads], 0..12, |(), _| {
                most.fetch_max(busy.fetch_add(1, Ordering::SeqCst) + 1, Ordering::SeqCst);
                thread::sleep(Duration::from_millis(2));
                busy.fetch_sub(1, Ordering::SeqCst);
                done.fetch_add(1, Ordering::SeqCst);
            });
            assert!(most.into_inner() <= threads);
            assert_eq!(done.into_inner(), 12);
        }
    }
}
