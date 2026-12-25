//! The files behind the golden outcomes. Their bytes must not change, or the outcomes mean nothing.

use std::array;

use crate::file::*;
use crate::light::*;
use crate::refusals::REFUSALS;

const PATTERNS: [(&str, [u8; 4]); 4] = [
    ("RGGB", [0, 1, 1, 2]),
    ("GRBG", [1, 0, 2, 1]),
    ("GBRG", [1, 2, 0, 1]),
    ("BGGR", [2, 1, 1, 0]),
];

/// Damaged files. Each batch shares one line of the golden outcomes.
pub const MUTATIONS: usize = 4096;
pub const BATCH: usize = 64;

/// SplitMix64.
pub struct Random(pub u64);

impl Random {
    fn next(&mut self) -> u64 {
        self.0 = self.0.wrapping_add(0x9e37_79b9_7f4a_7c15);
        let mut z = self.0;
        z = (z ^ z >> 30).wrapping_mul(0xbf58_476d_1ce4_e5b9);
        z = (z ^ z >> 27).wrapping_mul(0x94d0_49bb_1331_11eb);
        z ^ z >> 31
    }

    fn below(&mut self, limit: usize) -> usize {
        (self.next() % limit as u64) as usize
    }

    fn one_of<T: Copy>(&mut self, values: &[T]) -> T {
        values[self.below(values.len())]
    }

    /// Between `low` and `high` in steps of a millionth, so a file can hold it exactly.
    fn between(&mut self, low: f64, high: f64) -> f64 {
        low + (high - low) * self.below(1_000_001) as f64 / 1e6
    }
}

/// Light that differs at every site and reaches both ends of the samples' range.
fn noise(seed: u64) -> impl Fn(usize, usize) -> u16 {
    move |x, y| {
        let mut random = Random(seed ^ (x as u64) << 40 ^ (y as u64) << 20);
        match random.below(40) {
            0 => 0,
            1 => u16::MAX,
            _ => (40 + random.below(1000)) as u16,
        }
    }
}

/// A smooth scene, in which one wrong site shows.
fn slope(x: usize, y: usize) -> u16 {
    (70 + 9 * x + 5 * y) as u16
}

/// Every file with an outcome of its own.
pub fn named() -> Vec<(String, Vec<u8>)> {
    let mut files = Vec::new();
    geometry(&mut files);
    levels(&mut files);
    gain_maps(&mut files);
    colors(&mut files);
    layouts(&mut files);
    full_size(&mut files);
    refusals(&mut files);
    files
}

type Files = Vec<(String, Vec<u8>)>;

/// Frames of three bands whose active area and crop start on odd sites.
fn framed() -> TestDng {
    let mut dng = TestDng::sized(61, 83, 7);
    dng.mosaic.insert(tag::ACTIVE_AREA, longs(&[3, 5, 80, 58]));
    dng.mosaic.insert(tag::DEFAULT_CROP_ORIGIN, longs(&[3, 5]));
    dng.mosaic.insert(tag::DEFAULT_CROP_SIZE, longs(&[45, 67]));
    dng.mosaic.insert(tag::BLACK_LEVEL_REPEAT_DIM, shorts(&[2, 2]));
    let levels = rationals(&[[64, 1], [131, 2], [253, 4], [66, 1]]);
    dng.mosaic.insert(tag::BLACK_LEVEL, levels);
    dng
}

/// One map for each site of the cell, as Camera2 writes its lens shading.
fn shading(random: &mut Random, height: i32, width: i32) -> Field {
    let maps: Vec<_> = [[0, 0], [0, 1], [1, 0], [1, 1]]
        .iter()
        .map(|[top, left]| {
            let gains: Vec<_> = (0..35).map(|_| random.between(0.8, 2.5) as f32).collect();
            gain_map([*top, *left, height, width], 2, [5, 7], &gains)
        })
        .collect();
    opcode_list(&maps)
}

fn geometry(files: &mut Files) {
    for big_endian in [false, true] {
        for (name, pattern) in PATTERNS {
            for orientation in 1..=8 {
                let seed = files.len() as u64;
                let mut dng = TestDng { big_endian, ..framed() };
                dng.shot.insert(tag::ORIENTATION, shorts(&[orientation]));
                dng.mosaic.insert(tag::CFA_PATTERN, bytes(&pattern));
                dng.mosaic.insert(tag::OPCODE_LIST_2, shading(&mut Random(seed), 77, 53));
                let order = if big_endian { "MM" } else { "II" };
                files.push((
                    format!("orientation {orientation}, {name}, {order}"),
                    dng.encode(noise(seed)),
                ));
            }
        }
    }

    type Pair = [[u32; 2]; 2];
    let crops: [(Pair, Pair); 9] = [
        ([[0, 1], [0, 1]], [[53, 1], [77, 1]]),
        ([[0, 1], [0, 1]], [[1, 1], [1, 1]]),
        ([[52, 1], [76, 1]], [[1, 1], [1, 1]]),
        ([[1, 1], [0, 1]], [[1, 1], [77, 1]]),
        ([[0, 1], [1, 1]], [[53, 1], [1, 1]]),
        ([[2, 1], [2, 1]], [[32, 1], [32, 1]]),
        ([[2, 1], [2, 1]], [[32, 1], [33, 1]]),
        // Halves go to the even neighbour.
        ([[5, 2], [7, 2]], [[41, 2], [83, 2]]),
        ([[1, 3], [5, 3]], [[122, 3], [103, 3]]),
    ];
    for (at, (origin, size)) in crops.iter().enumerate() {
        for orientation in [1, 6] {
            let mut dng = framed();
            dng.shot.insert(tag::ORIENTATION, shorts(&[orientation]));
            dng.mosaic.insert(tag::DEFAULT_CROP_ORIGIN, rationals(origin));
            dng.mosaic.insert(tag::DEFAULT_CROP_SIZE, rationals(size));
            files.push((format!("crop {at}, orientation {orientation}"), dng.encode(noise(7))));
        }
    }

    let areas = [[0, 0, 83, 61], [0, 1, 83, 61], [1, 0, 82, 60], [5, 9, 7, 11], [81, 59, 83, 61]];
    for [top, left, bottom, right] in areas {
        let mut dng = framed();
        dng.mosaic.insert(tag::ACTIVE_AREA, longs(&[top, left, bottom, right]));
        dng.mosaic.remove(&tag::DEFAULT_CROP_ORIGIN);
        dng.mosaic.remove(&tag::DEFAULT_CROP_SIZE);
        files.push((format!("area {top} {left} {bottom} {right}"), dng.encode(slope)));
    }
}

fn levels(files: &mut Files) {
    let blacks = [
        ("one", [1, 1], shorts(&[64])),
        ("by row", [2, 1], shorts(&[64, 200])),
        ("by column", [1, 2], longs(&[64, 200])),
        ("in thirds", [2, 2], rationals(&[[193, 3], [64, 1], [200, 3], [190, 3]])),
        ("below zero", [1, 1], signed_rationals(&[[-7, 2]])),
        ("just below white", [1, 1], rationals(&[[999_999, 1000]])),
    ];
    for (name, repeat, black) in blacks {
        let mut dng = framed();
        dng.mosaic.insert(tag::BLACK_LEVEL_REPEAT_DIM, shorts(&repeat));
        dng.mosaic.insert(tag::BLACK_LEVEL, black);
        files.push((format!("black {name}"), dng.encode(noise(11))));
    }
    for white in [Some(67), Some(1023), Some(65535), Some(i32::MAX as u32), None] {
        let mut dng = framed();
        match white {
            Some(white) => dng.mosaic.insert(tag::WHITE_LEVEL, longs(&[white])),
            None => dng.mosaic.remove(&tag::WHITE_LEVEL),
        };
        files.push((format!("white {white:?}"), dng.encode(noise(12))));
    }
}

fn gain_maps(files: &mut Files) {
    let mut random = Random(100);
    let mut gains = |count: usize| -> Vec<f32> {
        (0..count).map(|_| random.between(0.0, 4.0) as f32).collect()
    };
    let whole = [0, 0, 77, 53];
    let plain = |grid: [i32; 2], gains: &[f32]| TestGainMap::new(whole, 1, grid, gains);
    let maps = [
        ("one gain", vec![plain([1, 1], &[1.7])]),
        ("one row", vec![plain([1, 9], &gains(9))]),
        ("one column", vec![plain([9, 1], &gains(9))]),
        ("finer than the sites", vec![plain([2, 120], &gains(240))]),
        // Sites beyond the grid take its edge.
        (
            "short of the edges",
            vec![TestGainMap {
                spacing: [0.13, 0.11],
                origin: [0.21, 0.32],
                ..plain([5, 4], &gains(20))
            }],
        ),
        (
            "beyond the edges",
            vec![TestGainMap {
                spacing: [0.9, 0.7],
                origin: [-0.6, -1.9],
                ..plain([4, 6], &gains(24))
            }],
        ),
        ("tiny spacing", vec![TestGainMap { spacing: [1e-300; 2], ..plain([2, 2], &gains(4)) }]),
        (
            "on some sites",
            vec![TestGainMap { area: [5, 7, 60, 41], pitch: [3, 5], ..plain([3, 3], &gains(9)) }],
        ),
        (
            "in a pitch past the edge",
            vec![TestGainMap {
                area: [20, 10, i32::MAX, i32::MAX],
                pitch: [i32::MAX, i32::MAX],
                ..plain([1, 2], &gains(2))
            }],
        ),
        ("outside", vec![TestGainMap { area: [80, 60, 90, 70], ..plain([1, 1], &[0.0]) }]),
        (
            "in turn",
            vec![
                plain([3, 5], &gains(15)),
                TestGainMap { pitch: [2, 2], ..plain([5, 3], &gains(15)) },
                plain([2, 2], &gains(4)),
            ],
        ),
        ("of the largest float", vec![plain([2, 2], &[f32::MAX, 0.0, f32::MAX, f32::MAX])]),
        ("all black", vec![plain([1, 1], &[0.0])]),
    ];
    for (name, maps) in maps {
        let mut dng = framed();
        let maps: Vec<_> = maps.iter().map(TestGainMap::encode).collect();
        dng.mosaic.insert(tag::OPCODE_LIST_2, opcode_list(&maps));
        files.push((format!("gain map {name}"), dng.encode(noise(13))));
    }

    let mut dng = framed();
    let map = plain([1, 3], &[1.0, 3.0, 2.0]).encode();
    dng.mosaic.insert(tag::OPCODE_LIST_1, opcode_list(&[opcode(5, true, &[1, 2, 3])]));
    dng.mosaic.insert(tag::OPCODE_LIST_2, opcode_list(&[opcode(99, true, &[0; 7]), map]));
    dng.mosaic.insert(tag::OPCODE_LIST_3, opcode_list(&[opcode(1, true, &[0; 40])]));
    files.push(("gain map among optional corrections".into(), dng.encode(noise(13))));
}

fn colors(files: &mut Files) {
    let mut random = Random(200);
    let small = || TestDng::sized(16, 12, 5);
    let mut push = |name: String, dng: &TestDng| files.push((name, dng.encode(noise(14))));

    for at in 0..8 {
        let mut dng = small();
        let neutral = array::from_fn::<_, 3, _>(|_| [1 + random.below(1000) as u32, 1000]);
        dng.shot.insert(tag::AS_SHOT_NEUTRAL, rationals(&neutral));
        push(format!("one light {at}"), &dng);
    }
    for sixteenths in (-256..=256).step_by(37) {
        let mut dng = small();
        dng.shot.insert(tag::BASELINE_EXPOSURE, signed_rationals(&[[sixteenths, 16]]));
        push(format!("exposure {sixteenths}/16"), &dng);
    }

    // The light is found by comparing colours, so try many of them.
    let sources = [1, 2, 3, 4, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24];
    for at in 0..96 {
        let mut dng = small();
        let light = [random.between(0.28, 0.52), random.between(0.29, 0.42)];
        let neutral = neutral(light, random.between(0.0, 1.0), true);
        if at % 2 == 0 {
            calibrate(&mut dng, &TUNGSTEN, &DAYLIGHT, neutral);
        } else {
            calibrate(&mut dng, &DAYLIGHT, &TUNGSTEN, neutral);
        }
        if at >= 48 {
            for tag in [tag::CALIBRATION_ILLUMINANT_1, tag::CALIBRATION_ILLUMINANT_2] {
                dng.shot.insert(tag, shorts(&[random.one_of(&sources)]));
            }
        }
        push(format!("two lights {at}"), &dng);
    }

    let signatures: [(&str, &[u8], &[u8]); 6] = [
        ("alike", b"maker\0", b"maker\0"),
        ("alike up to the terminator", b"maker\0one", b"maker\0two"),
        ("different", b"maker\0", b"other\0"),
        ("missing its terminator", b"maker", b"maker\0"),
        ("unreadable", b"\xff\xfe\0", b"\xfe\xff\0"),
        ("cut inside a letter", b"\xe2\x82\0", b"\xe2\0"),
    ];
    for (name, camera, profile) in signatures {
        let mut dng = small();
        calibrate(&mut dng, &TUNGSTEN, &DAYLIGHT, neutral(LIGHTS[0].1, 0.8, true));
        dng.shot.insert(tag::CAMERA_CALIBRATION_SIGNATURE, text(camera));
        dng.shot.insert(tag::PROFILE_CALIBRATION_SIGNATURE, text(profile));
        push(format!("signatures {name}"), &dng);
    }
}

fn layouts(files: &mut Files) {
    for rows_per_strip in [1, 2, 6, 29, 30, 64] {
        let dng = TestDng::sized(40, 30, rows_per_strip);
        files.push((format!("{rows_per_strip} rows per strip"), dng.encode(noise(15))));
    }
    let whole = TestDng::sized(40, 30, 30);
    let edits: [(&str, Edit); 6] = [
        ("one strip as the largest number", |dng| {
            dng.mosaic.insert(tag::ROWS_PER_STRIP, longs(&[u32::MAX]));
        }),
        ("no strip size", |dng| {
            dng.mosaic.remove(&tag::ROWS_PER_STRIP);
        }),
        ("sizes of other types", |dng| {
            dng.mosaic.insert(tag::IMAGE_WIDTH, bytes(&[40]));
            dng.mosaic.insert(tag::IMAGE_LENGTH, signed_longs(&[30]));
            dng.mosaic.insert(tag::STRIP_OFFSETS, rationals(&[[PIXELS_AT * 3, 3]]));
            dng.mosaic.insert(tag::STRIP_BYTE_COUNTS, shorts(&[u16::MAX]));
            dng.mosaic.insert(tag::CFA_PATTERN, undefined(&[1, 0, 2, 1]));
        }),
        ("everything stated", |dng| {
            dng.mosaic.insert(tag::SAMPLE_FORMAT, shorts(&[1]));
            dng.mosaic.insert(tag::CFA_PLANE_COLOR, bytes(&[0, 1, 2]));
            dng.mosaic.insert(tag::CFA_LAYOUT, shorts(&[1]));
            dng.mosaic.insert(tag::ROW_INTERLEAVE_FACTOR, longs(&[1]));
            dng.mosaic.insert(tag::COLUMN_INTERLEAVE_FACTOR, longs(&[1]));
            dng.mosaic.insert(tag::DEFAULT_SCALE, rationals(&[[3, 2], [6, 4]]));
        }),
        ("behind a preview", |dng| dng.preview = true),
        ("behind a preview, MM", |dng| {
            dng.preview = true;
            dng.big_endian = true;
        }),
    ];
    for (name, edit) in edits {
        let mut dng = whole.clone();
        edit(&mut dng);
        files.push((name.into(), dng.encode(noise(16))));
    }
}

/// As large as the S23's negatives. Among this many pixels, the last bit of a sum shows in some.
fn full_size(files: &mut Files) {
    let mut dng = TestDng::sized(4080, 3060, 10);
    calibrate(&mut dng, &TUNGSTEN, &DAYLIGHT, neutral(LIGHTS[1].1, 0.49, true));
    dng.shot.insert(tag::ORIENTATION, shorts(&[6]));
    dng.shot.insert(tag::BASELINE_EXPOSURE, signed_rationals(&[[1, 3]]));
    dng.mosaic.insert(tag::DEFAULT_CROP_ORIGIN, longs(&[8, 8]));
    dng.mosaic.insert(tag::DEFAULT_CROP_SIZE, longs(&[4064, 3044]));
    dng.mosaic.insert(tag::OPCODE_LIST_2, shading(&mut Random(1), 3060, 4080));
    files.push(("full size".into(), dng.encode(noise(1))));
}

fn refusals(files: &mut Files) {
    for (at, (reason, edit)) in REFUSALS.iter().enumerate() {
        let mut dng = TestDng::new();
        edit(&mut dng);
        files.push((format!("refusal {at}, {reason}"), dng.encode(slope)));
    }
    let whole = TestDng::new().encode(slope);
    for size in [0, 1, 2, 7, 8, 9, 100, PIXELS_AT as usize, whole.len() - 1] {
        files.push((format!("cut to {size} bytes"), whole[..size].to_vec()));
    }
    files.push(("a letter".into(), b"This is a letter, not a negative.".to_vec()));
}

/// A good file to damage.
struct Original {
    file: Vec<u8>,
    big_endian: bool,
    /// Where the directory of the mosaic is.
    directory_at: usize,
}

/// Between them, these use every part of the reader.
fn originals() -> Vec<Original> {
    let original = |dng: TestDng| Original {
        file: dng.encode(noise(17)),
        big_endian: dng.big_endian,
        directory_at: if dng.preview { MOSAIC_DIRECTORY_AT as usize } else { 8 },
    };
    let dual = |big_endian, preview| {
        let mut dng = TestDng { big_endian, preview, ..TestDng::sized(20, 36, 7) };
        calibrate(&mut dng, &TUNGSTEN, &DAYLIGHT, neutral(LIGHTS[1].1, 0.49, true));
        dng.shot.insert(tag::CAMERA_CALIBRATION_SIGNATURE, text(b"maker\0"));
        dng.shot.insert(tag::PROFILE_CALIBRATION_SIGNATURE, text(b"maker\0"));
        dng.shot.insert(tag::BASELINE_EXPOSURE, signed_rationals(&[[1, 3]]));
        dng.mosaic.insert(tag::ACTIVE_AREA, longs(&[1, 1, 36, 19]));
        dng.mosaic.insert(tag::DEFAULT_CROP_ORIGIN, longs(&[1, 1]));
        dng.mosaic.insert(tag::DEFAULT_CROP_SIZE, longs(&[16, 33]));
        dng.mosaic.insert(tag::BLACK_LEVEL_REPEAT_DIM, shorts(&[2, 2]));
        dng.mosaic.insert(tag::BLACK_LEVEL, rationals(&[[64, 1]; 4]));
        dng.mosaic.insert(tag::OPCODE_LIST_2, shading(&mut Random(300), 35, 18));
        dng.mosaic.insert(tag::OPCODE_LIST_3, opcode_list(&[opcode(1, true, &[0; 8])]));
        original(dng)
    };
    vec![
        original(TestDng::new()),
        original(TestDng { big_endian: true, ..TestDng::new() }),
        dual(false, false),
        dual(true, false),
        dual(false, true),
        dual(true, true),
    ]
}

/// Batches of files with one to three faults each. Some faults leave a file fine.
pub fn damaged() -> impl Iterator<Item = Vec<Vec<u8>>> {
    let originals = originals();
    (0..MUTATIONS / BATCH).map(move |batch| {
        let seeds = batch * BATCH..(batch + 1) * BATCH;
        seeds.map(|seed| damage(&originals[seed % originals.len()], seed as u64)).collect()
    })
}

fn damage(original: &Original, seed: u64) -> Vec<u8> {
    let mut random = Random(seed);
    let mut file = original.file.clone();
    let length = file.len();
    let used = file[..PIXELS_AT as usize].iter().rposition(|&byte| byte != 0).unwrap() + 1;
    let first = original.directory_at;
    let entries = usize::from(file[first] | file[first + 1]);
    let entry = |random: &mut Random| first + 2 + random.below(entries) * 12;
    #[rustfmt::skip]
    let words = [
        0, 1, 2, 4, 5, 8, 9, 16, 255, 0x7fff, 0x8000, 0xffff, 0x1_0000, 0x7fff_ffff, 0x8000_0000,
        0xffff_fff0, 0xffff_ffff, PIXELS_AT, length as u32 - 1, length as u32,
    ];
    for _ in 0..1 + random.below(3) {
        match random.below(12) {
            0..=2 => file[random.below(used)] = random.next() as u8,
            3..=5 => file[random.below(used)] ^= 1 << random.below(8),
            6 => {
                let from = entry(&mut random);
                file.copy_within(from..from + 12, entry(&mut random));
            }
            7 => {
                let kind = pack(random.below(14) as u32, 2, original.big_endian);
                let at = entry(&mut random) + 2;
                file[at..at + 2].copy_from_slice(&kind);
            }
            choice => {
                let word = pack(random.one_of(&words), 4, original.big_endian);
                // A count or value, or anything else.
                let at = match choice {
                    8..=10 => entry(&mut random) + random.one_of(&[4, 8]),
                    _ => random.below(used / 2 - 1) * 2,
                };
                file[at..at + 4].copy_from_slice(&word);
            }
        }
    }
    if random.below(8) == 0 {
        file.truncate(random.below(length));
    }
    file
}
