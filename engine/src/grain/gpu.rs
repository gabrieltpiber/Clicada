//! Lays out the grain kernel's inputs for its compute shaders, which return the same sums as
//! [`Developer`](super::Developer): `slab.comp` develops the slabs of one layer and `scan.comp`
//! stacks them. Whoever runs them brings their own Vulkan, as nothing here needs unsafe code.
//!
//! They read [`Packed::tables`] and what [`Packed::dispatch`] writes, as storage buffers of `u32`.
//! Their output is one sum for each pixel of the area, row by row, with the whole red layer first,
//! then the green and the blue one. The constants here are repeated there.

use std::iter;

use super::block::mirror;
use super::film::{PHASES, PIXEL_PHASES, Scale};
use super::tables::{BANDS, Counts, SLAB_WEIGHTS, Stamps, Transmittance};
use super::{ClassTables, Grain, Latent, Region};
use crate::error::{Result, collect};
use crate::stock::SLABS;

/// Words of dye that `slab.comp` needs for each pixel of an area, for all slabs of one layer. They must
/// be zero before it develops a layer.
pub const DYE_WORDS: usize = 16 * 2 * 4;
/// Pixels along the sides of what a workgroup of `scan.comp` scans.
pub const SCAN_SIDE: u32 = 16;
/// The clouds that [`Stamping::Direct`] is for, in words of dye. Its code has room for no more than two
/// across. The limit on all of them is only about speed, as measured on an Adreno 740.
const DIRECT_ACROSS: u32 = 2;
const DIRECT_WORDS: u32 = 6;

/// Cells along a side of what a workgroup of `slab.comp` develops.
const GROUP_CELLS: u32 = 2;
/// Pixels along the exposure that a workgroup has room for.
const LIMIT_SIDE: u32 = 16;
/// Samples in a word of dye, across and down.
const WORD: [u32; 2] = [8, 4];

/// Words of an input before the codes: the size of the area, where the codes of each layer are, and the
/// cells of each class.
const HEADER_WORDS: usize = 8 + 9 * 8;

const CLASSES_AT: usize = 8;
const CLASS_WORDS: usize = 32;
const TABLES_AT: usize = CLASSES_AT + 9 * CLASS_WORDS + 3 * 256;

// The shaders pack the counts of so many slabs into six planes and two slabs of dye.
const _: () = assert!(SLABS[0] == 2 && SLABS[1] == 4 && SLABS[2] == 10);
// Each slab has two words of dye across a pixel and four down.
const _: () = assert!(DYE_WORDS == (SLABS[0] + SLABS[1] + SLABS[2]) * 2 * 4);

/// The two ways that `slab.comp` can be compiled. They leave the same dye.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Stamping {
    /// With `MODE_DIRECT`, for small clouds.
    Direct,
    /// With `MODE_QUEUED`, for clouds of any size.
    Queued,
}

/// The crystals of one photograph, ready for the shader.
pub struct Packed {
    /// The shader's tables, the same for every dispatch.
    pub tables: Vec<u32>,
    grain: Grain,
    /// Pixels from the corner of the space that phases count in to the area.
    margin: u32,
    /// For the crystals of each layer, fastest first.
    stamping: [[Stamping; 3]; 3],
}

/// What the shaders get for one area. All its memory is there from the start, so that running out of it
/// can't stop a photo halfway.
pub struct Input {
    words: Vec<u32>,
    /// A row of codes on its way into `words`.
    line: Vec<u16>,
    room: usize,
}

impl Input {
    /// What the last [dispatch](Packed::dispatch) wrote.
    pub fn words(&self) -> &[u32] {
        &self.words
    }

    /// The most [words](Self::words) there can be.
    pub fn room(&self) -> usize {
        self.room
    }
}

impl Packed {
    /// # Panics
    ///
    /// If the cells of a workgroup touch more pixels than the shader has room for. No frame of up to
    /// 8192 pixels does that.
    pub fn new(grain: &Grain) -> Result<Self> {
        let grain = Grain {
            frame: grain.frame,
            key: grain.key,
            scale: grain.scale,
            layers: grain.layers.clone(),
        };
        let scale = grain.scale;
        let margin = grain.reach() + scale.cell_pixels();
        assert!(group_pixels(scale) <= LIMIT_SIDE, "the frame is too large for a workgroup");

        let mut tables = vec![0; TABLES_AT];
        tables[..4].copy_from_slice(&[scale.fixed(), grain.key[0], grain.key[1], margin]);
        let mut stamping = [[Stamping::Queued; 3]; 3];
        for (at, layer) in grain.layers.iter().enumerate() {
            let through = CLASSES_AT + 9 * CLASS_WORDS + at * 256;
            tables[through..][..256].copy_from_slice(&transmittance(&layer.transmittance));
            for (speed, class) in layer.classes.iter().enumerate() {
                let (words, way) = pack_class(&mut tables, class, first_slab(speed))?;
                stamping[at][speed] = way;
                let start = CLASSES_AT + (at * 3 + speed) * CLASS_WORDS;
                tables[start..][..words.len()].copy_from_slice(&words);
            }
        }
        Ok(Self { tables, grain, margin, stamping })
    }

    /// The frame that the crystals lie on.
    pub fn frame(&self) -> Region {
        self.grain.frame
    }

    /// How far outside an area the latent can be needed to develop it, in pixels.
    pub fn reach(&self) -> u32 {
        self.grain.reach()
    }

    /// Room for what [`dispatch`](Self::dispatch) writes for any area of up to this size.
    pub fn input(&self, width: u32, height: u32) -> Result<Input> {
        let room = self.input_words(width, height);
        let (mut words, mut line) = (Vec::new(), Vec::new());
        words.try_reserve_exact(room)?;
        line.try_reserve_exact((width + 2 * self.reach()) as usize)?;
        Ok(Input { words, line, room })
    }

    /// How many words an area of this size takes. No smaller one takes more.
    fn input_words(&self, width: u32, height: u32) -> usize {
        let codes = self.grain.layers.iter().map(|layer| {
            let reach = layer.reach();
            codes_stride(width, reach) as usize * (height + 2 * reach) as usize
        });
        HEADER_WORDS + codes.sum::<usize>()
    }

    /// How `slab.comp` develops each slab of a layer, the red one being 0. A dispatch develops as many
    /// slabs as it is workgroups deep. No two slabs share any dye.
    pub fn slabs(&self, layer: usize) -> impl Iterator<Item = Stamping> {
        self.stamping[layer]
            .into_iter()
            .zip(SLABS)
            .flat_map(|(it, count)| iter::repeat_n(it, count))
    }

    /// Replaces `input` with what the shaders need to develop `area` of the red, green and blue layer.
    /// Returns how many workgroups of `slab.comp` that takes across and down.
    ///
    /// # Panics
    ///
    /// If `area` is empty, leaves the frame or is larger than `input` has room for, or a latent does not
    /// hold the layer's [window](Grain::window).
    pub fn dispatch(&self, latents: [Latent; 3], area: Region, input: &mut Input) -> [u32; 2] {
        let grain = &self.grain;
        for (layer, latent) in grain.layers.iter().zip(&latents) {
            let window = grain.window_of(layer, area);
            assert!(latent.region.contains(&window), "the latent does not cover {window:?}");
        }
        let words = self.input_words(area.width, area.height);
        let across = (area.width + 2 * self.reach()) as usize;
        let Input { words: input, line, room } = input;
        assert!(words <= *room && across <= line.capacity(), "no room for {area:?}");
        input.clear();

        input.extend([area.width, area.height, 0, 0, 0, 0, 0, 0]);
        let mut groups = [0; 2];
        for class in grain.layers.iter().flat_map(|layer| &layer.classes) {
            let sides = [(area.x, area.width), (area.y, area.height)];
            for (groups, (start, size)) in groups.iter_mut().zip(sides) {
                let cells = self.cells(class, start, size);
                *groups = cells[1].div_ceil(GROUP_CELLS).max(*groups);
                input.extend(cells);
            }
        }
        for (at, (layer, latent)) in grain.layers.iter().zip(&latents).enumerate() {
            let reach = layer.reach();
            let stride = codes_stride(area.width, reach);
            input[2 + 2 * at] = input.len() as u32;
            input[3 + 2 * at] = stride | reach << 16;
            pack_codes(input, line, latent, area, grain.frame, reach);
        }
        debug_assert_eq!(input.len(), words);
        groups
    }

    /// The cells along one axis whose crystals can reach the `size` pixels from `start` on: the
    /// first, how many, and where the first one starts.
    fn cells(&self, class: &ClassTables, start: u32, size: u32) -> [u32; 4] {
        let scale = self.grain.scale;
        let phases = |pixel: i64| pixel * i64::from(PIXEL_PHASES);
        let reach = i64::from(class.stamps.reach() * PHASES);
        let start = i64::from(start);
        let first = scale.cell_at(phases(start) - reach);
        let last = scale.cell_at(phases(start + i64::from(size)) + reach);
        let edge = scale.cell_edge(first) - (phases(start - i64::from(self.margin)) << 32);
        debug_assert!(edge >= 0, "a cell starts before the margin");
        [first as u32, (last - first + 1) as u32, edge as u32, (edge >> 32) as u32]
    }
}

/// The most pixels that the cells of a workgroup can touch along an axis.
fn group_pixels(scale: Scale) -> u32 {
    let pixel = u64::from(PIXEL_PHASES) << 32;
    // From the near edge to the furthest crystal. Where the edge lies in its pixel can add one.
    let phases = scale.place(scale.cell_edge(GROUP_CELLS as i32 - 1), 0xFFFF) as u64;
    phases.div_ceil(pixel) as u32 + 1
}

/// The first slab with crystals of a speed, the fastest being 0.
fn first_slab(speed: usize) -> u32 {
    SLABS[..speed].iter().sum::<usize>() as u32
}

/// Words in a row of codes for so many pixels, with `reach` pixels on either side.
fn codes_stride(width: u32, reach: u32) -> u32 {
    (width + 2 * reach).div_ceil(2)
}

/// Adds the tables of `class`. Returns the words that describe it and how its clouds are stamped.
fn pack_class(
    tables: &mut Vec<u32>,
    class: &ClassTables,
    first_slab: u32,
) -> Result<(Vec<u32>, Stamping)> {
    let half_widths = half_widths(&class.stamps)?;
    let furthest = half_widths[0];
    // The tables of the processor would take gigabytes before that.
    assert!(furthest <= u32::from(u16::MAX), "a cloud is too large to pack");
    let [across, down] = cloud_words(furthest);
    let half_widths_at = tables.len() as u32;
    tables.try_reserve(half_widths.len() + (1 << 16))?;
    tables.extend(pack_half_widths(&half_widths));

    let development = tables.len() as u32;
    tables.extend((0..=u16::MAX).map(|code| class.development.limit(code)));

    let reach = class.stamps.reach().div_ceil(super::SAMPLES);
    let mut words = vec![first_slab, reach, furthest, across, down, half_widths_at, development];
    for band in 0..BANDS {
        words.push(tables.len() as u32);
        pack_counts(tables, &class.counts, band)?;
    }
    Ok((words, stamping_of([across, down])))
}

/// Where to look for a word's count, by its high byte, and then the cumulative probabilities.
fn pack_counts(tables: &mut Vec<u32>, counts: &Counts, band: u32) -> Result<()> {
    tables.try_reserve(257 + counts.in_band(band).len())?;
    tables.extend((0..256).map(|high| counts.select(band, high << 24)));
    tables.push(counts.select(band, u32::MAX));
    tables.extend(counts.in_band(band));
    Ok(())
}

/// How many phases a cloud reaches to either side, for every distance in phases above or below its
/// centre. The first one is also the furthest distance that it covers.
///
/// These say the same as [`Stamps`]: samples and centres lie on whole phases, so the square of the
/// distance between them is a whole number, and rounding the square of the radius down changes
/// nothing.
fn half_widths(stamps: &Stamps) -> Result<Vec<u32>> {
    let square = (stamps.radius_phases * stamps.radius_phases) as u64;
    let distances = 0..square.isqrt() as u32 + 1;
    collect(distances.map(|down| (square - u64::from(down).pow(2)).isqrt() as u32))
}

/// Two half widths to a word, the first one in the low half.
fn pack_half_widths(half_widths: &[u32]) -> impl Iterator<Item = u32> {
    half_widths.chunks(2).map(|pair| pair[0] | pair.get(1).map_or(0, |second| second << 16))
}

/// The most words of dye, across and down, that a cloud can touch if it reaches `furthest` phases.
/// They start with the word that holds the first sample in reach.
fn cloud_words(furthest: u32) -> [u32; 2] {
    WORD.map(|samples| {
        let word = samples * PHASES;
        // Moved by whole words, so that nothing is negative.
        let shift = furthest.next_multiple_of(word);
        let touched = (shift..shift + word)
            .map(|centre| (centre + furthest) / word + 1 - (centre - furthest + PHASES - 1) / word);
        touched.max().unwrap_or(0)
    })
}

/// For clouds of so many [words](cloud_words).
fn stamping_of([across, down]: [u32; 2]) -> Stamping {
    let small = across <= DIRECT_ACROSS && across * down <= DIRECT_WORDS;
    if small { Stamping::Direct } else { Stamping::Queued }
}

/// Transmittance by the shader's own count: slow slabs, 11 for each medium one, and a bit for each
/// of the two fast ones from 64 up.
fn transmittance(table: &Transmittance) -> [u32; 256] {
    std::array::from_fn(|code| {
        let (stacked, fast) = (code % 64, (code >> 6).count_ones() as usize);
        let slabs = [fast, stacked / (SLABS[2] + 1), stacked % (SLABS[2] + 1)];
        let index: usize = slabs.iter().zip(SLAB_WEIGHTS).map(|(n, weight)| n * weight).sum();
        // Six planes could hold more than the 54 that slabs add up to.
        if slabs[1] > SLABS[1] { 0 } else { table.through(index as u8) }
    })
}

/// Adds the codes of `area` and `reach` pixels around it, mirrored where the frame ends. Every row
/// starts with a new word, which holds the left one of two codes in its low half. Each one is put
/// together in `line` first.
fn pack_codes(
    input: &mut Vec<u32>,
    line: &mut Vec<u16>,
    latent: &Latent,
    area: Region,
    frame: Region,
    reach: u32,
) {
    let side = i64::from(reach);
    let (left, right) = (i64::from(area.x), i64::from(area.x + area.width));
    let inside = (left - side).max(0)..(right + side).min(i64::from(frame.width));
    for y in i64::from(area.y) - side..i64::from(area.y + area.height) + side {
        let codes = latent.row(mirror(y, frame.height));
        let held = |x: i64| (x - i64::from(latent.region.x)) as usize;
        let mirrored = |x: i64| codes[held(i64::from(mirror(x, frame.width)))];
        line.clear();
        line.extend((left - side..inside.start).map(mirrored));
        line.extend_from_slice(&codes[held(inside.start)..held(inside.end)]);
        line.extend((inside.end..right + side).map(mirrored));
        let (pairs, last) = line.as_chunks::<2>();
        input.extend(pairs.iter().map(|&[low, high]| u32::from(low) | u32::from(high) << 16));
        input.extend(last.iter().map(|&code| u32::from(code)));
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::grain::{COARSEST, Layer, MEDIUM_COARSENESS, SAMPLES, SUPER16_COARSENESS};
    use crate::stock::N500T;

    const FRAME: [u32; 2] = [4064, 3044];
    const LAYERS: [Layer; 3] = [Layer::Red, Layer::Green, Layer::Blue];

    #[test]
    fn has_room_for_the_frames_it_promises() {
        let formats = [COARSEST, SUPER16_COARSENESS, MEDIUM_COARSENESS].map(|by| N500T.coarser(by));
        for stock in [N500T].into_iter().chain(formats) {
            for (width, height) in
                [(1000, 600), (3000, 2000), (4064, 3044), (3044, 4064), (8192, 8192)]
            {
                Packed::new(&Grain::new(&stock, 1, width, height).unwrap()).unwrap();
            }
        }
    }

    /// A direct stamp reaches no further than two words.
    #[test]
    fn stamps_only_small_clouds_directly() {
        for (stock, queued) in [(N500T, 4), (N500T.coarser(SUPER16_COARSENESS), 7)] {
            let grain = Grain::new(&stock, 1, FRAME[0], FRAME[1]).unwrap();
            let packed = Packed::new(&grain).unwrap();
            let mut classes = 0;
            for (at, layer) in grain.layers.iter().enumerate() {
                let slabs: Vec<Stamping> = packed.slabs(at).collect();
                assert_eq!(slabs.len(), SLABS.iter().sum::<usize>());
                for (speed, class) in layer.classes.iter().enumerate() {
                    let own = &slabs[first_slab(speed) as usize..][..SLABS[speed]];
                    assert!(own.iter().all(|&it| it == own[0]), "{own:?}");
                    let [across, _] = cloud_words(half_widths(&class.stamps).unwrap()[0]);
                    match own[0] {
                        Stamping::Direct => assert!(across <= 2),
                        Stamping::Queued => classes += 1,
                    }
                }
            }
            assert_eq!(classes, queued);
        }
    }

    /// As many as in `select_count` of the shader.
    fn select(packed: &[u32], word: u32) -> u32 {
        let (guide, cumulative) = packed.split_at(257);
        let [low, high] = [0, 1].map(|next| guide[(word >> 24) as usize + next]);
        let between = &cumulative[low as usize..high as usize];
        low + between.partition_point(|&cumulative| cumulative <= word) as u32
    }

    #[test]
    fn selects_the_same_counts() {
        let medium = N500T.coarser(MEDIUM_COARSENESS);
        for (stock, side) in [(N500T, 1000), (N500T, 4064), (N500T, 8192), (medium, 3060)] {
            let grain = Grain::new(&stock, 1, side, side).unwrap();
            for class in grain.layers.iter().flat_map(|layer| &layer.classes) {
                for band in 0..BANDS {
                    let mut packed = Vec::new();
                    pack_counts(&mut packed, &class.counts, band).unwrap();
                    let steps = class.counts.in_band(band).iter().copied();
                    let bytes = (0..256).map(|high| high << 24);
                    for word in steps.chain(bytes).chain([u32::MAX]) {
                        for word in [word.saturating_sub(1), word, word.saturating_add(1)] {
                            let count = class.counts.select(band, word);
                            assert_eq!(select(&packed, word), count, "{word:#x} in band {band}");
                        }
                    }
                }
            }
        }
    }

    #[test]
    fn lets_as_much_light_through_as_the_same_slabs() {
        let grain = Grain::new(&N500T, 1, FRAME[0], FRAME[1]).unwrap();
        for layer in grain.layers.iter() {
            let packed = transmittance(&layer.transmittance);
            // Each of the two fast slabs has a bit of its own.
            for fast in 0..4usize {
                for (medium, slow) in
                    (0..=4).flat_map(|medium| (0..=10).map(move |slow| (medium, slow)))
                {
                    let slabs = fast.count_ones() as usize + 3 * medium + 16 * slow;
                    let through = packed[slow + 11 * medium + 64 * fast];
                    assert_eq!(through, layer.transmittance.through(slabs as u8));
                }
            }
        }
    }

    /// Whichever cell a workgroup starts with.
    #[test]
    fn has_room_for_the_pixels_of_every_workgroup() {
        let pixel = |place: i64| (place >> 32) as u32 / PIXEL_PHASES;
        for side in 3000..=8192 {
            let scale = Scale::new(side);
            let room = group_pixels(scale);
            assert!(room <= LIMIT_SIDE, "{room} pixels at {side}");
            for cell in 0..scale.cell_at(i64::from(side * PIXEL_PHASES)) {
                let first = pixel(scale.cell_edge(cell));
                let last =
                    pixel(scale.place(scale.cell_edge(cell + GROUP_CELLS as i32 - 1), 0xFFFF));
                assert!(last - first < room, "cell {cell} at {side}");
            }
        }
    }

    /// The clouds of the smallest frame, a small one, about the smallest that gets grain, the usual one
    /// and the largest.
    fn for_all_stamps(mut check: impl FnMut(&Stamps)) {
        for stock in [1.0, SUPER16_COARSENESS, COARSEST].map(|by| N500T.coarser(by)) {
            for [width, height] in [[1, 1], [64, 48], [1008, 756], FRAME, [8192, 8192]] {
                let grain = Grain::new(&stock, 1, width, height).unwrap();
                for class in grain.layers.iter().flat_map(|layer| &layer.classes) {
                    check(&class.stamps);
                }
            }
        }
    }

    /// The most parts of a stamp, which the coarsest grain has in the largest frame.
    const PARTS: usize = 5;

    /// The rows of a stamp with all of its parts.
    fn stamp_rows(stamps: &Stamps, [x, y]: [i32; 2]) -> Vec<[u64; PARTS]> {
        let mut rows = vec![[0; PARTS]; (stamps.reach() + stamps.before) as usize];
        for part in 0..stamps.parts {
            for (row, &bits) in rows.iter_mut().zip(stamps.rows(x as u32, y as u32, part)) {
                row[part] = bits;
            }
        }
        rows
    }

    /// `half_width` of the shader.
    fn half_width(packed: &[u32], distance: i32) -> i32 {
        ((packed[distance as usize >> 1] >> ((distance & 1) << 4)) & 0xFFFF) as i32
    }

    /// Samples from the first to the last one that a cloud covers in a row, as the shader finds
    /// them.
    fn covered(packed: &[u32], furthest: i32, x: i32, distance: i32) -> Option<[i32; 2]> {
        if distance > furthest {
            return None;
        }
        let half_width = half_width(packed, distance);
        let [from, to] = [(x - half_width + 31) >> 5, (x + half_width) >> 5];
        (from <= to).then_some([from, to])
    }

    #[test]
    fn half_widths_cover_the_samples_of_every_stamp() {
        for_all_stamps(|stamps| {
            let half_widths = half_widths(stamps).unwrap();
            let furthest = half_widths[0] as i32;
            assert_eq!(half_widths.len() as i32, furthest + 1);
            let packed: Vec<u32> = pack_half_widths(&half_widths).collect();
            let (before, size) = (stamps.before as i32, (stamps.reach() + stamps.before) as i32);
            for (x, y) in (0..32).flat_map(|y| (0..32).map(move |x| (x, y))) {
                let expected = stamp_rows(stamps, [x, y]);
                // The rows next to the stamp must stay empty too.
                for row in -1..=size {
                    let distance = ((row - before) * 32 - y).abs();
                    let mut bits = [0u64; PARTS];
                    if let Some([from, to]) = covered(&packed, furthest, x, distance) {
                        assert!(from + before >= 0 && to + before < size, "outside the stamp");
                        for column in (from + before) as usize..=(to + before) as usize {
                            bits[column / 64] |= 1 << (column % 64);
                        }
                    }
                    let expected = expected.get(row as usize).copied().unwrap_or_default();
                    assert_eq!(bits, expected, "row {row} at {x},{y}");
                }
            }
        });
    }

    /// Wherever the centre lies in a word, along one axis at a time.
    #[test]
    fn cloud_words_hold_every_sample_in_reach() {
        for_all_stamps(|stamps| {
            let furthest = half_widths(stamps).unwrap()[0] as i32;
            for (samples, words) in WORD.into_iter().zip(cloud_words(furthest as u32)) {
                let (samples, words) = (samples as i32, words as i32);
                let mut most = 0;
                for centre in 0..samples * 32 {
                    let first = (centre - furthest + 31) >> (5 + samples.ilog2());
                    let near = (centre - furthest).div_euclid(32) - 1;
                    let far = (centre + furthest).div_euclid(32) + 1;
                    let reached = |sample: &i32| (sample * 32 - centre).abs() <= furthest;
                    for sample in (near..=far).filter(reached) {
                        let word = sample.div_euclid(samples) - first;
                        assert!((0..words).contains(&word), "word {word} of {words} at {centre}");
                        most = most.max(word + 1);
                    }
                }
                assert_eq!(most, words, "the shader would try words that no cloud touches");
            }
        });
    }

    /// `stamp_queue` of the shader, for centres that reach words left of and above the first one.
    #[test]
    fn stamps_whole_clouds_word_by_word() {
        for_all_stamps(|stamps| {
            let half_widths = half_widths(stamps).unwrap();
            let furthest = half_widths[0] as i32;
            let packed: Vec<u32> = pack_half_widths(&half_widths).collect();
            let [across, down] = cloud_words(furthest as u32).map(|words| words as i32);
            let before = stamps.before as i32;
            // Every column of phases in a word once and every row twice.
            for (x, y) in (0..256).map(|x| (x, x * 45 % 128)) {
                let rows = stamp_rows(stamps, [x & 31, y & 31]);
                let first = [(x - furthest + 31) >> 8, (y - furthest + 31) >> 7];
                let mut dyed = 0;
                for at in 0..across * down {
                    let word = [first[0] + at % across, first[1] + at / across];
                    let centre = [x - word[0] * 256, y - word[1] * 128];
                    let mut dye = 0u32;
                    for line in 0..4 {
                        let distance = (line * 32 - centre[1]).abs();
                        let covered = covered(&packed, furthest, centre[0], distance);
                        let Some([from, to]) = covered.map(|[from, to]| [from.max(0), to.min(7)])
                        else {
                            continue;
                        };
                        if from <= to {
                            dye |= ((0xFFu32 << from) & (0xFFu32 >> (7 - to))) << (line * 8);
                        }
                    }
                    for bit in (0..32i32).filter(|bit| dye >> bit & 1 != 0) {
                        let column = (word[0] * 8 + bit % 8 - (x >> 5) + before) as usize;
                        let row = (word[1] * 4 + bit / 8 - (y >> 5) + before) as usize;
                        assert!(rows[row][column / 64] >> (column % 64) & 1 != 0, "{x},{y}");
                        dyed += 1;
                    }
                }
                let expected: u32 = rows.as_flattened().iter().map(|bits| bits.count_ones()).sum();
                assert_eq!(dyed, expected, "{x},{y}");
            }
        });
    }

    /// The dye that `stamp_direct` of the shader leaves in the first slab of a region of so many words.
    /// Panics if an index leaves the buffer, even one that only leads to another, or if a shift has no
    /// meaning in GLSL.
    fn stamp_direct(stamps: &Stamps, blocks: [u32; 2], [x, y]: [i32; 2]) -> Vec<u32> {
        let half_widths = half_widths(stamps).unwrap();
        let packed: Vec<u32> = pack_half_widths(&half_widths).collect();
        let furthest = half_widths[0] as i32;
        let mut dye = vec![0; (blocks[0] * blocks[1]) as usize];
        let x = x + 256;
        let word = [(x - furthest + 31) >> 8, (y - furthest + 31) >> 7];
        if word[0] as u32 > blocks[0] {
            return dye;
        }
        let x = x - word[0] * 256;
        for row in word[1]..word[1] + cloud_words(furthest as u32)[1] as i32 {
            if row as u32 >= blocks[1] {
                continue;
            }
            let mut pair = [0; 2];
            for line in 0..4 {
                let distance = (row * 128 + line * 32 - y).abs();
                if distance > furthest {
                    continue;
                }
                let reach = half_width(&packed, distance);
                let [from, past] = [(x - reach + 31) >> 5, 15 - ((x + reach) >> 5)]
                    .map(|by| u32::try_from(by).unwrap());
                let [right, left] = [0xFFFFu32.checked_shl(from), 0xFFFFu32.checked_shr(past)];
                let samples = right.unwrap() & left.unwrap();
                pair[0] |= (samples & 0xFF) << (line * 8);
                pair[1] |= (samples >> 8) << (line * 8);
            }
            let at = row as u32 * blocks[0] + word[0] as u32;
            if pair[0] != 0 && word[0] > 0 {
                dye[at.checked_sub(1).unwrap() as usize] |= pair[0];
            }
            if pair[1] != 0 && (word[0] as u32) < blocks[0] {
                dye[at as usize] |= pair[1];
            }
        }
        dye
    }

    /// Over a region of one pixel and around it. Clouds from the word left of it reach its first word.
    /// The index of theirs is before the whole buffer, and an Adreno 740 lost the dye when the shader
    /// went through that one to the next.
    #[test]
    fn stamps_small_clouds_without_leaving_the_dye() {
        let side = PIXEL_PHASES as i32;
        let blocks = WORD.map(|samples| SAMPLES / samples);
        let mut from_the_left = 0;
        for_all_stamps(|stamps| {
            let furthest = half_widths(stamps).unwrap()[0];
            if stamping_of(cloud_words(furthest)) != Stamping::Direct {
                return;
            }
            let furthest = furthest as i32;
            let before = stamps.before as i32;
            // Far enough to miss the region by a word on every side.
            let around = -furthest - 256..side + furthest + 256;
            let rows = around.clone().step_by(37);
            for [x, y] in rows.flat_map(|y| around.clone().map(move |x| [x, y])) {
                let rows = stamp_rows(stamps, [x & 31, y & 31]);
                let mut expected = vec![0; (blocks[0] * blocks[1]) as usize];
                for (row, column) in (0..16).flat_map(|row| (0..16).map(move |at| (row, at))) {
                    let [right, down] = [column - (x >> 5) + before, row - (y >> 5) + before];
                    if !(0..64 * PARTS as i32).contains(&right)
                        || !(0..rows.len() as i32).contains(&down)
                    {
                        continue;
                    }
                    let bit = rows[down as usize][right as usize / 64] >> (right % 64) & 1;
                    expected[(row / 4 * 2 + column / 8) as usize] |=
                        (bit as u32) << (row % 4 * 8 + column % 8);
                }
                assert_eq!(stamp_direct(stamps, blocks, [x, y]), expected, "{x},{y}");
                from_the_left += u32::from(x - furthest + 31 < 0 && expected[0] != 0);
            }
        });
        assert!(from_the_left > 0, "no cloud came from the word left of the region");
    }

    /// `divide` of the shader, which may round its product and the inverse either way. Vulkan lets a
    /// quotient be 2.5 units in the last place off.
    #[test]
    fn finds_the_crystal_and_row_of_every_word() {
        // Crystals that the shader's queue has room for.
        const QUEUE: u32 = 192;
        let assert_exact = |up_to: u32, by: u32| {
            for (at, error) in (0..up_to).flat_map(|at| [-4.0, 0.0, 4.0].map(|error| (at, error))) {
                let inverse = 1.0 / by as f32 * (1.0 + error * f32::EPSILON);
                let quotient = (at as f32 * inverse) as i64;
                let rest = i64::from(at) - quotient * i64::from(by);
                let step = if rest < 0 { -1 } else { i64::from(rest >= i64::from(by)) };
                assert_eq!(quotient + step, i64::from(at / by), "{at} / {by}");
            }
        };
        for_all_stamps(|stamps| {
            let [across, down] = cloud_words(half_widths(stamps).unwrap()[0]);
            assert_exact(QUEUE * across * down, across * down);
            assert_exact(across * down, across);
        });
    }

    /// In a corner of the frame, where rows and columns are mirrored and cells lie outside.
    #[test]
    fn covers_what_lies_past_the_frame() {
        let grain = Grain::new(&N500T, 1, FRAME[0], FRAME[1]).unwrap();
        let packed = Packed::new(&grain).unwrap();
        let area = Region { x: FRAME[0] - 21, y: 0, width: 21, height: 18 };
        let code = |x: u32, y: u32| (x * 7 + y * 131) as u16;
        let windows = LAYERS.map(|layer| grain.window(layer, area));
        let codes = windows.map(|window| {
            let rows = window.y..window.y + window.height;
            rows.flat_map(|y| (window.x..window.x + window.width).map(move |x| code(x, y)))
                .collect::<Vec<_>>()
        });
        let latents =
            [0, 1, 2].map(|at| Latent::new(windows[at], &codes[at], windows[at].width as usize));
        // Whatever an earlier dispatch left is gone.
        let mut input = packed.input(area.width, area.height).unwrap();
        input.words.extend([7; 99]);
        let groups = packed.dispatch(latents, area, &mut input);
        let input = input.words();
        assert_eq!(groups, [4, 4]);
        let classes = grain.layers.iter().flat_map(|layer| &layer.classes);
        for (class, cells) in classes.zip(input[8..].chunks(8)) {
            let reach = i64::from(class.stamps.reach() * PHASES);
            let sides = [(area.x, area.width), (area.y, area.height)];
            for ((start, size), cells) in sides.into_iter().zip(cells.chunks(4)) {
                let phases = |pixel: u32| i64::from(pixel * PIXEL_PHASES);
                let edge = |cell: i32| grain.scale.cell_edge(cell);
                let (first, end) = (cells[0] as i32, cells[0] as i32 + cells[1] as i32);
                let near = (phases(start) - reach) << 32;
                let far = (phases(start + size) + reach) << 32;
                assert!((edge(first)..edge(first + 1)).contains(&near));
                assert!((edge(end - 1)..edge(end)).contains(&far));
                // From the corner of the space of phases.
                let place = i64::from(cells[3]) << 32 | i64::from(cells[2]);
                assert_eq!(place, edge(first) - near + ((phases(packed.margin) - reach) << 32));
            }
        }
        for layer in 0..3 {
            let reach = grain.layers[layer].reach();
            let (start, stride) = (input[2 + 2 * layer], input[3 + 2 * layer] & 0xFFFF);
            assert_eq!(input[3 + 2 * layer] >> 16, reach);
            for (row, column) in (0..area.height + 2 * reach)
                .flat_map(|row| (0..area.width + 2 * reach).map(move |column| (row, column)))
            {
                let word = input[(start + row * stride + column / 2) as usize];
                let place = |start: u32, at: u32, size| {
                    mirror(i64::from(start) + i64::from(at) - i64::from(reach), size)
                };
                let expected = code(place(area.x, column, FRAME[0]), place(area.y, row, FRAME[1]));
                assert_eq!((word >> (column % 2 * 16)) as u16, expected);
            }
        }
    }

    /// So it runs out of memory before the first band or not at all.
    #[test]
    fn dispatches_without_any_more_memory() {
        let grain = Grain::new(&N500T, 1, FRAME[0], FRAME[1]).unwrap();
        let packed = Packed::new(&grain).unwrap();
        let mut input = packed.input(41, 32).unwrap();
        let memory = |Input { words, line, .. }: &Input| {
            (words.as_ptr(), words.capacity(), line.as_ptr(), line.capacity())
        };
        let before = memory(&input);
        let held = Region { x: 0, y: 0, width: FRAME[0], height: 200 };
        let codes = vec![1; (held.width * held.height) as usize];
        let latents = [(); 3].map(|()| Latent::new(held, &codes, held.width as usize));
        for (width, height) in [(41, 32), (41, 5), (40, 32), (1, 1), (41, 32)] {
            for (x, y) in [(0, 0), (1000, 60), (FRAME[0] - width, 0)] {
                packed.dispatch(latents, Region { x, y, width, height }, &mut input);
                assert_eq!(input.words().len(), packed.input_words(width, height));
                assert_eq!(memory(&input), before, "{width}x{height} at {x},{y}");
            }
        }
    }

    #[test]
    #[should_panic(expected = "no room for")]
    fn refuses_an_area_that_it_has_no_room_for() {
        let grain = Grain::new(&N500T, 1, FRAME[0], FRAME[1]).unwrap();
        let packed = Packed::new(&grain).unwrap();
        let area = Region { x: 1000, y: 1000, width: 41, height: 33 };
        let codes = vec![1; 1 << 16];
        let latents = LAYERS.map(|layer| {
            let window = grain.window(layer, area);
            Latent::new(window, &codes, window.width as usize)
        });
        packed.dispatch(latents, area, &mut packed.input(41, 32).unwrap());
    }
}
