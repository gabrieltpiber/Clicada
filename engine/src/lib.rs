//! clicada's photographic engine: the pixel work behind the darkroom.

pub mod cache;
mod demosaic;
pub mod dng;
mod error;
pub mod film;
pub mod grain;
pub mod jpeg;
pub mod kit;
mod math;
pub mod neutral;
pub mod stock;
mod upright;
mod workers;

pub use error::{Error, Result};
