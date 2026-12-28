//! Where Vulkan develops one photo.

use std::ffi::c_void;
use std::sync::Arc;
use std::time::{Duration, Instant};
use std::{mem, ptr};

use clicada_engine::Result;

use super::buffer::{Buffer, Use};
use super::device::{BINDINGS, Gpu, Programs, Push, check, made};
use super::vulkan::{self as vk, Handle, Next, Tag};
use super::{Bench, PLACES, Room, STUCK, Work};
use crate::log::log;

pub struct VulkanBench {
    /// Dropped before the GPU that they are for.
    programs: Arc<Programs>,
    gpu: Arc<Gpu>,
    tables: Buffer,
    /// What the shaders keep of a band before they are done with it. All bands take turns.
    scratch: Buffer,
    places: [Place; PLACES],
    descriptor_pool: vk::DescriptorPool,
    command_pool: vk::CommandPool,
    /// Nobody waits any longer for a GPU that was given up on.
    abandoned: bool,
}

/// What the GPU needs for a band of its own.
struct Place {
    input: Buffer,
    output: Buffer,
    set: vk::DescriptorSet,
    /// One for each piece of work that a band has had so far.
    commands: Vec<vk::CommandBuffer>,
    fence: vk::Fence,
    /// How many the band has that was last submitted.
    pixels: usize,
    /// The GPU may still be using all this.
    busy: bool,
}

impl VulkanBench {
    pub fn new(gpu: Arc<Gpu>, programs: Arc<Programs>, room: &Room) -> Result<Self> {
        let place = || Place {
            input: Buffer::NONE,
            output: Buffer::NONE,
            set: Handle::NULL,
            commands: Vec::new(),
            fence: Handle::NULL,
            pixels: 0,
            busy: false,
        };
        // Whatever exists by the time something fails is freed when this is dropped.
        let mut bench = Self {
            programs,
            gpu: gpu.clone(),
            tables: Buffer::NONE,
            scratch: Buffer::NONE,
            places: [place(), place()],
            descriptor_pool: Handle::NULL,
            command_pool: Handle::NULL,
            abandoned: false,
        };
        bench.tables = Buffer::new(&gpu, room.tables.len(), Use::Written)?;
        bench.scratch = Buffer::new(&gpu, room.scratch, Use::Scratch)?;
        for place in &mut bench.places {
            place.input = Buffer::new(&gpu, room.input, Use::Written)?;
            place.output = Buffer::new(&gpu, 3 * room.pixels, Use::Read)?;
        }
        // SAFETY: the GPU has no work yet.
        unsafe { bench.tables.write(room.tables) };
        bench.describe_buffers()?;
        bench.open_commands()?;
        Ok(bench)
    }

    /// Tells the shaders where the buffers of each place are.
    fn describe_buffers(&mut self) -> Result<()> {
        let device = self.gpu.device;
        let uniform_words = self.gpu.shaders.uniform_words();
        let sizes = [
            (vk::DESCRIPTOR_TYPE_STORAGE_BUFFER, BINDINGS),
            (vk::DESCRIPTOR_TYPE_UNIFORM_BUFFER, uniform_words.len()),
        ]
        .map(|(kind, count)| vk::DescriptorPoolSize { kind, count: (PLACES * count) as u32 });
        let info = vk::DescriptorPoolCreateInfo {
            tag: Tag::IT,
            next: Next::NONE,
            flags: 0,
            most_sets: PLACES as u32,
            // A pool can't be for none of a kind.
            size_count: if uniform_words.is_empty() { 1 } else { 2 },
            sizes: sizes.as_ptr(),
        };
        // SAFETY: the structures are complete and outlive the call.
        self.descriptor_pool = made(Handle::NULL, "vkCreateDescriptorPool", |out| unsafe {
            vk::create_descriptor_pool(device, &info, ptr::null(), out)
        })?;

        for place in &mut self.places {
            let info = vk::DescriptorSetAllocateInfo {
                tag: Tag::IT,
                next: Next::NONE,
                pool: self.descriptor_pool,
                count: 1,
                layouts: &self.gpu.set_layout,
            };
            // SAFETY: as above, and the pool has room for one set for each place.
            place.set = made(Handle::NULL, "vkAllocateDescriptorSets", |out| unsafe {
                vk::allocate_descriptor_sets(device, &info, out)
            })?;

            // In the order of the bindings in the shaders.
            let buffers: [_; BINDINGS] = [&self.tables, &place.input, &place.output, &self.scratch]
                .map(|buffer| vk::DescriptorBufferInfo {
                    buffer: buffer.handle,
                    offset: 0,
                    range: vk::WHOLE_SIZE,
                });
            let uniforms: Vec<_> = uniform_words
                .iter()
                .zip([&self.tables, &place.input])
                .map(|(words, buffer)| {
                    assert!(*words <= buffer.length(), "the shaders would read past the end");
                    vk::DescriptorBufferInfo {
                        buffer: buffer.handle,
                        offset: 0,
                        range: size_of::<u32>() as u64 * *words as u64,
                    }
                })
                .collect();
            for (binding, kind, buffers) in [
                (0, vk::DESCRIPTOR_TYPE_STORAGE_BUFFER, &buffers[..]),
                (BINDINGS, vk::DESCRIPTOR_TYPE_UNIFORM_BUFFER, &uniforms[..]),
            ] {
                if buffers.is_empty() {
                    continue;
                }
                // Buffers past the first go to the bindings after it, which are all alike.
                let write = vk::WriteDescriptorSet {
                    tag: Tag::IT,
                    next: Next::NONE,
                    set: place.set,
                    binding: binding as u32,
                    first: 0,
                    count: buffers.len() as u32,
                    kind,
                    images: ptr::null(),
                    buffers: buffers.as_ptr(),
                    texels: ptr::null(),
                };
                // SAFETY: as above, and the GPU doesn't use the set yet.
                unsafe { vk::update_descriptor_sets(device, 1, &write, 0, ptr::null()) };
            }
        }
        Ok(())
    }

    fn open_commands(&mut self) -> Result<()> {
        let device = self.gpu.device;
        let info = vk::CommandPoolCreateInfo {
            tag: Tag::IT,
            next: Next::NONE,
            flags: vk::COMMAND_POOL_RESET_COMMAND_BUFFER,
            family: self.gpu.family,
        };
        // SAFETY: the structure is complete and outlives the call.
        self.command_pool = made(Handle::NULL, "vkCreateCommandPool", |out| unsafe {
            vk::create_command_pool(device, &info, ptr::null(), out)
        })?;

        for place in &mut self.places {
            let info = vk::FenceCreateInfo { tag: Tag::IT, next: Next::NONE, flags: 0 };
            // SAFETY: as above.
            place.fence = made(Handle::NULL, "vkCreateFence", |out| unsafe {
                vk::create_fence(device, &info, ptr::null(), out)
            })?;
        }
        Ok(())
    }

    /// Records a band's `work` into the commands of a place.
    fn record(&mut self, at: usize, work: &[Work]) -> Result<()> {
        let place = &mut self.places[at];
        // The first band is mostly the largest, so the next ones find enough of them.
        if let Some(missing) = work.len().checked_sub(place.commands.len()).filter(|it| *it > 0) {
            let info = vk::CommandBufferAllocateInfo {
                tag: Tag::IT,
                next: Next::NONE,
                pool: self.command_pool,
                level: 0,
                count: missing as u32,
            };
            let empty = vec![Handle::NULL; missing];
            // SAFETY: the structure is complete, and there is room for as many as are asked for.
            place.commands.extend(made(empty, "vkAllocateCommandBuffers", |out| unsafe {
                vk::allocate_command_buffers(self.gpu.device, &info, out.as_mut_ptr())
            })?);
        }
        let info = vk::CommandBufferBeginInfo {
            tag: Tag::IT,
            next: Next::NONE,
            flags: vk::COMMAND_BUFFER_ONE_TIME_SUBMIT,
            inheritance: ptr::null(),
        };
        let (point, layout) = (vk::PIPELINE_BIND_POINT_COMPUTE, self.gpu.layout);
        let place = &self.places[at];
        let count = work.len();
        for (step, (&work, &commands)) in (1..).zip(work.iter().zip(&place.commands)) {
            // SAFETY: the GPU doesn't have these commands, and everything they name outlives them. The
            // pipelines share one layout, which the set fits. `submit` checked that there is room.
            unsafe {
                check(vk::begin_command_buffer(commands, &info), "vkBeginCommandBuffer")?;
                let set = &place.set;
                vk::cmd_bind_descriptor_sets(commands, point, layout, 0, 1, set, 0, ptr::null());
                self.record_work(commands, work);
                if step == count {
                    // The fence alone doesn't show the processor what the shaders wrote.
                    let host = (vk::STAGE_HOST, vk::ACCESS_HOST_READ);
                    barrier(commands, (vk::STAGE_COMPUTE_SHADER, vk::ACCESS_SHADER_WRITE), host);
                }
                check(vk::end_command_buffer(commands), "vkEndCommandBuffer")?;
            }
        }
        Ok(())
    }

    /// Barriers also hold for the work before and after, as the queue gets all of it in order.
    ///
    /// # Safety
    ///
    /// For [`record`](Self::record) only, after it has bound the buffers.
    unsafe fn record_work(&self, commands: vk::CommandBuffer, work: Work) {
        let shader = vk::STAGE_COMPUTE_SHADER;
        let (read, written) = (vk::ACCESS_SHADER_READ, vk::ACCESS_SHADER_WRITE);
        let cleared = (vk::STAGE_TRANSFER, vk::ACCESS_TRANSFER_WRITE);
        match work {
            // SAFETY: the caller sees to it.
            Work::Clear => unsafe {
                // The band before used the same buffer.
                barrier(commands, (shader, written), cleared);
                vk::cmd_fill_buffer(commands, self.scratch.handle, 0, vk::WHOLE_SIZE, 0);
                barrier(commands, cleared, (shader, read | written));
            },
            Work::Run { program, push, groups: [x, y], waits } => {
                let values = (&raw const push).cast::<c_void>();
                let (stage, size) = (vk::SHADER_STAGE_COMPUTE, size_of::<Push>() as u32);
                let pipeline = self.programs.pipelines[program];
                // SAFETY: the caller sees to it, and the values fit the layout.
                unsafe {
                    if waits {
                        barrier(commands, (shader, written), (shader, read | written));
                    }
                    vk::cmd_bind_pipeline(commands, vk::PIPELINE_BIND_POINT_COMPUTE, pipeline);
                    vk::cmd_push_constants(commands, self.gpu.layout, stage, 0, size, values);
                    vk::cmd_dispatch(commands, x, y, 1);
                }
            }
        }
    }
}

impl Bench for VulkanBench {
    /// # Panics
    ///
    /// If the band is larger than there is room for. The shaders wouldn't notice.
    fn submit(&mut self, at: usize, input: &[u32], pixels: usize, work: &[Work]) -> Result<()> {
        let place = &mut self.places[at];
        assert!(!place.busy, "the GPU still has this place");
        assert!(3 * pixels <= place.output.length(), "no room for {pixels} pixels");
        // SAFETY: the GPU doesn't have this place.
        unsafe { place.input.write(input) };
        self.record(at, work)?;

        let place = &mut self.places[at];
        // The GPU only lets the screen go first between two of these.
        let submit = |commands| vk::SubmitInfo {
            tag: Tag::IT,
            next: Next::NONE,
            wait_count: 0,
            waits: ptr::null(),
            wait_stages: ptr::null(),
            command_buffer_count: 1,
            command_buffers: commands,
            signal_count: 0,
            signals: ptr::null(),
        };
        let commands = place.commands[..work.len()].iter();
        let work: Vec<_> = commands.map(|commands| submit(ptr::from_ref(commands))).collect();
        let count = work.len() as u32;
        // SAFETY: the GPU is done with the fence and the commands. Being busy keeps everybody off them
        // and the buffers until the fence says that it is done again.
        let result = unsafe {
            check(vk::reset_fences(self.gpu.device, 1, &place.fence), "vkResetFences")?;
            vk::queue_submit(self.gpu.queue, count, work.as_ptr(), place.fence)
        };
        place.pixels = pixels;
        // By "Lost Device" of the specification, a GPU that is lost here counts as having taken the work,
        // so the fence has to be waited for before anything is freed. After any other failure it has none.
        place.busy = matches!(result, vk::SUCCESS | vk::DEVICE_LOST);
        check(result, "vkQueueSubmit")
    }

    fn wait(&mut self, at: usize, patience: Duration) -> Result<bool> {
        let place = &mut self.places[at];
        if !place.busy {
            return Ok(true);
        }
        let nanoseconds = patience.as_nanos() as u64;
        // SAFETY: the fence was submitted and not reset since.
        let result =
            unsafe { vk::wait_for_fences(self.gpu.device, 1, &place.fence, 1, nanoseconds) };
        match result {
            vk::TIMEOUT => return Ok(false),
            // One that was lost doesn't touch anything any more either.
            vk::SUCCESS | vk::DEVICE_LOST => place.busy = false,
            _ => {}
        }
        check(result, "vkWaitForFences")?;
        Ok(true)
    }

    fn abandon(&mut self) {
        self.abandoned = true;
    }

    fn copy_sums(&mut self, at: usize, sums: [&mut [u32]; 3]) -> Result<()> {
        let place = &self.places[at];
        assert!(!place.busy, "the GPU still has this place");
        let pixels = sums[0].len();
        assert!(sums.iter().all(|sums| sums.len() == pixels), "the layers differ in size");
        assert_eq!(place.pixels, pixels, "the band has another size");
        // SAFETY: the GPU wrote so many sums and is done. The next band needs this bench exclusively.
        let mut output = unsafe { place.output.read(3 * pixels) };
        for sums in sums {
            let (layer, rest) = output.split_at(sums.len());
            sums.copy_from_slice(layer);
            output = rest;
        }
        Ok(())
    }
}

/// Has all that follows wait for what came before, each given by its stage and how it uses memory.
///
/// # Safety
///
/// The commands must be open.
unsafe fn barrier(commands: vk::CommandBuffer, before: (u32, u32), after: (u32, u32)) {
    let memory = vk::MemoryBarrier { tag: Tag::IT, next: Next::NONE, from: before.1, to: after.1 };
    let none = ptr::null();
    // SAFETY: the structure is complete, and the caller sees to the rest.
    unsafe {
        vk::cmd_pipeline_barrier(commands, before.0, after.0, 0, 1, &memory, 0, none, 0, none);
    }
}

impl Drop for VulkanBench {
    fn drop(&mut self) {
        let started = Instant::now();
        for at in 0..PLACES {
            let patience = if self.abandoned { Duration::ZERO } else { STUCK };
            // Any other failure than a lost GPU leaves the place busy.
            let _ = self.wait(at, patience.saturating_sub(started.elapsed()));
        }
        if self.places.iter().any(|place| place.busy) {
            // The GPU may still write to this memory at any time, so it can never be freed.
            log("Vulkan never finished, so its memory stays taken");
            mem::forget((self.gpu.clone(), self.programs.clone()));
            return;
        }
        let device = self.gpu.device;
        // SAFETY: the GPU is done with all of this, and nobody else has it. Vulkan ignores handles that
        // are null. The sets and the commands go with their pools.
        unsafe {
            vk::destroy_descriptor_pool(device, self.descriptor_pool, ptr::null());
            vk::destroy_command_pool(device, self.command_pool, ptr::null());
            for place in &self.places {
                vk::destroy_fence(device, place.fence, ptr::null());
                place.input.free(device);
                place.output.free(device);
            }
            self.tables.free(device);
            self.scratch.free(device);
        }
    }
}
