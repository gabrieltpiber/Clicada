//! Where the GPU develops one photo, with room for two bands. The processor fills and empties one place
//! while the GPU is at the other.

use std::ffi::c_void;
use std::sync::Arc;
use std::time::{Duration, Instant};
use std::{mem, ptr};

use clicada_engine::Result;
use clicada_engine::grain::gpu::{DYE_WORDS, Packed, SCAN_SIDE, Stamping};

use super::buffer::{Buffer, Use};
use super::device::{BINDINGS, Gpu, Push, check, made};
use super::vulkan::{self as vk, Handle, Next, Tag};

/// Bands that the GPU can have at once.
pub const PLACES: usize = 2;

/// The GPU should be done with a band in a fraction of a second, even when it is hot.
pub const STUCK: Duration = Duration::from_secs(10);

/// Something that the GPU does for a band without letting the screen in between. Each is short, as the
/// screen would stutter otherwise. More than one slab at a time already shows on a Galaxy S23.
#[derive(Clone, Copy)]
enum Step {
    /// Takes the dye of the layer before away.
    Clear,
    Develop {
        layer: u32,
        slab: u32,
        stamping: Stamping,
    },
    Scan(u32),
}

pub struct Bench {
    gpu: Arc<Gpu>,
    /// What every band takes, in this order.
    steps: Vec<Step>,
    tables: Buffer,
    /// The dye of one layer of one band. All of them take turns.
    dye: Buffer,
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
    /// One for each step.
    commands: Vec<vk::CommandBuffer>,
    fence: vk::Fence,
    /// How many the band has that was last submitted.
    pixels: usize,
    /// The GPU may still be using all this.
    busy: bool,
}

/// How large a band is.
#[derive(Clone, Copy)]
pub struct Shape {
    pub width: u32,
    pub height: u32,
    /// Workgroups of `slab.comp`, across and down.
    pub groups: [u32; 2],
}

impl Bench {
    /// Has room for bands of up to so many `pixels` and words of `input`.
    pub fn new(gpu: Arc<Gpu>, packed: &Packed, input: usize, pixels: usize) -> Result<Self> {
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
            gpu: gpu.clone(),
            steps: steps(packed),
            tables: Buffer::NONE,
            dye: Buffer::NONE,
            places: [place(), place()],
            descriptor_pool: Handle::NULL,
            command_pool: Handle::NULL,
            abandoned: false,
        };
        bench.tables = Buffer::new(&gpu, packed.tables.len(), Use::Written)?;
        bench.dye = Buffer::new(&gpu, pixels * DYE_WORDS, Use::Scratch)?;
        for place in &mut bench.places {
            place.input = Buffer::new(&gpu, input, Use::Written)?;
            place.output = Buffer::new(&gpu, 3 * pixels, Use::Read)?;
        }
        // SAFETY: the GPU has no work yet.
        unsafe { bench.tables.write(&packed.tables) };
        bench.describe_buffers()?;
        bench.open_commands()?;
        Ok(bench)
    }

    /// Tells the shaders where the buffers of each place are.
    fn describe_buffers(&mut self) -> Result<()> {
        let device = self.gpu.device;
        let size = vk::DescriptorPoolSize {
            kind: vk::DESCRIPTOR_TYPE_STORAGE_BUFFER,
            count: (PLACES * BINDINGS) as u32,
        };
        let info = vk::DescriptorPoolCreateInfo {
            tag: Tag::IT,
            next: Next::NONE,
            flags: 0,
            most_sets: PLACES as u32,
            size_count: 1,
            sizes: &size,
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
            let buffers: [_; BINDINGS] = [&self.tables, &place.input, &place.output, &self.dye]
                .map(|buffer| vk::DescriptorBufferInfo {
                    buffer: buffer.handle,
                    offset: 0,
                    range: vk::WHOLE_SIZE,
                });
            // Buffers past the first go to the bindings after it, which are all alike.
            let write = vk::WriteDescriptorSet {
                tag: Tag::IT,
                next: Next::NONE,
                set: place.set,
                binding: 0,
                first: 0,
                count: buffers.len() as u32,
                kind: vk::DESCRIPTOR_TYPE_STORAGE_BUFFER,
                images: ptr::null(),
                buffers: buffers.as_ptr(),
                texels: ptr::null(),
            };
            // SAFETY: as above, and the GPU doesn't use the set yet.
            unsafe { vk::update_descriptor_sets(device, 1, &write, 0, ptr::null()) };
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
            let info = vk::CommandBufferAllocateInfo {
                tag: Tag::IT,
                next: Next::NONE,
                pool: self.command_pool,
                level: 0,
                count: self.steps.len() as u32,
            };
            let empty = vec![Handle::NULL; self.steps.len()];
            // SAFETY: as above, and there is room for as many as are asked for.
            place.commands = made(empty, "vkAllocateCommandBuffers", |out| unsafe {
                vk::allocate_command_buffers(device, &info, out.as_mut_ptr())
            })?;
            let info = vk::FenceCreateInfo { tag: Tag::IT, next: Next::NONE, flags: 0 };
            // SAFETY: as above.
            place.fence = made(Handle::NULL, "vkCreateFence", |out| unsafe {
                vk::create_fence(device, &info, ptr::null(), out)
            })?;
        }
        Ok(())
    }

    /// Hands the GPU a band, which it develops after those it already has. Whatever was in the place
    /// before must be [done](Self::wait).
    ///
    /// # Panics
    ///
    /// If the band is larger than there is room for. The shaders wouldn't notice.
    pub fn submit(&mut self, at: usize, shape: Shape, input: &[u32]) -> Result<()> {
        let pixels = shape.width as usize * shape.height as usize;
        let place = &mut self.places[at];
        assert!(!place.busy, "the GPU still has this place");
        assert!(
            pixels * DYE_WORDS <= self.dye.length() && 3 * pixels <= place.output.length(),
            "no room for {pixels} pixels"
        );
        // SAFETY: the GPU doesn't have this place.
        unsafe { place.input.write(input) };
        self.record(at, shape)?;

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
        let work: Vec<_> =
            place.commands.iter().map(|commands| submit(ptr::from_ref(commands))).collect();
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

    /// Waits up to `patience` for the GPU to be done with a place, and returns whether it is.
    pub fn wait(&mut self, at: usize, patience: Duration) -> Result<bool> {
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

    /// Has nobody wait for the GPU again, as it is stuck.
    pub fn abandon(&mut self) {
        self.abandoned = true;
    }

    /// Copies the sums of the band that was last [done](Self::wait) in a place.
    pub fn copy_sums(&self, at: usize, sums: [&mut [u32]; 3]) {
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
    }

    fn record(&self, at: usize, shape: Shape) -> Result<()> {
        let place = &self.places[at];
        let info = vk::CommandBufferBeginInfo {
            tag: Tag::IT,
            next: Next::NONE,
            flags: vk::COMMAND_BUFFER_ONE_TIME_SUBMIT,
            inheritance: ptr::null(),
        };
        let (point, layout) = (vk::PIPELINE_BIND_POINT_COMPUTE, self.gpu.layout);
        for (&step, &commands) in self.steps.iter().zip(&place.commands) {
            // SAFETY: the GPU doesn't have these commands, and everything they name outlives them. The
            // pipelines share one layout, which the set fits. `submit` checked that there is room.
            unsafe {
                check(vk::begin_command_buffer(commands, &info), "vkBeginCommandBuffer")?;
                let set = &place.set;
                vk::cmd_bind_descriptor_sets(commands, point, layout, 0, 1, set, 0, ptr::null());
                self.record_step(commands, shape, step);
                check(vk::end_command_buffer(commands), "vkEndCommandBuffer")?;
            }
        }
        Ok(())
    }

    /// Barriers also hold for the steps before and after, as the queue gets them all in order.
    ///
    /// # Safety
    ///
    /// For [`record`](Self::record) only, after it has bound the buffers.
    unsafe fn record_step(&self, commands: vk::CommandBuffer, shape: Shape, step: Step) {
        let dispatch = |pipeline, [x, y, z]: [u32; 3], push: Push| {
            let values = (&raw const push).cast::<c_void>();
            let (stage, size) = (vk::SHADER_STAGE_COMPUTE, size_of::<Push>() as u32);
            // SAFETY: the caller sees to it, and the values fit the layout.
            unsafe {
                vk::cmd_bind_pipeline(commands, vk::PIPELINE_BIND_POINT_COMPUTE, pipeline);
                vk::cmd_push_constants(commands, self.gpu.layout, stage, 0, size, values);
                vk::cmd_dispatch(commands, x, y, z);
            }
        };
        let shader = vk::STAGE_COMPUTE_SHADER;
        let (read, written) = (vk::ACCESS_SHADER_READ, vk::ACCESS_SHADER_WRITE);
        let cleared = (vk::STAGE_TRANSFER, vk::ACCESS_TRANSFER_WRITE);
        match step {
            // SAFETY: the caller sees to it.
            Step::Clear => unsafe {
                // The band before used the same dye.
                barrier(commands, (shader, written), cleared);
                vk::cmd_fill_buffer(commands, self.dye.handle, 0, vk::WHOLE_SIZE, 0);
                barrier(commands, cleared, (shader, read | written));
            },
            // These need no barriers in between, as every slab has dye of its own.
            Step::Develop { layer, slab, stamping } => {
                let [x, y] = shape.groups;
                dispatch(self.gpu.slab(stamping), [x, y, 1], Push { layer, first_slab: slab });
            }
            Step::Scan(layer) => {
                // SAFETY: the caller sees to it.
                unsafe { barrier(commands, (shader, written), (shader, read)) };
                let [x, y] = [shape.width, shape.height].map(|side| side.div_ceil(SCAN_SIDE));
                dispatch(self.gpu.scan, [x, y, 1], Push { layer, first_slab: 0 });
                // The fence alone doesn't show the processor what the shaders wrote.
                let host = (vk::STAGE_HOST, vk::ACCESS_HOST_READ);
                // SAFETY: the caller sees to it.
                unsafe { barrier(commands, (shader, written), host) };
            }
        }
    }
}

/// What the GPU does for each band of a photo.
fn steps(packed: &Packed) -> Vec<Step> {
    let mut steps = Vec::new();
    for layer in 0..3 {
        steps.push(Step::Clear);
        for (slab, stamping) in (0..).zip(packed.slabs(layer as usize)) {
            steps.push(Step::Develop { layer, slab, stamping });
        }
        steps.push(Step::Scan(layer));
    }
    steps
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

impl Drop for Bench {
    fn drop(&mut self) {
        let started = Instant::now();
        for at in 0..PLACES {
            let patience = if self.abandoned { Duration::ZERO } else { STUCK };
            // Any other failure than a lost GPU leaves the place busy.
            let _ = self.wait(at, patience.saturating_sub(started.elapsed()));
        }
        if self.places.iter().any(|place| place.busy) {
            // The GPU may still write to this memory at any time, so it can never be freed.
            super::give_up("it never finished");
            mem::forget(self.gpu.clone());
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
            self.dye.free(device);
        }
    }
}
