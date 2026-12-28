//! What a GPU does to develop [`Clouds`] with `clouds.comp`. Whoever runs that brings their own Vulkan or
//! OpenGL ES, as nothing here needs unsafe code.
//!
//! The shaders read [`Clouds::tables`] and the words of an [`Exposure`](super::Exposure), and need a buffer of
//! [`Clouds::scratch_words`] to themselves. Their output is one sum for each pixel of the area, row by row,
//! the whole red layer first, then the green and the blue one.
//!
//! Each [`Program`] is compiled for one grid of one format, as a GPU takes twice as long to read the same off the
//! tables.

use super::emulsion::POPULATIONS;
use super::tables::{
    AT_APERTURE_REACH, AT_COARSE_SHAPES, AT_FINE_SHAPES, AT_KIND, AT_LAYERS, AT_REACH, AT_SAMPLES,
    AT_SHAPES, AT_STRAY_REACH, COARSE, HEAD_WORDS, LAYER_WORDS, MOST_TILE, SHAPE_WORDS, SIDE,
};
use super::{BIAS, Clouds, HEADER_WORDS, coarse_grid, coarse_room};
use crate::grain::Region;

/// The shader as it is, without a version. `PASS` has to be defined, as the number of a [`Pass`]. OpenGL ES also
/// wants `LANES`, the invocations in a workgroup, and all [`CONSTANTS`].
pub const SHADER: &str = include_str!("clouds.comp");

/// How many of the first words of [`Clouds::tables`] and of the exposure the shaders also want as uniform
/// buffers, which follow the storage buffers. These have no more than any GPU takes.
pub const UNIFORM_WORDS: [usize; 2] = [HEAD_WORDS, HEADER_WORDS];
const _: () = assert!(
    4 * HEAD_WORDS <= 16384 && HEAD_WORDS.is_multiple_of(4) && HEADER_WORDS.is_multiple_of(4)
);

/// Cells that a dispatch develops at most, about. The screen can only have the GPU between two of them.
const SLICE: u64 = 6_000_000;

/// One of the programs that `clouds.comp` holds.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Pass {
    /// Draws the wide clouds of a layer.
    Coarse = 0,
    /// Adds the others and lets light through.
    Fine = 1,
    Scan = 2,
}

/// The names in the shader of what a [`Program`] is compiled for. In SPIR-V they are
/// specialization constants, which count on from 1 in this order. 0 is for the invocations in a workgroup. Have
/// [`freeze`](super::spirv::freeze) set them.
pub const CONSTANTS: [&str; 3 + 2 * POPULATIONS] = [
    "SAMPLES",
    "SHAPES_AT",
    "SHAPES",
    "REACH_0",
    "REACH_1",
    "REACH_2",
    "REACH_3",
    "REACH_4",
    "REACH_5",
    "KIND_0",
    "KIND_1",
    "KIND_2",
    "KIND_3",
    "KIND_4",
    "KIND_5",
];

/// One of the programs for a format: a pass, and the values of its [`CONSTANTS`].
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Program {
    pub pass: Pass,
    pub constants: [u32; CONSTANTS.len()],
}

/// How many programs a format takes: two for each layer, and the scan.
pub const PROGRAMS: usize = 7;

/// A part of the work on one layer.
#[derive(Clone, Copy, Debug)]
pub struct Dispatch {
    /// Its place in [`Clouds::programs`].
    pub program: usize,
    pub layer: u32,
    /// The row of workgroups that this begins with.
    pub first_row: u32,
    /// Workgroups across and down.
    pub groups: [u32; 2],
    /// Whether it needs what came before, or is only the next part of the same pass.
    pub waits: bool,
}

/// The [`Clouds::programs`] for these tables.
pub(super) fn programs(tables: &[u32]) -> [Program; PROGRAMS] {
    std::array::from_fn(|at| {
        let (pass, shapes_at, blurs) = match at {
            0..6 => {
                let layer = AT_LAYERS + at % 3 * LAYER_WORDS;
                let count = |at: usize| tables[layer + at] as usize;
                let wide = count(AT_COARSE_SHAPES);
                let (pass, first, count) = match at {
                    0..3 => (Pass::Coarse, 0, wide),
                    _ => (Pass::Fine, wide, count(AT_FINE_SHAPES)),
                };
                let shapes_at = layer + AT_SHAPES + first * SHAPE_WORDS;
                let shapes = tables[shapes_at..].chunks(SHAPE_WORDS).take(count);
                (pass, shapes_at, shapes.map(|shape| [shape[AT_REACH], shape[AT_KIND]]).collect())
            }
            _ => {
                let blurs = [AT_APERTURE_REACH, AT_STRAY_REACH].map(|at| [tables[at], 0]);
                (Pass::Scan, 0, blurs.to_vec())
            }
        };
        let mut constants = [0; CONSTANTS.len()];
        constants[..3].copy_from_slice(&[tables[AT_SAMPLES], shapes_at as u32, blurs.len() as u32]);
        for (shape, [reach, kind]) in blurs.into_iter().enumerate() {
            constants[3 + shape] = reach;
            constants[3 + POPULATIONS + shape] = kind;
        }
        Program { pass, constants }
    })
}

impl Clouds {
    pub fn tables(&self) -> &[u32] {
        &self.tables.words
    }

    /// Words that the shaders keep between two passes, for any area of up to this size.
    pub fn scratch_words(&self, width: u32, height: u32) -> usize {
        let held = [width, height].map(|side| side + 2 * self.tables.scan_reach);
        let [across, down] = coarse_room(self.samples(), held).map(|cells| cells as usize);
        across * down + held[0] as usize * held[1] as usize
    }

    /// All that a [`Dispatch`] can run. They are the same for every photo of a format.
    pub fn programs(&self) -> [Program; PROGRAMS] {
        self.tables.programs
    }

    /// All that has to be done for `area`, in this order.
    pub fn plan(&self, area: Region) -> Vec<Dispatch> {
        let samples = self.samples();
        let scan = self.tables.scan_reach;
        let held = [area.width, area.height].map(|side| side + 2 * scan);
        let origin = [area.x, area.y].map(|at| at + BIAS - scan);
        let cells = coarse_grid(samples, origin, held).1;
        let mut plan = Vec::new();
        for layer in 0..3 {
            for (program, size) in
                [(layer, cells), (3 + layer, held), (6, [area.width, area.height])]
            {
                let Program { pass, constants } = self.tables.programs[program];
                let inner = SIDE - 2 * constants[3..][..POPULATIONS].iter().sum::<u32>();
                let tile =
                    if pass == Pass::Fine { (inner / samples).min(MOST_TILE) } else { inner };
                let [across, down] = size.map(|side| side.div_ceil(tile));
                let row = u64::from(across) * u64::from(SIDE * SIDE);
                let rows = (SLICE / row).max(1) as u32;
                for first_row in (0..down).step_by(rows as usize) {
                    let groups = [across, rows.min(down - first_row)];
                    plan.push(Dispatch {
                        program,
                        layer: layer as u32,
                        first_row,
                        groups,
                        waits: first_row == 0,
                    });
                }
            }
        }
        const { assert!(COARSE == 3, "the shader blends thirds") };
        plan
    }
}
