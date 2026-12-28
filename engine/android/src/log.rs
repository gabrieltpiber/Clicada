//! Writes to Android's log, for whoever looks into how the engine did.

use std::ffi::{CString, c_char, c_int};

const INFO: c_int = 4;

#[link(name = "log")]
unsafe extern "C" {
    fn __android_log_write(priority: c_int, tag: *const c_char, text: *const c_char) -> c_int;
}

pub fn log(message: &str) {
    let message = CString::new(message).unwrap_or_default();
    // SAFETY: both strings end in a zero and outlive the call.
    unsafe { __android_log_write(INFO, c"ClicadaEngine".as_ptr(), message.as_ptr()) };
}
