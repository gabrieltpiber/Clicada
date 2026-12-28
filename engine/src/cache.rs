//! Keeps tables that take longer to work out than a small render does.

use std::sync::{Arc, Mutex, PoisonError};

use crate::error::Result;

/// A value and what it was made from.
type Entry<K, V> = Option<(K, Arc<V>)>;

/// The latest `N` values asked for, by what they were made from. Older ones go as soon as nobody
/// uses them any more.
///
/// Whatever it still holds goes with it. In a `static`, that stays for as long as the app runs.
pub struct Cache<K, V, const N: usize>(Mutex<[Entry<K, V>; N]>);

impl<K: PartialEq, V, const N: usize> Cache<K, V, N> {
    #[expect(clippy::new_without_default, reason = "a static can't have a default")]
    pub const fn new() -> Self {
        Self(Mutex::new([const { None }; N]))
    }

    /// The value for `key`, which `make` works out if it isn't there. Everyone else waits for that,
    /// as they most likely want the same one. A failure leaves the cache as it was.
    pub fn get(&self, key: K, make: impl FnOnce() -> Result<V>) -> Result<Arc<V>> {
        // Nothing panics halfway through a change, so what a poisoned lock holds is still good.
        let mut held = self.0.lock().unwrap_or_else(PoisonError::into_inner);
        let is_it = |entry: &Entry<K, V>| entry.as_ref().is_some_and(|(from, _)| *from == key);
        let at = match held.iter().position(is_it) {
            Some(at) => at,
            None => {
                held[N - 1] = Some((key, Arc::new(make()?)));
                N - 1
            }
        };
        held[..=at].rotate_right(1);
        let (_, value) = held[0].as_ref().expect("the latest value comes first");
        Ok(Arc::clone(value))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::Error;
    use std::panic::{AssertUnwindSafe, catch_unwind};
    use std::sync::atomic::{AtomicUsize, Ordering};
    use std::thread;

    #[test]
    fn keeps_the_latest_values_and_no_more() {
        let cache = Cache::<_, _, 2>::new();
        let made = |key| {
            let mut made = false;
            let value = cache.get(key, || {
                made = true;
                Ok(key * 10)
            });
            assert_eq!(*value.unwrap(), key * 10);
            made
        };
        assert_eq!([1, 2, 1, 2].map(made), [true, true, false, false]);
        // 1 was asked for longest ago.
        assert_eq!([3, 2, 1, 3].map(made), [true, false, true, true]);

        let first = Arc::downgrade(&cache.get(4, || Ok(40)).unwrap());
        made(5);
        assert!(first.upgrade().is_some());
        made(6);
        assert!(first.upgrade().is_none(), "a value that fell out is still in memory");
    }

    #[test]
    fn makes_a_value_once_for_all_threads() {
        let cache = Cache::<_, _, 1>::new();
        let made = AtomicUsize::new(0);
        thread::scope(|scope| {
            for _ in 0..8 {
                scope.spawn(|| {
                    let value = cache.get((), || Ok(made.fetch_add(1, Ordering::Relaxed)));
                    assert_eq!(*value.unwrap(), 0);
                });
            }
        });
    }

    #[test]
    fn survives_values_that_cannot_be_made() {
        let cache = Cache::<_, _, 1>::new();
        cache.get(1, || Ok(10)).unwrap();
        assert!(cache.get(2, || Err(Error::OutOfMemory)).is_err());
        assert!(catch_unwind(AssertUnwindSafe(|| cache.get(3, || panic!("it failed")))).is_err());
        let kept = cache.get(1, || panic!("a failure took the value along"));
        assert_eq!(*kept.unwrap(), 10);
    }
}
