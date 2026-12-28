//! Develops whole scans.

use std::cell::Cell;
use std::io;

use clicada_engine::Error;
use clicada_engine::dng::Source;
use clicada_engine::neutral::Neutral;

use crate::develop;
use crate::file::*;

/// The light at a site, from black at 0 to white at 1.
fn grey(x: usize, y: usize) -> f64 {
    0.05 + 0.02 * x as f64 + 0.005 * y as f64
}

/// A grey slope with a crop of 11 x 71 at 3, 5, which takes three bands. It has a single strip.
fn slope(orientation: u16) -> Vec<u8> {
    let mut dng = TestDng::sized(20, 90, 90);
    dng.shot.insert(tag::ORIENTATION, shorts(&[orientation]));
    dng.shot.insert(tag::AS_SHOT_NEUTRAL, rationals(&[[1, 1]; 3]));
    dng.mosaic.insert(tag::CFA_PATTERN, bytes(&[1, 2, 0, 1]));
    dng.mosaic.insert(tag::WHITE_LEVEL, longs(&[65535]));
    dng.mosaic.insert(tag::DEFAULT_CROP_ORIGIN, longs(&[3, 5]));
    dng.mosaic.insert(tag::DEFAULT_CROP_SIZE, longs(&[11, 71]));
    dng.encode(|x, y| (grey(x, y) * 65535.0).round() as u16)
}

#[test]
fn develops_only_the_crop_across_several_bands() {
    let file = slope(6);
    let scan = develop(&mut Neutral::open(&file[..]).unwrap()).unwrap();

    assert_eq!((scan.width, scan.height), (71, 11));
    for (x, y) in (0..11).flat_map(|x| (0..71).map(move |y| (x, y))) {
        let [red, green, blue, alpha] = scan.pixels[x * 71 + 70 - y];
        let level = 255.0 * (1.055 * grey(3 + x, 5 + y).powf(1.0 / 2.4) - 0.055);
        for channel in [red, green, blue] {
            assert!((f64::from(channel) - level).abs() < 0.6, "{channel} at {x}, {y}, not {level}");
        }
        assert_eq!(alpha, 255);
    }
}

/// A file that notes how far it was read and can break off.
struct Watched<'a> {
    file: &'a [u8],
    furthest: Cell<u64>,
    breaks_at: u64,
}

impl Source for &Watched<'_> {
    fn length(&self) -> io::Result<u64> {
        self.file.length()
    }

    fn read_at(&self, offset: u64, buffer: &mut [u8]) -> io::Result<()> {
        let end = offset + buffer.len() as u64;
        if end > self.breaks_at {
            return Err(io::ErrorKind::BrokenPipe.into());
        }
        self.furthest.set(self.furthest.get().max(end));
        self.file.read_at(offset, buffer)
    }
}

/// Where a row of the slope ends in its file.
fn end_of_row(y: u64) -> u64 {
    u64::from(PIXELS_AT) + (y + 1) * 40
}

#[test]
fn stops_reading_when_a_band_is_refused() {
    let file = Watched { file: &slope(1), furthest: Cell::new(0), breaks_at: u64::MAX };
    let mut neutral = Neutral::open(&file).unwrap();
    let mut bands = 0;
    let stopped = neutral.develop(|_| {
        bands += 1;
        if bands == 2 { Err(Error::Refused("Enough.".into())) } else { Ok(()) }
    });

    assert_eq!(stopped.unwrap_err().to_string(), "Enough.");
    assert_eq!(bands, 2);
    // Two bands of 32 rows end at mosaic row 68, and demosaicing needs one row more.
    assert_eq!(file.furthest.get(), end_of_row(69));
}

#[test]
fn passes_on_a_failure_to_read() {
    let file = Watched { file: &slope(1), furthest: Cell::new(0), breaks_at: end_of_row(40) };
    let failed = develop(&mut Neutral::open(&file).unwrap()).err().unwrap();
    assert!(matches!(&failed, Error::Io(error) if error.kind() == io::ErrorKind::BrokenPipe));
}
