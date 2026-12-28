//! Works on the pixels of an `android.graphics.Bitmap` where they are.

use std::ffi::{c_int, c_void};
use std::{ptr, slice};

use clicada_engine::jpeg::{self, Picture};
use clicada_engine::neutral::Band;
use jni_sys::{JNIEnv, jobject};

use crate::java::{Failure, Java, Progress};

const RGBA_8888: i32 = 1;
const PIXEL_BYTES: usize = 4;

/// `AndroidBitmapInfo` of the NDK's bitmap.h.
#[repr(C)]
#[derive(Default)]
struct Info {
    width: u32,
    height: u32,
    /// Bytes from one row to the next.
    stride: u32,
    format: i32,
    flags: u32,
}

#[link(name = "jnigraphics")]
unsafe extern "C" {
    fn AndroidBitmap_getInfo(env: *mut JNIEnv, bitmap: jobject, info: *mut Info) -> c_int;
    fn AndroidBitmap_lockPixels(
        env: *mut JNIEnv,
        bitmap: jobject,
        address: *mut *mut c_void,
    ) -> c_int;
    fn AndroidBitmap_unlockPixels(env: *mut JNIEnv, bitmap: jobject) -> c_int;
}

pub struct Bitmap<'a> {
    java: &'a Java,
    object: jobject,
    width: usize,
    height: usize,
    stride: usize,
    /// Bytes from the first pixel to the end of the last.
    length: usize,
}

impl<'a> Bitmap<'a> {
    /// Fails unless the bitmap has pixels, and four bytes for each.
    ///
    /// # Safety
    ///
    /// `object` must be null or a reference to a bitmap, valid for as long as the result. Nothing
    /// else may use the bitmap meanwhile.
    pub unsafe fn new(java: &'a Java, object: jobject) -> Result<Self, Failure> {
        const UNFIT: Failure = Failure::Misused(c"The bitmap isn't one of ARGB_8888 pixels.");
        if object.is_null() {
            return Err(UNFIT);
        }
        let mut info = Info::default();
        // SAFETY: the environment and the object are valid, and `info` has the layout of bitmap.h.
        let result = unsafe { AndroidBitmap_getInfo(java.env, object, &mut info) };
        if result != 0 || info.format != RGBA_8888 {
            return Err(UNFIT);
        }
        let (width, height) = (info.width as usize, info.height as usize);
        let stride = info.stride as usize;
        // No slice may be longer than `isize::MAX`.
        let length = width
            .checked_mul(PIXEL_BYTES)
            .filter(|&row| row > 0 && row <= stride)
            .and_then(|row| stride.checked_mul(height.checked_sub(1)?)?.checked_add(row))
            .filter(|&length| isize::try_from(length).is_ok());
        let Some(length) = length else { return Err(UNFIT) };
        Ok(Self { java, object, width, height, stride, length })
    }

    /// Fails unless the bitmap has this size.
    pub fn sized(self, width: usize, height: usize) -> Result<Self, Failure> {
        if (self.width, self.height) != (width, height) {
            return Err(Failure::Misused(c"The bitmap doesn't fit the scan."));
        }
        Ok(self)
    }

    /// The pixels as a JPEG. The bitmap is only locked until that is done.
    pub fn encode(&mut self, quality: u32, threads: usize) -> Result<Vec<u8>, Failure> {
        let Self { java, width, height, stride, .. } = *self;
        let mut locked = Locked::new(self)?;
        let picture = Picture { bytes: locked.pixels(), width, height, stride };
        let jpeg = jpeg::encode(picture, quality, threads);
        drop(locked);
        if java.has_thrown() { Err(Failure::Thrown) } else { Ok(jpeg?) }
    }

    /// [Places](Self::place) one band after the other, and reports after each how many of the `total`
    /// are done.
    pub fn place_each(
        &mut self,
        total: usize,
        progress: &Progress,
    ) -> impl FnMut(Band) -> Result<(), Failure> {
        let mut done = 0;
        move |band: Band| {
            self.place(&band)?;
            done += 1;
            progress.report(done, total)
        }
    }

    /// Copies a finished band to its place. The bitmap is only locked meanwhile, so no Java code
    /// ever runs while it is.
    fn place(&mut self, band: &Band) -> Result<(), Failure> {
        let (java, stride) = (self.java, self.stride);
        let mut locked = Locked::new(self)?;
        let pixels = locked.pixels();
        for (y, line) in (band.top..).zip(band.pixels.chunks_exact(band.width)) {
            let at = y * stride + band.left * PIXEL_BYTES;
            let line = line.as_flattened();
            pixels[at..at + line.len()].copy_from_slice(line);
        }
        drop(locked);
        // Unlocking tells Java that the pixels changed.
        if java.has_thrown() { Err(Failure::Thrown) } else { Ok(()) }
    }
}

/// A bitmap whose pixels stay where they are until this is dropped, even by a panic.
/// Locks are counted, so holding the bitmap exclusively is what rules out a second one.
struct Locked<'a, 'b> {
    bitmap: &'a mut Bitmap<'b>,
    address: *mut u8,
}

impl<'a, 'b> Locked<'a, 'b> {
    fn new(bitmap: &'a mut Bitmap<'b>) -> Result<Self, Failure> {
        const UNLOCKABLE: Failure = Failure::Misused(c"The bitmap can't be locked.");
        let mut address = ptr::null_mut();
        // SAFETY: the environment and the object are valid.
        let result =
            unsafe { AndroidBitmap_lockPixels(bitmap.java.env, bitmap.object, &mut address) };
        if result != 0 {
            return Err(UNLOCKABLE);
        }
        // From here on, whatever happens unlocks it.
        let locked = Self { bitmap, address: address.cast() };
        if address.is_null() { Err(UNLOCKABLE) } else { Ok(locked) }
    }

    fn pixels(&mut self) -> &mut [u8] {
        // SAFETY: a locked bitmap has this many bytes from its first pixel to its last, all of them
        // initialized. Nothing else uses them until this is dropped.
        unsafe { slice::from_raw_parts_mut(self.address, self.bitmap.length) }
    }
}

impl Drop for Locked<'_, '_> {
    fn drop(&mut self) {
        // SAFETY: the environment and the object are valid, and this balances the lock.
        unsafe { AndroidBitmap_unlockPixels(self.bitmap.java.env, self.bitmap.object) };
    }
}
