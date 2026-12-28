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
use jni_sys::{JNI_FALSE, JNI_TRUE, JNIEnv, jboolean, jbyteArray, jfloat, jint, jlong, jobject};

use bitmap::Bitmap;
use film::{Backend, Means};
use gpu::probe::{Verdict, probe};
use java::{Failure, Java, pack};

/// The most threads that `developRegion` takes.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_camapp_probe_render_NeutralRenderer_maxThreads(
    _: *mut JNIEnv,
    _: jobject,
) -> jint {
    film::MAX_THREADS as jint
}

/// Whether `developRegion` can develop crystals on the GPU. It can't on most, or once that has failed. The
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

/// Whether `developRegion` can develop clouds on a `backend`, a number of GrainBackend.kt. It can't once that
/// has failed. The first call takes a while, as it gets the GPU ready.
///
/// # Safety
///
/// Only for the Java runtime to call, as `NeutralRenderer.cloudsOn`.
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_com_camapp_probe_render_NeutralRenderer_cloudsOn(
    env: *mut JNIEnv,
    _: jobject,
    backend: jint,
) -> jboolean {
    // SAFETY: the runtime passes the environment of the thread that is calling.
    let java = unsafe { Java::new(env) };
    java.answer(|| {
        Ok(boolean(match Backend::new(backend)? {
            Backend::Processor => true,
            Backend::Gpu(api) => gpu::clouds_usable(api),
        }))
    })
}

/// Develops a few small pieces of made-up film with clouds on a `backend`, and compares them with those of the
/// processor. Returns how many microseconds a megapixel takes, 0 if the backend is of no use or got a pixel
/// wrong, or -1 if it is too busy to tell. The processor takes so many `threads`.
///
/// Runs `check_active`, a Runnable, now and then on the calling thread. Whatever that throws ends the trial and
/// reaches the caller.
///
/// # Safety
///
/// Only for the Java runtime to call, as `NeutralRenderer.probeClouds`.
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_com_camapp_probe_render_NeutralRenderer_probeClouds(
    env: *mut JNIEnv,
    _: jobject,
    backend: jint,
    threads: jint,
    check_active: jobject,
) -> jlong {
    // SAFETY: the runtime passes the environment of the thread that is calling.
    let java = unsafe { Java::new(env) };
    java.answer(|| {
        // SAFETY: Kotlin declares a Runnable.
        let check_active = unsafe { java.runnable(check_active) }?;
        let api = match Backend::new(backend)? {
            Backend::Processor => None,
            Backend::Gpu(api) => Some(api),
        };
        Ok(match probe(api, film::threads(threads)?, || check_active.run())? {
            Verdict::Right(pace) => pace.max(1) as jlong,
            Verdict::Useless => 0,
            Verdict::Busy => -1,
        })
    })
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
/// ignores them and `grain`. Those from `body` to `aspect` are those of CameraKit.kt, and `body` is 0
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
    aspect: jint,
    grain: jboolean,
) -> jlong {
    // SAFETY: the runtime passes the environment of the thread that is calling.
    let java = unsafe { Java::new(env) };
    java.answer(|| {
        // SAFETY: Kotlin keeps the file open until this returns, and leaves it alone meanwhile.
        let dng = unsafe { borrow(dng) }?;
        let kit = film::kit([body, optic, focal_mm, aspect])?;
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
/// Everything from `look` to `aspect` must be as it was measured, and so must whether there is any `grain`.
/// That is 0 for none or a number of GrainTexture.kt, and `seed` decides where its crystals lie. The neutral scan ignores all of these but `look`
/// and the kit.
///
/// Film is developed on `threads` threads, from 1 to 8, which changes no pixel. The neutral scan only
/// takes the calling one, but still refuses any other number. Grain develops on a `backend`, a number of
/// GrainBackend.kt, which changes no pixel either. If that can't be used, the processor steps in, unless this
/// is `strict` and fails with an IllegalStateException. Returns the number of what the grain developed on.
///
/// Runs `check_active`, a Runnable, before placing each band of a neutral scan. Film runs it before
/// each band and row that it reads, and among the crystals. After placing each band, tells
/// `progress`, a LongConsumer, how many are done in the high half and how many there are in the low one.
/// That starts over if the GPU fails. Both run on the calling thread. Whatever they throw ends the development and reaches the caller.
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
    aspect: jint,
    grain: jint,
    seed: jlong,
    left: jint,
    top: jint,
    width: jint,
    height: jint,
    threads: jint,
    backend: jint,
    strict: jboolean,
    check_active: jobject,
    progress: jobject,
) -> jint {
    // SAFETY: the runtime passes the environment of the thread that is calling.
    let java = unsafe { Java::new(env) };
    java.answer(|| {
        // SAFETY: Kotlin keeps the file open until this returns, and leaves it alone meanwhile.
        let dng = unsafe { borrow(dng) }?;
        // SAFETY: Kotlin declares a Runnable.
        let check_active = unsafe { java.runnable(check_active) }?;
        // SAFETY: Kotlin declares a LongConsumer.
        let progress = unsafe { java.progress(progress) }?;
        let means = Means {
            threads: film::threads(threads)?,
            backend: Backend::new(backend)?,
            strict: strict != JNI_FALSE,
        };
        let texture = film::texture(grain, seed as u64)?;
        let region = region([left, top, width, height])?;
        // SAFETY: Kotlin declares a Bitmap, and shares it with nobody until this returns.
        let bitmap = unsafe { Bitmap::new(&java, bitmap) }?;
        let mut bitmap = bitmap.sized(region.width, region.height)?;
        let kit = film::kit([body, optic, focal_mm, aspect])?;
        let developed_on = match film::recipe(look, stops, kelvin, glow, lift, kit)? {
            None => {
                let mut neutral = Neutral::open_with_kit(&*dng, kit)?;
                let mut place = bitmap.place_each(neutral.bands(region)?, &progress);
                neutral.develop_region(region, |band| {
                    check_active.run()?;
                    place(band)
                })?;
                Backend::Processor
            }
            Some(recipe) => {
                let film = &mut film::open(&dng, &recipe)?;
                film::develop(film, region, texture, means, &check_active, &progress, &mut bitmap)?
            }
        };
        Ok(developed_on.id())
    })
}

/// Encodes an ARGB_8888 bitmap as a JPEG with the colour of every pixel, at a `quality` from 1 to 100. Works on
/// `threads` threads, from 1 to 8, which changes no byte. Returns null once there is an exception.
///
/// # Safety
///
/// Only for the Java runtime to call, as `NeutralRenderer.encodeJpeg`.
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_com_camapp_probe_render_NeutralRenderer_encodeJpeg(
    env: *mut JNIEnv,
    _: jobject,
    bitmap: jobject,
    quality: jint,
    threads: jint,
) -> jbyteArray {
    // SAFETY: the runtime passes the environment of the thread that is calling.
    let java = unsafe { Java::new(env) };
    java.answer(|| {
        // SAFETY: Kotlin declares a Bitmap, and nobody changes or recycles it until this returns.
        let mut bitmap = unsafe { Bitmap::new(&java, bitmap) }?;
        // None is 0 or less, and the encoder refuses that.
        let quality = u32::try_from(quality).unwrap_or(0);
        java.byte_array(&bitmap.encode(quality, film::threads(threads)?)?)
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
