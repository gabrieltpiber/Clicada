//! CamApp's photographic engine: the pixel work behind the darkroom.

mod demosaic;
pub mod dng;
mod error;
pub mod film;
pub mod grain;
pub mod neutral;
mod upright;

pub use error::{Error, Result};
