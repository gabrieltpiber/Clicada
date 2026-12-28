//! Writes a finished scan as a baseline JPEG that keeps the colour of every single pixel.
//!
//! The encoder of Android averages colour over squares of 2 x 2 pixels (4:2:0). That takes away much of the
//! grain, whose layers of dye differ from pixel to pixel. This one stores all three components at full size
//! (4:4:4), with the quantization and Huffman tables of Annex K of ITU-T T.81.
//!
//! Each line of blocks ends in a restart marker. So lines don't depend on each other, and any thread can
//! encode any of them. The number of threads changes no byte.

use std::f32::consts::FRAC_1_SQRT_2;
use std::{array, mem};

use crate::error::{Result, collect, ensure};
use crate::workers::share;

/// Pixels on each side of a block.
const SIDE: usize = 8;
const PIXEL_BYTES: usize = 4;

/// The longest side that the header has room for.
const MAX_SIDE: usize = u16::MAX as usize;

/// More than a block of each component can take: each of the 64 numbers has at most 16 bits of code and 11 of its
/// own, and all bytes could need another one after them.
const MAX_UNIT_BYTES: usize = 3 * 2 * 64 * (16 + 11) / 8 + 16;

/// How many lines of blocks each thread gets before the finished ones are put together. More would
/// take more memory, and fewer would start threads more often.
const LINES_PER_THREAD: usize = 16;

/// A picture of sRGB pixels, each with a byte for red, green, blue and one that is ignored.
#[derive(Clone, Copy)]
pub struct Picture<'a> {
    pub bytes: &'a [u8],
    pub width: usize,
    pub height: usize,
    /// Bytes from one row to the next.
    pub stride: usize,
}

/// Encodes a picture at a `quality` from 1 to 100, on the scale that libjpeg uses.
pub fn encode(picture: Picture, quality: u32, threads: usize) -> Result<Vec<u8>> {
    let Picture { bytes, width, height, stride } = picture;
    ensure!((1..=100).contains(&quality), "The JPEG quality is {quality}, and not from 1 to 100.");
    ensure!(
        (1..=MAX_SIDE).contains(&width) && (1..=MAX_SIDE).contains(&height),
        "The picture is {width}x{height}. A JPEG has from 1 to {MAX_SIDE} pixels a side."
    );
    let row = width * PIXEL_BYTES;
    let needed = stride.checked_mul(height - 1).and_then(|before| before.checked_add(row));
    ensure!(
        stride >= row && needed.is_some_and(|needed| needed <= bytes.len()),
        "The picture has fewer bytes than its {width}x{height} pixels need."
    );

    let components = [&LUMA, &CHROMA].map(|kind| Component::new(kind, quality));
    let mut jpeg = Vec::new();
    jpeg.try_reserve(HEADER_BYTES)?;
    write_header(&mut jpeg, width, height, &components);

    let lines = height.div_ceil(SIDE);
    let threads = threads.clamp(1, lines);
    let mut workers = vec![(); threads];
    let mut finished =
        collect((0..lines.min(threads * LINES_PER_THREAD)).map(|_| Line::default()))?;
    for first in (0..lines).step_by(finished.len()) {
        share(&mut workers, finished.iter_mut().zip(first..lines), |(), (line, at)| {
            line.result = line.encode(&picture, at, &components);
        });
        for (line, at) in finished.iter_mut().zip(first..lines) {
            mem::replace(&mut line.result, Ok(()))?;
            jpeg.try_reserve(line.bytes.len() + 2)?;
            jpeg.extend_from_slice(&line.bytes);
            let last = at + 1 == lines;
            jpeg.extend([0xff, if last { END } else { RESTART + (at % 8) as u8 }]);
        }
    }
    Ok(jpeg)
}

/// A line of blocks. It keeps its memory for the next one.
struct Line {
    bytes: Vec<u8>,
    result: Result<()>,
}

impl Default for Line {
    fn default() -> Self {
        Self { bytes: Vec::new(), result: Ok(()) }
    }
}

impl Line {
    /// Encodes the line `at` this place from the top.
    fn encode(&mut self, picture: &Picture, at: usize, tables: &[Component; 2]) -> Result<()> {
        self.bytes.clear();
        let mut bits = Bits { bytes: &mut self.bytes, waiting: 0, count: 0 };
        let mut before = [0; 3];
        for left in (0..picture.width).step_by(SIDE) {
            bits.bytes.try_reserve(MAX_UNIT_BYTES)?;
            let blocks = split(&pixels(picture, left, at * SIDE));
            for ((block, before), table) in blocks.into_iter().zip(&mut before).zip([0, 1, 1]) {
                let table = &tables[table];
                bits.block(&table.quantize(transform(block)), before, table);
            }
        }
        bits.finish();
        Ok(())
    }
}

/// The pixels of the block at this place. Where it leaves the picture, the last row and column go on.
fn pixels(picture: &Picture, left: usize, top: usize) -> [[u8; SIDE * PIXEL_BYTES]; SIDE] {
    let inside = left + SIDE <= picture.width;
    array::from_fn(|y| {
        let row = &picture.bytes[(top + y).min(picture.height - 1) * picture.stride..];
        if inside {
            return *row[left * PIXEL_BYTES..].first_chunk().expect("the row has this block");
        }
        array::from_fn(|at| {
            let x = (left + at / PIXEL_BYTES).min(picture.width - 1);
            row[x * PIXEL_BYTES + at % PIXEL_BYTES]
        })
    })
}

type Block = [[f32; SIDE]; SIDE];

/// Splits pixels into the Y, Cb and Cr of JFIF, all of them around zero.
fn split(pixels: &[[u8; SIDE * PIXEL_BYTES]; SIDE]) -> [Block; 3] {
    let mut blocks = [Block::default(); 3];
    let [luma, blue, red] = &mut blocks;
    for (y, row) in pixels.iter().enumerate() {
        for x in 0..SIDE {
            let [r, g, b] = [0, 1, 2].map(|channel| f32::from(row[x * PIXEL_BYTES + channel]));
            luma[y][x] = 0.299 * r + 0.587 * g + 0.114 * b - 128.0;
            blue[y][x] = -0.168_735_89 * r - 0.331_264_1 * g + 0.5 * b;
            red[y][x] = 0.5 * r - 0.418_687_6 * g - 0.081_312_41 * b;
        }
    }
    blocks
}

/// The cosine transform of a block, with rows and columns swapped. Each number still has the scale that
/// [`Component::new`] takes away again.
fn transform(mut block: Block) -> Block {
    transform_columns(&mut block);
    block = array::from_fn(|y| array::from_fn(|x| block[x][y]));
    transform_columns(&mut block);
    block
}

/// The transform of Arai, Agui and Nakajima, for all eight columns at once.
fn transform_columns(rows: &mut Block) {
    fn add(a: [f32; SIDE], b: [f32; SIDE]) -> [f32; SIDE] {
        array::from_fn(|x| a[x] + b[x])
    }
    fn sub(a: [f32; SIDE], b: [f32; SIDE]) -> [f32; SIDE] {
        array::from_fn(|x| a[x] - b[x])
    }
    fn times(a: [f32; SIDE], factor: f32) -> [f32; SIDE] {
        a.map(|value| value * factor)
    }
    let [r0, r1, r2, r3, r4, r5, r6, r7] = *rows;
    let [s0, s1, s2, s3] = [add(r0, r7), add(r1, r6), add(r2, r5), add(r3, r4)];
    let [d0, d1, d2, d3] = [sub(r0, r7), sub(r1, r6), sub(r2, r5), sub(r3, r4)];

    let [outer, inner] = [add(s0, s3), add(s1, s2)];
    let [far, near] = [sub(s0, s3), sub(s1, s2)];
    let turned = times(add(near, far), FRAC_1_SQRT_2);
    rows[0] = add(outer, inner);
    rows[4] = sub(outer, inner);
    rows[2] = add(far, turned);
    rows[6] = sub(far, turned);

    let [low, middle, high] = [add(d3, d2), add(d2, d1), add(d1, d0)];
    let shared = times(sub(low, high), 0.382_683_43);
    let low = add(times(low, 0.541_196_1), shared);
    let high = add(times(high, 1.306_563), shared);
    let middle = times(middle, FRAC_1_SQRT_2);
    let [plus, minus] = [add(d0, middle), sub(d0, middle)];
    rows[5] = add(minus, low);
    rows[3] = sub(minus, low);
    rows[1] = add(plus, high);
    rows[7] = sub(plus, high);
}

/// What Annex K suggests for a kind of component.
struct Kind {
    /// What the numbers of a block are divided by at quality 50, row by row.
    steps: [u8; 64],
    dc: Codes,
    ac: Codes,
}

/// A Huffman table as the file has it: how many codes there are of each length from 1 to 16 bits, and what
/// they stand for, shortest first.
struct Codes {
    counts: [u8; 16],
    symbols: &'static [u8],
}

/// How to encode a component at some quality.
struct Component {
    kind: &'static Kind,
    /// What the numbers of a block are divided by, in the order of the file.
    steps: [u8; 64],
    /// What to multiply them by instead, in the order that [`transform`] leaves them in.
    factors: [f32; 64],
    dc: Huffman,
    ac: Huffman,
}

impl Component {
    fn new(kind: &'static Kind, quality: u32) -> Self {
        let percent = if quality < 50 { 5000 / quality } else { 200 - 2 * quality };
        let step = |at: usize| ((u32::from(kind.steps[at]) * percent + 50) / 100).clamp(1, 255);
        // How much too large the transform makes a row or column.
        let scale = |at: usize| {
            let turn = std::f64::consts::PI / 16.0 * at as f64;
            if at == 0 { 1.0 } else { turn.cos() * std::f64::consts::SQRT_2 }
        };
        Self {
            kind,
            steps: ORDER.map(|at| step(usize::from(at)) as u8),
            factors: array::from_fn(|at| {
                let (x, y) = (at / SIDE, at % SIDE);
                (1.0 / (8.0 * scale(x) * scale(y) * f64::from(step(y * SIDE + x)))) as f32
            }),
            dc: Huffman::new(&kind.dc),
            ac: Huffman::new(&kind.ac),
        }
    }

    /// The numbers to store for a [transformed](transform) block, in the order of the file.
    fn quantize(&self, block: Block) -> [i32; 64] {
        // Adding this leaves no bits for a fraction, so it rounds without a function call. The rest is the number.
        const ROUND: f32 = 12_582_912.0;
        let block = block.as_flattened();
        let rounded: [i32; 64] = array::from_fn(|at| {
            (block[at] * self.factors[at] + ROUND).to_bits() as i32 - ROUND.to_bits() as i32
        });
        ORDER.map(|at| rounded[usize::from(at) % SIDE * SIDE + usize::from(at) / SIDE])
    }
}

/// The code of each symbol and its length in bits, which is 0 for one without a code.
struct Huffman([(u16, u8); 256]);

impl Huffman {
    fn new(codes: &Codes) -> Self {
        let mut table = [(0, 0); 256];
        let lengths =
            (1..).zip(codes.counts).flat_map(|(length, count)| (0..count).map(move |_| length));
        let mut next = 0_u16;
        let mut last = 1;
        for (&symbol, length) in codes.symbols.iter().zip(lengths) {
            next <<= length - last;
            last = length;
            table[usize::from(symbol)] = (next, length);
            next += 1;
        }
        Self(table)
    }
}

/// Collects bits into bytes, for which there has to be room already.
struct Bits<'a> {
    bytes: &'a mut Vec<u8>,
    /// The last `count` bits of this haven't become bytes yet. There are fewer than 32.
    waiting: u64,
    count: u32,
}

impl Bits<'_> {
    /// Adds the numbers of a block. The first is stored as its difference from the one `before`, and then takes
    /// its place.
    fn block(&mut self, numbers: &[i32; 64], before: &mut i32, table: &Component) {
        self.number(numbers[0] - mem::replace(before, numbers[0]), 0, &table.dc);
        let mut zeros = 0;
        for &number in &numbers[1..] {
            if number == 0 {
                zeros += 1;
                continue;
            }
            while zeros > 15 {
                self.number(0, 15, &table.ac);
                zeros -= 16;
            }
            self.number(number, zeros, &table.ac);
            zeros = 0;
        }
        if zeros > 0 {
            self.number(0, 0, &table.ac); // Nothing but zeros from here on.
        }
    }

    /// Adds a number that comes after so many `zeros`: the code for how many bits it has, and then those.
    fn number(&mut self, number: i32, zeros: u32, table: &Huffman) {
        let size = u32::BITS - number.unsigned_abs().leading_zeros();
        // Negative ones are stored one lower, so that they begin with a 0.
        let own = (number + (number >> 31)) as u32 & ((1 << size) - 1);
        let (code, length) = table.0[(zeros << 4 | size) as usize];
        debug_assert!(length > 0, "There is no code for {number} after {zeros} zeros.");
        self.add(u32::from(code) << size | own, u32::from(length) + size);
    }

    /// Adds the last `count` bits of `bits`, which are at most 32.
    fn add(&mut self, bits: u32, count: u32) {
        self.waiting = self.waiting << count | u64::from(bits);
        self.count += count;
        if self.count < 32 {
            return;
        }
        self.count -= 32;
        let word = (self.waiting >> self.count) as u32;
        // Whether any of the four bytes is 0xff.
        if (!word).wrapping_sub(0x0101_0101) & word & 0x8080_8080 == 0 {
            self.bytes.extend_from_slice(&word.to_be_bytes());
        } else {
            word.to_be_bytes().into_iter().for_each(|byte| self.stuff(byte));
        }
    }

    /// Fills up the last byte with ones.
    fn finish(mut self) {
        let missing = self.count.wrapping_neg() % 8;
        self.add((1 << missing) - 1, missing);
        while self.count > 0 {
            self.count -= 8;
            self.stuff((self.waiting >> self.count) as u8);
        }
    }

    /// Adds a byte. A 0xff would begin a marker, unless a zero follows.
    fn stuff(&mut self, byte: u8) {
        self.bytes.push(byte);
        if byte == 0xff {
            self.bytes.push(0);
        }
    }
}

const START: u8 = 0xd8;
const RESTART: u8 = 0xd0;
const END: u8 = 0xd9;

/// Room for all that comes before the first line, which is always as long.
const HEADER_BYTES: usize = 1200;

fn write_header(jpeg: &mut Vec<u8>, width: usize, height: usize, components: &[Component; 2]) {
    jpeg.extend([0xff, START]);
    let mut segment = |marker: u8, parts: &[&[u8]]| {
        let length = 2 + parts.iter().map(|part| part.len()).sum::<usize>();
        jpeg.extend([0xff, marker]);
        jpeg.extend((length as u16).to_be_bytes());
        parts.iter().for_each(|part| jpeg.extend_from_slice(part));
    };
    // Both fit into two bytes, and so does the number of blocks across.
    let [width_bytes, height_bytes] = [width, height].map(|side| (side as u16).to_be_bytes());
    let across = (width.div_ceil(SIDE) as u16).to_be_bytes();

    // Version 1.1, with square pixels of no particular size and no thumbnail.
    segment(0xe0, &[b"JFIF\0", &[1, 1, 0, 0, 1, 0, 1, 0, 0]]);
    let profile = SRGB_PROFILE.map(u32::to_be_bytes);
    segment(0xe2, &[b"ICC_PROFILE\0", &[1, 1], profile.as_flattened()]);
    for (id, component) in (0..).zip(components) {
        segment(0xdb, &[&[id], &component.steps]);
    }
    // Eight bits, then each component with its sampling factors, 1 x 1, and quantization table.
    let frame = [3, 1, 0x11, 0, 2, 0x11, 1, 3, 0x11, 1];
    segment(0xc0, &[&[8], &height_bytes, &width_bytes, &frame]);
    for (id, component) in (0..).zip(components) {
        for (class, codes) in [(0x00, &component.kind.dc), (0x10, &component.kind.ac)] {
            segment(0xc4, &[&[class | id], &codes.counts, codes.symbols]);
        }
    }
    segment(0xdd, &[&across]);
    // Each component with its Huffman tables, then all 64 numbers at once.
    segment(0xda, &[&[3, 1, 0x00, 2, 0x11, 3, 0x11, 0, 63, 0]]);
}

/// The order in which the file has the numbers of a block, whose rows count from 0, 8, 16 and so on.
const ORDER: [u8; 64] = [
    0, 1, 8, 16, 9, 2, 3, 10, 17, 24, 32, 25, 18, 11, 4, 5, 12, 19, 26, 33, 40, 48, 41, 34, 27, 20,
    13, 6, 7, 14, 21, 28, 35, 42, 49, 56, 57, 50, 43, 36, 29, 22, 15, 23, 30, 37, 44, 51, 58, 59,
    52, 45, 38, 31, 39, 46, 53, 60, 61, 54, 47, 55, 62, 63,
];

const LUMA: Kind = Kind {
    steps: [
        16, 11, 10, 16, 24, 40, 51, 61, //
        12, 12, 14, 19, 26, 58, 60, 55, //
        14, 13, 16, 24, 40, 57, 69, 56, //
        14, 17, 22, 29, 51, 87, 80, 62, //
        18, 22, 37, 56, 68, 109, 103, 77, //
        24, 35, 55, 64, 81, 104, 113, 92, //
        49, 64, 78, 87, 103, 121, 120, 101, //
        72, 92, 95, 98, 112, 100, 103, 99,
    ],
    dc: Codes {
        counts: [0, 1, 5, 1, 1, 1, 1, 1, 1, 0, 0, 0, 0, 0, 0, 0],
        symbols: &[0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11],
    },
    ac: Codes {
        counts: [0, 2, 1, 3, 3, 2, 4, 3, 5, 5, 4, 4, 0, 0, 1, 125],
        symbols: &[
            0x01, 0x02, 0x03, 0x00, 0x04, 0x11, 0x05, 0x12, 0x21, 0x31, 0x41, 0x06, 0x13, 0x51,
            0x61, 0x07, 0x22, 0x71, 0x14, 0x32, 0x81, 0x91, 0xa1, 0x08, 0x23, 0x42, 0xb1, 0xc1,
            0x15, 0x52, 0xd1, 0xf0, 0x24, 0x33, 0x62, 0x72, 0x82, 0x09, 0x0a, 0x16, 0x17, 0x18,
            0x19, 0x1a, 0x25, 0x26, 0x27, 0x28, 0x29, 0x2a, 0x34, 0x35, 0x36, 0x37, 0x38, 0x39,
            0x3a, 0x43, 0x44, 0x45, 0x46, 0x47, 0x48, 0x49, 0x4a, 0x53, 0x54, 0x55, 0x56, 0x57,
            0x58, 0x59, 0x5a, 0x63, 0x64, 0x65, 0x66, 0x67, 0x68, 0x69, 0x6a, 0x73, 0x74, 0x75,
            0x76, 0x77, 0x78, 0x79, 0x7a, 0x83, 0x84, 0x85, 0x86, 0x87, 0x88, 0x89, 0x8a, 0x92,
            0x93, 0x94, 0x95, 0x96, 0x97, 0x98, 0x99, 0x9a, 0xa2, 0xa3, 0xa4, 0xa5, 0xa6, 0xa7,
            0xa8, 0xa9, 0xaa, 0xb2, 0xb3, 0xb4, 0xb5, 0xb6, 0xb7, 0xb8, 0xb9, 0xba, 0xc2, 0xc3,
            0xc4, 0xc5, 0xc6, 0xc7, 0xc8, 0xc9, 0xca, 0xd2, 0xd3, 0xd4, 0xd5, 0xd6, 0xd7, 0xd8,
            0xd9, 0xda, 0xe1, 0xe2, 0xe3, 0xe4, 0xe5, 0xe6, 0xe7, 0xe8, 0xe9, 0xea, 0xf1, 0xf2,
            0xf3, 0xf4, 0xf5, 0xf6, 0xf7, 0xf8, 0xf9, 0xfa,
        ],
    },
};

const CHROMA: Kind = Kind {
    steps: [
        17, 18, 24, 47, 99, 99, 99, 99, //
        18, 21, 26, 66, 99, 99, 99, 99, //
        24, 26, 56, 99, 99, 99, 99, 99, //
        47, 66, 99, 99, 99, 99, 99, 99, //
        99, 99, 99, 99, 99, 99, 99, 99, //
        99, 99, 99, 99, 99, 99, 99, 99, //
        99, 99, 99, 99, 99, 99, 99, 99, //
        99, 99, 99, 99, 99, 99, 99, 99,
    ],
    dc: Codes {
        counts: [0, 3, 1, 1, 1, 1, 1, 1, 1, 1, 1, 0, 0, 0, 0, 0],
        symbols: &[0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11],
    },
    ac: Codes {
        counts: [0, 2, 1, 2, 4, 4, 3, 4, 7, 5, 4, 4, 0, 1, 2, 119],
        symbols: &[
            0x00, 0x01, 0x02, 0x03, 0x11, 0x04, 0x05, 0x21, 0x31, 0x06, 0x12, 0x41, 0x51, 0x07,
            0x61, 0x71, 0x13, 0x22, 0x32, 0x81, 0x08, 0x14, 0x42, 0x91, 0xa1, 0xb1, 0xc1, 0x09,
            0x23, 0x33, 0x52, 0xf0, 0x15, 0x62, 0x72, 0xd1, 0x0a, 0x16, 0x24, 0x34, 0xe1, 0x25,
            0xf1, 0x17, 0x18, 0x19, 0x1a, 0x26, 0x27, 0x28, 0x29, 0x2a, 0x35, 0x36, 0x37, 0x38,
            0x39, 0x3a, 0x43, 0x44, 0x45, 0x46, 0x47, 0x48, 0x49, 0x4a, 0x53, 0x54, 0x55, 0x56,
            0x57, 0x58, 0x59, 0x5a, 0x63, 0x64, 0x65, 0x66, 0x67, 0x68, 0x69, 0x6a, 0x73, 0x74,
            0x75, 0x76, 0x77, 0x78, 0x79, 0x7a, 0x82, 0x83, 0x84, 0x85, 0x86, 0x87, 0x88, 0x89,
            0x8a, 0x92, 0x93, 0x94, 0x95, 0x96, 0x97, 0x98, 0x99, 0x9a, 0xa2, 0xa3, 0xa4, 0xa5,
            0xa6, 0xa7, 0xa8, 0xa9, 0xaa, 0xb2, 0xb3, 0xb4, 0xb5, 0xb6, 0xb7, 0xb8, 0xb9, 0xba,
            0xc2, 0xc3, 0xc4, 0xc5, 0xc6, 0xc7, 0xc8, 0xc9, 0xca, 0xd2, 0xd3, 0xd4, 0xd5, 0xd6,
            0xd7, 0xd8, 0xd9, 0xda, 0xe2, 0xe3, 0xe4, 0xe5, 0xe6, 0xe7, 0xe8, 0xe9, 0xea, 0xf2,
            0xf3, 0xf4, 0xf5, 0xf6, 0xf7, 0xf8, 0xf9, 0xfa,
        ],
    },
};

/// Says that the colours are sRGB, as Android does in its own JPEGs. Without it, some programs would show them
/// as strong as the screen can. It is an ICC profile of version 4.3, in whole words as all its parts are.
const SRGB_PROFILE: [u32; 106] = {
    const fn tag(name: &[u8; 4]) -> u32 {
        u32::from_be_bytes(*name)
    }
    [
        // The header: its size and version, a screen with red, green and blue, and when it was made.
        424,
        0,
        0x0430_0000,
        tag(b"mntr"),
        tag(b"RGB "),
        tag(b"XYZ "),
        0x07ea_000c,
        0x001c_0000,
        0,
        tag(b"acsp"),
        0,
        0,
        0,
        0,
        0,
        0,
        0,
        0xf6d6,
        0x1_0000,
        0xd32d,
        0,
        0,
        0,
        0,
        0,
        0,
        0,
        0,
        0,
        0,
        0,
        0,
        // Where each part is, and how long.
        9,
        tag(b"desc"),
        240,
        36,
        tag(b"rXYZ"),
        276,
        20,
        tag(b"gXYZ"),
        296,
        20,
        tag(b"bXYZ"),
        316,
        20,
        tag(b"wtpt"),
        336,
        20,
        tag(b"rTRC"),
        356,
        32,
        tag(b"gTRC"),
        356,
        32,
        tag(b"bTRC"),
        356,
        32,
        tag(b"cprt"),
        388,
        36,
        // Its name, "sRGB".
        tag(b"mluc"),
        0,
        1,
        12,
        tag(b"enUS"),
        8,
        28,
        0x0073_0052,
        0x0047_0042,
        // The primaries and white, as seen under D50. Numbers count 1/65536.
        tag(b"XYZ "),
        0,
        0x6fa2,
        0x38f5,
        0x0390,
        tag(b"XYZ "),
        0,
        0x6299,
        0xb785,
        0x18da,
        tag(b"XYZ "),
        0,
        0x24a0,
        0x0f84,
        0xb6cf,
        tag(b"XYZ "),
        0,
        0xf6d6,
        0x1_0000,
        0xd32d,
        // The curve: ((x + 0.055) / 1.055)^2.4, or x / 12.92 below 0.04045.
        tag(b"para"),
        0,
        0x0003_0000,
        0x2_6666,
        0xf2a7,
        0x0d59,
        0x13d0,
        0x0a5b,
        // Its rights, "CC0".
        tag(b"mluc"),
        0,
        1,
        12,
        tag(b"enUS"),
        6,
        28,
        0x0043_0043,
        0x0030_0000,
    ]
};
