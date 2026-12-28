//! Answers Java: turns failures and panics into exceptions, and runs its callbacks.

use std::ffi::{CStr, CString};
use std::panic::{self, AssertUnwindSafe};

use clicada_engine::Error;
use jni_sys::{JNI_FALSE, JNIEnv, jbyteArray, jlong, jmethodID, jobject, jsize};

/// Calls a function of the table that every JNI environment points to.
macro_rules! call {
    ($env:expr, $function:ident $(, $argument:expr)*) => {
        ((**$env).$function.expect(stringify!($function)))($env $(, $argument)*)
    };
}

/// Two numbers as the one `long` that Java gets, which NeutralRenderer.kt takes apart again. Neither can
/// be more than an `int` holds, as a frame has at most 8192 pixels a side.
pub fn pack(high: usize, low: usize) -> jlong {
    (high as jlong) << 32 | (low as jlong & 0xffff_ffff)
}

pub enum Failure {
    Engine(Error),
    /// The app and the engine disagree about how to work together.
    Misused(&'static CStr),
    /// Java code that was called threw an exception, which is pending.
    Thrown,
}

impl From<Error> for Failure {
    fn from(error: Error) -> Self {
        Self::Engine(error)
    }
}

/// The thread of a native method while it runs.
pub struct Java {
    pub env: *mut JNIEnv,
}

impl Java {
    /// # Safety
    ///
    /// `env` must be the environment of this thread, inside a native method that outlives the
    /// result, and no exception may be pending.
    pub unsafe fn new(env: *mut JNIEnv) -> Self {
        Self { env }
    }

    /// Answers with the result of `work`, or with an exception. No panic gets past this.
    pub fn answer<T: Default>(&self, work: impl FnOnce() -> Result<T, Failure>) -> T {
        // Whatever a panic leaves half done is dropped with `work`.
        let failure = match panic::catch_unwind(AssertUnwindSafe(work)) {
            Ok(Ok(value)) => return value,
            Ok(Err(failure)) => failure,
            Err(_) => Failure::Misused(c"The engine panicked."),
        };
        let owned = |message: String| CString::new(message).unwrap_or_default();
        match failure {
            Failure::Thrown => {}
            Failure::Misused(reason) => self.throw(c"java/lang/IllegalStateException", reason),
            Failure::Engine(Error::Refused(reason)) => {
                self.throw(c"java/lang/IllegalArgumentException", &owned(reason));
            }
            Failure::Engine(Error::Io(error)) => {
                self.throw(c"java/io/IOException", &owned(error.to_string()));
            }
            // The processor takes over before this gets here, unless somebody asked for that very backend.
            Failure::Engine(Error::Accelerator(reason)) => {
                self.throw(c"java/lang/IllegalStateException", &owned(reason));
            }
            Failure::Engine(Error::OutOfMemory) => {
                self.throw(c"java/lang/OutOfMemoryError", c"The engine ran out of memory.");
            }
        }
        T::default()
    }

    /// Throws a new exception, unless there is one already. Messages are ASCII, which is the same
    /// in Java's own encoding.
    fn throw(&self, class: &CStr, message: &CStr) {
        if self.has_thrown() {
            return;
        }
        // SAFETY: `env` is valid and nothing is pending. Both strings end in a zero. When the class
        // is missing, the exception about that is thrown instead.
        unsafe {
            let class = call!(self.env, FindClass, class.as_ptr());
            if !class.is_null() {
                call!(self.env, ThrowNew, class, message.as_ptr());
            }
        }
    }

    pub fn has_thrown(&self) -> bool {
        // SAFETY: `env` is valid, and this may be asked at any time.
        unsafe { call!(self.env, ExceptionCheck) != JNI_FALSE }
    }

    /// # Safety
    ///
    /// `object` must be null or a reference to a `java.lang.Runnable`, valid for as long as the
    /// result.
    pub unsafe fn runnable(&self, object: jobject) -> Result<Runnable<'_>, Failure> {
        if object.is_null() {
            return Err(Failure::Misused(c"There is nothing to run."));
        }
        let run = self.method(c"java/lang/Runnable", c"run", c"()V")?;
        Ok(Runnable { java: self, object, run })
    }

    /// # Safety
    ///
    /// `object` must be null or a reference to a `java.util.function.LongConsumer`, valid for as long as
    /// the result.
    pub unsafe fn progress(&self, object: jobject) -> Result<Progress<'_>, Failure> {
        if object.is_null() {
            return Err(Failure::Misused(c"There is nobody to report to."));
        }
        let accept = self.method(c"java/util/function/LongConsumer", c"accept", c"(J)V")?;
        Ok(Progress { java: self, object, accept })
    }

    /// A new array for Java with a copy of `bytes`.
    pub fn byte_array(&self, bytes: &[u8]) -> Result<jbyteArray, Failure> {
        let length = jsize::try_from(bytes.len()).map_err(|_| Error::OutOfMemory)?;
        // SAFETY: `env` is valid and nothing is pending, as every failure ends the work. The array is as long as
        // `bytes`, and a byte of Java is a byte. Without room for it, an exception is pending instead.
        unsafe {
            let array = call!(self.env, NewByteArray, length);
            if array.is_null() {
                return Err(Failure::Thrown);
            }
            call!(self.env, SetByteArrayRegion, array, 0, length, bytes.as_ptr().cast());
            Ok(array)
        }
    }

    /// Finds a method of a class or interface. It can be called for as long as there is an object
    /// of that class.
    fn method(&self, class: &CStr, name: &CStr, signature: &CStr) -> Result<jmethodID, Failure> {
        // SAFETY: `env` is valid and nothing is pending, as every failure ends the work. All strings
        // end in a zero. The class is only let go of once, which is allowed even if looking for the
        // method threw an exception.
        let method = unsafe {
            let class = call!(self.env, FindClass, class.as_ptr());
            if class.is_null() {
                return Err(Failure::Thrown);
            }
            let method = call!(self.env, GetMethodID, class, name.as_ptr(), signature.as_ptr());
            call!(self.env, DeleteLocalRef, class);
            method
        };
        if method.is_null() { Err(Failure::Thrown) } else { Ok(method) }
    }
}

/// A `java.lang.Runnable`.
pub struct Runnable<'a> {
    java: &'a Java,
    object: jobject,
    run: jmethodID,
}

impl Runnable<'_> {
    pub fn run(&self) -> Result<(), Failure> {
        let env = self.java.env;
        // SAFETY: `env` and `object` are valid, nothing is pending because every failure ends the
        // work, and `run` is a method of this object that takes and returns nothing.
        unsafe { call!(env, CallVoidMethod, self.object, self.run) };
        if self.java.has_thrown() { Err(Failure::Thrown) } else { Ok(()) }
    }
}

/// A `java.util.function.LongConsumer` that hears how far a render is.
pub struct Progress<'a> {
    java: &'a Java,
    object: jobject,
    accept: jmethodID,
}

impl Progress<'_> {
    /// Tells Java that `done` bands of `total` are in the bitmap, with both [packed](pack) in one number.
    pub fn report(&self, done: usize, total: usize) -> Result<(), Failure> {
        let env = self.java.env;
        // SAFETY: `env` and `object` are valid, nothing is pending because every failure ends the
        // work, and `accept` is a method of this object that takes a long and returns nothing.
        unsafe { call!(env, CallVoidMethod, self.object, self.accept, pack(done, total)) };
        if self.java.has_thrown() { Err(Failure::Thrown) } else { Ok(()) }
    }
}
