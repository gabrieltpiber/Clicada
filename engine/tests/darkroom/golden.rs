//! Pins the outcome of every file in [`cases`](crate::cases) to `golden.tsv`.
//!
//! An outcome is the size and a checksum of the scan, or the refusal. The first ones came from the
//! Kotlin renderer of commit bed7061, which this engine was ported from. They ran on Android, so
//! they also hold the engine to the same pixels on every platform.
//!
//! After a change that is meant to alter outcomes, run the tests with `UPDATE_GOLDEN=1` and review
//! the difference. Nothing but refusals should differ unless the pixels were meant to.

use std::fmt::Write;
use std::{env, fs};

use clicada_engine::Error;
use clicada_engine::neutral::Neutral;

use crate::cases;
use crate::develop;

const GOLDEN: &str = include_str!("golden.tsv");

/// Nothing a file holds may panic or read outside it, even when it is damaged. Refusing it and
/// rendering it are both fine, as long as the choice stays the same.
#[test]
fn every_file_ends_as_it_did_before() {
    let mut outcomes = String::new();
    for (name, file) in cases::named() {
        let outcome = match outcome(&file) {
            Ok(scan) => scan,
            Err(reason) => format!("refused: {reason}"),
        };
        writeln!(outcomes, "{name}\t{outcome}").unwrap();
    }
    for (batch, files) in cases::damaged().enumerate() {
        writeln!(outcomes, "damaged {batch}\t{}", summary(&files)).unwrap();
    }

    if env::var_os("UPDATE_GOLDEN").is_some() {
        let path = concat!(env!("CARGO_MANIFEST_DIR"), "/tests/darkroom/golden.tsv");
        return fs::write(path, outcomes).unwrap();
    }
    let changed: Vec<_> = outcomes
        .lines()
        .zip(GOLDEN.lines())
        .filter(|(outcome, golden)| outcome != golden)
        .map(|(outcome, golden)| format!("{outcome}\n  instead of {golden}"))
        .collect();
    assert!(changed.is_empty(), "{} outcomes changed:\n{}", changed.len(), changed.join("\n"));
    assert_eq!(outcomes.lines().count(), GOLDEN.lines().count(), "files were added or removed");
}

/// Keeps scans and refusals apart, to tell a new wording from new pixels.
fn summary(files: &[Vec<u8>]) -> String {
    let (mut scans, mut refusals) = (Vec::new(), Vec::new());
    for (at, file) in files.iter().enumerate() {
        match outcome(file) {
            Ok(scan) => scans.push(format!("{at} {scan}\n")),
            Err(reason) => refusals.push(format!("{at} {reason}\n")),
        }
    }
    let [scanned, refused] =
        [scans, refusals].map(|all| (all.len(), checksum(all.concat().as_bytes())));
    format!("{} scans {:016x}, {} refusals {:016x}", scanned.0, scanned.1, refused.0, refused.1)
}

/// What the scan looks like, or why there is none.
fn outcome(file: &[u8]) -> Result<String, String> {
    match Neutral::open(file).and_then(|mut neutral| develop(&mut neutral)) {
        Ok(scan) => {
            let checksum = checksum(scan.pixels.as_flattened());
            Ok(format!("{}x{} {checksum:016x}", scan.width, scan.height))
        }
        Err(Error::Refused(reason)) => Err(reason),
        Err(error) => panic!("unexpected {error:?}"),
    }
}

/// FNV-1a.
pub fn checksum(bytes: &[u8]) -> u64 {
    bytes.iter().fold(0xcbf2_9ce4_8422_2325, |hash, &byte| {
        (hash ^ u64::from(byte)).wrapping_mul(0x100_0000_01b3)
    })
}
