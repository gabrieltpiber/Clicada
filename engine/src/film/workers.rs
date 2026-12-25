//! Shares work between threads.

use std::sync::Mutex;
use std::thread;

/// Does `work` on each item. `workers` hold the memory of one thread each, and the first is for the
/// calling thread. The others only get a thread if there are items enough to go round.
///
/// Any worker can get any item, so items must not depend on each other or on their worker.
pub fn share<W: Send, T: Send>(
    workers: &mut [W],
    items: impl ExactSizeIterator<Item = T> + Send,
    work: impl Fn(&mut W, T) + Sync,
) {
    let (own, helpers) = workers.split_first_mut().expect("at least one worker");
    let helpers = helpers.iter_mut().take(items.len().saturating_sub(1));
    if helpers.len() == 0 {
        return items.for_each(|item| work(own, item));
    }
    let items = Mutex::new(items);
    let work = |worker: &mut W| {
        loop {
            // A panic is passed on by the scope, so a poisoned lock is never seen by a caller.
            let Some(item) = items.lock().unwrap().next() else { break };
            work(worker, item);
        }
    };
    thread::scope(|scope| {
        for helper in helpers {
            // If the system can't start a thread, the others do its share.
            let _ = thread::Builder::new().spawn_scoped(scope, || work(helper));
        }
        work(own);
    });
}

#[cfg(test)]
mod tests {
    use super::*;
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
}
