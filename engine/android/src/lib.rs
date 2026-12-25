//! The native half of `NeutralRenderer.kt`, and the only unsafe code of the engine.

#![cfg(target_os = "android")]

// Without unwinding, a panic would end the app instead of becoming an exception.
#[cfg(not(panic = "unwind"))]
compile_error!("The engine needs panic = \"unwind\".");

mod bitmap;
mod java;

use std::fs::File;
use std::mem::ManuallyDrop;
use std::os::fd::FromRawFd;

use camapp_engine::neutral::Neutral;
use jni_sys::{JNIEnv, jint, jlong, jobject};

use bitmap::Bitmap;
use java::{Failure, Java};

/// Refuses a DNG that can't be developed. Returns the size of its upright scan, with the width in
/// the high half and the height in the low one.
///
/// # Safety
///
/// Only for the Java runtime to call, as `NeutralRenderer.measure`.
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_com_camapp_probe_render_NeutralRenderer_measure(
    env: *mut JNIEnv,
    _: jobject,
    dng: jint,
) -> jlong {
    // SAFETY: the runtime passes the environment of the thread that is calling.
    let java = unsafe { Java::new(env) };
    java.answer(|| {
        // SAFETY: Kotlin keeps the file open until this returns, and leaves it alone meanwhile.
        let dng = unsafe { borrow(dng) }?;
        let (width, height) = Neutral::open(&*dng)?.size();
        Ok((width as jlong) << 32 | height as jlong)
    })
}

/// Develops a DNG into a new ARGB_8888 bitmap of its measured size. Runs `check_active`, a
/// Runnable, before placing each band. Whatever that throws ends the development and reaches the
/// caller.
///
/// # Safety
///
/// Only for the Java runtime to call, as `NeutralRenderer.develop`.
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_com_camapp_probe_render_NeutralRenderer_develop(
    env: *mut JNIEnv,
    _: jobject,
    dng: jint,
    bitmap: jobject,
    check_active: jobject,
) {
    // SAFETY: the runtime passes the environment of the thread that is calling.
    let java = unsafe { Java::new(env) };
    java.answer(|| {
        // SAFETY: Kotlin keeps the file open until this returns, and leaves it alone meanwhile.
        let dng = unsafe { borrow(dng) }?;
        let mut neutral = Neutral::open(&*dng)?;
        // SAFETY: Kotlin declares a Bitmap, and shares it with nobody until this returns.
        let mut bitmap = unsafe { Bitmap::new(&java, bitmap, neutral.size()) }?;
        // SAFETY: Kotlin declares a Runnable.
        let check_active = unsafe { java.runnable(check_active) }?;
        neutral.develop(|band| {
            check_active.run()?;
            bitmap.place(&band)
        })
    });
}

/// The file behind a descriptor that stays Kotlin's to close.
///
/// # Safety
///
/// `descriptor` must be negative or open for as long as the file is used.
unsafe fn borrow(descriptor: jint) -> Result<ManuallyDrop<File>, Failure> {
    if descriptor < 0 {
        return Err(Failure::Misused(c"The file isn't open."));
    }
    // SAFETY: the caller keeps it open, and nothing here closes it.
    Ok(ManuallyDrop::new(unsafe { File::from_raw_fd(descriptor) }))
}
