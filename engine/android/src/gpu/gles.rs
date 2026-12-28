//! Develops clouds with OpenGL ES 3.1, for phones whose Vulkan is missing, wrong or slow.

use std::ffi::{CStr, c_char};
use std::marker::PhantomData;
use std::sync::Arc;
use std::time::Duration;
use std::{mem, ptr, slice};

use clicada_engine::cache::Cache;
use clicada_engine::grain::clouds::gpu::{CONSTANTS, PROGRAMS, Program, SHADER, UNIFORM_WORDS};
use clicada_engine::{Error, Result};

use super::device::{BINDINGS, FORMATS, MOST_LANES};
use super::egl;
use super::{Bench, PLACES, Room, Work};

const WORD: usize = size_of::<u32>();

fn failed<T>(why: impl Into<String>) -> Result<T> {
    Err(Error::Accelerator(why.into()))
}

/// Fails with the first error since the last check. Whatever OpenGL did meanwhile is worth nothing then.
///
/// # Safety
///
/// A context must be current.
unsafe fn check(what: &str) -> Result<()> {
    // SAFETY: the caller sees to it.
    match unsafe { egl::gl_get_error() } {
        egl::NO_ERROR => Ok(()),
        error => failed(format!("{what} failed with OpenGL error {error:#x}")),
    }
}

/// A context for the programs of `clouds.comp`. It is current on no thread, unless one is [using](Current)
/// it. The display belongs to all of the app, so nobody may ever terminate that.
pub struct Gles {
    display: egl::Display,
    surface: egl::Surface,
    context: egl::Context,
    programs: Cache<[Program; PROGRAMS], Programs, FORMATS>,
    /// Invocations in a workgroup.
    lanes: i64,
    /// The most bytes of a buffer that a shader can reach.
    most_range: i64,
}

/// The names of the compiled programs of a format. Only to be dropped while their context is current.
struct Programs(Vec<u32>);

impl Drop for Programs {
    fn drop(&mut self) {
        for &program in &self.0 {
            // SAFETY: the context is current, as `GlesBench` has it so for as long as it lives, and `Gles` sees to
            // it for those that are left.
            unsafe { egl::delete_program(program) };
        }
    }
}

// SAFETY: a context belongs to no thread while it is current on none. `super` lets only one development have
// it at a time.
unsafe impl Send for Gles {}
// SAFETY: as above.
unsafe impl Sync for Gles {}

impl Gles {
    pub fn open() -> Result<Self> {
        let mut gles = Self {
            display: ptr::null_mut(),
            surface: ptr::null_mut(),
            context: ptr::null_mut(),
            programs: Cache::new(),
            lanes: 0,
            most_range: 0,
        };
        gles.open_context()?;
        let [mut most_range, mut most_lanes, mut most_across] = [0; 3];
        {
            let _current = Current::on_this_thread(&gles)?;
            // SAFETY: the context is current, and each of these is one number.
            unsafe {
                egl::get_integer64(egl::MAX_SHADER_STORAGE_BLOCK_SIZE, &mut most_range);
                egl::get_integer64(egl::MAX_COMPUTE_WORK_GROUP_INVOCATIONS, &mut most_lanes);
                egl::get_integer64_at(egl::MAX_COMPUTE_WORK_GROUP_SIZE, 0, &mut most_across);
                check("glGetInteger64v")?;
            }
        }
        gles.most_range = most_range;
        gles.lanes = most_lanes.min(most_across).min(i64::from(MOST_LANES));
        Ok(gles)
    }

    fn open_context(&mut self) -> Result<()> {
        // SAFETY: all lists end with NONE and outlive the calls. The display is initialized before use, which
        // does nothing if the app has already done so.
        unsafe {
            self.display = egl::get_display(ptr::null_mut());
            let initialized = !self.display.is_null()
                && egl::initialize(self.display, ptr::null_mut(), ptr::null_mut()) != 0
                && egl::bind_api(egl::OPENGL_ES_API) != 0;
            if !initialized {
                return failed(format!("no display, EGL error {:#x}", egl::get_error()));
            }
            let wanted = [
                egl::SURFACE_TYPE,
                egl::PBUFFER_BIT,
                egl::RENDERABLE_TYPE,
                egl::OPENGL_ES3_BIT,
                egl::NONE,
            ];
            let (mut config, mut count) = (ptr::null_mut(), 0);
            let found =
                egl::choose_config(self.display, wanted.as_ptr(), &mut config, 1, &mut count);
            if found == 0 || count == 0 {
                return failed("no OpenGL ES 3");
            }
            // Never drawn to. Not every phone can do without one.
            let size = [egl::WIDTH, 1, egl::HEIGHT, 1, egl::NONE];
            self.surface = egl::create_pbuffer_surface(self.display, config, size.as_ptr());
            if self.surface.is_null() {
                return failed("no surface");
            }
            let extensions = egl::query_string(self.display, egl::EXTENSIONS);
            let yields = !extensions.is_null()
                && CStr::from_ptr(extensions)
                    .to_bytes()
                    .split(|&byte| byte == b' ')
                    .any(|name| name == b"EGL_IMG_context_priority");
            let mut attributes = vec![egl::CONTEXT_MAJOR_VERSION, 3, egl::CONTEXT_MINOR_VERSION, 1];
            if yields {
                // The screen and the camera go first.
                attributes.extend([egl::CONTEXT_PRIORITY_LEVEL, egl::CONTEXT_PRIORITY_LOW]);
            }
            attributes.push(egl::NONE);
            self.context =
                egl::create_context(self.display, config, ptr::null_mut(), attributes.as_ptr());
            if self.context.is_null() {
                return failed(format!("no OpenGL ES 3.1, EGL error {:#x}", egl::get_error()));
            }
        }
        Ok(())
    }
}

impl Drop for Gles {
    fn drop(&mut self) {
        // Programs have to go before the context.
        let programs = mem::replace(&mut self.programs, Cache::new());
        if !self.context.is_null() {
            match Current::on_this_thread(self) {
                Ok(_current) => drop(programs),
                // OpenGL mustn't be called now. It deletes them with the context, so only their names are lost.
                Err(_) => mem::forget(programs),
            }
        }
        // SAFETY: it is current nowhere, as whoever uses it holds on to it.
        unsafe {
            if !self.context.is_null() {
                egl::destroy_context(self.display, self.context);
            }
            if !self.surface.is_null() {
                egl::destroy_surface(self.display, self.surface);
            }
        }
    }
}

/// Compiles a program with so many invocations in a workgroup.
///
/// # Safety
///
/// A context must be current.
unsafe fn compile(program: &Program, lanes: i64) -> Result<u32> {
    let pass = program.pass as usize;
    let mut head = format!("#version 310 es\n#define PASS {pass}\n#define LANES {lanes}u\n");
    for (name, value) in CONSTANTS.iter().zip(program.constants) {
        head += &format!("#define {name} {value}u\n");
    }
    let parts = [&head[..], SHADER].map(|part| part.as_ptr().cast::<c_char>());
    let lengths = [&head[..], SHADER].map(|part| part.len() as i32);
    // SAFETY: the caller sees to the context. The texts have these lengths, and so does the room for a log.
    unsafe {
        let shader = egl::create_shader(egl::COMPUTE_SHADER);
        egl::shader_source(shader, 2, parts.as_ptr(), lengths.as_ptr());
        egl::compile_shader(shader);
        let mut done = 0;
        egl::get_shader(shader, egl::COMPILE_STATUS, &mut done);
        if done != egl::TRUE {
            let (mut text, mut length) = ([0u8; 512], 0);
            let room = text.len() as i32;
            egl::get_shader_info_log(shader, room, &mut length, text.as_mut_ptr().cast());
            egl::delete_shader(shader);
            let text =
                String::from_utf8_lossy(&text[..length.clamp(0, room) as usize]).into_owned();
            return failed(format!("pass {pass} of the clouds doesn't compile: {text}"));
        }
        let program = egl::create_program();
        egl::attach_shader(program, shader);
        egl::link_program(program);
        // The program keeps it for as long as it needs it.
        egl::delete_shader(shader);
        egl::get_program(program, egl::LINK_STATUS, &mut done);
        let linked = if done == egl::TRUE {
            check("compiling")
        } else {
            failed(format!("pass {pass} of the clouds doesn't link"))
        };
        linked.map(|()| program).inspect_err(|_| egl::delete_program(program))
    }
}

/// Has a context current on this thread until it is dropped, which has to happen there too.
struct Current {
    display: egl::Display,
    _on_this_thread: PhantomData<*mut ()>,
}

impl Current {
    fn on_this_thread(gles: &Gles) -> Result<Self> {
        let &Gles { display, surface, context, .. } = gles;
        // SAFETY: the display is initialized, and both are of it.
        unsafe {
            // Whoever has another one here would wonder where it went.
            if !egl::get_current_context().is_null() {
                return failed("this thread already uses OpenGL");
            }
            if egl::make_current(display, surface, surface, context) == 0 {
                return failed(format!("eglMakeCurrent failed with {:#x}", egl::get_error()));
            }
        }
        Ok(Self { display, _on_this_thread: PhantomData })
    }
}

impl Drop for Current {
    fn drop(&mut self) {
        let none = ptr::null_mut();
        // SAFETY: the display is initialized, and this lets go of what it made current.
        unsafe { egl::make_current(self.display, none, none, none) };
    }
}

/// What the GPU needs for a band of its own.
struct Place {
    input: u32,
    output: u32,
    /// Null unless the GPU has the band.
    fence: egl::Sync,
    /// How many the band has that was last submitted.
    pixels: usize,
}

/// Where OpenGL ES develops one photo.
pub struct GlesBench {
    /// None before [`Self::compile`].
    programs: Option<Arc<Programs>>,
    /// In the order of the bindings, with those of the first place.
    tables: u32,
    scratch: u32,
    places: [Place; PLACES],
    pixels: usize,
    input: usize,
    /// Dropped before the context.
    _current: Current,
    gles: Arc<Gles>,
}

impl GlesBench {
    pub fn new(gles: Arc<Gles>, room: &Room) -> Result<Self> {
        let current = Current::on_this_thread(&gles)?;
        let first = [room.tables.len(), room.input];
        let fit = UNIFORM_WORDS.iter().zip(first).all(|(words, room)| *words <= room);
        assert!(fit, "the shaders would read past the end");
        let place = || Place { input: 0, output: 0, fence: ptr::null_mut(), pixels: 0 };
        // Whatever exists by the time something fails is freed when this is dropped.
        let mut bench = Self {
            programs: None,
            tables: 0,
            scratch: 0,
            places: [place(), place()],
            pixels: room.pixels,
            input: room.input,
            _current: current,
            gles,
        };
        let buffer = |words: usize, data: *const u32, used: u32| {
            let bytes = words * WORD;
            if words == 0 || bytes as i64 > bench.gles.most_range {
                return failed(format!("OpenGL has no buffers of {words} words"));
            }
            let mut name = 0;
            // SAFETY: the context is current, and the data is null or has so many words.
            unsafe {
                egl::gen_buffers(1, &mut name);
                egl::bind_buffer(egl::SHADER_STORAGE_BUFFER, name);
                egl::buffer_data(egl::SHADER_STORAGE_BUFFER, bytes as isize, data.cast(), used);
                check("glBufferData").inspect_err(|_| egl::delete_buffers(1, &name))?;
            }
            Ok(name)
        };
        let nothing = ptr::null();
        let tables = buffer(room.tables.len(), room.tables.as_ptr(), egl::STATIC_DRAW);
        let scratch = buffer(room.scratch, nothing, egl::DYNAMIC_COPY);
        let places = [(); PLACES].map(|()| {
            [
                buffer(room.input, nothing, egl::DYNAMIC_DRAW),
                buffer(3 * room.pixels, nothing, egl::DYNAMIC_READ),
            ]
        });
        // First all that worked, so that it is freed if anything did not.
        let mut problem = Ok(());
        let mut keep = |made: Result<u32>| {
            made.unwrap_or_else(|error| {
                problem = Err(error);
                0
            })
        };
        (bench.tables, bench.scratch) = (keep(tables), keep(scratch));
        for (place, [input, output]) in bench.places.iter_mut().zip(places) {
            (place.input, place.output) = (keep(input), keep(output));
        }
        problem.map(|()| bench)
    }

    /// Has the programs of a format ready, before anything is submitted. OpenGL that can't do that is of no use.
    pub fn compile(&mut self, format: [Program; PROGRAMS]) -> Result<()> {
        let Gles { programs, lanes, .. } = &*self.gles;
        let programs = programs.get(format, || {
            let mut programs = Programs(Vec::new());
            for program in &format {
                // SAFETY: the context is current.
                programs.0.push(unsafe { compile(program, *lanes) }?);
            }
            Ok(programs)
        })?;
        self.programs = Some(programs);
        Ok(())
    }
}

impl Bench for GlesBench {
    /// # Panics
    ///
    /// If the band is larger than there is room for.
    fn submit(&mut self, at: usize, input: &[u32], pixels: usize, work: &[Work]) -> Result<()> {
        assert!(pixels <= self.pixels && input.len() <= self.input, "no room for {pixels} pixels");
        let uniforms = [self.tables, self.places[at].input].into_iter().zip(UNIFORM_WORDS);
        let programs = &self.programs.as_ref().expect("nobody compiled the programs").0;
        let place = &mut self.places[at];
        assert!(place.fence.is_null(), "the GPU still has this place");
        let target = egl::SHADER_STORAGE_BUFFER;
        // SAFETY: the context is current on this thread, which this can't leave. The buffers have room for the
        // input and whatever the shaders write for so many pixels.
        unsafe {
            egl::bind_buffer(target, place.input);
            let bytes = size_of_val(input) as isize;
            egl::buffer_sub_data(target, 0, bytes, input.as_ptr().cast());
            for (binding, buffer) in
                (0..).zip([self.tables, place.input, place.output, self.scratch])
            {
                egl::bind_buffer_base(target, binding, buffer);
            }
            // Not all of them, as many GPUs take no more than 16 KB.
            for (binding, (buffer, words)) in (BINDINGS as u32..).zip(uniforms) {
                let bytes = (words * WORD) as isize;
                egl::bind_buffer_range(egl::UNIFORM_BUFFER, binding, buffer, 0, bytes);
            }
            for &work in work {
                let Work::Run { program, push: [x, y], groups, waits } = work else {
                    unreachable!("clouds leave nothing to clear")
                };
                if waits {
                    egl::memory_barrier(egl::SHADER_STORAGE_BARRIER_BIT);
                }
                egl::use_program(programs[program]);
                egl::uniform_2ui(0, x, y);
                egl::dispatch_compute(groups[0], groups[1], 1);
                // The screen may only get in between two of these.
                egl::flush();
            }
            egl::memory_barrier(egl::BUFFER_UPDATE_BARRIER_BIT);
            place.pixels = pixels;
            place.fence = egl::fence_sync(egl::SYNC_GPU_COMMANDS_COMPLETE, 0);
            check("developing")?;
            if place.fence.is_null() { failed("glFenceSync made no fence") } else { Ok(()) }
        }
    }

    fn wait(&mut self, at: usize, patience: Duration) -> Result<bool> {
        let place = &mut self.places[at];
        if place.fence.is_null() {
            return Ok(true);
        }
        let nanoseconds = patience.as_nanos() as u64;
        // SAFETY: the context is current, and the fence is one of it.
        let result = unsafe {
            egl::client_wait_sync(place.fence, egl::SYNC_FLUSH_COMMANDS_BIT, nanoseconds)
        };
        match result {
            egl::TIMEOUT_EXPIRED => Ok(false),
            egl::ALREADY_SIGNALED | egl::CONDITION_SATISFIED => {
                // SAFETY: as above, and nobody has it any more.
                unsafe { egl::delete_sync(place.fence) };
                place.fence = ptr::null_mut();
                Ok(true)
            }
            _ => failed("glClientWaitSync failed"),
        }
    }

    fn copy_sums(&mut self, at: usize, sums: [&mut [u32]; 3]) -> Result<()> {
        let place = &self.places[at];
        assert!(place.fence.is_null(), "the GPU still has this place");
        let pixels = sums[0].len();
        assert!(sums.iter().all(|sums| sums.len() == pixels), "the layers differ in size");
        assert_eq!(place.pixels, pixels, "the band has another size");
        let target = egl::SHADER_STORAGE_BUFFER;
        let bytes = (3 * pixels * WORD) as isize;
        // SAFETY: the context is current, and the buffer has so many words, which the GPU is done with. They
        // are only read before they are unmapped.
        unsafe {
            egl::bind_buffer(target, place.output);
            let words = egl::map_buffer_range(target, 0, bytes, egl::MAP_READ_BIT).cast::<u32>();
            if words.is_null() {
                check("glMapBufferRange")?;
                return failed("glMapBufferRange gave nothing");
            }
            let words = slice::from_raw_parts(words, 3 * pixels);
            for (sums, words) in sums.into_iter().zip(words.chunks_exact(pixels)) {
                sums.copy_from_slice(words);
            }
            if egl::unmap_buffer(target) == 0 {
                return failed("the sums were lost while they were read");
            }
            check("reading the sums")
        }
    }

    /// OpenGL keeps whatever the GPU still uses until it is done with it, so nobody ever has to wait.
    fn abandon(&mut self) {}
}

impl Drop for GlesBench {
    fn drop(&mut self) {
        // SAFETY: the context is current on this thread. OpenGL ignores names that are 0 and fences that are
        // null, and frees nothing before the GPU is done with it.
        unsafe {
            for place in &self.places {
                egl::delete_sync(place.fence);
                egl::delete_buffers(2, [place.input, place.output].as_ptr());
            }
            egl::delete_buffers(2, [self.tables, self.scratch].as_ptr());
            // Whatever went wrong is not to turn up in the next photo.
            // A context that is lost can report errors for ever.
            for _ in 0..8 {
                if egl::gl_get_error() == egl::NO_ERROR {
                    break;
                }
            }
        }
    }
}
