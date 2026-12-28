//! Memory that the shaders can use.

use std::{ptr, slice};

use clicada_engine::{Error, Result};

use super::device::{Gpu, check, made};
use super::vulkan::{self as vk, Handle, Next, Tag};

const WORD: u64 = size_of::<u32>() as u64;

/// What a buffer is for, as seen from the processor.
#[derive(Clone, Copy, PartialEq)]
pub enum Use {
    Written,
    Read,
    /// Only the GPU ever sees it. The GPU can also clear it.
    Scratch,
}

/// A storage buffer of words with memory of its own. It has to be [freed](Self::free) by hand.
pub struct Buffer {
    pub handle: vk::Buffer,
    memory: vk::DeviceMemory,
    /// Null for one that only the GPU sees.
    words: *mut u32,
    length: usize,
}

impl Buffer {
    pub const NONE: Self =
        Self { handle: Handle::NULL, memory: Handle::NULL, words: ptr::null_mut(), length: 0 };

    /// Holds so many words, which can be anything until somebody writes them.
    pub fn new(gpu: &Gpu, length: usize, used: Use) -> Result<Self> {
        if length == 0 || length as u64 * WORD > gpu.most_range {
            return Err(Error::Accelerator(format!("the GPU has no buffers of {length} words")));
        }
        let mut buffer = Self { length, ..Self::NONE };
        let allocated = buffer.allocate(gpu, used);
        if allocated.is_err() {
            // SAFETY: the GPU has never used it, and nobody else will.
            unsafe { buffer.free(gpu.device) };
        }
        allocated.map(|()| buffer)
    }

    fn allocate(&mut self, gpu: &Gpu, used: Use) -> Result<()> {
        let device = gpu.device;
        let besides = match used {
            // The shaders of the clouds also take the first words as a uniform buffer.
            Use::Written => vk::BUFFER_USAGE_UNIFORM,
            Use::Read => 0,
            Use::Scratch => vk::BUFFER_USAGE_TRANSFER_DST,
        };
        let info = vk::BufferCreateInfo {
            tag: Tag::IT,
            next: Next::NONE,
            flags: 0,
            size: self.length as u64 * WORD,
            usage: vk::BUFFER_USAGE_STORAGE | besides,
            sharing: 0,
            family_count: 0,
            families: ptr::null(),
        };
        // SAFETY: the structure is complete and outlives the call.
        self.handle = made(Handle::NULL, "vkCreateBuffer", |out| unsafe {
            vk::create_buffer(device, &info, ptr::null(), out)
        })?;

        let mut needs = vk::MemoryRequirements::default();
        // SAFETY: the buffer exists.
        unsafe { vk::get_buffer_memory_requirements(device, self.handle, &mut needs) };
        let need = match used {
            Use::Scratch => vk::MEMORY_DEVICE_LOCAL,
            // Coherent memory needs no flushing.
            _ => vk::MEMORY_HOST_VISIBLE | vk::MEMORY_HOST_COHERENT,
        };
        let memory_type = gpu.memory_type(needs.types, need, |flags| {
            let has = |flag: u32| flags & flag != 0;
            // Reading memory that isn't cached is very slow, and caching what is only written is a waste.
            let cached = has(vk::MEMORY_HOST_CACHED) == (used == Use::Read);
            match used {
                Use::Scratch => u32::from(!has(vk::MEMORY_HOST_VISIBLE)),
                _ => 2 * u32::from(cached) + u32::from(has(vk::MEMORY_DEVICE_LOCAL)),
            }
        });
        let Some(memory_type) = memory_type else {
            return Err(Error::Accelerator("the GPU has no such memory".into()));
        };
        let info = vk::MemoryAllocateInfo {
            tag: Tag::IT,
            next: Next::NONE,
            size: needs.size,
            memory_type,
        };
        // SAFETY: the structure is complete and outlives the call.
        self.memory = made(Handle::NULL, "vkAllocateMemory", |out| unsafe {
            vk::allocate_memory(device, &info, ptr::null(), out)
        })?;
        // SAFETY: the memory is as large as the buffer needs, and nothing else is in it.
        let result = unsafe { vk::bind_buffer_memory(device, self.handle, self.memory, 0) };
        check(result, "vkBindBufferMemory")?;
        if used == Use::Scratch {
            return Ok(());
        }
        // SAFETY: the memory is visible to the processor and not mapped yet.
        let address = made(ptr::null_mut(), "vkMapMemory", |out| unsafe {
            vk::map_memory(device, self.memory, 0, vk::WHOLE_SIZE, 0, out)
        })?;
        self.words = address.cast();
        Ok(())
    }

    /// How many words it holds.
    pub fn length(&self) -> usize {
        self.length
    }

    /// Replaces the first words.
    ///
    /// # Safety
    ///
    /// The GPU must not be using the buffer.
    pub unsafe fn write(&mut self, words: &[u32]) {
        assert!(!self.words.is_null() && words.len() <= self.length, "no room for the words");
        // SAFETY: the memory stays mapped, has room for so many words and isn't used by anybody else.
        unsafe { ptr::copy_nonoverlapping(words.as_ptr(), self.words, words.len()) };
    }

    /// The first `count` words.
    ///
    /// # Safety
    ///
    /// The GPU must have written them all, and must not use the buffer for as long as they are borrowed.
    pub unsafe fn read(&self, count: usize) -> &[u32] {
        assert!(!self.words.is_null() && count <= self.length, "there are no such words");
        // SAFETY: the memory stays mapped and has so many words, which nobody changes meanwhile.
        unsafe { slice::from_raw_parts(self.words, count) }
    }

    /// # Safety
    ///
    /// The buffer must be of this device. The GPU must be done with it, and it must not be used again.
    pub unsafe fn free(&self, device: vk::Device) {
        // SAFETY: the caller sees to it. Vulkan ignores handles that are null, and freeing the memory
        // also unmaps it.
        unsafe {
            vk::destroy_buffer(device, self.handle, ptr::null());
            vk::free_memory(device, self.memory, ptr::null());
        }
    }
}
