//! Pins every pixel that the first 18 looks print of a chart, so that new looks can't move them.
//!
//! The checksums are those of commit 667aaf0, before the looks after [`Look::TwoStrip`] were added. Nobody's
//! photos should change with an update, so none of them is ever to be written anew.

use clicada_engine::dng::Area;
use clicada_engine::film::{Cut, Film, Look, Print};
use clicada_engine::grain::clouds::CloudDeveloper;
use clicada_engine::stock::N500T;

use crate::film::*;
use crate::golden::checksum;
use crate::light::*;

/// Of the whole chart without grain, and of a part of it with.
const PINS: [(Look, [u64; 2]); 18] = [
    (Look::Tungsten, [0x3037_a8d6_33f7_3c49, 0x349c_4421_eea1_22ae]),
    (Look::Midnight, [0xc741_b92b_e874_c4b7, 0x812f_864f_5dec_2ab8]),
    (Look::Silver, [0x6951_b4b1_b037_8a37, 0x2c29_a543_de8f_8997]),
    (Look::NightCity, [0x39f9_09de_42f4_c6d0, 0x86ef_a880_202e_a029]),
    (Look::Daylight, [0x0152_122d_5d44_f474, 0xa9a6_b785_2417_23bc]),
    (Look::Ochre, [0x5c8d_32de_08ac_0045, 0x731a_ddde_45ba_9607]),
    (Look::ThreeStrip, [0x86eb_0081_87a9_156e, 0x94c4_79bc_2f41_b375]),
    (Look::Portrait, [0x49ab_935c_d6a6_731b, 0x93ee_7cdc_e0d2_711b]),
    (Look::BleachBypass, [0x9284_a06a_b55a_64c6, 0xe6a0_711f_b297_f757]),
    (Look::Lagoon, [0x18c9_d3fe_360b_2034, 0x77fd_4b2a_92ac_0714]),
    (Look::Instant, [0xe167_01c4_6044_0ed1, 0x9f86_fc8d_a95e_8506]),
    (Look::Super16, [0x4cd7_8418_ec31_3d9c, 0xc8ea_b86d_220c_858c]),
    (Look::BlackSun, [0x896d_2f15_be72_156e, 0xc0d6_a53f_c1dc_b3c5]),
    (Look::Ortho, [0xaa1a_e856_2dcb_1a41, 0xb36b_30fe_e98a_c222]),
    (Look::Overcast, [0x668c_acb6_72e7_27bc, 0x0945_3751_075e_cf88]),
    (Look::Afternoon, [0xd9ee_fe81_c532_b281, 0x25ad_a587_4d44_166d]),
    (Look::Matinee, [0xaca9_e59a_887a_4c78, 0x1043_b616_902c_dfe6]),
    (Look::TwoStrip, [0x0f14_c824_89ec_db08, 0x765a_646d_042c_f860]),
];

const PATCH: usize = 42;
/// As long as a photo has to be for grain.
const SIZE: (usize, usize) = (24 * PATCH, 3 * PATCH);

/// Greys from black until every channel has clipped in the first row, and eight colours at three strengths in
/// each of the others.
fn chart() -> Vec<u8> {
    let light = DAYLIGHT_5500;
    let colors = [
        [0.255, 0.265],
        [0.35, 0.44],
        [0.38, 0.375],
        [0.5, 0.33],
        [0.31, 0.5],
        [0.2, 0.18],
        [0.39, 0.36],
        [0.42, 0.245],
        [0.4599, 0.4106],
        [0.64, 0.33],
        [0.3, 0.6],
        [0.15, 0.06],
        [0.42, 0.5],
        [0.225, 0.33],
        [0.32, 0.15],
        [0.31, 0.32],
    ];
    // Each grey is half as bright again as the one before.
    let mut greys = [0.0; 24];
    greys[1] = 0.0004;
    for at in 2..greys.len() {
        greys[at] = greys[at - 1] * 1.5;
    }
    let patch = |column: usize, row: usize| match row {
        0 => colored(light, light.1, greys[column]),
        _ => colored(light, colors[(row - 1) * 8 + column / 3], [0.02, 0.1, 0.4][column % 3]),
    };
    let patches: Vec<_> = (0..3 * 24).map(|at| patch(at % 24, at / 24)).collect();
    negative(SIZE, light).encode(|x, y| {
        (patches[y / PATCH * 24 + x / PATCH][x % 2 + y % 2] * 65535.0).round() as u16
    })
}

#[test]
fn prints_the_first_looks_as_they_always_were() {
    let file = chart();
    let paper = Print::new(&N500T).unwrap();
    let found = PINS.map(|(look, _)| {
        let open = || Film::open_with_look(&file[..], 0.0, look).unwrap();
        let smooth = print(open());

        // Across both rows of colours, and greys around a card.
        let area = Area { left: 500, top: 20, width: 200, height: 90 };
        let mut film = open();
        let clouds = film.clouds(&N500T, 2026).unwrap();
        let mut developer = CloudDeveloper::new(&clouds, 200, 90, 4).unwrap();
        let cut = Cut { area, band_rows: 90, threads: 4 };
        let (grainy, _) = scan(&mut film, &cut, &mut developer, &paper).unwrap();
        (look, [smooth, grainy].map(|scan| checksum(scan.pixels.as_flattened())))
    });
    assert!(found == PINS, "pixels changed. The looks now print {found:#018x?}");
}
