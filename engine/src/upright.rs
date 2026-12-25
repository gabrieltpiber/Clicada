//! Turns a frame upright, a band of rows at a time, and finds where upright pixels came from.

use crate::dng::Area;
use crate::error::{Result, ensure};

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

    /// The part of the frame that lands in `region` of the upright picture. Turned upright on its own,
    /// it is that region. Refuses one that is empty or leaves the picture.
    pub fn sensor_area(&self, region: Area) -> Result<Area> {
        let Area { left, top, width, height } = region;
        let (whole_width, whole_height) = self.size();
        ensure!(width > 0 && height > 0, "The region of the photo is empty.");
        let fits = |start: usize, size: usize, whole: usize| {
            start.checked_add(size).is_some_and(|end| end <= whole)
        };
        ensure!(
            fits(left, width, whole_width) && fits(top, height, whole_height),
            "The region of {width}x{height} at {left}, {top} leaves the photo, \
             which is {whole_width}x{whole_height}."
        );
        let area = if self.transposed {
            Area { left: top, top: left, width: height, height: width }
        } else {
            region
        };
        let flipped = |flip: bool, start: usize, size: usize, whole: usize| {
            if flip { whole - start - size } else { start }
        };
        Ok(Area {
            left: flipped(self.flip_columns, area.left, area.width, self.width),
            top: flipped(self.flip_rows, area.top, area.height, self.height),
            ..area
        })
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

    /// Turns an area of a frame of `width` pixels upright on its own, as a developer does. Each pixel
    /// says where on the sensor it lies.
    fn placed(orientation: u32, area: Area) -> Vec<Pixel> {
        let upright = Upright::new(orientation, area.width, area.height);
        let mut pixels = vec![[0; 4]; area.width * area.height];
        for row in 0..area.height {
            let columns = area.left..area.left + area.width;
            let line: Vec<_> = columns.map(|x| [x as u8, (area.top + row) as u8, 0, 255]).collect();
            upright.place(&line, row, area.height, &mut pixels);
        }
        pixels
    }

    #[test]
    fn finds_every_region_on_the_sensor_in_every_orientation() {
        const WIDTH: usize = 7;
        const HEIGHT: usize = 4;
        for orientation in 1..=8 {
            let upright = Upright::new(orientation, WIDTH, HEIGHT);
            let frame = Area { left: 0, top: 0, width: WIDTH, height: HEIGHT };
            let whole = placed(orientation, frame);
            let (across, down) = upright.size();
            assert_eq!((across, down), if orientation < 5 { (7, 4) } else { (4, 7) });
            let spans = |size: usize| {
                (0..size)
                    .flat_map(move |start| (1..=size - start).map(move |length| (start, length)))
            };
            for ((left, width), (top, height)) in
                spans(across).flat_map(|column| spans(down).map(move |row| (column, row)))
            {
                let region = Area { left, top, width, height };
                let area = upright.sensor_area(region).unwrap();
                let at = format!("{region:?} from {area:?} in orientation {orientation}");
                assert!(
                    area.left + area.width <= WIDTH && area.top + area.height <= HEIGHT,
                    "{at}"
                );
                let size = Upright::new(orientation, area.width, area.height).size();
                assert_eq!(size, (width, height), "{at}");
                let cropped: Vec<_> = (top..top + height)
                    .flat_map(|y| &whole[y * across + left..][..width])
                    .copied()
                    .collect();
                assert_eq!(placed(orientation, area), cropped, "{at}");
            }
        }
    }

    #[test]
    fn refuses_regions_that_are_empty_or_leave_the_picture() {
        for orientation in 1..=8 {
            let upright = Upright::new(orientation, 7, 4);
            let (width, height) = upright.size();
            let whole = Area { left: 0, top: 0, width, height };
            let refusal = |region| upright.sensor_area(region).unwrap_err().to_string();
            for region in [
                Area { width: 0, ..whole },
                Area { height: 0, ..whole },
                Area { left: width, width: 0, ..whole },
                Area { left: usize::MAX, top: usize::MAX, width: 0, height: 0 },
            ] {
                assert!(refusal(region).contains("empty"), "{region:?} in {orientation}");
            }
            for region in [
                Area { left: 1, ..whole },
                Area { top: 1, ..whole },
                Area { width: width + 1, ..whole },
                Area { height: height + 1, ..whole },
                Area { left: width, width: 1, ..whole },
                Area { top: height, height: 1, ..whole },
                // Sums that wrap round to a region inside.
                Area { left: usize::MAX, width: 2, ..whole },
                Area { top: 2, height: usize::MAX, ..whole },
            ] {
                assert!(refusal(region).contains("leaves"), "{region:?} in {orientation}");
            }
        }
    }
}
