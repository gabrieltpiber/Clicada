//! The part of `vulkan_core.h` that the grain needs. Android has had the library since version 7.
//!
//! `layouts` holds the structures to the sizes in the NDK's header. Functions have the header's names in
//! Rust's spelling, and structures lose their prefix.

use std::ffi::{CStr, c_char, c_void};
use std::marker::PhantomData;
use std::ptr;

/// A handle to an object of type `T`. Those of 64 bits stay 64 bits, as this only builds for such phones.
#[repr(transparent)]
pub struct Handle<T>(u64, PhantomData<T>);

impl<T> Handle<T> {
    pub const NULL: Self = Self(0, PhantomData);

    pub fn is_open(self) -> bool {
        self.0 != 0
    }
}

impl<T> Clone for Handle<T> {
    fn clone(&self) -> Self {
        *self
    }
}

impl<T> Copy for Handle<T> {}

macro_rules! handles {
    ($($name:ident = $object:ident),+ $(,)?) => {
        $(
            pub enum $object {}
            pub type $name = Handle<$object>;
        )+
    };
}

handles! {
    Instance = InstanceObject,
    PhysicalDevice = PhysicalDeviceObject,
    Device = DeviceObject,
    Queue = QueueObject,
    CommandBuffer = CommandBufferObject,
    Buffer = BufferObject,
    DeviceMemory = DeviceMemoryObject,
    ShaderModule = ShaderModuleObject,
    DescriptorSetLayout = DescriptorSetLayoutObject,
    DescriptorPool = DescriptorPoolObject,
    DescriptorSet = DescriptorSetObject,
    PipelineLayout = PipelineLayoutObject,
    Pipeline = PipelineObject,
    CommandPool = CommandPoolObject,
    Fence = FenceObject,
}

pub const SUCCESS: i32 = 0;
pub const TIMEOUT: i32 = 2;
pub const INCOMPLETE: i32 = 5;
pub const DEVICE_LOST: i32 = -4;

pub const API_VERSION_1_1: u32 = 1 << 22 | 1 << 12;
pub const WHOLE_SIZE: u64 = u64::MAX;

pub const QUEUE_COMPUTE: u32 = 2;

pub const MEMORY_DEVICE_LOCAL: u32 = 1;
pub const MEMORY_HOST_VISIBLE: u32 = 2;
pub const MEMORY_HOST_COHERENT: u32 = 4;
pub const MEMORY_HOST_CACHED: u32 = 8;

pub const BUFFER_USAGE_TRANSFER_DST: u32 = 2;
pub const BUFFER_USAGE_UNIFORM: u32 = 0x10;
pub const BUFFER_USAGE_STORAGE: u32 = 0x20;

pub const STAGE_COMPUTE_SHADER: u32 = 0x800;
pub const STAGE_TRANSFER: u32 = 0x1000;
pub const STAGE_HOST: u32 = 0x4000;

pub const ACCESS_SHADER_READ: u32 = 0x20;
pub const ACCESS_SHADER_WRITE: u32 = 0x40;
pub const ACCESS_TRANSFER_WRITE: u32 = 0x1000;
pub const ACCESS_HOST_READ: u32 = 0x2000;

pub const SHADER_STAGE_COMPUTE: u32 = 0x20;
pub const DESCRIPTOR_TYPE_UNIFORM_BUFFER: i32 = 6;
pub const DESCRIPTOR_TYPE_STORAGE_BUFFER: i32 = 7;
pub const PIPELINE_BIND_POINT_COMPUTE: i32 = 1;
pub const COMMAND_POOL_RESET_COMMAND_BUFFER: u32 = 2;
pub const COMMAND_BUFFER_ONE_TIME_SUBMIT: u32 = 1;

pub const GLOBAL_PRIORITY: &CStr = c"VK_EXT_global_priority";
pub const GLOBAL_PRIORITY_LOW: i32 = 128;

/// A structure that starts with its type and a pointer to one that extends it. The remaining fields come
/// from the caller.
macro_rules! tagged {
    ($($(#[$note:meta])* $name:ident = $tag:literal { $($field:ident: $type:ty),+ $(,)? })+) => {
        $(
            $(#[$note])*
            #[repr(C)]
            pub struct $name {
                pub tag: Tag<$tag>,
                pub next: Next,
                $(pub $field: $type),+
            }
        )+
    };
}

/// The number that says which structure this is. It has only one value, so nobody can mix them up.
#[repr(transparent)]
pub struct Tag<const TAG: i32>(i32);

impl<const TAG: i32> Tag<TAG> {
    pub const IT: Self = Self(TAG);
}

/// Another structure that extends this one, if any.
#[repr(transparent)]
pub struct Next(*const c_void);

impl Next {
    pub const NONE: Self = Self(ptr::null());

    /// It has to outlive the structure that this is for.
    pub fn one(it: &DeviceQueueGlobalPriorityCreateInfo) -> Self {
        Self(ptr::from_ref(it).cast())
    }
}

tagged! {
    ApplicationInfo = 0 {
        application_name: *const c_char,
        application_version: u32,
        engine_name: *const c_char,
        engine_version: u32,
        api_version: u32,
    }
    InstanceCreateInfo = 1 {
        flags: u32,
        application: *const ApplicationInfo,
        layer_count: u32,
        layers: *const *const c_char,
        extension_count: u32,
        extensions: *const *const c_char,
    }
    DeviceQueueCreateInfo = 2 {
        flags: u32,
        family: u32,
        count: u32,
        priorities: *const f32,
    }
    DeviceQueueGlobalPriorityCreateInfo = 1_000_174_000 {
        priority: i32,
    }
    DeviceCreateInfo = 3 {
        flags: u32,
        queue_count: u32,
        queues: *const DeviceQueueCreateInfo,
        layer_count: u32,
        layers: *const *const c_char,
        extension_count: u32,
        extensions: *const *const c_char,
        features: *const c_void,
    }
    SubmitInfo = 4 {
        wait_count: u32,
        waits: *const c_void,
        wait_stages: *const u32,
        command_buffer_count: u32,
        command_buffers: *const CommandBuffer,
        signal_count: u32,
        signals: *const c_void,
    }
    MemoryAllocateInfo = 5 {
        size: u64,
        memory_type: u32,
    }
    FenceCreateInfo = 8 {
        flags: u32,
    }
    BufferCreateInfo = 12 {
        flags: u32,
        size: u64,
        usage: u32,
        sharing: i32,
        family_count: u32,
        families: *const u32,
    }
    ShaderModuleCreateInfo = 16 {
        flags: u32,
        bytes: usize,
        code: *const u32,
    }
    PipelineShaderStageCreateInfo = 18 {
        flags: u32,
        stage: u32,
        module: ShaderModule,
        name: *const c_char,
        specialization: *const c_void,
    }
    ComputePipelineCreateInfo = 29 {
        flags: u32,
        stage: PipelineShaderStageCreateInfo,
        layout: PipelineLayout,
        base: Pipeline,
        base_index: i32,
    }
    PipelineLayoutCreateInfo = 30 {
        flags: u32,
        set_layout_count: u32,
        set_layouts: *const DescriptorSetLayout,
        range_count: u32,
        ranges: *const PushConstantRange,
    }
    DescriptorSetLayoutCreateInfo = 32 {
        flags: u32,
        binding_count: u32,
        bindings: *const DescriptorSetLayoutBinding,
    }
    DescriptorPoolCreateInfo = 33 {
        flags: u32,
        most_sets: u32,
        size_count: u32,
        sizes: *const DescriptorPoolSize,
    }
    DescriptorSetAllocateInfo = 34 {
        pool: DescriptorPool,
        count: u32,
        layouts: *const DescriptorSetLayout,
    }
    WriteDescriptorSet = 35 {
        set: DescriptorSet,
        binding: u32,
        first: u32,
        count: u32,
        kind: i32,
        images: *const c_void,
        buffers: *const DescriptorBufferInfo,
        texels: *const c_void,
    }
    CommandPoolCreateInfo = 39 {
        flags: u32,
        family: u32,
    }
    CommandBufferAllocateInfo = 40 {
        pool: CommandPool,
        level: i32,
        count: u32,
    }
    CommandBufferBeginInfo = 42 {
        flags: u32,
        inheritance: *const c_void,
    }
    MemoryBarrier = 46 {
        from: u32,
        to: u32,
    }
}

#[repr(C)]
pub struct PushConstantRange {
    pub stages: u32,
    pub offset: u32,
    pub size: u32,
}

#[repr(C)]
pub struct DescriptorSetLayoutBinding {
    pub binding: u32,
    pub kind: i32,
    pub count: u32,
    pub stages: u32,
    pub samplers: *const c_void,
}

#[repr(C)]
pub struct DescriptorPoolSize {
    pub kind: i32,
    pub count: u32,
}

#[repr(C)]
pub struct DescriptorBufferInfo {
    pub buffer: Buffer,
    pub offset: u64,
    pub range: u64,
}

/// `VkPhysicalDeviceProperties`, of whose limits only the ones that matter have a name.
#[repr(C, align(8))]
pub struct PhysicalDeviceProperties {
    pub api_version: u32,
    pub driver_version: u32,
    pub vendor: u32,
    pub device: u32,
    pub kind: i32,
    pub name: [c_char; 256],
    cache_id: [u8; 16],
    _aligned: u32,
    _limits_before: [u32; 7],
    pub most_storage_range: u32,
    _limits_between: [u32; 50],
    /// Of a workgroup, in all and along each axis.
    pub most_invocations: u32,
    pub most_local_size: [u32; 3],
    _limits_after: [u32; 70],
}

#[repr(C)]
#[derive(Clone, Copy, Default)]
pub struct QueueFamilyProperties {
    pub flags: u32,
    pub count: u32,
    pub timestamp_bits: u32,
    pub granularity: [u32; 3],
}

#[repr(C)]
#[derive(Clone, Copy)]
pub struct MemoryType {
    pub flags: u32,
    pub heap: u32,
}

#[repr(C)]
pub struct PhysicalDeviceMemoryProperties {
    pub type_count: u32,
    pub types: [MemoryType; 32],
    pub heap_count: u32,
    heaps: [[u64; 2]; 16],
}

#[repr(C)]
#[derive(Default)]
pub struct MemoryRequirements {
    pub size: u64,
    pub alignment: u64,
    pub types: u32,
}

/// Sizes, and the offsets of the fields that padding or a missing one would move, from the NDK's
/// `vulkan_core.h` for 64-bit processors.
mod layouts {
    use super::*;
    use std::mem::offset_of;

    const _: () = {
        assert!(size_of::<ApplicationInfo>() == 48);
        assert!(size_of::<InstanceCreateInfo>() == 64);
        assert!(size_of::<DeviceQueueCreateInfo>() == 40);
        assert!(size_of::<DeviceQueueGlobalPriorityCreateInfo>() == 24);
        assert!(size_of::<DeviceCreateInfo>() == 72);
        assert!(size_of::<SubmitInfo>() == 72);
        assert!(size_of::<MemoryAllocateInfo>() == 32);
        assert!(size_of::<FenceCreateInfo>() == 24);
        assert!(size_of::<BufferCreateInfo>() == 56);
        assert!(size_of::<ShaderModuleCreateInfo>() == 40);
        assert!(size_of::<PipelineShaderStageCreateInfo>() == 48);
        assert!(size_of::<ComputePipelineCreateInfo>() == 96);
        assert!(size_of::<PipelineLayoutCreateInfo>() == 48);
        assert!(size_of::<DescriptorSetLayoutCreateInfo>() == 32);
        assert!(size_of::<DescriptorPoolCreateInfo>() == 40);
        assert!(size_of::<DescriptorSetAllocateInfo>() == 40);
        assert!(size_of::<WriteDescriptorSet>() == 64);
        assert!(size_of::<CommandPoolCreateInfo>() == 24);
        assert!(size_of::<CommandBufferAllocateInfo>() == 32);
        assert!(size_of::<CommandBufferBeginInfo>() == 32);
        assert!(size_of::<MemoryBarrier>() == 24);
        assert!(size_of::<DescriptorSetLayoutBinding>() == 24);
        assert!(size_of::<PhysicalDeviceProperties>() == 824);
        assert!(offset_of!(PhysicalDeviceProperties, most_storage_range) == 324);
        assert!(offset_of!(PhysicalDeviceProperties, most_invocations) == 528);
        assert!(offset_of!(PhysicalDeviceProperties, most_local_size) == 532);
        assert!(size_of::<QueueFamilyProperties>() == 24);
        assert!(size_of::<PhysicalDeviceMemoryProperties>() == 520);
        assert!(offset_of!(PhysicalDeviceMemoryProperties, heap_count) == 260);
        assert!(size_of::<MemoryRequirements>() == 24);
    };
}

/// Memory management of the caller's own, which is never used.
pub type Allocator = *const c_void;

#[link(name = "vulkan")]
unsafe extern "system" {
    #[link_name = "vkCreateInstance"]
    pub fn create_instance(
        info: *const InstanceCreateInfo,
        _: Allocator,
        out: *mut Instance,
    ) -> i32;
    #[link_name = "vkDestroyInstance"]
    pub fn destroy_instance(instance: Instance, _: Allocator);
    #[link_name = "vkEnumeratePhysicalDevices"]
    pub fn enumerate_physical_devices(
        instance: Instance,
        count: *mut u32,
        out: *mut PhysicalDevice,
    ) -> i32;
    #[link_name = "vkGetPhysicalDeviceProperties"]
    pub fn get_physical_device_properties(
        device: PhysicalDevice,
        out: *mut PhysicalDeviceProperties,
    );
    #[link_name = "vkGetPhysicalDeviceQueueFamilyProperties"]
    pub fn get_queue_family_properties(
        device: PhysicalDevice,
        count: *mut u32,
        out: *mut QueueFamilyProperties,
    );
    #[link_name = "vkGetPhysicalDeviceMemoryProperties"]
    pub fn get_memory_properties(device: PhysicalDevice, out: *mut PhysicalDeviceMemoryProperties);
    #[link_name = "vkCreateDevice"]
    pub fn create_device(
        physical: PhysicalDevice,
        info: *const DeviceCreateInfo,
        _: Allocator,
        out: *mut Device,
    ) -> i32;
    #[link_name = "vkDestroyDevice"]
    pub fn destroy_device(device: Device, _: Allocator);
    #[link_name = "vkGetDeviceQueue"]
    pub fn get_device_queue(device: Device, family: u32, index: u32, out: *mut Queue);

    #[link_name = "vkCreateBuffer"]
    pub fn create_buffer(
        device: Device,
        info: *const BufferCreateInfo,
        _: Allocator,
        out: *mut Buffer,
    ) -> i32;
    #[link_name = "vkDestroyBuffer"]
    pub fn destroy_buffer(device: Device, buffer: Buffer, _: Allocator);
    #[link_name = "vkGetBufferMemoryRequirements"]
    pub fn get_buffer_memory_requirements(
        device: Device,
        buffer: Buffer,
        out: *mut MemoryRequirements,
    );
    #[link_name = "vkAllocateMemory"]
    pub fn allocate_memory(
        device: Device,
        info: *const MemoryAllocateInfo,
        _: Allocator,
        out: *mut DeviceMemory,
    ) -> i32;
    #[link_name = "vkFreeMemory"]
    pub fn free_memory(device: Device, memory: DeviceMemory, _: Allocator);
    #[link_name = "vkBindBufferMemory"]
    pub fn bind_buffer_memory(
        device: Device,
        buffer: Buffer,
        memory: DeviceMemory,
        offset: u64,
    ) -> i32;
    #[link_name = "vkMapMemory"]
    pub fn map_memory(
        device: Device,
        memory: DeviceMemory,
        offset: u64,
        size: u64,
        flags: u32,
        out: *mut *mut c_void,
    ) -> i32;

    #[link_name = "vkCreateShaderModule"]
    pub fn create_shader_module(
        device: Device,
        info: *const ShaderModuleCreateInfo,
        _: Allocator,
        out: *mut ShaderModule,
    ) -> i32;
    #[link_name = "vkDestroyShaderModule"]
    pub fn destroy_shader_module(device: Device, module: ShaderModule, _: Allocator);
    #[link_name = "vkCreateDescriptorSetLayout"]
    pub fn create_descriptor_set_layout(
        device: Device,
        info: *const DescriptorSetLayoutCreateInfo,
        _: Allocator,
        out: *mut DescriptorSetLayout,
    ) -> i32;
    #[link_name = "vkDestroyDescriptorSetLayout"]
    pub fn destroy_descriptor_set_layout(device: Device, layout: DescriptorSetLayout, _: Allocator);
    #[link_name = "vkCreatePipelineLayout"]
    pub fn create_pipeline_layout(
        device: Device,
        info: *const PipelineLayoutCreateInfo,
        _: Allocator,
        out: *mut PipelineLayout,
    ) -> i32;
    #[link_name = "vkDestroyPipelineLayout"]
    pub fn destroy_pipeline_layout(device: Device, layout: PipelineLayout, _: Allocator);
    #[link_name = "vkCreateComputePipelines"]
    pub fn create_compute_pipelines(
        device: Device,
        cache: Handle<c_void>,
        count: u32,
        infos: *const ComputePipelineCreateInfo,
        _: Allocator,
        out: *mut Pipeline,
    ) -> i32;
    #[link_name = "vkDestroyPipeline"]
    pub fn destroy_pipeline(device: Device, pipeline: Pipeline, _: Allocator);

    #[link_name = "vkCreateDescriptorPool"]
    pub fn create_descriptor_pool(
        device: Device,
        info: *const DescriptorPoolCreateInfo,
        _: Allocator,
        out: *mut DescriptorPool,
    ) -> i32;
    #[link_name = "vkDestroyDescriptorPool"]
    pub fn destroy_descriptor_pool(device: Device, pool: DescriptorPool, _: Allocator);
    #[link_name = "vkAllocateDescriptorSets"]
    pub fn allocate_descriptor_sets(
        device: Device,
        info: *const DescriptorSetAllocateInfo,
        out: *mut DescriptorSet,
    ) -> i32;
    #[link_name = "vkUpdateDescriptorSets"]
    pub fn update_descriptor_sets(
        device: Device,
        write_count: u32,
        writes: *const WriteDescriptorSet,
        copy_count: u32,
        copies: *const c_void,
    );

    #[link_name = "vkCreateCommandPool"]
    pub fn create_command_pool(
        device: Device,
        info: *const CommandPoolCreateInfo,
        _: Allocator,
        out: *mut CommandPool,
    ) -> i32;
    #[link_name = "vkDestroyCommandPool"]
    pub fn destroy_command_pool(device: Device, pool: CommandPool, _: Allocator);
    #[link_name = "vkAllocateCommandBuffers"]
    pub fn allocate_command_buffers(
        device: Device,
        info: *const CommandBufferAllocateInfo,
        out: *mut CommandBuffer,
    ) -> i32;
    #[link_name = "vkBeginCommandBuffer"]
    pub fn begin_command_buffer(
        commands: CommandBuffer,
        info: *const CommandBufferBeginInfo,
    ) -> i32;
    #[link_name = "vkEndCommandBuffer"]
    pub fn end_command_buffer(commands: CommandBuffer) -> i32;
    #[link_name = "vkCmdBindPipeline"]
    pub fn cmd_bind_pipeline(commands: CommandBuffer, point: i32, pipeline: Pipeline);
    #[link_name = "vkCmdBindDescriptorSets"]
    pub fn cmd_bind_descriptor_sets(
        commands: CommandBuffer,
        point: i32,
        layout: PipelineLayout,
        first: u32,
        count: u32,
        sets: *const DescriptorSet,
        offset_count: u32,
        offsets: *const u32,
    );
    #[link_name = "vkCmdPushConstants"]
    pub fn cmd_push_constants(
        commands: CommandBuffer,
        layout: PipelineLayout,
        stages: u32,
        offset: u32,
        size: u32,
        values: *const c_void,
    );
    #[link_name = "vkCmdDispatch"]
    pub fn cmd_dispatch(commands: CommandBuffer, x: u32, y: u32, z: u32);
    #[link_name = "vkCmdFillBuffer"]
    pub fn cmd_fill_buffer(
        commands: CommandBuffer,
        buffer: Buffer,
        offset: u64,
        size: u64,
        value: u32,
    );
    #[link_name = "vkCmdPipelineBarrier"]
    pub fn cmd_pipeline_barrier(
        commands: CommandBuffer,
        from_stages: u32,
        to_stages: u32,
        flags: u32,
        memory_count: u32,
        memory: *const MemoryBarrier,
        buffer_count: u32,
        buffers: *const c_void,
        image_count: u32,
        images: *const c_void,
    );

    #[link_name = "vkCreateFence"]
    pub fn create_fence(
        device: Device,
        info: *const FenceCreateInfo,
        _: Allocator,
        out: *mut Fence,
    ) -> i32;
    #[link_name = "vkDestroyFence"]
    pub fn destroy_fence(device: Device, fence: Fence, _: Allocator);
    #[link_name = "vkResetFences"]
    pub fn reset_fences(device: Device, count: u32, fences: *const Fence) -> i32;
    #[link_name = "vkWaitForFences"]
    pub fn wait_for_fences(
        device: Device,
        count: u32,
        fences: *const Fence,
        all: u32,
        nanoseconds: u64,
    ) -> i32;
    #[link_name = "vkQueueSubmit"]
    pub fn queue_submit(queue: Queue, count: u32, submits: *const SubmitInfo, fence: Fence) -> i32;
}
