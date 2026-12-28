//! Bounds-checked access to a classic TIFF. Nothing is allocated before it is known to fit.

use std::fmt;
use std::fs::File;
use std::io;
#[cfg(not(unix))]
use std::io::{Read, Seek, SeekFrom};
#[cfg(unix)]
use std::os::unix::fs::FileExt;

use crate::error::{Result, collect, ensure, refuse, zeroed};

/// Strip tables and gain maps of real negatives are far smaller.
const MAX_VALUE_BYTES: u64 = 1 << 20;

const ENTRY_BYTES: usize = 12;

/// Where an entry holds a value of up to four bytes, or else the position of its value.
const ENTRY_VALUE_AT: u64 = 8;

/// The tags this module reads, named as in the DNG specification so messages can quote them.
#[derive(Clone, Copy, Debug)]
#[repr(u16)]
pub enum Tag {
    NewSubfileType = 254,
    ImageWidth = 256,
    ImageLength = 257,
    BitsPerSample = 258,
    Compression = 259,
    PhotometricInterpretation = 262,
    StripOffsets = 273,
    Orientation = 274,
    SamplesPerPixel = 277,
    RowsPerStrip = 278,
    StripByteCounts = 279,
    SubIFDs = 330,
    SampleFormat = 339,
    CFARepeatPatternDim = 33421,
    CFAPattern = 33422,
    DNGVersion = 50706,
    CFAPlaneColor = 50710,
    CFALayout = 50711,
    LinearizationTable = 50712,
    BlackLevelRepeatDim = 50713,
    BlackLevel = 50714,
    BlackLevelDeltaH = 50715,
    BlackLevelDeltaV = 50716,
    WhiteLevel = 50717,
    DefaultScale = 50718,
    DefaultCropOrigin = 50719,
    DefaultCropSize = 50720,
    ColorMatrix1 = 50721,
    ColorMatrix2 = 50722,
    CameraCalibration1 = 50723,
    CameraCalibration2 = 50724,
    AnalogBalance = 50727,
    AsShotNeutral = 50728,
    BaselineExposure = 50730,
    CalibrationIlluminant1 = 50778,
    CalibrationIlluminant2 = 50779,
    ActiveArea = 50829,
    CameraCalibrationSignature = 50931,
    ProfileCalibrationSignature = 50932,
    ForwardMatrix1 = 50964,
    ForwardMatrix2 = 50965,
    RowInterleaveFactor = 50975,
    OpcodeList1 = 51008,
    OpcodeList2 = 51009,
    OpcodeList3 = 51022,
    CalibrationIlluminant3 = 52529,
    ColorMatrix3 = 52531,
    ForwardMatrix3 = 52532,
    ColumnInterleaveFactor = 52547,
}

impl fmt::Display for Tag {
    fn fmt(&self, f: &mut fmt::Formatter) -> fmt::Result {
        fmt::Debug::fmt(self, f)
    }
}

/// A file that can be read from any position.
pub trait Source {
    fn length(&self) -> io::Result<u64>;

    /// Fills `buffer` with the bytes from `offset` on, or fails.
    fn read_at(&self, offset: u64, buffer: &mut [u8]) -> io::Result<()>;
}

impl Source for &File {
    fn length(&self) -> io::Result<u64> {
        Ok(self.metadata()?.len())
    }

    /// Takes a single system call, and leaves the file's position alone.
    #[cfg(unix)]
    fn read_at(&self, offset: u64, buffer: &mut [u8]) -> io::Result<()> {
        self.read_exact_at(buffer, offset)
    }

    /// Moves the file's position, so nobody else may use the file meanwhile.
    #[cfg(not(unix))]
    fn read_at(&self, offset: u64, buffer: &mut [u8]) -> io::Result<()> {
        let mut file = *self;
        file.seek(SeekFrom::Start(offset))?;
        file.read_exact(buffer)
    }
}

impl Source for &[u8] {
    fn length(&self) -> io::Result<u64> {
        Ok(self.len() as u64)
    }

    fn read_at(&self, offset: u64, buffer: &mut [u8]) -> io::Result<()> {
        let from = usize::try_from(offset).ok().and_then(|offset| self.get(offset..));
        let bytes = from.and_then(|from| from.get(..buffer.len()));
        buffer.copy_from_slice(bytes.ok_or(io::ErrorKind::UnexpectedEof)?);
        Ok(())
    }
}

#[derive(Clone, Copy)]
pub enum ByteOrder {
    Little,
    Big,
}

impl ByteOrder {
    /// The number in the first two of `bytes`.
    pub fn u16(self, bytes: &[u8]) -> u16 {
        let bytes = [bytes[0], bytes[1]];
        match self {
            Self::Little => u16::from_le_bytes(bytes),
            Self::Big => u16::from_be_bytes(bytes),
        }
    }

    /// The number in the first four of `bytes`.
    pub fn u32(self, bytes: &[u8]) -> u32 {
        let bytes = [bytes[0], bytes[1], bytes[2], bytes[3]];
        match self {
            Self::Little => u32::from_le_bytes(bytes),
            Self::Big => u32::from_be_bytes(bytes),
        }
    }

    pub fn i32(self, bytes: &[u8]) -> i32 {
        self.u32(bytes).cast_signed()
    }
}

pub struct Tiff<S> {
    pub source: S,
    pub length: u64,
    pub order: ByteOrder,
    /// Where the first directory is.
    pub first: u64,
}

impl<S: Source> Tiff<S> {
    pub fn open(source: S) -> Result<Self> {
        let length = source.length()?;
        let mut tiff = Self { source, length, order: ByteOrder::Little, first: 0 };
        tiff.order = match tiff.read(0, 2)?.as_slice() {
            b"II" => ByteOrder::Little,
            b"MM" => ByteOrder::Big,
            _ => refuse!("This isn't a DNG file."),
        };
        let header = tiff.read(2, 6)?;
        ensure!(tiff.order.u16(&header) == 42, "This isn't a DNG file.");
        tiff.first = u64::from(tiff.order.u32(&header[2..]));
        Ok(tiff)
    }

    pub fn directory(&self, offset: u64) -> Result<Directory<'_, S>> {
        let count = self.order.u16(&self.read(offset, 2)?);
        let entries_at = offset + 2;
        let entries = self.read(entries_at, u64::from(count) * ENTRY_BYTES as u64)?;
        Ok(Directory { tiff: self, entries_at, entries })
    }

    fn read(&self, offset: u64, size: u64) -> Result<Vec<u8>> {
        ensure!(size <= MAX_VALUE_BYTES, "The DNG holds an implausibly large tag.");
        let last = self.length.checked_sub(size);
        ensure!(last.is_some_and(|last| offset <= last), "The DNG is incomplete.");
        let mut bytes = zeroed(size as usize)?;
        self.source.read_at(offset, &mut bytes)?;
        Ok(bytes)
    }
}

/// One of the file's tables of tags.
pub struct Directory<'a, S> {
    tiff: &'a Tiff<S>,
    entries_at: u64,
    entries: Vec<u8>,
}

struct Entry {
    kind: u16,
    count: u32,
    /// Where the value is, unless it is short enough to sit in the entry itself.
    pointer: u64,
    inline: u64,
}

impl<S: Source> Directory<'_, S> {
    fn entry(&self, tag: Tag) -> Option<Entry> {
        let order = self.tiff.order;
        let (entries, _) = self.entries.as_chunks::<ENTRY_BYTES>();
        // The last entry counts if a damaged file repeats a tag.
        let index = entries.iter().rposition(|entry| order.u16(entry) == tag as u16)?;
        let entry = &entries[index];
        Some(Entry {
            kind: order.u16(&entry[2..]),
            count: order.u32(&entry[4..]),
            pointer: u64::from(order.u32(&entry[8..])),
            inline: self.entries_at + (index * ENTRY_BYTES) as u64 + ENTRY_VALUE_AT,
        })
    }

    pub fn contains(&self, tag: Tag) -> bool {
        self.entry(tag).is_some()
    }

    /// How many values a tag claims to hold, which is 0 when the tag is absent.
    pub fn count(&self, tag: Tag) -> usize {
        self.entry(tag).map_or(0, |entry| entry.count as usize)
    }

    /// The undecoded value of a byte tag, or `None` when the tag is absent.
    pub fn bytes(&self, tag: Tag) -> Result<Option<Vec<u8>>> {
        let Some(entry) = self.entry(tag) else { return Ok(None) };
        ensure!(matches!(entry.kind, 1 | 7), "{tag} has an unexpected type.");
        self.value(&entry, 1).map(Some)
    }

    /// A text tag without its terminator. The specification reads an absent one as empty.
    pub fn text(&self, tag: Tag) -> Result<String> {
        let Some(entry) = self.entry(tag) else { return Ok(String::new()) };
        ensure!(matches!(entry.kind, 1 | 2), "{tag} has an unexpected type.");
        let bytes = self.value(&entry, 1)?;
        let text = bytes.split(|&byte| byte == 0).next().unwrap_or_default();
        Ok(String::from_utf8_lossy(text).into_owned())
    }

    /// Exactly `count` values of a numeric tag, or `None` when the tag is absent.
    pub fn list(&self, tag: Tag, count: usize) -> Result<Option<Vec<f64>>> {
        let Some(entry) = self.entry(tag) else { return Ok(None) };
        let held = entry.count;
        ensure!(held as usize == count, "{tag} has {held} values instead of {count}.");
        let (size, decode): (_, fn(ByteOrder, &[u8]) -> f64) = match entry.kind {
            1 | 7 => (1, |_, value| f64::from(value[0])),
            3 => (2, |order, value| f64::from(order.u16(value))),
            4 | 13 => (4, |order, value| f64::from(order.u32(value))),
            9 => (4, |order, value| f64::from(order.i32(value))),
            5 => {
                (8, |order, value| f64::from(order.u32(value)) / f64::from(order.u32(&value[4..])))
            }
            10 => {
                (8, |order, value| f64::from(order.i32(value)) / f64::from(order.i32(&value[4..])))
            }
            _ => refuse!("{tag} has an unexpected type."),
        };
        let data = self.value(&entry, size)?;
        let values = collect(data.chunks_exact(size).map(|value| decode(self.tiff.order, value)))?;
        ensure!(values.iter().all(|value| value.is_finite()), "{tag} has an undefined value.");
        Ok(Some(values))
    }

    /// Like [`list`](Self::list), for sizes, positions and codes: a fraction or a negative number
    /// is refused.
    pub fn whole_list(&self, tag: Tag, count: usize) -> Result<Option<Vec<u64>>> {
        let Some(values) = self.list(tag, count)? else { return Ok(None) };
        let whole = |value: &f64| *value >= 0.0 && value.fract() == 0.0;
        ensure!(values.iter().all(whole), "{tag} is out of range.");
        collect(values.iter().map(|&value| value as u64)).map(Some)
    }

    /// The `N` values of a numeric tag, or `None` when the tag is absent.
    pub fn numbers<const N: usize>(&self, tag: Tag) -> Result<Option<[f64; N]>> {
        Ok(self.list(tag, N)?.map(|values| std::array::from_fn(|at| values[at])))
    }

    /// Like [`numbers`](Self::numbers), refusing what [`whole_list`](Self::whole_list) does.
    pub fn wholes<const N: usize>(&self, tag: Tag) -> Result<Option<[u64; N]>> {
        Ok(self.whole_list(tag, N)?.map(|values| std::array::from_fn(|at| values[at])))
    }

    /// The single whole number of a tag that must be present.
    pub fn whole(&self, tag: Tag) -> Result<u32> {
        match self.single(tag)? {
            Some(value) => Ok(value),
            None => refuse!("The DNG has no {tag}."),
        }
    }

    /// The single whole number of a tag, or its `default` when the tag is absent.
    pub fn whole_or(&self, tag: Tag, default: u32) -> Result<u32> {
        Ok(self.single(tag)?.unwrap_or(default))
    }

    fn single(&self, tag: Tag) -> Result<Option<u32>> {
        let Some([value]) = self.wholes(tag)? else { return Ok(None) };
        ensure!(value <= i32::MAX as u64, "{tag} is out of range.");
        Ok(Some(value as u32))
    }

    fn value(&self, entry: &Entry, size: usize) -> Result<Vec<u8>> {
        let bytes = u64::from(entry.count) * size as u64;
        self.tiff.read(if bytes <= 4 { entry.inline } else { entry.pointer }, bytes)
    }
}
