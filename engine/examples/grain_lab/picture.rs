//! Developed pictures and their files.

use std::fs::File;
use std::io::{self, BufWriter, Write};
use std::path::Path;

use clicada_engine::dng::Area;
use clicada_engine::film::Band;

/// Whether an area has any pixels and all of them lie in a picture of this size.
pub fn holds((width, height): (usize, usize), area: Area) -> bool {
    let fits = |start: usize, size: usize, whole: usize| {
        size > 0 && start.checked_add(size).is_some_and(|end| end <= whole)
    };
    fits(area.left, area.width, width) && fits(area.top, area.height, height)
}

pub struct Picture {
    width: usize,
    height: usize,
    pixels: Vec<[u8; 3]>,
}

impl Picture {
    pub fn new((width, height): (usize, usize)) -> Self {
        Self { width, height, pixels: vec![[0; 3]; width * height] }
    }

    pub fn place(&mut self, band: &Band) {
        for (y, line) in band.pixels.chunks_exact(band.width).enumerate() {
            let at = (band.top + y) * self.width + band.left;
            for (to, &[red, green, blue, _]) in self.pixels[at..].iter_mut().zip(line) {
                *to = [red, green, blue];
            }
        }
    }

    /// Nothing if the area is empty or leaves the picture.
    pub fn crop(&self, area: Area) -> Option<Self> {
        if !holds((self.width, self.height), area) {
            return None;
        }
        let Area { left, top, width, height } = area;
        let rows = self.pixels.chunks_exact(self.width).skip(top).take(height);
        let pixels = rows.flat_map(|row| &row[left..left + width]).copied().collect();
        Some(Self { width, height, pixels })
    }

    pub fn megapixels(&self) -> f64 {
        self.pixels.len() as f64 / 1e6
    }

    /// The mean code of each channel.
    pub fn mean(&self) -> [f64; 3] {
        let sum = |channel: usize| self.pixels.iter().map(|it| u64::from(it[channel])).sum::<u64>();
        [0, 1, 2].map(|channel| sum(channel) as f64 / self.pixels.len() as f64)
    }

    /// FNV-1a over the pixels.
    pub fn checksum(&self) -> u64 {
        self.pixels.as_flattened().iter().fold(0xcbf2_9ce4_8422_2325, |hash, &byte| {
            (hash ^ u64::from(byte)).wrapping_mul(0x0000_0100_0000_01b3)
        })
    }

    /// Writes a PNG without compressing it, which needs no library.
    pub fn save(&self, path: &Path) -> io::Result<()> {
        let mut raw = Vec::with_capacity((self.width * 3 + 1) * self.height);
        for row in self.pixels.chunks_exact(self.width) {
            // No filter.
            raw.push(0);
            raw.extend_from_slice(row.as_flattened());
        }
        let mut data = vec![0x78, 0x01];
        let mut blocks = raw.chunks(usize::from(u16::MAX)).peekable();
        while let Some(block) = blocks.next() {
            let size = block.len() as u16;
            data.push(u8::from(blocks.peek().is_none()));
            data.extend_from_slice(&size.to_le_bytes());
            data.extend_from_slice(&(!size).to_le_bytes());
            data.extend_from_slice(block);
        }
        data.extend_from_slice(&adler(&raw).to_be_bytes());
        drop(raw);

        let mut header = Vec::new();
        for side in [self.width, self.height] {
            header.extend_from_slice(&(side as u32).to_be_bytes());
        }
        // 8 bits, in colour.
        header.extend_from_slice(&[8, 2, 0, 0, 0]);
        let mut file = BufWriter::new(File::create(path)?);
        file.write_all(b"\x89PNG\r\n\x1a\n")?;
        for (name, data) in
            [(b"IHDR", &header[..]), (b"sRGB", &[0]), (b"IDAT", &data), (b"IEND", &[])]
        {
            file.write_all(&(data.len() as u32).to_be_bytes())?;
            file.write_all(name)?;
            file.write_all(data)?;
            file.write_all(&crc(&[name, data]).to_be_bytes())?;
        }
        file.flush()
    }
}

fn adler(bytes: &[u8]) -> u32 {
    let (mut low, mut high) = (1u32, 0u32);
    for &byte in bytes {
        low = (low + u32::from(byte)) % 65_521;
        high = (high + low) % 65_521;
    }
    high << 16 | low
}

fn crc(parts: &[&[u8]]) -> u32 {
    let table: [u32; 256] = std::array::from_fn(|byte| {
        (0..8).fold(byte as u32, |crc, _| (crc >> 1) ^ (0xEDB8_8320 * (crc & 1)))
    });
    !parts
        .iter()
        .copied()
        .flatten()
        .fold(!0, |crc, &byte| (crc >> 8) ^ table[usize::from(crc as u8 ^ byte)])
}

#[cfg(test)]
mod tests {
    use super::*;

    /// The check values that both algorithms are published with.
    #[test]
    fn sums_up_like_a_png_reader() {
        assert_eq!(crc(&[b"1234", b"56789"]), 0xCBF4_3926);
        assert_eq!(adler(b"Wikipedia"), 0x11E6_0398);
    }

    #[test]
    fn crops_only_what_is_there() {
        let mut picture = Picture::new((4, 3));
        picture.pixels[4 + 2] = [9; 3];
        let area = |left, top, width, height| Area { left, top, width, height };
        assert_eq!(
            picture.crop(area(2, 1, 2, 2)).unwrap().pixels,
            [[9; 3], [0; 3], [0; 3], [0; 3]]
        );
        for outside in [area(2, 1, 3, 1), area(0, 0, 0, 1), area(1, usize::MAX, 1, 1)] {
            assert!(picture.crop(outside).is_none());
        }
    }
}
