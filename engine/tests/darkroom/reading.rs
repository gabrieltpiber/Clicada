//! Reads the light and the metadata of negatives whose every sample is known.

use std::fs::{self, File};
use std::path::Path;

use clicada_engine::dng::{Area, Dng, Source};

use crate::file::*;

#[test]
fn normalizes_each_site_between_its_black_level_and_white() {
    let first = [100, 200, 350, 450, 600, 700, 1400, 50];
    let second = [300, 400, 550, 650, 800, 900, 1300, 1400];
    for big_endian in [false, true] {
        let mut dng = TestDng { big_endian, ..TestDng::new() };
        dng.mosaic.insert(tag::BLACK_LEVEL_REPEAT_DIM, shorts(&[2, 2]));
        let levels = rationals(&[[100, 1], [400, 2], [300, 1], [400, 1]]);
        dng.mosaic.insert(tag::BLACK_LEVEL, levels);
        dng.mosaic.insert(tag::WHITE_LEVEL, longs(&[1400]));

        let rows = read(&dng.encode(|x, y| match y {
            2 => first[x],
            3 => second[x],
            _ => 0,
        }));

        // The range is white less the largest black. Results are clipped at white only.
        assert_row(&rows[2], &[0.0, 0.0, 0.25, 0.25, 0.5, 0.5, 1.0, -0.15]);
        assert_row(&rows[3], &[0.0, 0.0, 0.25, 0.25, 0.5, 0.5, 1.0, 1.0]);
        assert_row(&rows[4], &[-0.1, -0.2, -0.1, -0.2, -0.1, -0.2, -0.1, -0.2]);
    }
}

#[test]
fn reads_the_shot_metadata() {
    let mut dng = TestDng::new();
    dng.shot.insert(tag::BASELINE_EXPOSURE, signed_rationals(&[[-3, 2]]));
    let file = dng.encode(|_, _| 0);
    let dng = Dng::open(&file[..]).unwrap();
    assert_eq!(dng.orientation, 6);
    assert_eq!(dng.neutral, [0.5, 1.0, 0.625]);
    assert_eq!(dng.baseline_exposure, -1.5);
    // As stored, but with each row scaled to add up to its part of D50.
    let matrix =
        [0.436139, 0.385289, 0.142772, 0.221896, 0.717498, 0.060606, -0.014153, 0.100080, 0.738973];
    assert_row(&dng.forward_matrix, &matrix);
}

/// Every photo comes from a file, and nearly every other test from memory.
#[test]
fn reads_files_from_any_position() {
    let path = Path::new(env!("CARGO_TARGET_TMPDIR")).join("positions.dng");
    let bytes = TestDng::new().encode(|x, y| (y * 8 + x) as u16);
    fs::write(&path, &bytes).unwrap();
    let file = File::open(&path).unwrap();
    // On Android, others can read the file they share with the engine.
    #[cfg(unix)]
    let position = || std::io::Seek::stream_position(&mut &file).unwrap();
    #[cfg(unix)]
    let before = position();
    assert_eq!((&file).length().unwrap(), bytes.len() as u64);
    for at in [bytes.len() - 7, 0, 90] {
        let mut read = [0; 7];
        (&file).read_at(at as u64, &mut read).unwrap();
        assert_eq!(read, bytes[at..at + 7]);
    }
    let past_the_end = (&file).read_at(bytes.len() as u64 - 6, &mut [0; 7]);
    assert_eq!(past_the_end.unwrap_err().kind(), std::io::ErrorKind::UnexpectedEof);
    #[cfg(unix)]
    assert_eq!(position(), before);
    fs::remove_file(&path).unwrap();
}

#[test]
fn measures_crop_pattern_and_black_from_the_active_area() {
    let mut dng = TestDng::new();
    dng.mosaic.insert(tag::ACTIVE_AREA, longs(&[1, 2, 6, 7])); // Top, left, bottom, right
    dng.mosaic.insert(tag::DEFAULT_CROP_ORIGIN, rationals(&[[1, 1], [2, 1]])); // Across, down
    dng.mosaic.insert(tag::DEFAULT_CROP_SIZE, longs(&[4, 3]));
    dng.mosaic.insert(tag::BLACK_LEVEL_REPEAT_DIM, shorts(&[2, 1])); // One level per row
    dng.mosaic.insert(tag::BLACK_LEVEL, shorts(&[100, 200]));
    let file = dng.encode(|_, _| 600);

    let dng = Dng::open(&file[..]).unwrap();
    assert_eq!((dng.width, dng.height), (5, 5));
    assert_eq!(dng.crop, Area { left: 1, top: 2, width: 4, height: 3 });
    // The area starts on an odd row, yet its own first row holds red.
    assert_eq!(dng.pattern, [0, 1, 1, 2]);
    let rows = read(&file);
    assert_row(&rows[0], &[0.625; 5]);
    assert_row(&rows[1], &[0.5; 5]);
}

/// Masked pixels are given the brightest value, so a single one that leaked would show.
#[test]
fn exposes_nothing_but_the_active_area() {
    let mut dng = TestDng::new();
    dng.mosaic.insert(tag::ACTIVE_AREA, shorts(&[1, 3, 4, 7])); // Odd on both axes, across strips
    let file = dng.encode(|x, y| match (x, y) {
        (3..=6, 1..=3) => (100 * (y - 1) + 10 * (x - 3)) as u16,
        _ => 65535,
    });

    let dng = Dng::open(&file[..]).unwrap();
    assert_eq!((dng.width, dng.height), (4, 3));
    assert_eq!(dng.crop, Area { left: 0, top: 0, width: 4, height: 3 });
    let rows = read(&file);
    assert_row(&rows[0], &[0.0, 0.01, 0.02, 0.03]);
    assert_row(&rows[1], &[0.1, 0.11, 0.12, 0.13]);
    assert_row(&rows[2], &[0.2, 0.21, 0.22, 0.23]);
}

#[test]
fn falls_back_to_the_defaults_of_the_specification() {
    let mut dng = TestDng::new();
    dng.shot.remove(&tag::ORIENTATION);
    for tag in [tag::NEW_SUBFILE_TYPE, tag::ROWS_PER_STRIP, tag::WHITE_LEVEL] {
        dng.mosaic.remove(&tag);
    }
    dng.mosaic.insert(tag::STRIP_OFFSETS, longs(&[PIXELS_AT]));
    dng.mosaic.insert(tag::STRIP_BYTE_COUNTS, longs(&[96]));
    let file = dng.encode(|_, _| 13107);

    let dng = Dng::open(&file[..]).unwrap();
    assert_eq!(dng.orientation, 1);
    assert_eq!(dng.baseline_exposure, 0.0);
    assert_eq!(dng.crop, Area { left: 0, top: 0, width: 8, height: 6 });
    // Without WhiteLevel, white is the largest 16-bit sample.
    assert_row(&read(&file)[5], &[0.2; 8]);
}

#[test]
fn finds_the_mosaic_behind_an_embedded_preview() {
    let dng = TestDng { preview: true, ..TestDng::new() };
    let file = dng.encode(|x, y| (100 * x + y) as u16);
    let dng = Dng::open(&file[..]).unwrap();
    assert_eq!((dng.orientation, dng.width), (6, 8));
    assert_row(&read(&file)[4], &[0.004, 0.104, 0.204, 0.304, 0.404, 0.504, 0.604, 0.704]);
}

#[test]
fn applies_each_sites_gain_map_once() {
    let mut dng = TestDng::new();
    // Laid out like Camera2's lens shading.
    let flat = |top, left, gain| gain_map([top, left, 6, 8], 2, [1, 1], &[gain]);
    let maps = [flat(0, 0, 1.0), flat(0, 1, 1.5), flat(1, 0, 2.0), flat(1, 1, 3.0)];
    dng.mosaic.insert(tag::OPCODE_LIST_2, opcode_list(&maps));

    let rows = read(&dng.encode(|x, _| if x < 6 { 200 } else { 400 }));

    assert_row(&rows[4], &[0.2, 0.3, 0.2, 0.3, 0.2, 0.3, 0.4, 0.6]);
    // Gain can't push a sample past white.
    assert_row(&rows[5], &[0.4, 0.6, 0.4, 0.6, 0.4, 0.6, 0.8, 1.0]);
}

#[test]
fn interpolates_gain_at_site_centres_across_the_active_area() {
    let mut dng = TestDng::new();
    dng.mosaic.insert(tag::ACTIVE_AREA, longs(&[1, 3, 5, 7]));
    let map = gain_map([0, 0, 4, 4], 1, [2, 3], &[1.0, 2.0, 3.0, 2.0, 3.0, 4.0]);
    dng.mosaic.insert(tag::OPCODE_LIST_2, opcode_list(&[map]));

    let rows = read(&dng.encode(|_, _| 200));

    // Gain is 1 + 2 (x + 0.5) / 4 + (y + 0.5) / 4, counting from the active area's corner.
    assert_row(&rows[0], &[0.275, 0.375, 0.475, 0.575]);
    assert_row(&rows[3], &[0.425, 0.525, 0.625, 0.725]);
}

#[test]
fn stays_finite_when_a_huge_gain_meets_light_below_black() {
    let mut dng = TestDng::new();
    dng.mosaic.insert(tag::BLACK_LEVEL, shorts(&[995]));
    let maps = [f32::MAX, 0.0].map(|gain| gain_map([0, 0, 6, 8], 1, [1, 1], &[gain]));
    dng.mosaic.insert(tag::OPCODE_LIST_2, opcode_list(&maps));

    assert_row(&read(&dng.encode(|_, _| 0))[0], &[0.0; 8]);
}

/// Camera2 writes one map per colour. An area with odd edges must not swap their sites.
#[test]
fn keeps_varying_gain_on_its_own_sites_in_an_odd_active_area() {
    let mut dng = TestDng::new();
    dng.mosaic.insert(tag::ACTIVE_AREA, longs(&[1, 3, 5, 7]));
    let maps = [
        gain_map([0, 0, 4, 4], 2, [2, 3], &[1.0, 2.0, 3.0, 2.0, 3.0, 4.0]),
        gain_map([1, 1, 4, 4], 2, [1, 2], &[2.0, 4.0]),
    ];
    dng.mosaic.insert(tag::OPCODE_LIST_2, opcode_list(&maps));

    let rows = read(&dng.encode(|_, _| 200));

    assert_row(&rows[0], &[0.275, 0.2, 0.475, 0.2]);
    assert_row(&rows[1], &[0.2, 0.55, 0.2, 0.75]);
    assert_row(&rows[2], &[0.375, 0.2, 0.575, 0.2]);
    assert_row(&rows[3], &[0.2, 0.55, 0.2, 0.75]);
}

/// The other half, refusing them when they are not optional, is among the refusals.
#[test]
fn skips_unsupported_corrections_that_are_optional() {
    for list in [tag::OPCODE_LIST_1, tag::OPCODE_LIST_2, tag::OPCODE_LIST_3] {
        let mut dng = TestDng::new();
        dng.mosaic.insert(list, opcode_list(&[opcode(1, true, &[])]));
        assert_row(&read(&dng.encode(|_, _| 200))[0], &[0.2; 8]);
    }
}

fn read(file: &[u8]) -> Vec<Vec<f32>> {
    let mut dng = Dng::open(file).unwrap();
    let mut rows = vec![vec![0.0; dng.width]; dng.height];
    for (y, row) in rows.iter_mut().enumerate() {
        dng.read_row(y, row).unwrap();
    }
    rows
}

fn assert_row(actual: &[f32], expected: &[f32]) {
    let near = |(actual, expected): (&f32, &f32)| (actual - expected).abs() <= 1e-6;
    let equal = actual.len() == expected.len() && actual.iter().zip(expected).all(near);
    assert!(equal, "{actual:?} is not {expected:?}");
}
