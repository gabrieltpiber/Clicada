//! Opens the GPU and compiles the shaders of the grain. That takes long enough to do only once.

use std::ffi::{CStr, c_char};
use std::ptr;

use clicada_engine::grain::gpu::Stamping;
use clicada_engine::{Error, Result};

use super::vulkan::{self as vk, Handle, Next, Tag};

/// The GPUs on which the grain was measured and found to be faster than the processor. On any other
/// it could be slower, or run for so long that the system resets it.
const MEASURED: [&CStr; 1] = [c"Adreno (TM) 740"];

/// SPIR-V that Gradle compiles from `src/grain/slab.comp` and `src/grain/scan.comp` of the engine.
macro_rules! shader {
    ($name:literal) => {
        include_bytes!(concat!(env!("CLICADA_SHADERS"), "/", $name, ".spv"))
    };
}

/// The storage buffers of the shaders.
pub const BINDINGS: usize = 4;

/// What `slab.comp` takes besides its buffers. `scan.comp` only reads the layer.
#[repr(C)]
pub struct Push {
    pub layer: u32,
    pub first_slab: u32,
}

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
    instance: vk::Instance,
    physical: vk::PhysicalDevice,
    pub device: vk::Device,
    pub queue: vk::Queue,
    pub family: u32,
    /// The most bytes of a buffer that a shader can reach.
    pub most_range: u64,
    pub set_layout: vk::DescriptorSetLayout,
    pub layout: vk::PipelineLayout,
    direct: vk::Pipeline,
    queued: vk::Pipeline,
    pub scan: vk::Pipeline,
}

// SAFETY: Vulkan's handles belong to no thread. Only the queue and what is made of the device must not
// be used by two threads at once, and `super` lets only one development have them.
unsafe impl Send for Gpu {}
// SAFETY: as above.
unsafe impl Sync for Gpu {}

impl Gpu {
    /// Fails if there is no GPU on which this is known to be worthwhile.
    pub fn open() -> Result<Self> {
        // Whatever is open by the time something fails is closed when this is dropped.
        let mut gpu = Self {
            instance: Handle::NULL,
            physical: Handle::NULL,
            device: Handle::NULL,
            queue: Handle::NULL,
            family: 0,
            most_range: 0,
            set_layout: Handle::NULL,
            layout: Handle::NULL,
            direct: Handle::NULL,
            queued: Handle::NULL,
            scan: Handle::NULL,
        };
        gpu.open_instance()?;
        gpu.find_device()?;
        gpu.open_device()?;
        gpu.lay_out()?;
        gpu.direct = gpu.compile(shader!("slab_direct"))?;
        gpu.queued = gpu.compile(shader!("slab_queued"))?;
        gpu.scan = gpu.compile(shader!("scan"))?;
        Ok(gpu)
    }

    /// The pipeline of `slab.comp`.
    pub fn slab(&self, stamping: Stamping) -> vk::Pipeline {
        match stamping {
            Stamping::Direct => self.direct,
            Stamping::Queued => self.queued,
        }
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

    fn find_device(&mut self) -> Result<()> {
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
            if properties.api_version < vk::API_VERSION_1_1 || !MEASURED.contains(&name) {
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
                return Ok(());
            }
        }
        Err(Error::Accelerator("no GPU on which the grain was measured".into()))
    }

    fn open_device(&mut self) -> Result<()> {
        // A band takes far longer than a frame, so the screen and the camera go first.
        let last = vk::DeviceQueueGlobalPriorityCreateInfo {
            tag: Tag::IT,
            next: Next::NONE,
            priority: vk::GLOBAL_PRIORITY_LOW,
        };
        let queue = vk::DeviceQueueCreateInfo {
            tag: Tag::IT,
            next: Next::one(&last),
            flags: 0,
            family: self.family,
            count: 1,
            priorities: &1.0,
        };
        // Without this extension, there is no device.
        let extensions = [vk::GLOBAL_PRIORITY.as_ptr()];
        let info = vk::DeviceCreateInfo {
            tag: Tag::IT,
            next: Next::NONE,
            flags: 0,
            queue_count: 1,
            queues: &queue,
            layer_count: 0,
            layers: ptr::null(),
            extension_count: extensions.len() as u32,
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
        let bindings: [_; BINDINGS] =
            std::array::from_fn(|binding| vk::DescriptorSetLayoutBinding {
                binding: binding as u32,
                kind: vk::DESCRIPTOR_TYPE_STORAGE_BUFFER,
                count: 1,
                stages: vk::SHADER_STAGE_COMPUTE,
                samplers: ptr::null(),
            });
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

    fn compile(&self, spirv: &[u8]) -> Result<vk::Pipeline> {
        // Vulkan wants whole words, which the bytes need not be aligned to.
        let (words, rest) = spirv.as_chunks::<4>();
        assert!(rest.is_empty(), "SPIR-V consists of whole words");
        let code: Vec<u32> = words.iter().map(|&word| u32::from_le_bytes(word)).collect();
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
        // SAFETY: the structure is complete, and the module fits the layout.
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
        // SAFETY: nothing made of the device is left, and it has no work. Vulkan ignores handles that
        // are null, but only of a device or an instance that isn't.
        unsafe {
            if self.device.is_open() {
                for pipeline in [self.direct, self.queued, self.scan] {
                    vk::destroy_pipeline(self.device, pipeline, ptr::null());
                }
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
