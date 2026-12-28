//! Reads the JPEGs of the engine with a decoder of its own, which is slow but follows ITU-T T.81 to the letter.

use std::collections::HashMap;
use std::f64::consts::{FRAC_1_SQRT_2, PI};

use clicada_engine::Error;
use clicada_engine::jpeg::{Picture, encode};

type Rgb = [u8; 3];

/// A picture with bytes to skip at the end of each row, and an alpha that must not matter.
struct Image {
    bytes: Vec<u8>,
    width: usize,
    height: usize,
}

impl Image {
    const GAP: usize = 12;

    fn new(width: usize, height: usize, mut pixel: impl FnMut(usize, usize) -> Rgb) -> Self {
        let mut bytes = Vec::new();
        for y in 0..height {
            for x in 0..width {
                bytes.extend(pixel(x, y));
                bytes.push((x * y) as u8);
            }
            bytes.extend([0xaa; Self::GAP]);
        }
        bytes.truncate(bytes.len() - Self::GAP); // Android doesn't promise any after the last row.
        Self { bytes, width, height }
    }

    fn picture(&self) -> Picture<'_> {
        let (width, height) = (self.width, self.height);
        Picture { bytes: &self.bytes, width, height, stride: width * 4 + Self::GAP }
    }

    fn encode(&self, quality: u32) -> Vec<u8> {
        encode(self.picture(), quality, 3).unwrap()
    }

    fn pixel(&self, x: usize, y: usize) -> Rgb {
        let at = y * (self.width * 4 + Self::GAP) + x * 4;
        [self.bytes[at], self.bytes[at + 1], self.bytes[at + 2]]
    }

    /// The largest and the average difference from what a decoder makes of the JPEG.
    fn difference(&self, decoded: &Decoded) -> (u8, f64) {
        assert_eq!((decoded.width, decoded.height), (self.width, self.height));
        let differences = decoded.pixels.iter().enumerate().flat_map(|(at, there)| {
            let here = self.pixel(at % self.width, at / self.width);
            [0, 1, 2].map(|channel| here[channel].abs_diff(there[channel]))
        });
        let (largest, sum) = differences
            .fold((0, 0_u64), |(largest, sum), next| (next.max(largest), sum + u64::from(next)));
        (largest, sum as f64 / (3 * decoded.pixels.len()) as f64)
    }
}

/// Numbers that look random, but are the same each time.
fn noise() -> impl FnMut() -> u8 {
    let mut state = 0x2545_f491_4f6c_dd1d_u64;
    move || {
        state ^= state << 13;
        state ^= state >> 7;
        state ^= state << 17;
        (state >> 32) as u8
    }
}

struct Decoded {
    width: usize,
    height: usize,
    /// Of each component, as the frame header has them.
    sampling: Vec<u8>,
    /// Row by row, for luma and chroma.
    steps: [[u8; 64]; 2],
    pixels: Vec<Rgb>,
}

/// Symbols by the length of their code and the code itself.
type Codes = HashMap<(u32, u32), u8>;

fn word(bytes: &[u8]) -> usize {
    usize::from(u16::from_be_bytes([bytes[0], bytes[1]]))
}

/// Each segment between the first marker and the pixels, by its marker, and then the pixels.
fn segments(jpeg: &[u8]) -> (Vec<(u8, &[u8])>, &[u8]) {
    assert_eq!(jpeg[..2], [0xff, 0xd8]);
    let mut segments = Vec::new();
    let mut rest = &jpeg[2..];
    loop {
        assert_eq!(rest[0], 0xff);
        let (segment, after) = rest[2..].split_at(word(&rest[2..]));
        segments.push((rest[1], &segment[2..]));
        rest = after;
        if segments.last().unwrap().0 == 0xda {
            return (segments, rest);
        }
    }
}

/// The path that a block takes from the top left to the bottom right, as places in rows of eight.
fn zigzag() -> Vec<usize> {
    let mut places: Vec<_> = (0..64).collect();
    places.sort_by_key(|place| {
        let (x, y) = (place % 8, place / 8);
        (x + y, if (x + y) % 2 == 0 { x } else { y })
    });
    places
}

fn decode(jpeg: &[u8]) -> Decoded {
    let (segments, data) = segments(jpeg);
    let zigzag = zigzag();
    let mut steps = [[0; 64]; 2];
    let mut codes: HashMap<u8, Codes> = HashMap::new();
    let (mut width, mut height, mut interval, mut sampling) = (0, 0, 0, Vec::new());
    for (marker, body) in segments {
        match marker {
            0xe0 => assert_eq!(body[..7], *b"JFIF\0\x01\x01"),
            0xe2 => assert!(body.starts_with(b"ICC_PROFILE\0\x01\x01")),
            0xdb => {
                assert_eq!(body.len(), 65);
                for (&place, &step) in zigzag.iter().zip(&body[1..]) {
                    steps[usize::from(body[0])][place] = step;
                }
            }
            0xc0 => {
                assert_eq!((body[0], body[5], body.len()), (8, 3, 15));
                (height, width) = (word(&body[1..]), word(&body[3..]));
                sampling = body[6..].chunks(3).map(|component| component[1]).collect();
            }
            0xc4 => {
                let mut symbols = body[17..].iter();
                let mut code = 0;
                let table = codes.entry(body[0]).or_default();
                for (length, &count) in (1..).zip(&body[1..17]) {
                    for _ in 0..count {
                        table.insert((length, code), *symbols.next().unwrap());
                        code += 1;
                        assert!(code < 1 << length, "a code of only ones");
                    }
                    code <<= 1;
                }
                assert!(symbols.next().is_none());
            }
            0xdd => interval = word(body),
            0xda => assert_eq!(body, [3, 1, 0x00, 2, 0x11, 3, 0x11, 0, 63, 0]),
            _ => panic!("There is a segment {marker:x}."),
        }
    }
    let across = width.div_ceil(8);
    assert_eq!(interval, across);
    let mut pixels = vec![Rgb::default(); width * height];
    let lines = lines(data);
    assert_eq!(lines.len(), height.div_ceil(8));
    for (top, line) in lines.iter().enumerate() {
        let mut bits = line.iter().flat_map(|byte| (0..8).rev().map(move |bit| byte >> bit & 1));
        let mut before = [0; 3];
        for left in 0..across {
            let blocks = [0, 1, 2].map(|component| {
                let table = component.min(1);
                let [dc, ac] = [table as u8, 0x10 | table as u8].map(|id| &codes[&id]);
                let steps = &steps[table];
                numbers(&mut bits, &mut before[component], dc, ac, |at| {
                    (zigzag[at], f64::from(steps[zigzag[at]]))
                })
            });
            let [luma, blue, red] = blocks.map(|numbers| back(&numbers));
            for at in 0..64 {
                let (x, y) = (left * 8 + at % 8, top * 8 + at / 8);
                if x < width && y < height {
                    pixels[y * width + x] = [
                        luma[at] + 1.402 * red[at],
                        luma[at] - 0.344_136 * blue[at] - 0.714_136 * red[at],
                        luma[at] + 1.772 * blue[at],
                    ]
                    .map(|channel| (channel + 128.0).round() as u8);
                }
            }
        }
        let rest: Vec<_> = bits.collect();
        assert!(rest.len() < 8 && rest.iter().all(|&bit| bit == 1), "line {top} goes on: {rest:?}");
    }
    Decoded { width, height, sampling, steps, pixels }
}

/// The bytes between the restart markers, without the zeros after each 0xff.
fn lines(data: &[u8]) -> Vec<Vec<u8>> {
    let mut lines = vec![Vec::new()];
    let mut bytes = data.iter();
    loop {
        let byte = *bytes.next().expect("an end");
        if byte != 0xff {
            lines.last_mut().unwrap().push(byte);
            continue;
        }
        match *bytes.next().expect("an end") {
            0 => lines.last_mut().unwrap().push(0xff),
            0xd9 => break,
            marker => {
                assert_eq!(usize::from(marker), 0xd0 + (lines.len() - 1) % 8);
                lines.push(Vec::new());
            }
        }
    }
    assert!(bytes.next().is_none(), "something comes after the end");
    lines
}

/// The numbers of the next block, at the places and times the steps that `scale` has for them.
fn numbers(
    bits: &mut impl Iterator<Item = u8>,
    before: &mut i32,
    dc: &Codes,
    ac: &Codes,
    scale: impl Fn(usize) -> (usize, f64),
) -> [f64; 64] {
    let symbol = |codes: &Codes, bits: &mut dyn Iterator<Item = u8>| {
        let mut code = 0;
        (1..=16)
            .find_map(|length| {
                code = code << 1 | u32::from(bits.next().expect("another bit"));
                codes.get(&(length, code)).copied()
            })
            .expect("a known code")
    };
    let number = |size: u8, bits: &mut dyn Iterator<Item = u8>| {
        let own = (0..size).fold(0, |own, _| own << 1 | i32::from(bits.next().unwrap()));
        if size > 0 && own < 1 << (size - 1) { own - (1 << size) + 1 } else { own }
    };
    let mut numbers = [0.0; 64];
    let size = symbol(dc, bits);
    *before += number(size, bits);
    numbers[0] = f64::from(*before) * scale(0).1;
    let mut at = 1;
    while at < 64 {
        let symbol = symbol(ac, bits);
        match (symbol >> 4, symbol & 15) {
            (0, 0) => break,
            (15, 0) => at += 16,
            (zeros, size) => {
                at += usize::from(zeros);
                let (place, step) = scale(at);
                numbers[place] = f64::from(number(size, bits)) * step;
                at += 1;
            }
        }
    }
    assert!(at <= 64);
    numbers
}

/// The inverse cosine transform, first along the rows and then down the columns.
fn back(numbers: &[f64; 64]) -> [f64; 64] {
    let waves: [[f64; 8]; 8] = std::array::from_fn(|place| {
        std::array::from_fn(|wave| {
            let height = if wave == 0 { FRAC_1_SQRT_2 } else { 1.0 };
            height / 2.0 * (PI / 16.0 * ((2 * place + 1) * wave) as f64).cos()
        })
    });
    let turn = |from: &[f64; 64]| -> [f64; 64] {
        std::array::from_fn(|at| {
            let (place, other) = (at / 8, at % 8);
            (0..8).map(|wave| waves[place][wave] * from[other * 8 + wave]).sum()
        })
    };
    turn(&turn(numbers))
}

/// Something of everything: smooth in most places, with hard edges and strong colours.
fn scene(x: usize, y: usize) -> Rgb {
    match (x / 5 + y / 7) % 4 {
        0 => [250, 10, 30],
        1 => [(x * 3) as u8, (y * 2) as u8, 90],
        _ => [120, 130, (x + y) as u8],
    }
}

#[test]
fn keeps_all_components_at_full_size() {
    let jpeg = Image::new(17, 13, scene).encode(95);
    let markers: Vec<_> = segments(&jpeg).0.iter().map(|(marker, _)| *marker).collect();
    assert_eq!(markers, [0xe0, 0xe2, 0xdb, 0xdb, 0xc0, 0xc4, 0xc4, 0xc4, 0xc4, 0xdd, 0xda]);
    let decoded = decode(&jpeg);
    assert_eq!(decoded.sampling, [0x11; 3]);
    assert!(jpeg.ends_with(&[0xff, 0xd9]));
}

#[test]
fn encodes_pictures_of_any_size() {
    for (width, height) in
        [(1, 1), (7, 9), (8, 8), (9, 7), (17, 13), (1, 200), (200, 1), (64, 16), (271, 407)]
    {
        let image = Image::new(width, height, scene);
        let (largest, average) = image.difference(&decode(&image.encode(100)));
        assert!(largest <= 3 && average < 0.7, "{width}x{height}: {largest}, {average}");
    }
}

/// The scan of a photo from the Galaxy S23, which ends in the middle of a block both ways.
#[test]
fn encodes_a_whole_photo_with_its_grain() {
    let mut noise = noise();
    let image = Image::new(2709, 4064, |_, _| [0; 3].map(|_: u8| 60 + noise() % 32));
    let decoded = decode(&image.encode(95));
    let (_, average) = image.difference(&decoded);
    assert!(average < 4.0, "{average}");

    // How much red and blue differ from green, which is what an encoder that shares colour between pixels loses.
    let spread = |pixel: &dyn Fn(usize) -> Rgb, channel: usize| {
        let count = image.width * image.height;
        let differences = || {
            (0..count).map(|at| {
                let pixel = pixel(at);
                f64::from(pixel[channel]) - f64::from(pixel[1])
            })
        };
        let mean = differences().sum::<f64>() / count as f64;
        (differences().map(|it| (it - mean).powi(2)).sum::<f64>() / count as f64).sqrt()
    };
    for channel in [0, 2] {
        let before = spread(&|at| image.pixel(at % image.width, at / image.width), channel);
        let after = spread(&|at| decoded.pixels[at], channel);
        // Averaged over 2 x 2 pixels, it would be half. Rounding to steps only adds a little.
        assert!((0.98..1.12).contains(&(after / before)), "{before} became {after}");
    }
}

#[test]
fn keeps_solid_colours() {
    for colour in [[0; 3], [255; 3], [128; 3], [255, 0, 0], [0, 255, 0], [0, 0, 255], [255, 255, 0]]
    {
        let image = Image::new(25, 25, |_, _| colour);
        let (largest, _) = image.difference(&decode(&image.encode(95)));
        assert!(largest <= 2, "{colour:?}: {largest}");
    }
}

/// The hardest there is on the encoder: every number of a block is large, and none has the shortest codes.
#[test]
fn survives_noise_and_the_strongest_contrasts() {
    let mut noise = noise();
    let mut chance = || if noise() < 128 { 0 } else { 255 };
    let checks = |x: usize, y: usize| if (x + y).is_multiple_of(2) { [255; 3] } else { [0; 3] };
    let stripes =
        |x: usize, _: usize| if (x / 8).is_multiple_of(2) { [0, 0, 255] } else { [255, 255, 0] };
    for image in [
        Image::new(120, 80, |_, _| [chance(), chance(), chance()]),
        Image::new(40, 40, checks),
        Image::new(40, 40, stripes),
    ] {
        let jpeg = image.encode(100);
        let (largest, _) = image.difference(&decode(&jpeg));
        assert!(largest <= 3, "{largest}");
    }
}

/// Otherwise a decoder would take them for markers.
#[test]
fn puts_a_zero_after_each_byte_of_ones() {
    let mut noise = noise();
    let jpeg = Image::new(120, 80, |_, _| [0; 3].map(|_: u8| noise())).encode(100);
    let (_, data) = segments(&jpeg);
    let after: Vec<_> =
        data.windows(2).filter(|pair| pair[0] == 0xff).map(|pair| pair[1]).collect();
    assert!(after.iter().filter(|&&byte| byte == 0).count() > 10);
    assert_eq!(after.iter().filter(|&&byte| byte != 0).count(), 10); // Nine restarts and the end.
}

#[test]
fn quality_decides_how_much_is_kept() {
    // What libjpeg has for the first step of luma and of chroma.
    let steps = [(1, 255, 255), (25, 32, 34), (50, 16, 17), (75, 8, 9), (95, 2, 2), (100, 1, 1)];
    let image = Image::new(64, 64, scene);
    let mut before = 0;
    for (quality, luma, chroma) in steps {
        let jpeg = image.encode(quality);
        let decoded = decode(&jpeg);
        assert_eq!([decoded.steps[0][0], decoded.steps[1][0]], [luma, chroma], "at {quality}");
        assert!(jpeg.len() > before, "{quality} is no larger");
        before = jpeg.len();
    }
}

#[test]
fn any_number_of_threads_makes_the_same_file() {
    let image = Image::new(130, 700, scene);
    let alone = encode(image.picture(), 95, 1).unwrap();
    for threads in [0, 2, 3, 8, 200] {
        assert!(encode(image.picture(), 95, threads).unwrap() == alone, "on {threads}");
    }
}

#[test]
fn refuses_what_makes_no_picture() {
    let bytes = [0; 64];
    let fits = Picture { bytes: &bytes, width: 4, height: 4, stride: 16 };
    assert!(encode(fits, 95, 1).is_ok());
    let refused = [
        (fits, 0),
        (fits, 101),
        (Picture { width: 0, ..fits }, 95),
        (Picture { height: 0, ..fits }, 95),
        (Picture { width: 65_536, stride: 1 << 20, ..fits }, 95),
        (Picture { stride: 15, ..fits }, 95),
        (Picture { stride: usize::MAX, ..fits }, 95),
        (Picture { bytes: &bytes[1..], ..fits }, 95),
    ];
    for (at, (picture, quality)) in refused.into_iter().enumerate() {
        assert!(matches!(encode(picture, quality, 1), Err(Error::Refused(_))), "number {at}");
    }
}
