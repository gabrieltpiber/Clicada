//! The gain maps in a DNG's opcode lists. Other corrections are skipped or refused.

use std::ops::Range;

use super::tiff::{Directory, Source, Tag};
use crate::error::{Result, collect, ensure, refuse};

const OPTIONAL: i32 = 1;
const GAIN_MAP: i32 = 9;

/// Real lists hold a few. Each gain map costs memory and time for every row, so the count is
/// bounded.
const MAX_OPCODES: i32 = 64;

/// Named from opcode 1 on.
const OPCODE_NAMES: [&str; 14] = [
    "WarpRectilinear",
    "WarpFisheye",
    "FixVignetteRadial",
    "FixBadPixelsConstant",
    "FixBadPixelsList",
    "TrimBounds",
    "MapTable",
    "MapPolynomial",
    "GainMap",
    "DeltaPerRow",
    "DeltaPerColumn",
    "ScalePerRow",
    "ScalePerColumn",
    "WarpRectilinear2",
];

impl<S: Source> Directory<'_, S> {
    /// The gain maps to apply to the normalized mosaic of `width` x `height`, in order.
    ///
    /// Other corrections are skipped when the file marks them optional, as Camera2 does for its
    /// lens warp and hot pixels, and refused otherwise. A gain map in another list is also refused,
    /// since skipping it would leave visible shading.
    pub fn gain_maps(&self, width: usize, height: usize) -> Result<Vec<GainMap>> {
        let mut maps = Vec::new();
        for list in [Tag::OpcodeList1, Tag::OpcodeList2, Tag::OpcodeList3] {
            let Some(data) = self.bytes(list)? else { continue };
            for Opcode { id, optional, data } in opcodes(list, &data)? {
                if id == GAIN_MAP && matches!(list, Tag::OpcodeList2) {
                    maps.push(GainMap::new(data, width, height)?);
                } else if id == GAIN_MAP || !optional {
                    refuse!("The DNG needs {} in {list}, which isn't supported.", name(id));
                }
            }
        }
        Ok(maps)
    }
}

fn name(opcode: i32) -> String {
    let index = usize::try_from(opcode).ok().and_then(|opcode| opcode.checked_sub(1));
    match index.and_then(|index| OPCODE_NAMES.get(index)) {
        Some(name) => name.to_string(),
        None => format!("correction {opcode}"),
    }
}

struct Opcode<'a> {
    id: i32,
    optional: bool,
    data: &'a [u8],
}

/// Reads a whole list before any of it is applied.
fn opcodes(list: Tag, data: &[u8]) -> Result<Vec<Opcode<'_>>> {
    let mut data = Reader(data);
    let Some(count) = data.int() else { refuse!("{list} is damaged.") };
    ensure!(
        (0..=MAX_OPCODES).contains(&count),
        "{list} holds {count} corrections. At most {MAX_OPCODES} are supported."
    );
    let opcodes: Option<Vec<_>> = (0..count).map(|_| data.opcode()).collect();
    match opcodes {
        Some(opcodes) => Ok(opcodes),
        None => refuse!("{list} is damaged."),
    }
}

/// Takes numbers off the front. Opcode lists are big-endian whatever the byte order of the file.
struct Reader<'a>(&'a [u8]);

impl<'a> Reader<'a> {
    fn take<const N: usize>(&mut self) -> Option<[u8; N]> {
        let (bytes, rest) = self.0.split_first_chunk()?;
        self.0 = rest;
        Some(*bytes)
    }

    fn int(&mut self) -> Option<i32> {
        self.take().map(i32::from_be_bytes)
    }

    fn double(&mut self) -> Option<f64> {
        self.take().map(f64::from_be_bytes)
    }

    fn opcode(&mut self) -> Option<Opcode<'a>> {
        let id = self.int()?;
        let _introduced_in = self.int()?;
        let flags = self.int()?;
        let size = usize::try_from(self.int()?).ok()?;
        let (data, rest) = self.0.split_at_checked(size)?;
        self.0 = rest;
        Some(Opcode { id, optional: flags & OPTIONAL != 0, data })
    }
}

/// The fields of a GainMap opcode that precede its gains, in their order.
struct Header {
    top: i32,
    left: i32,
    bottom: i32,
    right: i32,
    plane: i32,
    planes: i32,
    row_pitch: i32,
    column_pitch: i32,
    rows: i32,
    columns: i32,
    row_spacing: f64,
    column_spacing: f64,
    row_origin: f64,
    column_origin: f64,
    grid_planes: i32,
}

impl Header {
    fn read(data: &mut Reader) -> Option<Self> {
        Some(Self {
            top: data.int()?,
            left: data.int()?,
            bottom: data.int()?,
            right: data.int()?,
            plane: data.int()?,
            planes: data.int()?,
            row_pitch: data.int()?,
            column_pitch: data.int()?,
            rows: data.int()?,
            columns: data.int()?,
            row_spacing: data.double()?,
            column_spacing: data.double()?,
            row_origin: data.double()?,
            column_origin: data.double()?,
            grid_planes: data.int()?,
        })
    }
}

/// One GainMap opcode: a coarse grid of gains spread over the active area, applied to some of its
/// sites.
pub struct GainMap {
    affected_rows: Range<usize>,
    row_pitch: usize,
    left: usize,
    column_pitch: usize,
    rows: GridAxis,
    /// How many gains a row of the grid holds.
    columns: usize,
    gains: Vec<f32>,
    /// For each affected column, the grid column before it and how far it lies towards the next.
    sites: Vec<(usize, f32)>,
}

impl GainMap {
    fn new(data: &[u8], width: usize, height: usize) -> Result<Self> {
        let mut data = Reader(data);
        let Some(header) = Header::read(&mut data) else { refuse!("A GainMap is damaged.") };
        ensure!(
            (0..header.bottom).contains(&header.top)
                && (0..header.right).contains(&header.left)
                && header.plane == 0
                && header.planes >= 1
                && header.row_pitch >= 1
                && header.column_pitch >= 1,
            "A GainMap covers an area that isn't supported."
        );
        let affected_rows = header.top as usize..height.min(header.bottom as usize);
        let affected_columns = header.left as usize..width.min(header.right as usize);
        let column_pitch = header.column_pitch as usize;

        let rows = GridAxis::new(header.rows, header.row_spacing, header.row_origin, height)?;
        let columns =
            GridAxis::new(header.columns, header.column_spacing, header.column_origin, width)?;
        let (gains, rest) = data.0.as_chunks();
        ensure!(
            header.grid_planes == 1
                && rows.points.checked_mul(columns.points) == Some(gains.len())
                && rest.is_empty(),
            "A GainMap has a grid that isn't supported."
        );
        let gains = collect(gains.iter().map(|&gain| f32::from_be_bytes(gain)))?;
        ensure!(
            gains.iter().all(|gain| *gain >= 0.0 && gain.is_finite()),
            "A GainMap has a gain that is out of range."
        );

        let sites = collect(affected_columns.clone().step_by(column_pitch).map(|column| {
            let position = columns.position(column);
            let before = position as usize;
            (before, (position - before as f64) as f32)
        }))?;
        Ok(Self {
            affected_rows,
            row_pitch: header.row_pitch as usize,
            left: affected_columns.start,
            column_pitch,
            rows,
            columns: columns.points,
            gains,
            sites,
        })
    }

    /// How much scratch [`apply`](Self::apply) needs: a row of the grid, whose last gain is repeated to
    /// close the final cell.
    pub fn line(&self) -> usize {
        self.columns + 1
    }

    /// Multiplies the affected sites of active row `y` in `row`, clipping at white.
    pub fn apply(&self, y: usize, scratch: &mut [f32], row: &mut [f32]) {
        let affected = &self.affected_rows;
        if !affected.contains(&y) || !(y - affected.start).is_multiple_of(self.row_pitch) {
            return;
        }

        let position = self.rows.position(y);
        let above = position as usize;
        let below = (above + 1).min(self.rows.points - 1);
        let towards = (position - above as f64) as f32;
        // The grid interpolated to this row.
        let line = &mut scratch[..self.line()];
        let gains = |line: usize| &self.gains[line * self.columns..][..self.columns];
        for ((gain, above), below) in line.iter_mut().zip(gains(above)).zip(gains(below)) {
            *gain = above * (1.0 - towards) + below * towards;
        }
        line[self.columns] = line[self.columns - 1];

        let affected = row.iter_mut().skip(self.left).step_by(self.column_pitch);
        for (light, &(before, fraction)) in affected.zip(&self.sites) {
            let start = line[before];
            let gain = start + (line[before + 1] - start) * fraction;
            // A huge gain could turn light below black infinite, and a later map that into NaN.
            *light = (*light * gain).clamp(f32::MIN, 1.0);
        }
    }
}

/// Grid points along one side of the active area, where spacing and origin are fractions of its
/// extent.
struct GridAxis {
    points: usize,
    spacing: f64,
    origin: f64,
    extent: f64,
}

impl GridAxis {
    fn new(points: i32, spacing: f64, origin: f64, extent: usize) -> Result<Self> {
        ensure!(
            points == 1 || points > 1 && spacing > 0.0 && spacing.is_finite() && origin.is_finite(),
            "A GainMap has a grid that isn't supported."
        );
        Ok(Self { points: points as usize, spacing, origin, extent: extent as f64 })
    }

    /// Where the centre of `site` falls between grid points. Sites beyond the grid take its edge.
    fn position(&self, site: usize) -> f64 {
        if self.points == 1 {
            return 0.0;
        }
        let along = (site as f64 + 0.5) / self.extent;
        ((along - self.origin) / self.spacing).clamp(0.0, self.points as f64 - 1.0)
    }
}
