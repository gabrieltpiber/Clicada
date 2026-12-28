//! Shares work between threads.

use std::convert::Infallible;
use std::panic::resume_unwind;
use std::result;
use std::sync::Mutex;
use std::sync::atomic::{AtomicBool, Ordering};
use std::thread;

/// Does `work` on each item. `workers` hold the memory of one thread each, and the first is for the
/// calling thread. The others only get a thread if there are items enough to go round.
///
/// Any worker can get any item, so items must not depend on each other or on their worker.
pub fn share<W: Send, T>(
    workers: &mut [W],
    items: impl ExactSizeIterator<Item = T> + Send,
    work: impl Fn(&mut W, T) + Sync,
) {
    let Ok(()) = share_until(workers, items, work, || Ok::<_, Infallible>(()));
}

/// [Shares](share) work that can be called off. The calling thread runs `check_active` after each
/// item of its own. If that fails, every thread stops after the item it is at, and the error comes
/// back. The same goes for a panic on any thread.
pub fn share_until<W: Send, T, E>(
    workers: &mut [W],
    items: impl ExactSizeIterator<Item = T> + Send,
    work: impl Fn(&mut W, T) + Sync,
    mut check_active: impl FnMut() -> result::Result<(), E>,
) -> result::Result<(), E> {
    let (own, helpers) = workers.split_first_mut().expect("at least one worker");
    let helpers = helpers.iter_mut().take(items.len().saturating_sub(1));
    let items = Mutex::new(items);
    let stopped = AtomicBool::new(false);
    // Does the next item and tells if there was one left to do.
    let work_next = |worker: &mut W| {
        if stopped.load(Ordering::Relaxed) {
            return false;
        }
        // A statement of its own, so that the others don't wait for the lock while this one works.
        let next = items.lock().unwrap().next();
        next.map(|item| work(worker, item)).is_some()
    };
    let mut work_here = || {
        while work_next(own) {
            check_active()?;
        }
        Ok(())
    };
    if helpers.len() == 0 {
        return work_here();
    }
    thread::scope(|scope| {
        let mut started = Vec::new();
        for helper in helpers {
            let help = || {
                let _stop = StopOthers(&stopped);
                while work_next(helper) {}
            };
            // If the system can't start a thread, the others do its share.
            started.extend(thread::Builder::new().spawn_scoped(scope, help));
        }
        let result = {
            let _stop = StopOthers(&stopped);
            work_here()
        };
        // The scope would wait for them too, but Android 17 leaks 5 KB for each thread that nobody joins.
        // A photo takes hundreds of them.
        for helper in started {
            helper.join().unwrap_or_else(|panic| resume_unwind(panic));
        }
        result
    })
}

/// Stops every thread when one leaves, whether it was called off, panicked or found no item left.
struct StopOthers<'a>(&'a AtomicBool);

impl Drop for StopOthers<'_> {
    fn drop(&mut self) {
        self.0.store(true, Ordering::Relaxed);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::panic::{AssertUnwindSafe, catch_unwind};
    use std::sync::atomic::AtomicUsize;
    use std::thread::ThreadId;

    /// So many items, and the threads that asked for one.
    struct Asked<'a>(usize, &'a mut Vec<ThreadId>);

    impl Iterator for Asked<'_> {
        type Item = ();

        fn next(&mut self) -> Option<()> {
            self.1.push(thread::current().id());
            self.0 = self.0.checked_sub(1)?;
            Some(())
        }

        fn size_hint(&self) -> (usize, Option<usize>) {
            (self.0, Some(self.0))
        }
    }

    impl ExactSizeIterator for Asked<'_> {}

    #[test]
    fn does_every_item_once() {
        for (threads, count) in (1..5).flat_map(|threads| (0..7).map(move |count| (threads, count)))
        {
            let mut done = vec![0; count];
            let mut workers = vec![0; threads];
            share(&mut workers, done.iter_mut().enumerate(), |worker, (at, item)| {
                *item += at + 1;
                *worker += 1;
            });
            assert!(done.iter().enumerate().all(|(at, item)| *item == at + 1), "{done:?}");
            assert_eq!(workers.iter().sum::<usize>(), count);
        }
    }

    #[test]
    fn starts_no_thread_for_a_single_item() {
        let caller = thread::current().id();
        // Every thread asks for an item, even if none is left for it.
        let mut asked = Vec::new();
        let items = Asked(1, &mut asked);
        share(&mut [(); 8], items, |(), ()| {});
        assert!(asked.iter().all(|thread| *thread == caller), "{asked:?}");
    }

    /// So many items that no machine gets through them all before the second check.
    const ENDLESS: usize = usize::MAX;

    #[test]
    fn stops_every_thread_when_called_off() {
        let caller = thread::current().id();
        for threads in 1..5 {
            let done = AtomicUsize::new(0);
            let work = |(): &mut (), _| {
                done.fetch_add(1, Ordering::Relaxed);
            };
            let mut checks = 0;
            let called_off = share_until(&mut vec![(); threads], 0..ENDLESS, work, || {
                assert_eq!(thread::current().id(), caller);
                checks += 1;
                if checks == 3 { Err("called off") } else { Ok(()) }
            });
            assert_eq!((called_off, checks), (Err("called off"), 3));
            // Once after each of its own items, which are all of them if it is alone.
            let done = done.into_inner();
            assert!(if threads == 1 { done == 3 } else { done >= 3 }, "{done} on {threads}");
        }
    }

    #[test]
    fn stops_every_thread_when_one_panics() {
        for on_caller in [true, false] {
            let caller = thread::current().id();
            let work = |(): &mut (), _| {
                assert!((thread::current().id() == caller) != on_caller, "the work itself failed");
            };
            let shared = || share(&mut [(); 3], 0..ENDLESS, work);
            assert!(catch_unwind(AssertUnwindSafe(shared)).is_err());
        }
    }
}
