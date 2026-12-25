//! Writes DNGs whose every field a test can change, remove or damage.

use std::collections::BTreeMap;

pub mod tag {
    pub const NEW_SUBFILE_TYPE: u16 = 254;
    pub const IMAGE_WIDTH: u16 = 256;
    pub const IMAGE_LENGTH: u16 = 257;
    pub const BITS_PER_SAMPLE: u16 = 258;
    pub const COMPRESSION: u16 = 259;
    pub const PHOTOMETRIC_INTERPRETATION: u16 = 262;
    pub const STRIP_OFFSETS: u16 = 273;
    pub const ORIENTATION: u16 = 274;
    pub const SAMPLES_PER_PIXEL: u16 = 277;
    pub const ROWS_PER_STRIP: u16 = 278;
    pub const STRIP_BYTE_COUNTS: u16 = 279;
    pub const SUB_IFDS: u16 = 330;
    pub const SAMPLE_FORMAT: u16 = 339;
    pub const CFA_REPEAT_PATTERN_DIM: u16 = 33421;
    pub const CFA_PATTERN: u16 = 33422;
    pub const DNG_VERSION: u16 = 50706;
    pub const CFA_PLANE_COLOR: u16 = 50710;
    pub const CFA_LAYOUT: u16 = 50711;
    pub const LINEARIZATION_TABLE: u16 = 50712;
    pub const BLACK_LEVEL_REPEAT_DIM: u16 = 50713;
    pub const BLACK_LEVEL: u16 = 50714;
    pub const BLACK_LEVEL_DELTA_H: u16 = 50715;
    pub const BLACK_LEVEL_DELTA_V: u16 = 50716;
    pub const WHITE_LEVEL: u16 = 50717;
    pub const DEFAULT_SCALE: u16 = 50718;
    pub const DEFAULT_CROP_ORIGIN: u16 = 50719;
    pub const DEFAULT_CROP_SIZE: u16 = 50720;
    pub const COLOR_MATRIX_1: u16 = 50721;
    pub const COLOR_MATRIX_2: u16 = 50722;
    pub const CAMERA_CALIBRATION_1: u16 = 50723;
    pub const CAMERA_CALIBRATION_2: u16 = 50724;
    pub const ANALOG_BALANCE: u16 = 50727;
    pub const AS_SHOT_NEUTRAL: u16 = 50728;
    pub const BASELINE_EXPOSURE: u16 = 50730;
    pub const CALIBRATION_ILLUMINANT_1: u16 = 50778;
    pub const CALIBRATION_ILLUMINANT_2: u16 = 50779;
    pub const ACTIVE_AREA: u16 = 50829;
    pub const CAMERA_CALIBRATION_SIGNATURE: u16 = 50931;
    pub const PROFILE_CALIBRATION_SIGNATURE: u16 = 50932;
    pub const FORWARD_MATRIX_1: u16 = 50964;
    pub const FORWARD_MATRIX_2: u16 = 50965;
    pub const ROW_INTERLEAVE_FACTOR: u16 = 50975;
    pub const OPCODE_LIST_1: u16 = 51008;
    pub const OPCODE_LIST_2: u16 = 51009;
    pub const OPCODE_LIST_3: u16 = 51022;
    pub const CALIBRATION_ILLUMINANT_3: u16 = 52529;
    pub const COLOR_MATRIX_3: u16 = 52531;
    pub const FORWARD_MATRIX_3: u16 = 52532;
    pub const COLUMN_INTERLEAVE_FACTOR: u16 = 52547;
}

/// A TIFF field as stored: `count` can be made to disagree with the words it holds.
#[derive(Clone)]
pub struct Field {
    pub kind: u16,
    pub count: u32,
    word_bytes: usize,
    words: Vec<u32>,
}

fn field(kind: u16, count: usize, word_bytes: usize, words: Vec<u32>) -> Field {
    Field { kind, count: count as u32, word_bytes, words }
}

pub fn bytes(values: &[u8]) -> Field {
    field(1, values.len(), 1, values.iter().map(|&value| value.into()).collect())
}

pub fn text(value: &[u8]) -> Field {
    Field { kind: 2, ..bytes(value) }
}

pub fn undefined(value: &[u8]) -> Field {
    Field { kind: 7, ..bytes(value) }
}

pub fn shorts(values: &[u16]) -> Field {
    field(3, values.len(), 2, values.iter().map(|&value| value.into()).collect())
}

pub fn longs(values: &[u32]) -> Field {
    field(4, values.len(), 4, values.to_vec())
}

pub fn signed_longs(values: &[i32]) -> Field {
    field(9, values.len(), 4, values.iter().map(|value| value.cast_unsigned()).collect())
}

pub fn rationals(values: &[[u32; 2]]) -> Field {
    field(5, values.len(), 4, values.concat())
}

pub fn signed_rationals(values: &[[i32; 2]]) -> Field {
    let words = values.iter().flatten().map(|value| value.cast_unsigned()).collect();
    field(10, values.len(), 4, words)
}

/// Signed rationals to six decimal places.
pub fn decimals(values: &[f64]) -> Field {
    let millionth = |value: &f64| [(value * 1e6).round() as i32, 1_000_000];
    signed_rationals(&values.iter().map(millionth).collect::<Vec<_>>())
}

impl Field {
    /// The same words under a `count` that doesn't match them.
    pub fn claiming(self, count: u32) -> Self {
        Self { count, ..self }
    }

    fn encode(&self, big_endian: bool) -> Vec<u8> {
        self.words.iter().flat_map(|&word| pack(word, self.word_bytes, big_endian)).collect()
    }
}

/// The low `bytes` bytes of `word`.
pub fn pack(word: u32, bytes: usize, big_endian: bool) -> Vec<u8> {
    if big_endian {
        word.to_be_bytes()[4 - bytes..].into()
    } else {
        word.to_le_bytes()[..bytes].into()
    }
}

/// An RGGB negative. Its strips are stored last to first, so readers must follow the offsets.
#[derive(Clone)]
pub struct TestDng {
    /// Fields describing the shot, always in the first directory.
    pub shot: BTreeMap<u16, Field>,
    /// Fields describing the mosaic.
    pub mosaic: BTreeMap<u16, Field>,
    pub big_endian: bool,
    /// Whether the first directory is a JPEG preview that points to the mosaic.
    pub preview: bool,
    pub width: usize,
    pub height: usize,
    pub rows_per_strip: usize,
}

/// A change to a good file.
pub type Edit = fn(&mut TestDng);

pub const PIXELS_AT: u32 = 8192;
pub const MOSAIC_DIRECTORY_AT: u32 = 2048;

impl TestDng {
    /// 8 x 6 sites in three strips.
    pub fn new() -> Self {
        Self::sized(8, 6, 2)
    }

    pub fn sized(width: usize, height: usize, rows_per_strip: usize) -> Self {
        let shot = [
            (tag::ORIENTATION, shorts(&[6])),
            (tag::DNG_VERSION, bytes(&[1, 4, 0, 0])),
            (tag::AS_SHOT_NEUTRAL, rationals(&[[1, 2], [1, 1], [5, 8]])),
            (
                tag::FORWARD_MATRIX_1,
                signed_rationals(
                    &[446, 394, 146, 227, 734, 62, -14, 99, 731].map(|value| [value, 1024]),
                ),
            ),
        ];
        let row_bytes = width * 2;
        let strips = || (0..height).step_by(rows_per_strip);
        let offsets: Vec<_> = strips()
            .map(|first| (height - (first + rows_per_strip).min(height)) * row_bytes)
            .map(|offset| PIXELS_AT + offset as u32)
            .collect();
        let sizes: Vec<_> =
            strips().map(|first| (rows_per_strip.min(height - first) * row_bytes) as u32).collect();
        let mosaic = [
            (tag::NEW_SUBFILE_TYPE, longs(&[0])),
            (tag::IMAGE_WIDTH, longs(&[width as u32])),
            (tag::IMAGE_LENGTH, longs(&[height as u32])),
            (tag::BITS_PER_SAMPLE, shorts(&[16])),
            (tag::COMPRESSION, shorts(&[1])),
            (tag::PHOTOMETRIC_INTERPRETATION, shorts(&[32803])), // Colour filter array
            (tag::STRIP_OFFSETS, longs(&offsets)),
            (tag::SAMPLES_PER_PIXEL, shorts(&[1])),
            (tag::ROWS_PER_STRIP, longs(&[rows_per_strip as u32])),
            (tag::STRIP_BYTE_COUNTS, longs(&sizes)),
            (tag::CFA_REPEAT_PATTERN_DIM, shorts(&[2, 2])),
            (tag::CFA_PATTERN, bytes(&[0, 1, 1, 2])),
            (tag::WHITE_LEVEL, longs(&[1000])),
        ];
        Self {
            shot: shot.into(),
            mosaic: mosaic.into(),
            big_endian: false,
            preview: false,
            width,
            height,
            rows_per_strip,
        }
    }

    pub fn encode(&self, sample: impl Fn(usize, usize) -> u16) -> Vec<u8> {
        let mut file = vec![0; PIXELS_AT as usize + self.width * self.height * 2];
        file[..2].copy_from_slice(if self.big_endian { b"MM" } else { b"II" });
        self.put(&mut file, 2, 2, 42);
        self.put(&mut file, 4, 4, 8);
        if self.preview {
            let jpeg = [
                (tag::NEW_SUBFILE_TYPE, longs(&[1])),
                (tag::IMAGE_WIDTH, longs(&[2])),
                (tag::IMAGE_LENGTH, longs(&[2])),
                (tag::COMPRESSION, shorts(&[7])),
                (tag::PHOTOMETRIC_INTERPRETATION, shorts(&[6])),
                (tag::SUB_IFDS, longs(&[MOSAIC_DIRECTORY_AT])),
            ];
            let first = self.shot.clone().into_iter().chain(jpeg).collect();
            self.put_directory(&mut file, 8, &first);
            self.put_directory(&mut file, MOSAIC_DIRECTORY_AT as usize, &self.mosaic);
        } else {
            let first = self.shot.clone().into_iter().chain(self.mosaic.clone()).collect();
            self.put_directory(&mut file, 8, &first);
        }
        for y in 0..self.height {
            let strip_end = (y / self.rows_per_strip + 1) * self.rows_per_strip;
            let stored = self.height - strip_end.min(self.height) + y % self.rows_per_strip;
            for x in 0..self.width {
                let at = PIXELS_AT as usize + (stored * self.width + x) * 2;
                self.put(&mut file, at, 2, sample(x, y).into());
            }
        }
        file
    }

    fn put(&self, file: &mut [u8], at: usize, bytes: usize, word: u32) {
        file[at..at + bytes].copy_from_slice(&pack(word, bytes, self.big_endian));
    }

    /// Writes the entries, then the values too long to sit inside them.
    fn put_directory(&self, file: &mut [u8], at: usize, fields: &BTreeMap<u16, Field>) {
        self.put(file, at, 2, fields.len() as u32);
        let mut value_at = at + 2 + fields.len() * 12 + 4;
        for (index, (&tag, field)) in fields.iter().enumerate() {
            let entry = at + 2 + index * 12;
            self.put(file, entry, 2, tag.into());
            self.put(file, entry + 2, 2, field.kind.into());
            self.put(file, entry + 4, 4, field.count);
            let value = field.encode(self.big_endian);
            if value.len() <= 4 {
                file[entry + 8..][..value.len()].copy_from_slice(&value);
            } else {
                self.put(file, entry + 8, 4, value_at as u32);
                file[value_at..][..value.len()].copy_from_slice(&value);
                value_at += value.len();
            }
        }
        assert!(value_at <= PIXELS_AT as usize, "the directory runs into the pixels");
    }
}

/// An opcode list, which is big-endian whatever the byte order of the file.
pub fn opcode_list(opcodes: &[Vec<u8>]) -> Field {
    let count = opcodes.len() as u32;
    undefined(&[&count.to_be_bytes()[..], &opcodes.concat()].concat())
}

pub fn opcode(id: i32, optional: bool, data: &[u8]) -> Vec<u8> {
    let header = [id, 0x0103_0000, optional.into(), data.len() as i32];
    [&header.map(i32::to_be_bytes).concat(), data].concat()
}

/// A GainMap opcode, flagged optional as Camera2 does.
#[derive(Clone)]
pub struct TestGainMap {
    /// Top, left, bottom and right.
    pub area: [i32; 4],
    /// Down and across.
    pub pitch: [i32; 2],
    /// Rows and columns.
    pub grid: [i32; 2],
    /// Down and across.
    pub spacing: [f64; 2],
    pub origin: [f64; 2],
    pub gains: Vec<f32>,
}

impl TestGainMap {
    /// Evenly spaced from edge to edge.
    pub fn new(area: [i32; 4], pitch: i32, grid: [i32; 2], gains: &[f32]) -> Self {
        let spacing = grid.map(|points| 1.0 / f64::from((points - 1).max(1)));
        Self { area, pitch: [pitch; 2], grid, spacing, origin: [0.0; 2], gains: gains.to_vec() }
    }

    pub fn encode(&self) -> Vec<u8> {
        let ints = [&self.area[..], &[0, 1], &self.pitch, &self.grid].concat();
        let ints = ints.iter().flat_map(|value| value.to_be_bytes());
        let doubles = [self.spacing, self.origin].concat();
        let doubles = doubles.iter().flat_map(|value| value.to_be_bytes());
        let gains = self.gains.iter().flat_map(|gain| gain.to_be_bytes());
        let data = ints.chain(doubles).chain(1i32.to_be_bytes()).chain(gains);
        opcode(9, true, &data.collect::<Vec<_>>())
    }
}

/// See [`TestGainMap::new`].
pub fn gain_map(area: [i32; 4], pitch: i32, grid: [i32; 2], gains: &[f32]) -> Vec<u8> {
    TestGainMap::new(area, pitch, grid, gains).encode()
}
