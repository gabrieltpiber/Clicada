//! Why a photo can't be opened or developed.

use std::collections::TryReserveError;
use std::{fmt, io, iter};

#[derive(Debug)]
pub enum Error {
    /// The file is damaged or needs something that isn't supported. The message is for people.
    Refused(String),
    /// Reading the file failed.
    Io(io::Error),
    OutOfMemory,
    /// Hardware that only makes developing faster has failed. The photo develops without it, to the
    /// same pixels. The message is for programmers.
    Accelerator(String),
}

pub type Result<T> = std::result::Result<T, Error>;

impl fmt::Display for Error {
    fn fmt(&self, f: &mut fmt::Formatter) -> fmt::Result {
        match self {
            Self::Refused(reason) => f.write_str(reason),
            Self::Io(error) => error.fmt(f),
            Self::OutOfMemory => f.write_str("There isn't enough free memory."),
            Self::Accelerator(reason) => f.write_str(reason),
        }
    }
}

impl std::error::Error for Error {}

impl From<io::Error> for Error {
    fn from(error: io::Error) -> Self {
        Self::Io(error)
    }
}

impl From<TryReserveError> for Error {
    fn from(_: TryReserveError) -> Self {
        Self::OutOfMemory
    }
}

/// Returns a refusal with the formatted message.
macro_rules! refuse {
    ($($message:tt)+) => {
        return Err($crate::Error::Refused(format!($($message)+)))
    };
}

/// Refuses the file with the formatted message unless the condition holds.
macro_rules! ensure {
    ($condition:expr, $($message:tt)+) => {
        let holds: bool = $condition;
        if !holds {
            $crate::error::refuse!($($message)+);
        }
    };
}

pub(crate) use {ensure, refuse};

/// Collects values whose number depends on the file. Collecting into a `Vec` the usual way would
/// abort the whole app when memory runs out.
pub(crate) fn collect<T>(values: impl ExactSizeIterator<Item = T>) -> Result<Vec<T>> {
    let mut collected = Vec::new();
    collected.try_reserve_exact(values.len())?;
    collected.extend(values);
    Ok(collected)
}

/// A buffer of zeros, allocated like [`collect`].
pub(crate) fn zeroed<T: Clone + Default>(length: usize) -> Result<Vec<T>> {
    collect(iter::repeat_n(T::default(), length))
}
