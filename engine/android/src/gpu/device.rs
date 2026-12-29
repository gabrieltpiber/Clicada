//! Opens the GPU and compiles the shaders of the grain. That takes long enough to do only once.

use std::ffi::{CStr, c_char};
use std::panic::resume_unwind;
use std::sync::Arc;
use std::{ptr, thread};

use clicada_engine::cache::Cache;
use clicada_engine::grain::clouds::gpu::{self as clouds, UNIFORM_WORDS};
use clicada_engine::grain::clouds::spirv::freeze;
use clicada_engine::{Error, Result};

use super::vulkan::{self as vk, Handle, Next, Tag};

/// The GPUs on which crystals were measured and found to be faster than the processor. On any other
/// they could be slower, or run for so long that the system resets it.
const MEASURED: [&CStr; 1] = [c"Adreno (TM) 740"];

/// Programs that a GPU is opened for.
#[derive(Clone, Copy, PartialEq)]
pub enum Shaders {
    /// `slab.comp` for small and for large clouds, and `scan.comp`.
    Crystals,
    /// The passes of `clouds.comp`.
    Clouds,
}

impl Shaders {
    /// Words of each uniform buffer that they take after their storage buffers. Those are the first words of
    /// the tables and of the input.
    pub fn uniform_words(self) -> &'static [usize] {
        match self {
            Self::Crystals => &[],
            Self::Clouds => &UNIFORM_WORDS,
        }
    }
}

/// SPIR-V that Gradle compiles from the shaders in `src/grain` of the engine.
macro_rules! shader {
    ($name:literal) => {
        include_bytes!(concat!(env!("CLICADA_SHADERS"), "/", $name, ".spv"))
    };
}

/// The storage buffers of the shaders.
pub const BINDINGS: usize = 4;

/// The workgroups of the clouds are as large as a GPU allows, up to this. An Adreno 740 has memory for two of
/// them at a time in each shader processor, and only 128 invocations each leave it waiting for its caches.
pub const MOST_LANES: u32 = 256;

/// Formats whose programs stay compiled, enough to go back and forth between two.
pub const FORMATS: usize = 2;

/// The SPIR-V of a pass of the clouds.
fn clouds_code(pass: clouds::Pass) -> &'static [u8] {
    match pass {
        clouds::Pass::Coarse => shader!("clouds_coarse"),
        clouds::Pass::Fine => shader!("clouds_fine"),
        clouds::Pass::Scan => shader!("clouds_scan"),
    }
}

/// The words of a shader with nothing left to set. Those of the crystals never have anything, whatever the `lanes`.
fn specialize(spirv: &[u8], lanes: u32, constants: &[u32]) -> Result<Vec<u32>> {
    // Vulkan wants whole words, which the bytes need not be aligned to.
    let (words, rest) = spirv.as_chunks::<4>();
    assert!(rest.is_empty(), "SPIR-V consists of whole words");
    let code: Vec<u32> = words.iter().map(|&word| u32::from_le_bytes(word)).collect();
    freeze(&code, &[&[lanes], constants].concat())
}

/// What the programs of clouds were compiled for. Those of crystals have nothing of the kind.
type Format = Option<[clouds::Program; clouds::PROGRAMS]>;

/// What the shaders take besides their buffers: the layer, and where in it a part of the work begins.
pub type Push = [u32; 2];

/// An error unless the call went well.
pub fn check(result: i32, what: &str) -> Result<()> {
    if result == vk::SUCCESS {
        return Ok(());
    }
    Err(Error::Accelerator(format!("{what} failed with VkResult {result}")))
}

/// What `call` puts in place of `empty`, unless it fails. A Vulkan call that fails can leave anything
/// there, even what looks like a handle, so that must never be kept or freed.
pub fn made<T>(empty: T, what: &str, call: impl FnOnce(&mut T) -> i32) -> Result<T> {
    let mut out = empty;
    let result = call(&mut out);
    check(result, what)?;
    Ok(out)
}

/// An open GPU with one queue. Whoever uses it has to destroy what they made of it first.
pub struct Gpu {
    pub shaders: Shaders,
    instance: vk::Instance,
    physical: vk::PhysicalDevice,
    pub device: vk::Device,
    pub queue: vk::Queue,
    pub family: u32,
    /// The most bytes of a buffer that a shader can reach.
    pub most_range: u64,
    /// Invocations in a workgroup of the clouds. The shaders of the crystals have a size of their own.
    lanes: u32,
    pub set_layout: vk::DescriptorSetLayout,
    pub layout: vk::PipelineLayout,
    programs: Cache<Format, Programs, FORMATS>,
}

/// Compiled shaders, in the order that work names them. The GPU they are for has to outlive them.
pub struct Programs {
    device: vk::Device,
    pub pipelines: Vec<vk::Pipeline>,
}

impl Drop for Programs {
    fn drop(&mut self) {
        for &pipeline in &self.pipelines {
            // SAFETY: the device is still there, and whoever ran these has waited for the end of it.
            unsafe { vk::destroy_pipeline(self.device, pipeline, ptr::null()) };
        }
    }
}

// SAFETY: Vulkan's handles belong to no thread. Only the queue and what is made of the device must not
// be used by two threads at once, and `super` lets only one development have them.
unsafe impl Send for Gpu {}
// SAFETY: as above.
unsafe impl Sync for Gpu {}

impl Gpu {
    /// Fails if there is no GPU for these shaders. For crystals, that is one on which they are known to be
    /// worthwhile.
    pub fn open(shaders: Shaders) -> Result<Self> {
        // Whatever is open by the time something fails is closed when this is dropped.
        let mut gpu = Self {
            shaders,
            instance: Handle::NULL,
            physical: Handle::NULL,
            device: Handle::NULL,
            queue: Handle::NULL,
            family: 0,
            most_range: 0,
            lanes: 0,
            set_layout: Handle::NULL,
            layout: Handle::NULL,
            programs: Cache::new(),
        };
        gpu.open_instance()?;
        gpu.find_device(shaders == Shaders::Crystals)?;
        // Some GPUs know no priorities. They still develop clouds, a short piece at a time.
        gpu.open_device(true).or_else(|error| match shaders {
            Shaders::Crystals => Err(error),
            Shaders::Clouds => gpu.open_device(false),
        })?;
        gpu.lay_out()?;
        if shaders == Shaders::Crystals {
            gpu.programs(None)?;
        }
        Ok(gpu)
    }

    /// The programs of clouds of a format, or those of crystals. Only one development at a time may have any.
    ///
    /// # Panics
    ///
    /// If this was opened for the others.
    pub fn programs(&self, format: Format) -> Result<Arc<Programs>> {
        let clouds = self.shaders == Shaders::Clouds;
        assert_eq!(format.is_some(), clouds, "the GPU was opened for other shaders");
        self.programs.get(format, || {
            let Some(clouds) = &format else {
                return self.compile_all(&[
                    (shader!("slab_direct"), &[]),
                    (shader!("slab_queued"), &[]),
                    (shader!("scan"), &[]),
                ]);
            };
            let code = |program: &clouds::Program| (clouds_code(program.pass), program.constants);
            let code = clouds.each_ref().map(code);
            self.compile_all(&code.each_ref().map(|(code, constants)| (*code, &constants[..])))
        })
    }

    /// Compiles SPIR-V with its constants, all at once as each takes about 50 ms on a Galaxy S23.
    fn compile_all(&self, code: &[(&[u8], &[u32])]) -> Result<Programs> {
        let compiled: Vec<_> = thread::scope(|scope| {
            let start = |&(spirv, constants)| {
                let compile = move || self.compile(spirv, constants);
                // If the system can't start a thread, this one does it.
                thread::Builder::new().spawn_scoped(scope, compile).map_err(|_| compile())
            };
            let started: Vec<_> = code.iter().map(start).collect();
            // Android 17 leaks memory for each thread that nobody joins.
            let join =
                |it: thread::ScopedJoinHandle<_>| it.join().unwrap_or_else(|it| resume_unwind(it));
            started.into_iter().map(|it| it.map_or_else(|done| done, join)).collect()
        });
        // Those that worked are destroyed again if any did not.
        let mut programs = Programs { device: self.device, pipelines: Vec::new() };
        let mut problem = Ok(());
        for pipeline in compiled {
            match pipeline {
                Ok(pipeline) => programs.pipelines.push(pipeline),
                Err(error) => problem = Err(error),
            }
        }
        problem.map(|()| programs)
    }

    fn open_instance(&mut self) -> Result<()> {
        let application = vk::ApplicationInfo {
            tag: Tag::IT,
            next: Next::NONE,
            application_name: ptr::null(),
            application_version: 0,
            engine_name: ptr::null(),
            engine_version: 0,
            api_version: vk::API_VERSION_1_1,
        };
        let info = vk::InstanceCreateInfo {
            tag: Tag::IT,
            next: Next::NONE,
            flags: 0,
            application: &application,
            layer_count: 0,
            layers: ptr::null(),
            extension_count: 0,
            extensions: ptr::null(),
        };
        // SAFETY: the structures are complete and outlive the call.
        self.instance = made(Handle::NULL, "vkCreateInstance", |out| unsafe {
            vk::create_instance(&info, ptr::null(), out)
        })?;
        Ok(())
    }

    fn find_device(&mut self, only_measured: bool) -> Result<()> {
        // A phone has one, and none has more than this.
        let mut devices = [Handle::NULL; 4];
        let mut count = devices.len() as u32;
        // SAFETY: there is room for as many devices as `count` says.
        let result = unsafe {
            vk::enumerate_physical_devices(self.instance, &mut count, devices.as_mut_ptr())
        };
        if result != vk::INCOMPLETE {
            check(result, "vkEnumeratePhysicalDevices")?;
        }
        for &device in &devices[..count as usize] {
            // SAFETY: all fields are numbers, for which zero will do. The device was just listed.
            let properties = unsafe {
                let mut properties: vk::PhysicalDeviceProperties = std::mem::zeroed();
                vk::get_physical_device_properties(device, &mut properties);
                properties
            };
            // SAFETY: Vulkan ends the name with a zero.
            let name = unsafe { CStr::from_ptr(properties.name.as_ptr().cast::<c_char>()) };
            let known = !only_measured || MEASURED.contains(&name);
            if properties.api_version < vk::API_VERSION_1_1 || !known {
                continue;
            }
            let mut families = [vk::QueueFamilyProperties::default(); 8];
            let mut count = families.len() as u32;
            // SAFETY: there is room for as many families as `count` says.
            unsafe { vk::get_queue_family_properties(device, &mut count, families.as_mut_ptr()) };
            let mut families = families[..count as usize].iter();
            if let Some(family) = families.position(|it| it.flags & vk::QUEUE_COMPUTE != 0) {
                self.physical = device;
                self.family = family as u32;
                self.most_range = u64::from(properties.most_storage_range);
                let lanes = properties.most_invocations.min(properties.most_local_size[0]);
                self.lanes = lanes.min(MOST_LANES);
                return Ok(());
            }
        }
        Err(Error::Accelerator("no GPU that is known to do".into()))
    }

    /// Has the GPU see to everything else first, if it `yields`.
    fn open_device(&mut self, yields: bool) -> Result<()> {
        // A band takes far longer than a frame, so the screen and the camera go first.
        let last = vk::DeviceQueueGlobalPriorityCreateInfo {
            tag: Tag::IT,
            next: Next::NONE,
            priority: vk::GLOBAL_PRIORITY_LOW,
        };
        let queue = vk::DeviceQueueCreateInfo {
            tag: Tag::IT,
            next: if yields { Next::one(&last) } else { Next::NONE },
            flags: 0,
            family: self.family,
            count: 1,
            priorities: &1.0,
        };
        // Where an extension is missing, there is no device.
        let extensions = [vk::GLOBAL_PRIORITY.as_ptr()];
        let info = vk::DeviceCreateInfo {
            tag: Tag::IT,
            next: Next::NONE,
            flags: 0,
            queue_count: 1,
            queues: &queue,
            layer_count: 0,
            layers: ptr::null(),
            extension_count: if yields { extensions.len() as u32 } else { 0 },
            extensions: extensions.as_ptr(),
            features: ptr::null(),
        };
        // SAFETY: the structures are complete and outlive the call.
        self.device = made(Handle::NULL, "vkCreateDevice", |out| unsafe {
            vk::create_device(self.physical, &info, ptr::null(), out)
        })?;
        // SAFETY: the device has the one queue that was asked for.
        unsafe { vk::get_device_queue(self.device, self.family, 0, &mut self.queue) };
        Ok(())
    }

    /// Lays out the buffers and [`Push`], the same for all shaders.
    fn lay_out(&mut self) -> Result<()> {
        let kinds = [vk::DESCRIPTOR_TYPE_STORAGE_BUFFER; BINDINGS]
            .into_iter()
            .chain(self.shaders.uniform_words().iter().map(|_| vk::DESCRIPTOR_TYPE_UNIFORM_BUFFER));
        let bindings: Vec<_> = (0..)
            .zip(kinds)
            .map(|(binding, kind)| vk::DescriptorSetLayoutBinding {
                binding,
                kind,
                count: 1,
                stages: vk::SHADER_STAGE_COMPUTE,
                samplers: ptr::null(),
            })
            .collect();
        let info = vk::DescriptorSetLayoutCreateInfo {
            tag: Tag::IT,
            next: Next::NONE,
            flags: 0,
            binding_count: bindings.len() as u32,
            bindings: bindings.as_ptr(),
        };
        // SAFETY: the structures are complete and outlive the call.
        self.set_layout = made(Handle::NULL, "vkCreateDescriptorSetLayout", |out| unsafe {
            vk::create_descriptor_set_layout(self.device, &info, ptr::null(), out)
        })?;

        let push = vk::PushConstantRange {
            stages: vk::SHADER_STAGE_COMPUTE,
            offset: 0,
            size: size_of::<Push>() as u32,
        };
        let info = vk::PipelineLayoutCreateInfo {
            tag: Tag::IT,
            next: Next::NONE,
            flags: 0,
            set_layout_count: 1,
            set_layouts: &self.set_layout,
            range_count: 1,
            ranges: &push,
        };
        // SAFETY: as above.
        self.layout = made(Handle::NULL, "vkCreatePipelineLayout", |out| unsafe {
            vk::create_pipeline_layout(self.device, &info, ptr::null(), out)
        })?;
        Ok(())
    }

    fn compile(&self, spirv: &[u8], constants: &[u32]) -> Result<vk::Pipeline> {
        let code = specialize(spirv, self.lanes, constants)?;
        let info = vk::ShaderModuleCreateInfo {
            tag: Tag::IT,
            next: Next::NONE,
            flags: 0,
            bytes: size_of_val(&code[..]),
            code: code.as_ptr(),
        };
        // SAFETY: the code is whole SPIR-V and outlives the call.
        let module = made(Handle::NULL, "vkCreateShaderModule", |out| unsafe {
            vk::create_shader_module(self.device, &info, ptr::null(), out)
        })?;

        let info = vk::ComputePipelineCreateInfo {
            tag: Tag::IT,
            next: Next::NONE,
            flags: 0,
            stage: vk::PipelineShaderStageCreateInfo {
                tag: Tag::IT,
                next: Next::NONE,
                flags: 0,
                stage: vk::SHADER_STAGE_COMPUTE,
                module,
                name: c"main".as_ptr(),
                specialization: ptr::null(),
            },
            layout: self.layout,
            base: Handle::NULL,
            base_index: 0,
        };
        // SAFETY: the structures are complete and outlive the call, and the module fits the layout.
        let pipeline = made(Handle::NULL, "vkCreateComputePipelines", |out| unsafe {
            vk::create_compute_pipelines(self.device, Handle::NULL, 1, &info, ptr::null(), out)
        });
        // SAFETY: the module exists, and nothing needs it once the pipeline was made or not.
        unsafe { vk::destroy_shader_module(self.device, module, ptr::null()) };
        pipeline
    }

    /// Of the kinds of memory in `types` with every flag of `need`, the one that `worth` gives the most.
    pub fn memory_type(&self, types: u32, need: u32, worth: impl Fn(u32) -> u32) -> Option<u32> {
        // SAFETY: all fields are numbers, for which zero will do. The device is one that was listed.
        let memory = unsafe {
            let mut memory: vk::PhysicalDeviceMemoryProperties = std::mem::zeroed();
            vk::get_memory_properties(self.physical, &mut memory);
            memory
        };
        let kinds = (0..memory.type_count).zip(&memory.types);
        let fits = kinds.filter(|(at, kind)| types >> at & 1 != 0 && kind.flags & need == need);
        // Vulkan lists the faster of two kinds with the same flags first. That one comes last here, and
        // `max_by_key` takes the last of several that are worth the same.
        let fits: Vec<_> = fits.map(|(at, kind)| (worth(kind.flags), at)).collect();
        fits.into_iter().rev().max_by_key(|&(worth, _)| worth).map(|(_, at)| at)
    }
}

impl Drop for Gpu {
    fn drop(&mut self) {
        // Programs have to go before the device.
        self.programs = Cache::new();
        // SAFETY: nothing else made of the device is left, and it has no work. Vulkan ignores handles that
        // are null, but only of a device or an instance that isn't.
        unsafe {
            if self.device.is_open() {
                vk::destroy_pipeline_layout(self.device, self.layout, ptr::null());
                vk::destroy_descriptor_set_layout(self.device, self.set_layout, ptr::null());
                vk::destroy_device(self.device, ptr::null());
            }
            if self.instance.is_open() {
                vk::destroy_instance(self.instance, ptr::null());
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use clicada_engine::grain::clouds::Clouds;
    use clicada_engine::grain::{HALF_FRAME_COARSENESS, MEDIUM_COARSENESS, SUPER16_COARSENESS};
    use clicada_engine::stock::N500T;

    /// Instructions of SPIR-V that a driver would still have to specialize: `OpSpecConstantTrue` to
    /// `OpSpecConstantOp`, and `OpDecorate` with a `SpecId`.
    fn left_to_set(code: &[u32]) -> usize {
        let (mut rest, mut left) = (&code[5..], 0);
        while let Some(first) = rest.first() {
            let (instruction, after) = rest.split_at((first >> 16) as usize);
            left += usize::from(match first & 0xFFFF {
                48..=52 => true,
                71 => instruction[2] == 1,
                _ => false,
            });
            rest = after;
        }
        left
    }

    /// With the shaders that the app has, as their compiler decides what depends on a constant and how.
    #[test]
    fn leaves_nothing_to_set_in_the_shaders_of_any_format() {
        // The last ones are of a film whose grain has grown, on a body for each gauge.
        let gauges = [1.0, SUPER16_COARSENESS, HALF_FRAME_COARSENESS, MEDIUM_COARSENESS];
        for by in gauges.into_iter().chain(gauges.map(|by| 1.5 * by)) {
            for side in [1000, 4064, 8192] {
                let clouds = Clouds::new(&N500T, by, 1, side, side).unwrap();
                for program in clouds.programs() {
                    let spirv = clouds_code(program.pass);
                    let whole = spirv.as_chunks().0.iter().map(|&it| u32::from_le_bytes(it));
                    assert!(left_to_set(&whole.collect::<Vec<_>>()) > 0, "{program:?}");
                    for lanes in [128, MOST_LANES] {
                        let code = specialize(spirv, lanes, &program.constants).unwrap();
                        assert_eq!(left_to_set(&code), 0, "{program:?} at {by}");
                    }
                    assert!(specialize(spirv, MOST_LANES, &[]).is_err(), "{program:?}");
                }
            }
        }
    }

    /// They go through the same door, which has to leave them as they are.
    #[test]
    fn crystals_have_nothing_to_set() {
        let all: [&[u8]; 3] = [shader!("slab_direct"), shader!("slab_queued"), shader!("scan")];
        for spirv in all {
            let code = specialize(spirv, MOST_LANES, &[]).unwrap();
            let bytes: Vec<u8> = code.iter().flat_map(|word| word.to_le_bytes()).collect();
            assert!(bytes == spirv);
        }
    }

    /// Such as `vkCreateBuffer` when it runs out of memory after writing to its output.
    #[test]
    fn hides_what_a_failed_call_leaves_behind() {
        let call = |result| {
            move |out: &mut u64| {
                *out = 0xDEAD;
                result
            }
        };
        for failure in [-1, vk::DEVICE_LOST, vk::INCOMPLETE] {
            let failed = made(0, "vkCreateBuffer", call(failure));
            assert!(matches!(failed, Err(Error::Accelerator(_))), "{failure}");
        }
        assert_eq!(made(0, "vkCreateBuffer", call(vk::SUCCESS)).unwrap(), 0xDEAD);
    }
}
