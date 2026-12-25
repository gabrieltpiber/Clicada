//! Turns a frame upright, a band of rows at a time.

/// An opaque sRGB pixel: red, green, blue and alpha.
pub type Pixel = [u8; 4];

/// An upright rectangle of finished pixels, packed row by row.
pub struct Band<'a> {
    pub left: usize,
    pub top: usize,
    pub width: usize,
    pub pixels: &'a [Pixel],
}

/// Where a frame of `width` x `height` lands once its EXIF orientation is applied.
pub struct Upright {
    width: usize,
    height: usize,
    transposed: bool,
    flip_columns: bool,
    flip_rows: bool,
}

impl Upright {
    /// `orientation` is an EXIF orientation from 1 to 8.
    pub fn new(orientation: u32, width: usize, height: usize) -> Self {
        Self {
            width,
            height,
            transposed: orientation >= 5,
            flip_columns: matches!(orientation, 2 | 3 | 7 | 8),
            flip_rows: matches!(orientation, 3 | 4 | 6 | 7),
        }
    }

    /// The upright width and height.
    pub fn size(&self) -> (usize, usize) {
        if self.transposed { (self.height, self.width) } else { (self.width, self.height) }
    }

    /// Puts `pixels`, the frame's row `row` counting from the band's first, where they belong in a
    /// band of `rows` rows.
    pub fn place(&self, pixels: &[Pixel], row: usize, rows: usize, band: &mut [Pixel]) {
        let line = if self.flip_rows { rows - 1 - row } else { row };
        for (x, &pixel) in pixels.iter().enumerate() {
            let column = if self.flip_columns { self.width - 1 - x } else { x };
            let at =
                if self.transposed { column * rows + line } else { line * self.width + column };
            band[at] = pixel;
        }
    }

    /// The upright rectangle that the `rows` rows of the frame from `first` on cover.
    pub fn band<'a>(&self, first: usize, rows: usize, pixels: &'a [Pixel]) -> Band<'a> {
        let position = if self.flip_rows { self.height - first - rows } else { first };
        if self.transposed {
            Band { left: position, top: 0, width: rows, pixels }
        } else {
            Band { left: 0, top: position, width: self.width, pixels }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn uprights_every_exif_orientation() {
        let expected = [
            "abc/def", "cba/fed", "fed/cba", "def/abc", "ad/be/cf", "da/eb/fc", "fc/eb/da",
            "cf/be/ad",
        ];
        for (orientation, picture) in (1..).zip(expected) {
            for rows in 1..=2 {
                let upright = Upright::new(orientation, 3, 2);
                let (width, height) = upright.size();
                let mut canvas = vec![vec![0; width]; height];
                for first in (0..2).step_by(rows) {
                    let mut pixels = vec![[0; 4]; 3 * rows];
                    for row in 0..rows {
                        let source = ["abc", "def"][first + row].as_bytes();
                        let source: Vec<_> = source.iter().map(|&letter| [letter; 4]).collect();
                        upright.place(&source, row, rows, &mut pixels);
                    }
                    let band = upright.band(first, rows, &pixels);
                    for (y, line) in band.pixels.chunks_exact(band.width).enumerate() {
                        for (x, pixel) in line.iter().enumerate() {
                            assert_eq!(canvas[band.top + y][band.left + x], 0, "placed twice");
                            canvas[band.top + y][band.left + x] = pixel[0];
                        }
                    }
                }
                let rows: Vec<_> = canvas.iter().map(|row| str::from_utf8(row).unwrap()).collect();
                assert_eq!(rows.join("/"), picture, "orientation {orientation}");
            }
        }
    }
}
