//! The parts of `egl.h` and of `gl31.h` that the grain needs. Android has had both since version 5. The
//! functions have the headers' names in Rust's spelling.

use std::ffi::{c_char, c_void};

pub type Display = *mut c_void;
pub type Config = *mut c_void;
pub type Context = *mut c_void;
pub type Surface = *mut c_void;

pub const EXTENSIONS: i32 = 0x3055;
pub const NONE: i32 = 0x3038;
pub const SURFACE_TYPE: i32 = 0x3033;
pub const PBUFFER_BIT: i32 = 1;
pub const RENDERABLE_TYPE: i32 = 0x3040;
pub const OPENGL_ES3_BIT: i32 = 0x40;
pub const OPENGL_ES_API: u32 = 0x30A0;
pub const CONTEXT_MAJOR_VERSION: i32 = 0x3098;
pub const CONTEXT_MINOR_VERSION: i32 = 0x30FB;
pub const WIDTH: i32 = 0x3057;
pub const HEIGHT: i32 = 0x3056;
/// Of `EGL_IMG_context_priority`.
pub const CONTEXT_PRIORITY_LEVEL: i32 = 0x3100;
pub const CONTEXT_PRIORITY_LOW: i32 = 0x3103;

#[link(name = "EGL")]
unsafe extern "system" {
    #[link_name = "eglGetDisplay"]
    pub fn get_display(native: *mut c_void) -> Display;
    #[link_name = "eglInitialize"]
    pub fn initialize(display: Display, major: *mut i32, minor: *mut i32) -> u32;
    #[link_name = "eglQueryString"]
    pub fn query_string(display: Display, name: i32) -> *const c_char;
    #[link_name = "eglBindAPI"]
    pub fn bind_api(api: u32) -> u32;
    #[link_name = "eglChooseConfig"]
    pub fn choose_config(
        display: Display,
        attributes: *const i32,
        out: *mut Config,
        room: i32,
        count: *mut i32,
    ) -> u32;
    #[link_name = "eglCreateContext"]
    pub fn create_context(
        display: Display,
        config: Config,
        shared: Context,
        attributes: *const i32,
    ) -> Context;
    #[link_name = "eglDestroyContext"]
    pub fn destroy_context(display: Display, context: Context) -> u32;
    #[link_name = "eglCreatePbufferSurface"]
    pub fn create_pbuffer_surface(
        display: Display,
        config: Config,
        attributes: *const i32,
    ) -> Surface;
    #[link_name = "eglDestroySurface"]
    pub fn destroy_surface(display: Display, surface: Surface) -> u32;
    #[link_name = "eglGetCurrentContext"]
    pub fn get_current_context() -> Context;
    #[link_name = "eglMakeCurrent"]
    pub fn make_current(display: Display, draw: Surface, read: Surface, context: Context) -> u32;
    #[link_name = "eglGetError"]
    pub fn get_error() -> i32;
}

pub type Sync = *mut c_void;

pub const NO_ERROR: u32 = 0;
pub const TRUE: i32 = 1;

pub const COMPUTE_SHADER: u32 = 0x91B9;
pub const COMPILE_STATUS: u32 = 0x8B81;
pub const LINK_STATUS: u32 = 0x8B82;

pub const UNIFORM_BUFFER: u32 = 0x8A11;
pub const SHADER_STORAGE_BUFFER: u32 = 0x90D2;
pub const MAX_SHADER_STORAGE_BLOCK_SIZE: u32 = 0x90DE;
pub const MAX_COMPUTE_WORK_GROUP_INVOCATIONS: u32 = 0x90EB;
pub const MAX_COMPUTE_WORK_GROUP_SIZE: u32 = 0x91BF;
pub const STATIC_DRAW: u32 = 0x88E4;
pub const DYNAMIC_DRAW: u32 = 0x88E8;
pub const DYNAMIC_READ: u32 = 0x88E9;
pub const DYNAMIC_COPY: u32 = 0x88EA;
pub const MAP_READ_BIT: u32 = 1;

pub const SHADER_STORAGE_BARRIER_BIT: u32 = 0x2000;
pub const BUFFER_UPDATE_BARRIER_BIT: u32 = 0x200;

pub const SYNC_GPU_COMMANDS_COMPLETE: u32 = 0x9117;
pub const SYNC_FLUSH_COMMANDS_BIT: u32 = 1;
pub const ALREADY_SIGNALED: u32 = 0x911A;
pub const TIMEOUT_EXPIRED: u32 = 0x911B;
pub const CONDITION_SATISFIED: u32 = 0x911C;

#[link(name = "GLESv3")]
unsafe extern "system" {
    #[link_name = "glGetError"]
    pub fn gl_get_error() -> u32;
    #[link_name = "glGetInteger64v"]
    pub fn get_integer64(name: u32, out: *mut i64);
    #[link_name = "glGetInteger64i_v"]
    pub fn get_integer64_at(name: u32, index: u32, out: *mut i64);
    #[link_name = "glCreateShader"]
    pub fn create_shader(kind: u32) -> u32;
    #[link_name = "glShaderSource"]
    pub fn shader_source(shader: u32, count: i32, parts: *const *const c_char, lengths: *const i32);
    #[link_name = "glCompileShader"]
    pub fn compile_shader(shader: u32);
    #[link_name = "glGetShaderiv"]
    pub fn get_shader(shader: u32, name: u32, out: *mut i32);
    #[link_name = "glGetShaderInfoLog"]
    pub fn get_shader_info_log(shader: u32, room: i32, length: *mut i32, out: *mut c_char);
    #[link_name = "glDeleteShader"]
    pub fn delete_shader(shader: u32);
    #[link_name = "glCreateProgram"]
    pub fn create_program() -> u32;
    #[link_name = "glAttachShader"]
    pub fn attach_shader(program: u32, shader: u32);
    #[link_name = "glLinkProgram"]
    pub fn link_program(program: u32);
    #[link_name = "glGetProgramiv"]
    pub fn get_program(program: u32, name: u32, out: *mut i32);
    #[link_name = "glDeleteProgram"]
    pub fn delete_program(program: u32);
    #[link_name = "glUseProgram"]
    pub fn use_program(program: u32);
    #[link_name = "glUniform2ui"]
    pub fn uniform_2ui(location: i32, x: u32, y: u32);
    #[link_name = "glGenBuffers"]
    pub fn gen_buffers(count: i32, out: *mut u32);
    #[link_name = "glDeleteBuffers"]
    pub fn delete_buffers(count: i32, buffers: *const u32);
    #[link_name = "glBindBuffer"]
    pub fn bind_buffer(target: u32, buffer: u32);
    #[link_name = "glBindBufferBase"]
    pub fn bind_buffer_base(target: u32, index: u32, buffer: u32);
    #[link_name = "glBindBufferRange"]
    pub fn bind_buffer_range(target: u32, index: u32, buffer: u32, offset: isize, bytes: isize);
    #[link_name = "glBufferData"]
    pub fn buffer_data(target: u32, bytes: isize, data: *const c_void, used: u32);
    #[link_name = "glBufferSubData"]
    pub fn buffer_sub_data(target: u32, offset: isize, bytes: isize, data: *const c_void);
    #[link_name = "glMapBufferRange"]
    pub fn map_buffer_range(target: u32, offset: isize, bytes: isize, access: u32) -> *mut c_void;
    #[link_name = "glUnmapBuffer"]
    pub fn unmap_buffer(target: u32) -> u8;
    #[link_name = "glDispatchCompute"]
    pub fn dispatch_compute(x: u32, y: u32, z: u32);
    #[link_name = "glMemoryBarrier"]
    pub fn memory_barrier(barriers: u32);
    #[link_name = "glFenceSync"]
    pub fn fence_sync(condition: u32, flags: u32) -> Sync;
    #[link_name = "glClientWaitSync"]
    pub fn client_wait_sync(sync: Sync, flags: u32, nanoseconds: u64) -> u32;
    #[link_name = "glDeleteSync"]
    pub fn delete_sync(sync: Sync);
    #[link_name = "glFlush"]
    pub fn flush();
}
