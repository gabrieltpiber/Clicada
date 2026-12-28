//! Files that can't be developed, and what the person who picked one is told.

use std::fs::{self, File};
use std::path::Path;

use clicada_engine::Error;
use clicada_engine::neutral::Neutral;

use crate::file::*;
use crate::light::*;

/// Part of the message, and the edit that makes a good file earn it.
pub type Refusal = (&'static str, Edit);

/// Edits to [`TestDng::new`].
pub const REFUSALS: &[Refusal] = &[
    // Mosaics that can't be read faithfully.
    ("Compressed", |dng| mosaic(dng, tag::COMPRESSION, shorts(&[7]))),
    ("16-bit", |dng| mosaic(dng, tag::BITS_PER_SAMPLE, shorts(&[12]))),
    ("16-bit", |dng| mosaic(dng, tag::SAMPLE_FORMAT, shorts(&[3]))), // Floating point
    ("single plain mosaic", |dng| mosaic(dng, tag::SAMPLES_PER_PIXEL, shorts(&[3]))),
    ("single plain mosaic", |dng| mosaic(dng, tag::ROW_INTERLEAVE_FACTOR, shorts(&[2]))),
    ("single plain mosaic", |dng| mosaic(dng, tag::COLUMN_INTERLEAVE_FACTOR, shorts(&[2]))),
    // Already demosaiced
    ("no Bayer mosaic", |dng| mosaic(dng, tag::PHOTOMETRIC_INTERPRETATION, shorts(&[34892]))),
    ("Bayer mosaics", |dng| mosaic(dng, tag::CFA_PATTERN, bytes(&[0, 1, 2, 1]))),
    ("Bayer mosaics", |dng| mosaic(dng, tag::CFA_REPEAT_PATTERN_DIM, shorts(&[6, 6]))),
    ("Bayer mosaics", |dng| mosaic(dng, tag::CFA_LAYOUT, shorts(&[2]))),
    ("Bayer mosaics", |dng| mosaic(dng, tag::CFA_PLANE_COLOR, bytes(&[1, 0, 2]))),
    ("Bayer mosaics", |dng| drop(dng.mosaic.remove(&tag::CFA_PATTERN))),
    ("LinearizationTable", |dng| mosaic(dng, tag::LINEARIZATION_TABLE, shorts(&[0, 1000]))),
    ("BlackLevelDeltaH", |dng| mosaic(dng, tag::BLACK_LEVEL_DELTA_H, decimals(&[1.0; 8]))),
    ("BlackLevelDeltaV", |dng| mosaic(dng, tag::BLACK_LEVEL_DELTA_V, decimals(&[1.0; 6]))),
    ("beyond 2x2", |dng| mosaic(dng, tag::BLACK_LEVEL_REPEAT_DIM, shorts(&[4, 4]))),
    ("square pixels", |dng| mosaic(dng, tag::DEFAULT_SCALE, rationals(&[[1, 1], [2, 1]]))),
    // An embedded preview never stands in for the mosaic.
    ("Embedded previews", |dng| {
        mosaic(dng, tag::NEW_SUBFILE_TYPE, longs(&[1]));
        dng.preview = true;
    }),
    ("WhiteLevel isn't above BlackLevel", |dng| mosaic(dng, tag::BLACK_LEVEL, shorts(&[1000]))),
    ("Orientation", |dng| shot(dng, tag::ORIENTATION, shorts(&[9]))),
    ("Orientation", |dng| shot(dng, tag::ORIENTATION, shorts(&[0]))),
    // Sizes beyond the limits.
    ("8193x6", |dng| mosaic(dng, tag::IMAGE_WIDTH, longs(&[8193]))),
    ("8000x2001", |dng| {
        mosaic(dng, tag::IMAGE_WIDTH, longs(&[8000]));
        mosaic(dng, tag::IMAGE_LENGTH, longs(&[2001]));
    }),
    ("0x6", |dng| mosaic(dng, tag::IMAGE_WIDTH, longs(&[0]))),
    ("ImageWidth", |dng| mosaic(dng, tag::IMAGE_WIDTH, longs(&[1 << 31]))),
    ("no ImageLength", |dng| drop(dng.mosaic.remove(&tag::IMAGE_LENGTH))),
    // Areas that don't fit.
    ("ActiveArea", |dng| mosaic(dng, tag::ACTIVE_AREA, longs(&[0, 0, 7, 8]))),
    ("ActiveArea", |dng| mosaic(dng, tag::ACTIVE_AREA, longs(&[4, 0, 4, 8]))),
    ("ActiveArea", |dng| mosaic(dng, tag::ACTIVE_AREA, longs(&[5, 0, 2, 8]))),
    ("ActiveArea", |dng| mosaic(dng, tag::ACTIVE_AREA, longs(&[u32::MAX, 0, 2, 8]))),
    ("ActiveArea", |dng| mosaic(dng, tag::ACTIVE_AREA, signed_longs(&[-1, 0, 6, 8]))),
    ("ActiveArea", |dng| {
        mosaic(dng, tag::ACTIVE_AREA, rationals(&[[1, 2], [0, 1], [6, 1], [8, 1]]));
    }),
    // Demosaicing needs both rows and both columns of a Bayer cell.
    ("smaller than 2x2", |dng| mosaic(dng, tag::ACTIVE_AREA, longs(&[0, 0, 1, 8]))),
    ("smaller than 2x2", |dng| mosaic(dng, tag::ACTIVE_AREA, longs(&[0, 7, 6, 8]))),
    ("crop", |dng| mosaic(dng, tag::DEFAULT_CROP_SIZE, longs(&[9, 6]))),
    ("crop", |dng| mosaic(dng, tag::DEFAULT_CROP_SIZE, longs(&[8, 0]))),
    ("crop", |dng| mosaic(dng, tag::DEFAULT_CROP_ORIGIN, longs(&[1, 0]))),
    ("crop", |dng| mosaic(dng, tag::DEFAULT_CROP_ORIGIN, longs(&[u32::MAX, 0]))),
    ("crop", |dng| mosaic(dng, tag::DEFAULT_CROP_ORIGIN, signed_longs(&[-1, 0]))),
    // This one fits the mosaic, but not the active area.
    ("crop", |dng| {
        mosaic(dng, tag::ACTIVE_AREA, longs(&[1, 1, 5, 7]));
        mosaic(dng, tag::DEFAULT_CROP_SIZE, longs(&[8, 6]));
    }),
    // Sizes and codes that aren't whole numbers.
    ("ImageWidth", |dng| mosaic(dng, tag::IMAGE_WIDTH, rationals(&[[17, 2]]))),
    ("ImageLength", |dng| mosaic(dng, tag::IMAGE_LENGTH, signed_longs(&[-6]))),
    ("CFAPattern", |dng| {
        mosaic(dng, tag::CFA_PATTERN, rationals(&[[1, 2], [3, 2], [3, 2], [5, 2]]));
    }),
    ("BlackLevelRepeatDim", |dng| {
        mosaic(dng, tag::BLACK_LEVEL_REPEAT_DIM, rationals(&[[3, 2], [1, 1]]));
    }),
    ("ImageWidth has an unexpected type", |dng| mosaic(dng, tag::IMAGE_WIDTH, text(b"8"))),
    // Nested directories outside the file. The preview makes the reader look further.
    ("SubIFDs", |dng| nested(dng, signed_longs(&[-2]))),
    ("SubIFDs", |dng| nested(dng, signed_longs(&[8, i32::MIN]))),
    ("SubIFDs", |dng| nested(dng, rationals(&[[17, 2]]))),
    ("incomplete", |dng| nested(dng, longs(&[u32::MAX]))),
    ("incomplete", |dng| nested(dng, longs(&[PIXELS_AT + 95]))),
    ("too many images", |dng| nested(dng, longs(&[8; 33]))),
    ("too many images", |dng| nested(dng, longs(&[0, 0]).claiming(u32::MAX))),
    // Damaged strip tables.
    ("StripOffsets", |dng| mosaic(dng, tag::STRIP_OFFSETS, longs(&[PIXELS_AT]))),
    ("Tiled DNGs", |dng| drop(dng.mosaic.remove(&tag::STRIP_OFFSETS))),
    ("no StripByteCounts", |dng| drop(dng.mosaic.remove(&tag::STRIP_BYTE_COUNTS))),
    ("outside the file", |dng| {
        mosaic(dng, tag::STRIP_OFFSETS, longs(&[PIXELS_AT, PIXELS_AT, PIXELS_AT + 66]));
    }),
    ("outside the file", |dng| {
        mosaic(dng, tag::STRIP_OFFSETS, longs(&[PIXELS_AT, u32::MAX - 31, PIXELS_AT]));
    }),
    // In the header
    ("outside the file", |dng| {
        mosaic(dng, tag::STRIP_OFFSETS, longs(&[PIXELS_AT, 4, PIXELS_AT]));
    }),
    ("too short", |dng| mosaic(dng, tag::STRIP_BYTE_COUNTS, longs(&[32, 31, 32]))),
    ("RowsPerStrip", |dng| mosaic(dng, tag::ROWS_PER_STRIP, longs(&[0]))),
    ("RowsPerStrip", |dng| mosaic(dng, tag::ROWS_PER_STRIP, signed_longs(&[-2]))),
    ("RowsPerStrip", |dng| mosaic(dng, tag::ROWS_PER_STRIP, rationals(&[[5, 2]]))),
    ("StripOffsets", |dng| mosaic(dng, tag::STRIP_OFFSETS, signed_longs(&[8192, -32, 8192]))),
    ("StripOffsets", |dng| mosaic(dng, tag::STRIP_OFFSETS, rationals(&[[16385, 2]; 3]))),
    ("StripByteCounts", |dng| mosaic(dng, tag::STRIP_BYTE_COUNTS, signed_longs(&[32, -32, 32]))),
    ("StripByteCounts", |dng| mosaic(dng, tag::STRIP_BYTE_COUNTS, rationals(&[[65, 2]; 3]))),
    // Believing any of these counts would ask for gigabytes.
    ("StripOffsets", |dng| {
        mosaic(dng, tag::STRIP_OFFSETS, longs(&[0, 0]).claiming(i32::MAX as u32));
    }),
    ("AsShotNeutral", |dng| {
        shot(dng, tag::AS_SHOT_NEUTRAL, rationals(&[[0, 0]]).claiming(u32::MAX));
    }),
    ("implausibly large", |dng| {
        mosaic(dng, tag::OPCODE_LIST_2, undefined(&[0; 8]).claiming(i32::MAX as u32));
    }),
    ("implausibly large", |dng| {
        mosaic(dng, tag::OPCODE_LIST_2, undefined(&[0; 8]).claiming(u32::MAX));
    }),
    ("isn't a DNG", |dng| drop(dng.shot.remove(&tag::DNG_VERSION))), // A plain TIFF
    // Corrections that aren't optional.
    ("WarpRectilinear in OpcodeList1", |dng| {
        mosaic(dng, tag::OPCODE_LIST_1, opcode_list(&[opcode(1, false, &[])]));
    }),
    ("WarpRectilinear in OpcodeList2", |dng| {
        mosaic(dng, tag::OPCODE_LIST_2, opcode_list(&[opcode(1, false, &[])]));
    }),
    ("WarpRectilinear2 in OpcodeList3", |dng| {
        mosaic(dng, tag::OPCODE_LIST_3, opcode_list(&[opcode(14, false, &[])]));
    }),
    ("correction 15", |dng| {
        mosaic(dng, tag::OPCODE_LIST_3, opcode_list(&[opcode(15, false, &[])]));
    }),
    ("correction 0", |dng| mosaic(dng, tag::OPCODE_LIST_3, opcode_list(&[opcode(0, false, &[])]))),
    ("correction -2147483648", |dng| {
        mosaic(dng, tag::OPCODE_LIST_3, opcode_list(&[opcode(i32::MIN, false, &[])]));
    }),
    // Damaged gain maps.
    ("OpcodeList2 is damaged", |dng| gains(dng, undefined(&[0, 0, 0, 1, 9]))),
    ("OpcodeList2 is damaged", |dng| {
        let whole = opcode_list(&[two_gains()]);
        let cut = whole.count - 4;
        gains(dng, whole.claiming(cut));
    }),
    ("OpcodeList2 is damaged", |dng| {
        let mut opcode = opcode(9, true, &[]);
        opcode[12..].copy_from_slice(&(-1i32).to_be_bytes()); // Its size
        gains(dng, opcode_list(&[opcode]));
    }),
    ("OpcodeList2 is damaged", |dng| gains(dng, undefined(&[0, 0]))),
    ("OpcodeList2 holds 65", |dng| gains(dng, opcode_list(&vec![opcode(9, true, &[]); 65]))),
    ("OpcodeList2 holds -1", |dng| gains(dng, undefined(&(-1i32).to_be_bytes()))),
    ("OpcodeList2 has an unexpected type", |dng| gains(dng, longs(&[0]))),
    ("GainMap is damaged", |dng| gains(dng, opcode_list(&[opcode(9, true, &[0; 20])]))),
    ("grid", |dng| map(dng, |map| map.grid = [2, 2])),
    ("grid", |dng| map(dng, |map| map.grid = [0, 2])),
    ("grid", |dng| map(dng, |map| map.grid = [i32::MAX, i32::MAX])),
    ("grid", |dng| map(dng, |map| map.spacing[1] = 0.0)),
    ("grid", |dng| map(dng, |map| map.spacing[1] = f64::INFINITY)),
    ("grid", |dng| map(dng, |map| map.origin[1] = f64::NAN)),
    ("area", |dng| map(dng, |map| map.pitch = [0, 1])),
    ("area", |dng| map(dng, |map| map.pitch = [1, -1])),
    ("area", |dng| map(dng, |map| map.area = [6, 0, 6, 8])),
    ("area", |dng| map(dng, |map| map.area = [0, -1, 6, 8])),
    ("gain that is out of range", |dng| map(dng, |map| map.gains[1] = f32::NAN)),
    ("gain that is out of range", |dng| map(dng, |map| map.gains[1] = -1.0)),
    // Applied after demosaicing, where skipping it would leave visible shading.
    ("GainMap in OpcodeList3", |dng| {
        mosaic(dng, tag::OPCODE_LIST_3, opcode_list(&[two_gains()]));
    }),
    // Colour that can't be reproduced. Without a check, each of these would import fine and then
    // fail, or come out black or white, every time it is opened.
    ("AsShotNeutral", |dng| drop(dng.shot.remove(&tag::AS_SHOT_NEUTRAL))),
    ("AsShotNeutral", |dng| neutral_of(dng, [[1, 2], [0, 1], [1, 2]])),
    ("AsShotNeutral", |dng| neutral_of(dng, [[1, 2], [0, 0], [1, 2]])),
    ("ForwardMatrix1", |dng| drop(dng.shot.remove(&tag::FORWARD_MATRIX_1))),
    ("ForwardMatrix1 has no white", |dng| {
        shot(dng, tag::FORWARD_MATRIX_1, decimals(&[1.0, -1.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0]));
    }),
    ("ForwardMatrix1 has no white", |dng| shot(dng, tag::FORWARD_MATRIX_1, decimals(&[0.0; 9]))),
    ("ForwardMatrix1 has no white", |dng| {
        shot(dng, tag::FORWARD_MATRIX_1, decimals(&diagonal([-1.0, 1.0, 1.0])));
    }),
    // Its first row adds up to 1 exactly, but to 0 in the precision colour is rendered in.
    ("white point", |dng| {
        let mut rows = [[0, 1], [0, 1], [0, 1], [0, 1], [1, 1], [0, 1], [0, 1], [0, 1], [1, 1]];
        rows[0] = [i32::MAX, 1];
        rows[1] = [1 - i32::MAX, 1];
        shot(dng, tag::FORWARD_MATRIX_1, signed_rationals(&rows));
    }),
    ("CameraCalibration1", |dng| {
        shot(
            dng,
            tag::CAMERA_CALIBRATION_1,
            decimals(&[1.0, 0.1, 0.1, 0.1, 1.0, 0.1, 0.1, 0.1, 1.0]),
        );
    }),
    ("CameraCalibration1", |dng| shot(dng, tag::CAMERA_CALIBRATION_1, decimals(&[0.0; 9]))),
    ("CameraCalibration1", |dng| {
        shot(dng, tag::CAMERA_CALIBRATION_1, decimals(&diagonal([0.0, 1.0, 1.0])));
    }),
    ("CameraCalibration1", |dng| {
        shot(dng, tag::CAMERA_CALIBRATION_1, decimals(&diagonal([-1.0, 1.0, 1.0])));
    }),
    ("CameraCalibration1", |dng| {
        shot(dng, tag::CAMERA_CALIBRATION_1, signed_rationals(&[[1, 0]; 9]));
    }),
    ("AnalogBalance", |dng| {
        shot(dng, tag::ANALOG_BALANCE, rationals(&[[1, 1], [0, 1], [1, 1]]));
    }),
    ("BaselineExposure", |dng| exposure(dng, [17, 1])),
    ("BaselineExposure", |dng| exposure(dng, [-17, 1])),
    ("BaselineExposure", |dng| exposure(dng, [i32::MAX, 1])),
    ("BaselineExposure", |dng| exposure(dng, [0, 0])),
    // Profiles that can't be blended. The first matrix never stands in for an incomplete pair.
    ("no CalibrationIlluminant1", |dng| without(dng, tag::CALIBRATION_ILLUMINANT_1)),
    ("no CalibrationIlluminant2", |dng| without(dng, tag::CALIBRATION_ILLUMINANT_2)),
    ("no ColorMatrix1", |dng| without(dng, tag::COLOR_MATRIX_1)),
    ("no ColorMatrix2", |dng| without(dng, tag::COLOR_MATRIX_2)),
    ("no ForwardMatrix1", |dng| without(dng, tag::FORWARD_MATRIX_1)),
    ("no ForwardMatrix2", |dng| without(dng, tag::FORWARD_MATRIX_2)),
    // Unknown
    ("CalibrationIlluminant2 is light source 0", |dng| {
        with(dng, tag::CALIBRATION_ILLUMINANT_2, shorts(&[0]));
    }),
    // Custom
    ("CalibrationIlluminant1 is light source 255", |dng| {
        with(dng, tag::CALIBRATION_ILLUMINANT_1, shorts(&[255]));
    }),
    ("same colour temperature", |dng| {
        with(dng, tag::CALIBRATION_ILLUMINANT_2, shorts(&[TUNGSTEN.source]));
    }),
    ("three lights", |dng| with(dng, tag::CALIBRATION_ILLUMINANT_3, shorts(&[23]))),
    ("three lights", |dng| with(dng, tag::COLOR_MATRIX_3, decimals(&DAYLIGHT.color))),
    ("three lights", |dng| with(dng, tag::FORWARD_MATRIX_3, decimals(&DAYLIGHT.forward))),
    ("ForwardMatrix2 has no white", |dng| with(dng, tag::FORWARD_MATRIX_2, decimals(&[0.0; 9]))),
    ("can't be inverted", |dng| with(dng, tag::COLOR_MATRIX_1, decimals(&[0.0; 9]))),
    ("can't be inverted", |dng| {
        with(dng, tag::COLOR_MATRIX_2, decimals(&[1.0, 1.0, 1.0, 2.0, 2.0, 2.0, 3.0, 3.0, 3.0]));
    }),
    ("visible light", |dng| {
        with(dng, tag::COLOR_MATRIX_1, decimals(&TUNGSTEN.color.map(|value| -value)));
        shot(dng, tag::COLOR_MATRIX_2, decimals(&DAYLIGHT.color.map(|value| -value)));
    }),
    ("CameraCalibration2", |dng| {
        with(dng, tag::CAMERA_CALIBRATION_2, decimals(&diagonal([1.0, 0.0, 1.0])));
    }),
    ("CameraCalibration2", |dng| with(dng, tag::CAMERA_CALIBRATION_2, decimals(&[1.0; 9]))),
    ("AnalogBalance", |dng| with(dng, tag::ANALOG_BALANCE, decimals(&[1.0, -1.0, 1.0]))),
];

fn shot(dng: &mut TestDng, tag: u16, field: Field) {
    dng.shot.insert(tag, field);
}

fn mosaic(dng: &mut TestDng, tag: u16, field: Field) {
    dng.mosaic.insert(tag, field);
}

fn nested(dng: &mut TestDng, offsets: Field) {
    mosaic(dng, tag::NEW_SUBFILE_TYPE, longs(&[1]));
    mosaic(dng, tag::SUB_IFDS, offsets);
}

fn gains(dng: &mut TestDng, list: Field) {
    mosaic(dng, tag::OPCODE_LIST_2, list);
}

fn two_gains() -> Vec<u8> {
    gain_map([0, 0, 6, 8], 1, [1, 2], &[1.0, 2.0])
}

/// Damages a gain map that would be fine.
fn map(dng: &mut TestDng, damage: fn(&mut TestGainMap)) {
    let mut map = TestGainMap::new([0, 0, 6, 8], 1, [1, 2], &[1.0, 2.0]);
    damage(&mut map);
    gains(dng, opcode_list(&[map.encode()]));
}

fn neutral_of(dng: &mut TestDng, neutral: [[u32; 2]; 3]) {
    shot(dng, tag::AS_SHOT_NEUTRAL, rationals(&neutral));
}

fn exposure(dng: &mut TestDng, stops: [i32; 2]) {
    shot(dng, tag::BASELINE_EXPOSURE, signed_rationals(&[stops]));
}

fn calibrated_for_two(dng: &mut TestDng) {
    let (_, light) = LIGHTS[1];
    calibrate(dng, &TUNGSTEN, &DAYLIGHT, neutral(light, 0.49, true));
}

/// Leaves one field out of a profile that can be blended.
fn without(dng: &mut TestDng, tag: u16) {
    calibrated_for_two(dng);
    dng.shot.remove(&tag);
}

/// Replaces one field of a profile that can be blended.
fn with(dng: &mut TestDng, tag: u16, field: Field) {
    calibrated_for_two(dng);
    shot(dng, tag, field);
}

#[test]
fn refuses_what_it_cannot_develop_and_says_why() {
    for (at, (reason, edit)) in REFUSALS.iter().enumerate() {
        let mut dng = TestDng::new();
        edit(&mut dng);
        assert_refused(reason, &dng.encode(|_, _| 0), &at.to_string());
    }
}

#[test]
fn refuses_files_cut_short_anywhere() {
    let whole = TestDng::new().encode(|_, _| 0);
    for size in [0, 1, 6, 8, 9, 100, PIXELS_AT as usize, whole.len() - 1] {
        assert_refused("incomplete", &whole[..size], &size.to_string());
    }
}

#[test]
fn refuses_files_that_are_not_tiffs() {
    assert_refused("isn't a DNG", b"This is a letter, not a negative.", "a letter");
    assert_refused("isn't a DNG", &[b"II\x2b\0\x08\0\0\0", &[0; 100][..]].concat(), "a BigTIFF");
}

/// It is refused by its length alone. Nothing in it is a DNG.
#[test]
fn refuses_files_beyond_the_size_limit() {
    let path = Path::new(env!("CARGO_TARGET_TMPDIR")).join("large.dng");
    let file = File::create_new(&path).or_else(|_| File::options().write(true).open(&path));
    file.unwrap().set_len((96 << 20) + 1).unwrap();
    let refusal = Neutral::open(&File::open(&path).unwrap()).err().unwrap();
    fs::remove_file(&path).unwrap();
    assert_eq!(refusal.to_string(), "The DNG is larger than 96 MiB.");
}

fn assert_refused(reason: &str, file: &[u8], name: &str) {
    match Neutral::open(file) {
        Err(Error::Refused(message)) => {
            assert!(message.contains(reason), "{name}: expected \"{reason}\" in: {message}");
        }
        Err(error) => panic!("{name}: {error:?} instead of \"{reason}\""),
        Ok(_) => panic!("{name}: accepted instead of \"{reason}\""),
    }
}
