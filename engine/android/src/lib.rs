//! The native half of `NeutralRenderer.kt`, and the only unsafe code of the engine.

#![cfg(target_os = "android")]

// Without unwinding, a panic would end the app instead of becoming an exception.
#[cfg(not(panic = "unwind"))]
compile_error!("The engine needs panic = \"unwind\".");

mod bitmap;
mod film;
mod gpu;
mod java;
mod log;

use std::fs::File;
use std::mem::ManuallyDrop;
use std::os::fd::FromRawFd;

use clicada_engine::dng::Area;
use clicada_engine::neutral::Neutral;
use jni_sys::{JNI_FALSE, JNI_TRUE, JNIEnv, jboolean, jfloat, jint, jlong, jobject};

use bitmap::Bitmap;
use film::Means;
use java::{Failure, Java, pack};

/// The most threads that `developRegion` takes.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_camapp_probe_render_NeutralRenderer_maxThreads(
    _: *mut JNIEnv,
    _: jobject,
) -> jint {
    film::MAX_THREADS as jint
}

/// Whether `developRegion` can develop grain on the GPU. It can't on most, or once that has failed. The
/// first call takes a while, as it gets the GPU ready.
///
/// # Safety
///
/// Only for the Java runtime to call, as `NeutralRenderer.grainsOnGpu`.
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_com_camapp_probe_render_NeutralRenderer_grainsOnGpu(
    env: *mut JNIEnv,
    _: jobject,
) -> jboolean {
    // SAFETY: the runtime passes the environment of the thread that is calling.
    let java = unsafe { Java::new(env) };
    java.answer(|| Ok(boolean(gpu::usable())))
}

/// The colour temperature that the film of `look`, an id of Look.kt, is balanced for on its own. That is 0
/// for the neutral scan, which isn't film. Refuses an id that stands for no look.
///
/// # Safety
///
/// Only for the Java runtime to call, as `NeutralRenderer.balance`.
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_com_camapp_probe_render_NeutralRenderer_balance(
    env: *mut JNIEnv,
    _: jobject,
    look: jint,
) -> jint {
    // SAFETY: the runtime passes the environment of the thread that is calling.
    let java = unsafe { Java::new(env) };
    java.answer(|| Ok(film::look(look)?.map_or(0, |look| look.kelvin() as jint)))
}

/// Refuses a DNG that can't be developed in `look`, an id of Look.kt, or is too small for film to
/// have `grain`. The numbers from `stops` to `lift` are those of Adjustments.kt. The neutral scan
/// ignores them and `grain`. Those from `body` to `focal_mm` are those of CameraKit.kt, and `body` is 0
/// for a photo without a kit. Returns the size of the upright scan, with the width in the high half
/// and the height in the low one.
///
/// # Safety
///
/// Only for the Java runtime to call, as `NeutralRenderer.measure`.
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_com_camapp_probe_render_NeutralRenderer_measure(
    env: *mut JNIEnv,
    _: jobject,
    dng: jint,
    look: jint,
    stops: jfloat,
    kelvin: jint,
    glow: jfloat,
    lift: jfloat,
    body: jint,
    optic: jint,
    focal_mm: jint,
    grain: jboolean,
) -> jlong {
    // SAFETY: the runtime passes the environment of the thread that is calling.
    let java = unsafe { Java::new(env) };
    java.answer(|| {
        // SAFETY: Kotlin keeps the file open until this returns, and leaves it alone meanwhile.
        let dng = unsafe { borrow(dng) }?;
        let kit = film::kit([body, optic, focal_mm])?;
        let (width, height) = match film::recipe(look, stops, kelvin, glow, lift, kit)? {
            None => Neutral::open_with_kit(&*dng, kit)?.size(),
            Some(recipe) => film::measure(&dng, &recipe, grain != JNI_FALSE)?,
        };
        Ok(pack(width, height))
    })
}

/// Develops a region of the upright scan into a new ARGB_8888 bitmap of the region's size. `left` to
/// `height` are those of Region.kt, and can take in the whole measured size. Any region has the pixels
/// and crystals that the whole scan has there. Refuses one that is empty or leaves the scan.
///
/// Everything from `look` to `grain` must be as it was measured. If film is to have `grain`, `seed`
/// decides where its crystals lie. The neutral scan ignores all of these but `look`
/// and the kit.
///
/// Film is developed on `threads` threads, from 1 to 8, which changes no pixel. The neutral scan only
/// takes the calling one, but still refuses any other number. With `gpu`, grain develops on the GPU if
/// that can be used, which changes no pixel either. Returns whether the grain came from there.
///
/// Runs `check_active`, a Runnable, before placing each band of a neutral scan. Film runs it before
/// each band and row that it reads, and among the crystals. After placing each band, tells
/// `progress`, a LongConsumer, how many are done in the high half and how many there are in the low one.
/// That starts over if the GPU fails.
/// Both run on the calling thread. Whatever they throw ends the development and reaches the caller.
///
/// # Safety
///
/// Only for the Java runtime to call, as `NeutralRenderer.developRegion`.
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_com_camapp_probe_render_NeutralRenderer_developRegion(
    env: *mut JNIEnv,
    _: jobject,
    dng: jint,
    bitmap: jobject,
    look: jint,
    stops: jfloat,
    kelvin: jint,
    glow: jfloat,
    lift: jfloat,
    body: jint,
    optic: jint,
    focal_mm: jint,
    grain: jboolean,
    seed: jlong,
    left: jint,
    top: jint,
    width: jint,
    height: jint,
    threads: jint,
    gpu: jboolean,
    check_active: jobject,
    progress: jobject,
) -> jboolean {
    // SAFETY: the runtime passes the environment of the thread that is calling.
    let java = unsafe { Java::new(env) };
    java.answer(|| {
        // SAFETY: Kotlin keeps the file open until this returns, and leaves it alone meanwhile.
        let dng = unsafe { borrow(dng) }?;
        // SAFETY: Kotlin declares a Runnable.
        let check_active = unsafe { java.runnable(check_active) }?;
        // SAFETY: Kotlin declares a LongConsumer.
        let progress = unsafe { java.progress(progress) }?;
        let means = Means { threads: film::threads(threads)?, gpu: gpu != JNI_FALSE };
        let region = region([left, top, width, height])?;
        // SAFETY: Kotlin declares a Bitmap, and shares it with nobody until this returns.
        let mut bitmap = unsafe { Bitmap::new(&java, bitmap, (region.width, region.height)) }?;
        let kit = film::kit([body, optic, focal_mm])?;
        let on_gpu = match film::recipe(look, stops, kelvin, glow, lift, kit)? {
            None => {
                let mut neutral = Neutral::open_with_kit(&*dng, kit)?;
                let mut place = bitmap.place_each(neutral.bands(region)?, &progress);
                neutral.develop_region(region, |band| {
                    check_active.run()?;
                    place(band)
                })?;
                false
            }
            Some(recipe) => {
                let film = &mut film::open(&dng, &recipe)?;
                let seed = (grain != JNI_FALSE).then_some(seed as u64);
                film::develop(film, region, seed, means, &check_active, &progress, &mut bitmap)?
            }
        };
        Ok(boolean(on_gpu))
    })
}

fn boolean(value: bool) -> jboolean {
    if value { JNI_TRUE } else { JNI_FALSE }
}

/// The region with these numbers, which Java has no unsigned type for.
fn region(numbers: [jint; 4]) -> Result<Area, Failure> {
    if numbers.iter().any(|&number| number < 0) {
        return Err(Failure::Misused(c"The region has a negative number."));
    }
    let [left, top, width, height] = numbers.map(|number| number as usize);
    Ok(Area { left, top, width, height })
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
